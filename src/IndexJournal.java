// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;

/**
 * An optional acceleration of scheduled updates. The worker takes the cursor
 * BEFORE indexing and publishes it only AFTER the index and coverage agree.
 * Manual updates always reconcile. At least once per day we reconcile again.
 * A missing journal, a gap, unsupported records or an uncertain mapping must
 * never be treated as evidence that nothing changed.
 */
final class IndexJournal extends DeskLibrary {
    private static final long MAGIC = 0x464f4c55534e0001L; // FOLUSN v1
    private static final int MAX_DIRS = 32768, MAX_SCAN = 4096;
    private static final long MAX_BYTES = 4 * MB;
    private static final long MAX_AGE = TimeUnit.HOURS.toMillis(24);
    private static Session current;
    private static boolean interrupted;

    interface Reader {
        Window query(Path drive) throws IOException;
        long identity(Path path, int volume, boolean directory) throws IOException;
        void read(Path drive, long start, Window window, Changes changes) throws IOException;
    }
    interface Changes {
        void accept(long file, long parent, int reason, int attributes) throws IOException;
    }
    static final class Window {
        final int volume;
        final long journal, first, until;
        Window(int volume, long journal, long first, long until) throws IOException {
            require(first >= 0 && until >= first);
            this.volume = volume;
            this.journal = journal;
            this.first = first;
            this.until = until;
        }
        void contains(int disk, long id, long at) throws IOException {
            require(volume == disk && journal == id && first <= at && at <= until);
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("日志或目录信息不连续");
    }

    private static Path cursor() { return base.toPath().resolve("index-usn-v1.bin"); }

    static void reset() {
        current = null;
        interrupted = LibraryStatus.interrupted();
        IndexResources.journalState = "等待下一次自动更新";
    }

    private static void stamp(DataOutputStream data, File file) throws IOException {
        BasicFileAttributes a = Files.readAttributes(file.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        require(a.isRegularFile() && !a.isOther() && !a.isSymbolicLink());
        data.writeLong(a.size());
        data.writeUTF(a.lastModifiedTime().toString());
        data.writeUTF(a.creationTime().toString());
        data.writeUTF(String.valueOf(a.fileKey()));
    }

    private static byte[] signature() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DataOutputStream data = new DataOutputStream(new java.security.DigestOutputStream(
                new OutputStream() {
                    @Override public void write(int b) {}
                    @Override public void write(byte[] b, int off, int len) {}
                }, digest))) {
            data.writeInt(cfg.analyzer);
            data.writeUTF(cfg.include);
            data.writeUTF(cfg.exclude);
            data.writeBoolean(cfg.archives);
            // 2.8 expands the set of archive formats. Reconcile older USN cursors before replaying.
            data.writeInt(28);
            data.writeInt(cfg.dirs.size());
            require(active.size() == cfg.dirs.size());
            for (File root : cfg.dirs) {
                Object item = active.get(root);
                require(item != null && !IndexDelta.interrupted(item));
                data.writeUTF(root.getPath());
                data.writeLong((Long)call(item, "getCreated"));
                stamp(data, metadata(item));
            }
            stamp(data, DeskUI.extra);
            stamp(data, DeskUI.absent);
        }
        return digest.digest();
    }

    private static final class Session implements Changes {
        final Reader reader;
        final Path drive;
        final Window window;
        final Map<Long, Path> dirs = new LinkedHashMap<>();
        final Map<Long, Set<Long>> touched = new LinkedHashMap<>();
        long fullTime, pathBytes;
        int scanned, events;
        boolean readFailed;
        IndexDelta replay;

        Session(Reader reader, Path drive) throws IOException {
            this.reader = reader;
            this.drive = drive;
            window = reader.query(drive);
            fullTime = System.currentTimeMillis();
        }

        void add(long id, Path path) throws IOException {
            require(id != 0 && dirs.size() < MAX_DIRS && dirs.put(id, path) == null);
            pathBytes += path.toString().getBytes(StandardCharsets.UTF_8).length + 16L;
            require(pathBytes < MAX_BYTES);
        }

        void checkRoots() throws IOException {
            for (File root : cfg.dirs) {
                check();
                Path path = root.toPath();
                require(path.equals(dirs.get(reader.identity(path, window.volume, true))));
            }
        }

        long load() throws Exception {
            Path path = cursor();
            require(owned(path));
            long start;
            try (DataInputStream raw = new DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
                require(raw.readLong() == MAGIC);
                try (DataInputStream in = new DataInputStream(new GZIPInputStream(raw))) {
                    byte[] recorded = new byte[32];
                    in.readFully(recorded);
                    require(Arrays.equals(recorded, signature()));
                    window.contains(in.readInt(), in.readLong(), start = in.readLong());
                    fullTime = in.readLong();
                    long age = System.currentTimeMillis() - fullTime;
                    require(age >= 0 && age < MAX_AGE);
                    int n = in.readInt();
                    require(n > 0 && n <= MAX_DIRS);
                    Set<Path> unique = new HashSet<>();
                    for (int i = 0; i < n; i++) {
                        check();
                        if ((i & 63) == 0) IndexThrottle.poll();
                        long id = in.readLong();
                        int root = in.readInt();
                        require(root >= 0 && root < cfg.dirs.size());
                        Path base = cfg.dirs.get(root).toPath(), relative = Paths.get(in.readUTF());
                        Path p = base.resolve(relative);
                        require(relative.getRoot() == null && p.equals(p.normalize()) && p.startsWith(base)
                            && !cfg.blocked(p.toString()) && unique.add(p));
                        add(id, p);
                    }
                    require(in.read() == -1); // verify gzip trailer
                }
            }
            checkRoots();
            return start;
        }

        void save() throws Exception {
            checkRoots();
            reader.query(drive).contains(window.volume, window.journal, window.until);
            Path path = cursor();
            require(path.getParent().equals(path.getParent().toRealPath()));
            require(Files.notExists(path, LinkOption.NOFOLLOW_LINKS) || owned(path));
            long available = Math.min(cfg.limit * MB - storageBytes(cfg.store),
                    base.getUsableSpace() - cfg.reserve * 1024L * MB);
            if (!cfg.store.equals(home)) available -= storageBytes(new File(home, "temp"));
            require(available > 2 * pathBytes + 65536);
            byte[] fingerprint = signature();
            Path tmp = Files.createTempFile(path.getParent(), "folio-usn-", ".tmp");
            try {
                try (DataOutputStream raw = new DataOutputStream(Files.newOutputStream(tmp,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
                    raw.writeLong(MAGIC);
                    try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(raw))) {
                        out.write(fingerprint);
                        out.writeInt(window.volume);
                        out.writeLong(window.journal);
                        out.writeLong(window.until);
                        out.writeLong(fullTime);
                        out.writeInt(dirs.size());
                        for (Map.Entry<Long, Path> row : dirs.entrySet()) {
                            check();
                            Path p = row.getValue();
                            int root = 0;
                            while (root < cfg.dirs.size() && !p.startsWith(cfg.dirs.get(root).toPath())) root++;
                            require(root < cfg.dirs.size());
                            out.writeLong(row.getKey());
                            out.writeInt(root);
                            out.writeUTF(cfg.dirs.get(root).toPath().relativize(p).toString());
                        }
                    }
                }
                check();
                require(Files.size(tmp) <= MAX_BYTES);
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
        }

        @Override public void accept(long file, long parent, int reason, int attributes) throws IOException {
            // No resolution, counting, logging or storage of unrelated records.
            if (!dirs.containsKey(parent) && !dirs.containsKey(file)) return;
            require(file != 0 && parent != 0 && reason != 0 && ++events <= MAX_SCAN);
            if ((attributes & 0x10) != 0 || dirs.containsKey(file)) {
                // A moved-in subtree may contain arbitrarily many pre-existing
                // documents. A lost ancestor may change every relative path.
                require((reason & ~(0x80000000 | 0x8000)) == 0 && (attributes & 0x1400) == 0);
                return;
            }
            require((reason & (0x10000 | 0x100000)) == 0 && (attributes & 0x1400) == 0);
            touched.computeIfAbsent(parent, key -> new HashSet<>()).add(file);
            require(touched.size() <= IndexDelta.MAX_FILES);
        }

        private void scan(long parent, Set<Long> ids, Set<File> files) throws Exception {
            Path folder = dirs.get(parent);
            require(folder.equals(folder.toRealPath()) && reader.identity(folder, window.volume, true) == parent);
            File root = null;
            for (File candidate : cfg.dirs) if (folder.startsWith(candidate.toPath())) {
                require(root == null);
                root = candidate;
            }
            require(root != null);
            // Read only the immediate children of an approved, affected folder.
            Object tree = IndexDelta.parent(active.get(root), root.toPath().relativize(folder).resolve("_"));
            require(tree != null && !(Boolean)call(tree, "hasErrors")
                    && (Integer)call(tree, "getDocumentCount") <= MAX_SCAN);
            Map<File, String> present = new HashMap<>();
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
                for (Path child : entries) {
                    check();
                    require(++scanned <= MAX_SCAN);
                    if ((scanned & 63) == 0) IndexThrottle.poll();
                    if (!cfg.accepts(child.toString())) continue;
                    BasicFileAttributes a = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (a.isDirectory()) continue;
                    require(a.isRegularFile() && !a.isOther() && !a.isSymbolicLink());
                    File file = child.toFile();
                    require(present.put(file, file.getName()) == null);
                    if (ids.contains(reader.identity(child, window.volume, false))) files.add(file);
                    require(files.size() <= IndexDelta.MAX_FILES);
                }
            }
            // Unprivileged records can omit the name. Recover deletes and both
            // sides of renames by comparing the live folder with its own tree.
            for (Object name : ((Map<?, ?>)call(tree, "getDocumentMap")).keySet()) {
                check();
                File file = folder.resolve((String)name).toFile();
                require(file.getParentFile().equals(folder.toFile()));
                if (!cfg.accepts(file.getPath())) continue;
                if (present.containsKey(file)) require(file.getName().equals(present.get(file)));
                else files.add(file);
                require(files.size() <= IndexDelta.MAX_FILES);
            }
            require(reader.identity(folder, window.volume, true) == parent && folder.equals(folder.toRealPath()));
        }

        IndexDelta replay(IndexDelta pending) throws Exception {
            long start = load();
            try {
                reader.read(drive, start, window, this);
                Window after = reader.query(drive);
                after.contains(window.volume, window.journal, start);
                require(after.until >= window.until);
            } catch (IOException | LinkageError unavailable) {
                readFailed = true;
                throw unavailable;
            }
            Set<File> files = new LinkedHashSet<>();
            if (pending != null) files.addAll(pending.files);
            for (Map.Entry<Long, Set<Long>> entry : touched.entrySet())
                scan(entry.getKey(), entry.getValue(), files);
            if (!touched.isEmpty()) {
                Set<Path> folders = new HashSet<>();
                for (Long key : touched.keySet()) folders.add(dirs.get(key));
                // An unprivileged USN delete can have no filename. Solid archives
                // have no upstream tree node, so reconcile their physical UIDs too.
                if (cfg.archives) for (Object item : active.values()) {
                    List<String> archives = new ArrayList<>();
                    FormatSupport.archivePaths(item, archives, () -> stop);
                    for (String archived : archives) {
                        check();
                        Path path = Paths.get(archived);
                        if (!folders.contains(path.getParent())) continue;
                        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) files.add(path.toFile());
                        else require(Files.exists(path, LinkOption.NOFOLLOW_LINKS));
                        require(files.size() <= IndexDelta.MAX_FILES);
                    }
                }
                for (String line : DeskUI.names) {
                    check();
                    int tab = line.indexOf('\t');
                    require(tab > 0);
                    Path p = Paths.get(line.substring(0, tab));
                    if (folders.contains(p.getParent()) && Files.notExists(p, LinkOption.NOFOLLOW_LINKS))
                        files.add(p.toFile());
                    require(files.size() <= IndexDelta.MAX_FILES);
                }
            }
            require(files.size() <= IndexDelta.MAX_FILES);
            checkRoots();
            replay = new IndexDelta(files);
            return replay;
        }
    }

    private static boolean owned(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES ||
                !path.equals(path.toRealPath())) return false;
        try (DataInputStream in = new DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
            return in.readLong() == MAGIC;
        }
    }

    static IndexDelta prepare(IndexDelta pending, boolean scheduled, Reader supplied) throws IOException {
        abort();
        boolean abandoned = interrupted;
        if (!cfg.useJournal || (!cfg.watch && cfg.interval <= 0) || cfg.dirs.isEmpty()) return pending;
        if (!scheduled && pending != null) return pending;
        try {
            if (supplied == null && File.separatorChar != '\\') throw new IOException();
            Path drive = cfg.dirs.get(0).toPath().getRoot();
            for (File root : cfg.dirs) {
                check();
                validateRoot(root);
                require(drive.equals(root.toPath().getRoot()));
            }
            current = new Session(supplied == null ? new IndexUsn() : supplied, drive);
        } catch (Exception | LinkageError unavailable) {
            check();
            IndexResources.journalState = "USN 不可用，使用文件监视或目录核对";
            return abandoned ? null : pending;
        }
        // Regular OCR batches still need coverage of unchanged files.
        if (scheduled && !abandoned && !(pending == null && cfg.ocr && cfg.batch > 0)) {
            try {
                IndexDelta delta = current.replay(pending);
                IndexResources.journalState = "USN 增量核对 · " + delta.files.size() + " 个文件";
                return delta;
            } catch (Exception | LinkageError uncertain) {
                check(); // Bad cursor, unsupported change, denied or offline. Reconcile.
            }
        }
        full();
        return null;
    }

    static void abort() {
        if (current != null) discard();
    }

    static void full() {
        IndexReuse.reset();
        if (current == null) return;
        current.dirs.clear();
        current.touched.clear();
        current.pathBytes = 0;
        current.fullTime = System.currentTimeMillis();
        current.replay = null;
        IndexResources.journalState = "核对目录并重建 USN 基线";
    }

    static boolean unchanged(IndexDelta delta) {
        return current != null && current.replay == delta && delta != null && delta.files.isEmpty();
    }

    /** Called only by coverage's existing approved-directory visitor. */
    static void directory(Path path) {
        if (current == null || current.replay != null || stop) return;
        try {
            require(cfg.scoped(path.toFile()) && !cfg.blocked(path.toString()) &&
                    path.equals(path.normalize()) && path.equals(path.toRealPath()));
            current.add(current.reader.identity(path, current.window.volume, true), path);
        } catch (Exception | LinkageError unavailable) {
            discard();
        }
    }

    private static void discard() {
        current = null;
        interrupted = true;
        IndexResources.journalState = "本次未保存 USN 进度，下次核对目录";
    }

    static void commit() {
        Session task = current;
        if (task == null) return;
        try {
            check();
            task.save();
            if (task.replay == null) IndexResources.journalState = task.readFailed
                ? "USN 回放未完成，已核对目录并更新基线" : "USN 基线已保存 · " + task.dirs.size() + " 个目录";
            current = null;
            interrupted = false;
        } catch (Exception | LinkageError unavailable) {
            discard();
        }
    }
}
