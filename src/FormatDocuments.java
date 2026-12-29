// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

/**
 * Read-only document packages. No child path is resolved on the host. A
 * single budget covers the outer container plus any Office documents in it.
 */
final class FormatDocuments {
    static final int MAX_SOURCE = 16 << 20;
    static final int MAX_MEMBER = 8 << 20;
    static final int MAX_CHARS = 1 << 20;
    static final int MAX_EXPANDED = 32 << 20;
    static final int MAX_ENTRIES = 1024;
    private static final int MAX_DOCS = 64;
    private static final Charset CHINESE = Charset.forName("GB18030");
    private static final Set<String> INNER = new HashSet<>(Arrays.asList(
            "txt", "md", "log", "csv", "tsv", "rtf", "pdf",
            "doc", "docx", "docm", "xls", "xlsx", "xlsm", "ppt", "pptx", "pptm",
            "odt", "ods", "odp", "ofd", "wps", "wpt", "et", "ett", "dps", "dpt",
            "uof", "uop", "uos", "uot", "mm", "xmind"));

    static final class Limit extends IOException {
        private static final long serialVersionUID = 1L;
        Limit() { super("超过文档解析安全上限"); }
    }

    static final class Retry extends IOException {
        private static final long serialVersionUID = 1L;
        Retry() { super("读取超时，下一次更新将重试"); }
        Retry(Throwable cause) { super("文档读取器暂时不可用", cause); }
    }

    private final FormatBinary binary;
    private final BooleanSupplier cancelled;
    private long deadline = System.nanoTime() + 12_000_000_000L;
    private boolean startupAllowance;
    private final StringBuilder output = new StringBuilder();
    private final byte[] buffer = new byte[16384];
    private int expanded, entries, docs;

    FormatDocuments(FormatBinary binary, BooleanSupplier cancelled) {
        this.binary = binary;
        this.cancelled = cancelled;
    }

    void check() throws IOException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
            throw new InterruptedIOException("已停止文档解析");
        if (System.nanoTime() - deadline >= 0) throw new Retry();
    }

    private void prepareReader(String kind) throws IOException {
        check();
        // Font discovery and the first POI load can be slow on a busy machine.
        // Grant at most one extension per outer file, only for a cold parser.
        if (!startupAllowance && binary.cold(kind)) {
            startupAllowance = true;
            deadline += 18_000_000_000L;
        }
    }

    private String embedded(String kind, byte[] input) throws IOException {
        prepareReader(kind);
        return binary.text(kind, input, this::check);
    }

    void append(String value) throws IOException {
        if (value.length() > MAX_CHARS - output.length()) throw new Limit();
        output.append(value);
    }

    void line() throws IOException {
        if (output.length() > 0 && output.charAt(output.length() - 1) != '\n') append("\n");
    }

    String text(File source, byte[] bytes, DeskStart.Config settings) throws IOException {
        return text(source, bytes, settings, null);
    }

    String text(File source, byte[] bytes, DeskStart.Config settings, StringBuilder names) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_SOURCE) throw new Limit();
        String type = FormatSupport.extension(source.getName());
        if (FormatSupport.isArchive(type)) {
            if (!settings.archives) throw new IOException("压缩包检索未开启");
            Entry readMember = (name, data) -> {
                String ext = FormatSupport.extension(name);
                if (!INNER.contains(ext) || settings.blocked(source.getPath() + "/" + name)) return;
                if (++docs > MAX_DOCS) throw new Limit();
                int start = output.length();
                line();
                if (start > 0) append("\f\n");
                append("【" + name + "】\n");
                int heading = output.length();
                try {
                    document(ext, data);
                    if (output.length() == heading) output.setLength(start);
                    else {
                        // Reserve the page break for genuine member boundaries.
                        // A heading-like line in a document cannot impersonate
                        // another member when a preview starts deep in the text.
                        for (int i = heading; i < output.length(); i++)
                            if (output.charAt(i) == '\f') output.setCharAt(i, '\n');
                        // Lucene can keep a dotted filename as a single token.
                        // Index the successful member's stem separately, while
                        // preserving the exact relative path in the preview.
                        int first = name.lastIndexOf('/') + 1, dot = name.lastIndexOf('.');
                        if (names != null && first < dot) names.append(name, first, dot).append(' ');
                    }
                } catch (Limit | Retry | InterruptedIOException stop) {
                    throw stop;
                } catch (IOException | IllegalArgumentException unsupported) {
                    // One damaged or unsupported member cannot hide its siblings.
                    output.setLength(start);
                }
            };
            if (type.equals("zip")) unpack(bytes, readMember);
            else {
                prepareReader(type);
                FormatArchive.read(type, bytes, binary, this, readMember);
            }
        } else {
            document(type, bytes);
        }
        check();
        return output.toString().trim();
    }

    /** Fallback for rejected package properties. Require an actual Word body
     * and do not treat unrelated XML, comments or embedded objects as text. */
    String wordBody(byte[] data) throws IOException {
        boolean[] found = new boolean[2];
        unpack(data, (path, xml) -> {
            String name = path.toLowerCase(Locale.ROOT);
            if ("[content_types].xml".equals(name)) found[0] = true;
            if ("word/document.xml".equals(name)) {
                if (found[1]) throw bad();
                int start = output.length();
                FormatXml.read(xml, FormatXml.Kind.WORD, this);
                found[1] = output.length() > start;
                line();
            } else if (name.matches("word/(header[0-9]*|footer[0-9]*|footnotes|endnotes)\\.xml")) {
                FormatXml.read(xml, FormatXml.Kind.OFFICE, this);
                line();
            }
        });
        if (!found[0] || !found[1]) throw bad();
        return output.toString().trim();
    }

    private void document(String ext, byte[] data) throws IOException {
        check();
        if (data.length == 0) return;
        if (ext.matches("txt|md|log|csv|tsv")) {
            append(decode(data));
        } else if (ext.equals("pdf")) {
            if (startsWith(data, "%PDF-")) append(embedded("pdf", data));
        } else if (ext.equals("mm")) {
            FormatXml.read(data, FormatXml.Kind.MIND, this);
        } else if (startsWith(data, "PK\u0003\u0004")) {
            if (ext.equals("ofd")) {
                FormatOfd ofd = new FormatOfd(this);
                unpack(data, ofd::collect);
                ofd.read();
            } else if (ext.equals("xmind")) {
                unpack(data, (path, content) -> {
                    if ("content.json".equalsIgnoreCase(path)) FormatXml.xmind(content, this);
                    if ("content.xml".equalsIgnoreCase(path)) FormatXml.read(content, FormatXml.Kind.MIND, this);
                });
            } else if (!ext.equals("rtf")) {
                FormatWorkbook sheets = new FormatWorkbook(this);
                unpack(data, (path, xml) -> office(path, xml, sheets));
                sheets.read();
            }
        } else if (ext.matches("wps|wpt|et|ett|dps|dpt|doc|xls|ppt|rtf|uof|uot|uos|uop")) {
            if (startsWith(data, "{\\rtf")) {
                append(embedded("rtf", data));
            } else if (startsWith(data, "\u00d0\u00cf\u0011\u00e0\u00a1\u00b1\u001a\u00e1")) {
                // Binary WPS-compatible Word / Excel / PowerPoint files.
                String kind = ext.matches("et|ett|xls") ? "xls" : ext.matches("dps|dpt|ppt") ? "ppt" : "doc";
                append(embedded(kind, data));
            } else if (looksXml(data)) {
                FormatXml.read(data, FormatXml.Kind.UOF, this);
            } else if (ext.matches("wps|wpt|et|ett|dps|dpt")) {
                append(decode(data));
            }
        }
        check();
    }

    private void office(String path, byte[] data, FormatWorkbook sheets) throws IOException {
        String name = path.toLowerCase(Locale.ROOT);
        if (name.equals("content.xml") || name.equals("uof.xml")) {
            FormatXml.read(data, FormatXml.Kind.UOF, this);
        } else if (name.matches("word/(document|header[0-9]*|footer[0-9]*|footnotes|endnotes)\\.xml")
                || name.matches("ppt/(slides/slide|notesslides/notesslide)[0-9]+\\.xml")) {
            FormatXml.read(data, FormatXml.Kind.OFFICE, this);
        } else if (name.startsWith("xl/")) {
            sheets.collect(name, data);
        } else return;
        line();
    }

    private static boolean startsWith(byte[] data, String signature) {
        if (data.length < signature.length()) return false;
        for (int i = 0; i < signature.length(); i++)
            if ((data[i] & 255) != signature.charAt(i)) return false;
        return true;
    }

    private static boolean looksXml(byte[] bytes) {
        int i = startsWith(bytes, "\u00ef\u00bb\u00bf") ? 3 : 0;
        while (i < bytes.length && (bytes[i] == 9 || bytes[i] == 10 || bytes[i] == 13 || bytes[i] == 32)) i++;
        return i < bytes.length && bytes[i] == '<' || startsWith(bytes, "\u00ff\u00fe<\0") ||
                startsWith(bytes, "\u00fe\u00ff\0<");
    }

    private static String decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_CHARS * 4) throw new Limit();
        boolean bom = startsWith(bytes, "\u00fe\u00ff") || startsWith(bytes, "\u00ff\u00fe");
        Charset cs = bom ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8;
        String s;
        try { s = cs.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException other) {
            if (bom) throw other;
            s = CHINESE.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 && c != '\t' && c != '\n' && c != '\r' && c != '\f')
                throw new IOException("非纯文本文档");
        }
        return s.startsWith("\ufeff") ? s.substring(1) : s;
    }

    interface Entry { void read(String path, byte[] data) throws IOException; }

    void reserveMember(long size) throws IOException {
        check();
        if (++entries > MAX_ENTRIES || size < 0 || size > MAX_MEMBER || size > MAX_EXPANDED - expanded)
            throw new Limit();
        expanded += (int)size;
    }

    private static int u16(byte[] data, int offset) {
        return (data[offset] & 255) | ((data[offset + 1] & 255) << 8);
    }

    private static long u32(byte[] data, int offset) {
        return u16(data, offset) | ((long)u16(data, offset + 2) << 16);
    }

    static String safePath(String raw) throws IOException {
        String path = raw.replace('\\', '/');
        if (path.length() == 0 || path.length() > 512 || path.startsWith("/") || path.contains(":")
                || path.contains("//") || path.chars().anyMatch(x -> x < 32 || x == 127)) throw bad();
        for (String part : path.split("/"))
            if (part.equals(".") || part.equals("..") || part.endsWith(".") || part.endsWith(" ")) throw bad();
        return path;
    }

    static boolean memberName(String name) {
        try { return safePath(name).equals(name) && INNER.contains(FormatSupport.extension(name)); }
        catch (IOException badPath) { return false; }
    }

    static IOException bad() { return new IOException("文档包目录异常或已加密"); }

    /**
     * Validate the central directory before reading local records. This also
     * rejects hidden/deleted members left behind in a rewritten container.
     * ZIP64, split, encrypted and symlink entries are deliberately unsupported.
     */
    private static final class Directory {
        final Map<String, Integer> offsets = new HashMap<>();
        Charset charset = StandardCharsets.UTF_8;
        Directory(byte[] data, FormatDocuments budget) throws IOException {
            int end = data.length - 22;
            while (end >= 0 && end >= data.length - 65557) {
                if (u32(data, end) == 0x06054b50L && end + 22 + u16(data, end + 20) == data.length) break;
                end--;
            }
            if (end < 0 || end < data.length - 65557 || u32(data, end + 4) != 0 ||
                    u16(data, end + 8) != u16(data, end + 10)) throw bad();
            int count = u16(data, end + 10);
            if (count > MAX_ENTRIES - budget.entries) throw new Limit();
            budget.entries += count;
            if (u32(data, end + 16) + u32(data, end + 12) != end) throw bad();
            int pos = (int)u32(data, end + 16);
            int central = pos;
            TreeMap<Integer, Integer> ranges = new TreeMap<>();
            long planned = budget.expanded;
            Set<String> paths = new HashSet<>();
            for (int i = 0; i < count; i++) {
                if (pos > end - 46 || u32(data, pos) != 0x02014b50L) throw bad();
                int flags = u16(data, pos + 8);
                int method = u16(data, pos + 10);
                int n = u16(data, pos + 28);
                int next = pos + 46 + n + u16(data, pos + 30) + u16(data, pos + 32);
                if ((flags & 0x2041) != 0 || (method != ZipEntry.STORED && method != ZipEntry.DEFLATED)
                        || n == 0 || n > 2048 || next > end || u16(data, pos + 34) != 0 ||
                        (u16(data, pos + 40) & 0xf000) == 0xa000) throw bad();
                long compressed = u32(data, pos + 20), size = u32(data, pos + 24);
                if (size > MAX_MEMBER || (planned += size) > MAX_EXPANDED ||
                        size > 65536 + compressed * 200L) throw new Limit();
                long at = u32(data, pos + 42);
                if (at + 30 + n > central) throw bad();
                int local = (int)at;
                long last = at + 30 + n + u16(data, local + 28) + compressed;
                if (last > central || u32(data, local) != 0x04034b50L ||
                        flags != u16(data, local + 6) || method != u16(data, local + 8) ||
                        n != u16(data, local + 26) || (flags & 8) == 0 &&
                        (u32(data, local + 14) != u32(data, pos + 16) ||
                         u32(data, local + 18) != compressed || u32(data, local + 22) != size)) throw bad();
                for (int j = 0; j < n; j++)
                    if (data[pos + 46 + j] != data[local + 30 + j]) throw bad();
                Map.Entry<Integer, Integer> before = ranges.floorEntry(local);
                Integer after = ranges.ceilingKey(local);
                if (before != null && before.getValue() > local || after != null && last > after) throw bad();
                ranges.put(local, (int)last);
                String raw;
                try {
                    raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data, pos + 46, n)).toString();
                } catch (CharacterCodingException legacy) {
                    if ((flags & 2048) != 0) throw bad();
                    charset = CHINESE;
                    raw = charset.newDecoder().decode(ByteBuffer.wrap(data, pos + 46, n)).toString();
                }
                String path = safePath(raw);
                if (!paths.add(path.toLowerCase(Locale.ROOT))) throw bad();
                offsets.put(path, pos);
                pos = next;
            }
            if (pos != end) throw bad();
        }
    }

    private void unpack(byte[] data, Entry consumer) throws IOException {
        check();
        Directory cd = new Directory(data, this);
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data), cd.charset)) {
            ZipEntry member;
            while ((member = zip.getNextEntry()) != null) {
                check();
                String path = safePath(member.getName());
                Integer pos = cd.offsets.remove(path);
                if (pos == null || member.getMethod() != u16(data, pos + 10)) throw bad();
                int size = (int)u32(data, pos + 24);
                if (size > MAX_EXPANDED - expanded) throw new Limit();
                byte[] bytes = new byte[size];
                int offset = 0;
                for (int n; (n = zip.read(buffer)) != -1;) {
                    check();
                    if (n > size - offset || n > MAX_EXPANDED - expanded) throw new Limit();
                    System.arraycopy(buffer, 0, bytes, offset, n);
                    offset += n;
                    expanded += n;
                }
                if (offset != size || member.getCompressedSize() != u32(data, pos + 20) ||
                        member.getCrc() != u32(data, pos + 16)) throw bad();
                if (!member.isDirectory() && size > 0) consumer.read(path, bytes);
            }
            if (!cd.offsets.isEmpty()) throw bad();
        } catch (IllegalArgumentException ex) { throw bad(); }
    }
}
