// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** Collect and deduplicate all search sources on the same worker as the index. */
final class DeskSearch extends DeskLibrary {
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
        if (cancelled.getAsBoolean()) throw new CancellationException();
    }

    private void add(DeskUI.Hit hit) {
        if (paths.containsKey(hit.path) || !valid(hit.path)) return;
        if (hits.size() >= LIMIT) { truncated = true; return; }
        if (!new File(hit.path).isFile()) { missing++; return; }
        paths.put(hit.path, hit);
        hits.add(hit);
    }

    void run(String term, int mode, Set<String> stale, List<String> names, IntConsumer progress) throws Exception {
        run(term, mode, stale, names, progress, null);
    }

    void run(String term, int mode, Set<String> stale, List<String> names, IntConsumer progress,
             File scope) throws Exception {
        if (mode != Config.FRAGMENT) scope = null;
        long start = System.nanoTime();
        checkActive();
        if (mode == Config.FRAGMENT) {
            FragmentSearch.Result result = FragmentSearch.search(term, stale, LIMIT, cancelled, progress, scope);
            truncated = result.truncated;
            note = result.note == null ? "" : result.note;
            if (result.skipped > 0) note += (note.isEmpty() ? "" : "  ·  ") + "有 " + result.skipped + " 份候选未核验";
            for (FragmentSearch.Match match : result.matches) {
                checkActive();
                DeskUI.Hit h = new DeskUI.Hit(match.path, match.time, match.kb);
                h.preview = match.preview;
                if (!match.filename) h.inline = context(match.preview, match.start, match.end);
                h.source = match.filename ? "文件名" : "原文片段";
                add(h);
            }
        } else {
            String q = mode == Config.PHRASE ? "\"" + term.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" : term;
            for (Object d : query(q)) {
                checkActive();
                if (hits.size() >= LIMIT) { truncated = true; break; }
                DeskUI.Hit h = new DeskUI.Hit(d);
                if (!stale.contains(h.path)) add(h);
            }
        }
        checkActive();
        if (mode != Config.ADVANCED) {
            for (String row : names) {
                checkActive();
                int end = row.indexOf('\t');
                if (end < 0) continue;
                File file = new File(row.substring(0, end));
                if (scope != null && !file.toPath().startsWith(scope.toPath())) continue;
                if (hits.size() >= LIMIT) { truncated = true; break; }
                if (!FragmentSearch.contains(file.getName(), term)) continue;
                try {
                    String[] fields = row.split("\t");
                    if (fields.length < 3) continue;
                    DeskUI.Hit h = new DeskUI.Hit(fields[0], Long.parseLong(fields[1]), Long.parseLong(fields[2]));
                    h.source = "文件名";
                    add(h);
                } catch (NumberFormatException ignored) {}
            }
            if (cfg.ocr) {
                for (Map.Entry<String, String> x : cache.entrySet()) {
                    checkActive();
                    String[] parts = x.getKey().split("\t", 5);
                    if (parts.length != 5) continue;
                    File f = new File(parts[4]);
                    if (scope != null && !f.toPath().startsWith(scope.toPath())) continue;
                    int[] match = FragmentSearch.find(x.getValue(), term, 0);
                    if (match == null) continue;
                    if (!valid(parts[4]) || !x.getKey().equals(id(f)) || !f.isFile()) continue;
                    DeskUI.Hit hit = paths.get(f.getPath());
                    if (hit == null) {
                        hit = new DeskUI.Hit(f.getPath(), f.lastModified(), (f.length() + 1023) / 1024);
                        add(hit);
                    }
                    hit.ocrMatch = true;
                    if (hit.inline == null) hit.inline = context(x.getValue(), match[0], match[1]);
                    if (hit.doc == null && (hit.preview == null || "文件名".equals(hit.source))) {
                        hit.source = "OCR";
                        hit.preview = null;
                    }
                }
            }
        }
        checkActive();
        if (truncated && note.isEmpty()) note = "结果已达上限，请缩小检索范围";
        if (missing > 0) note += (note.isEmpty() ? "" : "  ·  ") + "已跳过 " + missing + " 个失效路径，请更新索引";
        ms = (System.nanoTime() - start) / 1_000_000;
    }
}
