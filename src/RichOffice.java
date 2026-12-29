// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.zip.*;
import javax.xml.stream.*;

/** Internal document parts only. Do not resolve external relationships, macros, fields or entities. */
final class RichOffice extends EngineBridge implements Closeable {
    private final ZipFile zip;
    private static final long PART = 24L << 20;
    private long remaining = 96L << 20;
    private int events = 2_500_000;
    final Map<String, String> rel = new HashMap<>();

    static VisualPage render(File file, String type, int wanted, String term) throws Exception {
        if (type.equals("PPTX")) return RichSlides.render(file, wanted, term);
        if (type.equals("XLSX") || type.equals("XLS")) return RichWorkbook.render(file, type, wanted, term);
        return RichDocument.render(file, type, wanted, term);
    }

    RichOffice(File file) throws IOException {
        zip = new ZipFile(file);
        try {
            if (zip.size() > 4096) throw new IOException("Office 条目超限");
            long left = 128L << 20;
            Set<String> names = new HashSet<>();
            Enumeration<? extends ZipEntry> parts = zip.entries();
            while (parts.hasMoreElements()) {
                ZipEntry entry = parts.nextElement();
                String key = entry.getName();
                if (entry.getSize() < 0 || entry.getSize() > left || !names.add(key) || key.startsWith("/")
                        || key.contains("\\") || key.contains("../") || key.contains(":"))
                    throw new IOException("Office 文档结构异常");
                left -= entry.getSize();
            }
        } catch (IOException | RuntimeException e) { close(); throw e; }
    }

    @Override public void close() throws IOException { zip.close(); }
    boolean has(String name) { return name != null && zip.getEntry(name) != null; }

    boolean small(String name, long cap) {
        ZipEntry entry = zip.getEntry(name);
        return entry != null && entry.getSize() <= cap;
    }

    InputStream part(String name, long cap) throws IOException {
        ZipEntry entry = name == null ? null : zip.getEntry(name);
        if (entry == null || entry.isDirectory() || entry.getSize() > cap || entry.getSize() > remaining)
            throw new IOException("Office 内容不可用或超出限制");
        remaining -= entry.getSize();
        return new FilterInputStream(zip.getInputStream(entry)) {
            long left = entry.getSize();
            private int check(int n) throws IOException {
                if (n > 0 && (left -= n) < 0) throw new IOException("解压长度异常");
                return n;
            }
            @Override public int read() throws IOException {
                int n = super.read();
                if (n >= 0) check(1);
                return n;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                return check(super.read(b, off, len));
            }
        };
    }

    interface Visitor { void visit(XMLStreamReader r, int event, String key) throws Exception; }

    void parse(String path, Visitor handler) throws Exception {
        XMLInputFactory f = XMLInputFactory.newFactory();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        f.setXMLResolver((a, b, c, d) -> { throw new XMLStreamException("External resources disabled"); });
        try (InputStream in = part(path, PART)) {
            XMLStreamReader r = f.createXMLStreamReader(in);
            int depth = 0;
            try {
                while (r.hasNext()) {
                    int event = r.next();
                    if (--events < 0 || event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE)
                        throw new IOException("Office 结构不可预览");
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        if (++depth > 100) throw new IOException("嵌套过深");
                        handler.visit(r, event, r.getLocalName());
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        --depth;
                        handler.visit(r, event, r.getLocalName());
                    } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA)
                        handler.visit(r, XMLStreamConstants.CHARACTERS, "");
                }
            } finally { r.close(); }
        }
    }

    void relationships(String main) throws Exception {
        rel.clear();
        int slash = main.lastIndexOf('/') + 1;
        String relationships = main.substring(0, slash) + "_rels/" + main.substring(slash) + ".rels";
        if (!has(relationships)) return;
        URI base = new URI("/" + main);
        parse(relationships, (r, event, key) -> {
            if (event != XMLStreamConstants.START_ELEMENT || !key.equals("Relationship")
                    || "External".equalsIgnoreCase(attr(r, "TargetMode")) || rel.size() >= 4096) return;
            String target = attr(r, "Target"), id = attr(r, "Id");
            if (target.isEmpty() || id.isEmpty() || target.length() > 2048) return;
            try {
                URI path = base.resolve(new URI(target.replace(" ", "%20"))).normalize();
                String resolved = path.getPath();
                if (path.isAbsolute() || path.getAuthority() != null || path.getQuery() != null ||
                        resolved == null || !resolved.startsWith("/") || resolved.contains("..")
                        || resolved.contains("\\") || resolved.contains(":")) return;
                String name = resolved.substring(1);
                if (has(name)) rel.put(id, name);
            } catch (java.net.URISyntaxException ignored) {}
        });
    }

    static String attr(XMLStreamReader r, String key) {
        for (int i = 0; i < r.getAttributeCount(); i++)
            if (key.equals(r.getAttributeLocalName(i))) return r.getAttributeValue(i);
        return "";
    }

    static int number(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (NumberFormatException e) { return fallback; }
    }

    static Font font(int size, int style) { return new Font("Microsoft YaHei", style, size); }

    static Graphics2D graphics(BufferedImage image) {
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, image.getWidth(), image.getHeight());
        return g;
    }

    static Color rgb(String value) {
        if (value.length() == 8) value = value.substring(2);
        if (value.length() != 6 || !value.matches("[0-9a-fA-F]{6}")) return null;
        return new Color(Integer.parseInt(value, 16));
    }

    /** Keep a clipped cell's first match in view, including matches near the end. */
    static String window(FontMetrics fm, String text, int width, int[] range) {
        if (range == null || range[0] == 0) return fit(fm, text, width);
        if (range[1] < 512 && fm.stringWidth(text.substring(0, range[1]) +
                (range[1] == text.length() ? "" : "…")) <= width) return fit(fm, text, width);
        int start = range[0];
        int budget = width - fm.stringWidth("……") - fm.stringWidth(text.substring(start, range[1]));
        while (budget > 0 && start > 0 && start > range[0] - 48) {
            int cp = text.codePointBefore(start);
            if ((budget -= fm.charWidth(cp)) < 0) break;
            start -= Character.charCount(cp);
        }
        return fit(fm, (start > 0 ? "…" : "") + text.substring(start), width);
    }

    static String fit(FontMetrics metrics, String text, int width) {
        if (metrics.stringWidth(text) <= width) return text;
        int left = 0, right = text.length();
        while (left + 1 < right) {
            int m = (left + right) >>> 1;
            if (metrics.stringWidth(text.substring(0, m) + "…") <= width) left = m;
            else right = m;
        }
        if (left > 0 && Character.isHighSurrogate(text.charAt(left - 1))) left--;
        return text.substring(0, left) + "…";
    }
}
