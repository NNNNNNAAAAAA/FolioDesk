// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.util.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Proxy;
import java.util.zip.*;
import java.util.concurrent.TimeUnit;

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

    static long bytes(File file) {
        if (Files.isSymbolicLink(file.toPath())) return 0;
        if (!file.isDirectory()) return file.length();
        long b = 0;
        File[] fs = file.listFiles();
        if (fs != null) for (File f : fs) b += bytes(f);
        return b;
    }

    static void init() throws Exception {
        cfg = Config.load();
        base = cfg.box();
        dir = new File(base, "indexes");
        temp = new File(base, "temp");
        if (!cfg.store.equals(home)) {
            if (cfg.store.exists() && !new File(cfg.store, ".desk").exists() && cfg.store.list().length > 0) throw new IOException("存储位置已被使用");
            Files.createDirectories(cfg.store.toPath());
            new File(cfg.store, ".desk").createNewFile();
        }
        Files.createDirectories(dir.toPath());
        Files.createDirectories(temp.toPath());
        call(cls("net.sourceforge.docfetcher.util.AppUtil$Const"), "autoInit");
        call(constant("net.sourceforge.docfetcher.enums.SettingsConf$Int", "LuceneAnalyzer"), "set", cfg.analyzer);
        call(cls(M + "IndexRegistry"), "resetAnalyzer");
        Class<?> c = cls(M + "Cancelable");
        cancel = Proxy.newProxyInstance(c.getClassLoader(), new Class[]{c}, (p,m,a)->m.getName().equals("isCanceled") ? stop : m.getName().equals("hashCode") ? System.identityHashCode(p) : m.getName().equals("equals") ? p == a[0] : "WorkSearch");
        reg = cls(M + "IndexRegistry").getConstructor(File.class, int.class, int.class).newInstance(dir.getCanonicalFile(), 20, 1);
        call(reg, "load", cancel);
        for (Object item : (List<?>)call(reg, "getIndexes")) {
            File f = (File)call(item, "getCanonicalRootFile");
            boolean on = cfg.dirs.contains(f);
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
        if (bytes(cfg.store) > cfg.limit * MB || base.getUsableSpace() < cfg.reserve * 1024L * MB) {
            space = true;
            stop = true;
        }
    }

    static void check() throws IOException {
        if (stop) throw new IOException(space ? "达到空间保护值，已停止更新" : "已停止更新");
    }

    static void update() throws Exception {
        space = false;
        guard();
        check();
        Timer timer = new Timer(true);
        timer.schedule(new TimerTask(){

            public void run() {
                try {
                    guard();
                } catch (OutOfMemoryError ex) {
                    stop = true;
                }
            }
        }, 2000, 5000);
        try {
            for (File root : cfg.dirs) {
                check();
                if (!root.isDirectory() || !root.getCanonicalFile().equals(root)) throw new IOException("目录不可用  " + root);
                stage = "正在更新  " + root;
                index = active.get(root);
                boolean fresh = index == null;
                if (fresh) index = cls(M + "index.file.FileIndex").getConstructor(File.class, File.class).newInstance(dir.getCanonicalFile(), root);
                Object x = call(index, "getConfig");
                call(x, "setWatchFolders", false);
                call(x, "setTempDir", temp.getCanonicalFile());
                call(x, "setStoreRelativePaths", false);
                call(x, "setIndexFilenames", true);
                call(x, "setDetectExecutableArchives", false);
                call(x, "setSkipTarArchives", true);
                call(x, "setZipExtensions", Collections.emptyList());
                List<Object> rules = new ArrayList<>((Collection<?>)call(cls(M + "index.IndexingConfig").getDeclaredConstructor().newInstance(), "getPatternActions"));
                rules.add(0, rule("(?i).*\\.xls", "DETECT_MIME", "FILENAME"));
                rules.add(0, rule("(?i).*\\.(rar|7z|tar|tgz|gz|bz2|xz)", "EXCLUDE", "FILENAME"));
                if (cfg.allow != null) rules.add(0, rule("(?iu)(?!" + cfg.allow.pattern() + "$).*", "EXCLUDE", "FILENAME"));
                if (cfg.deny != null) rules.add(0, rule("(?iu).*" + cfg.deny.pattern() + ".*", "EXCLUDE", "PATH"));
                call(x, "setPatternActions", rules);
                check();
                Object result = call(index, "update", constant(M + "index.IndexingReporter", "nullReporter"), cancel);
                if (!result.toString().startsWith("SUCCESS")) {
                    check();
                    throw new IOException("索引更新未完成");
                }
                call(index, "setChecked", true);
                if (fresh) {
                    call(reg, "addIndex", index);
                    active.put(root, index);
                }
                call(reg, "save", index);
                guard();
                check();
            }
            if (searcher == null) searcher = call(reg, "getSearcher");
            call(searcher, "replaceLuceneSearcher");
        } finally {
            timer.cancel();
        }
    }

    static int count() throws Exception {
        int n = 0;
        for (Object item : active.values()) {
            Object r = call(cls("org.apache.lucene.index.DirectoryReader"), "open", call(item, "getLuceneDir"));
            try {
                n += (int)call(r, "numDocs");
            } finally {
                call(r, "close");
            }
        }
        return n;
    }

    static Set<String> allPaths() throws Exception {
        Set<String> paths = new HashSet<>();
        java.lang.reflect.Method method = cls(M + "Document").getMethod("getUniqueId");
        java.lang.reflect.Method errors = cls(M + "TreeNode").getMethod("getErrors");
        for (Object ix : active.values()) for (Object item : (List<?>)call(call(ix, "getRootFolder"), "getDocumentsDeep")) {
            if (!((List<?>)errors.invoke(item)).isEmpty()) continue;
            String s = method.invoke(item).toString();
            paths.add(s.startsWith("file://") ? s.substring(7).replace('/', '\\') : s);
        }
        return paths;
    }

    static List<?> query(String q) throws Exception {
        if (active.isEmpty()) return Collections.emptyList();
        if (searcher == null) searcher = call(reg, "getSearcher");
        return (List<?>)call(searcher, "search", q);
    }

    static boolean valid(String path) {
        return cfg.scoped(new File(path)) && cfg.accepts(path);
    }

    static boolean canRead(File f) throws IOException {
        return f.isFile() && valid(f.getPath()) && f.toPath().toRealPath().equals(f.toPath());
    }

    static boolean imageFile(String name) {
        return name.toLowerCase(Locale.ROOT).matches(".*\\.(jpe?g|png|bmp|tiff?|pdf)");
    }
    static final Map<String, String> cache = new LinkedHashMap<>();
    static final List<File> queue = new ArrayList<>();

    static String id(File f) {
        return cfg.language + "\t" + cfg.pages + "\t" + f.lastModified() + "\t" + f.length() + "\t" + f.getPath();
    }

    static void readCache() {
        cache.clear();
        if (!cfg.ocr) return;
        try (final DataInputStream s = new DataInputStream(new GZIPInputStream(new FileInputStream(new File(base, "ocr.gz"))));) {
            for (int i = 0; i < 1000; i++) {
                String k = s.readUTF();
                String v = s.readUTF();
                String[] parts = k.split("\t", 5);
                if (parts.length == 5 && valid(parts[4])) cache.put(k, v);
            }
        } catch (IOException ignored) {
        }
    }

    static void saveCache() throws Exception {
        int size = 0;
        for (String s : cache.values()) size += s.length();
        while (size > 2000000 || cache.size() > 1000) size -= cache.remove(cache.keySet().iterator().next()).length();
        File tmp = File.createTempFile("ocr-", ".gz", temp);
        try {
            try (final DataOutputStream s = new DataOutputStream(new GZIPOutputStream(new FileOutputStream(tmp)));) {
                for (Map.Entry<String, String> x : cache.entrySet()) {
                    s.writeUTF(x.getKey());
                    s.writeUTF(x.getValue());
                }
            }
            Files.move(tmp.toPath(), new File(base, "ocr.gz").toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp.toPath());
        }
    }

    static String recognize(File f) throws Exception {
        if (!cfg.ocr || !canRead(f) || !imageFile(f.getName())) throw new IOException("未启用 OCR 或文件不可用");
        if (f.length() > 50 * MB) throw new IOException("超过 OCR 的 50 MB 保护值");
        guard();
        check();
        String key = id(f);
        StringBuilder text = new StringBuilder();
        if (f.getName().toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            org.apache.pdfbox.io.MemoryUsageSetting mem = org.apache.pdfbox.io.MemoryUsageSetting.setupMixed(24 * MB, 96 * MB).setTempDir(temp);
            try (final org.apache.pdfbox.pdmodel.PDDocument pdf = org.apache.pdfbox.pdmodel.PDDocument.load(f, mem);) {
                if (!pdf.getCurrentAccessPermission().canExtractContent()) throw new IOException("此 PDF 限制文本提取");
                org.apache.pdfbox.rendering.PDFRenderer renderer = new org.apache.pdfbox.rendering.PDFRenderer(pdf);
                renderer.setSubsamplingAllowed(true);
                for (int i = 0; i < Math.min(cfg.pages, pdf.getNumberOfPages()); i++) {
                    guard();
                    check();
                    org.apache.pdfbox.pdmodel.common.PDRectangle box = pdf.getPage(i).getCropBox();
                    float scale = Math.min(3.0F, 2000.0F / Math.max(box.getWidth(), box.getHeight()));
                    File png = File.createTempFile("page-", ".png", temp);
                    try {
                        java.awt.image.BufferedImage im = renderer.renderImage(i, scale);
                        javax.imageio.ImageIO.write(im, "png", png);
                        im.flush();
                        text.append(readImage(png)).append("\n");
                    } finally {
                        Files.deleteIfExists(png.toPath());
                    }
                }
            }
        } else text.append(readImage(f));
        String answer = text.toString().trim();
        if (answer.length() > 18000) answer = answer.substring(0, 18000);
        if (!key.equals(id(f))) throw new IOException("文件正在变更");
        cache.put(key, answer);
        saveCache();
        return answer;
    }

    static String readImage(File f) throws Exception {
        File out = File.createTempFile("ocr-", ".out", temp);
        File error = File.createTempFile("ocr-", ".err", temp);
        Process proc = null;
        try {
            String exe = System.getenv("SystemRoot") + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe";
            proc = new ProcessBuilder(exe, "-NoLogo", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-File", new File(classes(), "DeskOCR.ps1").getCanonicalPath(), "-Source", f.getCanonicalPath(), "-Language", cfg.language).redirectOutput(out).redirectError(error).start();
            for (int i = 0; !proc.waitFor(500, TimeUnit.MILLISECONDS); i++) {
                check();
                if (i > 145 || out.length() > 2 * MB) throw new IOException("OCR 超时或输出过大");
            }
            if (proc.exitValue() != 0) throw new IOException("识别失败，请检查文件是否加密或语言包是否可用");
            String data = new String(Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8).replaceAll("(?<=\\p{IsHan})[ \\t]+(?=\\p{IsHan})", "").trim();
            if (data.length() > 18000) data = data.substring(0, 18000);
            return data;
        } finally {
            if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
                proc.waitFor(5, TimeUnit.SECONDS);
            }
            Files.deleteIfExists(out.toPath());
            Files.deleteIfExists(error.toPath());
        }
    }
}
