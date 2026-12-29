// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.util.*;
import java.util.regex.*;
import java.nio.file.*;
import java.util.List;

/** Configuration, local data paths and the small JVM launcher. */
public class DeskStart extends EngineBridge {
    static final File home = new File(System.getProperty("desk.home", new File(System.getenv("LOCALAPPDATA"), "FolioDesk").toString())).getAbsoluteFile().toPath().normalize().toFile();
    static final File conf = new File(home, "desk.properties");
    static final long MB = 1048576L;

    static class Config {
        Properties p = new Properties();
        List<File> dirs = new ArrayList<>();
        File store = home;
        int memory = 1400;
        int limit = 2048;
        int reserve = 12;
        int interval = 0;
        int analyzer = 0;
        int scale = 0;
        int layout = 0;
        int pages = 1;
        int batch = 0;
        int preview = 5;
        boolean dark = true;
        boolean programUpdates = true;
        boolean wakeEnabled = false;
        boolean closeToTray = false;
        boolean startHidden = false;
        int wakeMods = 12;
        String wakeKey = "F";
        boolean ocr = false;
        boolean ocrIdle = false;
        int ocrIdlePages = 30;
        boolean hanVariants = true;
        boolean idVariants = true;
        boolean autoContinue = true;
        boolean archives = false;
        boolean phrase = true;
        static final int PHRASE = 0, FRAGMENT = 1, ADVANCED = 2, AUTO = 3, REGEX = 4, TERMS = 5, PINYIN = 6, FUZZY = 7;
        boolean useJournal = true;
        boolean adaptiveIndex = true;
        boolean compactIndex = true;
        boolean quickWindow = false;
        boolean smartSearch = true;
        boolean instantSearch = false;
        boolean pruneVersions = true;
        int cacheMiB = 32;
        int typingDelay = 450;
        int indexSpeed = 1;
        boolean rememberQueries = false;
        boolean trimIdle = true;
        int searchMode = PHRASE;
        boolean watch = false;
        String pdfEditor = "";
        boolean pdfJump = true;
        static final String COMMON_EXCLUDES = ".git,.svn,node_modules,__pycache__,.venv,~$*,*.tmp,*.partial,*.crdownload";
        String family = "Microsoft YaHei UI";
        String include = "";
        String exclude = COMMON_EXCLUDES;
        String language = OcrLanguages.AUTO;
        Pattern allow;
        Pattern deny;

        // Office owner files carry a user name, not document text. Restrict the
        // rule to the base name and Office suffixes; do not hide parent folders.
        static final String OFFICE_OWNER = "(?i)~\\$[^/\\\\]+\\.(?:doc[xm]?|dot[xm]?|xls[bxm]?|xlt[xm]?|ppt[xm]?|pps[xm]?|pot[xm]?)";
        private static final Pattern OWNER = Pattern.compile(OFFICE_OWNER);

        static boolean officeOwner(String path) {
            int start = 1 + Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
            return path.startsWith("~$", start) && OWNER.matcher(path).region(start, path.length()).matches();
        }

        Config() {
        }

        File box() {
            return analyzer == 0 ? store : new File(store, "Ansj");
        }

        String get(String s, String d) {
            return p.getProperty(s, d);
        }

        int val(String k, int d, int lo, int hi) {
            try {
                int v = Integer.parseInt(get(k, d + ""));
                return v < lo || v > hi ? d : v;
            } catch (NumberFormatException e) { return d; }
        }

        static Config load() throws Exception {
            Config c = new Config();
            if (conf.isFile()) try (final InputStream in = new FileInputStream(conf);) {
                c.p.load(in);
            }
            c.decode();
            return c;
        }

        void decode() {
            memory = val("memory", 1400, 640, 3072);
            limit = val("limit", 2048, 256, 16384);
            reserve = val("reserve", 12, 2, 100);
            interval = val("interval", 0, 0, 1440);
            analyzer = val("analyzer", 0, 0, 2);
            scale = val("scale", 0, -1, 3);
            layout = val("layout", 0, 0, 2);
            pages = val("pages", 1, 1, 10);
            batch = val("batch", 0, 0, 20);
            preview = val("preview", 5, 1, 10);
            wakeEnabled = Boolean.parseBoolean(get("wakeEnabled", "false"));
            closeToTray = Boolean.parseBoolean(get("closeToTray", "false"));
            startHidden = Boolean.parseBoolean(get("startHidden", "false"));
            wakeMods = val("wakeMods", 12, 1, 15);
            wakeKey = get("wakeKey", "F");
            programUpdates = Boolean.parseBoolean(get("programUpdates", "true"));
            dark = Boolean.parseBoolean(get("dark", "true"));
            ocr = Boolean.parseBoolean(get("ocr", "false"));
            ocrIdle = Boolean.parseBoolean(get("ocrIdle", "false"));
            ocrIdlePages = val("ocrIdlePages", 30, 1, 512);
            hanVariants = Boolean.parseBoolean(get("hanVariants", "true"));
            idVariants = Boolean.parseBoolean(get("idVariants", "true"));
            autoContinue = Boolean.parseBoolean(get("autoContinue", "true"));
            archives = Boolean.parseBoolean(get("archives", "false"));
            phrase = Boolean.parseBoolean(get("phrase", "true"));
            searchMode = val("searchMode", p.isEmpty() ? AUTO : phrase ? PHRASE : ADVANCED, PHRASE, FUZZY);
            useJournal = Boolean.parseBoolean(get("useJournal", "true"));
            adaptiveIndex = Boolean.parseBoolean(get("adaptiveIndex", "true"));
            compactIndex = Boolean.parseBoolean(get("compactIndex", "true"));
            quickWindow = Boolean.parseBoolean(get("quickWindow", "false"));
            smartSearch = Boolean.parseBoolean(get("smartSearch", "true"));
            instantSearch = Boolean.parseBoolean(get("instantSearch", "false"));
            pruneVersions = Boolean.parseBoolean(get("pruneVersions", "true"));
            cacheMiB = val("cacheMiB", 32, 0, 256);
            typingDelay = val("typingDelay", 450, 150, 1800);
            indexSpeed = val("indexSpeed", 1, 0, 2);
            rememberQueries = Boolean.parseBoolean(get("rememberQueries", "false"));
            trimIdle = Boolean.parseBoolean(get("trimIdle", "true"));
            watch = Boolean.parseBoolean(get("watch", "false"));
            pdfEditor = get("pdfEditor", "");
            pdfJump = Boolean.parseBoolean(get("pdfJump", "true"));
            include = get("include", "");
            exclude = get("exclude", p.isEmpty() ? COMMON_EXCLUDES : "");
            // Before 1.7 an omitted language meant Simplified Chinese.
            language = OcrLanguages.normalize(get("language", p.isEmpty() ? OcrLanguages.AUTO : OcrLanguages.ZH));
            family = get("family", "Microsoft YaHei UI");
            store = get("store", "").isEmpty() ? home : new File(get("store", home.toString()));
            dirs.clear();
            for (String path : get("roots", "").split("\n")) if (!path.trim().isEmpty()) dirs.add(new File(path));
            patterns();
        }

        void patterns() {
            ArrayList<String> exts = new ArrayList<>();
            ArrayList<String> masks = new ArrayList<>();
            for (String e : include.toLowerCase(Locale.ROOT).split("[,，;；\\s]+")) {
                e = e.replaceFirst("^\\*?\\.", "");
                if (e.isEmpty()) continue;
                if (!e.matches("[a-z0-9_+-]{1,16}")) throw new IllegalArgumentException("文件类型请填扩展名，用逗号分隔。");
                exts.add(Pattern.quote(e));
            }
            for (String e : exclude.split("[,，;；\\n]+")) {
                e = e.trim().replace('\\', '/');
                if (e.isEmpty()) continue;
                if (e.length() > 128 || e.chars().filter((x)->x == '*').count() > 5) throw new IllegalArgumentException("请缩短排除规则。");
                StringBuilder r = new StringBuilder();
                for (char x : e.toCharArray()) {
                    if (x == '*') r.append("[^/]*"); else if (x == '?') r.append("[^/]"); else r.append(Pattern.quote("" + x));
                }
                masks.add(r.toString());
            }
            allow = exts.isEmpty() ? null : Pattern.compile("(?iu).*\\.(?:" + String.join("|", exts) + ")");
            deny = masks.isEmpty() ? null : Pattern.compile("(?iu)(?:^|/)(?:" + String.join("|", masks) + ")(?:/|$)");
        }

        boolean blocked(String s) {
            return deny != null && deny.matcher(s.replace('\\', '/')).find();
        }

        boolean accepts(String path) {
            return !officeOwner(path) && !blocked(path) && (allow == null || allow.matcher(path).matches());
        }

        boolean scoped(File f) {
            for (File dir : dirs) if (f.toPath().normalize().startsWith(dir.toPath())) return true;
            return false;
        }

        void validate() throws Exception {
            if (dirs.isEmpty()) throw new IOException("请至少保留一个索引目录。");
            if (!store.isAbsolute()) throw new IOException("请指定完整的存储路径。");
            store = store.getCanonicalFile();
            if (!store.equals(home) && !store.getName().equals("FolioDesk-Index")) throw new IOException("请通过选择按钮指定存储位置。");
            if (store.exists() && !store.equals(home) && !new File(store, ".desk").exists() && (!store.isDirectory() || store.list().length > 0)) throw new IOException("目标文件夹已有其他数据，请换一个位置。");
            File parent = store.exists() ? store : store.getParentFile();
            if (!parent.isDirectory() || !parent.canWrite()) throw new IOException("存储位置不可写。");
            for (int i = 0; i < dirs.size(); i++) {
                File f = dirs.get(i).getCanonicalFile();
                if (!f.isDirectory() || f.getParentFile() == null || !f.canRead() || f.toString().startsWith("\\\\")) throw new IOException("请选择可读取的本机文件夹，不能选择整盘。");
                for (File d : new File[]{home, store}) if (f.toPath().startsWith(d.toPath()) || d.toPath().startsWith(f.toPath())) throw new IOException("资料目录与索引存储位置不能重叠。");
                for (int k = 0; k < i; k++) if (f.toPath().startsWith(dirs.get(k).toPath()) || dirs.get(k).toPath().startsWith(f.toPath())) throw new IOException("目录重复或互相包含。");
                dirs.set(i, f);
            }
            if ((long)reserve * 1024 * MB >= parent.getUsableSpace()) throw new IOException("可用空间低于保留值，请调整存储位置或保留值。");
            patterns();
        }

        String roots() {
            List<String> out = new ArrayList<>();
            for (File f : dirs) out.add(f.getPath());
            return String.join("\n", out);
        }

        void save() throws Exception {
            phrase = searchMode != ADVANCED;
            language = OcrLanguages.normalize(language);
            p.setProperty("useJournal", Boolean.toString(useJournal));
            p.setProperty("adaptiveIndex", Boolean.toString(adaptiveIndex));
            p.setProperty("compactIndex", Boolean.toString(compactIndex));
            p.setProperty("quickWindow", Boolean.toString(quickWindow));
            p.setProperty("smartSearch", Boolean.toString(smartSearch));
            p.setProperty("ocrIdle", Boolean.toString(ocrIdle));
            p.setProperty("ocrIdlePages", Integer.toString(ocrIdlePages));
            p.setProperty("hanVariants", Boolean.toString(hanVariants));
            p.setProperty("idVariants", Boolean.toString(idVariants));
            p.setProperty("autoContinue", Boolean.toString(autoContinue));
            p.setProperty("archives", Boolean.toString(archives));
            p.setProperty("instantSearch", Boolean.toString(instantSearch));
            p.setProperty("pruneVersions", Boolean.toString(pruneVersions));
            p.setProperty("cacheMiB", Integer.toString(cacheMiB));
            p.setProperty("typingDelay", Integer.toString(typingDelay));
            p.setProperty("indexSpeed", Integer.toString(indexSpeed));
            p.setProperty("rememberQueries", Boolean.toString(rememberQueries));
            p.setProperty("trimIdle", Boolean.toString(trimIdle));
            p.setProperty("startHidden", Boolean.toString(startHidden));
            String[] keys = {"searchMode", "watch", "pdfEditor", "pdfJump", "wakeEnabled", "closeToTray", "wakeMods", "wakeKey", "programUpdates", "memory", "limit", "reserve", "interval", "analyzer", "scale", "layout", "pages", "batch", "preview", "dark", "ocr", "phrase", "include", "exclude", "language", "family", "store", "roots"};
            Object[] vals = {searchMode, watch, pdfEditor, pdfJump, wakeEnabled, closeToTray, wakeMods, wakeKey, programUpdates, memory, limit, reserve, interval, analyzer, scale, layout, pages, batch, preview, dark, ocr, phrase, include, exclude, language, family, store.equals(home) ? "" : store, roots()};
            for (int i = 0; i < keys.length; i++) p.setProperty(keys[i], "" + vals[i]);
            File tmp = File.createTempFile("settings-", ".tmp", home);
            try {
                try (OutputStream out = new FileOutputStream(tmp)) {
                    p.store(out, "FolioDesk");
                }
                Files.move(tmp.toPath(), conf.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp.toPath()); }
        }

        boolean structural(Config b) {
            return !roots().equals(b.roots()) || !store.equals(b.store) || analyzer != b.analyzer || memory != b.memory || archives != b.archives || !include.equals(b.include) || !exclude.equals(b.exclude);
        }
    }

    static File classes() throws Exception {
        return new File(DeskStart.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getCanonicalFile();
    }

    static void start(Config c) throws Exception {
        start(c, false);
    }

    static void start(Config c, boolean show) throws Exception {
        // A restart requested in Settings should always bring the user back.
        start(c, show, null, "--show");
    }

    private static void start(Config c, boolean show, String folder, String mode) throws Exception {
        Files.createDirectories(new File(home, "temp").toPath());
        String exe = new File("jre/bin/javaw.exe").getCanonicalPath();
        ProcessBuilder pb = new ProcessBuilder(exe, "-Xmx" + c.memory + "m", "-XX:SoftRefLRUPolicyMSPerMB=30", "-Xss2m", "-Djava.library.path=lib", "-Djava.io.tmpdir=" + new File(home, "temp").getPath(), "-Ddesk.home=" + home, "-cp", classes().getPath() + ";lib/*;lang", "DeskUI");
        if (show || c.dirs.isEmpty()) pb.command().add("settings");
        if (folder != null) pb.command().add(folder);
        if ("--login".equals(mode) || "--show".equals(mode)) pb.command().add(mode);
        pb.start();
    }

    public static void main(String[] args) {
        try {
            String arg = args.length == 0 ? "" : args[0];
            start(Config.load(), arg.equals("settings"), arg.startsWith("--folder=") ? arg : null, arg);
        } catch (Exception e) {
            javax.swing.JOptionPane.showMessageDialog(null, "启动失败  " + e.getMessage());
        }
    }
}
