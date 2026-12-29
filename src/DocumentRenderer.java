// SPDX-License-Identifier: EPL-1.0

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.imageio.*;
import javax.imageio.stream.ImageInputStream;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.*;

/**
 * On-demand renderer bound to one file version. The launcher limits the separate JVM's heap and
 * lifetime. No browser, Office automation, associated program or external links.
 */
public final class DocumentRenderer {
    static final int INVALID = 4, LOCKED = 5, LARGE = 6, CHANGED = 7;

    static String extension(File file) {
        String name = file.getName();
        return name.substring(name.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT);
    }

    static boolean picture(String type) { return type.matches("PNG|BMP|JPE?G|TIFF?|GIF"); }
    static boolean supports(String type) {
        return picture(type) || type.matches("PDF|PPTX|DOCX?|XLSX?|TXT|CSV|MD|LOG");
    }

    /** JPEG readers return sensor pixels. Respect the same EXIF orientation as Windows OCR. */
    private static int orientation(ImageInputStream input) throws IOException {
        input.mark();
        try {
            if (input.readUnsignedShort() != 0xffd8) return 1;
            for (int i = 0; i < 48 && input.getStreamPosition() < 262144; i++) {
                int marker = input.readUnsignedShort();
                if (marker == 0xffda || marker == 0xffd9 || marker < 0xff00) break;
                int size = input.readUnsignedShort() - 2;
                if (size < 0) break;
                if (marker != 0xffe1 || size < 28) { input.skipBytes(size); continue; }
                byte[] data = new byte[size];
                input.readFully(data);
                java.nio.ByteBuffer tag = java.nio.ByteBuffer.wrap(data);
                if (tag.getInt(0) != 0x45786966 || tag.getShort(4) != 0) continue;
                if (tag.getShort(6) == 0x4949) tag.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                else if (tag.getShort(6) != 0x4d4d) break;
                if (tag.getShort(8) != 42) break;
                int dir = tag.getInt(10) + 6;
                if (dir < 14 || dir > size - 2) break;
                int entries = tag.getShort(dir) & 0xffff;
                for (int j = 0, at = dir + 2; j < entries && at <= size - 12; ++j, at += 12) {
                    if (tag.getShort(at) == 0x112 && tag.getShort(at + 2) == 3 && tag.getInt(at + 4) == 1) {
                        int n = tag.getShort(at + 8);
                        return n >= 1 && n <= 8 ? n : 1;
                    }
                }
                break;
            }
        } catch (EOFException ignored) {
            // Decoding still reports unreadable image data.
        } finally { input.reset(); }
        return 1;
    }

    private static void orient(Graphics2D g, int n, int w, int h) {
        switch (n) {
            case 2: g.translate(w, 0); g.scale(-1, 1); break;
            case 3: g.translate(w, h); g.scale(-1, -1); break;
            case 4: g.translate(0, h); g.scale(1, -1); break;
            case 5: g.rotate(Math.PI / 2); g.scale(1, -1); break;
            case 6: g.translate(h, 0); g.rotate(Math.PI / 2); break;
            case 7: g.translate(h, w); g.rotate(Math.PI / 2); g.scale(-1, 1); break;
            case 8: g.translate(0, w); g.rotate(-Math.PI / 2); break;
            default: break;
        }
    }

    // Only the first frame is shown. Decode with subsampling before allocating a large raster.
    static BufferedImage decode(ImageInputStream input, int maxEdge) throws IOException {
        if (input == null) throw new IOException("预览图片不可用");
        int turn = orientation(input);
        Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
        if (!readers.hasNext()) throw new IOException("当前格式无法预览");
        ImageReader reader = readers.next();
        try {
            reader.setInput(input, true, true);
            int w = reader.getWidth(0), h = reader.getHeight(0);
            if (w < 1 || h < 1 || (long)w * h > 80_000_000L) throw new IOException("图片尺寸超出预览上限");
            float zoom = VisualPage.scale(w, h, Math.min(1f, (float)maxEdge / Math.max(w, h)));
            int step = Math.max(1, (int)Math.floor(1.0 / zoom));
            while ((long)((w + step - 1) / step) * ((h + step - 1) / step) > 8_000_000L) step++;
            ImageReadParam param = reader.getDefaultReadParam();
            param.setSourceSubsampling(step, step, 0, 0);
            BufferedImage src = reader.read(0, param);
            int width = Math.max(1, (int)(w * zoom)), height = Math.max(1, (int)(h * zoom));
            VisualPage.dimensions(width, height);
            BufferedImage out = turn >= 5 ? new BufferedImage(height, width, BufferedImage.TYPE_INT_RGB)
                    : new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            try {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, out.getWidth(), out.getHeight());
                orient(g, turn, width, height);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(src, 0, 0, width, height, null);
            } finally { g.dispose(); src.flush(); }
            return out;
        } finally { reader.dispose(); }
    }

    static VisualPage render(File file, int wanted, String term, boolean scan) throws Exception {
        return render(file, wanted, term, scan, null);
    }

    private static VisualPage render(File file, int wanted, String term, boolean scan, Prepared prepared) throws Exception {
        String type = extension(file);
        if (!file.isFile() || !file.toPath().toRealPath().equals(file.toPath()) || file.length() > 50L << 20
                || !supports(type) || term.length() > 256) throw new IOException("原件不可用");
        ImageIO.setUseCache(false);
        if (type.equals("PDF")) return pdf(file, wanted, term, scan);
        if (picture(type)) {
            VisualPage result = new VisualPage();
            result.total = 1;
            result.choose(wanted);
            try (ImageInputStream in = ImageIO.createImageInputStream(file)) {
                result.image = decode(in, 2300);
                result.title = type + "   " + result.image.getWidth() + " × " + result.image.getHeight();
            }
            if (type.matches("GIF|TIFF?")) result.warning = "仅显示第一帧";
            return result;
        }
        if (prepared != null && !Boolean.getBoolean("desk.preview.compact") &&
                file.length() <= 16L << 20 && type.matches("DOCX?|XLSX?"))
            return prepared.page(type, wanted, term);
        return RichOffice.render(file, type, wanted, term);
    }

    private static VisualPage pdf(File source, int wanted, String term, boolean scan) throws IOException {
        VisualPage result = new VisualPage();
        try (PDDocument pdf = PDDocument.load(source, MemoryUsageSetting.setupMainMemoryOnly(64L << 20))) {
            if (!pdf.getCurrentAccessPermission().canExtractContent()) throw new SecurityException();
            result.total = pdf.getNumberOfPages();
            VisualPage.limit(result.total, 1, VisualPage.PAGES);
            if (!term.isEmpty()) {
                int limit = Math.min(result.total, PdfOpen.PAGE_LIMIT);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                try {
                    if (scan || wanted == 0) {
                        if (result.total > limit) result.warning = "文字层仅扫描前 " + limit + " 页";
                        new PageReader(result, term, 1, limit, until).writeText(pdf, new StringWriter());
                    }
                    if (wanted > 0 && (!scan || wanted > limit))
                        new PageReader(result, term, wanted, wanted, until).writeText(pdf, new StringWriter());
                } catch (Budget limitReached) {
                    result.warning = "文字层扫描已达保护上限，部分页未核对";
                } catch (IOException | RuntimeException missing) {
                    result.warning = "部分文字层无法读取";
                }
            }
            int i = result.choose(wanted) - 1;
            PDFRenderer renderer = new PDFRenderer(pdf);
            renderer.setSubsamplingAllowed(true);
            float scale = pdfScale(pdf.getPage(i));
            result.image = renderer.renderImage(i, scale);
            result.title = "PDF  ·  第 " + result.page + " 页";
            return result;
        }
    }

    private static float pdfScale(PDPage page) throws IOException {
        PDRectangle crop = page.getCropBox();
        return VisualPage.scale(crop.getWidth(), crop.getHeight(), 3f);
    }

    private static final class Budget extends RuntimeException {}

    // PDF-XChange and the visual reader must agree on reading order,
    // variant matching and the same underlying physical page number.
    static int firstPage(PDDocument pdf, String term) throws IOException {
        VisualPage result = new VisualPage();
        int last = Math.min(pdf.getNumberOfPages(), PdfOpen.PAGE_LIMIT);
        PageReader reader = new PageReader(result, term, 1, last, System.nanoTime() + TimeUnit.SECONDS.toNanos(8));
        reader.firstOnly = true;
        try { reader.writeText(pdf, new StringWriter()); }
        catch (Budget stop) { return 0; }
        return result.matches.isEmpty() ? 0 : result.matches.get(0).page;
    }

    /** Use the PDF text matrix and crop box in the same orientation as PDFRenderer. */
    private static final class PageReader extends PDFTextStripper {
        final VisualPage result;
        final String term;
        final long until;
        VisualPage.Lines lines;
        float scale;
        final int first, last;
        int glyphs, number;
        boolean firstOnly;
        PageReader(VisualPage result, String term, int first, int last, long until) throws IOException {
            this.result = result;
            this.term = term;
            this.until = until;
            this.first = first;
            this.last = last;
            setSortByPosition(true);
        }

        @Override protected void processPages(PDPageTree pages) throws IOException {
            // PDFTextStripper's default range filter still walks the whole
            // page tree. A page turn only needs a single direct lookup.
            if (first == last) {
                number = first;
                PDPage page = pages.get(first - 1);
                if (page.hasContents()) processPage(page);
                return;
            }
            for (PDPage page : pages) {
                if (System.nanoTime() > until) throw new Budget();
                if (++number >= first && page.hasContents()) processPage(page);
                if (number >= last || firstOnly && !result.matches.isEmpty()) break;
            }
        }

        @Override protected void startPage(PDPage page) throws IOException {
            if (result.matches.size() >= VisualPage.MATCHES) {
                result.capped = true;
                throw new Budget();
            }
            if (System.nanoTime() > until) throw new Budget();
            super.startPage(page);
            if (!firstOnly) scale = pdfScale(page);
            lines = new VisualPage.Lines();
            glyphs = 0;
        }

        @Override protected void processTextPosition(TextPosition p) {
            // Bound the text stripper before it stores and sorts all glyphs.
            if (++glyphs > 50000 || ((glyphs & 1023) == 0 && System.nanoTime() > until)) throw new Budget();
            super.processTextPosition(p);
        }

        @Override protected void writeString(String text, List<TextPosition> positions) throws IOException {
            for (TextPosition p : positions) {
                String value = p.getUnicode();
                if (value == null || value.isEmpty()) continue;
                if (value.length() == 1 && value.charAt(0) >= '\uFB00' && value.charAt(0) <= '\uFB06')
                    value = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC);
                if (lines.text.length() + value.length() > 200000) throw new Budget();
                if (firstOnly) { lines.word(value, null); continue; }
                float x = p.getX() * scale, y = p.getY() * scale;
                float advance = p.getWidthDirAdj() * scale;
                float height = Math.max(p.getHeightDir(), p.getFontSizeInPt() * .78f) * scale;
                Rectangle box = null;
                int angle = Math.floorMod(p.getRotation() - Math.round(p.getDir()), 360);
                if (Float.isFinite(x) && Float.isFinite(y) && advance > 0 && advance < 10000
                        && height > 0 && height < 10000) {
                    switch (angle) {
                        case 0: box = area(x, y - 1.16f * height, advance, 1.46f * height); break;
                        case 90: box = area(x - .30f * height, y, 1.46f * height, advance); break;
                        case 180: box = area(x - advance, y - .30f * height, advance, 1.46f * height); break;
                        case 270: box = area(x - 1.16f * height, y - advance, 1.46f * height, advance); break;
                    }
                }
                lines.word(value, box, angle == 90 || angle == 270);
            }
        }

        private static Rectangle area(float x, float y, float w, float h) {
            return new Rectangle((int)Math.floor(x), (int)Math.floor(y),
                    (int)Math.ceil(w), (int)Math.ceil(h));
        }

        @Override protected void writeWordSeparator() {
            if (lines != null) lines.separator(' ');
        }

        @Override protected void writeLineSeparator() {
            if (lines != null) lines.separator('\n');
        }

        @Override protected void endPage(PDPage page) throws IOException {
            super.endPage(page);
            if (lines != null) {
                if (firstOnly) {
                    if (PreviewMatch.contains(lines.text.toString(), term)) result.add(number, "");
                } else lines.locate(result, number, term, "第 " + number + " 页");
                lines = null;
            }
        }
    }

    /** One isolated worker, one source. Retain only a bounded parsed model
     * for quick page turns until the existing 12-second idle expiry. All
     * source handles close before sending the raster to the caller. */
    static final class Prepared {
        private final File source;
        private byte[] fingerprint;
        private String phrase;
        private RichWorkbook workbook;
        private RichDocument document;

        Prepared(File source) { this.source = source; }

        private byte[] digest() throws Exception {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            try (InputStream input = new FileInputStream(source)) {
                int count, bytes = 0;
                while ((count = input.read(buf)) >= 0) {
                    if ((bytes += count) > 16 << 20) throw new java.util.ConcurrentModificationException();
                    d.update(buf, 0, count);
                }
            }
            return d.digest();
        }

        VisualPage page(String type, int wanted, String term) throws Exception {
            byte[] current = digest();
            if (fingerprint != null && !java.util.Arrays.equals(fingerprint, current))
                throw new java.util.ConcurrentModificationException();
            fingerprint = current;
            VisualPage result;
            if (type.startsWith("XLS")) {
                if (workbook == null) workbook = RichWorkbook.open(source, type);
                result = workbook.view(wanted, term);
            } else {
                if (!term.equals(phrase)) document = null;
                if (document == null) document = RichDocument.open(source, type, term);
                phrase = term;
                result = document.view(type, wanted);
            }
            Runtime rt = Runtime.getRuntime();
            if (result.total <= 1 || rt.maxMemory() - (rt.totalMemory() - rt.freeMemory()) < 64L << 20) {
                workbook = null;
                document = null;
            }
            return result;
        }
    }

    private static void run(DataOutputStream out, boolean session) throws Exception {
        DataInputStream in = new DataInputStream(new BufferedInputStream(System.in));
        File file = new File(in.readUTF());
        long size = in.readLong(), time = in.readLong();
        Prepared prepared = session ? new Prepared(file) : null;
        for (;;) {
            frame(in, out, file, size, time, prepared);
            if (!session) return;
            String next;
            try { next = in.readUTF(); }
            catch (EOFException closed) { return; }
            if (!file.equals(new File(next)) || in.readLong() != size || in.readLong() != time)
                throw new java.util.ConcurrentModificationException();
        }
    }

    // Frame-local objects, including the result raster, are unreachable before waiting for another page.
    private static void frame(DataInputStream in, DataOutputStream out, File file, long size, long time,
                              Prepared prepared) throws Exception {
        int page = in.readInt();
        String term = SearchVariants.readPreviewTerm(in);
        boolean scan = in.readBoolean();
        if (file.length() != size || file.lastModified() != time) throw new java.util.ConcurrentModificationException();
        VisualPage view = render(file, page, term, scan, prepared);
        if (file.length() != size || file.lastModified() != time) throw new java.util.ConcurrentModificationException();
        view.send(out);
    }

    public static void main(String[] args) {
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(System.out, 65536));
        // Prevent library diagnostics from disclosing content or corrupting the binary stream.
        PrintStream quiet = new PrintStream(new OutputStream() {
            @Override public void write(int b) {}
            @Override public void write(byte[] b, int off, int len) {}
        });
        System.setOut(quiet);
        System.setErr(quiet);
        try { run(out, args.length == 1 && "--session".equals(args[0])); System.exit(0); }
        catch (InvalidPasswordException | SecurityException e) { System.exit(LOCKED); }
        catch (java.util.ConcurrentModificationException e) { System.exit(CHANGED); }
        catch (OutOfMemoryError | StackOverflowError e) { System.exit(LARGE); }
        catch (Throwable problem) { System.exit(INVALID); }
    }
}
