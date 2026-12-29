// SPDX-License-Identifier: EPL-1.0
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.TreeSet;

/** A single OCR job. The automatic prefix may stop at EOF, explicit page numbers must all exist. */
final class OcrPages {
    static final int LIMIT = 10, LAST = 99999;
    final int[] numbers;
    final boolean explicit;
    final String label;

    private OcrPages(int[] numbers, boolean explicit) {
        this.numbers = numbers;
        this.explicit = explicit;
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < numbers.length && numbers[i] > 0; i++) {
            if (i > 0) text.append(',');
            int first = numbers[i];
            text.append(first);
            while (i + 1 < numbers.length && numbers[i + 1] == numbers[i] + 1) i++;
            if (first != numbers[i]) text.append('-').append(numbers[i]);
        }
        label = text.toString();
    }

    static boolean pdf(File file) {
        return file.getName().toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    // Both queues operate on physical pages. Keep gaps in a manual selection
    // and never re-read an already checked page, including a known blank.
    static OcrPages missing(OcrText known, int first, int last) {
        int[] work = new int[LIMIT];
        int n = 0;
        if (known != null && known.total > 0) last = Math.min(last, known.total);
        for (int page = first; page <= last && n < LIMIT; page++)
            if (known == null || !known.contains(page)) work[n++] = page;
        return n == 0 ? null : new OcrPages(Arrays.copyOf(work, n), true);
    }

    OcrPages first(int count) {
        return count == numbers.length ? this : new OcrPages(Arrays.copyOf(numbers, count), true);
    }

    static OcrPages parse(File file, String selection, int prefix) throws IOException {
        String s = selection == null ? "" : selection.trim();
        if (!pdf(file)) {
            if (!s.isEmpty()) throw new IOException("仅 PDF 支持指定页码。");
            return new OcrPages(new int[]{0}, false);
        }
        if (s.isEmpty()) {
            if (prefix < 1 || prefix > LIMIT) throw invalid();
            int[] pages = new int[prefix];
            for (int i = 0; i < prefix; i++) pages[i] = i + 1;
            return new OcrPages(pages, false);
        }
        if (s.length() > 128) throw invalid();
        s = s.replace('，', ',').replace('、', ',').replace('–', '-').replace('—', '-').replace('－', '-');
        TreeSet<Integer> set = new TreeSet<>();
        for (String part : s.split(",", -1)) {
            String[] ends = part.trim().split("-", -1);
            if (ends.length > 2) throw invalid();
            int start = number(ends[0]), end = number(ends[ends.length - 1]);
            if (end < start) throw invalid();
            if (end - start >= LIMIT) throw tooMany();
            for (int n = start; n <= end; n++) if (set.add(n) && set.size() > LIMIT) throw tooMany();
        }
        return new OcrPages(set.stream().mapToInt(Integer::intValue).toArray(), true);
    }

    private static int number(String value) throws IOException {
        String s = value.trim();
        if (!s.matches("[0-9]{1,5}")) throw invalid();
        int n = Integer.parseInt(s);
        if (n < 1 || n > LAST) throw invalid();
        return n;
    }

    private static IOException invalid() {
        return new IOException("页码须在 1 至 99999 之间，范围从小到大，例如 2,4-6。");
    }

    private static IOException tooMany() {
        return new IOException("每次最多识别 10 个不同的 PDF 页。");
    }
}
