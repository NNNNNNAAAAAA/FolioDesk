// SPDX-License-Identifier: EPL-1.0
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.*;

/** Generated documents only. "ocr" additionally runs Windows OCR and checks the
 * inverse preview transform on a faint, rotated raster. */
public final class OcrSmoke26 {
    private static Path root, cache;

    private static void expect(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void configure() throws Exception {
        Path sandbox = Files.createTempDirectory("FolioDesk-ocr26-").toRealPath();
        Path profile = Files.createDirectory(sandbox.resolve("profile"));
        root = Files.createDirectory(sandbox.resolve("generated"));
        cache = profile.resolve("ocr.gz");
        System.setProperty("desk.home", profile.toString());
        System.setProperty("pdfbox.fontcache", profile.toString());
        ImageIO.setUseCache(false);
        DeskStart.Config conf = new DeskStart.Config();
        conf.dirs.add(root.toFile());
        conf.reserve = 2;
        conf.ocr = true;
        conf.pages = 10;
        conf.batch = 2;
        conf.ocrIdlePages = 10;
        conf.language = "en-US";
        conf.validate();
        DeskLibrary.cfg = conf;
        DeskLibrary.base = profile.toFile();
        DeskLibrary.temp = Files.createDirectory(profile.resolve("temp")).toFile();
        DeskLibrary.dir = Files.createDirectory(profile.resolve("indexes")).toFile();
        DeskLibrary.readCache();
    }

    private static BufferedImage label(String text, int shade, double angle) {
        BufferedImage image = new BufferedImage(1200, 420, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 1200, 420);
            g.rotate(Math.toRadians(angle), 600, 210);
            g.setColor(new Color(shade, shade, shade));
            g.setFont(new Font("Arial", Font.BOLD, 76));
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.drawString(text, 100, 145);
            g.drawString("DOCUMENT", 600, 310);
        } finally { g.dispose(); }
        return image;
    }

    private static OcrQuality sample(BufferedImage image) {
        BufferedImage small = new BufferedImage(384, 134, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = small.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            g.drawImage(image, 0, 0, 384, 134, null);
            byte[] pixels = new byte[384 * 134];
            for (int i = 0; i < pixels.length; i++) pixels[i] = (byte)small.getRGB(i % 384, i / 384);
            return OcrQuality.measure(pixels, 384, 134);
        } finally { g.dispose(); small.flush(); image.flush(); }
    }

    private static void quality() {
        expect(sample(label("QUALITY", 0, 0)) == OcrQuality.KEEP, "Clean text resampled");
        expect(OcrQuality.probe("GRAY 384 384 BAD") == OcrQuality.KEEP, "Untrusted dimensions");
        expect(OcrQuality.measure(new byte[384 * 72], 384, 72) == OcrQuality.KEEP, "Blank enhanced");
        byte[] thin = new byte[384 * 134];
        Arrays.fill(thin, (byte)255);
        for (int y : new int[]{40, 72, 104}) for (int x = 20; x < 364; x++)
            if (x % 15 < 11) thin[(y - x / 14) * 384 + x] = 0;
        expect(OcrQuality.measure(thin, 384, 134) == OcrQuality.KEEP, "Thin strokes resampled");
        OcrQuality clear = sample(label("QUALITY", 0, 6));
        expect(Math.abs(clear.tenths - 60) <= 10 && clear.black == 0, "Bold text lost deskew");
        for (int angle : new int[]{-65, 60}) {
            OcrQuality decision = sample(label("QUALITY", 233, angle / 10.0));
            expect(Math.abs(decision.tenths - angle) <= 10 && decision.black >= 225,
                    "Bad measured angle or intensity " + decision.command());
        }
    }

    private static void text(PDPageContentStream stream, String s, int y, int size) throws IOException {
        stream.beginText();
        stream.setFont(PDType1Font.HELVETICA_BOLD, size);
        stream.newLineAtOffset(25, y);
        stream.showText(s);
        stream.endText();
    }

    private static File pdf(boolean scans) throws IOException {
        File file = root.resolve(scans ? "mixed.pdf" : "native.pdf").toFile();
        try (PDDocument pdf = new PDDocument()) {
            BufferedImage label = label("QUALITY", 0, 0);
            PDImageXObject bitmap = LosslessFactory.createFromImage(pdf, label);
            label.flush();
            OcrCoverage.Kind[] kinds = {OcrCoverage.Kind.TEXT, OcrCoverage.Kind.BLANK,
                    OcrCoverage.Kind.TEXT, OcrCoverage.Kind.TEXT, OcrCoverage.Kind.SCAN, OcrCoverage.Kind.MIXED};
            for (int i = 0; i < (scans ? kinds.length : 4); i++) {
                PDPage page = new PDPage(new PDRectangle(400, 180));
                pdf.addPage(page);
                try (PDPageContentStream stream = new PDPageContentStream(pdf, page)) {
                    if (i == 0) text(stream, "PRIMARY", 70, 38);
                    if (i == 2) {
                        stream.drawImage(bitmap, 20, 25, 30, 10);
                        text(stream, "SMALL LOGO", 86, 24);
                    }
                    if (i >= 3) stream.drawImage(bitmap, 0, 0, 400, 140);
                    if (i == 3) for (int y : new int[]{25, 70, 110})
                        text(stream, "Already searchable across the scan", y, 14);
                    if (i == 5) text(stream, "Page 6", 150, 18);
                }
                OcrCoverage.Kind kind = OcrCoverage.inspect(page);
                expect(kind == kinds[i], "Page " + (i + 1) + " was " + kind);
            }
            pdf.save(file);
        }
        return file;
    }

    private static void nativePages(File nativePdf) throws Exception {
        // A missing Windows model must be irrelevant for pages with no gaps.
        String key = DeskLibrary.id(nativePdf);
        OcrText result = OcrWorker.fill(nativePdf, "zz-ZZ", key, null, 10);
        expect(result.text.equals("\f\f\f") && result.total == 4 && result.covers(10),
                "Text/blank pages launched OCR or lost EOF");
        OcrText old = OcrText.create(key, "MANUAL", OcrPages.parse(nativePdf, "2", 1));
        expect(OcrPages.missing(old, 1, 4).label.equals("1,3-4"), "Sparse page planning");
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(cache)))) {
            old.write(out);
        }
        DeskLibrary.readCache();
        DeskLibrary.recognizeQueued(nativePdf);
        DeskLibrary.readCache();
        OcrText sparse = DeskLibrary.cachedOcr(key);
        expect(sparse.text.equals("\fMANUAL\f\f") && sparse.total == 4 && !DeskLibrary.needsOcr(nativePdf),
                "Batch erased the manual result or did not record coverage");
        DeskLibrary.clearOcrCache();
        DeskLibrary.cfg.ocrIdle = true;
        OcrBackground.reload();
        OcrBackground.enqueue(Collections.singletonList(nativePdf));
        expect(OcrBackground.snapshot().active == 1, "Missing native PDF in queue");
        OcrBackground.step(() -> {}, OcrWorker::idle);
        OcrText checked = DeskLibrary.cachedOcr(key);
        String failure = DeskLibrary.ocrFailures().isEmpty() ? "" : DeskLibrary.ocrFailures().get(0).reason;
        expect(OcrBackground.snapshot().active == 0 && !OcrBackground.wanted(nativePdf)
                && checked != null && checked.counted(10) == 4 && OcrBackground.summary().contains("已检查 4 页"),
                "Idle native run not completed in one step: " + OcrBackground.summary() + " " + failure);
        DeskLibrary.cfg.ocrIdle = false;
        DeskLibrary.clearOcrCache();
    }

    private static void capacity(File pdf) throws Exception {
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(cache)))) {
            for (int i = 0; i < DeskLibrary.OCR_ENTRIES; i++) {
                out.writeUTF(DeskLibrary.id(root.resolve("kept-" + i + ".png").toFile()));
                out.writeUTF("manual");
            }
        }
        byte[] before = Files.readAllBytes(cache);
        DeskLibrary.readCache();
        try {
            DeskLibrary.recognizeQueued(pdf);
            throw new AssertionError("Batch evicted an existing manual entry");
        } catch (DeskLibrary.OcrCapacity expected) {
            expect(Arrays.equals(before, Files.readAllBytes(cache)) && DeskLibrary.ocrFailures().isEmpty(),
                    "Full cache modified or turned into a failed-page retry");
        }
        DeskLibrary.clearOcrCache();
    }

    private static String raw(File file) throws Exception {
        Process child = OcrSession.command("-Language", "en-US").directory(DeskLibrary.temp).start();
        try {
            try (OutputStream input = child.getOutputStream()) {
                input.write((file.getCanonicalPath() + "\n").getBytes(StandardCharsets.UTF_8));
            }
            if (!child.waitFor(45, TimeUnit.SECONDS) || child.exitValue() != 0) throw new IOException("Baseline");
            try (BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream(), "UTF-8"))) {
                StringBuilder all = new StringBuilder();
                for (String line; (line = out.readLine()) != null;) all.append(line).append(' ');
                return all.toString().trim();
            }
        } finally { if (child.isAlive()) child.destroyForcibly(); }
    }

    private static void boxes(VisualPage.Lines words, String term, int x, int y) {
        List<VisualPage.Spot> spots = ViewOcr.find(words, 1, term);
        expect(spots.size() == 1 && spots.get(0).ocr, "No preview for " + term);
        Rectangle box = spots.get(0).boxes.get(0);
        expect(Math.abs(x - box.getCenterX()) < 36 && Math.abs(y - box.getCenterY()) < 23
                && box.x >= 0 && box.y >= 0 && box.getMaxX() <= 1200 && box.getMaxY() <= 420,
                "Highlight shifted after deskew: " + term + " " + box);
    }

    private static void windows(File nativePdf, File mixed) throws Exception {
        byte[] source = Files.readAllBytes(mixed.toPath());
        String answer = DeskLibrary.recognizeQueued(mixed);
        String[] parts = answer.split("\f", -1);
        expect(parts.length == 6 && answer.startsWith("\f\f\f\f") && parts[4].contains("QUALITY")
                && parts[5].contains("QUALITY"), "Mixed document page mapping: " + answer);
        DeskLibrary.readCache();
        expect(!DeskLibrary.needsOcr(mixed) && DeskLibrary.ocrView(mixed, "QUALITY").page == 5,
                "Stored PDF jump");
        expect(Arrays.equals(source, Files.readAllBytes(mixed.toPath())), "Rewrote PDF");
        DeskLibrary.recognizeQueued(nativePdf);
        expect(DeskLibrary.recognize(nativePdf, "1").contains("PRIMARY"),
                "Manual request did not override the skip");
        DeskLibrary.clearOcrCache();
    }

    private static void photo() throws Exception {
        BufferedImage image = label("QUALITY", 233, 6);
        File file = root.resolve("faint.png").toFile();
        ImageIO.write(image, "png", file);
        byte[] original = Files.readAllBytes(file.toPath());
        String baseline = raw(file);
        OcrSession.Report report = new OcrSession.Report();
        String improved = DeskLibrary.recognize(file, "", report);
        System.out.println("Synthetic faint +6 degrees, raw=[" + baseline + "], prepared=[" +
                improved.replace('\n', ' ') + "]");
        expect(report.status(improved).contains("已纠偏") && report.status(improved).contains("已增强对比度"),
                "Missing image corrections: " + report.status(improved));
        expect(improved.contains("QUALITY") && improved.contains("DOCUMENT"), "Faint OCR");
        byte[] before = Files.readAllBytes(cache);
        DeskUI.Hit hit = new DeskUI.Hit(file.getPath(), file.lastModified(), 1);
        PreviewPipe pipe = new PreviewPipe(hit, "QUALITY", 0, true);
        try {
            VisualPage.Lines words = ViewOcr.scan(pipe, image);
            boxes(words, "QUALITY", 280, 85);
            boxes(words, "DOCUMENT", 820, 305);
        } finally { pipe.cancel(); image.flush(); }
        expect(Arrays.equals(original, Files.readAllBytes(file.toPath()))
                && Arrays.equals(before, Files.readAllBytes(cache)), "Preview modified image or cache");
    }

    public static void main(String[] args) {
        try {
            configure();
            quality();
            if (args.length > 0 && "photo".equals(args[0])) {
                photo();
                System.out.println("PASS: faint rotated image and inverse highlights");
                System.exit(0);
            }
            File nativePdf = pdf(false), mixed = pdf(true);
            nativePages(nativePdf);
            capacity(mixed);
            boolean live = args.length > 0 && "ocr".equals(args[0]);
            if (live) {
                windows(nativePdf, mixed);
                photo();
            }
            String[] files = DeskLibrary.temp.list();
            expect(files != null && files.length == 0, "Temporary images retained");
            System.out.println("PASS: OCR page classification, sparse fill, idle native run, contrast and skew"
                    + (live ? ", Windows OCR, mixed document jumps and inverse highlights" : ""));
            System.exit(0);
        } catch (Throwable problem) {
            problem.printStackTrace();
            System.exit(1);
        }
    }
}
