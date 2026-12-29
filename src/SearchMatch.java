// SPDX-License-Identifier: EPL-1.0

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Counts on one source, indexed by UTF-16 offsets. Never retain the full document. */
final class SearchMatch {
    private static final int MARKS = 250, COUNT = 10000, CHARS = 2400;
    String text, first;
    int count, page, mask;
    boolean complete = true, filename, ocr, literal;
    final List<int[]> ranges = new ArrayList<>();
    final List<Integer> positions = new ArrayList<>();
    private int firstStart = Integer.MAX_VALUE, firstEnd;
    private static final Comparator<int[]> ORDER = Comparator.comparingInt(a -> a[0]);

    boolean add(int start, int end, int bit) {
        mask |= bit;
        if (count == COUNT) { complete = false; return false; }
        count++;
        if (start < firstStart) {
            firstStart = start;
            firstEnd = end;
        }
        // Multiple terms are scanned separately. Retain the earliest positions
        // in document order, even when the first term alone filled the budget.
        if (ranges.size() < MARKS) {
            ranges.add(new int[]{start, end});
            if (ranges.size() == MARKS) ranges.sort(ORDER);
        } else if (start < ranges.get(MARKS - 1)[0]) {
            int[] range = {start, end};
            int slot = java.util.Collections.binarySearch(ranges, range, ORDER);
            ranges.remove(MARKS - 1);
            ranges.add(slot < 0 ? -1 - slot : slot, range);
        }
        return true;
    }

    void finish(String body) {
        ranges.sort(ORDER);
        for (int[] range : ranges) positions.add(range[0]);
        first = firstEnd - firstStart <= 256 ? body.substring(firstStart, firstEnd) : "";
        if (body.length() <= CHARS) { text = body; return; }

        // Show one continuous passage for clustered hits. When hits are far
        // apart, include separate passages, still within the same total budget.
        boolean dispersed = ranges.get(ranges.size() - 1)[0] - firstStart > CHARS - 400;
        int before = dispersed ? 52 : 360;
        StringBuilder out = new StringBuilder(CHARS);
        int i = 0;
        while (i < ranges.size() && out.length() < CHARS - before - 8) {
            int left = Math.max(0, ranges.get(i)[0] - before);
            if (left > 0 && Character.isLowSurrogate(body.charAt(left))) --left;
            if (i > 0) out.append("\n…\n");
            else if (left > 0) out.append('…');
            int shift = out.length() - left;
            int ceiling = Math.min(body.length(), left + CHARS - 1 - out.length());
            int right = ceiling;
            if (dispersed) {
                right = Math.min(ceiling, ranges.get(i)[1] + 108);
                for (int k = i + 1; k < ranges.size() && right < ceiling; k++) {
                    if (ranges.get(k)[0] - before > right) break;
                    right = Math.min(ceiling, Math.max(right, ranges.get(k)[1] + 108));
                }
            }
            if (right < body.length() && Character.isLowSurrogate(body.charAt(right))) --right;
            out.append(body, left, right);
            while (i < ranges.size() && ranges.get(i)[0] < right) {
                int[] range = ranges.get(i++);
                range[0] += shift;
                range[1] = Math.min(range[1], right) + shift;
            }
            if (right == body.length()) break;
            if (i == ranges.size() || out.length() >= CHARS - before - 8) out.append('…');
        }
        ranges.subList(i, ranges.size()).clear();
        text = out.toString();
    }
}
