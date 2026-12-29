// SPDX-License-Identifier: EPL-1.0

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.ArrayList;
import java.util.List;

/** Only one raster crosses the process boundary, plus bounded navigation metadata. */
final class VisualPage {
    static final int MAGIC = 0x46445631;
    static final int MAX_SIDE = 2600, MAX_PIXELS = 3_600_000;
    static final int MATCHES = 1500, PAGES = 100000;
    final List<Spot> matches = new ArrayList<>();
    final List<Tab> tabs = new ArrayList<>();
    int page, total;
    String title = "", warning = "";
    boolean capped;
    BufferedImage image;

    static final class Spot {
        final int page;
        final String label;
        final List<Rectangle> boxes = new ArrayList<>();
        boolean ocr;
        Spot(int page, String label) {
            this.page = page;
            this.label = clip(label, 130);
        }
        void box(Rectangle r) {
            if (r != null && !r.isEmpty() && boxes.size() < 64) boxes.add(r);
        }
    }

    static final class Tab {
        final int page;
        final String title;
        Tab(int page, String title) {
            this.page = page;
            this.title = clip(title, 100);
        }
    }

    static String clip(String text, int limit) {
        if (text == null) return "";
        if (text.length() <= limit) return text;
        int n = Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
        return text.substring(0, n) + "…";
    }

    Spot add(int page, String message) {
        if (matches.size() >= MATCHES) { capped = true; return null; }
        Spot spot = new Spot(page, message);
        matches.add(spot);
        return spot;
    }

    int choose(int wanted) throws IOException {
        if (total < 1 || total > PAGES || wanted < 0 || wanted > total)
            throw new IOException("预览页码超出范围");
        page = wanted > 0 ? wanted : matches.isEmpty() ? 1 : matches.get(0).page;
        return page;
    }

    /** A prepared Office layout owns coordinates only, never the displayed raster. */
    VisualPage frame(int wanted) throws IOException {
        VisualPage page = new VisualPage();
        page.total = total;
        page.capped = capped;
        page.warning = warning;
        page.matches.addAll(matches);
        page.tabs.addAll(tabs);
        page.choose(wanted);
        return page;
    }

    static float scale(float width, float height, float max) throws IOException {
        if (!(width > 0 && height > 0) || !Float.isFinite(width) || !Float.isFinite(height))
            throw new IOException("原件尺寸无效");
        // Only the isolated reader sets this flag. Keep the same coordinate
        // transform for PDF text boxes and the image they are drawn over.
        boolean light = Boolean.getBoolean("desk.preview.compact");
        double edge = light ? 1800 : 2300;
        double pixels = light ? 1_900_000.0 : MAX_PIXELS;
        double s = Math.min(max, Math.min(edge / Math.max(width, height),
                Math.sqrt((pixels - 6000.0) / ((double)width * height))));
        if (s * width < 1 || s * height < 1) throw new IOException("原件长宽比例超出预览范围");
        return (float)s;
    }

    static void dimensions(int w, int h) throws IOException {
        if (w < 1 || h < 1 || w > MAX_SIDE || h > MAX_SIDE || (long)w * h > MAX_PIXELS)
            throw new IOException("预览图尺寸超出限制");
    }

    /** Map individual UTF-16 ranges to measured source boxes, never to estimated string offsets. */
    static final class Lines {
        String ocrLanguage = "";
        final StringBuilder text = new StringBuilder();
        private final ArrayList<Glyph> spans = new ArrayList<>();
        private static final class Glyph {
            final int from, to;
            final Rectangle box;
            final boolean vertical;
            Glyph(int from, int to, Rectangle box, boolean vertical) {
                this.from = from;
                this.to = to;
                this.box = box;
                this.vertical = vertical;
            }
        }
        void word(String word, Rectangle box) { word(word, box, false); }
        void word(String word, Rectangle box, boolean vertical) {
            if (word == null || word.isEmpty()) return;
            int start = text.length();
            text.append(word);
            if (box != null) spans.add(new Glyph(start, text.length(), box, vertical));
        }
        void separator(char c) {
            if (text.length() > 0 && text.charAt(text.length() - 1) != c) text.append(c);
        }
        // Compare both ends of a run. Reversed or vertical text on a
        // rotated PDF must not use a separate rectangle for each glyph.
        private static boolean adjacent(Rectangle a, Rectangle b, boolean vertical) {
            int height = vertical ? Math.max(a.width, b.width) : Math.max(a.height, b.height);
            double distance = vertical ? a.getCenterX() - b.getCenterX() : a.getCenterY() - b.getCenterY();
            double gap = vertical ? Math.max(a.y - b.getMaxY(), b.y - a.getMaxY())
                    : Math.max(a.x - b.getMaxX(), b.x - a.getMaxX());
            return Math.abs(distance) <= height * .35 && gap < Math.max(height, 3);
        }
        void locate(VisualPage results, int page, String term, String label) {
            if (term.isEmpty() || text.length() == 0) return;
            String value = text.toString();
            FragmentSearch.Needle needle = PreviewMatch.needle(term);
            int k = 0;
            for (int at = 0; at < value.length();) {
                int[] range = needle.find(value, at);
                if (range == null || range[1] <= at) return;
                String excerpt = value.substring(Math.max(0, range[0] - 11), Math.min(value.length(), range[1] + 22))
                        .replaceAll("\\s+", " ");
                Spot spot = results.add(page, label + "  " + excerpt);
                if (spot == null) return;
                while (k < spans.size() && spans.get(k).to <= range[0]) k++;
                Rectangle previous = null;
                boolean vertical = false;
                for (int j = k; j < spans.size() && spans.get(j).from < range[1]; j++) {
                    Glyph glyph = spans.get(j);
                    Rectangle rect = glyph.box;
                    if (rect.isEmpty()) continue;
                    if (previous != null && vertical == glyph.vertical && adjacent(previous, rect, vertical)) {
                        previous.add(rect);
                    } else {
                        vertical = glyph.vertical;
                        previous = new Rectangle(rect);
                        spot.box(previous);
                    }
                }
                at = range[1];
            }
        }
    }

    static int limit(int n, int min, int max) throws IOException {
        if (n < min || n > max) throw new IOException("预览响应数据异常");
        return n;
    }

    // Row-wise RGB avoids a second image buffer or a persistent temp file.
    void send(DataOutputStream out) throws IOException {
        int w = image.getWidth(), h = image.getHeight();
        dimensions(w, h);
        out.writeInt(MAGIC);
        out.writeInt(page);
        out.writeInt(total);
        out.writeUTF(clip(title, 180));
        out.writeUTF(clip(warning, 160));
        out.writeBoolean(capped);
        out.writeInt(tabs.size());
        for (Tab tab : tabs) { out.writeInt(tab.page); out.writeUTF(tab.title); }
        out.writeInt(matches.size());
        for (Spot item : matches) {
            out.writeInt(item.page);
            out.writeUTF(item.label);
            out.writeInt(item.page == page ? item.boxes.size() : 0);
            if (item.page == page) for (Rectangle r : item.boxes) {
                out.writeInt(r.x); out.writeInt(r.y); out.writeInt(r.width); out.writeInt(r.height);
            }
        }
        out.writeInt(w); out.writeInt(h);
        int[] row = new int[w];
        byte[] rgb = new byte[3 * w];
        for (int y = 0; y < h; y++) {
            image.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0, i = 0; x < w; x++) {
                rgb[i++] = (byte)(row[x] >> 16);
                rgb[i++] = (byte)(row[x] >> 8);
                rgb[i++] = (byte)row[x];
            }
            out.write(rgb);
        }
        out.flush();
    }

    static VisualPage receive(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC) throw new IOException("原版预览不可用");
        VisualPage result = new VisualPage();
        result.page = limit(in.readInt(), 1, PAGES);
        result.total = limit(in.readInt(), result.page, PAGES);
        result.title = clip(in.readUTF(), 180);
        result.warning = clip(in.readUTF(), 160);
        result.capped = in.readBoolean();
        int sheets = limit(in.readInt(), 0, 256);
        for (int i = 0; i < sheets; i++) result.tabs.add(new Tab(limit(in.readInt(), 1, result.total), in.readUTF()));
        int n = limit(in.readInt(), 0, MATCHES);
        for (int i = 0; i < n; i++) {
            Spot item = result.add(limit(in.readInt(), 1, result.total), in.readUTF());
            int count = limit(in.readInt(), 0, 64);
            for (int j = 0; j < count; j++) {
                Rectangle rect = new Rectangle(in.readInt(), in.readInt(), in.readInt(), in.readInt());
                item.box(rect.intersection(new Rectangle(MAX_SIDE, MAX_SIDE)));
            }
        }
        int w = in.readInt(), h = in.readInt();
        dimensions(w, h);
        Rectangle bounds = new Rectangle(w, h);
        for (Spot item : result.matches) {
            item.boxes.replaceAll(r -> r.intersection(bounds));
            item.boxes.removeIf(Rectangle::isEmpty);
        }
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        byte[] rgb = new byte[3 * w];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            in.readFully(rgb);
            for (int x = 0, i = 0; x < w; x++)
                row[x] = ((rgb[i++] & 255) << 16) | ((rgb[i++] & 255) << 8) | (rgb[i++] & 255);
            image.setRGB(0, y, w, 1, row, 0, w);
        }
        result.image = image;
        return result;
    }
}
