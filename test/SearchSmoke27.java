// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.store.RAMDirectory;

/** Quick infix verification, cross-commit isolation and bounded candidate reuse. Synthetic files only. */
public final class SearchSmoke27 {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    private static BitSet lookup(DirectoryReader reader, String word, boolean variants) throws Exception {
        return new FragmentSearch.Plan(word, 0, false, variants).candidates(reader, () -> false);
    }

    private static void index(RAMDirectory storage, String... words) throws Exception {
        try (StandardAnalyzer analyzer = new StandardAnalyzer()) {
            IndexWriterConfig config = new IndexWriterConfig(analyzer);
            config.setOpenMode(IndexWriterConfig.OpenMode.CREATE);
            try (IndexWriter writer = new IndexWriter(storage, config)) {
                for (String word : words) {
                    Document doc = new Document();
                    doc.add(new TextField("content", word, Field.Store.NO));
                    writer.addDocument(doc);
                }
            }
        }
    }

    private static void candidates() throws Exception {
        SearchCandidates.clear();
        try (RAMDirectory a = new RAMDirectory(); RAMDirectory b = new RAMDirectory()) {
            index(a, "87482069 QZ-B011-RED", "４８２０ QZ-B011-BLUE", "QZ-B011-GRAY");
            index(b, "empty", "no", "4820");
            try (DirectoryReader reader = DirectoryReader.open(a)) {
                BitSet ids = lookup(reader, "4820", true);
                check(ids.cardinality() == 2 && ids.get(0) && ids.get(1), "initial infix");
                ids.clear();
                check(lookup(reader, "4820", false).cardinality() == 1, "fold flags");
                check(lookup(reader, "4820-RED", true).cardinality() == 1, "partially warm multi-anchor query");
                check(lookup(reader, "4820", true).cardinality() == 2, "independent intersections");
                check(SearchCandidates.hits() >= 2 && SearchCandidates.bytes() > 0, "cache hits");
                try {
                    new FragmentSearch.Plan("4820", 0, false, true).candidates(reader, () -> true);
                    throw new AssertionError("cache ignored cancellation");
                } catch (CancellationException expected) {}
            }
            long before = SearchCandidates.hits();
            try (DirectoryReader reader = DirectoryReader.open(a)) {
                check(lookup(reader, "4820", true).cardinality() == 2 && SearchCandidates.hits() > before, "reopen same commit");
            }
            try (DirectoryReader reader = DirectoryReader.open(b)) {
                BitSet ids = lookup(reader, "4820", true);
                check(ids.cardinality() == 1 && ids.get(2), "independent directory with same version");
            }
            index(a, "no", "no", "no");
            try (DirectoryReader reader = DirectoryReader.open(a)) {
                check(lookup(reader, "4820", true).isEmpty(), "rebuilt index");
            }
            BitSet end = new BitSet();
            end.set(1999999);
            for (int i = 0; i < 80; i++) SearchCandidates.put("key" + i, end);
            check(SearchCandidates.bytes() <= SearchCandidates.LIMIT && SearchCandidates.get("key0") == null
                    && SearchCandidates.get("key79") != null, "bounded LRU");
        }
        SearchCandidates.clear();
        System.out.println("PASS: committed candidate cache, cancellation, width, rebuild, roots and memory bound");
    }

    private static File write(Path dir, String name, String content) throws IOException {
        return Files.write(dir.resolve(name), content.getBytes(StandardCharsets.UTF_8)).toFile().getCanonicalFile();
    }

    private static DeskSearch query(String term, boolean quick, int mode) throws Exception {
        DeskSearch q = new DeskSearch(() -> false);
        DeskSearch.Options o = new DeskSearch.Options();
        o.smart = o.hanVariants = o.idVariants = true;
        o.quickPanel = quick;
        o.resultLimit = quick ? 12 : DeskSearch.LIMIT;
        q.run(term, mode, Collections.emptySet(), Collections.emptyList(), null, null, o);
        if (quick) check(q.checked <= 12 && q.next == null, "quick budget");
        return q;
    }

    private static void exact(DeskSearch q, String... expected) {
        Set<String> names = new HashSet<>();
        for (DeskUI.Hit hit : q.hits) names.add(hit.name);
        check(names.size() == q.hits.size() && names.equals(new HashSet<>(Arrays.asList(expected))),
                "actual " + names + " expected " + Arrays.toString(expected) + " / " + q.note);
    }

    private static void archive(Path dir) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(dir.resolve("link.zip")))) {
            zip.putNextEntry(new ZipEntry("one.txt"));
            zip.write("before".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("订单/second.txt"));
            for (int i = 0; i < 180; i++) zip.write(("nonmatching line " + i + "\n").getBytes(StandardCharsets.UTF_8));
            zip.write("\f\n【spoof.txt】\nsignalmarker 2028".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    private static void verifyMember(int mode) throws Exception {
        DeskSearch q = query("signalmarker", false, mode);
        exact(q, "link.zip");
        DeskUI.Hit hit = q.hits.get(0);
        PreviewText p = PreviewText.read(hit, "signalmarker", mode);
        check(p.text.startsWith("【订单/second.txt】\n") && p.ranges.size() == 1, "long member context " + p.text.substring(0, Math.min(42, p.text.length())));
        int[] first = p.ranges.get(0);
        check(p.text.substring(first[0], first[1]).equals("signalmarker"), "highlight after heading");
        if (mode == DeskStart.Config.FRAGMENT)
            check(hit.markup.positions.get(0) > 2500, "source offset must not be shifted by preview label");
    }

    private static void library(Path tmp, int analyzer) throws Exception {
        Path dir = Files.createDirectory(tmp.resolve("library"));
        write(dir, "a.txt", "物料 QZ-B011-RED   序列 87482069");
        write(dir, "b.txt", "物料 QZ B011 RED   序列 48206795");
        write(dir, "c.txt", "物料 QZ_B011_RED   序列 12345678");
        write(dir, "d.txt", "Druckbegrenzungsventil  金属部件");
        File map = write(dir, "e.mm", "<map><node TEXT='ABC55127XYZ'/></map>");
        for (int i = 0; i < 20; i++) write(dir, "row-" + i + ".txt", "specimen774211A");
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs.add(dir.toFile());
        archive(dir);
        conf.archives = true;
        conf.analyzer = analyzer;
        conf.reserve = 2;
        conf.indexSpeed = 2;
        conf.programUpdates = false;
        conf.validate();
        conf.save();
        DeskLibrary.init();
        DeskLibrary.update();
        int phrase = DeskStart.Config.PHRASE;
        verifyMember(phrase);
        verifyMember(DeskStart.Config.FRAGMENT);
        QueryFilters archives = new QueryFilters("", "zip, rar, 7z", "", "", "", false, false);
        check(archives.accept(new File("A.7Z"), 1, 1, 0, 0)
                && archives.accept(new File("B.Rar"), 1, 1, 0, 0)
                && !archives.accept(new File("C.7z.tmp"), 1, 1, 0, 0), "physical archive filters");
        exact(query("4820", true, phrase), "a.txt", "b.txt");
        exact(query("011-R", true, phrase), "a.txt");
        exact(query("QZ-B011-RED", true, phrase), "a.txt");
        exact(query("begrenzungs", true, phrase), "d.txt");
        DeskSearch capped = query("74211", true, phrase);
        check(capped.hits.size() == 12 && capped.truncated, "sparse query cap " + capped.hits.size());
        exact(query("55127", false, DeskStart.Config.FRAGMENT), "e.mm");
        long oldHits = IndexTextCache.summary()[2];
        exact(query("55127", false, DeskStart.Config.FRAGMENT), "e.mm");
        check(IndexTextCache.summary()[2] > oldHits, "verified format reused");
        FileTime time = Files.getLastModifiedTime(map.toPath());
        write(dir, "e.mm", "<map><node TEXT='ABC44899XYZ'/></map>");
        Files.setLastModifiedTime(map.toPath(), time);
        exact(query("55127", false, DeskStart.Config.FRAGMENT));
        check(IndexTextCache.clear() > 0 && SearchCandidates.bytes() == 0, "explicit clear");
        DeskLibrary.cfg.cacheMiB = 0;
        exact(query("4820", true, phrase), "a.txt", "b.txt");
        check(SearchCandidates.bytes() == 0, "opt out");
        if (DeskLibrary.searcher != null) EngineBridge.call(DeskLibrary.searcher, "shutdown");
        System.out.println("PASS: quick model infixes and strict punctuation, 12-check cap, extension cache and same-size rewrite");
    }

    private static void stress(int count) throws Exception {
        try (RAMDirectory storage = new RAMDirectory(); StandardAnalyzer analyzer = new StandardAnalyzer()) {
            IndexWriterConfig config = new IndexWriterConfig(analyzer);
            config.setRAMBufferSizeMB(8);
            config.setMergeScheduler(new SerialMergeScheduler());
            BitSet expected = new BitSet();
            try (IndexWriter writer = new IndexWriter(storage, config)) {
                Document doc = new Document();
                TextField text = new TextField("content", "", Field.Store.NO);
                doc.add(text);
                for (int i = 0; i < count; i++) {
                    if (i % 8192 == 0) expected.set(i);
                    text.setStringValue("sku" + i + (expected.get(i) ? "BAZ771105RED" : "BAZ778806BLUE"));
                    writer.addDocument(doc);
                }
            }
            try (DirectoryReader reader = DirectoryReader.open(storage)) {
                SearchCandidates.clear();
                AtomicInteger polls = new AtomicInteger();
                try {
                    new FragmentSearch.Plan("771105", 0).candidates(reader, () -> polls.incrementAndGet() > 8);
                    throw new AssertionError("cancel stopped polling");
                } catch (CancellationException expectedStop) {}
                check(SearchCandidates.bytes() == 0, "partial candidates published");
                long start = System.nanoTime();
                check(lookup(reader, "771105", true).equals(expected), "cold results");
                long cold = System.nanoTime() - start;
                long[] samples = new long[9];
                for (int i = 0; i < samples.length; i++) {
                    long then = System.nanoTime();
                    check(lookup(reader, "771105", true).equals(expected), "warm results");
                    samples[i] = System.nanoTime() - then;
                }
                Arrays.sort(samples);
                check(SearchCandidates.hits() == 9, "no dictionary rescans");
                System.out.printf(Locale.ROOT, "BENCH: postings=%d expected=%d coldMs=%.3f warmMedianMs=%.3f bytes=%d%n",
                        count, expected.cardinality(), cold / 1e6, samples[4] / 1e6, SearchCandidates.bytes());
            }
        }
    }

    public static void main(String[] args) {
        try {
            Path tmp = Files.createTempDirectory("FolioDesk-search27-").toRealPath();
            System.setProperty("desk.home", Files.createDirectory(tmp.resolve("profile")).toString());
            candidates();
            if (args.length > 0 && "stress".equals(args[0])) stress(180000);
            else library(tmp, args.length > 0 && "ansj".equals(args[0]) ? 2 : 0);
            System.exit(0);
        } catch (Throwable problem) { problem.printStackTrace(); System.exit(1); }
    }
}
