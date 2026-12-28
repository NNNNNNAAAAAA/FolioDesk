// SPDX-License-Identifier: EPL-1.0

import java.util.*;

/** Deterministic OCR geometry and language tests. No Windows OCR or user profile required. */
public final class OcrFusion17 {
    private static void expect(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static OcrFusion.Word at(int row, int x, int y, int width, String text) {
        return new OcrFusion.Word(row, x, y, x + width, y + 1000, text);
    }

    private static List<OcrFusion.Word> merge(List<OcrFusion.Word> zh, List<OcrFusion.Word> en,
                                               List<OcrFusion.Word> de) {
        Map<String,List<OcrFusion.Word>> passes = new LinkedHashMap<>();
        if (de != null) passes.put("de-DE", de);
        if (zh != null) passes.put("zh-Hans-CN", zh);
        if (en != null) passes.put("en-US", en);
        return OcrFusion.merge(passes);
    }

    private static String text(List<OcrFusion.Word> words) {
        StringBuilder value = new StringBuilder();
        int last = -1;
        for (OcrFusion.Word w : words) {
            expect(w.row >= last && w.right > w.left && w.bottom > w.top, "Invalid box");
            if (last >= 0) value.append(last == w.row ? " " : "\n");
            value.append(w.text);
            last = w.row;
        }
        return value.toString();
    }

    private static void language(String expected, String input) {
        List<OcrFusion.Word> words = new ArrayList<>();
        for (String part : input.split(" ")) words.add(at(0, 0, 0, 1000, part));
        String actual = OcrFusion.detect(words);
        expect(expected.equals(actual), input + " -> " + actual);
    }

    private static void checkLanguages() {
        language("unknown", "");
        language("unknown", "AX-902 EUR 125.50");
        language("unknown", "ABC-4234 EPS-190");
        language("unknown", "SAMSUNG AX-902");
        language("unknown", "2026 一 01 一 19");
        language("zh", "采 购 合 同 2026");
        language("en", "Quality inspection report");
        language("de", "Prüfbericht für größere Geräte");
        language("de", "Rechnungsnummer und Bestelldatum");
        language("de", "Dies ist ein deutscher Text");
        language("de", "Guten Morgen");
        language("zh-en", "产品型号 Model AX-902");
        language("zh-de", "送货地址 Münchner Straße 42");
        language("en-de", "Invoice Rechnungsnummer");
        language("zh-en-de", "采购合同 Purchase Order Lieferung für München");
    }

    private static void checkColumns() {
        List<OcrFusion.Word> zh = Arrays.asList(
                at(0, 0, 0, 3000, "清单"), at(0, 3600, 0, 2000, "Total"),
                at(1, 20000, 0, 3000, "地址"), at(1, 23500, 0, 4000, "Munchen"),
                at(2, 0, 4000, 3000, "清单"), at(2, 3600, 4000, 2000, "Total"));
        List<OcrFusion.Word> en = Arrays.asList(
                at(0, 0, 0, 3000, "XYZ"), at(0, 3600, 0, 2000, "Total"),
                at(0, 23500, 0, 4000, "Munchen"), at(1, 0, 2000, 2500, "Invoice"),
                at(2, 3600, 4000, 2000, "Total"));
        List<OcrFusion.Word> de = Arrays.asList(
                at(0, 23500, 0, 4000, "München"), at(1, 0, 2000, 2500, "Invoice"));
        List<OcrFusion.Word> got = merge(zh, en, de);
        expect(text(got).equals("清单 Total\n地址 München\nInvoice\n清单 Total"), text(got));
        expect(got.get(3).left == 23500 && got.get(3).right == 27500, "Shifted coordinates");
        expect(text(merge(zh, null, null)).equals(text(zh)), "Single pass changed");
        expect(text(merge(null, null, de)).equals(text(de)), "Missing first language");
        expect(merge(null, null, null).isEmpty(), "Empty page");
        List<OcrFusion.Word> label = Collections.singletonList(at(0, 0, 0, 3000, "型号"));
        List<OcrFusion.Word> value = Collections.singletonList(at(3, 3400, 100, 2100, "AX-902"));
        expect(text(merge(label, value, null)).equals("型号 AX-902"), "Adjacent text separated");
        List<OcrFusion.Word> column = Collections.singletonList(at(3, 60000, 0, 2100, "AX-902"));
        expect(text(merge(label, column, null)).equals("型号\nAX-902"), "Columns joined");
    }

    private static void checkSpans() {
        List<OcrFusion.Word> zh = Arrays.asList(
                at(0, 0, 0, 3000, "产品型号"), at(0, 4000, 0, 1400, "AX"),
                new OcrFusion.Word(0, 5500, 450, 6000, 550, "一"), at(0, 6200, 0, 2100, "902"),
                at(1, 0, 2000, 1000, "12"), at(1, 1100, 2000, 200, "·"), at(1, 1400, 2000, 900, "50"),
                at(2, 0, 4000, 1200, "秘"), at(2, 1300, 4000, 600, "r"),
                at(3, 0, 6000, 4000, "AX-0042"));
        List<OcrFusion.Word> de = Arrays.asList(
                at(0, 3950, 20, 4300, "AX-902"), at(1, 0, 2010, 2300, "12.50"),
                at(2, 0, 4000, 1900, "für"), at(3, 0, 6000, 4000, "AX-004"));
        List<OcrFusion.Word> got = merge(zh, null, de);
        expect(text(got).equals("产品型号 AX-902\n12.50\nfür\nAX-0042"), text(got));
        expect(got.get(1).left == 3950 && got.get(1).top == 20, "Estimated box");
        List<OcrFusion.Word> code = Collections.singletonList(at(0, 0, 0, 5000, "AX-902"));
        List<OcrFusion.Word> noise = Collections.singletonList(at(0, 0, 0, 5000, "AX-9902"));
        expect(text(merge(code, noise, null)).equals("AX-902"), "Digit was invented");
        List<OcrFusion.Word> label = Arrays.asList(at(0, 0, 0, 1000, "型"),
                at(0, 1100, 0, 1000, "号"), at(0, 2300, 0, 3000, "Model"));
        List<OcrFusion.Word> wide = Collections.singletonList(at(0, 1200, 0, 4100, "Model"));
        expect(text(merge(label, wide, null)).equals("型 号 Model"), "Label clipped");
        List<OcrFusion.Word> phrase = Arrays.asList(at(0, 0, 0, 4600, "Purchase"),
                at(0, 4800, 0, 2700, "Order"));
        List<OcrFusion.Word> dense = Collections.singletonList(at(0, 0, 0, 7500, "PurchaseOrder"));
        expect(text(merge(phrase, dense, null)).equals("Purchase Order"), "Word gap lost");
        expect(text(merge(dense, phrase, null)).equals("Purchase Order"), "Word gap hidden");
    }

    private static void checkIdentifiers() {
        List<OcrFusion.Word> base = Collections.singletonList(at(0, 0, 0, 6000, "BZ-064"));
        List<OcrFusion.Word> clipped = Collections.singletonList(at(0, 3000, 0, 3000, "064"));
        expect(text(merge(base, clipped, clipped)).equals("BZ-064"), "Clipped suffix took priority");
        for (String candidate : Arrays.asList("BI-064", "BZ064", "064", "BZ-065", "BZ+064")) {
            List<OcrFusion.Word> wrong = Collections.singletonList(at(0, 0, 0, 6000, candidate));
            expect(text(merge(base, wrong, wrong)).equals("BZ-064"), "Code altered to " + candidate);
        }
        List<OcrFusion.Word> money = Collections.singletonList(at(0, 0, 0, 6000, "-107,90"));
        for (String candidate : Arrays.asList("107,90", "-107.90", "-10790")) {
            List<OcrFusion.Word> wrong = Collections.singletonList(at(0, 0, 0, 6000, candidate));
            expect(text(merge(money, wrong, wrong)).equals("-107,90"), "Amount altered to " + candidate);
        }
        List<OcrFusion.Word> dash = Arrays.asList(at(0, 0, 0, 1800, "MB"),
                new OcrFusion.Word(0, 2000, 490, 2450, 600, "一"), at(0, 2600, 0, 2600, "806"));
        List<OcrFusion.Word> suffix = Collections.singletonList(at(0, 2600, 0, 2600, "806"));
        expect(text(merge(dash, suffix, suffix)).equals("MB-806"), "Lost code prefix");
        List<OcrFusion.Word> different = Arrays.asList(at(0, 0, 0, 1800, "MB"),
                at(0, 2000, 0, 450, "一"), at(0, 2600, 0, 2600, "806"));
        expect(text(merge(different, suffix, suffix)).equals("MB 一 806"), "Guessed a dash");
        List<OcrFusion.Word> split = Arrays.asList(at(0, 0, 0, 1800, "498"), at(0, 2050, 0, 450, "6"));
        expect(text(merge(split, split, split)).equals("498 6"), "Joined unrelated numbers");
    }

    private static void checkAgreement() {
        List<OcrFusion.Word> zh = Arrays.asList(at(0, 0, 0, 2000, "Batch"),
                at(0, 2300, 0, 1200, "旧"), at(0, 3800, 0, 3600, "FT-62"),
                at(1, 0, 2500, 3400, "3O1·29"), at(1, 3800, 2500, 1700, "USD"));
        List<OcrFusion.Word> latin = Arrays.asList(at(0, 0, 0, 2000, "Batch"),
                at(0, 2300, 0, 1200, "ID"), at(0, 3800, 0, 3600, "FT-62"),
                at(1, 0, 2500, 3400, "301.29"), at(1, 3800, 2500, 1700, "USD"));
        expect(text(merge(zh, latin, null)).equals(text(zh)), "One reading overrode an ambiguous label");
        expect(text(merge(zh, latin, latin)).equals(text(latin)), "Corroborated field not restored");
        List<OcrFusion.Word> plain = Collections.singletonList(at(0, 0, 0, 1000, "件"));
        List<OcrFusion.Word> guess = Collections.singletonList(at(0, 0, 0, 1000, "IC"));
        expect(text(merge(plain, guess, guess)).equals("件"), "Overwrote an isolated Chinese character");
        expect(text(merge(zh.subList(3, 4), latin.subList(3, 4), latin.subList(3, 4)))
                .equals("3O1·29"), "Guessed that a code was a currency amount");
        OcrFusion.Word label = at(1, 3800, 2500, 1700, "SKU");
        List<OcrFusion.Word> item = Arrays.asList(zh.get(3), label);
        List<OcrFusion.Word> guessItem = Arrays.asList(latin.get(3), label);
        expect(text(merge(item, guessItem, guessItem)).equals("3O1·29 SKU"), "Guessed currency unit");
    }

    private static void checkBounds() {
        List<OcrFusion.Word> words = new ArrayList<>();
        for (int i = 0; i < 5000; i++) words.add(at(i / 100, i % 100 * 950, i / 100 * 1500, 810, "A"));
        expect(merge(words, words, words).size() == 5000, "Duplicates at page limit");
        try {
            merge(words, Collections.singletonList(at(0, 0, 90000, 800, "B")), null);
            throw new AssertionError("Truncated merged page");
        } catch (IllegalArgumentException expected) { }
        words.add(at(50, 0, 90000, 810, "B"));
        try {
            merge(null, words, null);
            throw new AssertionError("Oversize single pass");
        } catch (IllegalArgumentException expected) { }
    }

    public static void main(String[] args) {
        checkLanguages();
        checkColumns();
        checkSpans();
        checkIdentifiers();
        checkAgreement();
        checkBounds();
        System.out.println("PASS: OCR language hints, aligned columns, codes, amounts and page limits");
    }
}
