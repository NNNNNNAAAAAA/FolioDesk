// SPDX-License-Identifier: EPL-1.0

import java.util.*;

/** One page of measured OCR words. No bitmaps, cross-page history or on-disk models. */
final class OcrFusion {
    private static final int LIMIT = 5000;

    static final class Word {
        final int row, left, top, right, bottom;
        final String text;
        private final boolean corroborated;
        Word(int row, int left, int top, int right, int bottom, String text) {
            this(row, left, top, right, bottom, text, false);
        }
        private Word(int row, int left, int top, int right, int bottom, String text, boolean corroborated) {
            this.row = row;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.text = text;
            this.corroborated = corroborated;
        }
    }

    // Shared business vocabulary (EUR, PDF, ID, etc.) is intentionally inconclusive.
    private static final Set<String> EN = vocabulary(
            "the of and for with this that are from your please have not our you will is " +
            "hello world english quick brown fox sample document page file number welcome " +
            "invoice payment due price total tax amount quantity unit shipment shipping delivery " +
            "purchase order date customer name address product model item description reference " +
            "quality inspection report contract terms account bank receipt supplier goods company");
    private static final Set<String> DE = vocabulary(
            "der die das den dem des ein eine einer einen einem eines und oder aber ist sind " +
            "von zum zur mit auf aus bei nach nicht bitte wir sie ihr ihre wird haben wurde " +
            "hallo welt guten morgen danke vielen hier dies diese dieser dieses " +
            "deutsch deutsche deutscher deutschen seite dokument beispiel datei sprache " +
            "rechnung rechnungsnummer zahlung preis gesamt betrag menge artikel artikelnummer " +
            "lieferung lieferschein lieferdatum bestellung auftrag bestellnummer versand datum " +
            "kunde kunden kundennummer anschrift adresse produkt nummer bezeichnung " +
            "bericht vertrag angebot bankverbindung summe gesamtbetrag netto brutto gmbh");

    private static Set<String> vocabulary(String terms) {
        return new HashSet<>(Arrays.asList(terms.split(" ")));
    }

    private static boolean han(int cp) {
        return Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
    }

    private static boolean german(String token) {
        return DE.contains(token) || token.indexOf('ä') >= 0 || token.indexOf('ö') >= 0
                || token.indexOf('ü') >= 0 || token.indexOf('ß') >= 0
                || token.endsWith("ung") && token.length() > 7 || token.endsWith("nummer")
                || token.endsWith("rechnung") || token.endsWith("schein") || token.endsWith("datum");
    }

    /** Script plus lexical hints, not a confidence score. A bare part number has no language. */
    static String detect(List<Word> words) {
        boolean en = false, de = false;
        int chinese = 0, latin = 0;
        for (Word word : words) {
            String s = word.text;
            for (int i = 0; i < s.length();) {
                int start = i, cp = s.codePointAt(i);
                i += Character.charCount(cp);
                if (han(cp)) { if (cp != '一' || s.length() > 1) chinese++; continue; }
                if (Character.UnicodeScript.of(cp) != Character.UnicodeScript.LATIN) continue;
                while (i < s.length() && Character.UnicodeScript.of(s.codePointAt(i))
                        == Character.UnicodeScript.LATIN) i += Character.charCount(s.codePointAt(i));
                if (i - start < 2 || i < s.length() && Character.isDigit(s.charAt(i))
                        || start > 0 && Character.isDigit(s.charAt(start - 1))) continue;
                String raw = s.substring(start, i);
                String token = raw.toLowerCase(Locale.ROOT);
                en |= EN.contains(token);
                de |= german(token);
                if (token.length() >= 3 && !token.equals("eur") && !token.equals("usd")
                        && !token.equals("pdf") && !token.equals("sku")
                        && !raw.equals(raw.toUpperCase(Locale.ROOT))) latin++;
            }
        }
        if (!de && latin >= 2) en = true;
        boolean zh = chinese >= 2 || chinese == 1 && !en && !de;
        if (en && de) return zh ? "zh-en-de" : "en-de";
        if (en) return zh ? "zh-en" : "en";
        if (de) return zh ? "zh-de" : "de";
        return zh ? "zh" : "unknown";
    }

    private static List<Word> pass(Map<String,List<Word>> passes, String language) {
        List<Word> words = passes.get(language);
        if (words == null) return Collections.emptyList();
        if (words.size() > LIMIT) throw new IllegalArgumentException("OCR 词框过多");
        return words;
    }

    static List<Word> merge(Map<String,List<Word>> passes) {
        List<Word> zh = pass(passes, "zh-Hans-CN");
        List<Word> latin = overlay(pass(passes, "en-US"), pass(passes, "de-DE"), false);
        return overlay(zh, latin, true);
    }

    private static final class Line {
        final ArrayList<Word> words = new ArrayList<>(), incoming = new ArrayList<>();
        int left = Integer.MAX_VALUE, top = Integer.MAX_VALUE, right, bottom, slot;
        int firstWidth, lastWidth;

        void add(Word w) {
            words.add(w);
            int width = (w.right - w.left) / Math.max(1, w.text.length());
            if (w.left < left) { left = w.left; firstWidth = width; }
            if (w.right > right) { right = w.right; lastWidth = width; }
            top = Math.min(top, w.top);
            bottom = Math.max(bottom, w.bottom);
        }

        int middle() { return (top + bottom) / 2; }
        int height() { return bottom - top; }

        // A label and its value can be missing from opposite readings. Only
        // bridge an ordinary word space, never a large gap between columns.
        boolean adjacent(Line other) {
            if (right <= other.left) return 2 * (other.left - right) <= lastWidth + other.firstWidth;
            return 2 * (left - other.right) <= firstWidth + other.lastWidth;
        }
    }

    private static List<Line> lines(List<Word> words) {
        List<Line> rows = new ArrayList<>();
        Line current = null;
        int last = -1;
        for (Word word : words) {
            if (current == null || last != word.row) {
                current = new Line();
                current.slot = rows.size();
                rows.add(current);
                last = word.row;
            }
            current.add(word);
        }
        return rows;
    }

    private static int first(List<Line> rows, int y) {
        int lo = 0, hi = rows.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (rows.get(mid).middle() < y) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    // Row numbers are local to each OCR pass. Locate lines by measured position, splitting
    // a second reading across columns if the engine reported them as a single long line.
    private static List<Word> overlay(List<Word> base, List<Word> other, boolean chinese) {
        if (base.isEmpty()) return other;
        if (other.isEmpty()) return base;
        List<Line> output = lines(base), sorted = new ArrayList<>(output);
        sorted.sort(Comparator.comparingInt(Line::middle).thenComparingInt(line -> line.left));
        int budget = LIMIT * 100;
        for (Line line : lines(other)) {
            int start = first(sorted, line.top);
            List<Line> candidates = new ArrayList<>();
            Line neighbor = null;
            for (int i = start; i < sorted.size(); i++) {
                Line a = sorted.get(i);
                if (a.middle() > line.bottom) break;
                if (--budget < 0) throw new IllegalArgumentException("OCR 词框重叠过多");
                if (2 * Math.abs(a.middle() - line.middle()) > Math.max(line.height(), a.height())) continue;
                if (a.left < line.right && line.left < a.right) candidates.add(a);
                else if (a.adjacent(line)) neighbor = a;
            }
            if (candidates.isEmpty() && neighbor != null) candidates.add(neighbor);
            if (candidates.isEmpty()) {
                // Add a previously missed line without reordering the primary reading.
                int i = first(sorted, line.middle());
                while (i < sorted.size() && sorted.get(i).middle() == line.middle()
                        && sorted.get(i).left < line.left) {
                    if (--budget < 0) throw new IllegalArgumentException("OCR 词框重叠过多");
                    i++;
                }
                line.slot = i == sorted.size() ? sorted.size() : sorted.get(i).slot;
                output.add(line);
            } else {
                for (Word w : line.words) {
                    Line best = null;
                    int score = Integer.MIN_VALUE;
                    for (Line a : candidates) {
                        if (--budget < 0) throw new IllegalArgumentException("OCR 词框重叠过多");
                        int overlap = Math.min(w.right, a.right) - Math.max(w.left, a.left);
                        int value = overlap - Math.abs(a.middle() - line.middle());
                        if (value > score) { score = value; best = a; }
                    }
                    best.incoming.add(w);
                }
            }
        }
        output.sort(Comparator.comparingInt((Line line) -> line.slot)
                .thenComparingInt(line -> line.middle()).thenComparingInt(line -> line.left));
        List<Word> result = new ArrayList<>();
        int row = 0;
        for (Line line : output) {
            List<Word> chosen = line.incoming.isEmpty() ? line.words : align(line, chinese);
            if (result.size() + chosen.size() > LIMIT) throw new IllegalArgumentException("OCR 词框过多");
            for (Word w : chosen)
                result.add(new Word(row, w.left, w.top, w.right, w.bottom, w.text, w.corroborated));
            row++;
        }
        return result;
    }

    private static boolean overlaps(Word a, Word b) {
        int dx = Math.min(a.right, b.right) - Math.max(a.left, b.left);
        int dy = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
        return 2 * dx >= Math.min(a.right - a.left, b.right - b.left)
                && 2 * dy >= Math.min(a.bottom - a.top, b.bottom - b.top);
    }

    private static boolean sameBox(Word a, Word b) {
        int dx = Math.min(a.right, b.right) - Math.max(a.left, b.left);
        int dy = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
        return 10 * dx >= 9 * Math.max(a.right - a.left, b.right - b.left)
                && 5 * dy >= 4 * Math.max(a.bottom - a.top, b.bottom - b.top);
    }

    // A very thin measured dash between a capital prefix and a matching Latin
    // numeric reading is sometimes returned as a full Han character. Never
    // infer a missing digit or close the gap between two separate numbers.
    private static List<Word> codes(List<Word> words, List<Word> latin) {
        List<Word> result = new ArrayList<>();
        int j = 0;
        for (int i = 0; i < words.size(); i++) {
            Word a = words.get(i);
            if (i + 2 < words.size() && words.get(i + 1).text.equals("一")) {
                Word dash = words.get(i + 1), n = words.get(i + 2);
                int height = Math.min(a.bottom - a.top, n.bottom - n.top);
                int width = dash.right - dash.left;
                while (j < latin.size() && latin.get(j).right <= n.left) j++;
                if (j < latin.size() && overlaps(n, latin.get(j)) && a.text.matches("[A-Z]{2,6}")
                        && n.text.matches("[0-9]{2,12}") && 5 * (dash.bottom - dash.top) <= height
                        && dash.top > Math.max(a.top, n.top) && dash.bottom < Math.min(a.bottom, n.bottom)
                        && dash.left >= a.right && dash.left - a.right <= width
                        && n.left >= dash.right && n.left - dash.right <= width) {
                    Word end = n;
                    String suffix = n.text;
                    if (i + 4 < words.size() && words.get(i + 3).text.matches("[.．]")
                            && words.get(i + 4).text.matches("[0-9]{1,6}")) {
                        end = words.get(i + 4);
                        suffix += "." + end.text;
                    }
                    String seen = latin.get(j).text;
                    String code = a.text + "-" + suffix;
                    if (!seen.equals(code) && (seen.equals(suffix) || seen.endsWith("-" + suffix))) {
                        result.add(new Word(a.row, a.left, Math.min(a.top, Math.min(n.top, end.top)), end.right,
                                Math.max(a.bottom, Math.max(n.bottom, end.bottom)), code));
                        i += end == n ? 2 : 4;
                        continue;
                    }
                }
            }
            result.add(a);
        }
        return result;
    }

    // Linear sweep after sorting. Read connected spans together, e.g. [AX, 一, 902] and
    // [AX-902]. Every winner retains the actual source words and their measured boxes.
    private static List<Word> align(Line line, boolean chinese) {
        List<Word> a = line.words, b = line.incoming, out = new ArrayList<>();
        Comparator<Word> byX = Comparator.comparingInt(w -> w.left);
        a.sort(byX);
        b.sort(byX);
        if (chinese) a = codes(a, b);
        int i = 0, j = 0;
        while (i < a.size() && j < b.size()) {
            Word one = a.get(i), two = b.get(j);
            if (!overlaps(one, two)) {
                if (one.left < two.left) out.add(a.get(i++));
                else out.add(b.get(j++));
                continue;
            }
            int from = i++, start = j++;
            while (true) {
                if (i < a.size() && overlaps(a.get(i), b.get(j - 1))) i++;
                else if (j < b.size() && overlaps(a.get(i - 1), b.get(j))) j++;
                else break;
            }
            List<Word> original = a.subList(from, i), alternative = b.subList(start, j);
            if (i == from + 1 && j == start + 1 && sameBox(one, two)) {
                if (!chinese && one.text.equals(two.text)) {
                    out.add(new Word(one.row, one.left, one.top, one.right, one.bottom, one.text, true));
                    continue;
                }
                if (chinese && two.corroborated && acronym(a, from, b, start)) {
                    out.add(two);
                    continue;
                }
            }
            // A slightly over-wide Latin box must not eat the end of a Chinese label.
            boolean cutsLabel = chinese && (joinsHan(a, from) || joinsHan(a, i));
            boolean amount = chinese && alternative.size() == 1 && two.corroborated && i < a.size()
                    && two.text.length() >= 4 && Character.isDigit(two.text.charAt(0))
                    && b.size() > j && b.get(j).text.equals(a.get(i).text) && currency(a.get(i).text);
            out.addAll(!cutsLabel && prefer(original, alternative, chinese, amount) ? alternative : original);
        }
        out.addAll(a.subList(i, a.size()));
        out.addAll(b.subList(j, b.size()));
        return out;
    }

    private static boolean joinsHan(List<Word> words, int at) {
        if (at == 0 || at == words.size()) return false;
        String s = words.get(at - 1).text, t = words.get(at).text;
        return han(s.codePointBefore(s.length())) && han(t.codePointAt(0));
    }

    // An isolated Han lookalike can be a short all-capital field label.
    // Both Latin readings must agree and the surrounding text must agree too.
    private static boolean acronym(List<Word> a, int i, List<Word> b, int j) {
        if (i == 0 || j == 0 || i + 1 >= a.size() || j + 1 >= b.size()) return false;
        String s = a.get(i).text;
        return s.length() == 1 && han(s.charAt(0)) && b.get(j).text.matches("[A-Z]{2,3}")
                && a.get(i - 1).text.matches("[A-Za-z]{3,}") && a.get(i - 1).text.equals(b.get(j - 1).text)
                && b.get(j + 1).text.matches("[A-Za-z]+[-.]?[0-9]+") && b.get(j + 1).text.startsWith(a.get(i + 1).text);
    }

    private static String join(List<Word> words) {
        if (words.size() == 1) return words.get(0).text;
        StringBuilder text = new StringBuilder();
        for (Word word : words) text.append(word.text);
        return text.toString();
    }

    private static int terms(List<Word> words) {
        int n = 0;
        for (Word w : words) {
            String s = w.text.toLowerCase(Locale.ROOT);
            if (EN.contains(s) || DE.contains(s)) n++;
        }
        return n;
    }

    private static boolean currency(String unit) {
        if (unit.length() == 1) return Character.getType(unit.charAt(0)) == Character.CURRENCY_SYMBOL;
        if (unit.length() != 3) return false;
        try { return Currency.getInstance(unit).getDefaultFractionDigits() == 2; }
        catch (IllegalArgumentException unknown) { return false; }
    }

    // Do not change any observed digit, prefix, decimal separator or sign.
    // A single similar-looking letter inside a fractional currency amount
    // can be resolved only by matching independent Latin readings.
    private static boolean sameNumber(String before, String after, boolean amount) {
        if (before.length() != after.length()) return false;
        boolean repaired = false;
        for (int i = 0; i < before.length(); i++) {
            char a = before.charAt(i), b = after.charAt(i);
            if (a == b || a == '一' && b == '-' || a == '·' && (b == '.' || b == ',')
                    || a >= '！' && a <= '～' && a - 0xfee0 == b) continue;
            if (!amount || repaired || i < 1 || i + 1 >= before.length()
                    || !Character.isDigit(before.charAt(i - 1)) || !Character.isDigit(before.charAt(i + 1))
                    || !after.matches("[0-9]+[.,][0-9]{2}")) return false;
            int pos = "OoIlZSsB".indexOf(a);
            if (pos < 0 || "00112558".charAt(pos) != b) return false;
            repaired = true;
        }
        return true;
    }

    private static boolean prefer(List<Word> a, List<Word> b, boolean chinese, boolean amount) {
        int leftEdge = a.get(0).left, rightEdge = a.get(a.size() - 1).right;
        int covered = Math.min(rightEdge, b.get(b.size() - 1).right) - Math.max(leftEdge, b.get(0).left);
        if (4 * covered < 3 * (rightEdge - leftEdge)) return false;
        String before = join(a), after = join(b);
        if (before.equals(after)) {
            if (a.size() == b.size()) return false;
            // Preserve "Purchase Order" while rejoining OCR fragments such as "n a m e".
            int oldTerms = terms(a), newTerms = terms(b);
            return oldTerms == newTerms ? a.size() > b.size() : newTerms > oldTerms;
        }
        int han = 0, letters = 0, digits = 0;
        for (int i = 0; i < before.length();) {
            int cp = before.codePointAt(i);
            i += Character.charCount(cp);
            if (han(cp)) { if (cp != '一') han++; }
            else if (Character.isDigit(cp)) digits++;
            else if (Character.isLetter(cp)) letters++;
        }
        // Never place a Latin guess over a Chinese label or lose a digit of a code.
        if (han >= 2 || han == 1 && letters == 0 || letters + digits == 0) return false;
        if ((digits > 0 && !sameNumber(before, after, amount)) || after.length() * 2 < before.length()) return false;
        String left = before.toLowerCase(Locale.ROOT), right = after.toLowerCase(Locale.ROOT);
        if (EN.contains(left) && !EN.contains(right) || german(left) && !german(right)) return false;
        if (chinese) return true;
        return german(right) && !german(left) || EN.contains(right) && !EN.contains(left)
                || a.size() > b.size() && right.length() >= left.length();
    }
}
