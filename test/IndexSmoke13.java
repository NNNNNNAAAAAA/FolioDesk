// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/** Isolated, generated source folders, including a simulated mid-commit restart. */
public final class IndexSmoke13 {
    private static Path root, one, two, profile;
    private static final String SAME = "identical example 合同";
    private static void expect(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static File put(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        return file.toFile();
    }

    private static Object call(Object o, String name, Object... args) throws Exception {
        return EngineBridge.call(o, name, args);
    }

    private static int hits(String term) throws Exception { return DeskLibrary.query(term).size(); }

    private static Path tree(Path source) throws Exception {
        Object item = DeskLibrary.active.get(source.toFile());
        File folder = (File)call(call(item, "getIndexDirPath"), "getCanonicalFile");
        Path metadata = folder.toPath().resolve("tree-index.ser").toRealPath();
        expect(metadata.startsWith(profile.resolve("indexes")), "test index path");
        return metadata;
    }

    private static void watch() throws Exception {
        try (FolderMonitor monitor = new FolderMonitor(DeskLibrary.cfg)) {
            for (int i = 0; i < 100 && !monitor.ready && !monitor.offline; i++) Thread.sleep(50);
            expect(monitor.ready && monitor.beginUpdate() == null, "startup catch-up");
            long t = System.nanoTime();
            monitor.endUpdate(true, t);
            File a = one.resolve("simple.txt").toFile();
            File b = two.resolve("gamma.txt").toFile();
            DeskLibrary.cfg.watch = true;
            monitor.changed(a, t);
            monitor.changed(a, t);
            expect(monitor.fast() && !monitor.due(t + TimeUnit.SECONDS.toNanos(14)), "fast watch coalescing");
            expect(monitor.due(t + TimeUnit.SECONDS.toNanos(16)), "fast watch deadline");
            monitor.changed(a, t + TimeUnit.SECONDS.toNanos(16));
            expect(!monitor.due(t + TimeUnit.SECONDS.toNanos(19)), "save still settling");
            expect(monitor.due(t + TimeUnit.SECONDS.toNanos(21)), "settled watch");
            DeskLibrary.cfg.watch = false;
            IndexDelta first = monitor.beginUpdate();
            expect(first != null && first.files.equals(Collections.singleton(a)), "coalesced watch");
            monitor.changed(b, t);
            monitor.endUpdate(true, t);
            IndexDelta second = monitor.beginUpdate();
            expect(second != null && second.files.equals(Collections.singleton(b)), "edit during update");
            monitor.endUpdate(false, t);
            expect(monitor.beginUpdate() == null, "failure forces full scan");
            monitor.endUpdate(true, t);
            for (int i = 0; i <= IndexDelta.MAX_FILES; i++) monitor.changed(one.resolve(i + ".txt").toFile(), t);
            expect(monitor.beginUpdate() == null, "event limit forces full scan");
            monitor.endUpdate(true, t);
            monitor.changed(a, t);
            monitor.changed(one.resolve("SIMPLE.txt").toFile(), t);
            expect(monitor.beginUpdate() == null, "case-only rename");
        }
    }

    private static void health() throws Exception {
        Path old = profile.resolve("folio-1290085512531.tmp");
        Path changed = profile.resolve("ocr-1097000123.tmp");
        FileTime expired = FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(4));
        for (Path test : new Path[]{old, changed, profile.resolve("user.tmp"), root.resolve("folio-56970303.tmp")})
            Files.setLastModifiedTime(put(test, "test").toPath(), expired);
        Path recent = put(profile.resolve("ocr-1277123456.tmp"), "busy").toPath();
        Path metadata = tree(one);
        byte[] before = Files.readAllBytes(metadata);
        IndexMaintenance.Report report = IndexMaintenance.inspect(true, () -> false);
        expect(report.issues == 0 && report.duplicateGroups == 1 &&
            report.duplicateBytes == SAME.getBytes(StandardCharsets.UTF_8).length, report.details);
        File a = one.resolve("copy.png").toFile(), b = two.resolve("原文.png").toFile();
        expect(IndexDuplicates.group(a) != null && IndexDuplicates.sameContent(a, b), "verified duplicate");
        try (DataOutputStream out = new DataOutputStream(new java.util.zip.GZIPOutputStream(
                Files.newOutputStream(profile.resolve("ocr.gz"))))) {
            out.writeUTF(DeskLibrary.id(a));
            out.writeUTF("verified OCR text");
        }
        DeskLibrary.readCache();
        expect("verified OCR text".equals(DeskLibrary.reuseOcr(b)), "on-demand reuse after byte verification");
        FileTime saved = Files.getLastModifiedTime(b.toPath());
        put(b.toPath(), SAME.replace('i','u'));
        Files.setLastModifiedTime(b.toPath(), saved);
        expect(!IndexDuplicates.sameContent(a, b) && DeskLibrary.reuseOcr(b) == null, "same-size and same-time rewrite must not reuse");
        put(b.toPath(), SAME);
        Files.setLastModifiedTime(b.toPath(), saved);
        expect(report.cleanable == 2, "cleanup scope");
        expect(Arrays.equals(before, Files.readAllBytes(metadata)), "health check is read-only");
        // A replacement may deliberately preserve the old size and time.
        put(changed, "edit");
        Files.setLastModifiedTime(changed, expired);
        expect(IndexMaintenance.clean(report) == 1 && IndexMaintenance.clean(report) == 0, "revalidate cleanup");
        expect(Files.notExists(old) && Files.exists(changed) && Files.exists(recent) &&
            Files.exists(profile.resolve("user.tmp")) && Files.exists(root.resolve("folio-56970303.tmp")), "untouched unrelated files");
        try {
            IndexMaintenance.inspect(false, () -> true);
            throw new AssertionError("cancelled scan");
        } catch (CancellationException expected) { /* Read-only stop. */ }

        IndexBreakdown.Row scratch = new IndexBreakdown.Row("pyc");
        scratch.names = scratch.count = 6;
        expect("*.pyc".equals(scratch.suggestion()), "build scratch suggestion");
        IndexBreakdown.Row pdf = new IndexBreakdown.Row("pdf");
        pdf.names = pdf.count = 6;
        expect(pdf.suggestion().isEmpty(), "never recommend dropping document extensions");
    }

    private static void speed() {
        long start = System.nanoTime();
        try (IndexThrottle t = new IndexThrottle(0, () -> false)) { IndexThrottle.read(1024 * 1024); }
        expect(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(100), "I/O pacing");
        try (IndexThrottle t = new IndexThrottle(2, () -> false)) { IndexThrottle.poll(); }
    }

    private static void prepare() throws Exception {
        Files.createDirectories(profile);
        File first = put(one.resolve("sub/中文.txt"), "alpha 合同");
        File before = put(one.resolve("sub/beta.txt"), "beta hello");
        File remove = put(two.resolve("gamma.txt"), "gamma hello");
        put(one.resolve("simple.txt"), "steady record");
        put(one.resolve("copy.png"), SAME);
        put(two.resolve("原文.png"), SAME);
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(one.toFile(), two.toFile());
        conf.include = "txt,png";
        conf.exclude = "*.tmp,private";
        conf.reserve = 2;
        conf.indexSpeed = 1;
        conf.ocr = true;
        conf.validate();
        conf.save();
        DeskLibrary.init();
        DeskLibrary.update();
        expect(DeskLibrary.count() == 6 && hits("alpha") == 1 && hits("gamma") == 1, "initial index");
        watch();
        speed();
        health();
        System.out.println("PASS: watch boundaries, health, content groups, cleanup, throttle");
        FileTime preserved = Files.getLastModifiedTime(first.toPath());
        put(first.toPath(), "delta 合同");
        Files.setLastModifiedTime(first.toPath(), preserved);
        File renamed = Files.move(before.toPath(), before.toPath().resolveSibling("改名.txt")).toFile();
        Files.delete(remove.toPath());
        File added = put(two.resolve("added.txt"), "novel document");
        IndexDelta d = new IndexDelta(Arrays.asList(first, before, renamed, remove, added));
        DeskLibrary.update(d);
        expect(DeskLibrary.appliedDelta == d && d.files.size() == 5 && d.indexed.size() == 3, "file delta execution");
        expect(hits("alpha") == 0 && hits("delta") == 1 && hits("beta") == 1 && hits("novel") == 1 &&
            hits("gamma") == 0 && DeskLibrary.count() == 6, "add, modify, move, remove");
        expect(IndexMaintenance.inspect(false, () -> false).issues == 0, "delta check");
        long skipped = IndexReuse.saved();
        IndexDelta noisy = new IndexDelta(Collections.singleton(first));
        DeskLibrary.update(noisy);
        expect(DeskLibrary.appliedDelta == noisy && noisy.files.isEmpty()
                && IndexReuse.saved() == skipped + 1 && hits("delta") == 1, "same content skips duplicate notification");
        put(first.toPath(), "theta 合同");
        Files.setLastModifiedTime(first.toPath(), preserved);
        DeskLibrary.update(new IndexDelta(Collections.singleton(first)));
        expect(hits("theta") == 1 && hits("delta") == 0, "backdated same-size update bypasses memo");
        put(first.toPath(), "delta 合同");
        Files.setLastModifiedTime(first.toPath(), preserved);
        DeskLibrary.update(new IndexDelta(Collections.singleton(first)));
        expect(hits("theta") == 0 && hits("delta") == 1, "round trip same-size delta");
        System.out.println("PASS: fast debounce, identical notification and backdated rewrite");
        DeskLibrary.update();
        expect(hits("delta") == 1 && hits("novel") == 1 && DeskLibrary.count() == 6, "native compatibility");
        File nested = put(one.resolve("created/next.txt"), "nested folder");
        DeskLibrary.update(new IndexDelta(Arrays.asList(nested.getParentFile(), nested)));
        expect(DeskLibrary.appliedDelta == null && hits("nested") == 1, "new directory fallback");
        System.out.println("PASS: exact file batches and native reconciliation");

        // Preserve the most recent tree bytes, then simulate process death
        // after Lucene committed and before those bytes were replaced.
        Path meta = tree(two);
        byte[] previous = Files.readAllBytes(meta);
        File crash = put(two.resolve("during.txt"), "interrupted item");
        IndexDelta pending = new IndexDelta(Collections.singleton(crash));
        DeskLibrary.update(pending);
        expect(DeskLibrary.appliedDelta == pending && hits("interrupted") == 1, "journal setup");
        Object item = DeskLibrary.active.get(two.toFile());
        Files.write(meta, previous);
        Files.write(profile.resolve("index-watch-" + call(item, "getCreated") + ".pending"), Arrays.asList(
            "FolioDesk file update 1", meta.getParent().getFileName().toString(), "during.txt"), StandardCharsets.UTF_8);
    }

    private static void recover() throws Exception {
        DeskLibrary.init();
        expect(IndexMaintenance.inspect(false, () -> false).issues == 1, "mismatch detected");
        DeskLibrary.update();
        expect(hits("interrupted") == 1 && DeskLibrary.count() == 8, "resumed without duplicate UID");
        expect(IndexMaintenance.inspect(false, () -> false).issues == 0, "healthy after recovery");
        Object item = DeskLibrary.active.get(one.toFile());
        Object folder = call(item, "getRootFolder");
        Path old = tree(one);
        byte[] original = Files.readAllBytes(old);
        Object doc = call(folder, "getDocument", "simple.txt");
        call(folder, "removeDocument", doc);
        expect(IndexMaintenance.inspect(false, () -> false).issues == 1, "bad in-memory tree detected");
        DeskLibrary.repair();
        expect(!old.equals(tree(one)) && Arrays.equals(Files.readAllBytes(old), original), "damaged tree retained");
        expect(hits("steady") == 1 && DeskLibrary.count() == 8, "repair published");
        expect(IndexMaintenance.inspect(false, () -> false).issues == 0, "healthy after repair");
        System.out.println("PASS: interrupted transaction, selective repair and original retention");
    }

    private static void reopen() throws Exception {
        DeskLibrary.init();
        int originalHits = hits("steady"), resumedHits = hits("interrupted"), count = DeskLibrary.count();
        expect(originalHits == 1 && resumedHits == 1 && count == 8,
            "one active tree after restart, expected 1/1/8, saw " + originalHits + "/" + resumedHits + "/" + count);
        File item = put(one.resolve("simple.txt"), "later revision");
        IndexDelta changes = new IndexDelta(Collections.singleton(item));
        DeskLibrary.update(changes);
        expect(DeskLibrary.appliedDelta == changes && hits("later") == 1 && hits("steady") == 0, "post-repair delta");
        // The native registry may re-attach the retained tree one second
        // after noticing a write to its sibling. Its obsolete terms stay hidden.
        Thread.sleep(1800);
        expect(hits("later") == 1 && hits("steady") == 0 && hits("interrupted") == 1,
            "delayed reload cannot expose a pre-repair tree");
        int limit = DeskLibrary.cfg.limit;
        try {
            DeskLibrary.cfg.limit = 0;
            DeskLibrary.update(new IndexDelta(Collections.singleton(item)));
            throw new AssertionError("budget");
        } catch (IOException expected) {
            expect(DeskLibrary.space && DeskLibrary.appliedDelta == null, "capacity stop");
        } finally {
            DeskLibrary.cfg.limit = limit;
            DeskLibrary.stop = DeskLibrary.space = false;
        }
        expect(hits("later") == 1, "old index after budget stop");
        System.out.println("PASS: reopened repair and capacity stop");
    }

    public static void main(String[] args) {
        try {
            if (args.length == 3) {
                root = Paths.get(args[1]).toRealPath();
                expect(root.getFileName().toString().startsWith("FolioDesk-index13-") &&
                    Files.readAllLines(root.resolve(".test")).equals(Collections.singletonList(args[2])), "generated files only");
                profile = root.resolve("profile");
                one = root.resolve("one");
                two = root.resolve("two");
                System.setProperty("desk.home", profile.toString());
                if (args[0].equals("prepare")) prepare();
                else if (args[0].equals("recover")) recover();
                else reopen();
                call(DeskLibrary.searcher, "shutdown");
            } else {
                Path fixture = Files.createTempDirectory("FolioDesk-index13-");
                String token = UUID.randomUUID().toString();
                put(fixture.resolve(".test"), token);
                System.out.println("Generated test folder: " + fixture);
                File classes = new File(IndexSmoke13.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                String java = new File(System.getProperty("java.home"), "bin/java.exe").getCanonicalPath();
                for (String phase : new String[]{"prepare", "recover", "reopen"}) {
                    Process p = new ProcessBuilder(java, "-Xmx512m", "-Xss2m", "-Djava.io.tmpdir=" + fixture,
                        "-Djava.library.path=lib", "-cp", classes + ";lib/*;lang", "IndexSmoke13",
                        phase, fixture.toString(), token).inheritIO().start();
                    if (!p.waitFor(120, TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                        throw new AssertionError("test timed out");
                    }
                    expect(p.exitValue() == 0, "test " + phase);
                }
            }
            System.exit(0);
        } catch (Throwable ex) {
            ex.printStackTrace();
            System.exit(1);
        }
    }
}
