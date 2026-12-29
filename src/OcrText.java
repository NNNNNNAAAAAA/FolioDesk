// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.util.*;

/** One cache record per file version and language. A sparse page list avoids empty placeholder pages. */
final class OcrText {
    static final int MAX_PAGES = 512, MAX_CHARS = 512 * 1024;
    // Zero for older caches and manual requests with an unknown page count.
    final int total;
    final String key, text;
    private final int[] pages;
    private final int covered; // a successful prefix request may have stopped at EOF

    private OcrText(String key, String text, int[] pages, int covered) {
        this(key, text, pages, covered, 0);
    }

    private OcrText(String key, String text, int[] pages, int covered, int total) {
        this.key = key;
        this.text = text;
        this.pages = pages;
        this.covered = covered;
        this.total = total;
    }

    static String keyWith(String key, String descriptor) {
        int start = key.indexOf('\t') + 1;
        return key.substring(0, start) + descriptor + key.substring(key.indexOf('\t', start));
    }

    // Small entries keep their old DataOutput.writeUTF representation. Larger
    // per-file results are bounded sequences of UTF chunks within one gzip member.
    void write(DataOutputStream out) throws IOException {
        if (text.length() <= OcrWorker.MAX_TEXT) {
            out.writeUTF(key);
            out.writeUTF(text);
            return;
        }
        out.writeUTF(keyWith(key, "~" + key.split("\t", 3)[1]));
        out.writeInt(text.length());
        for (int i = 0; i < text.length(); i += OcrWorker.MAX_TEXT)
            out.writeUTF(text.substring(i, Math.min(i + OcrWorker.MAX_TEXT, text.length())));
    }

    static String readValue(DataInputStream in, String[] fields) throws IOException {
        if (!fields[1].startsWith("~")) {
            String value = in.readUTF();
            if (value.length() > OcrWorker.MAX_TEXT) throw invalid();
            return value;
        }
        int length = in.readInt();
        if (length <= OcrWorker.MAX_TEXT || length > MAX_CHARS || !OcrPages.pdf(new File(fields[4])))
            throw invalid();
        StringBuilder text = new StringBuilder(length);
        while (text.length() < length) {
            String part = in.readUTF();
            if (part.length() != Math.min(OcrWorker.MAX_TEXT, length - text.length())) throw invalid();
            text.append(part);
        }
        fields[1] = fields[1].substring(1);
        return text.toString();
    }

    static OcrText decode(String[] fields, String key, String text) throws IOException {
        boolean pdf = OcrPages.pdf(new File(fields[4]));
        if (text.length() > MAX_CHARS) throw invalid();
        int count = 1, line = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\f') { count++; line = 0; }
            else if (++line > OcrWorker.MAX_TEXT) throw invalid();
        }
        if (count > MAX_PAGES || (!pdf && count > 1)) throw invalid();
        int[] pages = new int[count];
        int covered, total = 0;
        String spec = fields[1];
        int slash = spec.indexOf('/');
        if (slash >= 0) {
            if (!pdf || !spec.startsWith("@") || !spec.substring(slash + 1).matches("[1-9][0-9]{0,8}")) throw invalid();
            total = Integer.parseInt(spec.substring(slash + 1));
            spec = spec.substring(0, slash);
        }
        if (spec.matches("[1-9]|10")) {
            covered = Integer.parseInt(spec);
            if (count > covered) throw invalid();
            // The oldest multi-page caches flattened line and page breaks.
            // Keep them searchable, but never invent a PDF page number.
            if (pdf && (covered == 1 || count > 1))
                for (int i = 0; i < count; i++) pages[i] = i + 1;
        } else {
            int colon = spec.indexOf(':');
            if (!pdf || !spec.startsWith("@") || colon < 2 || colon > 3
                    || !spec.substring(1, colon).matches("[0-9]|10")) throw invalid();
            covered = Integer.parseInt(spec.substring(1, colon));
            String[] ids = spec.substring(colon + 1).split(",", MAX_PAGES + 1);
            if (ids.length != count) throw invalid();
            for (int i = 0; i < ids.length; i++) {
                if (!ids[i].matches("0|[1-9][0-9]{0,4}")) throw invalid();
                pages[i] = Integer.parseInt(ids[i]);
                if (total > 0 && pages[i] > total) throw invalid();
                if (pages[i] == 0 ? i != count - 1 : i > 0 && pages[i] <= pages[i - 1]) throw invalid();
            }
        }
        return new OcrText(key, text, pages, covered, total);
    }

    private static IOException invalid() { return new IOException("OCR 缓存页码无效"); }

    static OcrText create(String key, String value, OcrPages request) throws IOException {
        if (value.length() > OcrWorker.MAX_TEXT) throw invalid();
        if (request.numbers[0] == 0) return new OcrText(key, value, new int[]{0}, 1);
        int n = value.split("\f", -1).length;
        if (n > request.numbers.length || (request.explicit && n != request.numbers.length)) throw invalid();
        return encode(key, value, Arrays.copyOf(request.numbers, n), request.explicit ? 0 : request.numbers.length, 0);
    }

    OcrText withTotal(String key, int count) throws IOException {
        if (count < 1 || count > 999999999 || (total > 0 && count != total)) throw invalid();
        return encode(key, text, pages, covered, count);
    }

    private static OcrText encode(String key, String value, int[] pages, int covered, int total) throws IOException {
        if (pages.length > MAX_PAGES || value.length() > MAX_CHARS)
            throw new IOException("此文件的 OCR 缓存超过 524,288 字或 512 页，已保留原结果。");
        if (total > 0) for (int page : pages) if (page > total) throw invalid();
        // Keep ordinary prefix refreshes readable by older versions too. They
        // cannot distinguish a single page from flattened multi-page text.
        if (total == 0 && covered >= pages.length && (pages.length > 1 || covered == 1)
                && hasPrefix(pages, pages.length))
            return new OcrText(keyWith(key, Integer.toString(covered)), value, pages, covered);
        StringJoiner ids = new StringJoiner(",");
        for (int page : pages) ids.add(Integer.toString(page));
        String spec = "@" + covered + ":" + ids + (total == 0 ? "" : "/" + total);
        return new OcrText(keyWith(key, spec), value, pages, covered, total);
    }

    OcrText merge(OcrText newer, boolean protect) throws IOException {
        return merge(newer, protect, false);
    }

    // Compatible auto-mode reads do not modify either record. A missing
    // reading in one language must not hide a non-empty page from another.
    OcrText overlay(OcrText newer) throws IOException {
        return merge(newer, false, true);
    }

    private OcrText merge(OcrText newer, boolean protect, boolean visible) throws IOException {
        if (total > 0 && newer.total > 0 && total != newer.total) throw invalid();
        String[] parts = text.split("\f", -1);
        Map<Integer, String> byPage = new TreeMap<>();
        for (int i = 0; i < pages.length; i++) byPage.put(pages[i], parts[i]);
        // A complete refresh replaces an ambiguous old record. A single
        // explicitly selected page cannot safely replace that entire record.
        if (byPage.containsKey(0) && newer.pages[0] != 0 && newer.covered >= covered && newer.covered > 0) {
            if (protect && newer.text.trim().isEmpty() && !text.trim().isEmpty()) throw empty();
            if (!visible || !newer.text.trim().isEmpty()) byPage.remove(0);
        }
        String[] inserted = newer.text.split("\f", -1);
        for (int i = 0; i < newer.pages.length; i++) {
            String previous = byPage.get(newer.pages[i]);
            if (previous != null && !previous.trim().isEmpty() && inserted[i].trim().isEmpty()) {
                if (protect) throw empty();
                if (visible) continue;
            }
            byPage.put(newer.pages[i], inserted[i]);
        }
        if (byPage.size() == 1 && byPage.containsKey(0))
            return visible && newer.text.trim().isEmpty() && !text.trim().isEmpty() ? this : newer;
        String unknown = byPage.remove(0);
        int[] numbers = new int[byPage.size() + (unknown == null ? 0 : 1)];
        int index = 0;
        for (int n : byPage.keySet()) numbers[index++] = n;
        StringJoiner merged = new StringJoiner("\f");
        for (String segment : byPage.values()) merged.add(segment);
        if (unknown != null) merged.add(unknown);
        return encode(newer.key, merged.toString(), numbers, Math.max(covered, newer.covered),
                newer.total > 0 ? newer.total : total);
    }

    private static IOException empty() {
        return new IOException("该页未识别到文字，已保留原 OCR 结果。");
    }

    int page(int index) {
        return index >= 0 && index < pages.length ? pages[index] : 0;
    }

    boolean contains(int number) {
        // A legacy page with unknown position is stored last as zero.
        int end = pages.length - (pages[pages.length - 1] == 0 ? 1 : 0);
        return Arrays.binarySearch(pages, 0, end, number) >= 0;
    }

    private static boolean hasPrefix(int[] pages, int n) {
        if (pages.length < n) return false;
        for (int i = 0; i < n; i++) if (pages[i] != i + 1) return false;
        return true;
    }

    boolean covers(int n) {
        return covered >= n || hasPrefix(pages, total > 0 ? Math.min(n, total) : n);
    }

    /** First missing physical page, including holes in a manual selection. */
    int nextPage(int limit) {
        int wanted = total > 0 ? Math.min(total, limit) : limit;
        int p = 1;
        for (int page : pages) {
            if (page != p) break;
            p++;
        }
        return p > wanted ? -1 : p;
    }

    int counted(int limit) {
        int n = 0;
        for (int page : pages) if (page > 0 && page <= limit) n++;
        return n;
    }

    String prefix(int n) {
        if (!hasPrefix(pages, n)) return null;
        if (n == pages.length) return text;
        int end = -1;
        for (int i = 0; i < n; i++) end = text.indexOf('\f', end + 1);
        return text.substring(0, end);
    }

    OcrView view(String term) {
        if (term != null && !term.isEmpty()) {
            int[] range = DeskLibrary.findOcr(text, term);
            if (range != null) {
                int index = 0, start = 0;
                for (int i = 0; i < range[0]; i++) if (text.charAt(i) == '\f') {
                    index++;
                    start = i + 1;
                }
                int end = text.indexOf('\f', start);
                return new OcrView(text.substring(start, end < 0 ? text.length() : end), page(index));
            }
        }
        return new OcrView(text, 0);
    }
}
