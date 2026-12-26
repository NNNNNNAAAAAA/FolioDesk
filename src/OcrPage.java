// SPDX-License-Identifier: EPL-1.0

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import javax.imageio.ImageIO;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.PDFRenderer;

/** Short-lived, memory-limited PDF renderer. Its parent owns the private work directory. */
public final class OcrPage {
    static final int LOCKED = 11;
    static final int INVALID = 12;
    static final int NO_MEMORY = 13;
    static final String READY = "page.png";

    private static int render() throws IOException {
        Path work = Paths.get(System.getProperty("java.io.tmpdir"));
        ImageIO.setUseCache(false);
        DataInputStream in = new DataInputStream(System.in);
        File source = new File(in.readUTF());
        int limit = in.readInt();
        if (limit < 1 || limit > 10 || !source.isFile() || source.length() > 50L * 1024 * 1024) return INVALID;
        MemoryUsageSetting memory = MemoryUsageSetting.setupMixed(24L << 20, 96L << 20).setTempDir(work.toFile());
        try (PDDocument pdf = PDDocument.load(source, memory)) {
            if (!pdf.getCurrentAccessPermission().canExtractContent()) return LOCKED;
            if (pdf.getNumberOfPages() == 0) return INVALID;
            PDFRenderer renderer = new PDFRenderer(pdf);
            renderer.setSubsamplingAllowed(true);
            for (int i = 0; i < Math.min(limit, pdf.getNumberOfPages()); i++) {
                PDRectangle box = pdf.getPage(i).getCropBox();
                float edge = Math.max(box.getWidth(), box.getHeight());
                if (!(box.getWidth() > 0) || !(box.getHeight() > 0) || !Float.isFinite(edge)) return INVALID;
                BufferedImage image = renderer.renderImage(i, Math.min(3.0f, 2000.0f / edge));
                Path part = work.resolve("render.part");
                try (OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW)) {
                    if (!ImageIO.write(image, "png", out)) return INVALID;
                } finally {
                    image.flush();
                }
                // Signal completion by renaming the closed file. Wait for the parent
                // to consume it before rendering another page. EOF means parent exit.
                Files.move(part, work.resolve(READY), StandardCopyOption.ATOMIC_MOVE);
                if (in.read() != 1) break;
            }
        }
        return 0;
    }

    public static void main(String[] args) {
        try {
            System.exit(render());
        } catch (InvalidPasswordException e) {
            System.exit(LOCKED);
        } catch (OutOfMemoryError e) {
            System.exit(NO_MEMORY);
        } catch (Exception e) {
            System.exit(INVALID);
        }
    }
}
