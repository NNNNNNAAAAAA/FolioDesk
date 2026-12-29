// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.locks.Lock;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.RAMDirectory;

/**
 * Small, verified file batches from one continuous watch session. Everything
 * uncertain goes back through the normal DocFetcher directory reconciliation.
 * No document text, parser output or absolute source paths are journalled.
 */
final class IndexDelta extends DeskLibrary {
    static final int MAX_FILES = 64;
    private static final long MAX_INPUT = 32 * MB;
    private static final String MAGIC = "FolioDesk file update 1";
    final Set<File> files;
    final Set<File> indexed = new LinkedHashSet<>();
    Object requiredFailure;

    IndexDelta(Collection<File> changes) { files = new LinkedHashSet<>(changes); }

    private static final class Edit {
        final File file;
        final Object folder, old;
        final BasicFileAttributes stamp;
        Object staged, recovered;
        IndexReuse.Stamp before;

        Edit(File file, Object folder, Object old, BasicFileAttributes stamp) {
            this.file = file;
            this.folder = folder;
            this.old = old;
            this.stamp = stamp;
        }

        // Constructing a DocFetcher FileDocument inserts it into its parent.
        // Build against a detached parent until the Lucene commit succeeds.
        Object detached() throws Exception {
            Class<?> type = cls(M + "index.file.FileFolder");
            Object parent = type.getConstructor(cls(M + "Path"), Long.class)
                .newInstance(call(folder, "getPath"), null);
            return cls(M + "index.file.FileDocument").getConstructor(type, String.class, long.class)
                .newInstance(parent, file.getName(), stamp == null ? -1L : stamp.lastModifiedTime().toMillis());
        }

        void publish() throws Exception {
            if (old != null) call(folder, "removeDocument", old);
            if (staged != null) call(folder, "putDocument", staged);
        }

        boolean current() throws IOException {
            Path path = file.toPath();
            if (stamp == null) return Files.notExists(path, LinkOption.NOFOLLOW_LINKS);
            BasicFileAttributes now = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return now.isRegularFile() && !now.isOther() && now.size() == stamp.size() &&
                now.creationTime().equals(stamp.creationTime()) && now.lastModifiedTime().equals(stamp.lastModifiedTime()) &&
                Objects.equals(now.fileKey(), stamp.fileKey()) &&
                path.toRealPath().toString().equals(path.toString());
        }
    }

    static Object parent(Object item, Path relative) throws Exception {
        Object folder = call(item, "getRootFolder");
        for (int i = 0; i + 1 < relative.getNameCount(); i++) {
            folder = call(folder, "getSubFolder", relative.getName(i).toString());
            if (folder == null || (Boolean)call(folder, "isArchive") || (Boolean)call(folder, "hasErrors")) return null;
        }
        return folder;
    }

    private static Path marker(Object item) throws Exception {
        return new File(base, "index-watch-" + (Long)call(item, "getCreated") + ".pending").toPath();
    }

    static boolean interrupted(Object item) throws Exception {
        return !Files.notExists(marker(item), LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * A crash can occur between committing Lucene and saving tree-index.ser.
     * Only reconcile the journalled IDs against the *current* Lucene commit.
     * Never delete Lucene documents on the strength of a pending file.
     */
    static void recover(File root, Object item, File tree) throws Exception {
        if (!interrupted(item)) return;
        Path journal = marker(item);
        IOException invalid = new IOException("增量更新记录异常，请先检查索引并修复。");
        if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS) || Files.size(journal) > MB) throw invalid;
        List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
        if (lines.size() < 3 || lines.size() > MAX_FILES + 2 || !MAGIC.equals(lines.get(0))
                || !tree.getParentFile().getName().equals(lines.get(1))) throw invalid;
        Set<File> visited = new HashSet<>();
        List<Edit> edits = new ArrayList<>();
        try (Directory source = (Directory)call(item, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(source)) {
            IndexSearcher lookup = new IndexSearcher(reader);
            for (String line : lines.subList(2, lines.size())) {
                check();
                Path rel = Paths.get(line);
                Path path = root.toPath().resolve(rel);
                if (line.isEmpty() || rel.isAbsolute() || !path.equals(path.normalize()) ||
                    !path.startsWith(root.toPath()) || !visited.add(path.toFile())) throw invalid;
                Object folder = parent(item, rel);
                if (folder == null) throw invalid;
                Object old = call(folder, "getDocument", path.getFileName().toString());
                Edit edit = new Edit(path.toFile(), folder, old, null);
                Object doc = edit.detached();
                int hits = matches(lookup, doc);
                if (hits > 1) throw invalid;
                // A sentinel timestamp asks the impending native refresh to
                // re-parse an existing UID rather than append a duplicate.
                if (hits == 1) edit.staged = doc;
                edits.add(edit);
            }
        }
        check();
        publish(item, tree, edits);
        Files.delete(journal);
    }

    private static int matches(IndexSearcher lookup, Object doc) throws Exception {
        String uid = (String)call(doc, "getUniqueId");
        return lookup.search(new TermQuery(new Term("uid", uid)), 2).totalHits;
    }

    private static void publish(Object item, File tree, List<Edit> edits) throws Exception {
        Lock lock = (Lock)call(reg, "getWriteLock");
        lock.lock();
        try {
            BasicFileAttributes before = Files.readAttributes(tree.toPath(), BasicFileAttributes.class);
            for (Edit edit : edits) edit.publish();
            saveTree(item, tree);
            // Windows can return null fileKey. Keep the recovery journal if
            // the upstream save did not demonstrably replace this tree.
            if (before.fileKey() == null) {
                BasicFileAttributes after = Files.readAttributes(tree.toPath(), BasicFileAttributes.class);
                if (before.size() == after.size() && before.creationTime().equals(after.creationTime()) &&
                        before.lastModifiedTime().equals(after.lastModifiedTime()))
                    throw new IOException("无法确认索引树已保存，已保留增量恢复记录。");
            }
        } finally { lock.unlock(); }
    }

    // The engine compares timestamps even on failed documents. Recover only
    // failed records, through the same checked UID + journal commit as a delta.
    // Avoid re-indexing healthy workbooks or touching a source timestamp.
    static void repairParsers(File root, Object item) throws Exception {
        java.lang.reflect.Method errors = cls(M + "TreeNode").getMethod("hasErrors");
        java.lang.reflect.Method uid = cls(M + "Document").getMethod("getUniqueId");
        Batch batch = new Batch(root, item);
        int characters = 0;
        for (Object doc : (List<?>)call(call(item, "getRootFolder"), "getDocumentsDeep")) {
            check();
            if (!(Boolean)errors.invoke(doc)) continue;
            String id = uid.invoke(doc).toString();
            if (!id.startsWith("file://")) continue;
            File file = new File(id.substring(7));
            if (!file.toPath().startsWith(root.toPath()) || !valid(file.getPath())) continue;
            try {
                if (!canRead(file) || (long)call(doc, "getLastModified") != file.lastModified()) continue;
                BasicFileAttributes stamp = Files.readAttributes(file.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!stamp.isRegularFile() || stamp.isOther() || stamp.isSymbolicLink()) continue;
                Object parsed = OfficeRecovery.fallback(file, true);
                if (parsed == null) continue;
                Object parent = parent(item, root.toPath().relativize(file.toPath()));
                if (parent == null || call(parent, "getDocument", file.getName()) != doc) continue;
                Edit edit = new Edit(file, parent, doc, stamp);
                edit.recovered = parsed;
                batch.edits.add(edit);
                characters += ((CharSequence)call(parsed, "getContent")).length();
            } catch (IOException changed) {
                check();
                continue; // An inaccessible file must keep its original error.
            }
            if (batch.edits.size() >= MAX_FILES || characters > MB) {
                batch.execute();
                batch = new Batch(root, item);
                characters = 0;
            }
        }
        if (!batch.edits.isEmpty()) batch.execute();
    }

    private static final class Batch {
        final File root, tree;
        final Object item;
        final List<Edit> edits = new ArrayList<>();
        final List<File> solid = new ArrayList<>();
        Set<File> solidIndexed = Collections.emptySet();
        Batch(File root, Object item) throws Exception {
            this.root = root;
            this.item = item;
            tree = metadata(item);
        }

        boolean add(File file, Object expectedFailure) throws Exception {
            Path path = file.toPath();
            Path rel = root.toPath().relativize(path);
            Object folder = parent(item, rel);
            if (folder == null || call(folder, "getSubFolder", file.getName()) != null) return false;
            Object old = call(folder, "getDocument", file.getName());
            // These extensions are always excluded from native traversal.
            // Their physical UIDs have no tree mutation or tree journal entry.
            if (FormatSupport.solid(FormatSupport.extension(file.getName()))) {
                if (old != null || expectedFailure != null) return false;
                if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                    BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!a.isRegularFile() || a.isOther() || a.isSymbolicLink()
                            || !path.toRealPath().toString().equals(path.toString())) return false;
                }
                solid.add(file);
                return true;
            }
            if (expectedFailure != null && (old != expectedFailure || (!(Boolean)call(old, "hasErrors") &&
                    !FormatSupport.workbookFailure(item, file)))) return false;
            if (old != null && call(old, "getHtmlFolder") != null) return false;
            BasicFileAttributes a = null;
            if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!a.isRegularFile() || a.isOther() || !path.toRealPath().toString().equals(path.toString())) return false;
            } else if (old == null || expectedFailure != null) {
                // A deleted directory or a rename whose spelling cannot
                // be resolved from the tree needs directory reconciliation.
                return false;
            }
            if (!cfg.accepts(file.getPath())) return expectedFailure == null && old == null;
            Edit edit = new Edit(file, folder, old, a);
            // A failed manual retry must not replace the selected document with
            // another placeholder. Validate before opening a live writer.
            if (expectedFailure != null && FormatSupport.workbook(file)) {
                try (Reader text = WorkbookReader.open(file, () -> stop)) {
                    char[] block = new char[16384];
                    while (text.read(block) != -1) check();
                }
                if (!edit.current()) return false;
            }
            if (expectedFailure == null && a != null && !FormatSupport.supported(file) && !FormatSupport.workbook(file)
                    && (old == null || !(Boolean)call(old, "hasErrors"))) {
                edit.before = IndexReuse.read(file, a);
                if (edit.current() && IndexReuse.known(file, edit.before, old)) return true;
            }
            edits.add(edit);
            return true;
        }

        // The bundled 1.1.27 runtime keeps its file visitor package-private.
        // Invoke precisely its ordinary file path, never indexAndDeleteFile.
        // If that adapter changes, the caller falls back before any live write.
        boolean stageDocuments(RAMDirectory staged) throws Exception {
            Object settings = call(item, "getConfig");
            if ((Boolean)call(settings, "isHtmlPairing") || (Boolean)call(settings, "isStoreRelativePaths") ||
                    !((List<?>)call(settings, "getZipExtensions")).isEmpty()) return false;
            Object detector = call(settings, "createZipDetector");
            Class<?> archive = cls("de.schlichtherle.truezip.file.TArchiveDetector");
            Constructor<?> asFile = cls("de.schlichtherle.truezip.file.TFile").getConstructor(File.class, archive);
            Constructor<?> writer = cls(M + "index.file.SimpleDocWriter").getDeclaredConstructor(Directory.class);
            writer.setAccessible(true);
            Constructor<?> context = cls(M + "index.file.FileContext").getDeclaredConstructor(
                cls(M + "index.IndexingConfig"), archive, cls(M + "index.file.LuceneDocWriter"),
                cls(M + "index.IndexingReporter"), cls(M + "Path"), cls(M + "Cancelable"),
                cls(M + "index.MutableInt"), File.class);
            context.setAccessible(true);
            try (Closeable output = (Closeable)writer.newInstance(staged)) {
                Object visitor = context.newInstance(settings, detector, output,
                    constant(M + "index.IndexingReporter", "nullReporter"), null, cancel,
                    cls(M + "index.MutableInt").getConstructor(int.class).newInstance(0), dir.getCanonicalFile());
                for (Edit edit : edits) {
                    check();
                    if (edit.stamp == null) continue;
                    if (!edit.current() || (Boolean)call(settings, "isArchive", edit.file.getName()) ||
                            (Boolean)call(visitor, "skip", asFile.newInstance(edit.file, detector))) return false;
                    edit.staged = edit.detached();
                    Object parsed = edit.recovered;
                    if (parsed == null && (!(Boolean)call(visitor, "index", edit.staged, edit.file, true)
                            || (Boolean)call(edit.staged, "hasErrors"))) {
                        parsed = OfficeRecovery.fallback(edit.file, false);
                        if (parsed == null) return false;
                        edit.staged = edit.detached();
                    }
                    if (parsed != null) call(output, "add", edit.staged, edit.file, parsed);
                    check();
                    if (staged.ramBytesUsed() > 16 * MB) return false;
                }
            }
            return staged.ramBytesUsed() <= 16 * MB;
        }

        boolean execute() throws Exception {
            if (edits.isEmpty()) {
                if (!solid.isEmpty()) solidIndexed = FormatSupport.refresh(item, solid);
                return true;
            }
            stage = "正在增量更新  " + edits.size() + " 个文件";
            int additions = 0;
            try (RAMDirectory staged = new RAMDirectory()) {
                try {
                    if (!stageDocuments(staged)) return false;
                    try (DirectoryReader reader = DirectoryReader.open(staged)) {
                        IndexSearcher verify = new IndexSearcher(reader);
                        for (Edit edit : edits) if (edit.staged != null) {
                            if (matches(verify, edit.staged) != 1) return false;
                            additions++;
                        }
                        if (reader.numDocs() != additions) return false;
                    }
                } catch (Exception | LinkageError incompatible) {
                    check();
                    return false;
                }
                check();
                guard();
                check();
                validateRoot(root);
                List<String> journal = new ArrayList<>();
                journal.add(MAGIC);
                journal.add(tree.getParentFile().getName());
                List<Term> removals = new ArrayList<>();
                Analyzer analyzer = (Analyzer)call(cls(M + "IndexRegistry"), "getAnalyzer");
                IndexWriterConfig options = new IndexWriterConfig(analyzer)
                    .setOpenMode(IndexWriterConfig.OpenMode.APPEND).setCommitOnClose(false);
                try (Directory live = (Directory)call(item, "getLuceneDir");
                     IndexWriter writer = new IndexWriter(live, options)) {
                    // Hold the write lock while comparing the committed UIDs.
                    // APPEND forbids replacing a missing/corrupt base index.
                    try (DirectoryReader reader = DirectoryReader.open(live)) {
                        IndexSearcher verify = new IndexSearcher(reader);
                        for (Edit edit : edits) {
                            if (!edit.current()) return false;
                            Object doc = edit.old == null ? edit.staged : edit.old;
                            String uid = (String)call(doc, "getUniqueId");
                            if (edit.staged != null && !uid.equals(call(edit.staged, "getUniqueId"))) return false;
                            int hits = matches(verify, doc);
                            if (hits > 1 || (edit.old == null && hits != 0)) return false;
                            if (hits == 1) removals.add(new Term("uid", uid));
                            journal.add(root.toPath().relativize(edit.file.toPath()).toString());
                        }
                    }
                    if (!removals.isEmpty()) writer.deleteDocuments(removals.toArray(new Term[0]));
                    if (additions != 0) writer.addIndexes(staged);
                    check();
                    Path marker = marker(item);
                    // A power loss while writing a pending file must not
                    // leave a truncated journal blocking the old, valid index.
                    Path tmp = Files.createTempFile(marker.getParent(), "folio-", ".tmp");
                    try {
                        Files.write(tmp, journal, StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
                        if (!Files.notExists(marker, LinkOption.NOFOLLOW_LINKS))
                            throw new IOException("发现尚未恢复的增量更新，请重新更新索引。");
                        Files.move(tmp, marker, StandardCopyOption.ATOMIC_MOVE);
                    } finally { Files.deleteIfExists(tmp); }
                    writer.commit();
                }
                // Do not observe a late cancellation between the two commits.
                publish(item, tree, edits);
                Files.delete(marker(item));
            }
            List<File> changed = new ArrayList<>();
            for (Edit edit : edits) changed.add(edit.file);
            changed.addAll(solid);
            // Legacy errors are promoted together by the full pass immediately afterwards.
            if (edits.get(0).recovered == null) solidIndexed = FormatSupport.refresh(item, changed);
            for (Edit edit : edits)
                IndexReuse.remember(edit.file, edit.before, edit.stamp, edit.staged);
            return true;
        }
    }

    boolean apply() throws Exception {
        if (files.isEmpty() || files.size() > MAX_FILES || active.size() != cfg.dirs.size()) return false;
        Map<File, Batch> batches = new LinkedHashMap<>();
        long size = 0;
        for (File root : cfg.dirs) {
            Object item = active.get(root);
            if (item == null || interrupted(item)) return false;
            validateRoot(root);
        }
        try {
            for (File file : files) {
                check();
                Path path = file.toPath();
                if (!path.isAbsolute() || !path.equals(path.normalize()) || cfg.blocked(path.toString())) return false;
                File root = null;
                for (File candidate : cfg.dirs) if (path.startsWith(candidate.toPath())) {
                    if (root != null) return false;
                    root = candidate;
                }
                if (root == null || root.equals(file)) return false;
                Batch batch = batches.get(root);
                if (batch == null) {
                    batch = new Batch(root, active.get(root));
                    if (!batch.tree.isFile()) return false;
                    batches.put(root, batch);
                }
                if (!batch.add(file, requiredFailure)) return false;
                long max = files.size() == 1 && FormatSupport.workbook(file) ? WorkbookReader.MAX_FILE : MAX_INPUT;
                if (file.length() > max - size) return false;
                size += file.length();
            }
        } catch (IOException uncertain) {
            check();
            return false;
        }
        files.clear();
        for (Batch batch : batches.values()) {
            boolean sheets = batch.edits.stream().anyMatch(e -> FormatSupport.workbook(e.file));
            int oldFailures = sheets ? FormatSupport.workbookFailures(batch.item, null, () -> stop) : 0;
            if (!batch.execute()) {
                rootsDone = indexedFiles = 0;
                return false;
            }
            for (Edit edit : batch.edits) {
                files.add(edit.file);
                if (edit.staged != null) indexed.add(edit.file);
                if (edit.old != null && indexWarnings > 0 && (Boolean)call(edit.old, "hasErrors"))
                    indexWarnings--;
            }
            if (sheets) indexWarnings = Math.max(0, indexWarnings +
                    FormatSupport.workbookFailures(batch.item, null, () -> stop) - oldFailures);
            files.addAll(batch.solid);
            indexed.addAll(batch.solidIndexed);
            rootsDone++;
            indexedFiles += count(batch.item);
            check();
        }
        return true;
    }
}
