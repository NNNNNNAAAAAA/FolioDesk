// SPDX-License-Identifier: EPL-1.0

import java.util.*;

/** Stable order. Compute the score once, without touching a file or invoking a parser. */
final class SearchRank {
    private SearchRank() {}

    static void sort(List<DeskUI.Hit> display, String term) {
        String key = term == null ? "" : term.trim().toLowerCase(Locale.ROOT);
        boolean model = SearchVariants.number(key);
        IdentityHashMap<DeskUI.Hit, Integer> scores = new IdentityHashMap<>();
        for (DeskUI.Hit h : display) scores.put(h, score(h, key, model));
        display.sort((a, b) -> Integer.compare(scores.get(b), scores.get(a)));
    }

    private static boolean separator(int cp) {
        return !Character.isLetterOrDigit(cp) || FragmentSearch.han(cp);
    }

    private static boolean continuation(String name, int at, int end, int dot) {
        return at > 1 && SearchVariants.separator(name.charAt(at - 1)) && SearchVariants.part(name.charAt(at - 2))
                || end != dot && end + 1 < name.length() && SearchVariants.separator(name.charAt(end))
                    && SearchVariants.part(name.charAt(end + 1));
    }

    private static int title(String name, String key, boolean model) {
        if (key.isEmpty()) return 0;
        int dot = name.lastIndexOf('.');
        if (name.equals(key) || dot > 0 && dot == key.length() && name.startsWith(key)) return 1800;
        int at = name.indexOf(key);
        if (at < 0) return 0;
        // Prefer a complete model number ("AB-12 报价") over a longer,
        // unrelated model that happens to start the same way ("AB-123").
        int best = at == 0 ? 1080 : 880;
        for (; at >= 0; at = name.indexOf(key, at + 1)) {
            int end = at + key.length();
            if (model && continuation(name, at, end, dot)) continue;
            if ((at == 0 || separator(name.codePointBefore(at)))
                    && (end == name.length() || separator(name.codePointAt(end))))
                return at == 0 ? 1540 : 1320;
        }
        return best;
    }

    private static int score(DeskUI.Hit h, String key, boolean model) {
        String name = h.name.toLowerCase(Locale.ROOT);
        int n = title(name, key, model);
        boolean exact = !key.isEmpty() && key.equalsIgnoreCase(h.matchTerm);
        boolean filename = h.markup != null && h.markup.filename || "文件名".equals(h.source);
        boolean literal = h.markup != null ? h.markup.literal : h.doc != null || filename || h.ocrMatch;
        // Use the spelling already identified on the worker. Never load a
        // conversion table, open files or query the index on Swing's EDT.
        if (!exact && h.matchTerm != null && !h.matchTerm.isEmpty() && !key.isEmpty()
                && (filename || h.doc != null)) {
            int alt = title(name, h.matchTerm.toLowerCase(Locale.ROOT), model);
            if (alt > 0) n = Math.max(n, literal ? alt - 190 : 430 + (alt / 25));
        }
        if (n == 0) n = exact ? 600 : literal ? 440 : filename ? 360 : 160;
        // A bounded, logarithmic frequency bonus lets early matches and
        // repeated evidence break ties without overwhelming title quality.
        if (h.markup != null && !h.markup.positions.isEmpty()) {
            int offset = h.markup.positions.get(0);
            n += offset == 0 ? 40 : offset < 100 ? 30 : offset < 1000 ? 16 : 4;
            n += Math.min(20, 4 * Math.max(0, Integer.bitCount(h.markup.mask) - 1));
        }
        if (h.indexScore > 0) n += Math.min(100, h.indexScore) * 3 / 4;
        if (h.matchCount > 0) n += Math.min(90, (32 - Integer.numberOfLeadingZeros(h.matchCount)) * 8);
        if (h.countComplete) n += 6;
        return n;
    }
}
