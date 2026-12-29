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
 * Promote filename-only DocFetcher records in place. The physical path, UID,
 * native field types and file tree never change. Removing/renaming the source
 * is still handled by the normal indexer, with no shadow index to invalidate.
 */
final class FormatSupport extends DeskLibrary {
    private static final String VERSION = "FolioFormat22";
    private static final String FILENAME = "FilenameParser";
    private static final String STAMP = "folio_format";
    private static final Set<String> TYPES = new LinkedHashSet<>(Arrays.asList(
            "ofd", "wps", "wpt", "et", "ett", "dps", "dpt",
            "xmind", "mm", "uot", "uos", "uop", "uof", "zip"));

    static String archiveExclusion() {
        // Keep TrueZIP expansion off. Each ZIP remains one physical document.
        return "(?i).*\\.(rar|7z|tar|tgz|gz|bz2|xz|tbz|tb2|tbz2|"
                + (cfg != null && cfg.archives ? "" : "zip|") + "jar)";
    }

    static String extension(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    static boolean supported(File source) {
        String type = extension(source.getName());
        return TYPES.contains(type) && (!"zip".equals(type) || cfg != null && cfg.archives);
    }

    private static String zipVersion(Config settings) {
        // Never expose previously indexed contents after an exclusion changes,
        // even between the settings save and the next completed directory pass.
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            byte[] fingerprint = hash.digest((settings.include + "\0" + settings.exclude).getBytes(StandardCharsets.UTF_8));
            return VERSION + "Zip" + Base64.getUrlEncoder().withoutPadding().encodeToString(fingerprint);
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static boolean current(String parser) {
        Config settings = cfg;
        return settings != null && settings.archives && zipVersion(settings).equals(parser);
    }

    /** Null denotes an unrelated/disabled format. Never fall back to reading an opaque binary as text. */
    static String extract(File source) throws IOException {
        if (!supported(source)) return null;
        try (FormatBinary binary = new FormatBinary()) {
            return extract(source, binary, null);
        }
    }

    static String extract(File source, FormatBinary binary, BooleanSupplier cancelled) throws IOException {
        return supported(source) ? read(source, binary, cfg, cancelled) : null;
    }

    private static String read(File source, FormatBinary binary, Config settings, BooleanSupplier cancelled) throws IOException {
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
        String result = document.text(source, bytes, settings);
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
        Document doc = new Document();
        add(doc, "UID", old.get("uid"));
        add(doc, "FILENAME", old.get("filename"));
        add(doc, "TYPE", old.get("type"));
        add(doc, "PARSER", body.isEmpty() ? FILENAME : version);
        add(doc, "TITLE", old.get("title"));
        add(doc, "SIZE", Long.parseLong(old.get("size")));
        add(doc, "LAST_MODIFIED", old.get("last_modified"));
        add(doc, "CONTENT", body);
        add(doc, "CONTENT", old.get("filename") + " " + old.get("title"));
        // Unreadable/unsupported formats remain explicitly filename-only. Do not
        // inflate them on every pass; a native update replaces the stamp.
        doc.add(new StoredField(STAMP, version));
        return doc;
    }

    private static final class Pass implements AutoCloseable {
        final Directory live;
        final DirectoryReader reader;
        final IndexSearcher lookup;
        final Bits present;
        final Config settings = cfg;
        final FormatBinary binary = new FormatBinary();
        final String zip = zipVersion(settings);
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
            writer.updateDocument(key, doc);
            if (++updated % 128 == 0 || chars >= 4 * MB) {
                guard();
                check();
                writer.commit();
                chars = 0;
            }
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
                if (!TYPES.contains(type) || uid == null || !uid.startsWith("file://")) continue;
                String version = type.equals("zip") ? zip : VERSION;
                if (version.equals(old.get(STAMP)) || type.equals("zip") && !settings.archives) continue;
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
                String body;
                try {
                    body = read(file, binary, settings, () -> stop);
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
                write(key, replacement(old, body, version));
            }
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

    /** Full updates visit only the extensions' postings. Deltas look up exact changed UIDs. */
    static void refresh(Object item, Collection<File> changes) throws Exception {
        if (changes != null && changes.stream().noneMatch(FormatSupport::supported)) return;
        check();
        File root = (File)call(item, "getCanonicalRootFile");
        if (!cfg.dirs.contains(root)) return;
        String oldStage = stage;
        try (Directory live = (Directory)call(item, "getLuceneDir");
             DirectoryReader reader = DirectoryReader.open(live);
             Pass pass = new Pass(root, live, reader)) {
            if (changes == null) {
                for (String type : TYPES) {
                    if (type.equals("zip") && !cfg.archives) continue;
                    pass.collect("type", type);
                }
            } else {
                for (File file : new LinkedHashSet<>(changes)) if (supported(file))
                    pass.collect("uid", "file://" + file.getPath().replace('\\', '/'));
            }
            pass.finish();
        } finally { stage = oldStage; }
    }
}
