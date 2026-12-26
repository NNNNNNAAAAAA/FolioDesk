// SPDX-License-Identifier: EPL-1.0

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;

/** Separate JVM launches, one generated profile. Never touch the live search index. */
public final class IndexSmoke {
    private static final int DOCUMENTS = 200;

    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static File put(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        return file.toFile();
    }

    private static void change(Path file, String text) throws IOException {
        long changed = file.toFile().lastModified() + 5000;
        require(put(file, text).setLastModified(changed), "set generated modification time");
    }

    private static int hits(String term) throws Exception {
        return DeskLibrary.query(term).size();
    }

    private static void delayedUpdate() throws Exception {
        Object previous = DeskLibrary.cancel;
        Class<?> api = EngineBridge.cls(DeskLibrary.M + "Cancelable");
        AtomicBoolean paused = new AtomicBoolean();
        DeskLibrary.cancel = Proxy.newProxyInstance(api.getClassLoader(), new Class[]{api}, (p,m,args) -> {
            if ("isCanceled".equals(m.getName()) && DeskLibrary.rootsDone == 1 && paused.compareAndSet(false, true)) {
                // DocFetcher's registry rechecks a saved tree after one second. A slow
                // PDF in the second directory can let that check race a normal refresh.
                Thread.sleep(1800);
            }
            return m.invoke(previous, args);
        });
        try {
            DeskLibrary.update();
            require(paused.get(), "watcher delay exercised");
        } finally {
            DeskLibrary.cancel = previous;
        }
    }

    private static void checkRegistry() throws Exception {
        List<?> attached = (List<?>)EngineBridge.call(DeskLibrary.reg, "getIndexes");
        require(attached.containsAll(DeskLibrary.active.values()), "both active trees are still registered");
    }

    private static void cancelDuringWrite(boolean space) throws Exception {
        Object previous = DeskLibrary.cancel;
        int limit = DeskLibrary.cfg.limit;
        Class<?> api = EngineBridge.cls(DeskLibrary.M + "Cancelable");
        AtomicInteger polls = new AtomicInteger();
        DeskLibrary.cancel = Proxy.newProxyInstance(api.getClassLoader(), new Class[]{api}, (p,m,args) -> {
            if (!"isCanceled".equals(m.getName())) return m.invoke(previous, args);
            if (polls.incrementAndGet() == 70) {
                if (space) {
                    DeskLibrary.cfg.limit = 0;
                    DeskLibrary.guard();
                } else DeskLibrary.stop = true;
            }
            return DeskLibrary.stop;
        });
        try {
            DeskLibrary.update();
            throw new AssertionError("an interrupted refresh should report cancellation");
        } catch (IOException expected) {
            require(DeskLibrary.stop && DeskLibrary.space == space, "cancellation reason");
        } finally {
            DeskLibrary.cancel = previous;
            DeskLibrary.cfg.limit = limit;
            DeskLibrary.stop = DeskLibrary.space = false;
        }
    }

    private static void prepare(Path sandbox) throws Exception {
        Files.createDirectory(sandbox.resolve("profile"));
        Path a = Files.createDirectory(sandbox.resolve("one"));
        Path b = Files.createDirectory(sandbox.resolve("two"));
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(a.toFile(), b.toFile());
        conf.include = "txt,png,pdf";
        conf.exclude = "cache*,中文/*/sub,*.bak.txt";
        conf.reserve = 2;
        conf.ocr = true;
        conf.language = "en-US";
        conf.pages = 2;
        conf.validate();
        conf.save();

        put(a.resolve("中文/合同/first.txt"), "采购合同 alpha");
        put(a.resolve("中文/单据/sub/hidden.txt"), "forbidden");
        put(b.resolve("CACHE-one/file.txt"), "forbidden");
        put(a.resolve("hidden.BAK.TXT"), "forbidden");
        put(b.resolve("hidden.md"), "forbidden");
        put(b.resolve("second.txt"), "采购合同 beta");
        for (int i = 0; i < DOCUMENTS; i++)
            put(a.resolve("text" + i + ".txt"), (i == 0 ? "采购合同 " : "") + "previous " + i);
        DeskLibrary.init();
        delayedUpdate();
        checkRegistry();
        require(DeskLibrary.count() == DOCUMENTS + 2 && hits("forbidden") == 0, "include and nested exclude");
        require(DeskLibrary.rootsDone == 2 && DeskLibrary.indexedFiles == DOCUMENTS + 2, "update counters");
        require(hits("\"采购合同\"") == 3 && hits("beta") == 1, "both folders");
        Thread.sleep(1800);
        checkRegistry();
        require(hits("\"采购合同\"") == 3, "all files still searchable after the watcher delay");
        System.out.println("PASS: delayed multi-folder update and registry reload");
        require(!DeskLibrary.valid(a.resolve("中文/../text1.txt").toString()), "traversal rejected");
        require(!DeskLibrary.canRead(put(sandbox.resolve("outside.txt"), "outside")), "scope boundary");

        Path renamed = a.resolve("中文/合同/moved name.txt");
        Files.move(a.resolve("中文/合同/first.txt"), renamed);
        Files.delete(b.resolve("second.txt"));
        put(b.resolve("replacement.txt"), "gamma");
        DeskLibrary.update();
        require(hits("beta") == 0 && hits("gamma") == 1 && hits("alpha") == 1, "remove and add");
        require(new File("" + EngineBridge.call(DeskLibrary.query("alpha").get(0), "getPathStr")).equals(renamed.toFile()), "rename");
        for (int i = 0; i < DOCUMENTS; i++) change(a.resolve("text" + i + ".txt"), "revision " + i);
        cancelDuringWrite(false);
        int committed = hits("revision");
        require(committed > 0 && committed < DOCUMENTS && hits("previous") + committed == DOCUMENTS,
                "partial commit visible without reopening");
        put(sandbox.resolve("committed.txt"), String.valueOf(committed));
        System.out.println("PASS: " + committed + " changes visible after cancellation");
    }

    private static void resume(Path sandbox, boolean testOcr) throws Exception {
        Path a = sandbox.resolve("one");
        Path b = sandbox.resolve("two");
        DeskLibrary.init();
        int committed = Integer.parseInt(Files.readAllLines(sandbox.resolve("committed.txt")).get(0));
        require(hits("revision") == committed && DeskLibrary.active.size() == 2, "persisted partial update");
        delayedUpdate();
        checkRegistry();
        require(hits("previous") == 0 && hits("revision") == DOCUMENTS, "resume after restart");
        for (int i = 0; i < DOCUMENTS; i++) change(a.resolve("text" + i + ".txt"), "capacity " + i);
        cancelDuringWrite(true);
        require(hits("capacity") > 0 && hits("revision") + hits("capacity") == DOCUMENTS, "disk guard partial commit");
        DeskLibrary.update();
        require(hits("capacity") == DOCUMENTS && DeskLibrary.count() == DOCUMENTS + 2, "guard recovery");
        DeskLibrary.cfg.reserve = Integer.MAX_VALUE;
        DeskLibrary.guard();
        require(DeskLibrary.stop && DeskLibrary.space, "low disk reserve");
        DeskLibrary.cfg.reserve = 2;
        DeskLibrary.stop = DeskLibrary.space = false;

        Path away = sandbox.resolve("offline");
        Files.move(a, away);
        try {
            change(b.resolve("replacement.txt"), "replacement");
            try {
                DeskLibrary.update();
                throw new AssertionError("offline root not reported");
            } catch (IOException expected) {
                require(DeskLibrary.rootsDone == 1 && hits("gamma") == 0 && hits("replacement") == 1,
                        "an offline folder must not block other folders");
            }
        } finally {
            Files.move(away, a);
        }
        File broken = put(a.resolve("broken.pdf"), "%PDF-1.6\n%%EOF");
        DeskLibrary.update();
        Set<String> names = DeskLibrary.allPaths();
        require(names.size() == DOCUMENTS + 2 && !names.contains(broken.toString()) && DeskLibrary.indexWarnings > 0,
                "report parser failures for name fallback");
        require(DeskLibrary.loadWarnings == 0, "no damaged indexes after restart");
        System.out.println("PASS: rename, remove, restart, low space, disconnected root, parser warnings");
        if (testOcr) verifyOcr(a, broken);
        Object root = EngineBridge.call(DeskLibrary.active.get(b.toFile()), "getIndexDirPath");
        File folder = (File)EngineBridge.call(root, "getCanonicalFile");
        put(sandbox.resolve("checkpoint.txt"), folder.getName());
    }

    private static void verifyOcr(Path source, File broken) throws Exception {
        BufferedImage image = new BufferedImage(800, 180, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, image.getWidth(), image.getHeight());
            g.setColor(Color.BLACK);
            g.setFont(new Font("Arial", Font.BOLD, 76));
            g.drawString("DOCUMENT", 35, 115);
        } finally {
            g.dispose();
        }
        File pdf = source.resolve("两页 OCR.pdf").toFile();
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage(new PDRectangle(400, 90)));
            PDPage page = new PDPage(new PDRectangle(400, 90));
            document.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                stream.drawImage(LosslessFactory.createFromImage(document, image), 0, 0, 400, 90);
            }
            document.save(pdf);
        }
        File png = source.resolve("识别 image.png").toFile();
        ImageIO.write(image, "png", png);
        require(DeskLibrary.needsOcr(pdf) && DeskLibrary.needsOcr(png), "uncached images");
        require(DeskLibrary.recognize(pdf).startsWith("\fDOCUMENT"), "blank first page preserved");
        require(DeskLibrary.recognize(png).contains("DOCUMENT"), "unicode image path");
        require(!DeskLibrary.needsOcr(pdf) && !DeskLibrary.needsOcr(png), "avoid repeat jobs");
        DeskLibrary.readCache();
        require(DeskLibrary.cache.size() == 2, "cache persisted");
        Path cache = DeskLibrary.base.toPath().resolve("ocr.gz");
        byte[] before = Files.readAllBytes(cache);
        DeskLibrary.cfg.ocr = false;
        DeskLibrary.readCache();
        require(DeskLibrary.cache.isEmpty() && Arrays.equals(before, Files.readAllBytes(cache)), "disabled cache is retained");
        DeskLibrary.cfg.ocr = true;
        Files.write(cache, Arrays.copyOf(before, before.length - 4));
        DeskLibrary.readCache();
        require(DeskLibrary.cache.isEmpty(), "truncated cache rejected");
        Files.write(cache, before);
        DeskLibrary.readCache();
        require(DeskLibrary.cache.size() == 2, "good cache recovered");
        try {
            DeskLibrary.recognize(broken);
            throw new AssertionError("bad PDF accepted");
        } catch (IOException expected) {
            require(!DeskLibrary.needsOcr(broken) && Arrays.equals(before, Files.readAllBytes(cache)), "failed OCR backoff");
        }
        change(broken.toPath(), "new version");
        require(DeskLibrary.needsOcr(broken), "new version allowed to retry");
        Timer timer = new Timer(true);
        try {
            timer.schedule(new TimerTask() {
                @Override public void run() { DeskLibrary.stop = true; }
            }, 200);
            DeskLibrary.recognize(pdf);
            throw new AssertionError("canceled PDF OCR reported success");
        } catch (IOException expected) {
            require(DeskLibrary.stop && Arrays.equals(before, Files.readAllBytes(cache)), "cancel preserves cache");
        } finally {
            timer.cancel();
            DeskLibrary.stop = false;
        }
        String[] scratch = DeskLibrary.temp.list((d, name) -> name.startsWith("foliodesk-ocr-"));
        require(scratch != null && scratch.length == 0, "OCR temp cleanup");
        DeskLibrary.clearOcrCache();
        require(DeskLibrary.cache.isEmpty() && !Files.exists(cache) && png.isFile() && pdf.isFile(), "scoped cache cleanup");
        System.out.println("PASS: OCR page mapping, unicode paths, cache integrity, backoff, cancellation, cleanup");
    }

    private static void recover(Path sandbox) throws Exception {
        // Simulate an interrupted write in the small second index only. Preserve the
        // original synthetic segment and metadata to check recovery is non-destructive.
        Path indexes = sandbox.resolve("profile/indexes").toRealPath();
        String name = Files.readAllLines(sandbox.resolve("checkpoint.txt")).get(0);
        Path folder = indexes.resolve(name).toRealPath();
        require(folder.getParent().equals(indexes) && indexes.startsWith(sandbox), "generated index location");
        Path metadata = folder.resolve("tree-index.ser");
        byte[] before = Files.readAllBytes(metadata);
        int moved = 0;
        try (DirectoryStream<Path> segments = Files.newDirectoryStream(folder, "segments_*")) {
            for (Path segment : segments) {
                Files.move(segment, sandbox.resolve("test-" + segment.getFileName()));
                moved++;
            }
        }
        require(moved > 0, "test checkpoint moved");
        // Upstream emits a stack trace for the intentionally missing synthetic commit.
        PrintStream previous = System.err;
        try (PrintStream captured = new PrintStream(new ByteArrayOutputStream())) {
            System.setErr(captured);
            DeskLibrary.init();
            require(DeskLibrary.loadWarnings >= 1 && DeskLibrary.active.size() == 1, "damaged root isolated");
            require(DeskLibrary.count() >= DOCUMENTS && hits("capacity") == DOCUMENTS, "healthy root remains searchable");
            DeskLibrary.update();
            require(hits("replacement") == 1 && DeskLibrary.active.size() == 2, "missing root rebuilt");
            Thread.sleep(1800);
            checkRegistry();
            require(hits("replacement") == 1 && hits("capacity") == DOCUMENTS, "stable after recovery");
            require(Arrays.equals(before, Files.readAllBytes(metadata)), "old tree retained");
        } finally {
            System.setErr(previous);
        }
        System.out.println("PASS: missing commit isolated, healthy folder searchable, damaged folder rebuilt");
    }

    private static void stage(Path root, String marker, String mode) throws Exception {
        File classes = new File(IndexSmoke.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String java = new File(System.getProperty("java.home"), "bin/java.exe").getCanonicalPath();
        Process p = new ProcessBuilder(java, "-Xmx512m", "-Xss2m", "-Djava.io.tmpdir=" + root,
                "-Djava.library.path=lib", "-cp", classes + ";lib/*;lang", "IndexSmoke",
                mode, root.toString(), marker).inheritIO().start();
        if (!p.waitFor(180, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("test timed out");
        }
        require(p.exitValue() == 0, "isolated test stage " + mode);
    }

    public static void main(String[] args) {
        try {
            if (args.length == 3) {
                Path root = Paths.get(args[1]).toRealPath();
                require(root.getFileName().toString().startsWith("FolioDesk-index-") &&
                        Files.readAllLines(root.resolve(".test")).equals(Collections.singletonList(args[2])), "test-only profile");
                System.setProperty("desk.home", root.resolve("profile").toString());
                if (args[0].equals("prepare")) prepare(root);
                else if (args[0].equals("recover")) recover(root);
                else resume(root, args[0].equals("ocr"));
                EngineBridge.call(DeskLibrary.searcher, "shutdown");
            } else {
                Path root = Files.createTempDirectory("FolioDesk-index-");
                String marker = UUID.randomUUID().toString();
                put(root.resolve(".test"), marker);
                System.out.println("Generated test folder: " + root);
                stage(root, marker, "prepare");
                stage(root, marker, args.length > 0 && args[0].equals("ocr") ? "ocr" : "search");
                stage(root, marker, "recover");
            }
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }
}
