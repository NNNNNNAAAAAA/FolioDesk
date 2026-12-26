// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** Collect and deduplicate all search sources on the same worker as the index. */
final class DeskSearch extends DeskLibrary {

    interface Filter { boolean accept(File file, long modified, long bytes); }
    static final class Options {
        boolean caseSensitive, wholeWords;
        String exclude = "", filterKey = "";
        Filter filter;
        Cursor cursor;
    }

    static final int TOTAL_CHECKS = 3072, BATCHES = 32;

    static final class Cursor {
        final FragmentSearch.Position position;
        final Set<File> seen;
        final List<Object> request;
        final int checked, skipped, batches;

        Cursor(FragmentSearch.Position position, Set<File> seen, List<Object> request,
               int checked, int skipped, int batches) {
            this.position = position;
            this.seen = seen;
            this.request = request;
            this.checked = checked;
            this.skipped = skipped;
            this.batches = batches;
        }
    }

    Cursor next;
    int effectiveMode, checked, skipped, totalChecked, totalSkipped;

    static final int LIMIT = 5000;
    final List<DeskUI.Hit> hits = new ArrayList<>();
    private final Map<String, DeskUI.Hit> paths = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final BooleanSupplier cancelled;
    String note = "";
    boolean truncated;
    int missing;
    long ms;

    DeskSearch(BooleanSupplier cancelled) { this.cancelled = cancelled; }

    static String context(String text, int start, int end) {
        int left = Math.max(0, start - 9);
        int right = Math.min(text.length(), Math.max(start + 65, end));
        if (left > 0 && Character.isLowSurrogate(text.charAt(left))) --left;
        if (right < text.length() && Character.isLowSurrogate(text.charAt(right))) --right;
        return (left == 0 ? "" : "…") + text.substring(left, right).replaceAll("\\s+", " ").trim()
                + (right == text.length() ? "" : "…");
    }

    private void checkActive() {
        if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean())) throw new CancellationException();
    }

    private void add(DeskUI.Hit hit, Filter filter) {
        if (paths.containsKey(hit.path) || !valid(hit.path)) return;
        if (hits.size() >= LIMIT) { truncated = true; return; }
        File file = new File(hit.path);
        try {
            if (!canRead(file)) { missing++; return; }
        } catch (IOException | SecurityException unavailable) { missing++; return; }
        if (filter != null && !filter.accept(file, file.lastModified(), file.length())) return;
        paths.put(hit.path, hit);
        hits.add(hit);
    }

    void run(String term, int mode, Set<String> stale, List<String> names, IntConsumer progress) throws Exception {
        run(term, mode, stale, names, progress, null);
    }

    void run(String term, int mode, Set<String> stale, List<String> names, IntConsumer progress,
             File scope) throws Exception {
        run(term, mode, stale, names, progress, scope, new Options());
    }

    void run(String term, int mode, Set<String> stale, List<String> names, IntConsumer progress,
             File scope, Options options) throws Exception {
        long start = System.nanoTime();
        checkActive();
        effectiveMode = SearchQuery.choose(term, mode, options);
        if (effectiveMode == Config.PHRASE || effectiveMode == Config.ADVANCED) {
            if (options.cursor != null) throw changed();
            indexed(term, stale, names, options.filter, scope);
        } else {
            verified(term, mode, stale, names, progress, scope, options);
        }
        checkActive();
        if (truncated && note.isEmpty()) note = "结果已达上限，请缩小检索范围";
        if (missing > 0) note += (note.isEmpty() ? "" : "  ·  ") + "已跳过 " + missing + " 个失效路径，请更新索引";
        ms = (System.nanoTime() - start) / 1_000_000;
    }

    private static IllegalArgumentException changed() {
        return new IllegalArgumentException("搜索条件已变化，请重新搜索。");
    }

    private Map<File, String> recognized(File scope, Set<String> stale, Filter filter) {
        if (!cfg.ocr || cache.isEmpty()) return Collections.emptyMap();
        Map<File, String> text = new LinkedHashMap<>();
        for (Map.Entry<String, String> x : cache.entrySet()) {
            checkActive();
            String[] parts = x.getKey().split("\t", 5);
            if (parts.length != 5 || stale.contains(parts[4])) continue;
            File f = new File(parts[4]);
            try {
                if (scope != null && !f.toPath().startsWith(scope.toPath())) continue;
                if (!canRead(f) || !x.getKey().equals(id(f))) continue;
                if (filter != null && !filter.accept(f, f.lastModified(), f.length())) continue;
                text.put(f, x.getValue());
            } catch (IOException | SecurityException | java.nio.file.InvalidPathException unavailable) {
                // Ignore stale OCR metadata; never follow a relocated file.
            }
        }
        return text;
    }

    private void verified(String term, int mode, Set<String> stale, List<String> names,
                          IntConsumer progress, File scope, Options options) throws Exception {
        Cursor prev = options.cursor;
        List<Object> request = Arrays.asList(term, mode, effectiveMode, scope, options.exclude,
            options.caseSensitive, options.wholeWords, options.filterKey, options.filter != null,
            cfg.analyzer, cfg.ocr, cfg.language, cfg.pages, cfg.include, cfg.exclude);
        if (prev != null && !prev.request.equals(request)) throw changed();
        SearchQuery query = new SearchQuery(term, effectiveMode, options);
        Set<File> seen = prev == null ? new HashSet<>() : new HashSet<>(prev.seen);
        int batches = prev == null ? 1 : prev.batches + 1;
        int previousChecks = prev == null ? 0 : prev.checked;
        FragmentSearch.Result result = FragmentSearch.run(query, stale, LIMIT - seen.size(), cancelled, progress,
            scope, options.filter, names, recognized(scope, stale, options.filter),
            prev == null ? null : prev.position, seen, TOTAL_CHECKS - previousChecks);
        truncated = result.truncated;
        note = result.note;
        checked = result.checked;
        skipped = result.skipped;
        totalChecked = previousChecks + checked;
        totalSkipped = (prev == null ? 0 : prev.skipped) + skipped;
        for (FragmentSearch.Match match : result.matches) {
            checkActive();
            SearchMatch m = match.markup;
            DeskUI.Hit h = new DeskUI.Hit(match.path, match.time, match.kb);
            h.markup = m;
            h.matchCount = m.count;
            h.countComplete = m.complete;
            h.matchTerm = m.first;
            h.ocrMatch = m.ocr;
            h.ocrPage = m.page;
            h.preview = m.ocr ? null : m.text;
            if (!m.filename) h.inline = context(m.text, match.start, match.end);
            h.source = m.filename ? "文件名" : m.ocr ? m.page > 0 ? "OCR 第 " + m.page + " 页" : "OCR" : "原文片段";
            add(h, null);
            seen.add(new File(match.path));
        }
        if (result.next != null) {
            if (seen.size() >= LIMIT) note = "结果已达 " + LIMIT + " 份，请缩小检索范围";
            else if (totalChecked >= TOTAL_CHECKS) note = "已达累计核验上限 " + TOTAL_CHECKS + " 份，请缩小范围";
            else if (batches >= BATCHES) note = "已达 " + BATCHES + " 批，请缩小范围";
            else next = new Cursor(result.next, seen, request, totalChecked, totalSkipped, batches);
        }
        if (totalSkipped > 0 && totalChecked == 0)
            note += (note.isEmpty() ? "" : "  ·  ") + "有 " + totalSkipped + " 份候选未核验";
    }

    // Apply the directory before collecting hits so other roots cannot consume the result limit.
    private void indexed(String term, Set<String> stale, List<String> names, Filter filter, File scope) throws Exception {
        String q = effectiveMode == Config.PHRASE ? "\"" + term.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" : term;
        for (Object d : query(q)) {
            checkActive();
            if (hits.size() >= LIMIT) { truncated = true; break; }
            if (scope != null && !new File("" + call(d, "getPathStr")).toPath().startsWith(scope.toPath())) continue;
            DeskUI.Hit h = new DeskUI.Hit(d);
            if (!stale.contains(h.path)) add(h, filter);
        }
        if (effectiveMode == Config.ADVANCED) return;
        for (String row : names) {
            checkActive();
            int end = row.indexOf('\t');
            if (end < 0) continue;
            File file = new File(row.substring(0, end));
            if (scope != null && !file.toPath().startsWith(scope.toPath())) continue;
            if (hits.size() >= LIMIT) { truncated = true; break; }
            if (!FragmentSearch.contains(file.getName(), term) || stale.contains(file.getPath())) continue;
            try {
                String[] fields = row.split("\t");
                if (fields.length < 3) continue;
                DeskUI.Hit h = new DeskUI.Hit(fields[0], Long.parseLong(fields[1]), Long.parseLong(fields[2]));
                h.source = "文件名";
                add(h, filter);
            } catch (NumberFormatException ignored) {}
        }
        for (Map.Entry<File, String> x : recognized(scope, stale, filter).entrySet()) {
            checkActive();
            int[] range = DeskLibrary.findOcr(x.getValue(), term);
            if (range == null) continue;
            File f = x.getKey();
            DeskUI.Hit h = paths.get(f.getPath());
            if (h == null) {
                h = new DeskUI.Hit(f.getPath(), f.lastModified(), (f.length() + 1023) / 1024);
                add(h, null);
            }
            h.ocrMatch = true;
            int index = 0;
            for (int i = 0; i < range[0]; i++) if (x.getValue().charAt(i) == '\f') index++;
            h.ocrPage = DeskLibrary.ocrPage(f, index);
            if (h.inline == null) h.inline = context(x.getValue(), range[0], range[1]);
            if (h.doc == null && (h.preview == null || "文件名".equals(h.source))) {
                h.source = "OCR";
                h.preview = null;
            }
        }
    }
}
