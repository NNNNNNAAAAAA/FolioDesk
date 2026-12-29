// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.util.*;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Resolve OOXML shared strings from cells, not by indexing the string table.
 * Unreferenced or deleted values must not produce hits. Formula text is ignored.
 */
final class FormatWorkbook extends DefaultHandler {
    private final FormatDocuments out;
    private final List<String> strings = new ArrayList<>();
    private final List<byte[]> sheets = new ArrayList<>();
    private int depth, elements, item, capture, phonetic, retained;
    private boolean dictionary, reference, rowStarted;
    private StringBuilder value;

    FormatWorkbook(FormatDocuments out) { this.out = out; }

    void collect(String name, byte[] bytes) throws IOException {
        if (name.equals("xl/sharedstrings.xml")) {
            dictionary = true;
            FormatXml.parse(bytes, this);
            dictionary = false;
        } else if (name.matches("xl/worksheets/sheet[0-9]+\\.xml")) {
            sheets.add(bytes);
        } else if (name.equals("xl/workbook.xml")) {
            FormatXml.parse(bytes, this);
        }
    }

    void read() throws IOException {
        for (byte[] bytes : sheets) {
            out.check();
            FormatXml.parse(bytes, this);
            out.line();
        }
    }

    @Override public void startElement(String uri, String name, String qname, Attributes attrs) throws SAXException {
        try {
            if (++depth > 96 || ++elements > 400000 || attrs.getLength() > 128) throw new FormatDocuments.Limit();
            if ((elements & 255) == 1) out.check();
            if ("sheet".equals(name) && attrs.getValue("name") != null) {
                out.append(attrs.getValue("name"));
                out.line();
            } else if ("row".equals(name)) rowStarted = false;
            else if ("rPh".equals(name)) phonetic = depth;
            else if (value == null && (dictionary ? "si" : "c").equals(name)) {
                item = depth;
                reference = !dictionary && "s".equals(attrs.getValue("t"));
                value = new StringBuilder();
            } else if (value != null && phonetic == 0 && ("t".equals(name) || "v".equals(name)))
                capture = depth;
        } catch (IOException e) { throw new SAXException(e); }
    }

    @Override public void characters(char[] chars, int start, int count) throws SAXException {
        if (capture == 0) return;
        if (value == null || count > FormatDocuments.MAX_CHARS - value.length())
            throw new SAXException(new FormatDocuments.Limit());
        value.append(chars, start, count);
    }

    @Override public void endElement(String uri, String name, String qname) throws SAXException {
        try {
            if (depth == capture) capture = 0;
            if (depth == phonetic) phonetic = 0;
            if (depth == item) {
                String text = value.toString();
                if (dictionary) {
                    if (strings.size() >= 65536 || (retained += text.length()) > FormatDocuments.MAX_CHARS)
                        throw new FormatDocuments.Limit();
                    strings.add(text);
                } else {
                    if (reference) {
                        int i;
                        try { i = Integer.parseInt(text.trim()); } catch (NumberFormatException malformed) { i = -1; }
                        text = i >= 0 && i < strings.size() ? strings.get(i) : "";
                    }
                    if (!text.isEmpty()) {
                        if (rowStarted) out.append("\t");
                        out.append(text);
                        rowStarted = true;
                    }
                }
                item = 0;
                value = null;
            }
            if ("row".equals(name)) out.line();
            depth--;
        } catch (IOException e) { throw new SAXException(e); }
    }
}
