// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.font.*;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.Files;
import java.text.AttributedString;
import java.util.*;
import java.util.List;
import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;
import javax.xml.stream.XMLStreamReader;
import static javax.xml.stream.XMLStreamConstants.*;

/** Bounded reflow, independent of Microsoft Office. This is not an original page number. */
final class RichDocument extends EngineBridge {
    private int W = 1152, H = 1584;
    private int left = 65, right = 65, top = 65, bottom = 65, usable = W - left - right;
    private static final Color INK = new Color(0x243447), TITLE = new Color(0x174579);
    private final Graphics2D sample = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics();
    private interface Painter { void paint(Graphics2D g); }
    private final List<List<Painter>> pages = new ArrayList<>();
    private final VisualPage result = new VisualPage();
    private final FragmentSearch.Needle needle;
    private int y = top, chars, rows, images;
    private long imagePixels;
    private boolean limited, missingImage;
    private static final class Limit extends IOException {}

    private RichDocument(String term) {
        needle = term.isEmpty() ? null : PreviewMatch.needle(term);
        pages.add(new ArrayList<>());
    }

    private static final class Style {
        boolean bold, italic, hidden, underline, strike;
        int size;
        String family;
        Color color, highlight;
    }

    private static final class Run {
        final int from, to;
        final Style style;
        Run(int from, int to, Style style) { this.from = from; this.to = to; this.style = style; }
    }

    private static final class Para {
        final StringBuilder text = new StringBuilder();
        final List<Run> runs = new ArrayList<>();
        int heading, align, left, right, indent, before = -1, after = -1;
        int width = 1000;
        Color fill;
        boolean pageBreak;

        void append(Para other) throws Limit {
            if (other.text.length() == 0) return;
            if (text.length() > 0) add(" ", new Style());
            if (text.length() + other.text.length() > 32000 || runs.size() + other.runs.size() > 8000)
                throw new Limit();
            int start = text.length();
            text.append(other.text);
            for (Run run : other.runs) runs.add(new Run(start + run.from, start + run.to, run.style));
            align = other.align;
        }

        void add(String s, Style style) throws Limit {
            if (s.isEmpty() || style.hidden) return;
            if (text.length() + s.length() > 32000 || runs.size() > 8000) throw new Limit();
            int left = text.length();
            text.append(s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' '));
            runs.add(new Run(left, text.length(), style));
        }
    }

    private void room(int height) throws Limit {
        if (y + height > H - bottom) newPage();
    }

    private void newPage() throws Limit {
        if (pages.size() >= 350) throw new Limit();
        if (pages.get(pages.size() - 1).isEmpty()) { y = top; return; }
        pages.add(new ArrayList<>());
        y = top;
    }

    private void paint(Painter p) throws Limit {
        if (++rows > 12500) throw new Limit();
        pages.get(pages.size() - 1).add(p);
    }

    private VisualPage.Spot hit(String text) {
        return result.add(pages.size(), "重排第 " + pages.size() + " 页  " + text);
    }

    private static int align(String value) {
        return "center".equals(value) ? 1 : ("right".equals(value) || "end".equals(value)) ? 2 : 0;
    }

    private static int shift(int alignment, float width, float advance) {
        int extra = Math.max(0, Math.round(width - advance));
        return alignment == 1 ? extra / 2 : alignment == 2 ? extra : 0;
    }

    private static int twips(XMLStreamReader r, String key, int fallback) {
        return Math.max(0, Math.min(500, RichOffice.number(RichOffice.attr(r, key), fallback * 10) / 10));
    }

    // Word stores the section at the end of the body. Probe only small parts
    // and charge this pass to the same XML event and decompression budgets.
    private void paper(RichOffice book) throws Exception {
        if (!book.small("word/document.xml", 2L << 20)) return;
        book.parse("word/document.xml", new RichOffice.Visitor() {
            boolean section, done;
            public void visit(XMLStreamReader r, int event, String key) throws Exception {
                if (done) return;
                if (key.equals("sectPr")) {
                    section = event == START_ELEMENT;
                    done = !section;
                }
                if (!section || event != START_ELEMENT) return;
                if ("pgSz".equals(key)) {
                    int w = RichOffice.number(RichOffice.attr(r, "w"), W * 10) / 10;
                    int h = RichOffice.number(RichOffice.attr(r, "h"), H * 10) / 10;
                    if (Math.min(w, h) < 640 || Math.max(w, h) > 4000) return;
                    if ("landscape".equals(RichOffice.attr(r, "orient")) && w < h) {
                        int t = w; w = h; h = t;
                    }
                    float scale = VisualPage.scale(w, h, 1f);
                    W = (int)(w * scale);
                    H = (int)(h * scale);
                } else if ("pgMar".equals(key)) {
                    left = twips(r, "left", left);
                    right = twips(r, "right", right);
                    top = twips(r, "top", top);
                    bottom = twips(r, "bottom", bottom);
                }
            }
        });
        left = Math.max(18, Math.min(W / 4, left));
        right = Math.max(18, Math.min(W / 4, right));
        top = Math.max(18, Math.min(H / 4, top));
        bottom = Math.max(36, Math.min(H / 4, bottom));
        usable = W - left - right;
        y = top;
    }

    private LineBreakMeasurer layout(Para para, String text, int base, boolean bold) {
        AttributedString attr = new AttributedString(text);
        for (Run run : para.runs) {
            Style style = run.style;
            int size = style.size > 0 ? Math.max(14, Math.min(60, style.size)) : base;
            if (para.heading > 0) size = Math.max(size, base);
            int kind = (style.bold || bold ? Font.BOLD : 0) | (style.italic ? Font.ITALIC : 0);
            Font face = RichOffice.font(size, kind);
            if (style.family != null && style.family.length() <= 64) {
                Font local = new Font(style.family, kind, size);
                if (!local.getFamily().equals("Dialog") && local.canDisplayUpTo(text.substring(run.from, run.to)) == -1)
                    face = local;
            }
            attr.addAttribute(TextAttribute.FONT, face, run.from, run.to);
            Color color = style.color;
            if (color == null) color = para.heading == 0 ? INK : TITLE;
            attr.addAttribute(TextAttribute.FOREGROUND, color, run.from, run.to);
            if (style.underline) attr.addAttribute(TextAttribute.UNDERLINE, TextAttribute.UNDERLINE_ON, run.from, run.to);
            if (style.strike) attr.addAttribute(TextAttribute.STRIKETHROUGH, true, run.from, run.to);
            if (style.highlight != null) attr.addAttribute(TextAttribute.BACKGROUND, style.highlight, run.from, run.to);
        }
        return new LineBreakMeasurer(attr.getIterator(), sample.getFontRenderContext());
    }

    /** Measure text, distribute line breaks and map the exact same layout to highlight shapes. */
    private final class Flow {
        final Para para;
        final String text;
        final LineBreakMeasurer breaker;
        final boolean table;
        int[] range;
        VisualPage.Spot active;
        Flow(Para para, boolean table, boolean header) throws Limit {
            this.para = para;
            this.table = table;
            text = para.text.toString();
            if ((chars += text.length()) > 300000) throw new Limit();
            int h = para.heading;
            int base = table ? 19 : h == 0 ? 23 : h == 1 ? 40 : h == 2 ? 33 : 28;
            breaker = text.isEmpty() ? null : layout(para, text, base, header || h > 0);
            range = needle == null ? null : needle.find(text, 0);
        }

        boolean remaining() { return breaker != null && breaker.getPosition() < text.length(); }

        void draw(TextLayout line, int x, int baseline) throws Limit {
            int to = breaker.getPosition(), from = to - line.getCharacterCount();
            paint(g -> line.draw(g, x, baseline));
            while (range != null && range[0] < to) {
                if (active == null || active.page != pages.size()) {
                    int start = Math.max(0, range[0] - 12);
                    active = hit((table ? "表格  " : "") + text.substring(start, Math.min(text.length(), range[1] + 30)));
                }
                if (active != null) {
                    Rectangle2D shape = line.getLogicalHighlightShape(Math.max(0, range[0] - from),
                            Math.min(range[1], to) - from).getBounds2D();
                    Rectangle r = shape.getBounds();
                    r.translate(x, baseline);
                    active.box(r);
                }
                if (range[1] > to) break;
                range = needle.find(text, range[1]);
                active = null;
            }
        }
    }

    private void paragraph(Para para) throws IOException {
        if (para.pageBreak) newPage();
        if (para.text.toString().trim().isEmpty()) { y += 14; return; }
        Flow flow = new Flow(para, false, false);
        y += para.before < 0 ? (para.heading > 0 ? 12 : 0) : para.before;
        while (flow.remaining()) {
            int from = flow.breaker.getPosition();
            int inset = Math.min(usable / 2, Math.max(0, para.left + (from == 0 ? para.indent : 0)));
            int width = usable - inset - Math.min(usable / 4, para.right);
            TextLayout layout = flow.breaker.nextLayout(width);
            if (layout == null || flow.breaker.getPosition() <= from) throw new Limit();
            int line = (int)Math.ceil(layout.getAscent() + layout.getDescent() + layout.getLeading() + 6);
            room(line);
            int baseline = y + (int)Math.ceil(layout.getAscent());
            flow.draw(layout, left + inset + shift(para.align, width, layout.getAdvance()), baseline);
            y += line;
        }
        y += para.after < 0 ? (para.heading == 0 ? 10 : 15) : para.after;
    }

    private void image(InputStream data, int requestedWidth, int requestedHeight) throws IOException {
        if (++images > 16 || imagePixels >= 5_000_000L) { missingImage = true; return; }
        try (ImageInputStream in = ImageIO.createImageInputStream(data)) {
            BufferedImage image = DocumentRenderer.decode(in, 980);
            imagePixels += (long)image.getWidth() * image.getHeight();
            if (imagePixels > 5_000_000L) { image.flush(); missingImage = true; return; }
            int iw = requestedWidth > 0 ? requestedWidth : image.getWidth();
            int ih = requestedHeight > 0 ? requestedHeight : image.getHeight();
            double scale = Math.min(1, Math.min(usable / (double)iw, (H - top - bottom - 14) / (double)ih));
            int w = Math.max(1, (int)Math.round(iw * scale)), h = Math.max(1, (int)Math.round(ih * scale));
            room(h + 14);
            int drawY = y;
            paint(g -> g.drawImage(image, left + (usable - w) / 2, drawY, w, h, null));
            y += h + 14;
        } catch (Limit stop) { throw stop; }
        catch (IOException | RuntimeException unsupported) { missingImage = true; }
    }

    /** Wrap long cells across lines and split tall rows at a page boundary. */
    private void tableRow(List<Para> cells, boolean header) throws IOException {
        int chunk = Math.max(1, Math.min(7, usable / 95));
        for (int first = 0; first < cells.size(); first += chunk) {
            int n = Math.min(chunk, cells.size() - first);
            int weight = 0;
            Flow[] flows = new Flow[n];
            int[] edges = new int[n + 1];
            for (int i = 0; i < n; i++) {
                Para cell = cells.get(first + i);
                flows[i] = new Flow(cell, true, header);
                weight += cell.width;
            }
            edges[0] = left;
            int units = 0, min = Math.min(86, usable / n);
            for (int i = 0; i < n; i++) {
                units += flows[i].para.width;
                edges[i + 1] = left + min * (i + 1) + (usable - n * min) * units / weight;
            }
            boolean more;
            do {
                more = false;
                int height = 49;
                int[] ends = new int[n];
                // Measure a bounded band, then draw from the exact same
                // start positions so a repeated term gets its own boxes.
                for (int i = 0; i < n; i++) {
                    Flow f = flows[i];
                    if (!f.remaining()) continue;
                    int start = f.breaker.getPosition(), h = 16;
                    int max = Math.min(H - top - bottom, 480);
                    while (f.remaining()) {
                        int from = f.breaker.getPosition();
                        TextLayout line = f.breaker.nextLayout(edges[i+1] - edges[i] - 16);
                        if (line == null || from == f.breaker.getPosition()) throw new Limit();
                        int advance = (int)Math.ceil(line.getAscent() + line.getDescent() + 4);
                        if (h + advance > max && from != start) { f.breaker.setPosition(from); break; }
                        h += advance;
                    }
                    ends[i] = f.breaker.getPosition();
                    more |= f.remaining();
                    f.breaker.setPosition(start);
                    height = Math.max(height, h);
                }
                room(height);
                int y0 = y, size = height;
                for (int i = 0; i < n; i++) {
                    Flow f = flows[i];
                    int x = edges[i], width = edges[i + 1] - x;
                    Color fill = f.para.fill != null ? f.para.fill : header ? new Color(0xDFEAF6) : Color.WHITE;
                    paint(g -> {
                        g.setColor(fill);
                        g.fillRect(x, y0, width, size);
                        g.setColor(new Color(0xB6C7D9));
                        g.drawRect(x, y0, width, size);
                    });
                    int dy = 8;
                    while (f.remaining() && f.breaker.getPosition() < ends[i]) {
                        TextLayout line = f.breaker.nextLayout(width - 16);
                        int origin = x + 8 + shift(f.para.align, width - 16, line.getAdvance());
                        f.draw(line, origin, y0 + dy + (int)Math.ceil(line.getAscent()));
                        dy += (int)Math.ceil(line.getAscent() + line.getDescent() + 4);
                    }
                }
                y += height;
            } while (more);
        }
    }

    private static Color marker(String name) {
        switch (name) {
            case "yellow": return Color.YELLOW;
            case "green": return Color.GREEN;
            case "cyan": return Color.CYAN;
            case "magenta": return Color.MAGENTA;
            case "red": return Color.RED;
            case "blue": return Color.BLUE;
            case "lightGray": return Color.LIGHT_GRAY;
            case "darkGray": return Color.DARK_GRAY;
            default: return null;
        }
    }

    private static int heading(String style) {
        if (style.equalsIgnoreCase("Title")) return 1;
        String compact = style.toLowerCase(Locale.ROOT).replaceAll("[ _-]", "");
        if (compact.matches("(heading|标题)[1-9]")) return compact.charAt(compact.length() - 1) - '0';
        return 0;
    }

    private void modern(File file) throws Exception {
        try (RichOffice book = new RichOffice(file)) {
            book.relationships("word/document.xml");
            paper(book);
            Map<String, Integer> styles = new HashMap<>();
            if (book.has("word/styles.xml")) book.parse("word/styles.xml", new RichOffice.Visitor() {
                String id = "";
                public void visit(XMLStreamReader r, int event, String key) {
                    if (event == START_ELEMENT && key.equals("style")) id = RichOffice.attr(r, "styleId");
                    if (event == START_ELEMENT && !id.isEmpty() && key.equals("name") && styles.size() < 5000) {
                        int level = heading(RichOffice.attr(r, "val"));
                        if (level > 0) styles.put(id, level);
                    }
                    if (event == END_ELEMENT && key.equals("style")) id = "";
                }
            });
            book.parse("word/document.xml", new RichOffice.Visitor() {
                Para p;
                Style style = new Style();
                int table, skip, iw, ih;
                boolean header, text;
                final List<Para> row = new ArrayList<>();
                Para cell;
                void finish() throws IOException {
                    if (p != null) {
                        if (cell != null) cell.append(p);
                        else paragraph(p);
                    }
                    p = null;
                }
                public void visit(XMLStreamReader r, int event, String key) throws Exception {
                    if (event == START_ELEMENT) {
                        if (skip > 0 || key.equals("del") || key.equals("fallback") || key.equals("Fallback")
                                || key.equals("object") || key.equals("txbxContent")) { skip++; return; }
                        String value = RichOffice.attr(r, "val");
                        boolean on = !value.matches("false|off|0");
                        switch (key) {
                            case "tbl": if (++table == 1) { header = true; y += 6; } break;
                            case "tr": if (table == 1) row.clear(); break;
                            case "tc": if (table == 1) cell = new Para(); break;
                            case "tcW":
                                if (cell != null) cell.width = Math.max(1, Math.min(30000,
                                        RichOffice.number(RichOffice.attr(r, "w"), 1000)));
                                break;
                            case "gridSpan":
                                if (cell != null && cell.width == 1000)
                                    cell.width = 1000 * Math.max(1, Math.min(7, RichOffice.number(value, 1)));
                                break;
                            case "shd":
                                if (cell != null) cell.fill = RichOffice.rgb(RichOffice.attr(r, "fill"));
                                break;
                            case "jc": if (p != null) p.align = align(value); break;
                            case "pageBreakBefore": if (p != null) p.pageBreak = on; break;
                            case "ind":
                                if (p != null) {
                                    p.left = twips(r, "left", twips(r, "start", 0));
                                    p.right = twips(r, "right", twips(r, "end", 0));
                                    p.indent = twips(r, "firstLine", 0) - twips(r, "hanging", 0);
                                }
                                break;
                            case "spacing":
                                if (p != null) { p.before = twips(r, "before", 0); p.after = twips(r, "after", 10); }
                                break;
                            case "p": finish(); p = new Para(); break;
                            case "pStyle": if (p != null) p.heading = styles.getOrDefault(value, heading(value)); break;
                            case "r": style = new Style(); break;
                            case "b": style.bold = on; break;
                            case "i": style.italic = on; break;
                            case "vanish": style.hidden = on; break;
                            case "sz": style.size = RichOffice.number(value, 0); break;
                            case "color": style.color = RichOffice.rgb(value); break;
                            case "u": style.underline = on && !"none".equals(value); break;
                            case "strike": style.strike = on; break;
                            case "highlight": style.highlight = marker(value); break;
                            case "rFonts":
                                String family = RichOffice.attr(r, "eastAsia");
                                if (family.isEmpty()) family = RichOffice.attr(r, "ascii");
                                if (!family.isEmpty() && family.length() <= 64) style.family = family;
                                break;
                            case "drawing": iw = ih = 0; break;
                            case "extent":
                                iw = RichOffice.number(RichOffice.attr(r, "cx"), 0) / 6350;
                                ih = RichOffice.number(RichOffice.attr(r, "cy"), 0) / 6350;
                                break;
                            case "t": text = true; break;
                            case "tab": if (p != null) p.add("    ", style); break;
                            case "lastRenderedPageBreak":
                            case "br":
                                finish();
                                if (cell == null && (key.equals("lastRenderedPageBreak")
                                        || "page".equals(RichOffice.attr(r, "type")))) newPage();
                                p = new Para();
                                break;
                            case "imagedata":
                            case "blip":
                                if (style.hidden) break;
                                String id = RichOffice.attr(r, key.equals("blip") ? "embed" : "id");
                                String path = book.rel.get(id);
                                if (path == null || !path.startsWith("word/media/")) { missingImage = true; break; }
                                finish();
                                try (InputStream picture = book.part(path, 8L << 20)) { image(picture, iw, ih); }
                                catch (Limit stop) { throw stop; }
                                catch (IOException badImage) { missingImage = true; }
                                p = new Para();
                                break;
                        }
                    } else if (event == END_ELEMENT) {
                        if (skip > 0) { skip--; return; }
                        switch (key) {
                            case "t": text = false; break;
                            case "p": finish(); break;
                            case "tc":
                                if (table == 1 && cell != null) {
                                    if (row.size() >= 256) throw new Limit();
                                    row.add(cell); cell = null;
                                }
                                break;
                            case "tr": if (table == 1) { tableRow(row, header); header = false; } break;
                            case "tbl": if (--table == 0) y += 18; break;
                        }
                    } else if (skip == 0 && text && p != null) p.add(r.getText(), style);
                }
            });
        }
    }

    private void legacy(File file) throws Exception {
        try (InputStream in = new BufferedInputStream(new FileInputStream(file));
             Closeable book = (Closeable)cls("org.apache.poi.hwpf.HWPFDocument")
                     .getConstructor(InputStream.class).newInstance(in)) {
            Object range = call(book, "getRange"), pictures = call(book, "getPicturesTable");
            int count = (Integer)call(range, "numParagraphs");
            for (int i = 0; i < count; i++) {
                Object p = call(range, "getParagraph", i);
                if ((Boolean)call(p, "isInTable")) {
                    Object table = call(range, "getTable", p);
                    for (int t = 0; t < (Integer)call(table, "numRows"); t++) {
                        Object row = call(table, "getRow", t);
                        List<Para> cells = new ArrayList<>();
                        for (int j = 0; j < (Integer)call(row, "numCells"); j++) {
                            Para cell = new Para();
                            cell.add(clean((String)call(call(row, "getCell", j), "text")), new Style());
                            cells.add(cell);
                        }
                        tableRow(cells, t == 0);
                    }
                    i += Math.max(1, (Integer)call(table, "numParagraphs")) - 1;
                    y += 15;
                    continue;
                }
                Para line = new Para();
                int level = ((Number)call(p, "getStyleIndex")).intValue();
                if (level > 0 && level <= 9) line.heading = level;
                int runs = (Integer)call(p, "numCharacterRuns");
                for (int n = 0; n < runs; n++) {
                    Object run = call(p, "getCharacterRun", n);
                    if ((Boolean)call(run, "isMarkedDeleted") || (Boolean)call(run, "isVanished")) continue;
                    if ((Boolean)call(pictures, "hasPicture", run)) {
                        paragraph(line);
                        line = new Para();
                        Object pic = call(pictures, "extractPicture", run, false);
                        if (pic != null) image(new ByteArrayInputStream((byte[])call(pic, "getContent")), 0, 0);
                        continue;
                    }
                    Style style = new Style();
                    style.bold = (Boolean)call(run, "isBold");
                    style.italic = (Boolean)call(run, "isItalic");
                    style.size = (Integer)call(run, "getFontSize");
                    line.add(clean((String)call(run, "text")), style);
                }
                paragraph(line);
            }
        }
    }

    private static String clean(String s) { return s.replaceAll("[\\p{Cc}&&[^\\t]]", ""); }

    private void plain(File file) throws IOException {
        if (file.length() > 4L << 20) throw new Limit();
        ByteBuffer data = ByteBuffer.wrap(Files.readAllBytes(file.toPath()));
        String text;
        boolean unicode = data.remaining() >= 2 && (data.getShort(0) == (short)0xFEFF || data.getShort(0) == (short)0xFFFE);
        try {
            text = (unicode ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8).newDecoder().decode(data).toString();
        } catch (CharacterCodingException ex) {
            data.rewind();
            text = Charset.forName("GB18030").newDecoder().decode(data).toString();
        }
        try (BufferedReader in = new BufferedReader(new StringReader(text))) {
            for (String line; (line = in.readLine()) != null;) {
                if (line.isEmpty()) { paragraph(new Para()); continue; }
                for (int i = 0; i < line.length();) {
                    int end = Math.min(i + 8000, line.length());
                    if (end < line.length() && Character.isLowSurrogate(line.charAt(end))) --end;
                    Para para = new Para();
                    para.add(line.substring(i, end), new Style());
                    paragraph(para);
                    i = end;
                }
            }
        }
    }

    static RichDocument open(File file, String type, String term) throws Exception {
        RichDocument model = new RichDocument(term);
        VisualPage result = model.result;
        try {
            try {
                if (type.equals("DOCX")) model.modern(file);
                else if (type.equals("DOC")) model.legacy(file);
                else model.plain(file);
            } catch (Limit stop) { model.limited = true; }
            if (model.rows == 0) throw new IOException("无可显示的正文");
            result.total = model.pages.size();
            if (model.pages.get(result.total - 1).isEmpty()) result.total--;
            result.warning = model.limited ? "内容较大，仅显示部分正文" :
                    model.missingImage ? "重排预览，部分图片未显示" : "重排预览，页码与原件可能不同";
            return model;
        } finally { model.sample.dispose(); }
    }

    VisualPage view(String type, int requested) throws IOException {
        VisualPage page = result.frame(requested);
        VisualPage.dimensions(W, H);
        page.image = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = RichOffice.graphics(page.image);
        try {
            for (Painter p : pages.get(page.page - 1)) p.paint(g);
            g.setFont(RichOffice.font(16, Font.PLAIN));
            g.setColor(new Color(0x8292A6));
            g.drawString("FolioDesk     ·     " + page.page + "  /  " + page.total, left, H - 19);
        } finally { g.dispose(); }
        page.title = type + "  ·  重排第 " + page.page + " 页";
        return page;
    }

    static VisualPage render(File file, String type, int requested, String term) throws Exception {
        return open(file, type, term).view(type, requested);
    }
}
