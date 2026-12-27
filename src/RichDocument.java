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
    private static final int W = 1152, H = 1584, EDGE = 65, USABLE = W - EDGE * 2;
    private static final Color INK = new Color(0x243447), TITLE = new Color(0x174579);
    private final Graphics2D sample = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics();
    private interface Painter { void paint(Graphics2D g); }
    private final List<List<Painter>> pages = new ArrayList<>();
    private final VisualPage result = new VisualPage();
    private final String term;
    private int y = EDGE, chars, rows, images;
    private long imagePixels;
    private boolean limited, missingImage;
    private static final class Limit extends IOException {}

    private RichDocument(String term) { this.term = term; pages.add(new ArrayList<>()); }

    private static final class Style {
        boolean bold, italic, hidden;
        int size;
        Color color;
    }

    private static final class Run {
        final int from, to;
        final Style style;
        Run(int from, int to, Style style) { this.from = from; this.to = to; this.style = style; }
    }

    private static final class Para {
        final StringBuilder text = new StringBuilder();
        final List<Run> runs = new ArrayList<>();
        int heading;
        void add(String s, Style style) throws Limit {
            if (s.isEmpty() || style.hidden) return;
            if (text.length() + s.length() > 32000 || runs.size() > 8000) throw new Limit();
            int left = text.length();
            text.append(s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' '));
            runs.add(new Run(left, text.length(), style));
        }
    }

    private void room(int height) throws Limit {
        if (y + height > H - EDGE) newPage();
    }

    private void newPage() throws Limit {
        if (pages.size() >= 350) throw new Limit();
        if (pages.get(pages.size() - 1).isEmpty()) { y = EDGE; return; }
        pages.add(new ArrayList<>());
        y = EDGE;
    }

    private void paint(Painter p) throws Limit {
        if (++rows > 12500) throw new Limit();
        pages.get(pages.size() - 1).add(p);
    }

    private VisualPage.Spot hit(String text) {
        return result.add(pages.size(), "预览 " + pages.size() + "  " + text);
    }

    private void paragraph(Para para) throws IOException {
        String text = para.text.toString();
        if (text.trim().isEmpty()) { y += 14; return; }
        if ((chars += text.length()) > 300000) throw new Limit();
        int heading = para.heading;
        int base = heading == 0 ? 23 : heading == 1 ? 40 : heading == 2 ? 33 : 28;
        AttributedString attr = new AttributedString(text);
        for (Run run : para.runs) {
            Style style = run.style;
            int size = style.size > 0 ? Math.max(17, Math.min(42, style.size)) : base;
            if (heading > 0) size = Math.max(size, base);
            int kind = (style.bold || heading > 0 ? Font.BOLD : 0) | (style.italic ? Font.ITALIC : 0);
            attr.addAttribute(TextAttribute.FONT, RichOffice.font(size, kind), run.from, run.to);
            Color color = style.color;
            if (color == null || color.getRed() + color.getGreen() + color.getBlue() > 600)
                color = heading == 0 ? INK : TITLE;
            attr.addAttribute(TextAttribute.FOREGROUND, color, run.from, run.to);
        }
        LineBreakMeasurer breaker = new LineBreakMeasurer(attr.getIterator(), sample.getFontRenderContext());
        FragmentSearch.Needle needle = term.isEmpty() ? null : new FragmentSearch.Needle(term);
        int[] range = needle == null ? null : needle.find(text, 0);
        VisualPage.Spot active = null;
        if (heading > 0) y += 12;
        while (breaker.getPosition() < text.length()) {
            int from = breaker.getPosition();
            TextLayout layout = breaker.nextLayout(USABLE);
            int to = breaker.getPosition();
            if (layout == null || to <= from) throw new Limit();
            int line = (int)Math.ceil(layout.getAscent() + layout.getDescent() + layout.getLeading() + 6);
            room(line);
            int baseline = y + (int)Math.ceil(layout.getAscent());
            paint(g -> layout.draw(g, EDGE, baseline));
            while (range != null && range[0] < to) {
                if (active == null || active.page != pages.size()) {
                    int start = Math.max(0, range[0] - 12);
                    active = hit(text.substring(start, Math.min(text.length(), range[1] + 30)));
                }
                if (active != null) {
                    Rectangle2D shape = layout.getLogicalHighlightShape(Math.max(0, range[0] - from),
                            Math.min(range[1], to) - from).getBounds2D();
                    Rectangle r = shape.getBounds();
                    r.translate(EDGE, baseline);
                    active.box(r);
                }
                if (range[1] > to) break;
                range = needle.find(text, range[1]);
                active = null;
            }
            y += line;
        }
        y += heading == 0 ? 10 : 15;
    }

    private void image(InputStream data) throws IOException {
        if (++images > 16 || imagePixels >= 5_000_000L) { missingImage = true; return; }
        try (ImageInputStream in = ImageIO.createImageInputStream(data)) {
            BufferedImage image = DocumentRenderer.decode(in, 980);
            imagePixels += (long)image.getWidth() * image.getHeight();
            int w = image.getWidth(), h = image.getHeight();
            room(h + 14);
            int drawY = y;
            paint(g -> g.drawImage(image, (W - w) / 2, drawY, null));
            y += h + 14;
        } catch (Limit stop) { throw stop; }
        catch (IOException | RuntimeException unsupported) { missingImage = true; }
    }

    private void tableRow(List<String> cells, boolean header) throws IOException {
        if (cells.isEmpty()) return;
        Font font = RichOffice.font(19, header ? Font.BOLD : Font.PLAIN);
        FontMetrics fm = sample.getFontMetrics(font);
        for (int first = 0; first < cells.size(); first += 7) {
            int n = Math.min(7, cells.size() - first);
            int step = USABLE / n;
            room(49);
            int top = y;
            for (int i = 0; i < n; i++) {
                String value = cells.get(first + i).trim().replace('\r', ' ').replace('\n', ' ');
                if ((chars += value.length()) > 300000) throw new Limit();
                int left = EDGE + i * step;
                String visible = RichOffice.fit(fm, value, step - 16);
                paint(g -> {
                    g.setColor(header ? new Color(0xDFEAF6) : new Color(0xF9FAFC));
                    g.fillRect(left, top, step, 49);
                    g.setColor(new Color(0xB6C7D9));
                    g.drawRect(left, top, step, 49);
                    g.setFont(font);
                    g.setColor(INK);
                    g.drawString(visible, left + 8, top + 32);
                });
                int[] range = term.isEmpty() ? null : FragmentSearch.find(value, term, 0);
                if (range != null) {
                    VisualPage.Spot spot = hit("表格  " + value.substring(Math.max(0, range[0] - 12)));
                    if (spot != null) spot.box(new Rectangle(left, top, step, 49));
                }
            }
            y += 49;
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
                int table, skip;
                boolean header, text;
                final List<String> row = new ArrayList<>();
                StringBuilder cell;
                void finish() throws IOException {
                    if (p != null) {
                        if (cell != null) {
                            if (cell.length() + p.text.length() > 32000) throw new Limit();
                            cell.append(p.text).append(' ');
                        } else paragraph(p);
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
                            case "tc": if (table == 1) cell = new StringBuilder(); break;
                            case "p": finish(); p = new Para(); break;
                            case "pStyle": if (p != null) p.heading = styles.getOrDefault(value, heading(value)); break;
                            case "r": style = new Style(); break;
                            case "b": style.bold = on; break;
                            case "i": style.italic = on; break;
                            case "vanish": style.hidden = on; break;
                            case "sz": style.size = RichOffice.number(value, 0); break;
                            case "color": if (value.matches("[0-9a-fA-F]{6}"))
                                style.color = new Color(Integer.parseInt(value, 16)); break;
                            case "t": text = true; break;
                            case "tab": if (p != null) p.add("    ", style); break;
                            case "br":
                                finish();
                                if ("page".equals(RichOffice.attr(r, "type"))) newPage();
                                p = new Para();
                                break;
                            case "imagedata":
                            case "blip":
                                if (style.hidden) break;
                                String id = RichOffice.attr(r, key.equals("blip") ? "embed" : "id");
                                String path = book.rel.get(id);
                                if (path == null || !path.startsWith("word/media/")) { missingImage = true; break; }
                                finish();
                                try (InputStream picture = book.part(path, 8L << 20)) { image(picture); }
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
                                    row.add(cell.toString()); cell = null;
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
                        List<String> cells = new ArrayList<>();
                        for (int j = 0; j < (Integer)call(row, "numCells"); j++)
                            cells.add(clean((String)call(call(row, "getCell", j), "text")));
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
                        if (pic != null) image(new ByteArrayInputStream((byte[])call(pic, "getContent")));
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

    static VisualPage render(File file, String type, int requested, String term) throws Exception {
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
            result.choose(requested);
            result.image = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = RichOffice.graphics(result.image);
            try {
                for (Painter p : model.pages.get(result.page - 1)) p.paint(g);
                g.setFont(RichOffice.font(16, Font.PLAIN));
                g.setColor(new Color(0x8292A6));
                g.drawString("FolioDesk     ·     " + result.page + "  /  " + result.total, EDGE, H - 25);
            } finally { g.dispose(); }
            result.title = type + "  ·  预览 " + result.page;
            result.warning = model.limited ? "内容较大，仅显示部分正文" :
                    model.missingImage ? "重排预览，部分图片未显示" : "重排预览，页码与原件可能不同";
            return result;
        } finally { model.sample.dispose(); }
    }
}
