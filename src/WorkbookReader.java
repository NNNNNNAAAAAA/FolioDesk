// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import java.util.zip.*;
import javax.xml.stream.*;

/**
 * A pull reader: Lucene requests a small window of cell values, never a workbook
 * object model, an entire sheet XML, a temporary extraction or a giant String.
 * The only table retained across sheets is the bounded shared string dictionary.
 */
final class WorkbookReader extends Reader {
    static final int MAX_FILE = 64 << 20;
    private static final int MIB = 1 << 20;
    private static final int MAX_CELL = 131072;
    private static final int MAX_TEXT = 128 * MIB;
    private static final int BLOCK = 32768;
    private static final String MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String STRICT = "http://purl.oclc.org/ooxml/spreadsheetml/main";

    static final class Invalid extends IOException {
        Invalid() { super("表格内容不完整或超出安全读取限制"); }
        Invalid(Throwable cause) { super("无法读取表格正文", cause); }
    }

    private final ZipFile zip;
    private final BooleanSupplier cancel;
    private final XMLInputFactory factory;
    private final Map<String, ZipEntry> parts = new HashMap<>();
    private final List<String> dictionary = new ArrayList<>();
    private final List<String[]> sheets = new ArrayList<>();
    private final StringBuilder buffer = new StringBuilder(BLOCK + 1024);
    private final StringBuilder cell = new StringBuilder();
    private CheckedPart input;
    private XMLStreamReader xml;
    private int index, offset, depth, events, emitted, cells, valueDepth, itemDepth, phonetic, rowDepth;
    private boolean closed, shared, rowStarted, dataFound, inRows;
    private String type;
    private int style;
    private final RichWorkbook.NumberStyles numbers = new RichWorkbook.NumberStyles();
    private long expanded;
    private final long started = System.nanoTime();

    static Reader open(File file, BooleanSupplier cancel) throws IOException {
        if (file.length() < 4 || file.length() > MAX_FILE) throw new Invalid();
        try (InputStream in = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (in.read() != 'P' || in.read() != 'K')
                return new StringReader(OfficeRecovery.html(file, cancel));
        }
        try {
            return new WorkbookReader(file, cancel);
        } catch (ZipException | IllegalArgumentException bad) { throw new Invalid(bad); }
    }

    private WorkbookReader(File file, BooleanSupplier cancel) throws IOException {
        this.cancel = cancel;
        check();
        factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, false);
        factory.setXMLResolver((a, b, c, d) -> { throw new XMLStreamException("外部资源不可用"); });
        checkDirectory(file);
        zip = new ZipFile(file);
        boolean ready = false;
        try {
            if (zip.size() > 8192) throw new Invalid();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String key = entry.getName().toLowerCase(Locale.ROOT);
                if (key.length() > 512 || parts.put(key, entry) != null) throw new Invalid();
            }
            if (!parts.containsKey("[content_types].xml")) throw new Invalid();
            readDirectory();
            if (parts.containsKey("xl/styles.xml")) readStyles();
            if (parts.containsKey("xl/sharedstrings.xml")) readStrings();
            ready = true;
        } catch (XMLStreamException bad) {
            throw failure(bad);
        } finally {
            if (!ready) close();
        }
    }

    // ZipFile allocates the central directory during construction. Bound it
    // before opening, even for an archive full of tiny, unused members.
    private static void checkDirectory(File file) throws IOException {
        try (java.nio.channels.SeekableByteChannel channel = Files.newByteChannel(file.toPath(),
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long length = channel.size();
            if (length > MAX_FILE || length < 22) throw new Invalid();
            int size = (int)Math.min(length, 65557);
            java.nio.ByteBuffer tail = java.nio.ByteBuffer.allocate(size).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            channel.position(length - size);
            while (tail.hasRemaining()) if (channel.read(tail) <= 0) throw new Invalid();
            for (int i = size - 22; i >= 0; i--) {
                if (tail.getInt(i) != 0x06054b50 || i + 22 + (tail.getShort(i + 20) & 65535) != size) continue;
                int entries = tail.getShort(i + 10) & 65535;
                int bytes = tail.getInt(i + 12), offset = tail.getInt(i + 16);
                if (tail.getInt(i + 4) != 0 || entries != (tail.getShort(i + 8) & 65535) ||
                        entries < 1 || entries > 8192 || bytes < entries * 46 || bytes > 4 * MIB ||
                        offset < 0 || (long)offset + bytes != length - size + i) throw new Invalid();
                return;
            }
        }
        throw new Invalid();
    }

    private void check() throws IOException {
        if (Thread.currentThread().isInterrupted() || cancel != null && cancel.getAsBoolean())
            throw new InterruptedIOException("已停止表格解析");
        if (System.nanoTime() - started > 480_000_000_000L) throw new Invalid();
        IndexThrottle.poll();
    }

    private IOException failure(XMLStreamException problem) throws IOException {
        check();
        Throwable inner = problem.getNestedException();
        return inner instanceof InterruptedIOException ? (IOException)inner : new Invalid(problem);
    }

    // Central directory hints alone cannot enforce an expansion bound. Check
    // actual output, declared length and CRC for each consumed part as well.
    private final class CheckedPart extends FilterInputStream {
        final ZipEntry part;
        final CRC32 crc = new CRC32();
        long bytes;
        CheckedPart(ZipEntry part) throws IOException { super(zip.getInputStream(part)); this.part = part; }
        private void charge(int n) throws IOException {
            bytes += n;
            if (bytes > part.getSize() || (expanded += n) > 640L * MIB) throw new Invalid();
            if ((bytes & 65535) < n) check();
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) { charge(n); crc.update(b, off, n); }
            return n;
        }
        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) { charge(1); crc.update(b); }
            return b;
        }
        void verify() throws IOException {
            if (bytes != part.getSize() || crc.getValue() != part.getCrc()) throw new Invalid();
        }
    }

    private void start(String path, int max) throws IOException, XMLStreamException {
        check();
        ZipEntry entry = parts.get(path);
        if (entry == null || entry.getSize() <= 0 || entry.getSize() > max || entry.getCompressedSize() < 0 ||
                entry.getSize() > Math.max(8L * MIB, entry.getCompressedSize() * 250L)) throw new Invalid();
        input = new CheckedPart(entry);
        xml = factory.createXMLStreamReader(input);
        depth = valueDepth = itemDepth = phonetic = rowDepth = 0;
    }

    private int next() throws IOException, XMLStreamException {
        if ((++events & 8191) == 0) check();
        if (events > 120_000_000) throw new Invalid();
        int e = xml.next();
        if (e == XMLStreamConstants.START_ELEMENT) {
            if (++depth > 96 || xml.getAttributeCount() > 128 || xml.getNamespaceCount() > 64) throw new Invalid();
        } else if (e == XMLStreamConstants.END_ELEMENT) depth--;
        else if (e == XMLStreamConstants.DTD || e == XMLStreamConstants.ENTITY_REFERENCE) throw new Invalid();
        return e;
    }

    private void finish() throws IOException, XMLStreamException {
        if (depth != 0) throw new Invalid();
        input.verify();
        xml.close();
        xml = null;
        input.close();
        input = null;
    }

    private boolean main() {
        String ns = xml.getNamespaceURI();
        return MAIN.equals(ns) || STRICT.equals(ns);
    }

    private String attribute(String name) throws IOException {
        String value = xml.getAttributeValue(null, name);
        if (value == null || value.length() > 512) throw new Invalid();
        return value;
    }

    // Resolve only direct, local worksheet relationships listed in the workbook.
    // Orphaned parts, external targets, macros and cached links are never visited.
    private void readDirectory() throws IOException, XMLStreamException {
        Map<String, String> local = new HashMap<>();
        start("xl/_rels/workbook.xml.rels", 2 * MIB);
        while (xml.hasNext()) {
            if (next() != XMLStreamConstants.START_ELEMENT || !"Relationship".equals(xml.getLocalName())) continue;
            if (!attribute("Type").endsWith("/worksheet") ||
                    "External".equalsIgnoreCase(xml.getAttributeValue(null, "TargetMode"))) continue;
            String path = attribute("Target").replace('\\', '/').toLowerCase(Locale.ROOT);
            if (path.startsWith("/xl/")) path = path.substring(4);
            if (!path.matches("worksheets/[^/:]+\\.xml") || !parts.containsKey("xl/" + path) ||
                    local.put(attribute("Id"), "xl/" + path) != null) throw new Invalid();
        }
        finish();
        start("xl/workbook.xml", 4 * MIB);
        Set<String> seen = new HashSet<>();
        while (xml.hasNext()) {
            if (next() != XMLStreamConstants.START_ELEMENT || !main()) continue;
            if ("workbookPr".equals(xml.getLocalName())) {
                String dates = xml.getAttributeValue(null, "date1904");
                numbers.date1904 = "1".equals(dates) || "true".equalsIgnoreCase(dates);
            }
            if (!"sheet".equals(xml.getLocalName())) continue;
            String id = null;
            for (int i = 0; i < xml.getAttributeCount(); i++)
                if ("id".equals(xml.getAttributeLocalName(i))) id = xml.getAttributeValue(i);
            String path = local.get(id);
            if (path == null) continue; // chart sheets, for example
            if (sheets.size() >= 1024 || !seen.add(path)) throw new Invalid();
            sheets.add(new String[]{path, attribute("name")});
        }
        finish();
        if (sheets.isEmpty()) throw new Invalid();
    }

    private void readStyles() throws XMLStreamException, IOException {
        start("xl/styles.xml", 16 * MIB);
        boolean xfs = false;
        while (xml.hasNext()) {
            int event = next();
            if (event == XMLStreamConstants.END_ELEMENT && depth == 1) xfs = false;
            if (event != XMLStreamConstants.START_ELEMENT || !main()) continue;
            String name = xml.getLocalName();
            if (depth == 2 && "cellXfs".equals(name)) xfs = true;
            if (depth != 3 || (!"numFmt".equals(name) && !(xfs && "xf".equals(name)))) continue;
            int id = RichOffice.number(xml.getAttributeValue(null, "numFmtId"), 0);
            if (id < 0 || id > 65535) id = 0;
            if (xfs) {
                if (numbers.formats.size() >= 65536) throw new Invalid();
                numbers.formats.add(id);
            } else if (numbers.custom.size() < 4096) {
                String fmt = xml.getAttributeValue(null, "formatCode");
                if (fmt != null && fmt.length() <= 100) numbers.custom.put(id, fmt);
            }
        }
        finish();
    }

    private void readStrings() throws XMLStreamException, IOException {
        start("xl/sharedstrings.xml", 32 * MIB);
        int retained = 0;
        while (xml.hasNext()) {
            int e = next();
            if (e == XMLStreamConstants.START_ELEMENT && main() && "si".equals(xml.getLocalName())) {
                if (depth != 2 || dictionary.size() >= 524288) throw new Invalid();
                itemDepth = depth;
                cell.setLength(0);
            } else if (itemDepth > 0 && value(e, true)) {
                if ((retained += cell.length()) > 12 * MIB) throw new Invalid();
                dictionary.add(cell.toString());
            }
        }
        finish();
    }

    private boolean value(int e, boolean strings) throws IOException {
        if (e == XMLStreamConstants.START_ELEMENT && main()) {
            String name = xml.getLocalName();
            if ("rPh".equals(name)) phonetic = depth;
            else if (phonetic == 0 && ("t".equals(name) || !strings && "v".equals(name))) valueDepth = depth;
        } else if (e == XMLStreamConstants.END_ELEMENT) {
            if (depth < valueDepth) valueDepth = 0;
            if (depth < phonetic) phonetic = 0;
            if (depth < itemDepth) { itemDepth = 0; return true; }
        } else if (valueDepth > 0 && (e == XMLStreamConstants.CHARACTERS || e == XMLStreamConstants.CDATA ||
                e == XMLStreamConstants.SPACE)) {
            if (xml.getTextLength() > MAX_CELL - cell.length()) throw new Invalid();
            cell.append(xml.getTextCharacters(), xml.getTextStart(), xml.getTextLength());
        }
        return false;
    }

    private void emitCell() throws IOException {
        CharSequence text = cell;
        if (shared) {
            String ref = cell.toString().trim();
            if (ref.isEmpty()) return; // Real exports can emit <c t="s"><v/></c>.
            int id;
            try { id = Integer.parseInt(ref); } catch (NumberFormatException bad) { throw new Invalid(bad); }
            if (id < 0 || id >= dictionary.size()) throw new Invalid();
            text = dictionary.get(id);
        } else if (cell.length() > 0) {
            if ("b".equals(type)) text = "1".contentEquals(cell) ? "TRUE" : "FALSE";
            else if ((type == null || "n".equals(type)) && cell.length() <= 40 &&
                    style >= 0 && style < numbers.formats.size() && numbers.formats.get(style) != 0)
                text = numbers.display(cell.toString(), style);
        }
        if (text.length() == 0) return;
        if (rowStarted) buffer.append('\t');
        buffer.append(text);
        rowStarted = true;
    }

    private void fill() throws IOException, XMLStreamException {
        check();
        buffer.setLength(0);
        offset = 0;
        while (buffer.length() < BLOCK) {
            if (xml == null) {
                if (index >= sheets.size()) break;
                String[] sheet = sheets.get(index++);
                start(sheet[0], 384 * MIB);
                dataFound = inRows = false;
                buffer.append(sheet[1]).append('\n');
            }
            int e = next();
            if (e == XMLStreamConstants.END_DOCUMENT) {
                if (!dataFound) throw new Invalid();
                finish();
                continue;
            }
            if (e == XMLStreamConstants.START_ELEMENT && depth == 1 && !main()) throw new Invalid();
            if (itemDepth != 0) {
                if (value(e, false)) emitCell();
            } else if (e == XMLStreamConstants.START_ELEMENT && main()) {
                String name = xml.getLocalName();
                if (depth == 1 && !"worksheet".equals(name)) throw new Invalid();
                if (depth == 2 && "sheetData".equals(name)) {
                    if (dataFound) throw new Invalid();
                    dataFound = inRows = true;
                }
                if (inRows && "row".equals(name) && depth == 3) {
                    rowStarted = false;
                    rowDepth = depth;
                } else if (rowDepth != 0 && depth == rowDepth + 1 && "c".equals(name)) {
                    if (++cells > 16_000_000) throw new Invalid();
                    type = xml.getAttributeValue(null, "t");
                    shared = "s".equals(type);
                    style = 0;
                    if (type == null || "n".equals(type)) {
                        String id = xml.getAttributeValue(null, "s");
                        if (id != null) style = RichOffice.number(id, 0);
                    }
                    cell.setLength(0);
                    itemDepth = depth;
                }
            } else if (e == XMLStreamConstants.END_ELEMENT && depth == 1) {
                inRows = false;
            } else if (e == XMLStreamConstants.END_ELEMENT && depth < rowDepth) {
                if (rowStarted) buffer.append('\n');
                rowDepth = 0;
            }
        }
        if ((emitted += buffer.length()) > MAX_TEXT) throw new Invalid();
    }

    @Override public int read(char[] chars, int off, int len) throws IOException {
        if (closed) throw new IOException("表格读取已关闭");
        if (len == 0) return 0;
        if (offset >= buffer.length()) {
            try { fill(); }
            catch (XMLStreamException bad) { throw failure(bad); }
            catch (ZipException | IllegalArgumentException bad) { throw new Invalid(bad); }
            if (buffer.length() == 0) return -1;
        }
        int count = Math.min(len, buffer.length() - offset);
        buffer.getChars(offset, offset + count, chars, off);
        offset += count;
        return count;
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        if (xml != null) try { xml.close(); } catch (XMLStreamException ignored) {}
        try { if (input != null) input.close(); } finally { zip.close(); }
        dictionary.clear();
    }

    /**
     * Bound previews even for a million-row worksheet. Ordinary literal searches
     * need just the first matching window. Overlap blocks at cell separators to
     * retain boundary matches. Queries with exclusions require a complete body.
     */
    static String window(File file, BooleanSupplier cancel, Predicate<String> hit, boolean complete) throws IOException {
        try (Reader in = open(file, cancel)) {
            char[] chars = new char[BLOCK];
            StringBuilder segment = new StringBuilder(2 * BLOCK);
            String first = null;
            int n;
            while ((n = in.read(chars, 0, chars.length)) != -1) {
                segment.append(chars, 0, n);
                if (complete) {
                    if (segment.length() > 8 * MIB) throw new FormatDocuments.Limit();
                } else if (segment.length() >= BLOCK) {
                    int end = segment.length();
                    // A slice boundary in the middle of an identifier would
                    // incorrectly satisfy a whole-word search.
                    while (end > 0 && !Character.isWhitespace(segment.charAt(end - 1))) end--;
                    if (end < BLOCK / 2) continue;
                    String part = segment.substring(0, end);
                    if (first == null) first = part;
                    if (hit == null || hit.test(part)) return part;
                    int from = end - 8192;
                    while (from > 0 && !Character.isWhitespace(part.charAt(from - 1))) from--;
                    if (from == 0) from = end;
                    segment.delete(0, from);
                }
            }
            String part = segment.toString();
            if (complete || first == null || hit != null && hit.test(part)) return part;
            return first;
        }
    }
}
