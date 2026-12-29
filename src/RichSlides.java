// SPDX-License-Identifier: EPL-1.0
import java.awt.*;
import java.awt.font.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.text.AttributedString;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;
import javax.xml.stream.XMLStreamReader;
import static javax.xml.stream.XMLStreamConstants.*;

/** Bounded PPTX reader in the preview child. Keep the presentation's actual
 * slide order and coordinates. External links, OLE, macros and transitions
 * are never evaluated. Only the currently requested page decodes pictures. */
final class RichSlides {
    private static final String MAIN = "ppt/presentation.xml";
    private static final Pattern SLIDE = Pattern.compile("ppt/slides/slide[0-9]{1,9}\\.xml");
    private static final int CAP = 300;
    private final List<String> slides = new ArrayList<>();
    private final RichOffice zip;
    private final VisualPage result = new VisualPage();
    private final FragmentSearch.Needle needle;
    private final FontRenderContext context = new FontRenderContext(null, true, true);
    private int width = 12192000, height = 6858000, pixelW, pixelH;
    private double scale;
    private int textRemaining = 1_000_000;
    private int drawings = 10000;
    private int images = 32;
    private int rows = 30000;

    static VisualPage render(File file, int wanted, String term) throws Exception {
        try (RichOffice parts = new RichOffice(file)) {
            return new RichSlides(parts, term).read(wanted);
        }
    }

    private RichSlides(RichOffice zip, String term) {
        this.zip = zip;
        needle = term.isEmpty() ? null : PreviewMatch.needle(term);
    }

    private static int value(XMLStreamReader r, String key) {
        return RichOffice.number(RichOffice.attr(r, key), 0);
    }

    private VisualPage read(int wanted) throws Exception {
        zip.relationships(MAIN);
        zip.parse(MAIN, (r, event, key) -> {
            if (event != START_ELEMENT) return;
            if ("sldSz".equals(key)) {
                width = value(r, "cx");
                height = value(r, "cy");
            } else if ("sldId".equals(key)) {
                String id = "";
                for (int i = 0; i < r.getAttributeCount(); i++)
                    if ("id".equals(r.getAttributeLocalName(i)) && r.getAttributeNamespace(i) != null &&
                            r.getAttributeNamespace(i).endsWith("/relationships")) id = r.getAttributeValue(i);
                String path = zip.rel.get(id);
                if (path == null || !SLIDE.matcher(path).matches() || slides.size() >= 4096)
                    throw new IOException("幻灯片顺序不可用");
                slides.add(path);
            }
        });
        if (width < 914400 || height < 914400 || width > 52000000 || height > 52000000)
            throw new IOException("幻灯片尺寸异常");
        scale = (Boolean.getBoolean("desk.preview.compact") ? 1350.0 : 1800.0) / Math.max(width, height);
        pixelW = (int)Math.round(scale * width);
        pixelH = (int)Math.round(scale * height);
        VisualPage.dimensions(pixelW, pixelH);
        result.total = slides.size();
        if (result.total == 0 || wanted < 0 || wanted > result.total) throw new IOException("页码无效");
        int scan = needle == null ? 0 : Math.min(CAP, slides.size());
        for (int n = 1; n <= scan; n++) readPage(n, wanted, true);
        int page = result.choose(wanted);
        if (result.image == null) readPage(page, page, scan < page);
        result.title = "幻灯片  ·  第 " + page + " 页";
        result.warning = "按原位置近似排版，未还原母版、动画和复杂图表" +
                (needle != null && slides.size() > CAP ? "，仅定位前 " + CAP + " 页及当前页" : "");
        return result;
    }

    private static final class Shape {
        final StringBuilder text = new StringBuilder();
        final List<VisualPage.Spot> matches = new ArrayList<>();
        final List<int[]> ranges = new ArrayList<>();
        int x, y, w, h, fontSize;
        Color fill, ink;
        String image, align = "";
        boolean bold, title;
        void endLine() {
            if (text.length() > 0 && text.charAt(text.length() - 1) != '\n') text.append('\n');
        }
    }

    private final class Slide implements RichOffice.Visitor {
        final List<Shape> shapes = new ArrayList<>();
        String kind = "";
        Shape current;
        boolean text, background;
        int transform, skip, run;
        Color canvas = Color.WHITE;
        public void visit(XMLStreamReader r, int event, String key) throws Exception {
            if (event == START_ELEMENT) {
                if (skip > 0 || "Fallback".equals(key) || "oleObj".equals(key)) { skip++; return; }
                if ("bg".equals(key)) background = true;
                if (current == null && ("sp".equals(key) || "pic".equals(key) || "graphicFrame".equals(key))) {
                    if (--drawings < 0 || shapes.size() >= 600) throw new IOException("幻灯片元素超限");
                    kind = key;
                    shapes.add(current = new Shape());
                }
                if ("srgbClr".equals(key)) {
                    String hex = RichOffice.attr(r, "val");
                    if (hex.matches("[A-Fa-f0-9]{6}")) {
                        Color color = new Color(Integer.parseInt(hex,16));
                        if (background) canvas = color;
                        else if (current != null) {
                            if (run > 0) current.ink = color;
                            else if (current.fill == null) current.fill = color;
                        }
                    }
                }
                if (current == null) return;
                switch (key) {
                    case "ph": current.title = RichOffice.attr(r,"type").matches("title|ctrTitle"); break;
                    case "xfrm": transform++; break;
                    case "off": if (transform > 0) { current.x = value(r,"x"); current.y = value(r,"y"); } break;
                    case "ext": if (transform > 0) { current.w = value(r,"cx"); current.h = value(r,"cy"); } break;
                    case "blip": current.image = zip.rel.get(RichOffice.attr(r,"embed")); break;
                    case "pPr": current.align = RichOffice.attr(r,"algn"); break;
                    case "rPr":
                        run++;
                        if (current.fontSize == 0) current.fontSize = value(r, "sz");
                        current.bold |= RichOffice.attr(r, "b").matches("1|true");
                        break;
                    case "t": text = true; break;
                    case "br": current.endLine(); break;
                }
            } else if (event == END_ELEMENT) {
                if (skip > 0) { skip--; return; }
                if ("bg".equals(key)) background = false;
                if (current == null) return;
                if (key.equals(kind)) { current = null; transform = run = 0; text = false; }
                else if ("t".equals(key)) text = false;
                else if ("rPr".equals(key)) run--;
                else if ("xfrm".equals(key)) transform--;
                else if ("p".equals(key)) current.endLine();
            } else if (text && skip == 0 && current != null) {
                textRemaining -= r.getTextLength();
                if (textRemaining < 0 || current.text.length() + r.getTextLength() > 64000)
                    throw new IOException("幻灯片文本超限");
                current.text.append(r.getText());
            }
        }
    }

    private void readPage(int page, int requested, boolean find) throws Exception {
        String path = slides.get(page - 1);
        zip.relationships(path);
        Slide slide = new Slide();
        zip.parse(path, slide);
        if (find && needle != null) for (Shape box : slide.shapes) {
            String text = box.text.toString();
            for (int at = 0; at < text.length() && !result.capped;) {
                int[] range = needle.find(text, at);
                if (range == null || range[1] <= at) break;
                String label = text.substring(Math.max(0, range[0]-10), Math.min(text.length(),range[1]+24)).replaceAll("\\s+", " ");
                VisualPage.Spot hit = result.add(page, "第 " + page + " 张  " + label);
                if (hit == null) break;
                box.matches.add(hit);
                box.ranges.add(range);
                at = range[1];
            }
        }
        if (requested == page || requested == 0 && result.image == null && !result.matches.isEmpty())
            draw(slide);
    }

    private void draw(Slide slide) throws Exception {
        result.image = new BufferedImage(pixelW, pixelH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = RichOffice.graphics(result.image);
        try {
            g.setColor(slide.canvas);
            g.fillRect(0,0,pixelW,pixelH);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            int fallback = pixelH / 5;
            for (Shape box : slide.shapes) {
                int x = (int)Math.round(scale * box.x), y = (int)Math.round(scale * box.y);
                int w = (int)Math.round(scale * box.w), h = (int)Math.round(scale * box.h);
                if (w < 1 || h < 1) {
                    x = pixelW / 18;
                    y = box.title ? pixelH / 20 : fallback;
                    w = pixelW - x * 2;
                    h = box.title ? pixelH / 7 : pixelH - y;
                    if (!box.title) fallback += pixelH / 4;
                }
                if (x >= pixelW || y >= pixelH || x + w <= 0 || y + h <= 0 || w > 4 * pixelW || h > 4 * pixelH)
                    continue;
                if (box.fill != null) {
                    g.setColor(box.fill);
                    g.fillRect(x,y,w,h);
                }
                if (box.image != null && box.image.startsWith("ppt/media/") && --images >= 0) {
                    try (InputStream input = zip.part(box.image, 8L << 20);
                            ImageInputStream data = ImageIO.createImageInputStream(input)) {
                        BufferedImage photo = DocumentRenderer.decode(data, 1600);
                        g.drawImage(photo, x,y,w,h,null);
                        photo.flush();
                    } catch (IOException | RuntimeException ignored) { /* Keep the rest of the slide. */ }
                }
                if (box.text.length() > 0) drawText(g, box, box.fill == null ? slide.canvas : box.fill, x,y,w,h);
            }
        } finally { g.dispose(); }
    }

    private void drawText(Graphics2D g, Shape box, Color bg, int x, int y, int w, int h) throws IOException {
        int pad = Math.min(12, Math.max(0, w / 20));
        int size = box.fontSize > 0 ? (int)Math.round(box.fontSize * 127.0 * scale) : box.title ? pixelW / 28 : pixelW / 48;
        Font font = RichOffice.font(Math.max(10, Math.min(180,size)), box.bold || box.title ? Font.BOLD : Font.PLAIN);
        int brightness = 3 * bg.getRed() + 6 * bg.getGreen() + bg.getBlue();
        Color ink = box.ink != null ? box.ink : brightness < 1220 ? Color.WHITE : new Color(0x1B263B);
        g.setColor(ink);
        int top = y + 3;
        String text = box.text.toString();
        int mark = 0;
        for (int first = 0; first < text.length() && top < Math.min(y+h+font.getSize(),pixelH);) {
            int end = text.indexOf('\n', first);
            if (end < 0) end = text.length();
            if (end == first) { first++; top += font.getSize(); continue; }
            AttributedString attr = new AttributedString(text.substring(first, end));
            attr.addAttribute(TextAttribute.FONT, font);
            LineBreakMeasurer layout = new LineBreakMeasurer(attr.getIterator(), context);
            while (layout.getPosition() < end-first && top < Math.min(y+h+font.getSize(),pixelH)) {
                if (--rows < 0) throw new IOException("幻灯片行数超限");
                int a = first + layout.getPosition();
                TextLayout line = layout.nextLayout(Math.max(1,w-2*pad));
                int b = first + layout.getPosition();
                if (b <= a) break;
                float left = box.align.equals("ctr") ? x+(w-line.getAdvance())/2 :
                        box.align.equals("r") ? x+w-pad-line.getAdvance() : x+pad;
                float baseline = top + line.getAscent();
                line.draw(g, left, baseline);
                while (mark < box.ranges.size() && box.ranges.get(mark)[1] <= a) mark++;
                for (int i = mark; i < box.ranges.size() && box.ranges.get(i)[0] < b; i++) {
                    int[] match = box.ranges.get(i);
                    Rectangle area = line.getLogicalHighlightShape(Math.max(a,match[0])-a, Math.min(b,match[1])-a).getBounds();
                    area.translate(Math.round(left),Math.round(baseline));
                    box.matches.get(i).box(area.intersection(new Rectangle(0,0,pixelW,pixelH)));
                }
                top += (int)Math.ceil(line.getAscent()+line.getDescent()+line.getLeading()+2);
            }
            first=end+1;
        }
    }
}
