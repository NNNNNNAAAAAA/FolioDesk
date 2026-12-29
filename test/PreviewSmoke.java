// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import javax.swing.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.*;

/** Self-contained generated files and hidden Swing controls, with optional Windows OCR checks. */
public final class PreviewSmoke {
    private static final String CODE = "FOLIO-4820";
    private static final String CHINESE = "采购合同";
    private static final int PINK = 0xffc03278;
    private static Path root;

    static void expect(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void shot(BufferedImage image, String file) throws IOException {
        String output = System.getProperty("desk.testImages");
        if (output != null) {
            Path folder = Files.createDirectories(Paths.get(output));
            ImageIO.write(image, "png", folder.resolve(file + ".png").toFile());
        }
    }

    // Only the matched text is painted on the synthetic PDF and OCR fixtures.
    private static void checkInk(BufferedImage image, VisualPage.Spot spot, int percent) {
        long ink = 0, inside = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if ((image.getRGB(x, y) & 255) > 85) continue;
                ink++;
                for (Rectangle r : spot.boxes) if (r.contains(x, y)) { inside++; break; }
            }
        }
        expect(ink > 0 && inside * 100 >= ink * percent,
                "Misaligned boxes at " + spot.label + " (" + inside + "/" + ink + "): " + spot.boxes);
    }

    private static File pdf() throws Exception {
        File file = root.resolve("旋转与裁切.pdf").toFile();
        try (PDDocument pdf = new PDDocument()) {
            pdf.addPage(new PDPage());
            for (int angle : new int[]{0, 90, 180, 270}) {
                PDPage pg = new PDPage(new PDRectangle(420, 350));
                pg.setCropBox(new PDRectangle(26, 18, 336, 286));
                pg.setRotation(angle);
                pdf.addPage(pg);
                try (PDPageContentStream stream = new PDPageContentStream(pdf, pg)) {
                    stream.beginText();
                    stream.setFont(PDType1Font.HELVETICA_BOLD, 26);
                    stream.newLineAtOffset(61, 222);
                    stream.showText(CODE);
                    stream.endText();
                }
            }
            pdf.save(file);
        }
        VisualPage first = DocumentRenderer.render(file, 0, CODE, true);
        expect(first.page == 2 && first.total == 5 && first.matches.size() == 4, "PDF hit navigation");
        for (int n = 2; n <= 5; n++) {
            VisualPage page = DocumentRenderer.render(file, n, CODE, false);
            expect(page.page == n && page.matches.size() == 1 && page.matches.get(0).page == n, "PDF selection " + n);
            checkInk(page.image, page.matches.get(0), 95);
        }
        VisualPage empty = DocumentRenderer.render(file, 1, CODE, false);
        expect(empty.page == 1 && empty.matches.isEmpty(), "Unexpected matches on blank page");
        return file;
    }

    private static File sheet(boolean xlsx) throws Exception {
        File file = root.resolve(xlsx ? "输入.xlsx" : "旧表.xls").toFile();
        try (Workbook wb = xlsx ? new XSSFWorkbook() : new HSSFWorkbook();
             OutputStream out = new FileOutputStream(file)) {
            wb.createSheet("库存").createRow(0).createCell(0).setCellValue("零件");
            Sheet tab = wb.createSheet("复核");
            for (int i = 0; i < 38; i++) {
                Row row = tab.createRow(i);
                row.createCell(0).setCellValue(i + 1);
                row.createCell(1).setCellValue("银杉项目");
                row.createCell(6).setCellValue("待复核");
            }
            Row row = tab.createRow(63);
            row.createCell(27).setCellValue(CHINESE + " 编号");
            row.createCell(31).setCellValue(4963);
            wb.write(out);
        }
        VisualPage page = DocumentRenderer.render(file, 0, CHINESE, true);
        expect(page.tabs.size() == 2 && page.page == 3 && page.total == 3, "Workbook paging " + file.getName());
        expect(page.matches.size() == 1 && page.matches.get(0).label.contains("复核 · AB64")
                && page.matches.get(0).boxes.size() == 1, "Cell address");
        expect(page.tabs.get(1).page == 2 && "复核".equals(page.tabs.get(1).title), "Sheet navigation");
        shot(page.image, xlsx ? "xlsx" : "xls");
        return file;
    }

    private static File word() throws Exception {
        File file = root.resolve("图文.docx").toFile();
        try (XWPFDocument doc = new XWPFDocument(); OutputStream out = new FileOutputStream(file)) {
            XWPFParagraph title = doc.createParagraph();
            title.setStyle("Heading1");
            title.createRun().setText("银杉项目");
            XWPFParagraph para = doc.createParagraph();
            para.createRun().setText("复核");
            XWPFRun run = para.createRun();
            run.setBold(true);
            run.setColor("146855");
            run.setText("采购");
            para.createRun().setText("合同与验收资料。");
            XWPFTable table = doc.createTable(2, 2);
            table.getRow(0).getCell(0).setText("分类");
            table.getRow(0).getCell(1).setText("批号");
            table.getRow(1).getCell(0).setText(CHINESE);
            table.getRow(1).getCell(1).setText(CODE);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            BufferedImage banner = new BufferedImage(600, 135, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = banner.createGraphics();
            g.setColor(new Color(PINK));
            g.fillRect(0, 0, 600, 135);
            g.setColor(Color.WHITE);
            g.setFont(new java.awt.Font("Dialog", java.awt.Font.BOLD, 39));
            g.drawString("FOLIO  /  4820", 37, 82);
            g.dispose();
            ImageIO.write(banner, "png", data);
            doc.createParagraph().createRun().addPicture(new ByteArrayInputStream(data.toByteArray()),
                    Document.PICTURE_TYPE_PNG, "sample.png", 1800000, 405000);
            doc.write(out);
        }
        VisualPage page = DocumentRenderer.render(file, 0, CHINESE, true);
        expect(page.matches.size() == 2 && page.matches.get(1).label.contains("表格")
                && !page.matches.get(0).boxes.isEmpty(), "Word runs, paragraphs and cells");
        boolean picture = false;
        for (int x = 0; x < page.image.getWidth(); x += 8)
            for (int y = 0; y < page.image.getHeight(); y += 8) picture |= page.image.getRGB(x, y) == PINK;
        expect(picture, "DOCX inline image");
        shot(page.image, "word");
        return file;
    }

    private static void text() throws Exception {
        Path file = root.resolve("正文.txt");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 114; i++) text.append("编号 ").append(i).append("  ·  银杉项目\n");
        text.append(CHINESE);
        Files.write(file, text.toString().getBytes(StandardCharsets.UTF_8));
        VisualPage last = DocumentRenderer.render(file.toFile(), 0, CHINESE, true);
        expect(last.page == last.total && last.total > 1 && last.matches.size() == 1, "Text reflow");
        try {
            VisualPage.dimensions(Integer.MAX_VALUE, Integer.MAX_VALUE);
            throw new AssertionError("Impossible image accepted");
        } catch (IOException expected) {}
    }

    private static DeskUI.Hit hit(File file) {
        return new DeskUI.Hit(file.getPath(), file.lastModified(), (file.length() + 1023) / 1024);
    }

    private static void mustReject(DeskUI.Hit input, String reason) throws Exception {
        PreviewPipe request = new PreviewPipe(input, "", 0, true);
        CompletableFuture<String> message = new CompletableFuture<>();
        request.preview(page -> message.complete(""), message::complete);
        String response = message.get(8, TimeUnit.SECONDS);
        expect(response.contains(reason), "Expected " + reason + ", got " + response);
        request.cancel();
    }

    private static void guardrails() throws Exception {
        Path outside = Files.write(root.getParent().resolve("outside.txt"), new byte[]{65});
        mustReject(hit(outside.toFile()), "更新索引");
        Path stale = Files.write(root.resolve("stale.txt"), new byte[]{65});
        DeskUI.Hit old = hit(stale.toFile());
        old.time -= 10000;
        mustReject(old, "已改变");
        File tooLarge = root.resolve("large.txt").toFile();
        try (RandomAccessFile file = new RandomAccessFile(tooLarge, "rw")) { file.setLength((4L << 20) + 1); }
        mustReject(hit(tooLarge), "MiB");
        Path invalid = root.resolve("unsupported.docx");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(invalid))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("word/document.xml"));
            zip.write(("<!DOCTYPE chapter [<!ENTITY text 'hidden'>]>" +
                    "<chapter><p><r><t>&text;</t></r></p></chapter>").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        try {
            DocumentRenderer.render(invalid.toFile(), 0, "", true);
            throw new AssertionError("Unexpected Office entity expansion");
        } catch (IOException | javax.xml.stream.XMLStreamException expected) {}
    }

    private static void orientation() throws Exception {
        BufferedImage sample = new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sample.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(60, 0, 60, 80);
        g.dispose();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        ImageIO.write(sample, "jpeg", data);
        byte[] jpeg = data.toByteArray();
        File file = root.resolve("orientation.jpg").toFile();
        try (FileOutputStream stream = new FileOutputStream(file)) {
            stream.write(jpeg, 0, 2);
            stream.write(new byte[]{-1,-31,0,34, 69,120,105,102,0,0, 73,73,42,0,8,0,0,0, 1,0,
                    18,1,3,0, 1,0,0,0, 6,0,0,0, 0,0,0,0});
            stream.write(jpeg, 2, jpeg.length - 2);
        }
        BufferedImage image = DocumentRenderer.render(file, 0, "", true).image;
        expect(image.getWidth() == 80 && image.getHeight() == 120
                && (image.getRGB(40, 20) & 255) < 10 && (image.getRGB(40, 100) & 255) > 240,
                "Phone photo orientation");
    }

    private static void parser() throws Exception {
        String a = Base64.getEncoder().encodeToString("采购".getBytes(StandardCharsets.UTF_8));
        String b = Base64.getEncoder().encodeToString("合同".getBytes(StandardCharsets.UTF_8));
        String rows = "0 10000 20000 25000 30000 " + a + "\n0 25000 20000 40000 30000 " + b + "\n";
        List<VisualPage.Spot> spots = ViewOcr.read(new BufferedReader(new StringReader(rows)), 6, CHINESE, 800, 600);
        expect(spots.size() == 1 && spots.get(0).page == 6 && spots.get(0).ocr
                && spots.get(0).boxes.get(0).equals(new Rectangle(80, 120, 240, 60)), "Word normalization");
        try {
            ViewOcr.read(new BufferedReader(new StringReader("0 10 30 20 -4 " + a)), 1, CHINESE, 800, 600);
            throw new AssertionError("Invalid OCR rectangle accepted");
        } catch (IOException expected) {}
    }

    private static void bitmap() throws Exception {
        BufferedImage small = new BufferedImage(13, 9, BufferedImage.TYPE_INT_RGB);
        small.setRGB(1, 0, 0xFFFFFF);
        small.setRGB(11, 8, 0x808080);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        ViewOcr.grayBitmap(small, data);
        expect(data.size() == ViewOcr.bitmapLength(13, 9) && data.size() == 1078 + 16 * 9, "Padded row length");
        BufferedImage check = ImageIO.read(new ByteArrayInputStream(data.toByteArray()));
        // getRGB() gamma-converts TYPE_BYTE_GRAY. Check the transmitted grayscale
        // samples and coordinates directly in the decoded raster.
        expect(check.getWidth() == 13 && check.getHeight() == 9 && check.getRaster().getSample(1, 0, 0) == 255
                && check.getRaster().getSample(11, 8, 0) == 128 && check.getRaster().getSample(1, 8, 0) == 0,
                "Grayscale row order");
        expect(PreviewPipe.lowMemory(585L << 20, 16L << 30, 128L << 20)
                && PreviewPipe.lowMemory(6L << 30, 16L << 30, 56L << 20)
                && !PreviewPipe.lowMemory(6L << 30, 16L << 30, 128L << 20), "Pressure selection");
        long sent = ViewOcr.bitmapLength(1700, 1050);
        expect(sent < (2L << 20), "Compact transfer limit");
    }

    private static VisualPage page(PreviewPipe request) throws Exception {
        CompletableFuture<VisualPage> rendered = new CompletableFuture<>();
        request.preview(rendered::complete, m -> rendered.completeExceptionally(new IOException(m)));
        return rendered.get(32, TimeUnit.SECONDS);
    }

    private static List<VisualPage.Spot> locate(PreviewPipe request, VisualPage page, String term, int budget) throws Exception {
        CompletableFuture<List<VisualPage.Spot>> words = new CompletableFuture<>();
        request.boxes(page.image, page.page, term, budget, words::complete, m -> words.completeExceptionally(new IOException(m)));
        return words.get(32, TimeUnit.SECONDS);
    }

    private static void pressure() throws Exception {
        System.setProperty("desk.preview.compact", "true");
        expect(PreviewPipe.compact(), "Low-memory reader was not selected");
        float scale = VisualPage.scale(2450, 2100, 1);
        expect(2450 * 2100 * scale * scale < 1_900_000 && 2450 * scale <= 1800, "Compact render budget");
        File file = root.resolve("定位压力.png").toFile();
        BufferedImage sample = new BufferedImage(1201, 490, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sample.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, sample.getWidth(), sample.getHeight());
            g.setColor(Color.BLACK);
            g.setFont(new java.awt.Font("Microsoft YaHei", java.awt.Font.PLAIN, 42));
            g.drawString(CHINESE, 100, 140);
            g.drawString("验收报告", 100, 360);
        } finally { g.dispose(); }
        ImageIO.write(sample, "png", file);
        PreviewPipe cold = new PreviewPipe(hit(file), CHINESE, 0, true);
        CompletableFuture<String> timed = new CompletableFuture<>();
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        cold.preview(5, page -> { reads.incrementAndGet(); timed.complete("Unexpected result"); },
                note -> { reads.incrementAndGet(); timed.complete(note); });
        expect(timed.get(6, TimeUnit.SECONDS).contains("超时"), "No deadline during initial render");
        PreviewPipe request = new PreviewPipe(hit(file), CHINESE, 0, true);
        VisualPage page = page(request);
        java.util.concurrent.atomic.AtomicInteger delivered = new java.util.concurrent.atomic.AtomicInteger();
        CompletableFuture<String> first = new CompletableFuture<>();
        long started = System.nanoTime();
        // Force a real cold start to outlive its budget without allocating system memory.
        request.boxes(page.image, 1, CHINESE, 75, result -> {
            delivered.incrementAndGet(); first.complete("Unexpected result");
        }, message -> { delivered.incrementAndGet(); first.complete(message); });
        expect(first.get(6, TimeUnit.SECONDS).contains("重试"), "No retry after deadline");
        long elapsed = (System.nanoTime() - started) / 1000000;
        expect(page.image != null && page.image.getWidth() == 1201, "Original page lost");
        long retried = System.nanoTime();
        List<VisualPage.Spot> matches = locate(request, page, CHINESE, 24000);
        long recovered = (System.nanoTime() - retried) / 1000000;
        expect(matches.size() == 1 && matches.get(0).boxes.get(0).getCenterY() < 160, "OCR retry");
        long now = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            List<VisualPage.Spot> next = locate(request, page, "验收报告", 3500);
            expect(next.size() == 1 && next.get(0).boxes.get(0).getCenterY() > 290, "Repeated page lookup");
        }
        long reused = (System.nanoTime() - now) / 1000000;
        expect(reads.get() == 1 && delivered.get() == 1 && reused < 3500, "Late callback or repeated OCR");
        Files.setLastModifiedTime(file.toPath(), java.nio.file.attribute.FileTime.fromMillis(file.lastModified() - 15000));
        try {
            locate(request, page, CHINESE, 4000);
            throw new AssertionError("Reused an outdated page");
        } catch (ExecutionException expected) { expect(expected.getCause().getMessage().contains("改变"), "Unexpected stale error"); }
        request.cancel();
        System.out.println("PASS: pressure, timeout=" + elapsed + "ms, retry=" + recovered + "ms, ten reuses="
                + reused + "ms, one callback, stale page rejected, heap=" + (Runtime.getRuntime().maxMemory() >> 20) + " MiB");
    }

    /** End-to-end test of the two coordinate frames, using only generated pages. */
    private static void columns() throws Exception {
        String[] words = {"银杉项目", "采购合同", "验收报告", "金属制品", "库存清单", "复核完成"};
        DeskLibrary.readCache();
        int exact = 0, positioned = 0;
        for (int angle : new int[]{0, -4}) {
            File file = root.resolve("双栏" + angle + ".png").toFile();
            BufferedImage sample = new BufferedImage(1360, 672, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = sample.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, sample.getWidth(), sample.getHeight());
                g.rotate(Math.toRadians(angle), 680, 336);
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setColor(Color.BLACK);
                for (int i = 0; i < words.length; i++) {
                    int size = (angle == 0 ? 18 : 23) + i % 3;
                    g.setFont(new Font("Microsoft YaHei", Font.PLAIN, size));
                    g.drawString(words[i], 162 + 640 * (i / 3), 130 + 167 * (i % 3));
                }
            } finally { g.dispose(); }
            ImageIO.write(sample, "png", file);
            sample.flush();
            DeskLibrary.recognize(file);
            DeskLibrary.readCache();
            String body = DeskLibrary.cache.get(DeskLibrary.id(file));
            PreviewPipe request = new PreviewPipe(hit(file), words[0], 0, true);
            try {
                VisualPage page = page(request);
                for (int i = 0; i < words.length; i++) {
                    boolean recognized = DeskLibrary.findOcr(body, words[i]) != null;
                    if (recognized) exact++;
                    List<VisualPage.Spot> matches = locate(request, page, words[i], PreviewPipe.BOX_BUDGET);
                    expect(matches.size() == (recognized ? 1 : 0), "Cache and word boxes disagree");
                    if (!recognized) continue;
                    int ink = 0;
                    for (Rectangle r : matches.get(0).boxes) {
                        expect(Math.abs(r.getCenterX() - (215 + 640 * (i / 3))) < 125 &&
                                Math.abs(r.getCenterY() - (120 + 167 * (i % 3))) < 73, "Wrong column or row");
                        for (int y = r.y; y < r.y + r.height; y++)
                            for (int x = r.x; x < r.x + r.width; x++)
                                if ((page.image.getRGB(x, y) & 255) < 128) ink++;
                    }
                    expect(ink > 35, "Highlight missed the glyphs");
                    positioned++;
                }
            } finally { request.cancel(); }
        }
        // OS language packs vary. Report the exact counts even on failure.
        System.out.println("Dual-column Chinese OCR, cache=" + exact + "/12, located=" + positioned + "/12");
        expect(exact >= 10 && positioned == exact, "Too few aligned Chinese terms");
    }

    private static void ocr(boolean chinese) throws Exception {
        String term = chinese ? CHINESE : "DOCUMENT";
        for (int angle : new int[]{0, 7}) {
            File file = root.resolve("倾斜" + angle + ".png").toFile();
            BufferedImage image = new BufferedImage(1200, 490, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, image.getWidth(), image.getHeight());
            g.setColor(Color.BLACK);
            g.setFont(new java.awt.Font("Microsoft YaHei", java.awt.Font.BOLD, 89));
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.rotate(Math.toRadians(angle), 600, 245);
            g.drawString(term, 110, 211);
            g.dispose();
            ImageIO.write(image, "png", file);
            PreviewPipe request = new PreviewPipe(hit(file), term, 0, true);
            CompletableFuture<VisualPage> rendered = new CompletableFuture<>();
            request.preview(rendered::complete, m -> rendered.completeExceptionally(new IOException(m)));
            VisualPage page = rendered.get(32, TimeUnit.SECONDS);
            CompletableFuture<List<VisualPage.Spot>> words = new CompletableFuture<>();
            request.boxes(page.image, 1, words::complete, m -> words.completeExceptionally(new IOException(m)));
            List<VisualPage.Spot> spots = words.get(32, TimeUnit.SECONDS);
            expect(spots.size() == 1, "Windows OCR failed at " + angle);
            checkInk(page.image, spots.get(0), angle == 0 ? 93 : 86);
            request.cancel();
        }
    }

    private static void layout(Container c) {
        c.doLayout();
        for (Component child : c.getComponents()) if (child instanceof Container) layout((Container)child);
    }

    private static void waitPage(int target) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(48);
        String[] message = {""};
        do {
            int[] n = {0};
            SwingUtilities.invokeAndWait(() -> {
                PreviewSurface page = PreviewCenter.current.surface;
                if (page != null) {
                    n[0] = page.page();
                    message[0] = page.note.getText();
                    layout(PreviewCenter.current.host);
                }
            });
            if (n[0] == target) return;
            if (n[0] > 0) throw new AssertionError("Wrong page " + n[0] + " expected " + target);
            if (!message[0].startsWith("正在")) break;
            Thread.sleep(35);
        } while (System.nanoTime() < until);
        throw new AssertionError("Missing page " + target + ": " + message[0]);
    }

    private static void screenshot(String name) throws Exception {
        if (System.getProperty("desk.testImages") == null) return;
        BufferedImage image = new BufferedImage(540, 675, BufferedImage.TYPE_INT_RGB);
        SwingUtilities.invokeAndWait(() -> {
            JPanel host = PreviewCenter.current.host;
            layout(host);
            Graphics2D g = image.createGraphics();
            try { host.printAll(g); }
            finally { g.dispose(); }
        });
        shot(image, name);
    }

    private static void expiry(File sheet) throws Exception {
        try (PreviewPipe.Session session = new PreviewPipe.Session()) {
            PreviewPipe request = new PreviewPipe(hit(sheet), "採購合同", 0, true, session);
            CompletableFuture<VisualPage> rendered = new CompletableFuture<>();
            request.preview(rendered::complete, m -> rendered.completeExceptionally(new IOException(m)));
            VisualPage page = rendered.get(32, TimeUnit.SECONDS);
            expect(page.page == 3 && page.matches.size() == 1 && page.matches.get(0).label.contains("AB64"),
                    "Traditional query did not locate the simplified cell in the isolated renderer");
            Process process = session.parked();
            expect(process != null && process.waitFor(18, TimeUnit.SECONDS) && session.parked() == null,
                    "Idle renderer did not expire");
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(DeskLibrary.temp.toPath())) {
            expect(!entries.iterator().hasNext(), "Preview scratch files remain");
        }
        System.out.println("PASS: renderer expired after idle, temporary directory empty");
    }

    private static void controls(File pdf, File word, File sheet) throws Exception {
        Process[] children = new Process[2];
        DeskUI.Hit h = hit(pdf);
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.dark = false;
            DeskUI.paper = Color.WHITE;
            DeskUI.bg = new Color(0xf1f4f8);
            DeskUI.hint = new Color(0x637084);
            DeskUI.ink = new Color(0x18283a);
            DeskUI.tint = new Color(0xe4f6ed);
            DeskUI.blue = new Color(0x207152);
            DeskUI.edge = Color.LIGHT_GRAY;
            DeskUI.mark = Color.YELLOW;
            DeskUI.content = new JTextArea(CODE + "\n" + CODE);
            JComponent host = PreviewCenter.wrap(new JScrollPane(DeskUI.content));
            host.setOpaque(true);
            host.setBackground(Color.WHITE);
            host.setSize(540, 675);
            if (!GraphicsEnvironment.isHeadless()) {
                DeskUI.frame = new JFrame();
                DeskUI.frame.setUndecorated(true);
                DeskUI.frame.setSize(540, 675);
                DeskUI.frame.setContentPane(host);
                DeskUI.frame.addNotify();
                DeskUI.frame.validate();
            }
            PreviewCenter.select(h, CODE, DeskStart.Config.PHRASE);
            PreviewCenter.find();
            PreviewCenter.current.phrase.postActionEvent();
            expect(PreviewCenter.move(1) && PreviewCenter.current.cursor == 1, "Secondary text search");
            PreviewCenter.toggle();
            layout(host);
        });
        waitPage(2);
        screenshot("reader-pdf");
        SwingUtilities.invokeAndWait(() -> {
            if (DeskUI.frame != null) {
                PreviewCenter reader = PreviewCenter.current;
                reader.floatOut.doClick(0);
                expect(reader.dialog != null && !reader.wide && reader.dialog.isDisplayable(), "Detached");
                PreviewCenter.fullScreen();
                expect(reader.wide && reader.dialog.isUndecorated(), "Full screen");
                PreviewCenter.fullScreen();
                expect(!reader.wide && reader.dialog != null, "Restore");
                JComponent place = (JComponent)reader.dialog.getContentPane();
                Object hotkey = place.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                        .get(KeyStroke.getKeyStroke("control shift P"));
                expect(hotkey != null, "Detached preview shortcut");
                place.getActionMap().get(hotkey).actionPerformed(
                        new java.awt.event.ActionEvent(place, java.awt.event.ActionEvent.ACTION_PERFORMED, "dock"));
                expect(reader.dialog == null && reader.stage.getParent() == reader.host, "Docked again");
            }
            children[0] = PreviewCenter.current.surface.renderer.parked();
            expect(children[0] != null && children[0].isAlive(), "PDF render worker");
            expect(PreviewCenter.page(h) == 2 && PreviewCenter.move(1), "PDF navigation");
        });
        long start = System.nanoTime();
        waitPage(3);
        System.out.println("Warm PDF turn (ms): " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        SwingUtilities.invokeAndWait(() -> {
            expect(PreviewCenter.current.surface.renderer.parked() == children[0], "PDF process was not reused");
            expect(PreviewCenter.page(h) == 3, "Rotated PDF current page");
            PreviewCenter.current.surface.search("FOLIO", -1);
        });
        waitPage(5);
        SwingUtilities.invokeAndWait(() -> {
            PreviewSurface visible = PreviewCenter.current.surface;
            expect(visible.note.getText().contains("4/4"), "Reverse search begins at the final occurrence");
            visible.priorHit.doClick(0);
        });
        waitPage(4);
        SwingUtilities.invokeAndWait(() -> PreviewCenter.current.surface.nextHit.doClick(0));
        waitPage(5);
        SwingUtilities.invokeAndWait(() -> PreviewCenter.current.surface.nextHit.doClick(0));
        waitPage(2);
        SwingUtilities.invokeAndWait(() -> {
            expect(PreviewCenter.current.surface.note.getText().contains("1/4"), "Hit buttons wrap across pages");
            PreviewCenter.select(hit(sheet), CHINESE, DeskStart.Config.FRAGMENT);
            PreviewCenter.toggle();
            PreviewCenter.select(hit(word), CHINESE, DeskStart.Config.FRAGMENT);
            PreviewCenter.toggle();
        });
        waitPage(1);
        expect(children[0].waitFor(5, TimeUnit.SECONDS), "Stale PDF process");
        screenshot("reader-docx");
        SwingUtilities.invokeAndWait(() -> {
            expect(PreviewCenter.page(h) == 0 && PreviewCenter.current.item.ext.equals("DOCX"), "Stale page");
            PreviewCenter.select(hit(sheet), "", DeskStart.Config.FRAGMENT);
            PreviewCenter.toggle();
        });
        waitPage(1);
        SwingUtilities.invokeAndWait(() -> {
            children[1] = PreviewCenter.current.surface.renderer.parked();
            expect(children[1] != null && children[1].isAlive(), "Sheet render worker");
            PreviewCenter.find();
            PreviewCenter.current.phrase.setText(CHINESE);
            PreviewCenter.current.phrase.postActionEvent();
        });
        waitPage(3);
        screenshot("reader-sheet");
        SwingUtilities.invokeAndWait(() -> {
            expect(PreviewCenter.current.surface.renderer.parked() == children[1], "Sheet process was not reused");
            expect(PreviewCenter.current.surface.note.getText().contains("AB64"), "Sheet search");
            if (DeskUI.frame != null) PreviewCenter.fullScreen();
            PreviewCenter.release();
            expect(!PreviewCenter.detached() && PreviewCenter.current.surface == null
                    && PreviewCenter.current.item == null && !PreviewCenter.move(1), "Release");
            if (DeskUI.frame != null) DeskUI.frame.dispose();
        });
        expect(children[1].waitFor(5, TimeUnit.SECONDS), "Sheet process left after close");
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(DeskLibrary.temp.toPath())) {
            expect(!entries.iterator().hasNext(), "Leftover preview helpers after Chinese search");
        }
    }

    private static void run(String mode) throws Exception {
        Path sandbox = Files.createTempDirectory("FolioDesk-preview-").toRealPath();
        Path profile = Files.createDirectory(sandbox.resolve("profile"));
        root = Files.createDirectory(sandbox.resolve("generated"));
        System.setProperty("desk.home", profile.toString());
        System.setProperty("pdfbox.fontcache", profile.toString());
        DeskStart.Config conf = new DeskStart.Config();
        conf.dirs.add(root.toFile());
        conf.reserve = 2;
        conf.ocr = mode.equals("zh") || mode.equals("ocr") || mode.equals("pressure") || mode.equals("columns");
        conf.language = mode.equals("ocr") ? "en-US" : "zh-Hans-CN";
        conf.validate();
        conf.save();
        DeskLibrary.cfg = DeskStart.Config.load();
        DeskLibrary.base = profile.toFile();
        DeskLibrary.temp = Files.createDirectory(profile.resolve("temp")).toFile();
        DeskLibrary.dir = Files.createDirectory(profile.resolve("indexes")).toFile();
        parser();
        bitmap();
        if (mode.equals("pressure")) { pressure(); return; }
        if (mode.equals("columns")) { columns(); return; }
        if (conf.ocr) {
            ocr(mode.equals("zh"));
            System.out.println("PASS: real Windows OCR word positions, including skew, " + conf.language);
            return;
        }
        guardrails();
        orientation();
        File pdf = pdf(), docx = word(), xlsx = sheet(true);
        sheet(false);
        text();
        controls(pdf, docx, xlsx);
        if (mode.equals("idle")) expiry(xlsx);
        System.out.println("PASS: preview PDF rotations/crops, DOCX runs/table/image, XLS/XLSX cells, text, "
                + "EXIF, scope/size, OCR bounds, isolated renderer, Swing lookup/navigation, cancellation and release");
    }

    public static void main(String[] args) {
        try {
            run(args.length > 0 ? args[0] : "");
            System.exit(0);
        } catch (Throwable problem) {
            problem.printStackTrace();
            System.exit(1);
        }
    }
}
