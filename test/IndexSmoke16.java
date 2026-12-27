// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import org.apache.lucene.codecs.Codec;
import org.apache.lucene.codecs.lucene50.Lucene50StoredFieldsFormat;
import org.apache.lucene.index.*;
import org.apache.lucene.store.Directory;

/** All files and profiles are generated. No change to a real library or NTFS journal. */
public final class IndexSmoke16 {
    private static Path root, source, nested, profile, text, pdf;
    private static Object settings;
    private static void expect(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static File put(Path file, String text) throws IOException {
        return Files.write(file, text.getBytes(StandardCharsets.UTF_8)).toFile();
    }
    private static Object call(Object o, String name, Object... args) throws Exception {
        return EngineBridge.call(o, name, args);
    }
    private static int hits(String term) throws Exception { return DeskLibrary.query(term).size(); }

    private static void prepare() throws Exception {
        root = Files.createTempDirectory("FolioDesk-index16-").toRealPath();
        profile = Files.createDirectory(root.resolve("profile"));
        source = Files.createDirectory(root.resolve("documents"));
        nested = Files.createDirectory(source.resolve("目录"));
        System.setProperty("desk.home", profile.toString());
        text = put(nested.resolve("文本.txt"), "alpha 本地资料").toPath();
        pdf = put(source.resolve("待修复.pdf"), "%PDF-1.6\n%%EOF").toPath();
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(source.toFile());
        conf.include = "txt,pdf";
        conf.exclude = "*.tmp,private.pdf";
        conf.reserve = 1;
        conf.validate();
        conf.save();
        DeskLibrary.init();
        DeskUI.extra = profile.resolve("names.tsv").toFile();
        DeskUI.absent = profile.resolve("stale.txt").toFile();
        DeskLibrary.cfg.compactIndex = true;
        DeskLibrary.cfg.cacheMiB = 1;
        Codec before = Codec.getDefault();
        DeskLibrary.update();
        DeskUI.coverage();
        expect(Codec.getDefault() == before && hits("alpha") == 1, "codec scope and initial text");
        Object item = DeskLibrary.active.get(source.toFile());
        settings = call(item, "getConfig");
        try (Directory index = (Directory)call(item, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(index)) {
            expect(!reader.leaves().isEmpty(), "expected segments");
            for (LeafReaderContext ctx : reader.leaves()) {
                SegmentReader leaf = (SegmentReader)ctx.reader();
                String mode = leaf.getSegmentInfo().info.getAttribute(Lucene50StoredFieldsFormat.MODE_KEY);
                expect("BEST_COMPRESSION".equals(mode), "stored-field compression " + mode);
            }
        }
        try (IndexCompression disabled = new IndexCompression(false)) {
            expect(Codec.getDefault() == before, "compression disabled");
        }
        System.out.println("PASS: verified live Lucene segment compression and codec restoration");
    }

    private static void retry() throws Exception {
        List<IndexFailures.Entry> rows = IndexFailures.read(() -> false);
        expect(rows.size() == 1 && rows.get(0).file.equals(pdf.toFile()) && !rows.get(0).reason.isEmpty(),
            "individual parser failure " + rows.size());
        try {
            IndexFailures.read(() -> true);
            throw new AssertionError("cancelled failure scan");
        } catch (CancellationException expected) {}
        put(text, "bravo 其他文件暂不更新");
        expect(!IndexFailures.retry(rows.get(0)) && hits("alpha") == 1 && hits("bravo") == 0,
            "no full scan after retry failure");
        WorkflowSmoke.pdf(pdf.toFile());
        expect(IndexFailures.retry(rows.get(0)), "fixed PDF");
        DeskUI.coverage(DeskLibrary.appliedDelta);
        expect(hits("report") == 1 && hits("alpha") == 1 && hits("bravo") == 0
            && IndexFailures.read(() -> false).isEmpty(), "only the selected file changed");
        try {
            expect(!IndexFailures.retry(rows.get(0)), "stale retry must not succeed");
        } catch (IOException expected) {}
        DeskLibrary.update();
        DeskUI.coverage();
        expect(hits("bravo") == 1 && hits("alpha") == 0, "ordinary reconciliation");
        System.out.println("PASS: parser warnings, strict single-file retry, no accidental rescan");
    }

    private static IndexTextCache.Probe probe(File file) {
        return IndexTextCache.probe(file, settings, "PdfParser", () -> false);
    }

    private static void cache() throws Exception {
        File a = pdf.toFile(), b = Files.copy(pdf, source.resolve("另一份.pdf")).toFile();
        File skipped = put(source.resolve("private.pdf"), "excluded");
        expect(probe(skipped).bytesRead() == 0, "excluded file");
        Files.delete(skipped.toPath());
        char[] chars = new char[40000];
        Arrays.fill(chars, '页');
        String body = new String(chars);
        IndexTextCache.Probe first = probe(a);
        expect(first.text == null && first.bytesRead() == a.length(), "first read " + first.bytesRead());
        first.store(body, () -> false);
        expect(first.bytesRead() == 2 * a.length(), "rechecked source");
        expect(body.equals(probe(b).text), "reused complete parser body across paths");
        IndexResources.Snapshot snapshot = IndexResources.snapshot();
        expect(snapshot.cacheHits == 1 && snapshot.cacheEntries == 1 && snapshot.cacheBytes > 0
                && snapshot.bytesSaved > 0 && snapshot.readBytes == a.length(), "cache accounting");
        expect(IndexTextCache.probe(b, settings, "MSWordParser", () -> false).text == null, "parser profile");
        FileTime time = Files.getLastModifiedTime(b.toPath());
        byte[] raw = Files.readAllBytes(pdf);
        raw[1] = 'x';
        Files.write(b.toPath(), raw);
        Files.setLastModifiedTime(b.toPath(), time);
        IndexTextCache.Probe second = probe(b);
        expect(second.text == null, "rewrite at identical size and timestamp invalidated");
        raw[1] = 'y';
        Files.write(b.toPath(), raw);
        Files.setLastModifiedTime(b.toPath(), time);
        second.store("wrong", () -> false);
        expect(IndexTextCache.summary()[1] == 1, "race during parse");
        try {
            IndexTextCache.probe(a, settings, "PdfParser", () -> true);
            throw new AssertionError("cancelled digest");
        } catch (CancellationException expected) {}
        int limit = DeskLibrary.cfg.limit;
        try {
            DeskLibrary.cfg.limit = 0;
            probe(b).store("budget", () -> false);
            expect(IndexTextCache.summary()[1] == 1, "new limit overrides cached headroom");
        } finally { DeskLibrary.cfg.limit = limit; }
        DeskLibrary.cfg.cacheMiB = 0;
        IndexTextCache.trim(0);
        expect(probe(a).bytesRead() == 0 && IndexTextCache.summary()[1] == 1, "disabled, retained");
        DeskLibrary.cfg.cacheMiB = 1;
        Path cache = profile.resolve("parsed-text-v1");
        Path foreign = put(cache.resolve("other.fdc"), "user file").toPath();
        Path entry;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(cache, p -> !p.equals(foreign))) {
            entry = stream.iterator().next();
        }
        byte[] corrupt = Files.readAllBytes(entry);
        corrupt[corrupt.length - 7] ^= 32;
        Files.write(entry, corrupt);
        expect(probe(a).text == null, "corrupt payload ignored");
        expect(IndexTextCache.clear() > 0 && Files.exists(foreign), "clear scoped to owned entries");
        Random random = new Random(615);
        byte[] noise = new byte[170000];
        for (int i = 0; i < 10; i++) {
            random.nextBytes(noise);
            put(b.toPath(), "fixture" + i);
            probe(b).store(Base64.getEncoder().encodeToString(noise), () -> false);
        }
        snapshot = IndexResources.snapshot();
        expect(snapshot.evictions > 0 && snapshot.cacheEntries > 0 && snapshot.cacheEntries < 10
                && snapshot.cacheBytes <= DeskStart.MB, "bounded automatic eviction");
        expect(IndexTextCache.clear() > 0 && IndexTextCache.summary()[1] == 0 && Files.isRegularFile(foreign),
            "explicit clear");
        Files.delete(b.toPath());
        System.out.println("PASS: verified reuse, rewrite race, corruption, opt-out, eviction and scoped clear");
    }


    private static void pages() throws Exception {
        ByteBuffer data = ByteBuffer.allocate(136).order(ByteOrder.LITTLE_ENDIAN);
        data.putLong(0, 256);
        for (int i = 0; i < 2; i++) {
            int p = 8 + 64 * i;
            data.putInt(p, 64).putShort(p + 4, (short)2);
            data.putLong(p + 8, 41 + i).putLong(p + 16, 29).putLong(p + 24, 64L + 64 * i);
            data.putInt(p + 40, 0x80000001).putInt(p + 52, 0x20);
        }
        List<Long> ids = new ArrayList<>();
        IndexJournal.Changes listener = (file, parent, reason, attr) -> {
            expect(parent == 29 && reason == 0x80000001 && attr == 0x20, "USN metadata");
            ids.add(file);
        };
        expect(IndexUsn.page(data, 64, 128, listener) == 256 && ids.equals(Collections.singletonList(41L)),
            "stop at the captured high-water mark");
        for (int kind = 0; kind < 5; kind++) {
            ByteBuffer bad = ByteBuffer.wrap(data.array().clone()).order(ByteOrder.LITTLE_ENDIAN);
            if (kind == 0) bad.putInt(8, 0);
            if (kind == 1) bad.putShort(12, (short)3);
            if (kind == 2) bad.putLong(0, 64);
            if (kind == 3) bad.limit(132);
            if (kind == 4) bad.putLong(96, 63);
            try {
                IndexUsn.page(bad, 64, 256, listener);
                throw new AssertionError("invalid USN page " + kind);
            } catch (IOException expected) {}
        }
    }

    private static final class Fake implements IndexJournal.Reader {
        long journal = 300, first = 8, until = 512, previous = -1;
        boolean denied, denyRead;
        final Map<Path, Long> ids = new HashMap<>();
        final List<long[]> log = new ArrayList<>();

        @Override public IndexJournal.Window query(Path drive) throws IOException {
            if (denied) throw new IOException("unavailable");
            return new IndexJournal.Window(7, journal, first, until);
        }
        @Override public long identity(Path path, int volume, boolean directory) {
            expect(path.startsWith(source) && volume == 7, "outside approved root");
            return ids.computeIfAbsent(path, p -> (long)ids.size() + 1);
        }
        @Override public void read(Path drive, long from, IndexJournal.Window to, IndexJournal.Changes changes)
                throws IOException {
            if (denyRead) throw new IOException("read unavailable");
            previous = from;
            for (long[] row : log) changes.accept(row[0], row[1], (int)row[2], (int)row[3]);
        }
        void event(long id, long parent, int reason, int attr) {
            log.add(new long[]{id, parent, reason, attr});
            until += 64;
        }
        IndexDelta update() throws Exception { return IndexJournal.prepare(null, true, this); }
        void publish() {
            IndexJournal.directory(source);
            IndexJournal.directory(nested);
            IndexJournal.commit();
            log.clear();
        }
    }

    private static void journal() throws Exception {
        pages();
        DeskLibrary.cfg.watch = true;
        DeskLibrary.cfg.useJournal = true;
        Fake mock = new Fake();
        expect(mock.update() == null, "first update requires baseline");
        mock.publish();
        Path cursor = profile.resolve("index-usn-v1.bin");
        expect(Files.isRegularFile(cursor), "durable baseline");
        byte[] before = Files.readAllBytes(cursor);
        mock.event(30000, 40000, 0x100, 0x10); // unrelated directory change
        IndexDelta empty = mock.update();
        expect(mock.previous == 512 && IndexJournal.unchanged(empty), "ignore unrelated parent");
        IndexJournal.reset(); // no commit: restart must reuse the old boundary
        expect(Arrays.equals(before, Files.readAllBytes(cursor)), "cursor unchanged on interrupted update");
        long old = mock.identity(text, 7, false), parent = mock.identity(nested, 7, true);
        FileTime time = Files.getLastModifiedTime(text);
        put(text, "delta 其他文件暂不更新");
        Files.setLastModifiedTime(text, time);
        mock.event(old, parent, 0x80000001, 0x20);
        IndexDelta one = mock.update();
        expect(one != null && mock.previous == 512 && one.files.equals(Collections.singleton(text.toFile())),
            "restart replays only the changed file");
        expect(one.apply(), "in-place edit");
        call(DeskLibrary.searcher, "replaceLuceneSearcher");
        DeskUI.coverage(one);
        IndexJournal.commit();
        mock.log.clear();
        expect(hits("delta") == 1 && hits("bravo") == 0, "USN change with old timestamp");
        Path renamed = Files.move(text, nested.resolve("改名.txt"));
        mock.ids.put(renamed, old);
        mock.event(old, parent, 0x1000, 0x20);
        mock.event(old, parent, 0x2000, 0x20);
        IndexDelta rename = mock.update();
        expect(rename != null && rename.files.equals(new HashSet<>(Arrays.asList(text.toFile(), renamed.toFile()))),
            "rename is delete plus add");
        expect(rename.apply(), "rename batch");
        call(DeskLibrary.searcher, "replaceLuceneSearcher");
        DeskUI.coverage(rename);
        IndexJournal.commit();
        mock.log.clear();
        text = renamed;
        mock.event(555, parent, 0x100, 0x10);
        expect(mock.update() == null, "new directory cannot be assumed empty");
        mock.publish();
        mock.first = mock.until + 1;
        mock.until += 100;
        expect(mock.update() == null, "journal gap");
        mock.publish();
        mock.journal++;
        expect(mock.update() == null, "journal replaced");
        mock.publish();
        mock.denied = true;
        expect(mock.update() == null && IndexResources.journalState.contains("不可用"), "permissions fallback");
        mock.denied = false;
        mock.denyRead = true;
        expect(mock.update() == null, "USN query allowed but read denied");
        mock.publish();
        expect(IndexResources.journalState.contains("回放未完成"), "read fallback visible");
        mock.denyRead = false;
        byte[] broken = Files.readAllBytes(cursor);
        broken[broken.length - 1] ^= 1;
        Files.write(cursor, broken);
        expect(mock.update() == null, "broken baseline");
        mock.publish();
        LibraryStatus.begin();
        IndexJournal.reset();
        expect(mock.update() == null, "interrupted previous run");
        mock.publish();
        expect(LibraryStatus.record("已更新", 1, 2, 0, 0, 0, 0, 2500000000L), "activity");
        IndexJournal.reset();
        expect(IndexJournal.unchanged(mock.update()), "persisted clean cursor");
        IndexJournal.commit();
        DeskLibrary.cfg.watch = false;
        expect(mock.update() == null, "manual-only library");
        System.out.println("PASS: bounded nameless USN replay, restart, rename, gap, denial, corruption and interruption");
    }

    private static void resources() throws Exception {
        final long gib = 1024 * DeskStart.MB;
        expect(IndexThrottle.pressure(85, 2*gib, 8*gib, false)
            && IndexThrottle.pressure(77, 2*gib, 8*gib, true)
            && !IndexThrottle.pressure(71, 2*gib, 8*gib, true)
            && IndexThrottle.pressure(30, gib/2, 8*gib, false)
            && !IndexThrottle.pressure(-1, -1, -1, false), "adaptive pressure and hysteresis");
        for (int i = 0; i < 29; i++) IndexResources.record(TimeUnit.MILLISECONDS.toNanos(2000 + i), i);
        IndexResources.Snapshot view = IndexResources.snapshot();
        expect(view.trend.split("\n").length == 24 && view.lastIndexMs == 2028
            && view.heapUsed > 0 && view.heapMax >= view.heapUsed && view.cpuPercent >= -1
            && view.cpuPercent <= 100 && view.usage.indexes > 0, "bounded resource statistics");
        String history = new String(Files.readAllBytes(profile.resolve("resource-history.tsv")), StandardCharsets.UTF_8);
        expect(!history.contains(root.toString()) && !history.contains("改名"), "no paths in resource history");
        System.out.println("PASS: adaptive rates, bounded history and measured memory and storage");
    }

    /** Opt in only on a fixed NTFS scratch directory on Windows 10+.
     * The OS adapter is identical to production. Nothing is enabled or elevated. */
    private static void nativeJournal() throws Exception {
        DeskLibrary.cfg.watch = true;
        DeskLibrary.cfg.useJournal = true;
        DeskLibrary.update();
        DeskUI.coverage();
        expect(IndexResources.journalState.contains("基线已保存"), "native USN unavailable " + IndexResources.journalState);
        IndexJournal.reset();
        put(text, "echo 实际日志更改");
        File added = put(source.resolve("新增.txt"), "foxtrot 日志新增");
        DeskLibrary.updateScheduled(null);
        IndexDelta update = DeskLibrary.appliedDelta;
        expect(update != null && update.files.equals(new HashSet<>(Arrays.asList(text.toFile(), added))),
            "native modify/add " + IndexResources.journalState);
        DeskUI.coverage(update);
        expect(hits("echo") == 1 && hits("foxtrot") == 1 && hits("delta") == 0, "native update content");
        IndexJournal.reset();
        Files.delete(added.toPath());
        DeskLibrary.updateScheduled(null);
        update = DeskLibrary.appliedDelta;
        expect(update != null && update.files.equals(Collections.singleton(added)),
            "native delete " + IndexResources.journalState);
        DeskUI.coverage(update);
        expect(hits("foxtrot") == 0, "native deleted document hidden");
        DeskLibrary.updateScheduled(null);
        expect(DeskLibrary.appliedDelta != null && DeskLibrary.appliedDelta.files.isEmpty(),
            "unchanged target " + IndexResources.journalState);
        DeskUI.coverage(DeskLibrary.appliedDelta);
        Path moved = Files.createDirectory(source.resolve("new-folder"));
        put(moved.resolve("sub.txt"), "golf 子目录");
        DeskLibrary.updateScheduled(null);
        expect(DeskLibrary.appliedDelta == null && hits("golf") == 1, "native directory rescan");
        DeskUI.coverage();
        DeskLibrary.cfg.watch = false;
        System.out.println("PASS: live unprivileged USN, offline changes, addition, deletion, no-op, subtree reconciliation");
    }

    public static void main(String[] args) {
        try {
            prepare();
            retry();
            cache();
            journal();
            resources();
            if (Arrays.asList(args).contains("--native-usn-test")) nativeJournal();
            call(DeskLibrary.searcher, "shutdown");
            System.exit(0);
        } catch (Throwable ex) {
            ex.printStackTrace();
            System.exit(1);
        }
    }
}
