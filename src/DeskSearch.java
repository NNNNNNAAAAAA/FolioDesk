// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Collect and deduplicate all search sources on the same worker as the index. */
final class DeskSearch extends DeskLibrary {

    interface Filter { boolean accept(File file, long modified, long bytes); }
    static final class Options {
        boolean caseSensitive, wholeWords, smart, autoContinue, hanVariants, idVariants, quickPanel;
        int resultLimit = LIMIT;
        Consumer<List<DeskUI.Hit>> quick;
        String exclude = "", filterKey = "";
        Filter filter;
        Cursor cursor;
    }

    static final int TOTAL_CHECKS = 3072, BATCHES = 32;
    static final int SMART_HITS = 64, SMART_CHECKS = 48;

    static final class Cursor {
        final FragmentSearch.Position position;
        final Set<File> seen;
        final List<Object> request;
        final int checked, skipped, batches, supplements;
        final SearchReport report;
        private final long retained;

        // Conservative estimate for the background tab budget. Compute it
        // once on the search worker, never traverse result paths on the EDT.
        long retainedBytes() { return retained; }

        Cursor(FragmentSearch.Position position, Set<File> seen, List<Object> request,
               int checked, int skipped, int batches) {
            this(position, seen, request, checked, skipped, batches, 0, null);
        }

        Cursor(FragmentSearch.Position position, Set<File> seen, List<Object> request,
               int checked, int skipped, int batches, int supplements, SearchReport report) {
            this.position = position;
            this.seen = seen;
            this.request = request;
            this.checked = checked;
            this.skipped = skipped;
            this.batches = batches;
            this.supplements = supplements;
            this.report = report;
            long bytes = 1024 + (report == null ? 0 : report.retainedBytes());
            bytes += (long)position.ids.size() / 8 + 16L * position.order.size();
            for (Map.Entry<File, String> entry : position.pending.entrySet())
                bytes += 224 + 2L * (entry.getKey().getPath().length() + entry.getValue().length());
            for (File file : seen) bytes += 176 + 2L * file.getPath().length();
            for (Object value : request) if (value instanceof String) bytes += 64 + 2L * ((String)value).length();
            retained = bytes;
        }
    }

    Cursor next;
    int effectiveMode, checked, skipped, totalChecked, totalSkipped, supplements;
    boolean supplemented;
    final SearchReport report = new SearchReport();

    static final int LIMIT = 5000;
    final List<DeskUI.Hit> hits = new ArrayList<>();
    private final Map<String, DeskUI.Hit> paths = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final BooleanSupplier cancelled;
    String note = "";
    boolean truncated;
    int missing;
    private int hitLimit = LIMIT;
    long ms;

    DeskSearch(BooleanSupplier cancelled) { this.cancelled = cancelled; }

    static String context(String text, int start, int end) {
        int left = Math.max(0, start - 9);
        int right = Math.min(text.length(), Math.max(start + 65, Math.min(start + 256, end)));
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
        if (hits.size() >= hitLimit) { truncated = true; return; }
        File file = new File(hit.path);
        try {
            if (!canRead(file)) { missing++; report.add(file, SearchReport.UNAVAILABLE); return; }
        } catch (IOException | SecurityException unavailable) {
            missing++;
            report.add(file, SearchReport.UNAVAILABLE);
            return;
        }
        long modified = file.lastModified();
        if (hit.doc != null && hit.time > 0 && modified != hit.time) {
            report.add(file, SearchReport.CHANGED);
            return;
        }
        if (filter != null && !filter.accept(file, modified, file.length())) return;
        // A filename-only hit still matches the live name. Keep the date and size in sync with filtering.
        if (hit.time != modified && (hit.time == 0 || "文件名".equals(hit.source) && hit.markup == null)) {
            hit.time = modified;
            hit.finish((file.length() + 1023) / 1024);
        }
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
        hitLimit = Math.max(1, Math.min(LIMIT, options.resultLimit));
        if (!validScope(scope)) {
            if (options.cursor != null) throw changed();
            note = "此目录不在已配置的范围内，或当前不可用";
            if (progress != null) progress.accept(100);
        } else if (effectiveMode == Config.PHRASE || effectiveMode == Config.ADVANCED) {
            if (options.cursor == null) indexed(term, stale, names, options, scope);
            boolean smart = effectiveMode == Config.PHRASE && options.smart && hitLimit == LIMIT
                    && term.length() <= FragmentSearch.MAX_LENGTH
                    && term.codePointCount(0, term.length()) >= 2 && term.codePoints().anyMatch(Character::isLetterOrDigit);
            // The floating panel may fill sparse results for a number in the middle
            // of a token. Keep ordinary instant and shared queries index-only.
            boolean quick = options.quickPanel && options.smart && effectiveMode == Config.PHRASE
                    && hits.size() < 8 && SearchQuery.infix(term);
            if ((quick || smart && (options.autoContinue || hits.size() <= SMART_HITS)) && !truncated) {
                supplemented = true;
                if (options.cursor == null && options.quick != null) {
                    checkActive();
                    options.quick.accept(new ArrayList<>(hits));
                    checkActive();
                }
                try {
                    verified(term, mode, stale, names, progress, scope, options);
                    String summary = "智能补查新增 " + supplements + " 份";
                    note = summary + (note.isEmpty() ? "" : "  ·  " + note);
                } catch (CancellationException ex) {
                    throw ex;
                } catch (Exception ex) {
                    if (options.cursor != null || hits.isEmpty()) throw ex;
                    checkActive();
                    note = "补查未完成，已保留索引结果。可改用精确片段重试";
                    truncated = true;
                }
            } else if (options.cursor != null) throw changed();
            else if (smart && !truncated) note = "索引结果较多，可改用精确片段核对原文";
        } else {
            verified(term, mode, stale, names, progress, scope, options);
        }
        checkActive();
        if (truncated && note.isEmpty()) note = "结果已达上限，请缩小检索范围";
        if (options.hanVariants && effectiveMode != Config.ADVANCED && effectiveMode != Config.REGEX
                && term.codePoints().anyMatch(FragmentSearch::han) && !SearchVariants.available())
            note += (note.isEmpty() ? "" : "  ·  ") + "系统简繁转换不可用，已按原字搜索";
        totalSkipped = Math.max(totalSkipped, report.total());
        if (missing > 0) note += (note.isEmpty() ? "" : "  ·  ") + "已跳过 " + missing + " 个失效路径，请更新索引";
        ms = (System.nanoTime() - start) / 1_000_000;
    }

    static boolean validScope(File scope) {
        if (scope == null) return true;
        try {
            return scope.isAbsolute() && scope.toPath().equals(scope.toPath().normalize()) && cfg.scoped(scope)
                    && scope.isDirectory() && scope.toPath().equals(scope.toPath().toRealPath());
        } catch (IOException | SecurityException | java.nio.file.InvalidPathException ex) { return false; }
    }

    private static IllegalArgumentException changed() {
        return new IllegalArgumentException("搜索条件已变化，请重新搜索。");
    }

    private Map<File, String> recognized(File scope, Set<String> stale, Filter filter, FragmentSearch.Needle literal) {
        if (!cfg.ocr || cache.isEmpty()) return Collections.emptyMap();
        Map<File, String> text = new LinkedHashMap<>();
        for (Map.Entry<String, String> x : cache.entrySet()) {
            checkActive();
            // Reject nonmatching OCR text in memory before probing the source file.
            if (literal != null && literal.find(x.getValue(), 0, this::checkActive) == null) continue;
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
            options.caseSensitive, options.wholeWords, supplemented, options.filterKey, options.filter != null,
            cfg.analyzer, cfg.ocr, cfg.language, cfg.pages, cfg.include, cfg.exclude,
            cfg.archives, options.hanVariants, options.idVariants, hitLimit);
        if (prev != null && !prev.request.equals(request)) throw changed();
        SearchQuery query = new SearchQuery(term, effectiveMode, options);
        Set<File> seen = prev == null ? new HashSet<>() : new HashSet<>(prev.seen);
        if (prev != null) report.include(prev.report);
        if (supplemented && prev == null) for (DeskUI.Hit hit : hits) seen.add(new File(hit.path));
        int before = hits.size();
        int batches = prev == null ? 1 : prev.batches + 1;
        int previousChecks = prev == null ? 0 : prev.checked;
        FragmentSearch.Result result = FragmentSearch.run(query, stale, hitLimit - seen.size(), cancelled, progress,
            scope, options.filter, names, supplemented ? Collections.emptyMap() : recognized(scope, stale, options.filter, null),
            prev == null ? null : prev.position, seen,
            supplemented && prev == null ? SMART_CHECKS : TOTAL_CHECKS - previousChecks, supplemented && prev == null);
        report.include(result.report);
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
        if (supplemented) supplements = (prev == null ? 0 : prev.supplements) + hits.size() - before;
        if (result.next != null) {
            if (options.quickPanel) note = "快速核验已到上限，可转入完整搜索";
            else if (seen.size() >= hitLimit) note = "结果已达 " + hitLimit + " 份，请缩小检索范围";
            else if (totalChecked >= TOTAL_CHECKS) note = "已达累计核验上限 " + TOTAL_CHECKS + " 份，请缩小范围";
            else if (batches >= BATCHES) note = "已达 " + BATCHES + " 批，请缩小范围";
            else next = new Cursor(result.next, seen, request, totalChecked, totalSkipped, batches, supplements, report);
        }
        if (totalSkipped > 0 && totalChecked == 0)
            note += (note.isEmpty() ? "" : "  ·  ") + "有 " + totalSkipped + " 份候选未核验";
    }

    // Apply the directory before collecting hits so other roots cannot consume the result limit.
    private void indexed(String term, Set<String> stale, List<String> names, Options options, File scope) throws Exception {
        Filter filter = options.filter;
        boolean phrase = effectiveMode == Config.PHRASE;
        FragmentSearch.Needle literal = !phrase ? null : new FragmentSearch.Needle(term, false, false,
            options.hanVariants, options.idVariants);
        for (String input : SearchVariants.spellings(term, phrase && options.hanVariants)) {
            checkActive();
            String q = phrase ? "\"" + input.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" : input;
            for (Object d : query(q)) {
                checkActive();
                if (hits.size() >= hitLimit) { truncated = true; break; }
                if (scope != null && !new File("" + call(d, "getPathStr")).toPath().startsWith(scope.toPath())) continue;
                DeskUI.Hit h = new DeskUI.Hit(d);
                if (FormatSupport.isArchive(h.ext) && !FormatSupport.current((String)call(d, "getParserName"))) {
                    // Encrypted, skipped or historical records may still match the physical name.
                    // Never treat their old member text, highlights or score as a current hit.
                    if (!phrase || !cfg.archives || literal.find(h.name, 0) == null) continue;
                    h.doc = null;
                    h.indexScore = 0;
                    h.source = "文件名";
                }
                if (!term.equals(input)) h.matchTerm = input;
                if (!stale.contains(h.path)) add(h, filter);
                else if (valid(h.path)) report.add(new File(h.path), SearchReport.CHANGED);
            }
            if (truncated) break;
        }
        if (effectiveMode == Config.ADVANCED || truncated) return;
        for (String row : names) {
            checkActive();
            int end = row.indexOf('\t');
            if (end < 0) continue;
            File file = new File(row.substring(0, end));
            if (scope != null && !file.toPath().startsWith(scope.toPath())) continue;
            if (hits.size() >= hitLimit) { truncated = true; break; }
            int[] range = literal.find(file.getName(), 0);
            if (range == null || stale.contains(file.getPath())) continue;
            try {
                String[] fields = row.split("\t");
                if (fields.length < 3) continue;
                DeskUI.Hit h = new DeskUI.Hit(fields[0], Long.parseLong(fields[1]), Long.parseLong(fields[2]));
                h.source = "文件名";
                h.matchTerm = file.getName().substring(range[0], range[1]);
                add(h, filter);
            } catch (NumberFormatException ignored) {}
        }
        if (truncated || hitLimit != LIMIT && hits.size() == hitLimit) return;
        if (term.indexOf('\f') >= 0) return;
        for (Map.Entry<File, String> x : recognized(scope, stale, filter, literal).entrySet()) {
            checkActive();
            int[] range = literal.find(x.getValue(), 0, this::checkActive);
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
            // The OCR preview takes priority over an index hit. Keep its
            // original spelling even if the indexed body used another form.
            if (range[1] - range[0] <= 1024) h.matchTerm = x.getValue().substring(range[0], range[1]);
            if (h.doc == null && (h.preview == null || "文件名".equals(h.source))) {
                h.source = "OCR";
                h.preview = null;
            }
        }
    }
}
