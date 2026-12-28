// SPDX-License-Identifier: EPL-1.0

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;

/** Generated fixtures only. search: cache migration, ocr: also English OCR,
 * full: Chinese, German and English Windows packs with Microsoft YaHei.
 * baseline: fixed-language controls for the same documents.
 */
public final class OcrMultilingual17 {
    private static final String ZH = "zh-Hans-CN", EN = "en-US", DE = "de-DE";
    private static final String AUTO = "auto-zh-en-de", MIX = "mix-zh-en-de";
    private static final String[] ORDER = {
        "采购合同 Purchase Order PO-4820", "产品型号 Model AX-902",
        "库存清单  Total 125.50 EUR", "Lieferung für München  Größe  Maß  Straße"
    };
    private static final String[] PAGES = {
        "设备安装说明", "", "Quality inspection report", "Prüfbericht für größere Geräte"
    };
    private static Path root, cache;

    private static void expect(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void mode(String language) throws Exception {
        DeskLibrary.cfg.language = language;
        DeskLibrary.cfg.save();
        DeskLibrary.cfg = DeskStart.Config.load();
        expect(language.equals(DeskLibrary.cfg.language), "Setting lost: " + language);
        DeskLibrary.readCache();
    }

    private static void cacheMigration() throws Exception {
        File png = Files.createFile(root.resolve("legacy.png")).toFile();
        File pdf = Files.createFile(root.resolve("legacy.pdf")).toFile();
        File sparse = Files.createFile(root.resolve("picked.pdf")).toFile();
        OcrText first = OcrText.create(DeskLibrary.id(png), "可用文字", OcrPages.parse(png, "", 1));
        OcrText blank = OcrText.create(DeskLibrary.id(png), "", OcrPages.parse(png, "", 1));
        expect(first.overlay(blank).text.equals(first.text) && blank.overlay(first).text.equals(first.text),
                "Empty image reading obscured a compatible result");
        OcrText beforePages = OcrText.create(DeskLibrary.id(pdf), "甲\f\f丙", OcrPages.parse(pdf, "1,2,3", 3));
        OcrText afterPages = OcrText.create(DeskLibrary.id(pdf), "\f乙\f丁", OcrPages.parse(pdf, "1,2,3", 3));
        expect(beforePages.overlay(afterPages).text.equals("甲\f乙\f丁")
                && afterPages.overlay(beforePages).text.equals("甲\f乙\f丙"), "Empty PDF page erased content");
        try {
            first.merge(blank, true);
            throw new AssertionError("Empty refresh accepted for a good page");
        } catch (IOException expected) {}
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(cache)))) {
            out.writeUTF(DeskLibrary.id(png));
            out.writeUTF("旧语言图片");
            // The automatic result must win for page 3 even when the legacy record comes last.
            String current = AUTO + DeskLibrary.id(pdf).substring(ZH.length());
            OcrText update = OcrText.create(current, "新货架", OcrPages.parse(pdf, "3", 4));
            out.writeUTF(update.key);
            out.writeUTF(update.text);
            out.writeUTF(DeskLibrary.id(pdf));
            out.writeUTF("项目\f\f库存\f清单");
            OcrText picked = OcrText.create(DeskLibrary.id(sparse), "三\f五", OcrPages.parse(sparse, "3,5", 4));
            out.writeUTF(picked.key);
            out.writeUTF(picked.text);
        }
        byte[] before = Files.readAllBytes(cache);
        DeskLibrary.readCache();
        expect(DeskLibrary.cache.size() == 3 && PdfOpen.fromOcr(sparse, "五") == 5, "Legacy page map");
        OcrFailure.update(sparse, OcrPages.parse(sparse, "7", 4), new IOException("OCR 超时"));
        for (String lang : new String[]{AUTO, MIX, "mix-zh-de", "mix-zh-en", "mix-en-de", EN, DE}) {
            mode(lang);
            if (AUTO.equals(lang)) {
                expect(!DeskLibrary.needsOcr(png) && !DeskLibrary.needsOcr(pdf), "Repeated automatic work");
                expect("旧语言图片".equals(DeskLibrary.cache.get(DeskLibrary.id(png)))
                        && PdfOpen.fromOcr(pdf, "项目") == 1 && PdfOpen.fromOcr(pdf, "新货架") == 3
                        && PdfOpen.fromOcr(pdf, "库存") == 0 && PdfOpen.fromOcr(pdf, "清单") == 4
                        && PdfOpen.fromOcr(sparse, "五") == 5,
                        "Automatic mode lost a legacy page or ignored the update");
            } else {
                expect(DeskLibrary.needsOcr(png) && DeskLibrary.needsOcr(pdf) && DeskLibrary.cache.isEmpty(),
                        "Explicit language used another mode's data: " + lang);
            }
            expect(DeskLibrary.needsOcr(sparse), "Sparse selection counted as a complete prefix: " + lang);
            expect(DeskLibrary.reusableOcr(pdf) == null && DeskLibrary.reusableOcr(png) == null,
                    "Unrelated language used as a duplicate donor: " + lang);
            expect(DeskLibrary.ocrFailures().isEmpty(), "Retry escaped selected mode: " + lang);
        }
        mode(ZH);
        expect(Arrays.equals(before, Files.readAllBytes(cache)), "Changing language rewrote legacy data");
        expect("旧语言图片".equals(DeskLibrary.reusableOcr(png)) && PdfOpen.fromOcr(pdf, "库存") == 3
                && PdfOpen.fromOcr(pdf, "新货架") == 0
                && PdfOpen.fromOcr(sparse, "五") == 5 && DeskLibrary.ocrFailures().size() == 1,
                "Switching back lost a page or a retry");
        mode(AUTO);
        Files.write(png.toPath(), new byte[]{1}, StandardOpenOption.APPEND);
        expect(DeskLibrary.needsOcr(png), "New revision was skipped");
        DeskLibrary.clearOcrCache();
    }

    private static BufferedImage raster(int width, int height, String family, String... lines) {
        return raster(width, height, family, 48, lines);
    }

    private static BufferedImage raster(int width, int height, String family, int fontSize, String... lines) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, width, height);
            g.setColor(Color.BLACK);
            Font font = new Font(family, Font.PLAIN, fontSize);
            expect(family.equalsIgnoreCase(font.getFamily(Locale.ENGLISH)), "Missing fixture font " + family);
            g.setFont(font);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            for (int i = 0; i < lines.length; i++) {
                expect(font.canDisplayUpTo(lines[i]) == -1 && g.getFontMetrics().stringWidth(lines[i]) < width - 80,
                        "Fixture cannot be rendered");
                g.drawString(lines[i], 60, 104 + i * 130);
            }
        } finally { g.dispose(); }
        return image;
    }

    private static File image(boolean mixed) throws IOException {
        File file = root.resolve("order.png").toFile();
        BufferedImage image = mixed ? raster(1750, 620, "Microsoft YaHei", ORDER)
                : raster(1200, 240, "Arial", "Quality inspection report");
        try { expect(ImageIO.write(image, "png", file), "PNG encoder"); }
        finally { image.flush(); }
        return file;
    }

    // One point maps to three pixels in the OCR renderer. No embedded text.
    private static File pdf() throws IOException {
        File file = root.resolve("scans.pdf").toFile();
        try (PDDocument doc = new PDDocument()) {
            for (String text : PAGES) {
                PDPage pg = new PDPage(new PDRectangle(534, 80));
                doc.addPage(pg);
                if (text.isEmpty()) continue;
                BufferedImage image = raster(1602, 240, "Microsoft YaHei", text);
                try (PDPageContentStream stream = new PDPageContentStream(doc, pg)) {
                    stream.drawImage(LosslessFactory.createFromImage(doc, image), 0, 0, 534, 80);
                } finally { image.flush(); }
            }
            doc.save(file);
        }
        return file;
    }

    private static void once(String text, String... terms) {
        for (String term : terms) {
            int pos = text.indexOf(term);
            expect(pos >= 0 && pos == text.lastIndexOf(term), "Missing or repeated " + term + " in " + text);
        }
    }

    private static void search(File file, int page, String term) throws Exception {
        DeskSearch search = new DeskSearch(() -> false);
        search.run(term, DeskStart.Config.FRAGMENT, Collections.emptySet(), Collections.emptyList(), null);
        expect(search.hits.size() == 1, "Expected one result for " + term);
        DeskUI.Hit hit = search.hits.get(0);
        PreviewText preview = PreviewText.read(hit, term, DeskStart.Config.FRAGMENT);
        expect(file.equals(new File(hit.path)) && hit.ocrMatch
                && (hit.ocrPage == page || !OcrPages.pdf(file) && hit.ocrPage == 0)
                && preview.text.contains(term) && !preview.ranges.isEmpty(), "Search/preview mismatch: " + term);
    }

    private static void records(int expected) throws IOException {
        // One persisted result per document and mode, never one per OCR engine.
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(Files.newInputStream(cache)))) {
            for (int i = 0; i < expected; i++) {
                in.readUTF();
                in.readUTF();
            }
            expect(in.read() == -1, "Extra OCR records on disk");
        }
    }

    private static void preview(File image, String... terms) throws Exception {
        byte[] before = Files.readAllBytes(cache);
        DeskUI.Hit hit = new DeskUI.Hit(image.getPath(), image.lastModified(), (image.length() + 1023) / 1024);
        PreviewPipe request = new PreviewPipe(hit, terms[0], 0, true);
        try {
            CompletableFuture<VisualPage> rendered = new CompletableFuture<>();
            request.preview(rendered::complete, m -> rendered.completeExceptionally(new IOException(m)));
            VisualPage page = rendered.get(32, TimeUnit.SECONDS);
            long reusing = 0;
            for (int i = 0; i < terms.length; i++) {
                CompletableFuture<List<VisualPage.Spot>> words = new CompletableFuture<>();
                request.boxes(page.image, 1, terms[i], i == 0 ? PreviewPipe.BOX_BUDGET : 2500,
                        words::complete, m -> words.completeExceptionally(new IOException(m)));
                List<VisualPage.Spot> spots = words.get(40, TimeUnit.SECONDS);
                if (i == 0) reusing = System.nanoTime();
                expect(spots.size() == 1 && spots.get(0).ocr && spots.get(0).page == 1,
                        "Wrong number of word boxes: " + terms[i]);
                if (i == 0 && AUTO.equals(DeskLibrary.cfg.language)) {
                    String label = spots.get(0).label;
                    expect(label.contains("英语"), "Missing English detection: " + label);
                    if (terms.length > 1)
                        expect(label.contains("中文") && label.contains("德语"), "Missing mixed language label: " + label);
                }
                int ink = 0;
                for (Rectangle r : spots.get(0).boxes) {
                    expect(Math.abs(r.getCenterY() - (88 + i * 130)) < 50, "Wrong row for " + terms[i]);
                    if (terms.length > 1)
                        expect(i == 0 ? r.getCenterX() < 500 : r.getCenterX() > 265,
                                "Wrong column for " + terms[i]);
                    for (int y = r.y; y < r.y + r.height; y++)
                        for (int x = r.x; x < r.x + r.width; x++)
                            if ((page.image.getRGB(x, y) & 255) < 128) ink++;
                }
                expect(ink > 35, "Highlight missed the glyphs: " + terms[i]);
            }
            System.out.printf("Preview: %d terms, subsequent lookups %d ms, compact=%s%n", terms.length,
                    (System.nanoTime() - reusing) / 1000000, PreviewPipe.compact());
        } finally { request.cancel(); }
        expect(Arrays.equals(before, Files.readAllBytes(cache)), "Preview changed OCR cache");
    }

    private static void baseline(File order, File scans) throws Exception {
        for (String lang : new String[]{ZH, EN, DE}) {
            System.out.println("Fixed " + lang + " order: " + OcrWorker.recognize(order, 1, lang).replace('\n', '|'));
            int pg = ZH.equals(lang) ? 1 : EN.equals(lang) ? 3 : 4;
            String value = OcrWorker.recognize(scans, OcrPages.parse(scans, String.valueOf(pg), 1), lang);
            System.out.println("Fixed " + lang + " PDF " + pg + ": " + value);
            once(value, pg == 1 ? "设备安装" : pg == 3 ? "inspection" : "Geräte");
        }
        mode(DE);
        DeskLibrary.recognize(order);
        search(order, 1, "AX-902");
        preview(order, "Purchase", "AX-902", "125.50", "München");
    }

    private static void full(File order, File scans) throws Exception {
        byte[] before = Files.readAllBytes(order.toPath()), pdf = Files.readAllBytes(scans.toPath());
        mode(AUTO);
        String mixed = DeskLibrary.recognizeQueued(order);
        System.out.println("Automatic order: " + mixed.replace('\n', '|'));
        once(mixed, "采购合同", "Purchase", "PO-4820", "Model", "AX-902", "Total", "125.50", "München");
        String pages = DeskLibrary.recognizeQueued(scans);
        System.out.println("Automatic PDF: " + pages.replace('\f', '|'));
        String[] parts = pages.split("\f", -1);
        expect(parts.length == 4 && parts[1].trim().isEmpty(), "Blank page not preserved");
        once(parts[0], "设备安装");
        once(parts[2], "inspection");
        once(parts[3], "Geräte");
        DeskLibrary.readCache();
        expect(DeskLibrary.cache.size() == 2 && !DeskLibrary.needsOcr(order) && !DeskLibrary.needsOcr(scans)
                && pages.equals(DeskLibrary.reusableOcr(scans)), "Merged OCR cache coverage");
        records(2);
        for (String term : new String[]{"采购合同", "AX-902", "125.50", "München"}) search(order, 1, term);
        search(scans, 1, "设备安装");
        search(scans, 3, "inspection");
        search(scans, 4, "Geräte");
        preview(order, "采购合同", "AX-902", "125.50", "München");
        mode(MIX);
        expect(DeskLibrary.needsOcr(order) && DeskLibrary.needsOcr(scans) && DeskLibrary.cache.isEmpty(),
                "Forced mode mistook automatic results for its own");
        once(DeskLibrary.recognize(order), "采购合同", "AX-902", "125.50", "München");
        // Exercise the colour pipe if the runtime has enough headroom. It may
        // still choose the compact path on a low-memory host or a tiny test JVM.
        System.clearProperty("desk.preview.compact");
        preview(order, "采购合同", "AX-902", "125.50", "München");
        DeskLibrary.recognize(scans, "4");
        DeskLibrary.recognize(scans, "1");
        DeskLibrary.readCache();
        expect(PdfOpen.fromOcr(scans, "设备安装") == 1 && PdfOpen.fromOcr(scans, "Geräte") == 4,
                "Manual page requests lost results");
        records(4);
        mode(AUTO);
        expect(mixed.equals(DeskLibrary.reusableOcr(order)) && pages.equals(DeskLibrary.reusableOcr(scans)),
                "Manual changes damaged another mode");
        for (String lang : new String[]{"mix-zh-de", "mix-zh-en", "mix-en-de"}) {
            String result = OcrWorker.recognize(order, 1, lang);
            once(result, "PO-4820", "AX-902", "125.50");
            if (lang.contains("zh")) once(result, "采购合同");
            else expect(!result.contains("采购合同"), "Custom selection ran an unselected recognizer");
            if (lang.contains("de")) once(result, "München");
        }
        expect(Arrays.equals(before, Files.readAllBytes(order.toPath())) && Arrays.equals(pdf, Files.readAllBytes(scans.toPath())),
                "Source modified");
        expect(Files.size(cache) < 16384, "Unexpected OCR cache growth");
        System.out.println("Two documents, automatic + mixed cache: " + Files.size(cache) + " bytes");
    }

    private static void labels() throws Exception {
        mode(AUTO);
        File file = root.resolve("labels.png").toFile();
        BufferedImage image = raster(1750, 620, "Microsoft YaHei", 38,
            "中英文测试  Product name  Artikelgröße", "送货地址 Münchner Straße 42",
            "交货日期 Delivery date 2026-01-19", "订单号 Order ID A78359");
        try { expect(ImageIO.write(image, "png", file), "PNG encoder"); }
        finally { image.flush(); }
        OcrSession.Report report = new OcrSession.Report();
        String text = DeskLibrary.recognize(file, "", report);
        System.out.println("Short labels: " + text.replace('\n', '|') + " / " + report.status(text));
        once(text, "中英文测试", "Artikelgröße", "送货地址", "Münchner", "交货日期", "2026-01-19", "订单号", "A78359");
        expect(report.status(text).contains("中文、英语、德语"), "Missing page language summary");
        search(file, 1, "订单号");
        preview(file, "中英文测试", "Münchner", "2026-01-19", "A78359");
    }

    private static void run(Path sandbox, String test) throws Exception {
        Path profile = Files.createDirectory(sandbox.resolve("profile"));
        root = Files.createDirectory(sandbox.resolve("generated"));
        cache = profile.resolve("ocr.gz");
        System.setProperty("desk.home", profile.toString());
        System.setProperty("pdfbox.fontcache", profile.toString());
        System.setProperty("desk.preview.compact", "true");
        ImageIO.setUseCache(false);
        DeskStart.Config conf = new DeskStart.Config();
        conf.dirs.add(root.toFile());
        conf.ocr = true;
        conf.reserve = 2;
        conf.pages = 4;
        conf.language = ZH;
        conf.validate();
        conf.save();
        DeskLibrary.cfg = DeskStart.Config.load();
        DeskLibrary.base = profile.toFile();
        DeskLibrary.temp = Files.createDirectory(profile.resolve("temp")).toFile();
        DeskLibrary.dir = Files.createDirectory(profile.resolve("indexes")).toFile();
        if ("baseline".equals(test)) {
            baseline(image(true), pdf());
        } else {
            cacheMigration();
            if ("full".equals(test)) {
                full(image(true), pdf());
                labels();
            }
            if ("ocr".equals(test)) {
                mode(AUTO);
                File english = image(false);
                once(DeskLibrary.recognize(english), "inspection");
                search(english, 1, "inspection");
                preview(english, "inspection");
            }
        }
        String[] leftover = DeskLibrary.temp.list();
        expect(leftover != null && leftover.length == 0, "Temporary files remain: " + Arrays.toString(leftover));
        System.out.printf("PASS: multilingual OCR %s, heap cap %d MiB%n", test, Runtime.getRuntime().maxMemory() >> 20);
    }

    private static void check(String test) throws Exception {
        expect(test.matches("search|ocr|full|baseline"), "Expected search, ocr, full or baseline");
        Path sandbox = Files.createTempDirectory("FolioDesk-languages-").toRealPath();
        try { run(sandbox, test); }
        finally {
            // Only our private, newly created fixture tree. Never follow links.
            Files.walkFileTree(sandbox, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) throws IOException {
                    if (a.isOther() || a.isSymbolicLink() || !dir.toRealPath().startsWith(sandbox))
                        throw new IOException("Unexpected link under test directory");
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes a) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                    if (e != null) throw e;
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    public static void main(String[] args) {
        try {
            check(args.length == 0 ? "search" : args[0]);
            System.exit(0);
        } catch (Throwable problem) {
            problem.printStackTrace();
            System.exit(1);
        }
    }
}
