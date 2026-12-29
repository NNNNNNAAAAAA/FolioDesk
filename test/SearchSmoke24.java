// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.store.RAMDirectory;

/** Search 2.4 regression suite. All indexes, documents and OCR are synthetic. */
public final class SearchSmoke24 {
    private static final int PHRASE = DeskStart.Config.PHRASE, FRAGMENT = DeskStart.Config.FRAGMENT;
    private static final int TERMS = DeskStart.Config.TERMS, REGEX = DeskStart.Config.REGEX;
    private static final String MODEL = "QX-4820.305";
    private static final List<String> names = new ArrayList<>();

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static DeskSearch.Options options() {
        DeskSearch.Options o = new DeskSearch.Options();
        o.smart = o.autoContinue = o.hanVariants = o.idVariants = true;
        return o;
    }

    private static File put(Path root, String file, String text) throws IOException {
        return Files.write(root.resolve(file), text.getBytes(StandardCharsets.UTF_8)).toFile().getCanonicalFile();
    }

    private static DeskSearch run(File root, int mode, String term, DeskSearch.Options o) throws Exception {
        DeskSearch task = new DeskSearch(() -> false);
        task.run(term, mode, Collections.emptySet(), names, null, root, o);
        return task;
    }

    private static void exactly(DeskSearch result, String... expected) {
        Set<String> files = new TreeSet<>();
        for (DeskUI.Hit hit : result.hits) check(files.add(hit.name), "Repeated file " + hit.name);
        check(files.equals(new TreeSet<>(Arrays.asList(expected))),
                "Expected " + Arrays.toString(expected) + " got " + files + " " + result.note);
    }

    private static void positional(File file) {
        check(SearchVariants.available(), "Windows simplified Chinese mapping unavailable");
        String text = "😀帳單中的進貨採\r\n 購價、进貨採购價。";
        SearchMatch mixed = new SearchQuery("进货采购价", FRAGMENT, options())
                .evaluate(file, text, null, false, () -> {});
        check(mixed != null && mixed.count == 2 && mixed.first.equals("進貨採\r\n 購價"), "Mixed Han spelling");
        check(mixed.positions.get(0) == text.indexOf('進') && mixed.positions.get(1) == text.indexOf('进'),
                "Original UTF-16 offsets");
        SearchMatch repeated = new SearchQuery("进货采购价 進貨採購價", TERMS, options())
                .evaluate(file, text, null, false, () -> {});
        check(repeated != null && repeated.count == 2, "Double-counted equivalent terms");
        check(SearchQuery.choose("2026年", PHRASE, options()) == PHRASE
                && SearchQuery.choose("ＱＸ４８２０", PHRASE, options()) == FRAGMENT,
                "Accidental model routing of ordinary dates");
        String id = "😀項目 ＱＸ－\r\n４８２０．３０５ / qx‑4820.305 结束";
        SearchMatch number = new SearchQuery(MODEL, FRAGMENT, options()).evaluate(file, id, null, false, () -> {});
        check(number != null && number.count == 2 && number.first.equals("ＱＸ－\r\n４８２０．３０５"), "Wrapped ID");
        check(number.positions.get(0) == id.indexOf('Ｑ') && number.positions.get(1) == id.indexOf('q'),
                "Original number offsets");
        for (String bad : Arrays.asList("QX_4820.305", "QX-4820,305", "QX-48\n20.305", "QX-\f4820.305",
                "QX-\n\n4820.305", "QX- 4820.305", "QX 4820.305")) {
            check(new SearchQuery(MODEL, FRAGMENT, options()).evaluate(file, bad, null, false, () -> {}) == null,
                    "Unrelated identifier matched " + bad);
        }
        check(new SearchQuery("采购", REGEX, options()).evaluate(file, "採購", null, false, () -> {}) == null,
                "Changed regex semantics");
        check(new SearchQuery("进货采购价", FRAGMENT, options()).evaluate(file, null, "進貨\f採購價", false,
                () -> {}) == null, "Combined pages");
        System.out.println("PASS: mixed script, UTF-16 positions, hyphens, line and page boundaries");
    }

    private static void chinese(File root) throws Exception {
        String[] all = {"sc.txt", "tc.txt", "mixed.txt", "進貨採購價.txt", "新增進貨採購價.txt", "scan.pdf"};
        for (String q : Arrays.asList("进货采购价", "進貨採購價", "进貨採购價")) {
            exactly(run(root, FRAGMENT, q, options()), all);
            exactly(run(root, PHRASE, q, options()), all);
        }
        DeskSearch.Options strict = options();
        strict.hanVariants = false;
        exactly(run(root, FRAGMENT, "进货采购价", strict), "sc.txt");
        DeskSearch.Options quick = options();
        quick.smart = false;
        quick.resultLimit = 8;
        DeskSearch fast = run(root, PHRASE, "进货采购价", quick);
        check(fast.checked == 0 && fast.hits.stream().anyMatch(h -> h.name.equals("tc.txt")),
                "Index-only traditional search");
        DeskUI.Hit scan = fast.hits.stream().filter(h -> h.name.equals("scan.pdf")).findFirst()
                .orElseThrow(() -> new AssertionError("Missing indexed OCR page"));
        PreviewText ocrPreview = PreviewText.read(scan, scan.matchTerm, PHRASE);
        check(scan.ocrPage == 2 && !ocrPreview.ranges.isEmpty() && ocrPreview.text.contains("進貨採購價"), "OCR preview page");
        DeskSearch exact = run(root, FRAGMENT, "进货采购价", options());
        for (DeskUI.Hit h : exact.hits) {
            if (h.name.equals("scan.pdf")) check(h.ocrMatch && h.ocrPage == 2 && h.matchTerm.equals("進貨採購價"),
                    "OCR original text and page");
            if (h.name.equals("mixed.txt")) {
                PreviewText p = PreviewText.read(h, "进货采购价", FRAGMENT);
                int[] range = p.ranges.get(0);
                check(p.text.substring(range[0], range[1]).equals("进貨採购價"), "Original highlight");
            }
        }
        exactly(run(root, TERMS, "进货采购价 发票 -作废", options()), "tc.txt");
        System.out.println("PASS: simplified/traditional, mixed forms, filename, OCR, index-only, exclusions");
    }

    private static void models(File root) throws Exception {
        String[] all = {"sku-a.txt", "sku-b.txt", "sku-c.txt", "sku-d.txt", "sku-e.txt"};
        for (String q : Arrays.asList(MODEL, "ＱＸ－４８２０．３０５", "qx‑4820.305")) {
            exactly(run(root, FRAGMENT, q, options()), all);
            exactly(run(root, PHRASE, q, options()), all);
        }
        DeskSearch.Options strict = options();
        strict.idVariants = false;
        exactly(run(root, FRAGMENT, MODEL, strict), "sku-a.txt", "sku-e.txt");
        DeskSearch.Options cased = options();
        cased.wholeWords = cased.caseSensitive = true;
        exactly(run(root, FRAGMENT, MODEL, cased), "sku-a.txt", "sku-b.txt", "sku-d.txt");
        DeskSearch.Options few = options();
        few.resultLimit = 2;
        DeskSearch limited = run(root, FRAGMENT, MODEL, few);
        check(limited.hits.size() == 2 && limited.truncated && limited.next == null, "Result limit");
        System.out.println("PASS: full-width identifiers, strict punctuation, case, boundaries, result cap");
    }

    private static void batches(File root) throws Exception {
        DeskSearch.Options o = options();
        AtomicInteger callbacks = new AtomicInteger();
        o.quick = hits -> check(callbacks.incrementAndGet() == 1 && hits.size() == 75, "Repeated quick callback");
        Set<String> seen = new HashSet<>();
        int batches = 0;
        do {
            DeskSearch q = run(root, PHRASE, "stockprobe", o);
            check(q.supplemented && ++batches <= 4 && q.totalSkipped == 0, "Unexpected batch " + q.note);
            for (DeskUI.Hit h : q.hits) check(seen.add(h.path), "Duplicate on resume");
            if (batches == 1) {
                check(q.next != null && q.checked <= DeskSearch.SMART_CHECKS, "First supplement bound");
                DeskSearch.Options changed = options();
                changed.idVariants = false;
                changed.cursor = q.next;
                try {
                    run(root, PHRASE, "stockprobe", changed);
                    throw new AssertionError("Cursor reused after changing matching rules");
                } catch (IllegalArgumentException expected) {}
            }
            o.cursor = q.next;
        } while (o.cursor != null);
        check(callbacks.get() == 1 && seen.size() == 75 + 56, "Missing continued hits " + seen.size());
        AtomicBoolean stop = new AtomicBoolean();
        o.quick = partial -> stop.set(true);
        try {
            new DeskSearch(stop::get).run("stockprobe", PHRASE, Collections.emptySet(), names, null, root, o);
            throw new AssertionError("Ignored cancellation");
        } catch (CancellationException expected) {}
        System.out.println("PASS: broad smart queries, deduplication, cursor invalidation and cancellation");
    }

    private static void rank(File root) {
        List<DeskUI.Hit> hits = new ArrayList<>();
        String[] expected = {MODEL + ".txt", MODEL + " 物料单.txt", "甲 " + MODEL + " 物料单.txt", MODEL + "2.txt"};
        for (String item : expected) hits.add(0, new DeskUI.Hit(new File(root, item).getPath(), 0, 0));
        SearchRank.sort(hits, MODEL);
        for (int i = 0; i < expected.length; i++) check(hits.get(i).name.equals(expected[i]), "Model ranking " + i);
        for (String suffix : Arrays.asList("-XL", ".1", "_PRO")) {
            DeskUI.Hit longer = new DeskUI.Hit(new File(root, MODEL + suffix + ".txt").getPath(), 0, 0);
            List<DeskUI.Hit> related = Arrays.asList(longer, hits.get(2));
            SearchRank.sort(related, MODEL);
            check(related.get(0) == hits.get(2), "Suffix outranked a complete model number " + suffix);
        }
        DeskUI.Hit a = new DeskUI.Hit(new File(root, "first.txt").getPath(), 0, 0);
        DeskUI.Hit b = new DeskUI.Hit(new File(root, "second.txt").getPath(), 0, 0);
        List<DeskUI.Hit> ties = Arrays.asList(b, a);
        SearchRank.sort(ties, MODEL);
        check(ties.get(0) == b, "Unstable ordering");
        a.indexScore = 90;
        b.indexScore = 18;
        SearchRank.sort(ties, MODEL);
        check(ties.get(0) == a, "Index relevance ignored");
        System.out.println("PASS: complete model number ahead of partial prefix, stable ties");
    }

    // Optional argument "stress". Build postings in memory with no real files
    // or profile. This checks candidate coverage, not end-to-end parsing speed.
    private static void stress() throws Exception {
        System.setProperty("desk.home", Files.createTempDirectory("FolioDesk-stress24-").toString());
        int count = 180000;
        BitSet expected = new BitSet();
        try (RAMDirectory storage = new RAMDirectory(); StandardAnalyzer analyzer = new StandardAnalyzer()) {
            IndexWriterConfig config = new IndexWriterConfig(analyzer);
            config.setRAMBufferSizeMB(8);
            config.setMergeScheduler(new SerialMergeScheduler());
            try (IndexWriter writer = new IndexWriter(storage, config)) {
                Document doc = new Document();
                TextField text = new TextField("content", "", Field.Store.NO);
                doc.add(text);
                for (int i = 0; i < count; i++) {
                    if (i % 8192 == 0) expected.set(i);
                    String item = i % 16384 == 0 ? "進貨採購價 ＱＸ－４８２０．３０５"
                        : i % 8192 == 0 ? "进貨採购價 QX-4820.305" : "进货清单 采购附件 QX-4820.306";
                    // A distinct term per document, without numeric fragments
                    // that also occur in the identifier under test.
                    text.setStringValue(item + " id" + Integer.toString(200000 + i).replace('3', 'k'));
                    writer.addDocument(doc);
                }
            }
            try (DirectoryReader reader = DirectoryReader.open(storage)) {
                check(reader.maxDoc() == count, "Synthetic collection size");
                for (int round = 0; round < 2; round++) {
                    for (String term : Arrays.asList("进货采购价", MODEL, "進货采購價 ＱＸ－４８２０．３０５")) {
                        long started = System.nanoTime();
                        FragmentSearch.Plan plan = new FragmentSearch.Plan(term, 0, true, true);
                        BitSet actual = plan.candidates(reader, () -> false);
                        long ms = (System.nanoTime() - started) / 1000000;
                        check(actual.equals(expected), "Wrong candidate set " + term + " " + actual.cardinality());
                        System.out.println("PASS: " + term + ", " + actual.cardinality() + "/" + count
                                + " synthetic postings matches, " + ms + " ms");
                    }
                }
            }
            System.out.println("PASS: " + storage.ramBytesUsed() / (1 << 20) + " MiB index, "
                    + Runtime.getRuntime().maxMemory() / (1 << 20) + " MiB heap limit");
        }
    }

    private static void verify(boolean ansj) throws Exception {
        Path tmp = Files.createTempDirectory("FolioDesk-search24-").toRealPath();
        System.setProperty("desk.home", Files.createDirectory(tmp.resolve("profile")).toString());
        Path dir = Files.createDirectory(tmp.resolve("library"));
        File root = dir.toFile().getCanonicalFile();
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(root);
        conf.reserve = 2;
        conf.include = "txt,pdf";
        conf.analyzer = ansj ? 2 : 0;
        conf.indexSpeed = 2;
        conf.ocr = true;
        conf.pages = 3;
        conf.programUpdates = false;
        conf.validate();
        conf.save();
        positional(put(dir, "sc.txt", "本期进货采购价 发票 作废"));
        put(dir, "tc.txt", "本期進貨採購價 發票");
        put(dir, "mixed.txt", "本期进貨採购價 發票 作廢");
        put(dir, "進貨採購價.txt", "附加正文字段");
        put(dir, "sku-a.txt", "型号 QX-4820.305 物料清单");
        put(dir, "sku-b.txt", "型号 ＱＸ－４８２０．３０５ 物料清单");
        put(dir, "sku-c.txt", "型号 qx‑4820.305 物料清单");
        put(dir, "sku-d.txt", "型号 QX–\r\n４８２０．３０５ 物料清单");
        put(dir, "sku-e.txt", "型号 QX-4820.305A 物料清单");
        put(dir, "sku-f.txt", "型号 QX_4820.305 物料清单");
        for (int i = 0; i < 131; i++) put(dir, "row-" + i + ".txt", i < 75 ? "stockprobe" : "restockprobe");
        DeskLibrary.init();
        DeskLibrary.update();
        File late = put(dir, "新增進貨採購價.txt", "后续文件");
        names.add(late + "\t" + late.lastModified() + "\t1");
        File scan = put(dir, "scan.pdf", "");
        try (DataOutputStream out = new DataOutputStream(new java.util.zip.GZIPOutputStream(
                Files.newOutputStream(DeskLibrary.base.toPath().resolve("ocr.gz"), StandardOpenOption.CREATE_NEW)))) {
            out.writeUTF(DeskLibrary.id(scan));
            out.writeUTF("封面\f進貨採購價");
        }
        DeskLibrary.readCache();
        chinese(root);
        models(root);
        batches(root);
        rank(root);
        if (DeskLibrary.searcher != null) EngineBridge.call(DeskLibrary.searcher, "shutdown");
        System.out.println("PASS: SearchSmoke24 (" + (ansj ? "Ansj" : "Standard") + ")");
    }

    public static void main(String[] args) {
        try {
            if (args.length > 0 && args[0].equals("stress")) stress();
            else verify(args.length > 0 && args[0].equals("ansj"));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }
}
