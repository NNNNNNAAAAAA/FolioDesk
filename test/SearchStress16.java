// SPDX-License-Identifier: EPL-1.0

import java.nio.file.Files;
import java.util.*;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;

/** Optional synthetic stress run. No source tree or real index is opened. */
public final class SearchStress16 {
    private static final int COUNT = 170000;
    private static final Runnable POLL = () -> {};
    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static long millis(long start) { return (System.nanoTime() - start) / 1000000; }

    private static String repeated(String word, int times) {
        return String.join("", Collections.nCopies(times, word));
    }

    private static String repeatChar(char value, int size) {
        char[] chars = new char[size];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static void longText() {
        String syllables = repeated("zhong", 12) + "ya";
        String initials = repeatChar('z', 63) + "y";
        String chinese = repeatChar('中', 4 << 20);
        for (String term : Arrays.asList(initials, syllables)) {
            SearchPinyin plan = new SearchPinyin(term);
            String doc = chinese + "牙";
            long start = System.nanoTime();
            SearchMatch hit = plan.scan(doc, POLL, false);
            int expected = term.equals(initials) ? 64 : 13;
            require(hit != null && hit.count == 1 && hit.ranges.get(0)[0] == doc.length() - expected
                    && hit.ranges.get(0)[1] == doc.length(), "Long ambiguous pinyin " + term);
            System.out.println("PASS: " + term.length() + "-letter pinyin / " + doc.length()
                    + " Han characters, " + millis(start) + " ms");
        }
        String term = repeatChar('a', 46) + "bc";
        SearchFuzzy fuzzy = new SearchFuzzy(term, false, false);
        String latin = repeatChar('a', 16 << 20) + "bc";
        long start = System.nanoTime();
        SearchMatch hit = fuzzy.scan(latin, POLL, false);
        require(hit != null && hit.count == 1 && hit.ranges.get(0)[0] == latin.length() - term.length(),
                "Long fuzzy offsets");
        System.out.println("PASS: 48-letter fuzzy / " + latin.length() + " Latin characters, " + millis(start) + " ms");
    }

    private static void query(IndexReader reader, String term, int mode, int minimum) throws Exception {
        long start = System.nanoTime();
        BitSet ids;
        if (mode == 0) ids = new FragmentSearch.Plan(term, 0).candidates(reader, () -> false);
        else if (mode == 1) ids = new SearchPinyin(term).candidates(reader, 0, POLL);
        else ids = new SearchFuzzy(term, false, false).candidates(reader, 0, POLL);
        require(ids.cardinality() >= minimum && (minimum == 0 || ids.get(0)), "Missing candidates for " + term);
        System.out.println("PASS: " + term + " candidates " + ids.cardinality() + ", "
                + millis(start) + " ms, bitset capacity " + ids.size() / 8 + " bytes");
    }

    private static void index() throws Exception {
        try (Directory index = new RAMDirectory(); StandardAnalyzer analyzer = new StandardAnalyzer()) {
            IndexWriterConfig config = new IndexWriterConfig(analyzer);
            config.setRAMBufferSizeMB(12);
            String[] names = new String[COUNT];
            try (IndexWriter writer = new IndexWriter(index, config)) {
                Document document = new Document();
                TextField content = new TextField("content", "input", Field.Store.NO);
                document.add(content);
                for (int i = 0; i < COUNT; i++) {
                    names[i] = "项目文件-快照-" + i + ".txt";
                    content.setStringValue((i % 8192 == 0 ? "采购合同 warehouse " : "供应清单 采购附件 ")
                        + "客户资料 合同文件 测试报告 id" + (200000 + i));
                    writer.addDocument(document);
                }
            }
            try (DirectoryReader reader = DirectoryReader.open(index)) {
                require(reader.maxDoc() == COUNT, "Index size");
                int minimum = 1 + (COUNT - 1) / 8192;
                SearchQuery needle = new SearchQuery("采购合同", DeskStart.Config.PHRASE, new DeskSearch.Options());
                for (int round = 0; round < 2; round++) {
                    long start = System.nanoTime();
                    for (String name : names) require(!needle.probe(name, POLL), "Unexpected filename");
                    System.out.println("PASS: checked " + COUNT + " synthetic names in " + millis(start) + " ms");
                    query(reader, "采购合同", 0, minimum);
                    query(reader, "202913", 0, 0);
                    query(reader, "cght", 1, minimum);
                    query(reader, "caigouhetong", 1, minimum);
                    query(reader, "采构合同", 2, minimum);
                    query(reader, "warehosue", 2, minimum);
                    query(reader, "202913", 2, 0);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("desk.home", Files.createTempDirectory("FolioDesk-stress16-").toString());
        longText();
        if (args.length > 0 && args[0].equals("index")) index();
        System.out.println("PASS: SearchStress16 under " + Runtime.getRuntime().maxMemory() / (1 << 20) + " MiB heap");
    }
}
