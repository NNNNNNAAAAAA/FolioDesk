// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import javax.xml.XMLConstants;
import javax.xml.parsers.*;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;

/** Extract visible text from package XML. Never follow external resources or relationships. */
final class FormatXml extends DefaultHandler {
    enum Kind { OFD, OFFICE, WORD, MIND, UOF }

    private final Kind kind;
    private final FormatDocuments out;
    private int depth, elements, capture;
    private double right = Double.NaN, top, height, codeY;
    private FormatXml(Kind kind, FormatDocuments out) {
        this.kind = kind;
        this.out = out;
    }

    static void read(byte[] bytes, Kind kind, FormatDocuments out) throws IOException {
        parse(bytes, new FormatXml(kind, out));
    }

    static void parse(byte[] bytes, DefaultHandler handler) throws IOException {
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setXIncludeAware(false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            XMLReader reader = factory.newSAXParser().getXMLReader();
            reader.setContentHandler(handler);
            reader.setErrorHandler(handler);
            reader.setEntityResolver((publicId, systemId) -> { throw new SAXException("外部资源不可用"); });
            reader.parse(new InputSource(new ByteArrayInputStream(bytes)));
        } catch (ParserConfigurationException | SAXException | UnsupportedOperationException failure) {
            if (failure.getCause() instanceof IOException) throw (IOException)failure.getCause();
            throw new IOException("文档 XML 无法解析", failure);
        }
    }

    private static double number(String value) {
        if (value == null || value.length() > 40) return Double.NaN;
        try {
            double n = Double.parseDouble(value);
            return Double.isFinite(n) ? n : Double.NaN;
        } catch (NumberFormatException malformed) { return Double.NaN; }
    }

    // Some OFD emitters put every invoice digit into its own TextObject.
    // Join only touching boxes on the same baseline. Never join separate rows.
    private void box(String boundary) throws IOException {
        codeY = Double.NaN;
        if (boundary != null && boundary.length() <= 180) {
            String[] b = boundary.trim().split("\\s+");
            if (b.length == 4) {
                double x = number(b[0]), y = number(b[1]), w = number(b[2]), h = number(b[3]);
                if (w >= 0 && h > 0 && Double.isFinite(x) && Double.isFinite(y)) {
                    double tolerance = Math.min(height, h) * .3;
                    if (!(Math.abs(y - top) <= tolerance && Math.abs(x - right) <= tolerance)) out.line();
                    right = x + w;
                    top = y;
                    height = h;
                    return;
                }
            }
        }
        right = Double.NaN;
        height = 0;
        out.line();
    }

    private void label(String text) throws IOException {
        if (text == null) return;
        out.line();
        out.append(text);
        out.line();
    }

    @Override public void startElement(String uri, String name, String qname, Attributes attrs) throws SAXException {
        try {
            if (++depth > 96 || ++elements > 400000 || attrs.getLength() > 128) throw new FormatDocuments.Limit();
            if ((elements & 255) == 1) out.check();
            if (capture > 0) return;
            switch (kind) {
                case OFD:
                    if ("TextObject".equals(name)) box(attrs.getValue("Boundary"));
                    if ("TextCode".equals(name)) {
                        double y = number(attrs.getValue("Y"));
                        if (Math.abs(codeY - y) > Math.max(.25, height * .35)) out.line();
                        codeY = y;
                        capture = depth;
                    }
                    break;
                case WORD:
                    if (depth == 1 && (!"document".equals(name) ||
                            !("http://schemas.openxmlformats.org/wordprocessingml/2006/main".equals(uri) ||
                              "http://purl.oclc.org/ooxml/wordprocessingml/main".equals(uri))))
                        throw new IOException("Word 正文不完整");
                    // Fall through: both readers accept the same text and paragraph elements.
                case OFFICE:
                    if ("t".equals(name)) capture = depth;
                    else if ("br".equals(name)) out.line();
                    else if ("tab".equals(name)) out.append("\t");
                    break;
                case MIND:
                    if ("node".equals(name)) label(attrs.getValue("TEXT"));
                    if ("title".equals(name) || "plain".equals(name) || "p".equals(name)) capture = depth;
                    break;
                case UOF:
                    // UOF generations use different Chinese local names. Its
                    // document XML and OpenDocument content.xml contain text nodes.
                    break;
                default: throw new AssertionError(kind);
            }
        } catch (IOException ex) { throw new SAXException(ex); }
    }

    @Override public void characters(char[] chars, int start, int count) throws SAXException {
        if (capture == 0 && kind != Kind.UOF) return;
        try {
            if (kind == Kind.UOF) {
                int i = start;
                while (i < start + count && Character.isWhitespace(chars[i])) i++;
                if (i == start + count) return;
            }
            out.append(new String(chars, start, count));
        } catch (IOException ex) { throw new SAXException(ex); }
    }

    @Override public void endElement(String uri, String name, String qname) throws SAXException {
        try {
            if (capture == depth) capture = 0;
            if ((kind == Kind.OFFICE || kind == Kind.WORD) && ("p".equals(name) || "tc".equals(name))
                    || kind == Kind.MIND && capture == 0
                    || kind == Kind.UOF && ("p".equals(name) || "table-cell".equals(name)
                            || name.contains("段落") || name.contains("单元格"))) out.line();
            depth--;
        } catch (IOException ex) { throw new SAXException(ex); }
    }

    /** XMind Zen stores topics in content.json, older versions use content.xml. */
    static void xmind(byte[] bytes, FormatDocuments out) throws IOException {
        CharBuffer input = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
        while (input.hasRemaining()) {
            if ((input.position() & 4095) == 0) out.check();
            if (input.get() != '"') continue;
            String name = string(input);
            if (!"title".equals(name) && !"content".equals(name) && !"text".equals(name)) continue;
            whitespace(input);
            if (!input.hasRemaining() || input.charAt(0) != ':') continue;
            input.get();
            whitespace(input);
            if (!input.hasRemaining() || input.charAt(0) != '"') continue;
            input.get();
            out.append(string(input));
            out.line();
        }
    }

    private static void whitespace(CharBuffer in) {
        while (in.hasRemaining() && Character.isWhitespace(in.charAt(0))) in.get();
    }

    private static String string(CharBuffer in) throws IOException {
        StringBuilder text = new StringBuilder();
        while (in.hasRemaining()) {
            char c = in.get();
            if (c == '"') return text.toString();
            if (c < 32) throw new IOException("非法 JSON 字符");
            if (c == '\\') {
                if (!in.hasRemaining()) break;
                c = in.get();
                if (c == 'u') {
                    if (in.remaining() < 4) break;
                    int value = 0;
                    for (int i = 0; i < 4; i++) {
                        int digit = Character.digit(in.get(), 16);
                        if (digit < 0) throw new IOException("非法 Unicode 转义");
                        value = value * 16 + digit;
                    }
                    c = (char)value;
                } else {
                    int i = "\"\\/bfnrt".indexOf(c);
                    if (i < 0) throw new IOException("非法 JSON 转义");
                    c = "\"\\/\b\f\n\r\t".charAt(i);
                }
            }
            if (text.length() >= FormatDocuments.MAX_CHARS) throw new FormatDocuments.Limit();
            text.append(c);
        }
        throw new IOException("JSON 字符串不完整");
    }
}
