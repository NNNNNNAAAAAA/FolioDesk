// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.util.*;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Resolve OFD references only against the validated, bounded in-memory package.
 * Follow the manifest's page order instead of indexing arbitrary XML attachments.
 */
final class FormatOfd {
    private final Map<String, byte[]> xml = new LinkedHashMap<>();
    private final FormatDocuments out;

    FormatOfd(FormatDocuments out) { this.out = out; }

    void collect(String name, byte[] data) {
        String key = name.toLowerCase(Locale.ROOT);
        if (key.endsWith(".xml")) xml.put(key, data);
    }

    private static String resolve(String from, String location) throws IOException {
        String path = location.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
        if (path.length() == 0 || path.length() > 512 || path.contains("//") || path.contains(":"))
            throw new IOException("OFD 内部位置无效");
        String prefix = path.startsWith("/") ? "" : from.substring(0, from.lastIndexOf('/') + 1);
        Deque<String> parts = new ArrayDeque<>();
        for (String part : (prefix + path).split("/")) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) {
                if (parts.isEmpty()) throw new IOException("OFD 内部位置越界");
                parts.removeLast();
            } else parts.addLast(part);
        }
        return String.join("/", parts);
    }

    private final class References extends DefaultHandler {
        final String from;
        final Set<String> targets = new LinkedHashSet<>();
        final boolean roots;
        int depth, elements;
        StringBuilder text;

        References(String from, boolean roots) {
            this.from = from;
            this.roots = roots;
        }

        void add(String target) throws SAXException {
            try {
                if (targets.size() >= 1024) throw new FormatDocuments.Limit();
                targets.add(resolve(from, target));
            } catch (IOException e) { throw new SAXException(e); }
        }

        @Override public void startElement(String uri, String name, String qname, Attributes attrs) throws SAXException {
            if (++depth > 96 || ++elements > 400000 || attrs.getLength() > 128)
                throw new SAXException(new FormatDocuments.Limit());
            if ((elements & 255) == 1) {
                try { out.check(); } catch (IOException e) { throw new SAXException(e); }
            }
            if (roots && "DocRoot".equals(name)) text = new StringBuilder();
            if (!roots && ("Page".equals(name) || "TemplatePage".equals(name))) {
                String target = attrs.getValue("BaseLoc");
                if (target != null) add(target);
            }
        }

        @Override public void characters(char[] chars, int start, int count) throws SAXException {
            if (text == null) return;
            if (count > 1024 - text.length()) throw new SAXException(new FormatDocuments.Limit());
            text.append(chars, start, count);
        }

        @Override public void endElement(String uri, String name, String qname) throws SAXException {
            if (text != null && "DocRoot".equals(name)) {
                add(text.toString());
                text = null;
            }
            depth--;
        }
    }

    void read() throws IOException {
        Set<String> pages = new LinkedHashSet<>();
        if (xml.containsKey("ofd.xml")) {
            References manifest = new References("ofd.xml", true);
            FormatXml.parse(xml.get("ofd.xml"), manifest);
            for (String root : manifest.targets) {
                if (!xml.containsKey(root)) continue;
                References document = new References(root, false);
                FormatXml.parse(xml.get(root), document);
                for (String entry : document.targets) if (xml.containsKey(entry)) pages.add(entry);
            }
        }
        if (pages.isEmpty()) {
            // Recover only conventional page entries in older incomplete exports.
            for (String name : xml.keySet())
                if (name.matches("(?:doc_?[0-9]+/)?pages/page_?[0-9]+/content\\.xml")) pages.add(name);
        }
        for (String page : pages) {
            out.check();
            FormatXml.read(xml.get(page), FormatXml.Kind.OFD, out);
            out.line();
        }
    }
}
