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

    // An installed portable profile may deliberately share its indexes directory via a
    // junction. Count that one subtree, but don't descend into arbitrary reparse points.
    static long bytes(File file) {
        try {
            return storageBytes(file);
        } catch (IOException ignored) {
            return 0;
        }
    }

    private static long storageBytes(File folder) throws IOException {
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
        call(cls("net.sourceforge.docfetcher.util.AppUtil$Const"), "autoInit");
        call(constant("net.sourceforge.docfetcher.enums.SettingsConf$Int", "LuceneAnalyzer"), "set", cfg.analyzer);
        call(cls(M + "IndexRegistry"), "resetAnalyzer");
        Class<?> c = cls(M + "Cancelable");
        cancel = Proxy.newProxyInstance(c.getClassLoader(), new Class[]{c}, (p,m,a)->m.getName().equals("isCanceled") ? stop : m.getName().equals("hashCode") ? System.identityHashCode(p) : m.getName().equals("equals") ? p == a[0] : "WorkSearch");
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

    private static void validateRoot(File root) throws IOException {
        Path path = root.toPath();
        if (!path.isAbsolute() || path.getParent() == null || root.toString().startsWith("\\\\")
                || !Files.isDirectory(path) || !Files.isReadable(path) || !path.equals(path.toRealPath()))
            throw new IOException("目录不可用或已改为链接  " + root);
        for (File location : new File[]{home, cfg.store, dir}) {
            Path data = location.toPath().toRealPath();
            if (path.startsWith(data) || data.startsWith(path)) throw new IOException("资料目录与索引存储位置不能重叠。");
        }
    }

    private static File metadata(Object item) throws Exception {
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

    private static void updateRoot(File root) throws Exception {
        validateRoot(root);
        index = active.get(root);
        boolean fresh = index == null;
        if (fresh) index = cls(M + "index.file.FileIndex").getConstructor(File.class, File.class).newInstance(dir.getCanonicalFile(), root);
        File tree = metadata(index);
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
        rules.add(0, rule("(?i).*\\.(rar|7z|tar|tgz|gz|bz2|xz|tbz|tb2|tbz2|zip|jar)", "EXCLUDE", "FILENAME"));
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
        // DocFetcher can commit a partial directory on cancellation. Save its matching
        // tree as well, so the next refresh resumes without duplicating those documents.
        // Hold the registry's reentrant lock through both calls: until the tree is
        // saved, the directory watcher would otherwise consider a new index removed.
        java.util.concurrent.locks.Lock lock = (java.util.concurrent.locks.Lock)call(reg, "getWriteLock");
        lock.lock();
        try {
            call(index, "setChecked", true);
            if (fresh) {
                call(reg, "addIndex", index);
                active.put(root, index);
            }
            call(reg, "save", index);
            if (!tree.isFile() || tree.length() == 0 || new File(tree.getPath() + ".temp").exists())
                throw new IOException("索引目录信息未能保存，请检查可用空间。");
        } finally {
            lock.unlock();
        }
        check();
        indexedFiles += count(index);
        rootsDone++;
    }

    static void update() throws Exception {
        rootsDone = indexedFiles = indexWarnings = 0;
        space = false;
        guard();
        check();
        if (!(Boolean)call(constant("net.sourceforge.docfetcher.enums.ProgramConf$Bool", "IgnoreJunctionsAndSymlinks"), "get"))
            throw new IOException("请启用 DocFetcher 的 IgnoreJunctionsAndSymlinks 选项后再更新。");
        IOException firstFailure = null;
        int position = 0;
        try (SpaceMonitor monitor = new SpaceMonitor()) {
            for (File root : cfg.dirs) {
                check();
                stage = "正在更新  " + (++position) + " / " + cfg.dirs.size() + "    " + root;
                try {
                    updateRoot(root);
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

    private static int count(Object item) throws Exception {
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
        indexWarnings = warnings;
        return paths;
    }

    static List<?> query(String q) throws Exception {
        if (active.isEmpty()) return Collections.emptyList();
        if (searcher == null) searcher = call(reg, "getSearcher");
        return (List<?>)call(searcher, "search", q);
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

    private static final int OCR_ENTRIES = 1000;
    private static final int OCR_CHARACTERS = 2000000;
    private static final int OCR_KEY_CHARACTERS = 1000000;
    static volatile Map<String, String> cache = Collections.emptyMap();
    static final List<File> queue = new ArrayList<>();
    private static final LinkedHashMap<String, Long> ocrFailures = new LinkedHashMap<>();

    static String id(File f) {
        return cfg.language + "\t" + cfg.pages + "\t" + f.lastModified() + "\t" + f.length() + "\t" + f.getPath();
    }

    static boolean needsOcr(File f) {
        if (!cfg.ocr) return false;
        String key = id(f);
        if (cache.containsKey(key)) return false;
        Long retry = ocrFailures.get(key);
        return retry == null || System.currentTimeMillis() >= retry;
    }

    private static File cacheFile() {
        return new File(base, "ocr.gz");
    }

    static void readCache() {
        cache = Collections.emptyMap();
        File file = cacheFile();
        if (!cfg.ocr || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() > 12 * MB) return;
        Map<String, String> entries = new LinkedHashMap<>();
        try (InputStream source = Files.newInputStream(file.toPath());
             PushbackInputStream input = new PushbackInputStream(new GZIPInputStream(source));
             DataInputStream data = new DataInputStream(input)) {
            int size = 0, keys = 0, n = 0;
            int first;
            // Peek first so EOF in a UTF pair or gzip trailer rejects a corrupt cache,
            // rather than quietly accepting a prefix and later rewriting it.
            while ((first = input.read()) != -1) {
                if (++n > OCR_ENTRIES) return;
                input.unread(first);
                String k = data.readUTF();
                String v = data.readUTF();
                size += v.length();
                keys += k.length();
                if (size > OCR_CHARACTERS || keys > OCR_KEY_CHARACTERS || v.length() > OcrWorker.MAX_TEXT) return;
                String[] parts = k.split("\t", 5);
                if (parts.length == 5 && valid(parts[4])) entries.put(k, v);
            }
            cache = Collections.unmodifiableMap(entries);
        } catch (IOException | InvalidPathException ignored) {
            // Cached OCR text is optional. Leave the existing file untouched.
        }
    }

    private static void storeOcr(String key, String result) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>(cache);
        String path = key.split("\t", 5)[4];
        // Keep only the newest recognition for a particular file and OCR configuration.
        String prefix = cfg.language + "\t" + cfg.pages + "\t";
        entries.keySet().removeIf(k -> k.startsWith(prefix) && k.split("\t", 5)[4].equalsIgnoreCase(path));
        entries.put(key, result);
        int size = 0, keys = 0;
        for (Map.Entry<String, String> e : entries.entrySet()) {
            size += e.getValue().length();
            keys += e.getKey().length();
        }
        while (size > OCR_CHARACTERS || keys > OCR_KEY_CHARACTERS || entries.size() > OCR_ENTRIES) {
            String oldest = entries.keySet().iterator().next();
            keys -= oldest.length();
            size -= entries.remove(oldest).length();
        }
        guard();
        check();
        Path tmp = Files.createTempFile(base.toPath(), "ocr-", ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp)))) {
                for (Map.Entry<String, String> e : entries.entrySet()) {
                    check();
                    out.writeUTF(e.getKey());
                    out.writeUTF(e.getValue());
                }
            }
            guard();
            check();
            Files.move(tmp, cacheFile().toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            cache = Collections.unmodifiableMap(entries);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void clearOcrCache() throws IOException {
        Path path = cacheFile().toPath();
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("OCR 缓存路径异常，请检查存储位置。");
        Files.deleteIfExists(path);
        cache = Collections.emptyMap();
        ocrFailures.clear();
    }

    static String recognize(File f) throws Exception {
        if (!cfg.ocr || !canRead(f) || !imageFile(f.getName())) throw new IOException("未启用 OCR 或文件不可用");
        if (f.length() > 50 * MB) throw new IOException("超过 OCR 的 50 MB 保护值");
        guard();
        check();
        String key = id(f);
        String answer;
        try (SpaceMonitor monitor = new SpaceMonitor()) {
            answer = OcrWorker.recognize(f, cfg.pages, cfg.language);
            check();
            if (!key.equals(id(f)) || !canRead(f)) throw new IOException("文件正在变更");
        } catch (Exception e) {
            // One corrupt image at the head of a batch must not block all later scans.
            // Back off only for this exact version. A manual retry is always allowed.
            if (!stop) {
                ocrFailures.put(key, System.currentTimeMillis() + 6 * 3600000L);
                if (ocrFailures.size() > OCR_ENTRIES) ocrFailures.remove(ocrFailures.keySet().iterator().next());
            }
            throw e;
        }
        storeOcr(key, answer);
        ocrFailures.remove(key);
        return answer;
    }
}
