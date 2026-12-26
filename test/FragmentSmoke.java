// SPDX-License-Identifier: EPL-1.0

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Isolated fragment regression checks. No system profiles or existing indexes. */
public final class FragmentSmoke {
    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static File put(Path root, String name, String content) throws Exception {
        Path path = root.resolve(name);
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        return path.toFile().getCanonicalFile();
    }

    private static FragmentSearch.Result query(String term, Set<String> stale, int limit) throws Exception {
        int[] last = {-1};
        FragmentSearch.Result r = FragmentSearch.search(term, stale, limit, () -> false, p -> {
            check(p >= 0 && p <= 100 && p > last[0], "Invalid progress");
            last[0] = p;
        });
        check(last[0] == 100, "Missing final progress");
        return r;
    }

    private static FragmentSearch.Result query(String term) throws Exception {
        return query(term, Collections.emptySet(), 5000);
    }

    private static void only(String term, File f, boolean filename) throws Exception {
        FragmentSearch.Result r = query(term);
        check(!r.truncated && r.matches.size() == 1, "Expected one match for " + term);
        FragmentSearch.Match hit = r.matches.get(0);
        check(f.equals(new File(hit.path)) && hit.filename == filename, "Wrong match for " + term);
        check(hit.start < hit.end && FragmentSearch.contains(hit.preview.substring(hit.start, hit.end), term),
                "Incorrect highlight for " + term);
    }

    private static void entry(ZipOutputStream zip, String path, String content) throws Exception {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static void slides(Path tmp) throws Exception {
        String p = "http://schemas.openxmlformats.org/presentationml/2006/main";
        String a = "http://schemas.openxmlformats.org/drawingml/2006/main";
        String r = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
        String z = "http://schemas.openxmlformats.org/package/2006/relationships";
        String shape = "<p:sld xmlns:p='" + p + "' xmlns:a='" + a + "'><p:cSld><p:spTree><p:sp><p:txBody>"
                + "<a:p><a:r><a:t>TEXT</a:t></a:r><a:r><a:t>分段</a:t></a:r></a:p>"
                + "</p:txBody></p:sp></p:spTree></p:cSld></p:sld>";
        Path deck = tmp.resolve("runs.pptx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(deck))) {
            entry(zip, "ppt/presentation.xml", "<p:presentation xmlns:p='" + p + "' xmlns:r='" + r
                + "'><p:sldIdLst><p:sldId r:id='b'/><p:sldId r:id='a'/><p:sldId r:id='d'/></p:sldIdLst></p:presentation>");
            entry(zip, "ppt/_rels/presentation.xml.rels", "<Relationships xmlns='" + z + "'>"
                + "<Relationship Id='a' Type='" + r + "/slide' Target='slides/slide1.xml'/>"
                + "<Relationship Id='b' Type='" + r + "/slide' Target='slides/slide2.xml'/>"
                + "<Relationship Id='d' Type='" + r + "/slide' Target='slides/slide4.xml'/></Relationships>");
            entry(zip, "ppt/slides/slide1.xml", shape.replace("TEXT", "后页"));
            entry(zip, "ppt/slides/slide2.xml", shape.replace("TEXT", "前页"));
            entry(zip, "ppt/slides/slide3.xml", shape.replace("TEXT", "孤立页"));
            entry(zip, "ppt/slides/slide4.xml", shape.replace("<p:sld ", "<p:sld show='0' ").replace("TEXT", "隐藏页"));
        }
        try (ZipFile zip = new ZipFile(deck.toFile())) {
            FragmentSlides reader = new FragmentSlides(() -> {});
            check("前页".equals(reader.match(zip, s -> s.contains("页"))), "Presentation order");
            check(reader.match(zip, s -> s.contains("孤立")) == null, "Unreferenced slide");
            check(reader.match(zip, s -> s.contains("隐藏")) == null, "Hidden slide fallback");
            check(reader.match(zip, s -> s.contains("页分段")) == null, "Multi-run fallback");
        }
    }

    private static void scope(Path a, Path b, File target) throws Exception {
        File root = b.toFile().getCanonicalFile();
        Set<String> stale = Collections.emptySet();
        FragmentSearch.Result result = FragmentSearch.search("manymatches", stale, 5000, () -> false, null, root);
        check(!result.truncated && result.checked == 1 && result.matches.size() == 1
                && result.matches.get(0).path.equals(target.getPath()), "Scope before verification budget");
        check(FragmentSearch.search("__", stale, 5000, () -> false, null, root).matches.isEmpty(),
                "Out-of-scope indexed filename");
        check(FragmentSearch.search("manymatches", stale, 5000, () -> false, null,
                b.resolve("unindexed").toFile()).matches.isEmpty(), "Unknown root widened the search");

        // These files were added after indexing so only supplemental sources can match.
        File nameA = put(a, "补查标识-a.txt", "");
        File nameB = put(b, "补查标识-b.txt", "");
        List<String> names = Arrays.asList(nameA + "\t1\t1", nameB + "\t1\t1");
        File imageA = put(a, "one.png", "");
        File imageB = put(b, "two.png", "");
        Map<String, String> cache = new LinkedHashMap<>();
        cache.put(DeskLibrary.id(imageA), "补查标识");
        cache.put(DeskLibrary.id(imageB), "补查标识");
        DeskLibrary.cfg.include = "txt,png";
        DeskLibrary.cfg.patterns();
        DeskLibrary.cfg.ocr = true;
        DeskLibrary.cache = cache;
        try {
            DeskSearch filtered = new DeskSearch(() -> false);
            filtered.run("补查标识", DeskStart.Config.FRAGMENT, stale, names, null, root);
            check(filtered.hits.size() == 2
                    && filtered.hits.stream().anyMatch(h -> h.path.equals(nameB.getPath()))
                    && filtered.hits.stream().anyMatch(h -> h.path.equals(imageB.getPath()) && h.ocrMatch),
                    "Scoped supplemental filename and OCR");
            DeskSearch all = new DeskSearch(() -> false);
            all.run("补查标识", DeskStart.Config.FRAGMENT, stale, names, null);
            check(all.hits.size() == 4, "Unfiltered supplemental sources");
            DeskSearch phrase = new DeskSearch(() -> false);
            phrase.run("共用查找词", DeskStart.Config.PHRASE, stale, names, null, root);
            check(phrase.hits.size() == 1 && new File(phrase.hits.get(0).path).getParentFile().equals(root),
                    "Scope before the phrase result cap");
            DeskSearch allPhrases = new DeskSearch(() -> false);
            allPhrases.run("共用查找词", DeskStart.Config.PHRASE, stale, names, null);
            check(allPhrases.hits.size() == 2, "Unfiltered phrase includes both roots");
            DeskSearch extraPhrase = new DeskSearch(() -> false);
            extraPhrase.run("补查标识", DeskStart.Config.PHRASE, stale, names, null, root);
            check(extraPhrase.hits.size() == 2
                    && extraPhrase.hits.stream().anyMatch(h -> h.path.equals(nameB.getPath()))
                    && extraPhrase.hits.stream().anyMatch(h -> h.path.equals(imageB.getPath()) && h.ocrMatch),
                    "Phrase scope includes only in-scope supplemental records");
        } finally {
            DeskLibrary.cache = Collections.emptyMap();
            DeskLibrary.cfg.ocr = false;
            DeskLibrary.cfg.include = "txt";
            DeskLibrary.cfg.patterns();
        }
    }

    private static void verify() throws Exception {
        Path tmp = Files.createTempDirectory("FolioDesk-fragment-");
        slides(tmp);
        System.setProperty("desk.home", Files.createDirectory(tmp.resolve("profile")).toString());
        Path a = Files.createDirectory(tmp.resolve("one"));
        Path b = Files.createDirectory(tmp.resolve("two"));
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(a.toFile(), b.toFile());
        conf.reserve = 2;
        conf.include = "txt";
        conf.validate();
        conf.save();

        File sample = put(a, "甲__资料.txt", "银杉项目\r\n验收报告 AB-4820X 37.625 Druckbegrenzungsventil 共用查找词");
        File other = put(b, "乙资料.txt", "银杉项目  验收报告 AB 4820X 37,625 共用查找词");
        File hidden = put(b, "excluded.txt", "保密候选 样例");
        for (int i = 0; i < FragmentSearch.MAX_CHECKS + 1; i++)
            put(a, "copy" + i + ".txt", "manymatches");
        File late = put(b, "late.txt", "manymatches");
        DeskLibrary.init();
        DeskLibrary.update();

        only("AB-4820X", sample, false);
        only("37.625", sample, false);
        only("BEGRENZUNG", sample, false);
        only("杉项目验收", sample, false);
        only("甲__资料", sample, true);
        only("__", sample, true);
        only("37,625", other, false);
        check(query("4820").matches.size() == 2, "Numeric infix");
        check(query("AB*4820X").matches.isEmpty(), "Query syntax must remain literal");
        check(query("共用查找词", Collections.singleton(sample.getPath()), 5000).matches.size() == 1, "Stale filter");
        check(query("共用查找词", Collections.emptySet(), 1).truncated, "Result limit");
        FragmentSearch.Result capped = query("manymatches");
        check(capped.truncated && capped.checked <= FragmentSearch.MAX_CHECKS && !capped.note.isEmpty(),
                "Body verification limit");
        check(capped.matches.stream().noneMatch(m -> m.path.equals(late.getPath())), "Fixture must exhaust root A");
        scope(a, b, late);
        AtomicInteger polls = new AtomicInteger();
        try {
            FragmentSearch.search("4820", Collections.emptySet(), 5000, () -> polls.incrementAndGet() >= 5, null);
            throw new AssertionError("Cancellation ignored");
        } catch (CancellationException ok) {}
        String text = "前😀甲\r\n乙 候选甲乙";
        int[] first = FragmentSearch.find(text, "甲乙", 0);
        int[] next = FragmentSearch.find(text, "甲乙", first[1]);
        check(first[0] == 3 && first[1] == 7 && next[0] == text.lastIndexOf("甲乙"), "UTF-16 offsets");
        check(!FragmentSearch.contains("甲 乙", "甲乙"), "Preserve spaces within a line");

        only("保密候选", hidden, false);
        DeskLibrary.cfg.exclude = "excluded.txt";
        DeskLibrary.cfg.patterns();
        check(query("保密候选").matches.isEmpty() && query("excluded.txt").matches.isEmpty(), "Exclusion changed");
        Files.delete(other.toPath());
        check(query("37,625").matches.isEmpty() && query("乙资料").matches.isEmpty(), "Missing file");
        put(a, sample.getName(), "新正文 补录");
        check(query("AB-4820X").matches.isEmpty(), "Modified source");
        DeskLibrary.update();
        only("新正文", sample, false);
        check(query("AB-4820X").matches.isEmpty(), "Deleted Lucene documents");
        EngineBridge.call(DeskLibrary.searcher, "shutdown");
        System.out.println("PASS: fragments, offsets, false positives, scope before caps, supplemental OCR and names, cancellation, refresh");
    }

    public static void main(String[] args) {
        try {
            verify();
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }
}
