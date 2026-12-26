// SPDX-License-Identifier: EPL-1.0
import java.awt.geom.Rectangle2D;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Locale;
import org.apache.pdfbox.cos.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.poi.xslf.usermodel.*;
import org.apache.poi.xssf.usermodel.*;
import org.apache.poi.xwpf.usermodel.*;

/** Tiny synthetic Chinese documents only. No user files or installed font data are copied. */
public final class AcceptanceCorpus {
    static final String[] FORMATS = {"txt", "pdf", "docx", "xlsx", "pptx"};
    static final int COPIES = 2;
    static final String[] CASES = {
        "青岚精密机械有限公司\n合同签署人 陈若溪",
        "青岚机电配件有限公司\n合同签署人 陈若熙",
        "银杉项目\n验收报告",
        "银杉项目验收报告",
        "银杉项目初次验收报告",
        "热处理可提升耐磨强度",
        "热处理可提升材料耐磨强度",
        "超硬刀片 QZ-B011-RED\n产品批号 48206795",
        "超硬刀片 QZ B011 RED\n产品批号 87482069",
        "超硬刀片 QZ_B011_RED\n产品批号 87482609",
        "精密阀组 Druckbegrenzungsventil",
        "精密阀组 Druckventil",
        "螺纹检测 37.625 mm\nA17-Blue版齿轮",
        "螺纹检测 37,625 mm\nA17-Green版齿轮",
        "備庫入倉單 風險管理",
        "备库入仓单 风险管理",
        "物流域名 output.alpha.net",
        "物流域名 output-alpha-net",
        "采购合同 合同金额\n零件A区第七列",
        "采购清单 合同申请\n零件B区第七列",
        "筒体表面\n关键扭矩 25Nm",
        "旋翼平衡\n关键扭矩 60Nm",
        "中英金属 MetalFlange\n地址 城北七号",
        "中英金属 MetalPipe\n地址 城西五号"
    };

    static String name(int group, int copy, String ext) {
        return String.format(Locale.ROOT, "sample-%02d-%d%s.%s",
            group, copy, group == 23 ? "-蓝杉档册" : "", ext);
    }

    private static void word(OutputStream out, String[] lines) throws IOException {
        try (XWPFDocument doc = new XWPFDocument()) {
            for (String line : lines) doc.createParagraph().createRun().setText(line);
            doc.createTable(2, 2).getRow(1).getCell(1).setText("表尾批验");
            doc.write(out);
        }
    }

    private static void excel(OutputStream out, String[] lines) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFSheet sheet = wb.createSheet("记录");
            for (int i = 0; i < lines.length; i++) sheet.createRow(i).createCell(0).setCellValue(lines[i]);
            wb.createSheet("复核").createRow(2).createCell(3).setCellValue("二表尺寸");
            wb.write(out);
        }
    }

    private static void slides(OutputStream out, String[] lines) throws IOException {
        try (XMLSlideShow deck = new XMLSlideShow()) {
            for (String body : new String[]{String.join("\n", lines), "末页密封"}) {
                XSLFTextBox box = deck.createSlide().createTextBox();
                box.setAnchor(new Rectangle2D.Double(10, 10, 680, 500));
                box.setText(body);
            }
            deck.write(out);
        }
    }

    // Standard PDF CJK font reference and CMap. The fixture contains text codes, no font files.
    private static void pdf(OutputStream out, String[] lines) throws IOException {
        COSDictionary info = new COSDictionary();
        info.setString(COSName.REGISTRY, "Adobe");
        info.setString(COSName.ORDERING, "GB1");
        info.setInt(COSName.SUPPLEMENT, 4);
        COSDictionary cid = new COSDictionary();
        cid.setItem(COSName.TYPE, COSName.FONT);
        cid.setItem(COSName.SUBTYPE, COSName.CID_FONT_TYPE0);
        cid.setName(COSName.BASE_FONT, "STSong-Light");
        cid.setItem(COSName.CIDSYSTEMINFO, info);
        COSDictionary descriptor = new COSDictionary();
        descriptor.setName(COSName.TYPE, "FontDescriptor");
        descriptor.setName(COSName.FONT_NAME, "STSong-Light");
        descriptor.setInt(COSName.FLAGS, 6);
        descriptor.setInt(COSName.ASCENT, 880);
        descriptor.setInt(COSName.DESCENT, -120);
        descriptor.setInt(COSName.CAP_HEIGHT, 700);
        descriptor.setInt(COSName.ITALIC_ANGLE, 0);
        descriptor.setInt(COSName.STEM_V, 80);
        COSArray bounds = new COSArray();
        for (int n : new int[]{-100, -250, 1100, 1000}) bounds.add(COSInteger.get(n));
        descriptor.setItem(COSName.FONT_BBOX, bounds);
        cid.setItem(COSName.getPDFName("FontDescriptor"), descriptor);
        COSArray fonts = new COSArray();
        fonts.add(cid);
        COSDictionary font = new COSDictionary();
        font.setItem(COSName.TYPE, COSName.FONT);
        font.setItem(COSName.SUBTYPE, COSName.TYPE0);
        font.setName(COSName.BASE_FONT, "STSong-Light");
        font.setName(COSName.ENCODING, "UniGB-UCS2-H");
        font.setItem(COSName.DESCENDANT_FONTS, fonts);
        COSDictionary lookup = new COSDictionary();
        lookup.setItem(COSName.getPDFName("F1"), font);
        COSDictionary resources = new COSDictionary();
        resources.setItem(COSName.FONT, lookup);
        try (PDDocument pdf = new PDDocument()) {
            for (String[] pageText : new String[][] {lines, {"次页工时"}}) {
                PDPage page = new PDPage();
                pdf.addPage(page);
                page.setResources(new PDResources(resources));
                PDStream stream = new PDStream(pdf);
                try (Writer writer = new OutputStreamWriter(stream.createOutputStream(), StandardCharsets.US_ASCII)) {
                    writer.write("BT /F1 12 Tf 25 720 Td 18 TL\n");
                    String hex = "0123456789ABCDEF";
                    for (String line : pageText) {
                        writer.write('<');
                        for (byte b : line.getBytes(StandardCharsets.UTF_16BE)) {
                            writer.write(hex.charAt((b >> 4) & 15));
                            writer.write(hex.charAt(b & 15));
                        }
                        writer.write("> Tj T*\n");
                    }
                    writer.write("ET\n");
                }
                page.setContents(stream);
            }
            pdf.save(out);
        }
    }

    public static void main(String[] args) throws Exception {
        Path corpus = Files.createDirectory(Paths.get("corpus"));
        int files = 0;
        long bytes = 0;
        for (int group = 0; group < CASES.length; group++) {
            for (int copy = 0; copy < COPIES; copy++) {
                String heading = "检验记录 " + group + " 第" + (copy + 1) + "批";
                String body = heading + "\n" + CASES[group] + "\n检验完成，复核留存。";
                String[] lines = body.split("\n");
                for (String ext : FORMATS) {
                    Path sample = corpus.resolve(name(group, copy, ext));
                    try (OutputStream out = Files.newOutputStream(sample, StandardOpenOption.CREATE_NEW)) {
                        switch (ext) {
                            case "txt": out.write(("\uFEFF" + body).getBytes(StandardCharsets.UTF_8)); break;
                            case "pdf": pdf(out, lines); break;
                            case "docx": word(out, lines); break;
                            case "xlsx": excel(out, lines); break;
                            case "pptx": slides(out, lines); break;
                            default: throw new AssertionError(ext);
                        }
                    }
                    bytes += Files.size(sample);
                    files++;
                }
            }
        }
        System.out.println("Generated " + files + " synthetic documents (" + bytes + " bytes).");
    }
}
