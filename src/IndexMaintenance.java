// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;

/** Read-only checks on the active profile. Mutation is a separate, explicit action. */
final class IndexMaintenance extends DeskLibrary {
    private static final long TEMP_AGE = TimeUnit.HOURS.toMillis(48);

    static final class Report {
        String summary, details;
        int issues, cleanable, duplicateGroups;
        long duplicateBytes;
        final List<String> suggestions = new ArrayList<>();
        private final Map<Path, Temp> disposable = new LinkedHashMap<>();
        private final File profile = base;
    }

    private static final class Mismatch extends IOException {
        Mismatch(String message) { super(message); }
    }

    private static void poll(BooleanSupplier cancel) {
        if (cancel.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException();
        IndexThrottle.poll();
    }

    // Do not open a writer, take a write lock, deserialize a second tree, or
    // invoke CheckIndex.exorciseIndex. Check every live UID and segment checksum.
    static int verify(Object item, BooleanSupplier cancel) throws Exception {
        poll(cancel);
        Set<String> expected = new HashSet<>();
        java.lang.reflect.Method hasErrors = cls(M + "TreeNode").getMethod("hasErrors");
        java.lang.reflect.Method uniqueId = cls(M + "Document").getMethod("getUniqueId");
        for (Object document : (List<?>)call(call(item, "getRootFolder"), "getDocumentsDeep")) {
            if ((expected.size() & 127) == 0) poll(cancel);
            if ((Boolean)hasErrors.invoke(document)) continue;
            if (!expected.add((String)uniqueId.invoke(document))) throw new Mismatch("索引树存在重复记录");
        }
        try (Directory source = (Directory)call(item, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(source)) {
            // Validate tagged RAR and 7z UIDs separately from the native tree.
            // Still require an exact one-to-one count and unique live UIDs.
            FormatSupport.archiveIds(reader, (File)call(item, "getCanonicalRootFile"), expected, cancel);
            if (reader.numDocs() != expected.size()) throw new Mismatch("索引树与正文记录数不同");
            Set<String> onlyUid = Collections.singleton("uid");
            for (LeafReaderContext ctx : reader.leaves()) {
                poll(cancel);
                LeafReader leaf = ctx.reader();
                leaf.checkIntegrity();
                org.apache.lucene.util.Bits live = leaf.getLiveDocs();
                for (int i = 0; i < leaf.maxDoc(); i++) {
                    if ((i & 127) == 0) poll(cancel);
                    if (live != null && !live.get(i)) continue;
                    String uid = leaf.document(i, onlyUid).get("uid");
                    if (uid == null || !expected.remove(uid)) throw new Mismatch("正文存在重复或无对应索引树的记录");
                }
            }
            if (!expected.isEmpty()) throw new Mismatch("索引树记录缺少对应正文");
            return reader.numDocs();
        }
    }

    private static int checkRoot(Object item, BooleanSupplier cancel) throws Exception {
        File folder = (File)call(call(item, "getIndexDirPath"), "getCanonicalFile");
        if (!Files.isSameFile(folder.toPath().getParent(), dir.toPath()))
            throw new IOException("索引目录不在当前配置范围内");
        if (Files.notExists(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new Mismatch("索引目录缺失");
        BasicFileAttributes a = Files.readAttributes(folder.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isDirectory() || a.isOther() || a.isSymbolicLink()) throw new IOException("索引目录已变更");
        Path tree = folder.toPath().resolve("tree-index.ser");
        if (Files.notExists(tree, LinkOption.NOFOLLOW_LINKS)) throw new Mismatch("索引树文件缺失");
        if (!Files.isRegularFile(tree, LinkOption.NOFOLLOW_LINKS)) throw new IOException("索引树路径异常");
        try (DataInputStream input = new DataInputStream(Files.newInputStream(tree, LinkOption.NOFOLLOW_LINKS))) {
            if (Files.size(tree) < 48 || input.readInt() != 0xaced0005) throw new Mismatch("索引树文件头异常");
        }
        return verify(item, cancel);
    }

    // Re-check at repair time. Transient errors (permission, lock, unavailable
    // device) must never be treated as evidence that a replacement is needed.
    static Set<File> damaged(BooleanSupplier cancel) throws Exception {
        Set<File> replacements = new LinkedHashSet<>();
        for (Map.Entry<File, Object> e : active.entrySet()) {
            poll(cancel);
            stage = "正在复核索引  " + e.getKey();
            try {
                checkRoot(e.getValue(), cancel);
                // A manual repair also covers a damaged recovery journal.
                // Ordinary updates use the smaller, non-rebuilding recovery.
                if (IndexDelta.interrupted(e.getValue())) replacements.add(e.getKey());
            } catch (Mismatch | CorruptIndexException | IndexNotFoundException bad) {
                replacements.add(e.getKey());
            }
        }
        return replacements;
    }

    static Report inspect(boolean duplicates, BooleanSupplier cancel) throws Exception {
        Report report = new Report();
        StringBuilder text = new StringBuilder();
        try (IndexThrottle budget = new IndexThrottle(cfg.indexSpeed, cancel)) {
            if (duplicates) IndexDuplicates.clear();
            int documents = 0;
            boolean readable = true;
            for (File root : cfg.dirs) {
                poll(cancel);
                text.append(root).append('\n');
                Object item = active.get(root);
                if (item == null) {
                    report.issues++;
                    text.append("  没有可用索引，请更新或修复。\n");
                    continue;
                }
                try {
                    int n = checkRoot(item, cancel);
                    documents += n;
                    text.append("  索引树、正文标识与分段校验通过，").append(n).append(" 条。");
                    if (IndexDelta.interrupted(item)) {
                        report.issues++;
                        text.append("  上次增量未结束，请更新索引。");
                    }
                    text.append('\n');
                } catch (IOException e) {
                    readable = false;
                    report.issues++;
                    text.append("  无法完成验证，").append(e instanceof Mismatch ? e.getMessage() :
                        e instanceof CorruptIndexException ? "分段校验失败" : "请检查可用空间、存储路径及权限").append("。\n");
                }
            }
            if (loadWarnings > 0) text.append("启动时发现 ").append(loadWarnings)
                .append(" 项旧索引或加载警告。本次只检查正在使用的索引。\n");
            if (LibraryStatus.interrupted()) text.append("上次更新未完成，建议运行更新索引。\n");
            collect(report, base.toPath(), cancel);
            if (!home.equals(base)) collect(report, home.toPath(), cancel);
            report.cleanable = report.disposable.size();
            text.append("\n可清理 ").append(report.cleanable)
                .append(" 个超过 48 小时的 FolioDesk 临时文件。不会删除原件或历史索引。\n");
            if (readable) {
                IndexDuplicates candidates = duplicates ? new IndexDuplicates(cancel) : null;
                List<IndexBreakdown.Row> rows = IndexBreakdown.scan(DeskUI.stale, cancel, candidates);
                for (IndexBreakdown.Row row : rows) {
                    String rule = row.suggestion();
                    if (rule.isEmpty()) continue;
                    if (report.suggestions.isEmpty()) text.append("\n可考虑排除以下仅索引文件名的缓存或临时文件，需手动确认。\n");
                    report.suggestions.add(rule);
                    text.append("  ").append(rule).append("  ·  ").append(row.count).append(" 条  ·  原件 ")
                        .append(row.sizeText()).append('\n');
                }
                if (report.suggestions.isEmpty()) text.append("\n未发现适合批量排除的临时文件类型。\n");
                if (duplicates) {
                    candidates.scan();
                    report.duplicateGroups = candidates.groups;
                    report.duplicateBytes = candidates.bytes;
                    text.append("\n相同内容 ").append(candidates.groups).append(" 组，共 ")
                        .append(candidates.copies).append(" 份额外副本，逻辑大小 ").append(LibraryStatus.size(candidates.bytes))
                        .append("。不代表可释放的磁盘空间，不会删除或合并文件。\n")
                        .append("仅在当前索引中按大小和 SHA-256 匹配，单文件不超过 64 MiB。")
                        .append("最多核对 10 万条，读取 2 GiB。跳过 ").append(candidates.skipped)
                        .append(" 条超限、不可读或已变更的记录。\n")
                        .append("最多列出前 20 组。当前会话复用 OCR 前还会逐字节核对。\n")
                        .append(candidates.examples);
                }
            } else text.append("\n部分索引无法读取，请先复核后再统计文件类型和重复内容。\n");
            report.summary = cfg.dirs.size() + " 个目录  ·  已核验 " + documents + " 条  ·  " + report.issues + " 项需处理";
            report.details = text.toString();
            return report;
        }
    }

    private static boolean ownedDirectory(Path path) throws IOException {
        if (!path.equals(base.toPath()) && !path.equals(home.toPath())) return false;
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())) return false;
        if (!path.startsWith(home.toPath()) &&
                !Files.isRegularFile(cfg.store.toPath().resolve(".desk"), LinkOption.NOFOLLOW_LINKS)) return false;
        for (File root : cfg.dirs) if (path.startsWith(root.toPath()) || root.toPath().startsWith(path)) return false;
        return true;
    }

    private static final class Temp {
        final BasicFileAttributes stamp;
        final byte[] digest;
        Temp(BasicFileAttributes stamp, byte[] digest) {
            this.stamp = stamp;
            this.digest = digest;
        }

        boolean matches(Temp earlier) {
            return stamp.size() == earlier.stamp.size() &&
                stamp.lastModifiedTime().equals(earlier.stamp.lastModifiedTime()) &&
                stamp.creationTime().equals(earlier.stamp.creationTime()) &&
                Objects.equals(stamp.fileKey(), earlier.stamp.fileKey()) && Arrays.equals(digest, earlier.digest);
        }
    }

    private static Temp disposable(Path path) throws IOException {
        if (!path.getFileName().toString().matches("(?:folio|ocr|settings)-[0-9]{6,20}\\.tmp")) return null;
        BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isRegularFile() || a.isOther() || a.isSymbolicLink() || a.size() > 16 * MB ||
                System.currentTimeMillis() - a.lastModifiedTime().toMillis() < TEMP_AGE) return null;
        // Windows BasicFileAttributes may not expose fileKey. Also verify the
        // exact bytes and creation time, even where an ID is available.
        java.security.MessageDigest hash;
        try { hash = java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException unavailable) { return null; }
        try (InputStream source = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[65536];
            long size = 0;
            int n;
            while ((n = source.read(buffer)) != -1) {
                size += n;
                if (size > a.size()) return null;
                IndexThrottle.read(n);
                hash.update(buffer, 0, n);
            }
            if (size != a.size()) return null;
        }
        return new Temp(a, hash.digest());
    }

    private static void collect(Report report, Path parent, BooleanSupplier cancel) throws IOException {
        if (!ownedDirectory(parent)) return;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(parent, "*.tmp")) {
            for (Path path : files) {
                poll(cancel);
                try {
                    Temp a = disposable(path);
                    if (a != null) report.disposable.put(path, a);
                } catch (IOException unavailable) { /* Never recommend a locked or missing file. */ }
            }
        }
    }

    static int clean(Report report) throws IOException {
        if (report == null || !base.equals(report.profile)) throw new IOException("请重新检查当前索引。");
        int removed = 0;
        for (Map.Entry<Path, Temp> e : report.disposable.entrySet()) {
            Path path = e.getKey();
            if (!ownedDirectory(path.getParent())) continue;
            try {
                Temp now = disposable(path);
                if (now == null || !now.matches(e.getValue())) continue;
                if (Files.deleteIfExists(path)) removed++;
            } catch (NoSuchFileException removedByOther) { /* Repeated cleanup is harmless. */ }
        }
        return removed;
    }
}
