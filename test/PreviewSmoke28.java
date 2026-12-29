// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.ConcurrentModificationException;
import java.util.zip.*;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;

/** Synthetic Office parts and a PDF with known page, crop and text locations. */
public final class PreviewSmoke28 {
    private static Path root;
    private static final String TERM = "采购合同";

    private static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static void put(ZipOutputStream zip, String part, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(part));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static void shot(VisualPage page, String name) throws Exception {
        VisualPage.dimensions(page.image.getWidth(), page.image.getHeight());
        if (System.getProperty("desk.testImages") != null)
            ImageIO.write(page.image, "png", root.resolve(name + ".png").toFile());
        for (VisualPage.Spot hit : page.matches) if (hit.page == page.page) {
            expect(!hit.boxes.isEmpty(), "Missing measured box: " + hit.label);
            for (Rectangle box : hit.boxes) expect(new Rectangle(page.image.getWidth(), page.image.getHeight())
                    .contains(box), "Out of bounds: " + box);
        }
    }

    private static int pixel(BufferedImage image, int x, int y) { return image.getRGB(x, y) & 0xFFFFFF; }

    private static void word() throws Exception {
        File docx = root.resolve("word.docx").toFile();
        String run = "<w:r><w:rPr><w:b/><w:u w:val='single'/><w:color w:val='12645B'/></w:rPr>"
                + "<w:t>採購</w:t></w:r><w:r><w:t>合同</w:t></w:r>";
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(docx))) {
            put(zip, "word/document.xml", "<w:document xmlns:w='http://schemas.openxmlformats.org/wordprocessingml/2006/main'>"
                    + "<w:body><w:p><w:r><w:t>封面</w:t></w:r></w:p>"
                    + "<w:p><w:pPr><w:pageBreakBefore/><w:jc w:val='center'/></w:pPr>" + run + "</w:p>"
                    + "<w:p><w:pPr><w:jc w:val='right'/></w:pPr>" + run + "</w:p>"
                    + "<w:p><w:r><w:lastRenderedPageBreak/></w:r><w:r><w:t>明细</w:t></w:r></w:p>"
                    + "<w:tbl><w:tr><w:tc><w:tcPr><w:tcW w:w='1200'/></w:tcPr><w:p><w:r><w:t>内容</w:t></w:r></w:p></w:tc>"
                    + "<w:tc><w:tcPr><w:tcW w:w='4800'/><w:shd w:fill='C7EBF4'/></w:tcPr><w:p>"
                    + run + "<w:r><w:t>  /  </w:t></w:r>" + run + "</w:p></w:tc></w:tr></w:tbl>"
                    + "<w:del><w:p>" + run + "</w:p></w:del><w:p><w:r><w:rPr><w:vanish/></w:rPr>"
                    + "<w:t>采购合同</w:t></w:r></w:p>"
                    + "<w:sectPr><w:pgSz w:w='15000' w:h='10000' w:orient='landscape'/>"
                    + "<w:pgMar w:left='1000' w:right='1000' w:top='700' w:bottom='700'/></w:sectPr></w:body></w:document>");
        }
        DocumentRenderer.Prepared worker = new DocumentRenderer.Prepared(docx);
        VisualPage p = worker.page("DOCX", 0, TERM);
        expect(p.total == 3 && p.page == 2 && p.matches.size() == 4 && p.warning.contains("重排"), "DOCX page breaks");
        expect(p.image.getWidth() > p.image.getHeight(), "Landscape section");
        Rectangle middle = p.matches.get(0).boxes.get(0);
        Rectangle right = p.matches.get(1).boxes.get(0);
        expect(Math.abs(middle.getCenterX() - p.image.getWidth() / 2.0) < 3 && right.x > middle.x + 200, "Paragraph alignment");
        shot(p, "word-2");
        p = worker.page("DOCX", 3, TERM);
        Rectangle a = p.matches.get(2).boxes.get(0), b = p.matches.get(3).boxes.get(0);
        expect(a.x < b.x && a.width < 150 && p.matches.get(2).label.contains("表格"), "Distinct intra-cell occurrences");
        expect(pixel(p.image, a.x - 4, a.y + 3) == 0xC7EBF4, "Word table shading");
        shot(p, "word-3");
        expect(worker.page("DOCX", 0, "不存在").matches.isEmpty(), "No stale word hits after a query change");
    }

    private static void workbook() throws Exception {
        File sheet = root.resolve("sheet.xlsx").toFile();
        String prefix = "仓储项目待复核本月指定验收编号";
        String longValue = prefix + prefix + TERM;
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(sheet))) {
            put(zip, "xl/workbook.xml", "<workbook xmlns:r='urn:rels'><sheets><sheet name='订单' r:id='one'/>"
                    + "<sheet name='复核' r:id='two'/></sheets></workbook>");
            put(zip, "xl/_rels/workbook.xml.rels", "<Relationships><Relationship Id='one' Target='worksheets/s2.xml'/>"
                    + "<Relationship Id='two' Target='worksheets/s1.xml'/></Relationships>");
            put(zip, "xl/styles.xml", "<styleSheet><fonts><font/><font><b/><color rgb='FF11633C'/></font></fonts>"
                    + "<fills><fill/><fill><patternFill patternType='solid'><fgColor rgb='FFBCECD7'/></patternFill></fill></fills>"
                    + "<cellXfs><xf/><xf fontId='1' fillId='1'><alignment horizontal='center'/></xf></cellXfs></styleSheet>");
            StringBuilder rows = new StringBuilder("<worksheet><cols><col min='1' max='1' width='8'/>"
                    + "<col min='2' max='3' width='20'/></cols><sheetData><row r='1' ht='32'>"
                    + "<c r='A1' t='inlineStr'><is><t>采购合同</t></is></c>"
                    + "<c r='B1' s='1' t='inlineStr'><is><t>" + longValue + "</t></is></c></row>");
            for (int i = 2; i < 32; i++) rows.append("<row r='").append(i)
                    .append("'><c><f>7+8</f><v>15</v></c></row>");
            rows.append("</sheetData><mergeCells><mergeCell ref='B1:C1'/></mergeCells></worksheet>");
            put(zip, "xl/worksheets/s2.xml", rows.toString());
            put(zip, "xl/worksheets/s1.xml", "<worksheet><sheetData><row r='64'><c r='AB64' t='inlineStr'>"
                    + "<is><t>採購合同</t></is></c></row></sheetData></worksheet>");
        }
        DocumentRenderer.Prepared worker = new DocumentRenderer.Prepared(sheet);
        VisualPage p = worker.page("XLSX", 0, TERM);
        expect(p.page == 1 && p.total == 3 && p.tabs.get(1).page == 3 && p.matches.size() == 3, "Workbook navigation");
        Rectangle first = p.matches.get(0).boxes.get(0), merged = p.matches.get(1).boxes.get(0);
        expect(merged.x == first.x + first.width && merged.width > 3 * first.width && merged.height > 55, "Cell geometry");
        expect(pixel(p.image, merged.x + 4, merged.y + 5) == 0xBCECD7, "Excel fill");
        Graphics2D g = p.image.createGraphics();
        try {
            String visible = RichOffice.window(g.getFontMetrics(RichOffice.font(21, Font.BOLD)), longValue, 190,
                    PreviewMatch.needle(TERM).find(longValue, 0));
            expect(visible.contains(TERM) && visible.startsWith("…"), "Clipped cell reveals the actual match");
        } finally { g.dispose(); }
        shot(p, "sheet-1");
        p = worker.page("XLSX", 3, TERM);
        expect(p.matches.get(2).label.contains("复核 · AB64"), "Original sheet and coordinates");
        shot(p, "sheet-3");
        expect(worker.page("XLSX", 0, "15").matches.size() == 30, "Cached numeric formula results");
        expect(worker.page("XLSX", 0, "7+8").matches.isEmpty(), "No formula execution");
        String old = System.getProperty("desk.preview.compact");
        try {
            System.setProperty("desk.preview.compact", "true");
            VisualPage compact = DocumentRenderer.render(sheet, 1, TERM, true);
            expect(compact.total == 3 && compact.matches.size() == 3
                    && (long)compact.image.getWidth() * compact.image.getHeight() <= 1_900_000L,
                    "Compact panel has stable pagination and a bounded raster");
            shot(compact, "sheet-compact");
        } finally {
            if (old == null) System.clearProperty("desk.preview.compact");
            else System.setProperty("desk.preview.compact", old);
        }
        FileTime stamp = Files.getLastModifiedTime(sheet.toPath());
        byte[] bytes = Files.readAllBytes(sheet.toPath());
        bytes[bytes.length - 1] ^= 1;
        Files.write(sheet.toPath(), bytes);
        Files.setLastModifiedTime(sheet.toPath(), stamp);
        try {
            worker.page("XLSX", 1, TERM);
            throw new AssertionError("Reused content after a same-size, same-time rewrite");
        } catch (ConcurrentModificationException expected) {}
    }

    private static void pdf() throws Exception {
        File file = root.resolve("pages.pdf").toFile();
        int tail = PdfOpen.PAGE_LIMIT + 5;
        try (PDDocument pdf = new PDDocument()) {
            for (int i = 1; i <= tail; i++) {
                PDPage pg = new PDPage(new PDRectangle(480, 340));
                pdf.addPage(pg);
                if (i != 2 && i != tail) continue;
                pg.setCropBox(new PDRectangle(30, 20, 390, 288));
                pg.setRotation(i == 2 ? 270 : 90);
                try (PDPageContentStream stream = new PDPageContentStream(pdf, pg)) {
                    stream.beginText();
                    stream.setFont(PDType1Font.HELVETICA_BOLD, 18);
                    stream.newLineAtOffset(61, 222);
                    stream.showText("FOLIO-48");
                    if (i == 2) {
                        stream.newLineAtOffset(0, -70);
                        stream.showText("FOLIO-48");
                    }
                    stream.endText();
                }
            }
            pdf.save(file);
        }
        VisualPage page = DocumentRenderer.render(file, 0, "FOLIO-48", true);
        expect(page.page == 2 && page.matches.size() == 2 && page.warning.contains("300"), "Capped PDF scan");
        expect(PdfOpen.locate(file, "FOLIO-48") == 2, "Same first page when opening");
        shot(page, "pdf-2");
        page = DocumentRenderer.render(file, tail, "FOLIO-48", false);
        expect(page.page == tail && page.matches.size() == 1 && page.matches.get(0).page == tail, "Direct page beyond cap");
        expect(page.matches.get(0).boxes.size() == 1, "Joined vertical PDF glyphs");
        Rectangle rect = page.matches.get(0).boxes.get(0);
        int ink = 0, inside = 0;
        for (int y = 0; y < page.image.getHeight(); y++) for (int x = 0; x < page.image.getWidth(); x++)
            if ((page.image.getRGB(x, y) & 255) < 80) {
                ink++;
                if (rect.contains(x, y)) inside++;
            }
        expect(ink > 0 && inside * 100 >= 95 * ink, "Rotated crop text placement");
        shot(page, "pdf-tail");
    }

    public static void main(String[] args) throws Exception {
        root = Files.createTempDirectory("preview-28-").toRealPath();
        System.setProperty("desk.home", root.toString());
        System.setProperty("pdfbox.fontcache", root.toString());
        DeskLibrary.cfg = new DeskStart.Config();
        DeskLibrary.cfg.hanVariants = true;
        word();
        workbook();
        pdf();
        System.out.println("PASS: Word layout, repeated table hits, Excel merged geometry and cell navigation, "
                + "same-stamp replacement rejection, PDF crop, rotation and direct page beyond scan budget");
    }
}
