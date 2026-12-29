// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.*;
import static java.util.Collections.*;

/** Runs against a fresh synthetic corpus in an isolated JVM per analyzer. See test/acceptance.ps1. */
public final class Acceptance {
    private static final String[] FORMATS = AcceptanceCorpus.FORMATS;
    private static final int GROUPS = AcceptanceCorpus.CASES.length;
    private static final int COPIES = AcceptanceCorpus.COPIES;
    private static final int TOTAL = GROUPS * COPIES * FORMATS.length;
    private static final String TXT = "txt";

    // The oracle is a hand-labeled set of source cases, independent of the search and extraction code.
    private static final class Test {
        final String term;
        final Set<String> expected = new TreeSet<>();
        Test(String term, int... groups) {
            this.term = term;
            for (int group : groups) for (String fmt : FORMATS) add(group, fmt);
        }
        Test(String term, String format) {
            this.term = term;
            for (int group = 0; group < GROUPS; group++) add(group, format);
        }
        void add(int group, String format) {
            for (int copy = 0; copy < COPIES; copy++) expected.add(AcceptanceCorpus.name(group, copy, format));
        }
    }

    private static final Test[] TESTS = {
        new Test("青岚精密机械有限公司", 0), new Test("岚精密机", 0), new Test("陈若溪", 0),
        new Test("银杉项目验收报告", 2, 3), new Test("银杉项目", 2, 3, 4), new Test("提升耐磨", 5),
        new Test("产品批号", 7, 8, 9), new Test("QZ-B011-RED", 7), new Test("011-R", 7),
        new Test("4820", 7, 8), new Test("87482069", 8), new Test("QZ_B011_RED", 9),
        new Test("begrenzungs", 10), new Test("druckbegrenzungsventil", 10),
        new Test("37.625", 12), new Test("37,625", 13), new Test("A17-Blue版", 12),
        new Test("風險管理", 14), new Test("风险管理", 15), new Test("output.alpha.net", 16),
        new Test("采购合同", 18), new Test("零件B区", 19), new Test("25Nm", 20),
        new Test("TALFLAN", 22), new Test("蓝杉档册", 23), new Test("表尾批验", "docx"),
        new Test("次页工时", "pdf"), new Test("二表尺寸", "xlsx"), new Test("末页密封", "pptx"),
        new Test("紫竹冷链")
    };

    private static Path samples;
    private static String analyzer;

    private static void require(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }

    private static void add(Set<String> names, String path) {
        File file = new File(path);
        require(file.toPath().getParent().equals(samples) && DeskLibrary.valid(path),
                "Result outside isolated corpus");
        require(names.add(file.getName()), "Duplicate path " + file.getName());
    }

    private static Set<String> search(String term, boolean fragment) throws Exception {
        Set<String> names = new TreeSet<>();
        if (fragment) {
            FragmentSearch.Result result = FragmentSearch.search(term, emptySet(), 5000, () -> false, null);
            require(!result.truncated && result.skipped == 0, "Incomplete fragment scan for " + term);
            for (FragmentSearch.Match match : result.matches) {
                add(names, match.path);
                require(match.start >= 0 && match.end > match.start && match.end <= match.preview.length(),
                        "Invalid preview range for " + term);
                String actual = match.preview.substring(match.start, match.end).replaceAll("[\\r\\n\\f\\t ]", "");
                require(actual.equalsIgnoreCase(term), "Incorrect highlight for " + term);
            }
        } else {
            String q = "\"" + term.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
            for (Object hit : DeskLibrary.query(q)) add(names, (String)EngineBridge.call(hit, "getPathStr"));
        }
        return names;
    }

    private static double millis(long start) {
        return (System.nanoTime() - start) / 1e6;
    }

    private static double percentile(double[] times, double fraction) {
        double[] sorted = times.clone();
        Arrays.sort(sorted);
        return sorted[(int)Math.ceil(sorted.length * fraction) - 1];
    }

    private static Set<String> collect(String term, String mode) throws Exception {
        boolean expanded = "variants".equals(mode);
        if (!expanded && !"smart".equals(mode)) return search(term, "fragment".equals(mode));
        Set<String> names = new TreeSet<>();
        DeskSearch.Options options = new DeskSearch.Options();
        options.smart = true;
        options.hanVariants = expanded && DeskLibrary.cfg.hanVariants;
        options.idVariants = expanded && DeskLibrary.cfg.idVariants;
        options.autoContinue = DeskLibrary.cfg.autoContinue;
        do {
            DeskSearch task = new DeskSearch(() -> false);
            task.run(term, DeskStart.Config.PHRASE, emptySet(), Collections.emptyList(), null, null, options);
            for (DeskUI.Hit hit : task.hits) add(names, hit.path);
            require(task.report.total() == 0, "Unexpected skipped candidates for " + term);
            options.cursor = task.next;
        } while (options.cursor != null);
        return names;
    }

    private static int benchmark(String mode, int repeats, PrintWriter report) throws Exception {
        List<Set<String>> first = new ArrayList<>();
        for (Test test : TESTS) first.add(collect(test.term, mode)); // warm once per query
        double[] times = new double[repeats * TESTS.length];
        int correct = 0, missing = 0, extra = 0, expected = 0;
        for (int rep = 0; rep < repeats; rep++) {
            for (int i = 0; i < TESTS.length; i++) {
                Test test = TESTS[i];
                long start = System.nanoTime();
                Set<String> actual = collect(test.term, mode);
                times[rep * TESTS.length + i] = millis(start);
                require(actual.equals(first.get(i)), "Unstable " + mode + " results for " + test.term);
            }
        }
        for (int i = 0; i < TESTS.length; i++) {
            Test test = TESTS[i];
            Set<String> actual = first.get(i);
            // The literal oracle intentionally distinguishes the two scripts.
            // With cross-script matching on, both spellings must find exactly
            // the two manually labelled groups. Keep the literal test as well.
            Set<String> oracle = test.expected;
            if ("variants".equals(mode) && ("風險管理".equals(test.term) || "风险管理".equals(test.term)))
                oracle = new Test(test.term, 14, 15).expected;
            Set<String> missed = new TreeSet<>(oracle);
            missed.removeAll(actual);
            Set<String> unexpected = new TreeSet<>(actual);
            unexpected.removeAll(oracle);
            expected += oracle.size();
            missing += missed.size();
            extra += unexpected.size();
            if (oracle.equals(actual)) correct++;
            double[] perTerm = new double[repeats];
            for (int rep = 0; rep < repeats; rep++) perTerm[rep] = times[rep * TESTS.length + i];
            report.printf(Locale.ROOT, "%s\t%s\t%s\t%d\t%d\t%d\t%d\t%.3f\t%.3f\t%s\t%s%n",
                    analyzer, mode, test.term, oracle.size(), actual.size(), missed.size(), unexpected.size(),
                    percentile(perTerm, .5), percentile(perTerm, .95), String.join(",", missed), String.join(",", unexpected));
        }
        report.flush();
        System.out.printf(Locale.ROOT, "RESULT %s %s exact=%d/%d expectedPairs=%d missing=%d extra=%d hotSearches=%d p50Ms=%.3f p95Ms=%.3f%n",
                analyzer, mode, correct, TESTS.length, expected, missing, extra, times.length,
                percentile(times, .5), percentile(times, .95));
        if ("smart".equals(mode)) require(missing == 0 && extra == 0, "Smart match differs from the literal corpus");
        if ("variants".equals(mode)) require(missing == 0 && extra == 0, "Cross-script oracle mismatch");
        return correct;
    }

    private static String file(int group) {
        return AcceptanceCorpus.name(group, 0, TXT);
    }

    private static double verifyChanges() throws Exception {
        Path edited = samples.resolve(file(0));
        Path ignored = Files.createDirectory(samples.resolve("ignore"));
        Files.write(edited, "新版内容 revisedentry".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(edited, FileTime.fromMillis(System.currentTimeMillis() + 3000));
        Files.move(samples.resolve(file(1)), samples.resolve("renamed.txt"));
        Files.move(samples.resolve(file(2)), samples.resolveSibling("removed.txt"));
        Files.move(samples.resolve(file(3)), ignored.resolve(file(3)));
        Files.write(samples.resolve("inserted.txt"), "新增记录 insertedentry".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE_NEW);
        long start = System.nanoTime();
        DeskLibrary.update();
        double incremental = millis(start);
        require(DeskLibrary.count() == TOTAL - 1, "Incremental count mismatch");
        for (boolean fragment : new boolean[]{false, true}) {
            String mode = fragment ? "fragment" : "phrase";
            require(search("revisedentry", fragment).equals(singleton(file(0))), mode + ": new body missing");
            require(!search("青岚精密机械有限公司", fragment).contains(file(0)), mode + ": stale body retained");
            require(search("insertedentry", fragment).equals(singleton("inserted.txt")), mode + ": new file missing");
            Set<String> names = search("陈若熙", fragment);
            require(names.contains("renamed.txt") && !names.contains(file(1)), mode + ": rename failed");
            names = search("银杉项目", fragment);
            require(!names.contains(file(2)) && !names.contains(file(3)), mode + ": stale or excluded file remained");
        }
        return incremental;
    }

    private static final class Monitor implements Runnable {
        long heapBytes, indexBytes, tempBytes;
        @Override public synchronized void run() {
            Runtime rt = Runtime.getRuntime();
            heapBytes = Math.max(heapBytes, rt.totalMemory() - rt.freeMemory());
            indexBytes = Math.max(indexBytes, DeskLibrary.bytes(DeskLibrary.dir));
            tempBytes = Math.max(tempBytes, DeskLibrary.bytes(DeskLibrary.temp)
                    + DeskLibrary.bytes(new File("java-temp")));
        }
    }

    private static void run(int choice, int repeats) throws Exception {
        analyzer = choice == 0 ? "standard" : "ansj";
        Path work = Paths.get("").toRealPath();
        require(work.resolve("java-temp").equals(Paths.get(System.getProperty("java.io.tmpdir")).toRealPath()),
                "Run via test/acceptance.ps1 to isolate the Java temp directory");
        samples = Files.createDirectory(work.resolve("samples"));
        Path source = work.getParent().resolve("corpus");
        for (int group = 0; group < GROUPS; group++) {
            for (int copy = 0; copy < COPIES; copy++) for (String fmt : FORMATS) {
                String name = AcceptanceCorpus.name(group, copy, fmt);
                Path file = source.resolve(name);
                require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "Missing synthetic sample");
                Files.copy(file, samples.resolve(name));
            }
        }
        System.setProperty("desk.home", Files.createDirectory(work.resolve("profile")).toString());
        DeskStart.Config conf = DeskStart.Config.load();
        require(conf.dirs.isEmpty(), "Test must use a fresh profile");
        conf.dirs.add(samples.toFile());
        conf.analyzer = choice;
        conf.reserve = 2;
        conf.limit = 256;
        conf.include = String.join(",", FORMATS);
        conf.exclude = "ignore,*.tmp.txt";
        conf.validate();
        conf.save();

        long start = System.nanoTime();
        DeskLibrary.init();
        double initMs = millis(start);
        Monitor monitor = new Monitor();
        ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleWithFixedDelay(monitor, 0, 100, TimeUnit.MILLISECONDS);
        try (PrintWriter report = new PrintWriter(Files.newBufferedWriter(work.resolve("queries.tsv"),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW))) {
            report.println("analyzer\tmode\tterm\texpected\tactual\tmissing\textra\tmedianMs\tp95Ms\tmissedFiles\textraFiles");
            start = System.nanoTime();
            DeskLibrary.update();
            double indexMs = millis(start);
            monitor.run();
            long size = DeskLibrary.bytes(DeskLibrary.dir);
            int indexed = DeskLibrary.count();
            int parsed = DeskLibrary.allPaths().size();
            System.out.printf(Locale.ROOT, "INDEX %s docs=%d parsed=%d initMs=%.1f buildMs=%.1f indexBytes=%d%n",
                    analyzer, indexed, parsed, initMs, indexMs, size);
            require(indexed == TOTAL && parsed == TOTAL, "Unindexed or unparsed sample");
            int phrases = benchmark("phrase", repeats, report);
            int fragments = benchmark("fragment", repeats, report);
            benchmark("smart", repeats, report);
            benchmark("variants", repeats, report);
            require(!report.checkError(), "Query report could not be written");
            double incremental = verifyChanges();
            monitor.run();
            System.out.printf(Locale.ROOT, "UPDATE %s incrementalMs=%.1f sampledMaxHeapBytes=%d sampledMaxIndexBytes=%d sampledMaxTempBytes=%d%n",
                    analyzer, incremental, monitor.heapBytes, monitor.indexBytes, monitor.tempBytes);
            // A phrase is a sequence of tokens. A literal substring has a different oracle.
            // Keep the 1.0.1 phrase baseline as a floor, not as the target for literal matching.
            require(phrases >= (choice == 0 ? 25 : 24), "Phrase regression. See queries.tsv.");
            require(fragments == TESTS.length, "Fragment mismatch. See queries.tsv.");
        } finally {
            sampler.shutdownNow();
            if (DeskLibrary.searcher != null) EngineBridge.call(DeskLibrary.searcher, "shutdown");
        }
    }

    public static void main(String[] args) {
        try {
            int choice = Integer.parseInt(args[0]), repeats = Integer.parseInt(args[1]);
            require((choice == 0 || choice == 2) && repeats > 0 && repeats <= 20, "Invalid arguments");
            run(choice, repeats);
            System.exit(0);
        } catch (Throwable ex) {
            ex.printStackTrace();
            System.exit(1);
        }
    }
}
