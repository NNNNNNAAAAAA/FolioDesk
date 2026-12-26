// SPDX-License-Identifier: EPL-1.0

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** Isolated synthetic documents. Never load a normal profile or run a system OCR engine. */
public final class SearchSmoke {
    private static final String BATCH = "BatchProbe4820";
    private static final int PHRASE = DeskStart.Config.PHRASE, ADVANCED = DeskStart.Config.ADVANCED;
    private static final int FRAGMENT = DeskStart.Config.FRAGMENT, AUTO = DeskStart.Config.AUTO;
    private static final int REGEX = DeskStart.Config.REGEX, TERMS = DeskStart.Config.TERMS;

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static File put(Path root, String name, String content) throws Exception {
        Path path = root.resolve(name);
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        return path.toFile().getCanonicalFile();
    }

    private static DeskSearch run(String text, int mode, File scope, DeskSearch.Options options) throws Exception {
        DeskSearch task = new DeskSearch(() -> false);
        int[] previous = {-1};
        task.run(text, mode, Collections.emptySet(), Collections.emptyList(), n -> {
            check(n > previous[0] && n <= 100, "Progress");
            previous[0] = n;
        }, scope, options);
        check(previous[0] == 100 || task.effectiveMode == PHRASE || task.effectiveMode == ADVANCED, "Completion");
        return task;
    }

    private static DeskSearch query(String text, int mode, File root) throws Exception {
        return run(text, mode, root, new DeskSearch.Options());
    }

    private static DeskUI.Hit only(DeskSearch result, File file, String reason) {
        check(result.hits.size() == 1 && file.equals(new File(result.hits.get(0).path)), reason);
        return result.hits.get(0);
    }

    private interface Checked { void run() throws Exception; }

    private static void reject(Checked query, String reason) throws Exception {
        try {
            query.run();
            throw new AssertionError(reason);
        } catch (IllegalArgumentException expected) {
            check(!expected.getMessage().isEmpty(), "Missing error explanation");
        }
    }

    private static void pages(File second, File target, Set<File> expected) throws Exception {
        DeskSearch.Options options = new DeskSearch.Options();
        DeskSearch first = run(BATCH, FRAGMENT, null, options);
        Set<File> found = new HashSet<>();
        DeskSearch task = first;
        int batches = 0;
        while (true) {
            check(++batches <= 3 && task.checked <= FragmentSearch.MAX_CHECKS, "Batch bound");
            for (DeskUI.Hit h : task.hits) check(found.add(new File(h.path)), "Repeated path");
            check(task.totalChecked == found.size(), "Cumulative count");
            if (task.next == null) break;
            check(task.checked == 192 && task.truncated && task.note.length() > 0, "Continuation state");
            options.cursor = task.next;
            task = run(BATCH, FRAGMENT, null, options);
        }
        check(batches == 3 && found.equals(expected) && !task.truncated, "Skipped candidate on resume");

        options.cursor = first.next;
        reject(() -> run("changed", FRAGMENT, null, options), "Cursor reused with another term");
        reject(() -> run(BATCH, FRAGMENT, second, options), "Cursor reused in another scope");
        options.filterKey = "other";
        reject(() -> run(BATCH, FRAGMENT, null, options), "Cursor reused with another filter");
        DeskSearch.Options filtered = new DeskSearch.Options();
        filtered.filter = (f, time, size) -> {
            check(time == f.lastModified() && size == f.length(), "Real mtime / byte count");
            return f.equals(target);
        };
        DeskSearch narrow = run(BATCH, FRAGMENT, null, filtered);
        only(narrow, target, "Prefilter across roots");
        check(narrow.checked == 1 && narrow.next == null, "Filter charged to batch");
        check(query(BATCH, FRAGMENT, second).checked == 180, "Scope charged to batch");

        // Simulate a near-limit continuation using the same real index and cursor.
        DeskSearch.Cursor c = first.next;
        DeskSearch.Options last = new DeskSearch.Options();
        last.cursor = new DeskSearch.Cursor(c.position, c.seen, c.request, DeskSearch.TOTAL_CHECKS - 1, 0, c.batches);
        DeskSearch cap = run(BATCH, FRAGMENT, null, last);
        check(cap.checked == 1 && cap.totalChecked == DeskSearch.TOTAL_CHECKS && cap.next == null
                && cap.truncated && cap.note.contains("3072"), "Global check bound");
        last.cursor = new DeskSearch.Cursor(c.position, c.seen, c.request, c.checked, 0, DeskSearch.BATCHES - 1);
        cap = run(BATCH, FRAGMENT, null, last);
        check(cap.next == null && cap.truncated && cap.note.contains("32"), "Global batch bound");
    }

    private static void crossRoot(Set<File> files) throws Exception {
        for (int mode : new int[]{REGEX, TERMS}) {
            String term = mode == REGEX ? "BatchProbe\\d{4}" : "BatchProbe4820 other";
            DeskSearch.Options constrained = new DeskSearch.Options();
            constrained.exclude = "不应出现";
            constrained.filterKey = "row-filter";
            constrained.filter = (f, time, size) -> f.getName().startsWith("row-")
                && !f.getName().endsWith("0.txt") && size > 1;
            Set<File> expected = new HashSet<>(files);
            expected.removeIf(f -> f.getName().endsWith("0.txt") || f.getName().endsWith("7.txt"));
            int batches = 0;
            do {
                DeskSearch task = run(term, mode, null, constrained);
                check(task.totalSkipped == 0 && ++batches <= 2, "Unexpected skipped candidates");
                for (DeskUI.Hit h : task.hits)
                    check(expected.remove(new File(h.path)), "Repeated path or bad exclusion");
                constrained.cursor = task.next;
            } while (constrained.cursor != null);
            check(batches == 2 && expected.isEmpty(), "AND/regex cross-root continuation");
        }
    }

    private static void matching(File root, File one, File two) throws Exception {
        check(query("热力测量", AUTO, root).effectiveMode == PHRASE, "Han auto routing");
        check(query("4820", AUTO, root).effectiveMode == FRAGMENT, "Numeric auto routing");
        check(query("热力测量", ADVANCED, root).effectiveMode == ADVANCED, "Advanced route");
        DeskSearch.Options sensitive = new DeskSearch.Options();
        sensitive.caseSensitive = true;
        only(run("Ab-4820", PHRASE, root, sensitive), one, "Sensitive phrase -> fragment");
        String expression = "[A-Z]{2}-\\d{4}";
        DeskSearch ordinary = query(expression, REGEX, root);
        check(ordinary.hits.size() == 2, "Unanchored regex");
        DeskUI.Hit h = only(run("Ab-\\d{4}", REGEX, root, sensitive), one, "Case-aware anchored regex");
        check(h.matchCount == 2 && h.countComplete && h.matchTerm.equals("Ab-4820"), "Counting and offsets");
        check(h.markup.positions.size() == 2 && h.markup.positions.get(0) < h.markup.positions.get(1),
                "Original positions");
        PreviewText p = PreviewText.read(h, expression, REGEX);
        check(p.ranges.size() == 2 && p.text.substring(p.ranges.get(0)[0], p.ranges.get(0)[1]).equals("Ab-4820"),
                "Highlight the actual text");
        only(query("热力\\s*测量.*中文", REGEX, root), one, "Chinese regex");
        only(query("热力测量，\"two words\" -排除", TERMS, root), one, "AND and phrase exclusion");
        only(query("文件名标签 本文独有", TERMS, root), one, "AND across metadata and body");
        only(query("文件名标签 -本文独有", TERMS, root), two, "Exclusion vetoes filename");
        only(query("文件名标签 -排除", TERMS, root), one, "Shared filename with exclusion");
        DeskSearch.Options negative = new DeskSearch.Options();
        negative.exclude = "另一份;排除";
        DeskSearch converted = run("热力测量", PHRASE, root, negative);
        check(converted.effectiveMode == FRAGMENT, "Phrase exclusions must be verified");
        only(converted, one, "Explicit exclusions");
        DeskSearch.Options whole = new DeskSearch.Options();
        whole.wholeWords = true;
        only(run("blue", PHRASE, root, whole), two, "Word boundaries");
        check(run("热力", TERMS, root, whole).hits.size() == 2, "Han does not require whitespace");
        reject(() -> query("\"open", TERMS, root), "Open quote");
        reject(() -> query("-only", TERMS, root), "No positive terms");
        reject(() -> query("[", REGEX, root), "Bad syntax");
        reject(() -> query("(a+)+$", REGEX, root), "Nested repeats");
        reject(() -> query("(a|aa)+$", REGEX, root), "Ambiguous repeats");
        reject(() -> query("a{999999999}", REGEX, root), "Oversized repeat");
        reject(() -> query("(?:\\b|\\B)*", REGEX, root), "Repeating zero-width alternatives");
        String longText = String.join("", Collections.nCopies(30000, "a"));
        SearchQuery guarded = new SearchQuery("a+a+z", REGEX, new DeskSearch.Options());
        reject(() -> guarded.evaluate(one, longText, null, false, () -> {}), "Backtracking budget");
        AtomicInteger checks = new AtomicInteger();
        try {
            guarded.evaluate(one, longText, null, false, () -> {
                if (checks.incrementAndGet() > 2) throw new CancellationException();
            });
            throw new AssertionError("Regex cancellation");
        } catch (CancellationException expected) {}
        String paged = "前页甲\f乙末页";
        check(new SearchQuery("甲.*乙", REGEX, new DeskSearch.Options())
                .evaluate(one, paged, null, false, () -> {}) == null, "Regex crossed pages");
        check(new SearchQuery("甲乙", FRAGMENT, new DeskSearch.Options())
                .evaluate(one, paged, null, false, () -> {}) == null, "Literal crossed pages");
        SearchMatch after = new SearchQuery("^乙", REGEX, new DeskSearch.Options())
                .evaluate(one, paged, null, false, () -> {});
        check(after != null && after.positions.get(0) == 4 && after.ranges.get(0)[0] == 4, "Page offsets");
        check(new SearchQuery("甲乙", FRAGMENT, new DeskSearch.Options())
                .evaluate(one, "甲", "乙", false, () -> {}) == null, "Joined distinct text sources");
        SearchMatch large = new SearchQuery("a", FRAGMENT, new DeskSearch.Options()).evaluate(one, longText, null, false, () -> {});
        check(large.count == 10000 && !large.complete && large.ranges.size() <= 250 && large.text.length() < 2410,
                "Bounded counts and context");
        String distant = "三色" + longText + "😀三色" + longText + "三色";
        SearchMatch windows = new SearchQuery("三色", FRAGMENT, new DeskSearch.Options())
            .evaluate(one, distant, null, false, () -> {});
        check(windows.ranges.size() == 3 && windows.text.length() <= 2400
                && windows.positions.get(2) == distant.lastIndexOf("三色"), "Distant highlights");
        for (int[] range : windows.ranges)
            check(windows.text.substring(range[0], range[1]).equals("三色"), "Incorrect excerpt offsets");
    }

    private static void ocr(Path root) throws Exception {
        File image = put(root, "image.png", "");
        DeskLibrary.cfg.ocr = true;
        DeskLibrary.cfg.include = "txt,png";
        DeskLibrary.cfg.patterns();
        DeskLibrary.cache = Collections.singletonMap(DeskLibrary.id(image), "上半心\f肌扫描 试验图像");
        File folder = root.toFile().getCanonicalFile();
        for (int mode : new int[]{PHRASE, FRAGMENT, REGEX, TERMS}) {
            check(query("心肌", mode, folder).hits.isEmpty(), "Joined OCR pages");
            DeskUI.Hit h = only(query("试验图像", mode, folder), image, "OCR match");
            check(h.ocrMatch && !h.countComplete, "OCR count precision");
        }
        check(query("试验图像 -上半心", TERMS, folder).hits.isEmpty(), "OCR exclusion across pages");
        only(query("上半心 试验图像", TERMS, folder), image, "Distributed OCR terms");
        check(query("上半心肌扫描", FRAGMENT, folder).hits.isEmpty(), "No joined OCR words");
        check(query("上半心.*肌扫描", REGEX, folder).hits.isEmpty(), "No joined OCR regex");
        check(query("肌扫描.*image", REGEX, folder).hits.isEmpty(), "OCR and name are separate");
        Map<File, Object> active = new LinkedHashMap<>(DeskLibrary.active);
        DeskLibrary.active.clear();
        try {
            only(query("试验图像", FRAGMENT, null), image, "OCR without index");
            only(query("上半心 试验图像", TERMS, null), image, "OCR terms without index");
            only(query("试验图像", REGEX, folder), image, "Scoped regex without index");
            DeskSearch pureName = new DeskSearch(() -> false);
            pureName.run("image", FRAGMENT, Collections.emptySet(),
                Collections.singletonList(image.getPath() + "\t1\t1"), null, folder);
            only(pureName, image, "Supplemental path without an active index");
        } finally {
            DeskLibrary.active.putAll(active);
        }
        DeskLibrary.cache = Collections.emptyMap();
        DeskLibrary.cfg.ocr = false;
        DeskLibrary.cfg.include = "txt";
        DeskLibrary.cfg.patterns();
    }

    private static void verify() throws Exception {
        Path tmp = Files.createTempDirectory("FolioDesk-search-");
        System.setProperty("desk.home", Files.createDirectory(tmp.resolve("profile")).toString());
        Path a = Files.createDirectory(tmp.resolve("first"));
        Path b = Files.createDirectory(tmp.resolve("second"));
        Path c = Files.createDirectory(tmp.resolve("third"));
        DeskStart.Config conf = DeskStart.Config.load();
        conf.dirs = Arrays.asList(a.toFile(), b.toFile(), c.toFile());
        conf.reserve = 2;
        conf.include = "txt";
        conf.validate();
        conf.save();

        Set<File> expected = new HashSet<>();
        File target = null;
        for (int i = 0; i < 410; i++) {
            target = put(i < 230 ? a : b, "row-" + i + ".txt",
                BATCH + " other" + (i % 10 == 7 ? " 不应出现" : ""));
            expected.add(target);
        }
        File one = put(c, "文件名标签-a.txt", "热力测量 中文 Ab-4820 Ab-4820 本文独有 two words bluebird");
        File two = put(c, "文件名标签-b.txt", "热力测量 另一份 AB-4820 排除 two words blue");
        DeskLibrary.init();
        DeskLibrary.update();
        for (int mode : new int[]{PHRASE, ADVANCED}) {
            DeskSearch within = query(BATCH, mode, b.toFile().getCanonicalFile());
            check(within.hits.size() == 180, "Directory applied to indexed hits");
            for (DeskUI.Hit item : within.hits)
                check(new File(item.path).getParentFile().equals(b.toFile()), "Wrong indexed root");
        }
        pages(b.toFile().getCanonicalFile(), target, expected);
        crossRoot(expected);
        matching(c.toFile().getCanonicalFile(), one, two);
        ocr(c);
        AtomicInteger polls = new AtomicInteger();
        try {
            new DeskSearch(() -> polls.incrementAndGet() > 10).run(".*", REGEX, Collections.emptySet(),
                Collections.emptyList(), null);
            throw new AssertionError("Cancelled search completed");
        } catch (CancellationException expectedCancel) {}

        DeskSearch.Options old = new DeskSearch.Options();
        old.cursor = query(BATCH, FRAGMENT, null).next;
        put(a, "another.txt", BATCH);
        DeskLibrary.update();
        reject(() -> run(BATCH, FRAGMENT, null, old), "Index replacement invalidates cursor");
        if (DeskLibrary.searcher != null) EngineBridge.call(DeskLibrary.searcher, "shutdown");
        System.out.println("PASS: verified batches, prefilter, cursor limits, regex guards, terms, OCR and highlights");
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
