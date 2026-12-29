// SPDX-License-Identifier: EPL-1.0
import java.awt.geom.Point2D;
import java.io.IOException;
import java.util.List;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.util.Matrix;
import org.apache.pdfbox.util.Vector;

/** One automatic page in the bounded PDF child. Never extract or cache native
 * text. Count useful glyphs and locate painted images, including nested forms. */
final class OcrCoverage extends PDFGraphicsStreamEngine {
    enum Kind {
        BLANK(false), TEXT(false), SCAN(true), MIXED(true), UNCERTAIN(true);
        final boolean needsOcr;
        Kind(boolean needsOcr) { this.needsOcr = needsOcr; }
    }

    private static final int GRID = 20;
    private final boolean[] image = new boolean[GRID * GRID];
    private final int[] letters = new int[GRID * GRID];
    private final PDRectangle box;
    private final Point2D.Float point = new Point2D.Float();
    private int operators, glyphs, readable, unmapped, paths;
    private boolean painted;

    private OcrCoverage(PDPage page) {
        super(page);
        box = page.getCropBox();
    }

    static Kind inspect(PDPage page) {
        try {
            OcrCoverage coverage = new OcrCoverage(page);
            coverage.processPage(page);
            return coverage.result();
        } catch (IOException | RuntimeException unsupported) {
            // A probe never turns a parse failure into a "completed" blank page.
            return Kind.UNCERTAIN;
        }
    }

    private Kind result() {
        if (unmapped > 0 && unmapped * 3 > readable) return Kind.UNCERTAIN;
        if (readable == 0) {
            if (painted) return Kind.SCAN;
            // Outlined text and unusual fonts need the regular raster path.
            return paths > 3 || glyphs > 0 ? Kind.UNCERTAIN : Kind.BLANK;
        }
        int area = 0, inside = 0, occupied = 0;
        for (int i = 0; i < image.length; i++) {
            if (!image[i]) continue;
            area++;
            if (letters[i] > 0) { inside += letters[i]; occupied++; }
        }
        // A logo next to normal text is not a scan. A page number or title
        // must not suppress a large scanned body. A substantial searchable
        // layer spread across the image already belongs to the normal index.
        if (area >= GRID * GRID / 10 && (inside < 32 || occupied * 20 < area))
            return Kind.MIXED;
        return Kind.TEXT;
    }

    @Override protected void processOperator(Operator op, List<COSBase> args) throws IOException {
        if (++operators > 100000) throw new IOException();
        super.processOperator(op, args);
    }

    @Override protected void showGlyph(Matrix text, PDFont font, int code, Vector advance) throws IOException {
        if (++glyphs > 50000) throw new IOException();
        String s = font.toUnicode(code);
        if (s == null || s.isEmpty() || s.indexOf('\ufffd') >= 0) { unmapped++; return; }
        int x = (int)Math.floor(gridX(text.getTranslateX()));
        int y = (int)Math.floor(gridY(text.getTranslateY()));
        if (x < 0 || y < 0 || x >= GRID || y >= GRID) return;
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            if (Character.isLetterOrDigit(cp)) {
                letters[y * GRID + x]++;
                readable++;
                break;
            }
            i += Character.charCount(cp);
        }
    }

    private float gridX(float x) { return GRID * (x - box.getLowerLeftX()) / box.getWidth(); }
    private float gridY(float y) { return GRID * (y - box.getLowerLeftY()) / box.getHeight(); }

    @Override public void drawImage(PDImage bitmap) throws IOException {
        // The unit square is mapped by the graphics state, not the embedded
        // pixel dimensions. Unioning cells handles tiled scans and overlaps.
        Matrix m = getGraphicsState().getCurrentTransformationMatrix();
        float left = GRID, bottom = GRID, right = 0, top = 0;
        for (int i = 0; i < 4; i++) {
            Point2D.Float p = m.transformPoint(i & 1, i >> 1);
            float x = gridX(p.x), y = gridY(p.y);
            left = Math.min(left, x);
            right = Math.max(right, x);
            bottom = Math.min(bottom, y);
            top = Math.max(top, y);
        }
        if (right <= 0 || top <= 0 || left >= GRID || bottom >= GRID) return;
        painted = true;
        int x0 = Math.max(0, Math.round(left)), x1 = Math.min(GRID, Math.round(right));
        int y0 = Math.max(0, Math.round(bottom)), y1 = Math.min(GRID, Math.round(top));
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) image[y * GRID + x] = true;
    }

    @Override public Point2D getCurrentPoint() { return point; }
    @Override public void moveTo(float x, float y) { point.setLocation(x, y); }
    @Override public void lineTo(float x, float y) { point.setLocation(x, y); paths++; }
    @Override public void curveTo(float a, float b, float c, float d, float x, float y) { lineTo(x, y); }
    @Override public void appendRectangle(Point2D a, Point2D b, Point2D c, Point2D d) { point.setLocation(a); paths++; }
    @Override public void clip(int rule) {}
    @Override public void closePath() {}
    @Override public void endPath() {}
    @Override public void strokePath() {}
    @Override public void fillPath(int rule) {}
    @Override public void fillAndStrokePath(int rule) {}
    @Override public void shadingFill(COSName name) {}
}
