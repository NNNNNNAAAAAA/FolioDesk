// SPDX-License-Identifier: EPL-1.0
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;

/** Generated fixtures. "ocr" exercises English OCR and PDF rendering.
 *  "zh" is an optional regression with Windows Simplified Chinese OCR and Microsoft YaHei.
 *  Recognition rates depend on the installed Windows language pack and system font version.
 */
public final class OcrSmoke {
    @FunctionalInterface
    private interface Checked { void run() throws Exception; }

    private static void expect(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void refused(Checked fn, String detail) throws Exception {
        try {
            fn.run();
        } catch (IOException expected) { return; }
        throw new AssertionError(detail);
    }

    private static void checkSelection(File pdf, File image) throws Exception {
        OcrPages pages = OcrPages.parse(pdf, " 5，2-4、7, 2， 8 – 9 ", 1);
        expect(pages.explicit && pages.label.equals("2-5,7-9"), "Ordered unique pages");
        for (String invalid : Arrays.asList("0", "-1", "3,4,", "3--4", "5-3", "100000", "1-11",
                "1,3-12", "1..2", "1 3", "ABC"))
            refused(() -> OcrPages.parse(pdf, invalid, 1), "Accepted " + invalid);
        refused(() -> OcrPages.parse(image, "2", 1), "Image with explicit PDF pages");
        expect(!OcrPages.parse(pdf, "", 3).explicit, "Automatic prefix");
        expect(DeskLibrary.findOcr("银杉\n项目", "银杉项目") != null, "Wrapped Chinese text");
        expect(DeskLibrary.findOcr("银杉\f项目", "银杉项目") == null, "Cross-page false positive");
        int[] match = DeskLibrary.findOcr("银杉\f项目\n银杉项目", "银杉项目");
        expect(match != null && match[0] == 6, "First valid match after a page boundary");
    }

    private static void checkLegacy(Path root, File pdf, File image) throws Exception {
        Path cache = DeskLibrary.base.toPath().resolve("ocr.gz");
        File old = Files.createFile(root.resolve("legacy.pdf")).toFile();
        String key = DeskLibrary.id(pdf), plain = DeskLibrary.id(old);
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(cache)))) {
            out.writeUTF(key);
            out.writeUTF("first");
            out.writeUTF(key.replace("\t1\t", "\t3\t"));
            out.writeUTF("first\f\fthird");
            out.writeUTF(plain.replace("\t1\t", "\t3\t"));
            out.writeUTF("earlier flattened lines");
            out.writeUTF(DeskLibrary.id(image));
            out.writeUTF("image body");
        }
        byte[] before = Files.readAllBytes(cache);
        DeskLibrary.readCache();
        expect(DeskLibrary.cache.size() == 3 && !DeskLibrary.needsOcr(pdf), "Legacy counts consolidated");
        expect(PdfOpen.fromOcr(pdf, "third") == 3, "Blank page retained");
        expect(PdfOpen.fromOcr(old, "flattened") == 0, "Never invent page numbers for old text");
        expect(DeskLibrary.ocrView(old, "flattened").text.contains("earlier"), "Legacy text hidden");
        expect("first".equals(DeskLibrary.reusableOcr(pdf)), "Known first page available");
        expect(DeskLibrary.reusableOcr(old) == null, "Ambiguous pages reused");
        expect("image body".equals(DeskLibrary.reusableOcr(image)), "Image donor");
        DeskLibrary.cfg.pages = 3;
        DeskLibrary.readCache();
        expect(!DeskLibrary.needsOcr(pdf) && !DeskLibrary.needsOcr(image), "Changing page count");
        expect("first\f\fthird".equals(DeskLibrary.reusableOcr(pdf)), "Requested donor prefix");
        DeskLibrary.cfg.pages = 1;
        DeskLibrary.readCache();
        expect(Arrays.equals(before, Files.readAllBytes(cache)), "Loading rewrote legacy cache");

        OcrText kept = OcrText.create(key, "third\ffifth", OcrPages.parse(pdf, "3,5", 1));
        OcrText added = OcrText.create(key, "fourth", OcrPages.parse(pdf, "4", 1));
        OcrText joined = kept.merge(added, true);
        expect(joined.text.equals("third\ffourth\ffifth") && joined.page(2) == 5, "Sparse merge");
        expect(joined.prefix(1) == null && !joined.covers(1), "Sparse donor treated as a prefix");
        OcrText blank = OcrText.create(key, "", OcrPages.parse(pdf, "3", 1));
        refused(() -> kept.merge(blank, true), "Blank result discarded good text");
        OcrText refreshed = kept.merge(OcrText.create(key, "correction", OcrPages.parse(pdf, "5", 1)), true);
        expect("third\fcorrection".equals(refreshed.text), "Single-page replacement");
        expect("correction".equals(refreshed.view("correct").text) && refreshed.view("correct").page == 5,
                "Sparse preview");
        Files.write(cache, Arrays.copyOf(before, before.length - 4));
        DeskLibrary.readCache();
        refused(() -> DeskLibrary.recognize(pdf), "Corrupt cache overwritten");
        expect(Files.size(cache) == before.length - 4, "Corrupt cache modified");
        Files.write(cache, before);
        DeskLibrary.readCache();
    }

    private static void checkFailure(File pdf) throws Exception {
        OcrPages select = OcrPages.parse(pdf, "3,5", 1);
        IOException cause = new IOException("OCR 超时，已停止当前文件");
        OcrFailure.update(pdf, select, cause);
        OcrFailure.update(pdf, select, cause);
        DeskLibrary.readCache();
        List<OcrFailure> pending = DeskLibrary.ocrFailures();
        expect(pending.size() == 1 && pending.get(0).pages.equals("3,5")
                && pending.get(0).reason.equals(cause.getMessage()), "Persistent retry record");
        DeskLibrary.cfg.ocr = false;
        DeskLibrary.readCache();
        expect(DeskLibrary.ocrFailures().isEmpty() && DeskLibrary.cache.isEmpty(), "Disabled OCR leaks information");
        DeskLibrary.cfg.ocr = true;
        DeskLibrary.readCache();
        OcrFailure stale = DeskLibrary.ocrFailures().get(0);
        Files.write(pdf.toPath(), new byte[]{1, 2}, StandardOpenOption.APPEND);
        refused(() -> DeskLibrary.retryOcr(stale), "Retried a different file revision");
        expect(PdfOpen.fromOcr(pdf, "third") == 0, "Served stale page numbers");
        DeskLibrary.readCache();
        expect(DeskLibrary.ocrFailures().isEmpty(), "Stale failure record");
        OcrFailure.update(pdf, OcrPages.parse(pdf, "", 1), cause);
        expect(!DeskLibrary.needsOcr(pdf), "Automatic failure was not deferred");
        OcrFailure.update(pdf, OcrPages.parse(pdf, "1", 1), null);
        expect(DeskLibrary.ocrFailures().isEmpty() && DeskLibrary.needsOcr(pdf),
                "Successful explicit page did not clear the same prefix");
        OcrFailure.update(pdf, select, cause);
        DeskLibrary.clearOcrFailures();
        expect(DeskLibrary.ocrFailures().isEmpty() && !DeskLibrary.cache.isEmpty(), "Failure-only cleanup");
        OcrFailure.update(pdf, select, cause);
        DeskLibrary.clearOcrCache();
        DeskLibrary.readCache();
        expect(DeskLibrary.cache.isEmpty() && DeskLibrary.ocrFailures().isEmpty()
                && !new File(DeskLibrary.base, "ocr-failures.dat").exists(), "Cache cleanup left a retry record");
    }

    private static void search(String term, int mode, int page, String word) throws Exception {
        DeskSearch search = new DeskSearch(() -> false);
        search.run(term, mode, Collections.emptySet(), Collections.emptyList(), null);
        expect(search.hits.size() == (page == 0 ? 0 : 1), "Unexpected OCR hit count for " + term);
        if (page == 0) return;
        DeskUI.Hit hit = search.hits.get(0);
        PreviewText preview = PreviewText.read(hit, term, mode);
        expect(hit.ocrMatch && hit.ocrPage == page && preview.text.equals(word) && !preview.ranges.isEmpty(),
                "Wrong OCR jump or highlight for " + term);
    }

    private static void checkWindows(Path root) throws Exception {
        File pdf = root.resolve("扫描件 example.pdf").toFile();
        try (PDDocument doc = new PDDocument()) {
            for (String word : new String[]{"DOCUMENT", "", "ORANGE", "QUALITY", "REPORT"}) {
                PDPage page = new PDPage(new PDRectangle(400, 90));
                doc.addPage(page);
                if (word.isEmpty()) continue;
                BufferedImage image = new BufferedImage(800, 180, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = image.createGraphics();
                try {
                    g.setColor(Color.WHITE);
                    g.fillRect(0, 0, 800, 180);
                    g.setColor(Color.BLACK);
                    g.setFont(new Font("Arial", Font.BOLD, 76));
                    g.drawString(word, 35, 115);
                } finally { g.dispose(); }
                try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                    stream.drawImage(LosslessFactory.createFromImage(doc, image), 0, 0, 400, 90);
                } finally { image.flush(); }
            }
            doc.save(pdf);
        }
        byte[] original = Files.readAllBytes(pdf.toPath());
        String text = DeskLibrary.recognize(pdf, "5,3-4");
        DeskLibrary.readCache();
        expect(text.equals("ORANGE\fQUALITY\fREPORT"), "Requested pages only: " + text);
        expect(DeskLibrary.needsOcr(pdf) && DeskLibrary.reusableOcr(pdf) == null, "Sparse OCR reused as prefix");
        expect(PdfOpen.fromOcr(pdf, "ORANGE") == 3 && PdfOpen.fromOcr(pdf, "REPORT") == 5,
                "Wrong PDF jump after restart");
        expect(DeskLibrary.ocrPage(pdf, 1) == 4 && DeskLibrary.ocrView(pdf, "QUALITY").text.equals("QUALITY"),
                "Page text and position disagree");
        // No full-text index exists yet. OCR results must still be searched and previewed.
        search("QUALITY", DeskStart.Config.PHRASE, 4, "QUALITY");
        search("REPORT", DeskStart.Config.FRAGMENT, 5, "REPORT");
        search("QUA.I.Y", DeskStart.Config.REGEX, 4, "QUALITY");
        search("ORANGE REPORT", DeskStart.Config.TERMS, 3, "ORANGE");
        search("ORANGE -REPORT", DeskStart.Config.TERMS, 0, "");
        search("ORANGEQUALITY", DeskStart.Config.FRAGMENT, 0, "");
        File copy = Files.copy(pdf.toPath(), root.resolve("copy.pdf")).toFile();
        IndexDuplicates duplicates = new IndexDuplicates(() -> false);
        duplicates.accept(pdf, pdf.length());
        duplicates.accept(copy, copy.length());
        duplicates.scan();
        expect(duplicates.groups == 1 && DeskLibrary.reuseOcr(copy) == null, "Reused non-prefix PDF selection");
        DeskLibrary.recognize(pdf);
        DeskLibrary.readCache();
        expect(!DeskLibrary.needsOcr(pdf) && "DOCUMENT".equals(DeskLibrary.reusableOcr(pdf)), "New prefix lost");
        expect(PdfOpen.fromOcr(pdf, "REPORT") == 5, "Prefix overwrote explicitly selected pages");

        Path cache = DeskLibrary.base.toPath().resolve("ocr.gz");
        byte[] before = Files.readAllBytes(cache);
        refused(() -> DeskLibrary.recognize(pdf, "1,6"), "Invalid page silently cropped");
        expect(Arrays.equals(before, Files.readAllBytes(cache)), "Partial request replaced good pages");
        OcrFailure.update(pdf, OcrPages.parse(pdf, "2-3", 1), new IOException("OCR 超时"));
        DeskLibrary.readCache();
        List<OcrFailure> pending = DeskLibrary.ocrFailures();
        expect(pending.size() == 2, "Two different failed selections");
        String retried = DeskLibrary.retryOcr(pending.get(0));
        expect(retried.equals("\fORANGE"), "Retry lost the first blank page or selection");
        DeskLibrary.readCache();
        expect(DeskLibrary.ocrFailures().size() == 1 && DeskLibrary.ocrFailures().get(0).pages.equals("1,6"),
                "A successful retry removed an unrelated failure");
        expect(DeskLibrary.cache.size() == 1 && PdfOpen.fromOcr(pdf, "QUALITY") == 4,
                "Page mapping changed during retry");
        expect("DOCUMENT".equals(DeskLibrary.reuseOcr(copy)), "Verified duplicate missed its prefix");
        expect("DOCUMENT".equals(DeskLibrary.recognizeQueued(copy)), "Queued copy did not get prefix");
        expect(PdfOpen.fromOcr(copy, "DOCUMENT") == 1 && PdfOpen.fromOcr(copy, "REPORT") == 0,
                "Reused the wrong pages for a duplicate");
        refused(() -> DeskLibrary.recognize(copy, "6"), "Manual OCR incorrectly used a duplicate");
        IndexDuplicates.clear();
        expect(Arrays.equals(original, Files.readAllBytes(pdf.toPath())), "Modified input document");
        String[] scratch = DeskLibrary.temp.list((d, name) -> name.startsWith("foliodesk-ocr-"));
        expect(scratch != null && scratch.length == 0, "Private OCR workspace not cleaned");
        DeskLibrary.clearOcrCache();
    }

    private static void checkChinese(Path root) throws Exception {
        String[] words = {"采购合同", "产品检验报告", "设备安装说明", "包装规格", "质量管理", "零件编号"};
        int[] sizes = {24, 36, 48, 60, 72};
        List<File> files = new ArrayList<>();
        for (int pixels : sizes) {
            Font font = new Font("Microsoft YaHei", Font.PLAIN, pixels);
            expect("Microsoft YaHei".equalsIgnoreCase(font.getFamily(Locale.ENGLISH)),
                    "Chinese OCR fixtures require Microsoft YaHei");
            BufferedImage image = new BufferedImage(1200, 820, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            File file = root.resolve("sample-" + pixels + ".png").toFile();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, image.getWidth(), image.getHeight());
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setColor(Color.BLACK);
                g.setFont(font);
                for (int i = 0; i < words.length; i++) g.drawString(words[i], 70, 108 + i * 115);
                expect(ImageIO.write(image, "png", file), "PNG encoder");
            } finally {
                g.dispose();
                image.flush();
            }
            DeskLibrary.recognize(file);
            files.add(file);
        }
        DeskLibrary.readCache();
        expect(DeskLibrary.cache.size() == files.size(), "Chinese cache count");
        int exact = 0, hits = 0, expected = files.size() * words.length;
        boolean ordered = true;
        for (File file : files) {
            expect(!DeskLibrary.needsOcr(file), "Already recognized sample scheduled again");
            String[] lines = DeskLibrary.cache.get(DeskLibrary.id(file)).split("\\R");
            ordered &= Arrays.equals(lines, words);
            for (int i = 0; i < Math.min(lines.length, words.length); i++)
                if (words[i].equals(lines[i])) exact++;
        }
        for (String word : words) {
            DeskSearch q = new DeskSearch(() -> false);
            q.run(word, DeskStart.Config.FRAGMENT, Collections.emptySet(), Collections.emptyList(), null);
            Set<File> matched = new HashSet<>();
            for (DeskUI.Hit hit : q.hits)
                expect(hit.ocrMatch && files.contains(new File(hit.path)) && matched.add(new File(hit.path)),
                        "Unexpected or duplicate OCR match");
            hits += matched.size();
        }
        System.out.printf("Synthetic Chinese OCR: images=%d exact lines=%d/%d search=%d/%d%n",
                files.size(), exact, expected, hits, expected);
        expect(ordered && hits == expected, "Check the Windows OCR language pack and output for dropped or reordered lines");
        DeskLibrary.clearOcrCache();
    }

    private static void run(String mode) throws Exception {
        boolean windows = "ocr".equals(mode), chinese = "zh".equals(mode);
        Path sandbox = Files.createTempDirectory("FolioDesk-ocr-check-").toRealPath();
        Path profile = Files.createDirectory(sandbox.resolve("profile"));
        Path root = Files.createDirectory(sandbox.resolve("generated"));
        System.setProperty("desk.home", profile.toString());
        DeskStart.Config conf = new DeskStart.Config();
        conf.dirs.add(root.toFile());
        conf.ocr = true;
        conf.reserve = 2;
        conf.language = chinese ? "zh-Hans-CN" : "en-US";
        conf.validate();
        conf.save();
        DeskLibrary.cfg = DeskStart.Config.load();
        DeskLibrary.base = profile.toFile();
        DeskLibrary.temp = Files.createDirectory(profile.resolve("temp")).toFile();
        DeskLibrary.dir = Files.createDirectory(profile.resolve("indexes")).toFile();
        File pdf = Files.createFile(root.resolve("first.pdf")).toFile();
        File image = Files.createFile(root.resolve("image.png")).toFile();
        checkSelection(pdf, image);
        checkLegacy(root, pdf, image);
        checkFailure(pdf);
        if (windows) checkWindows(root);
        if (chinese) checkChinese(root);
        System.out.println("PASS: OCR selection, legacy and sparse cache, retry isolation, cleanup"
                + (windows ? ", real PDF rendering and Windows OCR" : chinese ? ", Chinese OCR" : ""));
    }

    public static void main(String[] args) {
        try {
            run(args.length > 0 ? args[0] : "search");
            System.exit(0);
        } catch (Throwable ex) {
            ex.printStackTrace();
            System.exit(1);
        }
    }
}
