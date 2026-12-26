// SPDX-License-Identifier: EPL-1.0

/** An undecorated OCR excerpt. The page number goes in the label, never in the searchable text. */
final class OcrView {
    final String text;
    final int page; // 1-based PDF page, or zero when no page is known

    OcrView(String text, int page) {
        this.text = text;
        this.page = page;
    }
}
