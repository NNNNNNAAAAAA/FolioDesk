// SPDX-License-Identifier: EPL-1.0

import java.util.*;

/** Stable order. Compute the score once, without touching a file or invoking a parser. */
final class SearchRank {
    private SearchRank() {}

    static void sort(List<DeskUI.Hit> display, String term) {
        String key = term == null ? "" : term.trim().toLowerCase(Locale.ROOT);
        IdentityHashMap<DeskUI.Hit, Integer> scores = new IdentityHashMap<>();
        for (DeskUI.Hit h : display) scores.put(h, score(h, key));
        display.sort((a, b) -> Integer.compare(scores.get(b), scores.get(a)));
    }

    private static int score(DeskUI.Hit h, String key) {
        String name = h.name.toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        int n = 0;
        if (!key.isEmpty()) {
            if (name.equals(key) || stem.equals(key)) n += 1200;
            else if (name.startsWith(key)) n += 820;
            else if (name.contains(key)) n += 630;
            else if (h.markup != null && h.markup.filename) n += 540;
        }
        // Keep exact spellings ahead of a one-edit match. The UI can resolve
        // additional counts during preview; ties keep the current index order.
        if (h.markup != null && !h.markup.positions.isEmpty()) {
            int offset = h.markup.positions.get(0);
            n += offset == 0 ? 110 : offset < 100 ? 80 : offset < 1000 ? 40 : 10;
            if (key.equalsIgnoreCase(h.matchTerm)) n += 50;
        }
        if (h.matchCount > 0) n += (32 - Integer.numberOfLeadingZeros(h.matchCount)) * 16;
        if (h.countComplete) n += 10;
        return n;
    }
}
