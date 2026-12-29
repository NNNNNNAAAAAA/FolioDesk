// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;

/**
 * Promote filename-only DocFetcher records in place. For RAR and 7z the
 * native indexer cannot disable recursive solid-archive parsing, so these
 * two physical types have separately tagged UIDs in the same Lucene index.
 */
final class FormatSupport extends DeskLibrary {
    private static final String VERSION = "FolioFormat22";
    private static final String FILENAME = "FilenameParser";
    private static final String STAMP = "folio_format";
    private static final String SOLID = "folio_solid";
    private static final String BOOK_ERROR = "folio_book_error";
    private static final Set<String> TYPES = new LinkedHashSet<>(Arrays.asList(
            "ofd", "wps", "wpt", "et", "ett", "dps", "dpt",
            "xmind", "mm", "uot", "uos", "uop", "uof", "zip", "rar", "7z"));

    static boolean isArchive(String extension) {
        return "zip".equalsIgnoreCase(extension) || solid(extension);
    }

    static boolean solid(String extension) {
        return "rar".equalsIgnoreCase(extension) || "7z".equalsIgnoreCase(extension);
    }

    /** Use the full extracted text and the match's UTF-16 offset, before clipping. */
    static String memberHeading(String text, int hit) {
        if (text == null || hit < 0 || hit >= text.length()) return "";
        int marker = text.lastIndexOf("\n\f\n【", hit - 3);
        int start = marker < 0 ? 0 : marker + 3;
        if (text.charAt(start) != '【') return "";
        int end = text.indexOf('\n', start);
        if (end < 0) end = text.length();
        if (end - start < 3 || end - start > 514 || text.charAt(end - 1) != '】') return "";
        String path = text.substring(start + 1, end - 1);
        return FormatDocuments.memberName(path) ? text.substring(start, end) : "";
    }

    static String archiveExclusion() {
        // DocFetcher 1.1.27 calls RarTree/SevenZipTree unconditionally for
        // these two suffixes, even if TrueZIP's extension list is empty.
        return "(?i).*\\.(rar|7z|tar|tgz|gz|bz2|xz|tbz|tb2|tbz2|"
                + (cfg != null && cfg.archives ? "" : "zip|") + "jar)";
    }

    static String extension(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    static boolean supported(File source) {
        String type = extension(source.getName());
        return TYPES.contains(type) && (!isArchive(type) || cfg != null && cfg.archives);
    }

    static boolean workbook(File file) { return "xlsx".equals(extension(file.getName())); }

    static boolean workbookFailure(Object item, File file) throws Exception {
        if (!workbook(file)) return false;
        try (Directory live = (Directory)call(item, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(live)) {
            BooleanQuery.Builder query = new BooleanQuery.Builder();
            query.add(new TermQuery(new Term("uid", uid(file))), BooleanClause.Occur.MUST);
            query.add(new TermQuery(new Term(BOOK_ERROR, "1")), BooleanClause.Occur.MUST);
            return new IndexSearcher(reader).count(query.build()) == 1;
        }
    }

    /** XLSX uses the engine's filename record, including on an unsuccessful
     * second pass. Keep its failure searchable without a second file index. */
    static int workbookFailures(Object item, Collection<File> files, BooleanSupplier cancel) throws Exception {
        File root = (File)call(item, "getCanonicalRootFile");
        int count = 0;
        try (Directory live = (Directory)call(item, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(live)) {
            PostingsEnum ids = MultiFields.getTermDocsEnum(reader, BOOK_ERROR, new BytesRef("1"), PostingsEnum.NONE);
            if (ids == null) return 0;
            Bits present = MultiFields.getLiveDocs(reader);
            for (int id = ids.nextDoc(); id != DocIdSetIterator.NO_MORE_DOCS; id = ids.nextDoc()) {
                if (cancel != null && cancel.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                if (present != null && !present.get(id)) continue;
                Document doc = reader.document(id);
                String key = doc.get("uid");
                if (!FILENAME.equals(doc.get("parser")) || key == null || !key.startsWith("file://")) continue;
                File file = new File(key.substring(7));
                if (!workbook(file) || !key.equals(uid(file)) || !valid(file.getPath()) ||
                        !file.toPath().startsWith(root.toPath())) continue;
                count++;
                if (files != null && files.size() < IndexFailures.LIMIT) files.add(file);
            }
        }
        return count;
    }

    private static String archiveVersion(Config settings) {
        // Never expose previously indexed contents after an exclusion changes,
        // even between the settings save and the next completed directory pass.
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            byte[] fingerprint = hash.digest((settings.include + "\0" + settings.exclude).getBytes(StandardCharsets.UTF_8));
            return "FolioFormat25Archive" + Base64.getUrlEncoder().withoutPadding().encodeToString(fingerprint);
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static boolean current(String parser) {
        Config settings = cfg;
        return settings != null && settings.archives && archiveVersion(settings).equals(parser);
    }

    /** Null denotes an unrelated/disabled format. Never fall back to reading an opaque binary as text. */
    static String extract(File source) throws IOException {
        if (!supported(source)) return null;
        try (FormatBinary binary = new FormatBinary()) {
            return extract(source, binary, null);
        }
    }

    static String extract(File source, FormatBinary binary, BooleanSupplier cancelled) throws IOException {
        return supported(source) ? read(source, binary, cfg, cancelled, null) : null;
    }

    static String read(File source, FormatBinary binary, Config settings, BooleanSupplier cancelled,
                               StringBuilder names) throws IOException {
        if (cancelled != null && cancelled.getAsBoolean()) throw new InterruptedIOException("已停止文档解析");
        if (settings == null || cfg != settings || !canRead(source)) throw new IOException("源文件不可用");
        Path path = source.toPath();
        BasicFileAttributes before = attributes(path);
        if (before.size() <= 0 || before.size() > FormatDocuments.MAX_SOURCE)
            throw new IOException("文档超出格式解析范围");
        byte[] bytes = new byte[(int)before.size()];
        try (DataInputStream in = new DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
            in.readFully(bytes);
            if (in.read() != -1) throw new IOException("读取时文档已变化");
        }
        FormatDocuments document = new FormatDocuments(binary,
                () -> settings != cfg || cancelled != null && cancelled.getAsBoolean());
        String result = "docx".equals(extension(source.getName())) ?
                document.wordBody(bytes) : document.text(source, bytes, settings, names);
        BasicFileAttributes after = attributes(path);
        if (settings != cfg || !canRead(source) || before.size() != after.size() ||
                !before.lastModifiedTime().equals(after.lastModifiedTime()) ||
                !Objects.equals(before.fileKey(), after.fileKey()))
            throw new IOException("读取时文档已变化");
        return result;
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (a.isOther() || !a.isRegularFile() || a.isSymbolicLink()) throw new IOException("文件类型已变化");
        return a;
    }

    private static void add(Document doc, String name, Object value) throws Exception {
        doc.add((IndexableField)call(constant(M + "Fields", name), "create", value));
    }

    /** Use the installed runtime's exact field schema, including the numeric size field. */
    private static Document replacement(Document old, String body, String version) throws Exception {
        return record(old.get("uid"), old.get("filename"), old.get("type"), old.get("title"),
                Long.parseLong(old.get("size")), old.get("last_modified"), body, version);
    }

    private static Document record(String uid, String name, String type, String title, long size,
                                   String modified, String body, String version) throws Exception {
        Document doc = new Document();
        add(doc, "UID", uid);
        add(doc, "FILENAME", name);
        add(doc, "TYPE", type);
        add(doc, "PARSER", body.isEmpty() ? FILENAME : version);
        add(doc, "TITLE", title);
        add(doc, "SIZE", size);
        add(doc, "LAST_MODIFIED", modified);
        add(doc, "CONTENT", body);
        add(doc, "CONTENT", name + " " + title);
        // Unreadable/unsupported formats remain explicitly filename-only. Do not
        // inflate them on every pass; a native update replaces the stamp.
        doc.add(new StoredField(STAMP, version));
        return doc;
    }

    private static String uid(File file) { return "file://" + file.getPath().replace('\\', '/'); }

    static boolean solidRecord(Document doc, File root) {
        String id = doc.get("uid"), name = doc.get("filename"), type = doc.get("type");
        String version = doc.get(STAMP);
        if (!"1".equals(doc.get(SOLID)) || !solid(type) || id == null || !id.startsWith("file://")
                || version == null || !version.startsWith("FolioFormat25Archive")
                || !(version.equals(doc.get("parser")) || FILENAME.equals(doc.get("parser")))) return false;
        try {
            File source = new File(id.substring(7));
            Path path = source.toPath();
            return path.isAbsolute() && path.equals(path.normalize()) && !source.equals(root)
                    && path.startsWith(root.toPath()) && id.equals(uid(source))
                    && source.getName().equals(name) && type.equals(extension(name));
        } catch (InvalidPathException invalid) { return false; }
    }

    private interface StoredArchive { void accept(Document doc, File file) throws Exception; }

    private static void stored(DirectoryReader reader, File root, BooleanSupplier cancel,
                               StoredArchive consumer) throws Exception {
        Bits present = MultiFields.getLiveDocs(reader);
        for (String type : Arrays.asList("rar", "7z")) {
            PostingsEnum ids = MultiFields.getTermDocsEnum(reader, "type", new BytesRef(type), PostingsEnum.NONE);
            if (ids == null) continue;
            for (int id = ids.nextDoc(); id != DocIdSetIterator.NO_MORE_DOCS; id = ids.nextDoc()) {
                if (cancel.getAsBoolean()) throw new InterruptedIOException("已停止读取压缩包目录");
                if (present != null && !present.get(id)) continue;
                Document doc = reader.document(id);
                if (solidRecord(doc, root)) consumer.accept(doc, new File(doc.get("uid").substring(7)));
            }
        }
    }

    static void archiveIds(DirectoryReader reader, File root, Collection<String> ids,
                           BooleanSupplier cancel) throws Exception {
        stored(reader, root, cancel, (doc, file) -> ids.add(doc.get("uid")));
    }

    static void archivePaths(Object item, Collection<String> paths, BooleanSupplier cancel) throws Exception {
        Config settings = cfg;
        if (settings == null || !settings.archives) return;
        File root = (File)call(item, "getCanonicalRootFile");
        if (!settings.dirs.contains(root)) return;
        String version = archiveVersion(settings);
        try (Directory live = (Directory)call(item, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(live)) {
            stored(reader, root, cancel, (doc, file) -> {
                if (settings == cfg && (version.equals(doc.get(STAMP)) || (version + "Retry").equals(doc.get(STAMP)))
                        && valid(file.getPath()))
                    paths.add(file.getPath());
            });
        }
    }

    private static final class Pass implements AutoCloseable {
        final Directory live;
        final DirectoryReader reader;
        final IndexSearcher lookup;
        final Bits present;
        final Config settings = cfg;
        final FormatBinary binary = new FormatBinary();
        final String archive = archiveVersion(settings);
        final File root;
        IndexWriter writer;
        int updated;
        long chars;

        Pass(File root, Directory live, DirectoryReader reader) {
            this.root = root;
            this.live = live;
            this.reader = reader;
            this.lookup = new IndexSearcher(reader);
            present = MultiFields.getLiveDocs(reader);
        }

        private void write(Term key, Document doc) throws Exception {
            replace(key, doc);
            checkpoint();
        }

        private void replace(Term key, Document doc) throws Exception {
            check();
            if (writer == null) {
                guard();
                check();
                Analyzer analyzer = (Analyzer)call(cls(M + "IndexRegistry"), "getAnalyzer");
                IndexWriterConfig policy = new IndexWriterConfig(analyzer)
                    .setOpenMode(IndexWriterConfig.OpenMode.APPEND).setRAMBufferSizeMB(8).setCommitOnClose(false);
                writer = new IndexWriter(live, policy);
                if (!reader.isCurrent()) throw new IOException("索引已变化，请重新更新");
            }
            if (settings != cfg) throw new IOException("目录规则已变化，请重新更新");
            if (doc == null) writer.deleteDocuments(key);
            else writer.updateDocument(key, doc);
        }

        private void checkpoint() throws IOException {
            if (++updated % 128 == 0 || chars >= 4 * MB) {
                guard();
                check();
                writer.commit();
                chars = 0;
            }
        }

        private void stream(Term key, Document old, File file, long length, long modified) throws Exception {
            BasicFileAttributes before = attributes(file.toPath());
            if (!canRead(file) || length != before.size() || modified != before.lastModifiedTime().toMillis()) return;
            try (Reader text = WorkbookReader.open(file, () -> stop || settings != cfg)) {
                Document doc = replacement(old, "", OfficeRecovery.BOOK);
                doc.removeFields("parser");
                doc.removeFields("content");
                add(doc, "PARSER", text instanceof StringReader ? OfficeRecovery.WEB : OfficeRecovery.BOOK);
                doc.add(new org.apache.lucene.document.TextField("content", text));
                add(doc, "CONTENT", old.get("filename") + " " + old.get("title"));
                replace(key, doc);
            } catch (WorkbookReader.Invalid bad) {
                check();
                Document warning = replacement(old, "", OfficeRecovery.BOOK);
                warning.add(new org.apache.lucene.document.StringField(BOOK_ERROR, "1",
                        org.apache.lucene.document.Field.Store.NO));
                replace(key, warning);
            }
            BasicFileAttributes after = attributes(file.toPath());
            if (length != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime()) ||
                    !Objects.equals(before.fileKey(), after.fileKey()) || !canRead(file))
                throw new IOException("读取时表格已变化，请重新更新");
            // A stream is consumed inside updateDocument. Check the source
            // identity before allowing the batch to become visible.
            if (length >= 4 * MB) chars = 4 * MB;
            checkpoint();
        }

        void collect(String field, String value) throws Exception {
            PostingsEnum ids = MultiFields.getTermDocsEnum(reader, field, new BytesRef(value), PostingsEnum.NONE);
            if (ids == null) return;
            int visited = 0;
            for (int id = ids.nextDoc(); id != DocIdSetIterator.NO_MORE_DOCS; id = ids.nextDoc()) {
                if ((++visited & 127) == 0) IndexThrottle.poll();
                check();
                if (present != null && !present.get(id)) continue;
                Document old = reader.document(id);
                String type = old.get("type"), uid = old.get("uid");
                boolean book = "xlsx".equals(type);
                if ((!book && !TYPES.contains(type)) || uid == null || !uid.startsWith("file://")) continue;
                String version = book ? OfficeRecovery.BOOK : isArchive(type) ? archive : VERSION;
                if (version.equals(old.get(STAMP)) || isArchive(type) && !settings.archives) continue;
                String previous = old.get("parser");
                if (!FILENAME.equals(previous) && (previous == null || !previous.startsWith("FolioFormat"))) continue;
                File file = new File(uid.substring(7));
                if (!file.toPath().startsWith(root.toPath()) || !file.getName().equals(old.get("filename")) ||
                        !extension(file.getName()).equals(type) || old.get("title") == null ||
                        !valid(file.getPath())) continue;
                Term key = new Term("uid", uid);
                if (lookup.search(new TermQuery(key), 2).totalHits != 1) continue;
                long length = Long.parseLong(old.get("size")), modified = Long.parseLong(old.get("last_modified"));
                if (modified != file.lastModified() || length != file.length()) continue;
                stage = "正在补充文档正文  ·  " + (updated + 1);
                IndexThrottle.poll();
                check();
                if (book) {
                    stream(key, old, file, length, modified);
                    continue;
                }
                String body;
                StringBuilder names = new StringBuilder();
                try {
                    body = read(file, binary, settings, () -> stop, names);
                } catch (InterruptedIOException cancelled) {
                    throw cancelled;
                } catch (FormatDocuments.Retry | FileSystemException | FileNotFoundException temporarilyUnavailable) {
                    // Preserve the unstamped filename record for a later retry.
                    check();
                    continue;
                } catch (IOException | IllegalArgumentException unsupported) {
                    check();
                    body = "";
                }
                check();
                if (length != file.length() || modified != file.lastModified()) continue;
                chars += body.length();
                Document replacement = replacement(old, body, version);
                if (!body.isEmpty() && names.length() != 0) add(replacement, "CONTENT", names.toString());
                write(key, replacement);
            }
        }

        private boolean eligible(File file) {
            Path path = file.toPath();
            if (!settings.archives || !solid(extension(file.getName())) || !valid(file.getPath())
                    || !path.startsWith(root.toPath())) return false;
            Path relative = root.toPath().relativize(path);
            if (relative.getNameCount() > 128) return false;
            for (Path part : relative) {
                String name = part.toString();
                if (".git".equalsIgnoreCase(name) || ".svn".equalsIgnoreCase(name)) return false;
            }
            try {
                attributes(path);
                return path.toRealPath().toString().equals(path.toString());
            } catch (IOException unavailable) { return false; }
        }

        /** A solid archive is one tagged Lucene record, never a native archive folder. */
        boolean sync(File file, boolean force) throws Exception {
            check();
            Term key = new Term("uid", uid(file));
            TopDocs matches = lookup.search(new TermQuery(key), 2);
            Document old = matches.totalHits == 0 ? null : reader.document(matches.scoreDocs[0].doc);
            if (matches.totalHits > 1 || old != null && !solidRecord(old, root))
                throw new IOException("压缩包索引标识冲突，请检查并修复索引");
            if (!eligible(file)) {
                if (old != null) write(key, null);
                return false;
            }
            BasicFileAttributes before = attributes(file.toPath());
            long length = before.size();
            String modified = Long.toString(before.lastModifiedTime().toMillis());
            if (!force && old != null && archive.equals(old.get(STAMP)) && modified.equals(old.get("last_modified"))
                    && Long.toString(length).equals(old.get("size"))) return true;
            stage = "正在读取压缩包  ·  " + (updated + 1);
            IndexThrottle.poll();
            String body, version = archive;
            StringBuilder names = new StringBuilder();
            try {
                body = read(file, binary, settings, () -> stop, names);
            } catch (InterruptedIOException cancelled) {
                throw cancelled;
            } catch (FormatDocuments.Retry | FileSystemException | FileNotFoundException retry) {
                body = "";
                version += "Retry";
            } catch (IOException | IllegalArgumentException unsupported) {
                body = "";
            }
            check();
            BasicFileAttributes after = attributes(file.toPath());
            if (after.size() != length || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey()) || !eligible(file))
                throw new IOException("读取时压缩包已变化，请重新更新");
            String name = file.getName();
            int dot = name.lastIndexOf('.');
            String title = dot > 0 ? name.substring(0, dot) : name;
            Document doc = record(key.text(), name, extension(name), title, length, modified, body, version);
            if (!body.isEmpty() && names.length() != 0) add(doc, "CONTENT", names.toString());
            doc.add(new StoredField(SOLID, "1"));
            chars += body.length();
            write(key, doc);
            return true;
        }

        void reconcile() throws Exception {
            stored(reader, root, () -> stop, (doc, file) -> {
                if (!eligible(file)) write(new Term("uid", doc.get("uid")), null);
            });
            if (!settings.archives || settings.allow != null && !settings.allow.matcher("a.rar").matches()
                    && !settings.allow.matcher("a.7z").matches()) return;
            stage = "正在检查压缩包";
            Files.walkFileTree(root.toPath(), Collections.emptySet(), 128, new SimpleFileVisitor<Path>() {
                int visited;
                private void poll() throws IOException {
                    if (++visited > 2_000_000) throw new IOException("压缩包目录检查超过 200 万项，请缩小检索范围");
                    if ((visited & 127) == 0) IndexThrottle.poll();
                    check();
                }

                @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes a) throws IOException {
                    poll();
                    String name = path.getFileName() == null ? "" : path.getFileName().toString();
                    if (a.isOther() || a.isSymbolicLink() || settings.blocked(path.toString())
                            || ".git".equalsIgnoreCase(name) || ".svn".equalsIgnoreCase(name)
                            || !path.toRealPath().equals(path))
                        return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path path, BasicFileAttributes a) throws IOException {
                    poll();
                    if (a.isRegularFile() && !a.isOther() && !a.isSymbolicLink()
                            && solid(extension(path.getFileName().toString())) && settings.accepts(path.toString())) {
                        try { sync(path.toFile(), false); }
                        catch (IOException problem) { throw problem; }
                        catch (Exception problem) { throw new IOException("无法更新压缩包索引", problem); }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path path, IOException error) throws IOException {
                    poll();
                    if (path.equals(root.toPath())) throw error;
                    return FileVisitResult.CONTINUE;
                }
            });
        }

        void finish() throws IOException {
            if (writer == null) return;
            guard();
            check();
            if (settings != cfg) throw new IOException("目录规则已变化，请重新更新");
            writer.commit();
        }

        @Override public void close() throws IOException {
            binary.close();
            if (writer != null) writer.close();
        }
    }

    /** Return the physical solid archives present after an exact-UID delta. */
    static Set<File> refresh(Object item, Collection<File> changes) throws Exception {
        Set<File> indexed = new LinkedHashSet<>();
        if (changes != null && changes.stream().noneMatch(f -> supported(f) || workbook(f) || solid(extension(f.getName())))) return indexed;
        check();
        File root = (File)call(item, "getCanonicalRootFile");
        if (!cfg.dirs.contains(root)) return indexed;
        String oldStage = stage;
        try (Directory live = (Directory)call(item, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(live);
             Pass pass = new Pass(root, live, reader)) {
            if (changes == null) {
                pass.collect("type", "xlsx");
                for (String type : TYPES) {
                    if (solid(type) || isArchive(type) && !cfg.archives) continue;
                    pass.collect("type", type);
                }
                pass.reconcile();
            } else {
                for (File file : new LinkedHashSet<>(changes)) {
                    if (solid(extension(file.getName()))) {
                        if (pass.sync(file, true)) indexed.add(file);
                    } else if (supported(file) || workbook(file)) pass.collect("uid", uid(file));
                }
            }
            pass.finish();
        } finally { stage = oldStage; }
        return indexed;
    }
}
