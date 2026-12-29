// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.util.*;
import java.util.zip.*;
import java.nio.file.*;
import java.lang.reflect.Proxy;
import java.nio.file.attribute.BasicFileAttributes;

/** DocFetcher adapter and bounded on-device OCR. Call indexing from the worker thread. */
public class DeskLibrary extends DeskStart {
    static final String M = "net.sourceforge.docfetcher.model.";
    static volatile Config cfg;
    static File base;
    static File dir;
    static File temp;
    static Object reg;
    static Object index;
    static Object cancel;
    static Object searcher;
    static final Map<File, Object> active = new LinkedHashMap<>();
    static volatile boolean stop;
    static volatile boolean space;
    static volatile String stage = "";

    static volatile int rootsDone;
    static volatile int indexedFiles;
    static volatile int indexWarnings;
    static volatile int loadWarnings;
    static volatile IndexDelta appliedDelta;

    static String reuseOcr(File file) throws IOException {
        return IndexDuplicates.reuse(file);
    }

    // An installed portable profile may deliberately share its indexes directory via a
    // junction. Count that one subtree, but don't descend into arbitrary reparse points.
    static long bytes(File file) {
        try {
            return storageBytes(file);
        } catch (IOException ignored) {
            return 0;
        }
    }

    static long storageBytes(File folder) throws IOException {
        return storageBytes(folder.toPath(), cfg == null ? null : cfg.store.toPath());
    }

    private static long storageBytes(Path root, Path store) throws IOException {
        final long[] result = {0};
        if (Files.notExists(root)) return 0;
        final Path standard = store == null ? null : store.resolve("indexes");
        final Path alternative = store == null ? null : store.resolve("Ansj").resolve("indexes");
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            private boolean shared(Path p) {
                return p.equals(standard) || p.equals(alternative);
            }
            @Override public FileVisitResult preVisitDirectory(Path p, BasicFileAttributes a) {
                if ((a.isOther() || a.isSymbolicLink()) && !shared(p)) return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p, BasicFileAttributes a) throws IOException {
                if (a.isRegularFile()) result[0] += a.size();
                else if (shared(p) && Files.isDirectory(p))
                    result[0] += storageBytes(p.toRealPath(), null);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path p, IOException e) throws IOException {
                // Lucene routinely unlinks old segments during a merge.
                if (e instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                throw e;
            }
        });
        return result[0];
    }

    static void init() throws Exception {
        cfg = Config.load();
        active.clear();
        appliedDelta = null;
        IndexDuplicates.clear();
        searcher = null;
        stop = space = false;
        base = cfg.box();
        dir = new File(base, "indexes");
        temp = new File(base, "temp");
        if (!cfg.store.equals(home)) {
            File marker = new File(cfg.store, ".desk");
            if (cfg.store.exists() && !marker.isFile()) {
                String[] children = cfg.store.list();
                if (children == null || children.length > 0) throw new IOException("存储位置不可用或已被使用");
            }
            Files.createDirectories(cfg.store.toPath());
            marker.createNewFile();
        }
        Files.createDirectories(dir.toPath());
        Files.createDirectories(temp.toPath());
        IndexJournal.reset();
        call(cls("net.sourceforge.docfetcher.util.AppUtil$Const"), "autoInit");
        call(constant("net.sourceforge.docfetcher.enums.SettingsConf$Int", "LuceneAnalyzer"), "set", cfg.analyzer);
        call(cls(M + "IndexRegistry"), "resetAnalyzer");
        OfficeRecovery.configure();
        Class<?> c = cls(M + "Cancelable");
        cancel = Proxy.newProxyInstance(c.getClassLoader(), new Class[]{c}, (p,m,a) -> {
            if ("isCanceled".equals(m.getName())) {
                if (!stop) IndexThrottle.poll();
                return stop;
            }
            if ("hashCode".equals(m.getName())) return System.identityHashCode(p);
            if ("equals".equals(m.getName())) return p == a[0];
            return "WorkSearch";
        });
        // Portable trees serialize relative paths that may contain ".." or a legacy
        // profile alias. DocFetcher's delayed registry refresh compares File objects
        // literally. Resolve every live index under the same absolute registry path,
        // or a refresh between two folders can silently drop the first one.
        File registryDir = dir.getCanonicalFile();
        Class<?> registryType = cls(M + "IndexRegistry");
        registryType.getField("indexPathOverride").set(null, registryDir);
        reg = registryType.getConstructor(File.class, int.class, int.class).newInstance(registryDir, 20, 1);
        Object problems = call(reg, "load", cancel);
        loadWarnings = 0;
        for (String part : new String[]{"getObsoleteFiles", "getCorruptedIndexes", "getOverflowIndexes"})
            loadWarnings += ((List<?>)call(problems, part)).size();
        // A surviving tree can still point at an unreadable Lucene commit. Never
        // feed that tree to an empty writer: unchanged files would be skipped forever.
        // The false flag detaches from the in-memory registry WITHOUT deleting files.
        List<Object> damaged = new ArrayList<>();
        for (Object problem : (List<?>)call(problems, "getCorruptedIndexes"))
            damaged.add(problem.getClass().getField("index").get(problem));
        if (!damaged.isEmpty()) call(reg, "removeIndexes", damaged, false);
        for (Object item : (List<?>)call(reg, "getIndexes")) {
            File f = (File)call(item, "getCanonicalRootFile");
            boolean on = cfg.dirs.contains(f);
            Object previous = active.get(f);
            if (on && previous != null) {
                loadWarnings++;
                if ((Long)call(item, "getCreated") <= (Long)call(previous, "getCreated")) on = false;
                else call(previous, "setChecked", false);
            }
            call(item, "setChecked", on);
            if (on) active.put(f, item);
        }
        readCache();
    }

    static Object rule(String pattern, String mode, String target) throws Exception {
        String p = M + "index.PatternAction";
        Class<?> t = cls(p + "$MatchTarget");
        Class<?> a = cls(p + "$MatchAction");
        return cls(p).getConstructor(String.class, t, a).newInstance(pattern, t.getField(target).get(null), a.getField(mode).get(null));
    }

    static void guard() {
        try {
            long reserved = cfg.reserve * 1024L * MB;
            // A custom index directory and Java's private temp directory can occupy
            // different drives. Check both, and include both in the storage budget.
            long size = storageBytes(cfg.store);
            if (!cfg.store.equals(home)) size += storageBytes(new File(home, "temp"));
            if (size < cfg.limit * MB && base.getUsableSpace() > reserved &&
                    dir.getUsableSpace() > reserved && temp.getUsableSpace() > reserved &&
                    home.getUsableSpace() > reserved) return;
        } catch (IOException | SecurityException ignored) {
            // An unreadable budget is not permission to keep growing the index.
        }
        stop = space = true;
    }

    static void check() throws IOException {
        if (stop) throw new IOException(space ? "空间不足或无法核对剩余空间，已停止更新" : "已停止更新");
    }

    private static final class SpaceMonitor extends TimerTask implements AutoCloseable {
        private final Timer timer = new Timer("FolioDesk storage guard", true);
        private boolean closed;
        SpaceMonitor() { timer.schedule(this, 1000, 2000); }
        @Override public synchronized void run() {
            if (closed || stop) return;
            try { guard(); } catch (OutOfMemoryError ex) { stop = true; }
        }
        @Override public synchronized void close() {
            closed = true;
            timer.cancel();
        }
    }

    static void validateRoot(File root) throws IOException {
        Path path = root.toPath();
        if (!path.isAbsolute() || path.getParent() == null || root.toString().startsWith("\\\\")
                || !Files.isDirectory(path) || !Files.isReadable(path) || !path.equals(path.toRealPath()))
            throw new IOException("目录不可用或已改为链接  " + root);
        for (File location : new File[]{home, cfg.store, dir}) {
            Path data = location.toPath().toRealPath();
            if (path.startsWith(data) || data.startsWith(path)) throw new IOException("资料目录与索引存储位置不能重叠。");
        }
    }

    static File metadata(Object item) throws Exception {
        File folder = (File)call(call(item, "getIndexDirPath"), "getCanonicalFile");
        if (!Files.isSameFile(folder.getParentFile().toPath(), dir.toPath()))
            throw new IOException("原索引已不在设置的存储位置，请检查路径。");
        if (folder.exists()) {
            BasicFileAttributes attrs = Files.readAttributes(folder.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isOther() || attrs.isSymbolicLink())
                throw new IOException("索引子目录已变更，请检查路径。");
        }
        File tree = new File(folder, "tree-index.ser");
        if ((tree.exists() && (!tree.isFile() || !tree.canWrite())) || Files.isSymbolicLink(tree.toPath())
                || Files.isSymbolicLink(new File(folder, "tree-index.ser.temp").toPath()))
            throw new IOException("索引目录不可写，请检查路径和权限。");
        return tree;
    }

    static void saveTree(Object item, File tree) throws Exception {
        // Upstream may swallow an I/O failure and return. A successful save
        // replaces the metadata file with a newly created sibling.
        Object before = tree.exists() ? Files.readAttributes(tree.toPath(), BasicFileAttributes.class).fileKey() : null;
        call(reg, "save", item);
        if (!tree.isFile() || tree.length() == 0 || new File(tree.getPath() + ".temp").exists() ||
                (before != null && before.equals(Files.readAttributes(tree.toPath(), BasicFileAttributes.class).fileKey())))
            throw new IOException("索引目录信息未能保存，请检查可用空间。");
    }

    private static void updateRoot(File root, boolean repair) throws Exception {
        validateRoot(root);
        IndexReuse.reset();
        Object previous = active.get(root);
        index = repair ? null : previous;
        boolean fresh = index == null;
        if (fresh) index = cls(M + "index.file.FileIndex").getConstructor(File.class, File.class).newInstance(dir.getCanonicalFile(), root);
        File tree = metadata(index);
        if (fresh && tree.getParentFile().exists())
            throw new IOException("新索引目录已存在，为保护原索引已停止更新。");
        if (!fresh) IndexDelta.recover(root, index, tree);
        Object x = call(index, "getConfig");
        call(x, "setWatchFolders", false);
        call(x, "setTempDir", temp.getCanonicalFile());
        call(x, "setStoreRelativePaths", false);
        call(x, "setIndexFilenames", true);
        call(x, "setHtmlPairing", false);
        call(x, "setDetectExecutableArchives", false);
        call(x, "setSkipTarArchives", true);
        call(x, "setZipExtensions", Collections.emptyList());
        List<Object> rules = new ArrayList<>((Collection<?>)call(cls(M + "index.IndexingConfig").getDeclaredConstructor().newInstance(), "getPatternActions"));
        rules.add(0, rule("(?i).*\\.xls", "DETECT_MIME", "FILENAME"));
        // RAR and 7z stay excluded even when archive search is on. The
        // bounded FormatSupport pass adds only the physical archive UID.
        rules.add(0, rule(FormatSupport.archiveExclusion(), "EXCLUDE", "FILENAME"));
        rules.add(0, rule(Config.OFFICE_OWNER, "EXCLUDE", "FILENAME"));
        if (cfg.allow != null) rules.add(0, rule("(?iu)(?!" + cfg.allow.pattern() + "$).*", "EXCLUDE", "FILENAME"));
        if (cfg.deny != null) rules.add(0, rule("(?iu).*" + cfg.deny.pattern() + ".*", "EXCLUDE", "PATH"));
        call(x, "setPatternActions", rules);
        check();
        Object result = call(index, "update", constant(M + "index.IndexingReporter", "nullReporter"), cancel);
        if (!result.toString().startsWith("SUCCESS")) {
            check();
            throw new IOException("索引更新未完成  " + root);
        }
        if (fresh && "SUCCESS_UNCHANGED".equals(result.toString())) {
            // Canceled between check() and TreeIndex.update(), before a writer opened.
            check();
            throw new IOException("未创建新索引  " + root);
        }
        // Never switch from an existing tree to an incomplete repair.
        if (repair && previous != null) {
            check();
            IndexMaintenance.verify(index, () -> stop);
            check();
        }
        // DocFetcher can commit a partial directory on cancellation. Save its matching
        // tree as well, so the next refresh resumes without duplicating those documents.
        // Hold the registry's reentrant lock through both calls: until the tree is
        // saved, the directory watcher would otherwise consider a new index removed.
        java.util.concurrent.locks.Lock lock = (java.util.concurrent.locks.Lock)call(reg, "getWriteLock");
        lock.lock();
        try {
            call(index, "setChecked", true);
            if (fresh) call(reg, "addIndex", index);
            try {
                saveTree(index, tree);
            } catch (Exception e) {
                if (fresh) call(reg, "removeIndexes", Collections.singletonList(index), false);
                throw e;
            }
            if (fresh) {
                active.put(root, index);
                if (previous != null) {
                    call(previous, "setChecked", false);
                    call(reg, "removeIndexes", Collections.singletonList(previous), false);
                }
            }
        } finally {
            lock.unlock();
        }
        check();
        IndexDelta.repairParsers(root, index);
        FormatSupport.refresh(index, null);
        check();
        indexedFiles += count(index);
        rootsDone++;
    }

    static void update() throws Exception { update(null); }

    static void update(IndexDelta delta) throws Exception { update(delta, false); }

    static void updateScheduled(IndexDelta pending) throws Exception { update(pending, false, false, true); }

    static void repair() throws Exception { update(null, true); }

    static void retrySelected(IndexDelta delta) throws Exception {
        if (delta.requiredFailure == null || delta.files.size() != 1) throw new IllegalArgumentException();
        update(delta, false, true, false);
    }

    private static void update(IndexDelta delta, boolean repair) throws Exception {
        update(delta, repair, false, false);
    }

    private static void update(IndexDelta delta, boolean repair, boolean targeted, boolean scheduled) throws Exception {
        SearchCandidates.clear();
        appliedDelta = null;
        rootsDone = indexedFiles = 0;
        space = false;
        guard();
        check();
        if (!(Boolean)call(constant("net.sourceforge.docfetcher.enums.ProgramConf$Bool", "IgnoreJunctionsAndSymlinks"), "get"))
            throw new IOException("请启用 DocFetcher 的 IgnoreJunctionsAndSymlinks 选项后再更新。");
        IOException firstFailure = null;
        int position = 0;
        try (SpaceMonitor monitor = new SpaceMonitor();
             IndexCompression codec = new IndexCompression(cfg.compactIndex);
             IndexThrottle throttle = new IndexThrottle(cfg.indexSpeed, () -> stop)) {
            if (targeted) IndexJournal.abort();
            else delta = IndexJournal.prepare(delta, scheduled, null);
            if (delta != null && (IndexJournal.unchanged(delta) || delta.apply())) {
                appliedDelta = delta;
                return;
            }
            if (targeted) {
                check();
                return; // A failed single-file retry must never turn into a directory traversal.
            }
            if (delta != null) IndexJournal.full();
            indexWarnings = 0;
            Set<File> damaged = repair ? IndexMaintenance.damaged(() -> stop) : Collections.emptySet();
            for (File root : cfg.dirs) {
                check();
                stage = "正在更新  " + (++position) + " / " + cfg.dirs.size() + "    " + root;
                try {
                    updateRoot(root, damaged.contains(root));
                } catch (IOException e) {
                    check();
                    if (firstFailure == null) firstFailure = e;
                }
                guard();
                check();
            }
        } finally {
            // Even when a later root is offline or the user cancels, make committed
            // changes immediately visible to the search window.
            if (searcher == null) searcher = call(reg, "getSearcher");
            call(searcher, "replaceLuceneSearcher");
        }
        check();
        if (firstFailure != null) throw new IOException("已更新 " + rootsDone + " / " + cfg.dirs.size() +
                " 个目录。\n" + firstFailure.getMessage(), firstFailure);
    }

    static int count(Object item) throws Exception {
        try (Closeable source = (Closeable)call(item, "getLuceneDir");
             Closeable reader = (Closeable)call(cls("org.apache.lucene.index.DirectoryReader"), "open", source)) {
            return (int)call(reader, "numDocs");
        }
    }

    static int count() throws Exception {
        int n = 0;
        for (Object item : active.values()) n += count(item);
        return n;
    }

    static Set<String> allPaths() throws Exception {
        Set<String> paths = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        int warnings = 0;
        java.lang.reflect.Method method = cls(M + "Document").getMethod("getUniqueId");
        java.lang.reflect.Method errors = cls(M + "TreeNode").getMethod("getErrors");
        for (Object ix : active.values()) for (Object item : (List<?>)call(call(ix, "getRootFolder"), "getDocumentsDeep")) {
            check();
            if (!((List<?>)errors.invoke(item)).isEmpty()) { warnings++; continue; }
            String s = method.invoke(item).toString();
            paths.add(s.startsWith("file://") ? s.substring(7).replace('/', '\\') : s);
        }
        if (cfg.archives) for (Object ix : active.values())
            FormatSupport.archivePaths(ix, paths, () -> stop);
        for (Object ix : active.values()) warnings += FormatSupport.workbookFailures(ix, null, () -> stop);
        indexWarnings = warnings;
        return paths;
    }

    static List<?> query(String q) throws Exception {
        if (active.isEmpty()) return Collections.emptyList();
        if (searcher == null) searcher = call(reg, "getSearcher");
        // DocFetcher searches every registered Lucene reader, even if a tree
        // is unchecked. A retained pre-repair tree can also be added back by
        // its delayed watcher. Detach stale readers in memory, never on disk.
        // Downgrade the registry lock to avoid a reload between check and query.
        java.util.concurrent.locks.Lock write = (java.util.concurrent.locks.Lock)call(reg, "getWriteLock");
        java.util.concurrent.locks.Lock read = (java.util.concurrent.locks.Lock)call(reg, "getReadLock");
        write.lock();
        try {
            List<Object> stale = new ArrayList<>();
            for (Object item : (List<?>)call(reg, "getIndexes")) {
                if (active.containsValue(item)) continue;
                Object selected = active.get((File)call(item, "getCanonicalRootFile"));
                if (selected == null || !call(item, "getCreated").equals(call(selected, "getCreated")))
                    stale.add(item);
            }
            if (!stale.isEmpty()) {
                call(reg, "removeIndexes", stale, false);
                call(searcher, "replaceLuceneSearcher");
            }
            read.lock();
        } finally { write.unlock(); }
        try { return (List<?>)call(searcher, "search", q); }
        finally { read.unlock(); }
    }

    static boolean valid(String path) {
        File file = new File(path);
        return file.isAbsolute() && file.toPath().equals(file.toPath().normalize()) && cfg.scoped(file) && cfg.accepts(path);
    }

    static boolean canRead(File f) throws IOException {
        return f.isFile() && valid(f.getPath()) && f.toPath().toRealPath().equals(f.toPath());
    }

    static boolean imageFile(String name) {
        return name.toLowerCase(Locale.ROOT).matches(".*\\.(jpe?g|png|bmp|tiff?|pdf)");
    }

    static final int OCR_ENTRIES = 1000;
    static final int OCR_CHARACTERS = 2000000;
    private static final int OCR_KEY_CHARACTERS = 1000000;
    static volatile Map<String, String> cache = Collections.emptyMap();
    static final List<File> queue = new ArrayList<>();
    private static volatile Map<String, OcrText> ocrRecords = Collections.emptyMap();
    // Auto may read older language records without duplicating them in ocr.gz.
    // Donor reuse and writes always consult the exact-mode records above.
    private static volatile Map<String, OcrText> visibleOcr = Collections.emptyMap();
    private static volatile boolean cacheReadable;

    static OcrText cachedOcr(String key) { return visibleOcr.get(key); }
    static boolean readableOcr() { return cacheReadable; }

    static final class OcrCapacity extends IOException {
        OcrCapacity() { super("OCR 缓存已满，后台识别已暂停，原有结果已保留。"); }
    }

    static String ocrUsage() {
        Map<String, OcrText> records = ocrRecords;
        int size = 0;
        for (OcrText item : records.values()) size += item.text.length();
        return String.format("缓存 %,d / %,d 份    ·    %,d / %,d 字", records.size(), OCR_ENTRIES, size, OCR_CHARACTERS);
    }

    static String id(File f) {
        return cfg.language + "\t" + cfg.pages + "\t" + f.lastModified() + "\t" + f.length() + "\t" + f.getPath();
    }

    static boolean needsOcr(File f) {
        if (!cfg.ocr) return false;
        OcrText record = visibleOcr.get(id(f));
        if (record != null && (!OcrPages.pdf(f) || record.covers(cfg.pages))) return false;
        try {
            return !OcrFailure.deferred(f, OcrPages.parse(f, "", cfg.pages));
        } catch (IOException badSettings) { return false; }
    }

    // Only the verified-duplicate path may reuse a donor's text. A cached
    // selection of PDF pages 3 and 5 must never become pages 1 and 2.
    static String reusableOcr(File donor) throws IOException {
        if (!cfg.ocr || !canRead(donor)) return null;
        OcrText record = ocrRecords.get(id(donor));
        if (record == null) return null;
        String text = OcrPages.pdf(donor) ? record.prefix(cfg.pages) : record.text;
        return text != null && text.length() <= OcrWorker.MAX_TEXT ? text : null;
    }

    static int[] findOcr(String text, String term) {
        if (text == null || term == null || term.isEmpty()) return null;
        for (int start = 0; start < text.length();) {
            int[] range = FragmentSearch.find(text, term, start);
            if (range == null) return null;
            int boundary = text.indexOf('\f', range[0]);
            if (boundary < 0 || range[1] <= boundary) return range;
            start = boundary + 1;
        }
        return null;
    }

    static int ocrPage(File file, int index) {
        if (!cfg.ocr || !valid(file.getPath())) return 0;
        OcrText record = visibleOcr.get(id(file));
        return record == null ? 0 : record.page(index);
    }

    static OcrView ocrView(File file, String term) {
        try {
            if (cfg.ocr && canRead(file)) {
                String key = id(file);
                OcrText record = visibleOcr.get(key);
                if (record != null) return record.view(term);
                String fallback = cache.get(key);
                if (fallback != null) return new OcrView(fallback, 0);
            }
        } catch (IOException ignored) {}
        return new OcrView("", 0);
    }

    private static File cacheFile() {
        return new File(base, "ocr.gz");
    }

    private static void publishCache(Map<String, OcrText> entries) {
        Map<String, OcrText> visible = new LinkedHashMap<>();
        boolean auto = OcrLanguages.AUTO.equals(cfg.language);
        // The newest compatible reading wins per page, then the actual auto
        // readings take precedence. No cross-mode aliases in fixed/mixed mode.
        for (int pass = auto ? 0 : 1; pass <= 1; pass++) {
            for (Map.Entry<String, OcrText> item : entries.entrySet()) {
                String key = item.getKey();
                String[] fields = key.split("\t", 5);
                String language = fields[0];
                if (cfg.language.equals(language) != (pass == 1)) continue;
                if (pass == 0) {
                    if (!OcrLanguages.normalize(language).equals(language)) continue;
                    key = cfg.language + key.substring(language.length());
                }
                if (!valid(fields[4])) continue;
                OcrText result = item.getValue(), previous = visible.get(key);
                if (previous != null) {
                    try { result = previous.overlay(result); }
                    catch (IOException overBudget) {
                        // Never expand the view beyond the per-file limit.
                        if (result.text.trim().isEmpty()) result = previous;
                    }
                }
                visible.put(key, result);
            }
        }
        Map<String, String> text = new LinkedHashMap<>();
        for (Map.Entry<String, OcrText> item : visible.entrySet()) text.put(item.getKey(), item.getValue().text);
        ocrRecords = Collections.unmodifiableMap(entries);
        visibleOcr = Collections.unmodifiableMap(visible);
        cache = Collections.unmodifiableMap(text);
        cacheReadable = true;
    }

    static void readCache() {
        OcrFailure.read();
        cache = Collections.emptyMap();
        ocrRecords = Collections.emptyMap();
        visibleOcr = Collections.emptyMap();
        File file = cacheFile();
        cacheReadable = Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS);
        if (!cfg.ocr || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() > 12 * MB) return;
        Map<String, OcrText> entries = new LinkedHashMap<>();
        try (InputStream source = Files.newInputStream(file.toPath());
             PushbackInputStream input = new PushbackInputStream(new GZIPInputStream(source));
             DataInputStream data = new DataInputStream(input)) {
            int size = 0, keys = 0, n = 0;
            int first;
            // EOF inside a UTF pair or the gzip trailer must never be treated as a good prefix.
            while ((first = input.read()) != -1) {
                if (++n > OCR_ENTRIES) return;
                input.unread(first);
                String k = data.readUTF();
                keys += k.length();
                if (keys > OCR_KEY_CHARACTERS + OCR_ENTRIES) return;
                String[] parts = k.split("\t", 5);
                if (parts.length != 5 || !parts[0].matches("[a-zA-Z0-9-]{2,40}") || !new File(parts[4]).isAbsolute()) return;
                String v = OcrText.readValue(data, parts);
                size += v.length();
                if (size > OCR_CHARACTERS) return;
                k = OcrText.keyWith(k, parts[1]);
                OcrText record = OcrText.decode(parts, k, v);
                // Old profiles used separate keys for "first 1", "first 3" etc.
                // Treat those as coverage of the same revision, independent of today's prefix.
                String key = OcrText.keyWith(k, String.valueOf(cfg.pages));
                OcrText old = entries.get(key);
                entries.put(key, old == null ? record : old.merge(record, false));
            }
            publishCache(entries);
        } catch (IOException | InvalidPathException ignored) {
            // Keep an unreadable cache intact, even if another OCR job is requested.
        }
    }

    private static void storeOcr(String key, OcrText result) throws Exception {
        storeOcr(key, result, null);
    }

    private static void storeOcr(String key, OcrText result, OcrSession.Check gate) throws Exception {
        Map<String, OcrText> entries = new LinkedHashMap<>(ocrRecords);
        OcrText previous = entries.get(key);
        OcrText readable = visibleOcr.get(key);
        // An empty re-read must not obscure a good page from a previous mode.
        if (readable != null && readable != previous) readable.merge(result, true);
        if (previous != null) result = previous.merge(result, true);
        String path = key.split("\t", 5)[4];
        String prefix = cfg.language + "\t";
        entries.keySet().removeIf(k -> k.startsWith(prefix) && k.split("\t", 5)[4].equalsIgnoreCase(path));
        entries.put(key, result);
        int size = 0, keys = 0;
        for (OcrText item : entries.values()) {
            size += item.text.length();
            keys += item.key.length();
        }
        while (size > OCR_CHARACTERS || keys > OCR_KEY_CHARACTERS || entries.size() > OCR_ENTRIES) {
            // An unattended scan must never cycle through and evict a user's manual readings.
            if (gate != null) throw new OcrCapacity();
            String oldest = entries.keySet().iterator().next();
            OcrText dropped = entries.remove(oldest);
            keys -= dropped.key.length();
            size -= dropped.text.length();
        }
        guard();
        check();
        Path tmp = Files.createTempFile(base.toPath(), "ocr-", ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp)))) {
                for (OcrText item : entries.values()) {
                    check();
                    if (gate != null) gate.run();
                    item.write(out);
                }
            }
            guard();
            check();
            if (gate != null) gate.run();
            File source = new File(path);
            if (!key.equals(id(source)) || !canRead(source)) throw new IOException("文件正在变更");
            Files.move(tmp, cacheFile().toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            publishCache(entries);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void clearOcrCache() throws IOException {
        Path path = cacheFile().toPath();
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("OCR 缓存路径异常，请检查存储位置。");
        OcrFailure.validatePath();
        OcrBackground.clear();
        Files.deleteIfExists(path);
        publishCache(Collections.emptyMap());
        clearOcrFailures();
    }

    static List<OcrFailure> ocrFailures() { return OcrFailure.list(); }

    static void clearOcrFailures() throws IOException { OcrFailure.clear(); }

    static String retryOcr(OcrFailure item) throws Exception {
        if (item == null || !item.retryable()) throw new IOException("文件、语言或识别记录已变更，请重新选择。");
        return runOcr(item.file, item.request, false);
    }

    static String recognizeQueued(File f) throws Exception {
        return runOcr(f, OcrPages.parse(f, "", cfg.pages), true);
    }

    // Both queues can still add pages to an existing record, or replace a
    // superseded version. Do not start a child if no new record could fit.
    private static void requireOcrRoom(File f, String key) throws OcrCapacity {
        if (ocrRecords.size() < OCR_ENTRIES || ocrRecords.containsKey(key)) return;
        String prefix = cfg.language + "\t";
        for (String saved : ocrRecords.keySet())
            if (saved.startsWith(prefix) && saved.split("\t", 5)[4].equalsIgnoreCase(f.getPath())) return;
        throw new OcrCapacity();
    }

    /** A cache commit is the checkpoint. A later queue write can be replayed safely. */
    static boolean recognizeIdle(File f, String key, OcrPages request, OcrSession.Check gate,
                                 OcrBackground.Reader reader) throws Exception {
        gate.run();
        if (!cacheReadable || !cfg.ocr || !cfg.ocrIdle || cfg.batch == 0 || !imageFile(f.getName())
                || !valid(f.getPath()) || !canRead(f) || !key.equals(id(f)) || f.length() > 50 * MB)
            throw new IOException("后台识别设置或文件已变更。");
        guard();
        check();
        requireOcrRoom(f, key);
        OcrWorker.IdlePage page;
        try (SpaceMonitor monitor = new SpaceMonitor()) {
            page = reader.read(f, request, cfg.language, gate);
            gate.run();
            check();
            if (!key.equals(id(f)) || !canRead(f)) throw new IOException("文件正在变更");
            OcrText result;
            if (page.text == null) {
                // An older prefix or sparse selection did not include a physical page count.
                result = cachedOcr(key);
                if (result == null || request.numbers[0] <= page.total)
                    throw new IOException("无法核对 PDF 页数。");
                result = result.withTotal(key, page.total);
            } else {
                result = page.record(key, request);
            }
            storeOcr(key, result, gate);
        }
        OcrFailure.update(f, request, null);
        return page.text != null;
    }

    static String recognize(File f) throws Exception { return recognize(f, ""); }

    static String recognize(File f, String pages) throws Exception {
        return runOcr(f, OcrPages.parse(f, pages, cfg.pages), false);
    }

    static String recognize(File f, String pages, OcrSession.Report report) throws Exception {
        return runOcr(f, OcrPages.parse(f, pages, cfg.pages), false, report);
    }

    private static String runOcr(File f, OcrPages request, boolean queued) throws Exception {
        return runOcr(f, request, queued, null);
    }

    private static String runOcr(File f, OcrPages request, boolean queued, OcrSession.Report report) throws Exception {
        if (!cfg.ocr || !canRead(f) || !imageFile(f.getName())) throw new IOException("未启用 OCR 或文件不可用");
        if (!cacheReadable) throw new IOException("OCR 缓存无法读取，已保留原文件。请先备份并检查缓存。");
        guard();
        check();
        String key = id(f);
        String answer;
        try (SpaceMonitor monitor = new SpaceMonitor()) {
            if (f.length() > 50 * MB) throw new IOException("超过 OCR 的 50 MB 保护值");
            OcrText known = queued ? cachedOcr(key) : null;
            if (known != null && (!OcrPages.pdf(f) || known.covers(cfg.pages))) return known.text;
            if (queued) requireOcrRoom(f, key);
            answer = queued && known == null ? reuseOcr(f) : null;
            OcrText result;
            if (queued && answer == null && OcrPages.pdf(f)) {
                result = OcrWorker.fill(f, cfg.language, key, known, cfg.pages);
                answer = result.text;
            } else {
                if (answer == null) answer = OcrWorker.recognize(f, request, cfg.language, report);
                result = OcrText.create(key, answer, request);
            }
            check();
            if (!key.equals(id(f)) || !canRead(f)) throw new IOException("文件正在变更");
            // Both automatic paths keep the user's earlier manual readings.
            if (queued) storeOcr(key, result, DeskLibrary::check);
            else storeOcr(key, result);
        } catch (OcrCapacity full) {
            // Cache pressure is not a permanent recognition failure.
            throw full;
        } catch (Exception e) {
            if (!stop && key.equals(id(f))) OcrFailure.update(f, request, e);
            throw e;
        }
        OcrFailure.update(f, request, null);
        return answer.trim().isEmpty() ? "" : answer;
    }
}
