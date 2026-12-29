// SPDX-License-Identifier: EPL-1.0

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import javax.swing.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;

/** Generated fixtures only. Pass "ocr" to also exercise Windows OCR and the PDF renderer. */
public final class OcrBackground21 {
    private static Path root, profile, list, cache;
    private static final OcrSession.Check GO = () -> {};
    private static final OcrBackground.Reader NEVER = (file, pages, lang, gate) -> {
        throw new AssertionError("Unexpected recognition " + file.getName() + " page " + pages.label);
    };

    private static void expect(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static File sample(String name) throws IOException {
        return Files.write(root.resolve(name), new byte[]{11, 12, 13}).toFile();
    }

    private static void reload() throws Exception {
        DeskLibrary.cfg = DeskStart.Config.load();
        DeskLibrary.readCache();
        OcrBackground.reload();
    }

    private static void configure() throws Exception {
        Path sandbox = Files.createTempDirectory("FolioDesk-ocr-background-").toRealPath();
        profile = Files.createDirectory(sandbox.resolve("profile"));
        root = Files.createDirectory(sandbox.resolve("fixtures"));
        list = profile.resolve("ocr-queue.dat");
        cache = profile.resolve("ocr.gz");
        System.setProperty("desk.home", profile.toString());
        DeskStart.Config config = new DeskStart.Config();
        config.dirs.add(root.toFile());
        config.reserve = 2;
        config.ocr = true;
        config.language = "en-US";
        config.validate();
        config.save();
        DeskLibrary.base = profile.toFile();
        DeskLibrary.temp = Files.createDirectory(profile.resolve("temp")).toFile();
        DeskLibrary.dir = Files.createDirectory(profile.resolve("indexes")).toFile();
        reload();
        File file = sample("manual.png");
        expect(!OcrBackground.enabled() && OcrBackground.collectLimit() == 0, "Manual-only profile changed");
        OcrBackground.enqueue(Collections.singletonList(file));
        expect(Files.notExists(list), "Manual mode created a queue");
        config.batch = 2;
        config.save();
        reload();
        expect(OcrBackground.collectLimit() == 2 && OcrBackground.wanted(file), "Legacy synchronous batch changed");
        config.ocrIdle = true;
        config.ocrIdlePages = 30;
        config.save();
        reload();
        expect(OcrBackground.enabled() && DeskLibrary.cfg.ocrIdlePages == 30, "Background options round-trip");
        expect(OcrBackground.idleTime(0x00001000, 0xffff1000) == 65536L, "Tick counter wraparound");
        expect(OcrBackground.idleTime(4, 33) == 0, "Future timestamp treated as idle");
    }

    private static void lifecycle() throws Exception {
        File a = sample("first.pdf"), b = sample("样例.png"), c = sample("third.pdf");
        File outside = Files.write(profile.resolve("outside.jpg"), new byte[]{2}).toFile();
        OcrBackground.enqueue(Arrays.asList(a, a, b, c, outside, sample("ignore.txt")));
        expect(OcrBackground.snapshot().active == 3 && !OcrBackground.wanted(a), "Filtering, refill or deduplication");
        OcrBackground.promote(c);
        reload();
        expect(OcrBackground.snapshot().first().file.equals(c), "Priority did not survive restart");
        OcrBackground.remove(OcrBackground.snapshot().first());
        OcrBackground.enqueue(Collections.singletonList(c));
        byte[] before = Files.readAllBytes(list);
        try {
            OcrBackground.step(GO, (file, pages, lang, gate) -> { throw new InterruptedIOException(); });
            throw new AssertionError("Interruption ignored");
        } catch (InterruptedIOException expected) {}
        expect(Arrays.equals(before, Files.readAllBytes(list)) && Files.notExists(cache)
                && DeskLibrary.ocrFailures().isEmpty(), "Cancellation was recorded as a permanent failure");
        List<String> order = new ArrayList<>();
        OcrBackground.Reader read = (file, pages, lang, gate) -> {
            int p = pages.numbers[0];
            order.add(file.getName() + p);
            return new OcrWorker.IdlePage("Document " + p, p == 0 ? 0 : 2);
        };
        OcrBackground.step(GO, read);
        expect(OcrBackground.snapshot().first().file.equals(b), "Did not rotate the first batch");
        OcrBackground.pause(true);
        reload();
        expect(OcrBackground.snapshot().paused, "Lost pause on restart");
        OcrBackground.step(GO, NEVER);
        OcrBackground.pause(false);
        OcrBackground.step(GO, read);
        reload();
        expect(OcrBackground.snapshot().first().next() == 2, "Lost page cursor");
        expect(DeskLibrary.ocrView(a, "Document").page == 1, "Missing already saved page");
        OcrBackground.step(GO, read);
        expect(!OcrBackground.wanted(a), "Requeued PDF whose physical length is below the requested prefix");
        OcrBackground.step(GO, read);
        byte[] stale = Files.readAllBytes(list);
        OcrBackground.step(GO, read);
        expect(order.equals(Arrays.asList("first.pdf1", "样例.png0", "first.pdf2", "third.pdf1", "third.pdf2")),
                "Incorrect per-batch order: " + order);
        expect(Files.notExists(list), "Completed queue not reclaimed");
        // Crash after cache rename, before queue rename. Never read a completed page twice.
        Files.write(list, stale);
        reload();
        OcrBackground.step(GO, NEVER);
        expect(Files.notExists(list), "Completed job not reconciled after restart");
        DeskLibrary.clearOcrCache();
    }

    private static void changes() throws Exception {
        File file = sample("revision.pdf");
        OcrBackground.enqueue(Collections.singletonList(file));
        OcrBackground.step(GO, (f, pages, lang, gate) -> {
            Files.write(f.toPath(), new byte[]{45}, StandardOpenOption.APPEND);
            return new OcrWorker.IdlePage("stale", 8);
        });
        expect(DeskLibrary.cache.isEmpty() && DeskLibrary.ocrFailures().isEmpty(), "Published stale text or failure");
        expect(OcrBackground.snapshot().first().current(), "Did not refresh revision");
        DeskLibrary.cfg.language = "de-DE";
        OcrBackground.reload();
        expect(OcrBackground.snapshot().active == 0, "Old language job ran under a different model");
        OcrBackground.step(GO, NEVER);
        reload();
        OcrBackground.step(GO, (f, pages, lang, gate) -> { throw new IOException("识别失败"); });
        expect(!OcrBackground.wanted(file) && OcrBackground.snapshot().active == 0
                && DeskLibrary.ocrFailures().size() == 1, "Retry deferral or failure log");
        Files.write(file.toPath(), new byte[]{12}, StandardOpenOption.APPEND);
        expect(OcrBackground.wanted(file), "New revision incorrectly deferred");
        OcrBackground.enqueue(Collections.singletonList(file));
        byte[] pristine = Files.readAllBytes(list);
        DeskLibrary.cfg.reserve = Integer.MAX_VALUE / 1024;
        try {
            OcrBackground.step(GO, NEVER);
            throw new AssertionError("Missing space guard");
        } catch (IOException expected) {
            expect(DeskLibrary.space && Arrays.equals(pristine, Files.readAllBytes(list)), "Dropped work on low space");
        } finally { DeskLibrary.stop = DeskLibrary.space = false; }
        reload();
        byte[] bad = pristine.clone();
        bad[bad.length - 1] ^= 16;
        Files.write(list, bad);
        reload();
        OcrBackground.enqueue(Collections.singletonList(file));
        OcrBackground.step(GO, NEVER);
        expect(OcrBackground.damaged() && Arrays.equals(bad, Files.readAllBytes(list)), "Damaged queue overwritten");
        Files.write(list, pristine);
        DeskLibrary.cfg.dirs.clear();
        OcrBackground.reload();
        OcrBackground.step(GO, NEVER);
        expect(OcrBackground.snapshot().jobs.isEmpty(), "Removed root still active");
        reload();
        Files.delete(file.toPath());
        OcrBackground.step(GO, NEVER);
        expect(OcrBackground.snapshot().jobs.isEmpty(), "Missing file still queued");
        DeskLibrary.clearOcrCache();
    }

    private static void longDocument() throws Exception {
        File file = sample("multi.pdf");
        // Legacy sparse selection, including an explicit blank page.
        String key = DeskLibrary.id(file);
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(cache)))) {
            out.writeUTF(OcrText.keyWith(key, "@0:3,6"));
            out.writeUTF("LEGACY\f");
        }
        reload();
        OcrBackground.enqueue(Collections.singletonList(file));
        char[] fill = new char[7051];
        Arrays.fill(fill, '本');
        String content = new String(fill);
        List<Integer> pagesRead = new ArrayList<>();
        OcrBackground.Reader reader = (f, pages, lang, gate) -> {
            int page = pages.numbers[0];
            pagesRead.add(page);
            return new OcrWorker.IdlePage(content + " PAGE" + page + "🚀", 12);
        };
        for (int i = 0; i < 10; i++) {
            OcrBackground.step(GO, reader);
            reload();
        }
        expect(pagesRead.equals(Arrays.asList(1,2,4,5,7,8,9,10,11,12)), "Repeated sparse or empty pages");
        expect(!OcrBackground.wanted(file) && OcrBackground.snapshot().active == 0, "Lost EOF boundary");
        OcrText record = DeskLibrary.cachedOcr(key);
        expect(record != null && record.text.length() > 65535 && record.counted(30) == 12, "Large UTF cache not restored");
        expect(record.view("LEGACY").page == 3 && record.view("PAGE12").page == 12
                && record.view("PAGE12").text.equals(content + " PAGE12🚀"), "Long document jump or Unicode lost");
        DeskSearch search = new DeskSearch(() -> false);
        search.run("PAGE12", DeskStart.Config.PHRASE, Collections.emptySet(), Collections.emptyList(), null);
        expect(search.hits.size() == 1 && search.hits.get(0).ocrPage == 12, "Long OCR result did not reach search");
        DeskLibrary.clearOcrCache();
    }

    private static void quota() throws Exception {
        File additional = sample("extra.png");
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(cache)))) {
            for (int i = 0; i < DeskLibrary.OCR_ENTRIES; i++) {
                out.writeUTF(DeskLibrary.id(root.resolve("kept-" + i + ".png").toFile()));
                out.writeUTF("manual");
            }
        }
        byte[] original = Files.readAllBytes(cache);
        reload();
        OcrBackground.enqueue(Collections.singletonList(additional));
        OcrBackground.step(GO, NEVER);
        expect(Arrays.equals(original, Files.readAllBytes(cache)) && OcrBackground.snapshot().active == 1
                && OcrBackground.summary().contains("已满"), "Unattended auto-eviction");
        DeskLibrary.clearOcrCache();
        expect(Files.notExists(list) && Files.notExists(cache), "Clear retained pending jobs");
    }

    private static void windows() throws Exception {
        expect(OcrBackground.idleMillis() >= 0, "Windows idle detection unavailable");
        File file = root.resolve("十二页.pdf").toFile();
        try (PDDocument pdf = new PDDocument()) {
            for (int i = 0; i < 12; i++) pdf.addPage(new PDPage(new PDRectangle(400, 90)));
            BufferedImage image = new BufferedImage(800, 180, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, 800, 180);
                g.setColor(Color.BLACK);
                g.setFont(new Font("Arial", Font.BOLD, 76));
                g.drawString("QUALITY", 35, 115);
            } finally { g.dispose(); }
            try (PDPageContentStream stream = new PDPageContentStream(pdf, pdf.getPage(11))) {
                stream.drawImage(LosslessFactory.createFromImage(pdf, image), 0, 0, 400, 90);
            } finally { image.flush(); }
            pdf.save(file);
        }
        byte[] original = Files.readAllBytes(file.toPath());
        // Restore eleven empty but already processed pages.
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(cache)))) {
            out.writeUTF(OcrText.keyWith(DeskLibrary.id(file), "@0:1,2,3,4,5,6,7,8,9,10,11"));
            out.writeUTF("\f\f\f\f\f\f\f\f\f\f");
        }
        reload();
        OcrBackground.enqueue(Collections.singletonList(file));
        OcrBackground.step(GO, OcrWorker::idle);
        reload();
        expect(DeskLibrary.ocrView(file, "QUALITY").page == 12 && !OcrBackground.wanted(file), "Windows OCR page 12");
        OcrWorker.IdlePage end = OcrWorker.idle(file, OcrPages.parse(file, "13", 1), "en-US", GO);
        expect(end.text == null && end.total == 12, "Missing legacy EOF");
        int[] checks = {0};
        try {
            OcrWorker.idle(file, OcrPages.parse(file, "12", 1), "en-US", () -> {
                if (++checks[0] > 1) throw new InterruptedIOException();
            });
            throw new AssertionError("Active renderer ignored cancellation");
        } catch (InterruptedIOException expected) {}
        String[] scratch = DeskLibrary.temp.list((d, name) -> name.startsWith("foliodesk-ocr-"));
        expect(scratch != null && scratch.length == 0 && Arrays.equals(original, Files.readAllBytes(file.toPath())),
                "Scratch leak or modified original");
        DeskLibrary.clearOcrCache();
    }

    private static JButton findButton(java.awt.Container panel, String text) {
        for (java.awt.Component child : panel.getComponents()) {
            if (child instanceof JButton && text.equals(((JButton)child).getText())) return (JButton)child;
            if (child instanceof java.awt.Container) {
                JButton inner = findButton((java.awt.Container)child, text);
                if (inner != null) return inner;
            }
        }
        return null;
    }

    private static void click(JDialog dialog, String label) {
        dialog.validate();
        JButton button = findButton(dialog.getContentPane(), label);
        expect(button != null && button.isEnabled() && button.getWidth() >= button.getPreferredSize().width,
                "Missing or clipped button " + label);
        button.doClick(0);
    }

    private static void drain() throws Exception {
        DeskUI.worker.submit(() -> {}).get(15, TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(() -> {});
    }

    /** Construct both editors off-screen without starting hotkeys, timers or an actual application. */
    private static void controls() throws Exception {
        if (java.awt.GraphicsEnvironment.isHeadless()) return;
        reload();
        File selected = sample("selected.pdf");
        JDialog[] panel = new JDialog[1];
        SwingUtilities.invokeAndWait(() -> {
            DeskLibrary.cfg.scale = 3;
            DeskUI.bg = DeskUI.tint = DeskUI.paper = Color.WHITE;
            DeskUI.ink = DeskUI.hint = DeskUI.edge = Color.BLACK;
            DeskUI.blue = Color.BLUE;
            DeskUI.selected = new DeskUI.Hit(selected.getPath(), selected.lastModified(), 1);
            String[] chosen = {null};
            JDialog pages = LibraryTools.pageEditor(chosen);
            pages.addNotify();
            click(pages, "后台前 30 页");
            DeskUI.selected = null;
            expect(chosen[0] == null && !pages.isDisplayable(), "Background click triggered foreground OCR");
        });
        drain();
        expect(OcrBackground.snapshot().active == 1, "Priority click failed to enqueue the selected PDF");
        SwingUtilities.invokeAndWait(() -> {
            panel[0] = new OcrQueuePanel(null).editor();
            panel[0].addNotify();
        });
        drain();
        SwingUtilities.invokeAndWait(() -> click(panel[0], "暂停队列"));
        drain();
        expect(OcrBackground.snapshot().paused, "Pause button");
        SwingUtilities.invokeAndWait(() -> click(panel[0], "继续队列"));
        drain();
        expect(!OcrBackground.snapshot().paused, "Resume button");
        SwingUtilities.invokeAndWait(() -> click(panel[0], "取消所选"));
        drain();
        expect(OcrBackground.snapshot().active == 0 && Files.notExists(list), "Cancel button");
        SwingUtilities.invokeAndWait(() -> click(panel[0], "关闭"));
    }

    public static void main(String[] args) {
        try {
            configure();
            lifecycle();
            changes();
            longDocument();
            quota();
            boolean live = args.length > 0 && args[0].equals("ocr");
            if (live) windows();
            controls();
            System.out.println("PASS: OCR queue, restart, pause, scope, cancellation, capacity, long PDF"
                    + (live ? ", Windows OCR on page 12" : ""));
            System.exit(0);
        } catch (Throwable ex) {
            ex.printStackTrace();
            System.exit(1);
        }
    }
}
