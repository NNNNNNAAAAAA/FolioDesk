// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.PDType1Font;

/** Search 1.6 integration tests. Only synthetic files and an isolated profile. */
public final class SearchSmoke16 {
    private static final int PHRASE = DeskStart.Config.PHRASE, FRAGMENT = DeskStart.Config.FRAGMENT,
        PINYIN = DeskStart.Config.PINYIN, FUZZY = DeskStart.Config.FUZZY;
    private static final List<String> names = new ArrayList<>();
    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static File put(Path root, String name, String content) throws Exception {
        return Files.write(root.resolve(name), content.getBytes(StandardCharsets.UTF_8)).toFile().getCanonicalFile();
    }

    private static DeskSearch run(String text, int mode, File scope, DeskSearch.Options options) throws Exception {
        DeskSearch task = new DeskSearch(() -> false);
        task.run(text, mode, Collections.emptySet(), names, null, scope, options);
        return task;
    }

    private static DeskSearch run(String text, int mode, File scope) throws Exception {
        return run(text, mode, scope, new DeskSearch.Options());
    }

    private static Set<String> files(DeskSearch result) {
        Set<String> found = new HashSet<>();
        for (DeskUI.Hit hit : result.hits) require(found.add(hit.name), "Duplicate path " + hit.name);
        return found;
    }

    private static void exactly(DeskSearch task, String... expected) {
        Set<String> found = files(task);
        require(found.equals(new HashSet<>(Arrays.asList(expected))),
                "Expected " + Arrays.toString(expected) + ", got " + found + " " + task.note);
    }

    private static void phonetic(File folder) throws Exception {
        for (String term : Arrays.asList("cght", "CAIGOUHETONG", "cai gou he tong", "cai'gou'he'tong")) {
            DeskSearch q = run(term, PINYIN, folder);
            exactly(q, "采购合同.txt", "body.txt", "late-采购合同.txt", "page.pdf");
            for (DeskUI.Hit h : q.hits) {
                require(h.markup != null && !h.markup.ranges.isEmpty(), "Pinyin offsets");
                if (h.name.equals("page.pdf")) require(h.ocrMatch && h.ocrPage == 2, "Correct OCR page");
                if (h.name.equals("body.txt"))
                    require(h.matchCount == 2 && h.markup.first.startsWith("采购"), "Pinyin counts");
            }
        }
        exactly(run("yin-hang", PINYIN, folder), "body.txt");
        exactly(run("lüshi", PINYIN, folder), "body.txt");
        exactly(run("lvshi", PINYIN, folder), "body.txt");
        exactly(run("cqfy", PINYIN, folder), "body.txt");
        DeskSearch.Options options = new DeskSearch.Options();
        options.exclude = "草稿";
        options.filter = (f, time, size) -> f.getName().endsWith(".txt");
        options.filterKey = "txt";
        exactly(run("cght", PINYIN, folder, options), "body.txt", "late-采购合同.txt");
        require(!files(run("cght", PINYIN, folder)).contains("split.pdf"), "Crossed OCR page break");
        boolean invalid = false;
        try { run("a", PINYIN, folder); } catch (IllegalArgumentException ex) { invalid = true; }
        require(invalid, "Single-letter pinyin scan permitted");
        System.out.println("PASS: initials, full spelling, alternate readings, actual highlights, subfolders and OCR");
    }

    private static boolean distanceOne(String text, String word) {
        if (text.length() < word.length()) return distanceOne(word, text);
        if (text.length() != word.length()) {
            for (int i = 0; i < text.length(); i++)
                if ((text.substring(0, i) + text.substring(i + 1)).equals(word)) return true;
            return false;
        }
        int first = -1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == word.charAt(i)) continue;
            if (first < 0) first = i;
            else return i == first + 1 && text.charAt(i) == word.charAt(first)
                    && text.charAt(first) == word.charAt(i)
                    && text.substring(i + 1).equals(word.substring(i + 1));
        }
        return true;
    }

    private static void algorithm() {
        for (int size = 3; size <= 5; size++) {
            for (int code = 1 << size; code < 2 << size; code++) {
                String term = Integer.toBinaryString(code).substring(1);
                SearchFuzzy fuzzy = new SearchFuzzy(term, true, true);
                for (int other = 1 << (size - 1); other < 4 << size; other++) {
                    String source = Integer.toBinaryString(other).substring(1);
                    SearchMatch hit = fuzzy.scan(source, () -> {}, false);
                    require((hit != null) == distanceOne(term, source), "Edit distance " + term + " " + source);
                    if (hit != null) require(hit.ranges.get(0)[0] == 0 && hit.ranges.get(0)[1] == source.length(),
                            "Incomplete match " + term + " " + source);
                }
            }
        }
        SearchFuzzy fuzzy = new SearchFuzzy("𠀀abc", true, false);
        SearchMatch unicode = fuzzy.scan("😀𠀀acb", () -> {}, false);
        require(unicode != null && unicode.ranges.get(0)[0] == 2 && unicode.ranges.get(0)[1] == 7, "Unicode offsets");
        require(fuzzy.scan("𠀀a\fbc", () -> {}, false) == null, "Crossed page boundary");
        try {
            fuzzy.scan(String.join("", Collections.nCopies(8192, "x")), () -> { throw new CancellationException(); }, false);
            throw new AssertionError("Long scan ignored cancellation");
        } catch (CancellationException expected) {}
        System.out.println("PASS: exhaustive short-word comparisons, Unicode offsets and cancellation");
    }

    private static void approximate(File folder) throws Exception {
        exactly(run("采购合同", FUZZY, folder), "采购合同.txt", "body.txt", "late-采购合同.txt",
                "page.pdf", "transpose.txt", "short.txt", "long.txt", "substitute.txt");
        DeskSearch q = run("warehouse", FUZZY, folder);
        exactly(q, "spell.txt");
        exactly(run("202913", FUZZY, folder), "digitA.txt", "digitB.txt", "digitC.txt", "digitD.txt");
        DeskUI.Hit h = q.hits.get(0);
        require(h.matchCount >= 3 && h.markup.first.equals("warehouse"), "Exact spelling and typos");
        DeskSearch.Options options = new DeskSearch.Options();
        options.wholeWords = true;
        options.caseSensitive = true;
        options.exclude = "草稿";
        exactly(run("warehouse", FUZZY, folder, options), "spell.txt");
        require(run("WAREHOUSE", FUZZY, folder, options).hits.isEmpty(), "Case sensitivity");
        require(run("ware", FUZZY, folder, options).hits.isEmpty(), "Whole-word filter");
        System.out.println("PASS: fuzzy substitutions, transpositions, missing and additional characters");
    }

    private static void smart(File folder) throws Exception {
        DeskSearch.Options options = new DeskSearch.Options();
        options.smart = true;
        options.resultLimit = 12;
        DeskSearch quick = run("bulkletter", PHRASE, folder, options);
        require(quick.hits.size() == 12 && !quick.supplemented && quick.truncated, "Quick limit");
        options.resultLimit = 0;
        require(run("bulkletter", PHRASE, folder, options).hits.size() == 1, "Quick clamp");
        options.resultLimit = DeskSearch.LIMIT;
        DeskSearch broad = run("bulkletter", PHRASE, folder, options);
        require(broad.hits.size() == 86 && !broad.supplemented && broad.checked == 0, "Skip large supplement");
        AtomicInteger callbacks = new AtomicInteger();
        options.quick = partial -> {
            require(callbacks.incrementAndGet() == 1, "Repeated quick callback");
            require(partial.size() == 1 && partial.get(0).name.equals("fast.txt"), "Quick hit");
        };
        DeskSearch initial = run("tlemeter", PHRASE, folder, options);
        require(initial.supplemented && initial.supplements == 48 && initial.checked == 48
                && initial.next != null && initial.note.contains("智能补查"), "First smart batch");
        require(initial.next.retainedBytes() > 0 && initial.next.retainedBytes() < 512L * 1024, "Cursor size");
        Set<String> seen = files(initial);
        options.cursor = initial.next;
        DeskSearch end = run("tlemeter", PHRASE, folder, options);
        for (DeskUI.Hit hit : end.hits) require(seen.add(hit.name), "Overlap between batches");
        require(seen.size() == 87 && end.supplements == 86 && end.next == null, "Smart completion");
        options.cursor = null;
        AtomicBoolean stop = new AtomicBoolean();
        options.quick = partial -> stop.set(true);
        try {
            new DeskSearch(stop::get).run("tlemeter", PHRASE, Collections.emptySet(), names, null, folder, options);
            throw new AssertionError("Cancellation ignored");
        } catch (CancellationException expected) {}
        DeskSearch.Options narrow = new DeskSearch.Options();
        narrow.smart = true;
        narrow.filter = (f, time, size) -> f.getName().equals("row-81.txt");
        narrow.filterKey = "81";
        exactly(run("tlemeter", PHRASE, folder, narrow), "row-81.txt");
        require(run("bulkletter", PHRASE, folder.getParentFile()).hits.size() == 87, "Parent scope");
        for (int mode : new int[]{PHRASE, FRAGMENT, DeskStart.Config.ADVANCED}) {
            require(run("bulkletter", mode, folder).hits.size() == 86, "Subfolder visible");
            require(run("bulkletter", mode, new File(folder, "..")).hits.isEmpty(), "Escaped scope");
        }
        // A slow large library may pause even while still planning candidates.
        // On Continue re-plan using a fresh reader and preserve deduplication.
        List<String> numerous = Collections.nCopies(FragmentSearch.LARGE_LIBRARY, "ignored");
        DeskSearch paused = new DeskSearch(() -> false);
        options.quick = null;
        paused.run("tlemeter", PHRASE, Collections.emptySet(), numerous, value -> {
            if (value == 0) {
                try { Thread.sleep(FragmentSearch.LARGE_SUPPLEMENT_MS + 35L); }
                catch (InterruptedException interrupted) { throw new CancellationException(); }
            }
        }, folder, options);
        require(paused.next != null && paused.next.position.root == null && paused.hits.size() == 1,
                "Large-library soft limit " + paused.note);
        options.cursor = paused.next;
        DeskSearch resumed = new DeskSearch(() -> false);
        resumed.run("tlemeter", PHRASE, Collections.emptySet(), numerous, null, folder, options);
        require(resumed.next == null && files(resumed).size() == 86 && !files(resumed).contains("fast.txt"),
                "Large-library continuation");
        System.out.println("PASS: fast stage, 48-document supplement, resume, limits and cancellation");
    }

    private static void reports(File folder, File revised) throws Exception {
        put(folder.toPath(), revised.getName(), "needlerevision has new content");
        DeskSearch task = run("needlerevision", FRAGMENT, folder);
        require(task.hits.isEmpty() && task.report.total() == 1
                && task.report.details().contains(SearchReport.CHANGED)
                && task.report.details().contains(revised.getPath()), "Revision report " + task.report.details());
        DeskSearch phrase = run("needlerevision", PHRASE, folder);
        require(phrase.hits.isEmpty() && phrase.report.details().contains(SearchReport.CHANGED),
                "A modified document was still a live phrase result");
        SearchReport sample = new SearchReport();
        for (int i = 0; i < 205; i++) sample.add(new File(folder, "file-" + i), SearchReport.TOO_LARGE);
        require(sample.total() == 205 && sample.details().contains("file-199")
                && !sample.details().contains("file-200"), "Report memory bound");
        System.out.println("PASS: bounded reasons and paths for skipped candidates");
    }

    private static DeskUI.Hit hit(File file) {
        return new DeskUI.Hit(file.getPath(), file.lastModified(), (file.length() + 1023) / 1024);
    }

    private static void groups(File folder) throws Exception {
        Path dir = folder.toPath();
        File a = put(dir, "合同.txt", "duplicate-A");
        File b = put(dir, "合同-附件.txt", "duplicate-A");
        File c = put(dir, "合同-副本.txt", "duplicate-B");
        List<DeskUI.Hit> display = new ArrayList<>(Arrays.asList(hit(b), hit(c), hit(a)));
        SearchGroups groups = SearchGroups.inspect(display, () -> false);
        require(groups.groups() == 1 && groups.members(display.get(0)).size() == 2, groups.note());
        require(groups.collapse(display).size() == 2 && display.size() == 3, "No destructive folding");
        SearchRank.sort(display, "合同");
        require(display.get(0).path.equals(a.getPath()) && groups.collapse(display).get(0) == display.get(0),
                "Stable ranking or representative");
        require(a.isFile() && b.isFile() && c.isFile() && a.length() == b.length(), "File was changed");
        FileTime original = Files.getLastModifiedTime(b.toPath());
        put(dir, b.getName(), "duplicate-C");
        Files.setLastModifiedTime(b.toPath(), original);
        require(SearchGroups.inspect(display, () -> false).groups() == 0, "Stale file digest");
        try {
            SearchGroups.inspect(display, () -> true);
            throw new AssertionError("Group cancellation ignored");
        } catch (CancellationException expected) {}
        System.out.println("PASS: ranking, content grouping, re-reading changed copies, cancellation");
    }

    private static void pdf(Path path) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                stream.beginText();
                stream.setFont(PDType1Font.HELVETICA, 10);
                stream.newLineAtOffset(25, 690);
                stream.showText("cachedpreviewmarker");
                stream.endText();
            }
            doc.save(path.toFile());
        }
    }

    private static void cached(File folder) throws Exception {
        for (int i = 0; i < 3; i++) {
            DeskLibrary.cfg.cacheMiB = i == 2 ? 0 : 32;
            FragmentSearch.Result result = FragmentSearch.search("cachedpreviewmarker",
                Collections.emptySet(), 100, () -> false, null, folder);
            require(result.matches.size() == 2 && (i == 0 ? result.cached >= 1 : result.cached == (i == 1 ? 2 : 0)),
                    "Cache stage " + i + " " + result.note + " " + result.report.details());
        }
        DeskLibrary.cfg.cacheMiB = 32;
        System.out.println("PASS: shared PDF text cache and opt-out");
    }

    private static void seedOcr(Path source) throws Exception {
        File page = put(source, "page.pdf", "");
        File split = put(source, "split.pdf", "");
        Path path = DeskLibrary.base.toPath().resolve("ocr.gz");
        try (DataOutputStream out = new DataOutputStream(new java.util.zip.GZIPOutputStream(
                Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)))) {
            out.writeUTF(DeskLibrary.id(page));
            out.writeUTF("封面\f采购合同");
            out.writeUTF(DeskLibrary.id(split));
            out.writeUTF("采购\f合同");
        }
        DeskLibrary.readCache();
        require(DeskLibrary.cache.size() == 2, "Seed OCR");
    }

    private static void verify(boolean ansj) throws Exception {
        Path tmp = Files.createTempDirectory("FolioDesk-search16-").toRealPath();
        System.setProperty("desk.home", Files.createDirectory(tmp.resolve("profile")).toString());
        Path root = Files.createDirectory(tmp.resolve("library"));
        Path source = Files.createDirectory(root.resolve("资料"));
        Path outside = Files.createDirectory(root.resolve("资料外"));
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(root.toFile());
        conf.reserve = 2;
        conf.include = "txt,pdf";
        conf.analyzer = ansj ? 2 : 0;
        conf.cacheMiB = 32;
        conf.indexSpeed = 2;
        conf.ocr = true;
        conf.pages = 3;
        conf.programUpdates = false;
        conf.validate();
        conf.save();

        put(source, "采购合同.txt", "草稿");
        put(source, "body.txt", "采购合同  采购\n合同 银行 律师 重庆法院");
        put(source, "transpose.txt", "采合购同");
        put(source, "short.txt", "采合同");
        put(source, "long.txt", "采购新合同");
        put(source, "substitute.txt", "采办合同");
        put(source, "spell.txt", "warehouse warehosue waarehouse warhouse");
        put(source, "digitA.txt", "20-913");
        put(source, "digitB.txt", "20213");
        put(source, "digitC.txt", "209213");
        put(source, "digitD.txt", "202X913");
        put(source, "fast.txt", "tlemeter");
        put(source, "part-a.txt", "XQ-74B9-JT");
        put(source, "part-b.txt", "XQ_74B9_JT");
        for (int i = 0; i < 86; i++) put(source, "row-" + i + ".txt", "castlemeter bulkletter");
        put(outside, "unrelated.txt", "bulkletter 采购合同 warehouse");
        File revised = put(source, "revision.txt", "needlerevision");
        Path first = source.resolve("copy-a.pdf");
        pdf(first);
        Files.copy(first, source.resolve("copy-b.pdf"));
        DeskLibrary.init();
        DeskLibrary.update();
        File late = put(source, "late-采购合同.txt", "new");
        names.add(late.getPath() + "\t" + late.lastModified() + "\t1");
        seedOcr(source);
        File folder = source.toFile().getCanonicalFile();
        algorithm();
        phonetic(folder);
        approximate(folder);
        smart(folder);
        DeskSearch.Options literal = new DeskSearch.Options();
        literal.smart = true;
        exactly(run("XQ-74B9-JT", PHRASE, folder, literal), "part-a.txt");
        exactly(run("XQ_74B9_JT", PHRASE, folder, literal), "part-b.txt");
        require(SearchQuery.choose("XQ-74B9-JT", PHRASE, new DeskSearch.Options()) == PHRASE
                && SearchQuery.choose("XQ-74B9-JT", PHRASE, literal) == FRAGMENT
                && SearchQuery.choose("查找-合同", PHRASE, literal) == PHRASE, "Identifier and opt-out");
        System.out.println("PASS: identifier punctuation preserved on full smart search");
        cached(folder);
        reports(folder, revised);
        groups(folder);
        if (DeskLibrary.searcher != null) EngineBridge.call(DeskLibrary.searcher, "shutdown");
        System.out.println("PASS: SearchSmoke16 (" + (ansj ? "Ansj" : "Standard") + ")");
    }

    public static void main(String[] args) {
        try {
            verify(args.length > 0 && args[0].equals("ansj"));
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }
}
