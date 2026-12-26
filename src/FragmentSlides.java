// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.xml.namespace.QName;
import javax.xml.stream.*;

/** Fast positive proof for ordinary PPTX text runs. For all other matches the
 * caller still uses DocFetcher's renderer. No files are extracted. */
final class FragmentSlides {
    private static final String P = "http://schemas.openxmlformats.org/presentationml/2006/main";
    private static final String A = "http://schemas.openxmlformats.org/drawingml/2006/main";
    private static final String R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String Z = "http://schemas.openxmlformats.org/package/2006/relationships";
    private static final List<QName> IDS = Arrays.asList(new QName(P, "presentation"),
        new QName(P, "sldIdLst"), new QName(P, "sldId"));
    private static final List<QName> RELS = Arrays.asList(new QName(Z, "Relationships"),
        new QName(Z, "Relationship"));
    private static final List<QName> RUN = Arrays.asList(new QName(P, "sld"), new QName(P, "cSld"),
        new QName(P, "spTree"), new QName(P, "sp"), new QName(P, "txBody"),
        new QName(A, "p"), new QName(A, "r"), new QName(A, "t"));

    private final XMLInputFactory factory = XMLInputFactory.newFactory();
    private final Runnable check;

    FragmentSlides(Runnable check) {
        this.check = check;
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setXMLResolver((a, b, c, d) -> { throw new XMLStreamException(); });
    }

    private interface Visitor {
        void start(XMLStreamReader reader, List<QName> path) throws XMLStreamException, IOException;
    }

    // Work on small XML parts only. A declared size bounds allocation, the
    // extra read detects an invalid size, and CRC is checked before parsing.
    private void read(ZipFile zip, String name, Visitor visitor) throws IOException, XMLStreamException {
        check.run();
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.getSize() < 1 || entry.getSize() > 1024 * 1024) throw new XMLStreamException();
        byte[] bytes = new byte[(int)entry.getSize()];
        try (DataInputStream in = new DataInputStream(zip.getInputStream(entry))) {
            in.readFully(bytes);
            if (in.read() != -1) throw new IOException();
        }
        CRC32 crc = new CRC32();
        crc.update(bytes);
        if (crc.getValue() != entry.getCrc()) throw new IOException();
        XMLStreamReader r = factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
        try {
            List<QName> path = new ArrayList<>();
            int events = 0;
            while (r.hasNext()) {
                if ((++events & 127) == 0) check.run();
                if (r.next() == XMLStreamConstants.DTD) throw new IOException();
                if (r.isStartElement()) {
                    if (path.size() >= 64) throw new XMLStreamException();
                    path.add(r.getName());
                    visitor.start(r, path);
                }
                // getElementText() also consumes the matching end element.
                if (r.isEndElement()) path.remove(path.size() - 1);
            }
        } finally {
            r.close();
        }
    }

    String match(ZipFile zip, Predicate<String> matches) throws IOException {
        try {
            Set<String> order = new LinkedHashSet<>();
            Map<String, String> slides = new HashMap<>();
            read(zip, "ppt/presentation.xml", (r, path) -> {
                if (!path.equals(IDS)) return;
                String id = r.getAttributeValue(R, "id");
                if (id == null || !order.add(id) || order.size() > 256) throw new XMLStreamException();
            });
            read(zip, "ppt/_rels/presentation.xml.rels", (r, path) -> {
                if (!path.equals(RELS) || !(R + "/slide").equals(r.getAttributeValue(null, "Type"))) return;
                String id = r.getAttributeValue(null, "Id");
                String target = r.getAttributeValue(null, "Target");
                String mode = r.getAttributeValue(null, "TargetMode");
                if (mode != null && !mode.equals("Internal")) throw new IOException();
                if (id == null || target == null) throw new XMLStreamException();
                if (target.startsWith("/ppt/")) target = target.substring(5);
                if (!target.matches("slides/slide[1-9][0-9]{0,8}\\.xml") || slides.put(id, "ppt/" + target) != null)
                    throw new XMLStreamException();
            });
            for (String id : order) {
                if (!slides.containsKey(id)) return null;
                String[] found = {null};
                read(zip, slides.get(id), (r, path) -> {
                    String show = r.getAttributeValue(null, "show");
                    String hidden = r.getAttributeValue(null, "hidden");
                    if ((show != null && !"1".equals(show) && !"true".equals(show))
                            || (hidden != null && !"0".equals(hidden) && !"false".equals(hidden)))
                        throw new XMLStreamException();
                    // Only a literal hit inside one regular DrawingML run is
                    // sufficient. Never glue unrelated shapes or slides together.
                    if (found[0] == null && path.equals(RUN)) {
                        String run = r.getElementText();
                        if (matches.test(run)) found[0] = run;
                    }
                });
                if (found[0] != null) return found[0];
            }
        } catch (XMLStreamException unsupported) {
            // Non-standard, hidden, multi-run and notes content uses the normal renderer.
        }
        return null;
    }
}
