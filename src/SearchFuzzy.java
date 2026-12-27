// SPDX-License-Identifier: EPL-1.0

import java.io.IOException;
import java.util.*;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.search.PhraseQuery;

/** A single Unicode code-point edit, including adjacent transposition. */
final class SearchFuzzy {
    private final String raw;
    private final int length;
    private final int[] keys = new int[128], offsets;
    private final long[] masks = new long[128];
    private final boolean sensitive, whole;

    SearchFuzzy(String term, boolean sensitive, boolean whole) {
        this.raw = term;
        this.sensitive = sensitive;
        this.whole = whole;
        length = term.codePointCount(0, term.length());
        if (length < 3 || length > 48 || term.codePoints().filter(Character::isLetterOrDigit).count() < 3
                || term.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("近似搜索请输入 3 至 48 个字符，至少包含 3 个汉字、字母或数字。");
        offsets = new int[length + 1];
        int i = 0;
        for (int c : term.codePoints().toArray()) {
            int cp = sensitive ? c : FragmentSearch.fold(c);
            int k = key(cp);
            keys[k] = cp;
            masks[k] |= 1L << i++;
        }
    }

    private int key(int cp) {
        int i = (cp * 0x9E3779B9) >>> 25;
        while (masks[i] != 0 && keys[i] != cp) i = (i + 1) & 127;
        return i;
    }

    // One bit per matched prefix, with separate states for each text length.
    // Delay committing a partial match so "abc" is never highlighted as "ab".
    SearchMatch scan(String text, Runnable poll, boolean firstOnly) {
        SearchMatch hit = null;
        final long last = 1L << (length - 1);
        long exact = 0, same = 0, longer = 0, shorter = 0, priorStep = 0, priorMask = 0;
        int seen = 0, steps = 0, pending = 0, left = 0, right = 0, emitted = 0;
        for (int i = 0; i < text.length();) {
            if ((++steps & 1023) == 0) poll.run();
            if (Character.isWhitespace(text.charAt(i))) i = FragmentSearch.join(text, i);
            int cp = text.codePointAt(i);
            if (cp == '\f' || cp == '\n' || cp == '\r') {
                exact = same = longer = shorter = priorStep = priorMask = 0;
                seen = 0;
                i++;
                continue;
            }
            offsets[seen++ % offsets.length] = i;
            i += Character.charCount(cp);
            long mask = masks[key(sensitive ? cp : FragmentSearch.fold(cp))];
            long step = (exact << 1) | 1;
            // Keep the new character, substitute it, or transpose the previous pair.
            same = ((same << 1) & mask) | (step & ~mask) | (((priorStep & mask) << 1) & priorMask);
            longer = ((longer << 1) & mask) | exact | (seen > 1 ? mask & 1 : 0);
            exact = step & mask;
            shorter = (((shorter | step) << 1) & mask) | (exact << 1);
            priorStep = step;
            priorMask = mask;
            if (((exact | same | longer | shorter) & last) == 0) continue;
            for (int priority = 4; priority >= 1; priority--) {
                long state = priority == 4 ? exact : priority == 3 ? longer : priority == 2 ? same : shorter;
                if ((state & last) == 0) continue;
                int width = length + (priority == 3 ? 1 : priority == 1 ? -1 : 0);
                if (seen < width) continue;
                int start = offsets[(seen - width) % offsets.length];
                if (start < emitted || whole && !FragmentSearch.boundaries(text, start, i)) continue;
                if (hit == null) hit = new SearchMatch();
                if (firstOnly) { hit.add(start, i, 1); return hit; }
                if (pending > 0 && start >= right) {
                    if (!hit.add(left, right, 1)) return hit;
                    emitted = right;
                    pending = 0;
                }
                if (priority == 4) {
                    if (!hit.add(start, i, 1)) return hit;
                    emitted = i;
                    pending = 0;
                } else if (pending < priority) {
                    left = start;
                    right = i;
                    pending = priority;
                }
                break;
            }
        }
        if (pending > 0) hit.add(left, right, 1);
        return hit;
    }

    BitSet candidates(IndexReader reader, int analyzer, Runnable poll) throws IOException {
        int[] points = raw.codePoints().toArray();
        BitSet ids = new BitSet();
        if (analyzer == 0 && length <= 9 && raw.codePoints().allMatch(FragmentSearch::han)) {
            // StandardAnalyzer indexes each Han character. Removing one
            // character leaves an ordered phrase with at most one gap.
            for (int skip = 0; skip < length; skip++) {
                poll.run();
                String[] words = new String[length - 1];
                int n = 0;
                for (int i = 0; i < length; i++) if (i != skip) words[n++] = new String(points, i, 1);
                FragmentSearch.collect(reader, new PhraseQuery(1, "content", words), poll, ids);
            }
            return ids;
        }
        if (analyzer == 0 && length <= 11 && raw.matches("[a-zA-Z0-9]+"))
            return FragmentSearch.Plan.shortWord(reader, () -> { poll.run(); return false; }, raw);
        // A single edit can affect at most two of three nonempty anchors.
        // Query their union, then verify the exact edit against the source.
        int letters = (int)raw.codePoints().filter(Character::isLetterOrDigit).count();
        FragmentSearch.Plan[] plans = new FragmentSearch.Plan[3];
        int at = 0;
        for (int part = 0; part < 3; part++) {
            int end = at, needed = (letters + 2 - part) / (3 - part);
            while (end < length && needed > 0) {
                if (Character.isLetterOrDigit(points[end])) { needed--; letters--; }
                end++;
            }
            plans[part] = new FragmentSearch.Plan(new String(points, at, end - at), analyzer);
            at = end;
        }
        return FragmentSearch.Plan.union(reader, () -> { poll.run(); return false; }, plans);
    }
}
