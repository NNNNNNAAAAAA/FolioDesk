// SPDX-License-Identifier: EPL-1.0

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import javax.imageio.ImageIO;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.PDFRenderer;

/** Short-lived, memory-limited PDF renderer. Its parent owns the private work directory. */
public final class OcrPage {
    static final int LOCKED = 11;
    static final int INVALID = 12;
    static final int NO_MEMORY = 13;
    static final int PAGE_MISSING = 14;
    static final String READY = "page.png";
    static final String PAGE_COUNT = "page.count";

    private static int render() throws IOException {
        Path work = Paths.get(System.getProperty("java.io.tmpdir"));
        ImageIO.setUseCache(false);
        DataInputStream in = new DataInputStream(System.in);
        File source = new File(in.readUTF());
        int request = in.readInt();
        boolean selected = request < 0;
        int limit = Math.abs(request);
        if (limit < 1 || limit > OcrPages.LIMIT || !source.isFile() || source.length() > 50L * 1024 * 1024) return INVALID;
        int[] pages = new int[limit];
        for (int i = 0; i < limit; i++) {
            pages[i] = selected ? in.readInt() : i + 1;
            if (pages[i] < 1 || pages[i] > OcrPages.LAST || i > 0 && pages[i] <= pages[i - 1]) return INVALID;
        }
        MemoryUsageSetting memory = MemoryUsageSetting.setupMixed(24L << 20, 96L << 20).setTempDir(work.toFile());
        try (PDDocument pdf = PDDocument.load(source, memory)) {
            if (!pdf.getCurrentAccessPermission().canExtractContent()) return LOCKED;
            int total = pdf.getNumberOfPages();
            if (total == 0) return INVALID;
            boolean automatic = Boolean.getBoolean("foliodesk.fill");
            boolean idle = automatic && Boolean.getBoolean("foliodesk.idle");
            if (!automatic && selected && pages[limit - 1] > total) return PAGE_MISSING;
            PDFRenderer renderer = new PDFRenderer(pdf);
            renderer.setSubsamplingAllowed(true);
            int checked = 0, rendered = 0;
            for (int page : pages) {
                if (page > total) break;
                int i = page - 1;
                PDPage current = pdf.getPage(i);
                PDRectangle box = current.getCropBox();
                float edge = Math.max(box.getWidth(), box.getHeight());
                if (!(box.getWidth() > 0) || !(box.getHeight() > 0) || !Float.isFinite(edge)) return INVALID;
                if (automatic && !OcrCoverage.inspect(current).needsOcr) {
                    checked++;
                    continue;
                }
                // Commit preceding native pages before attempting a scan. A
                // failed idle job must always name the actual page to retry.
                if (idle && checked != 0) break;
                rendered |= 1 << checked++;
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
                if (in.read() != 1 || idle) break;
            }
            if (automatic) {
                try (DataOutputStream count = new DataOutputStream(
                        Files.newOutputStream(work.resolve(PAGE_COUNT), StandardOpenOption.CREATE_NEW))) {
                    count.writeInt(total);
                    count.writeInt(checked);
                    count.writeInt(rendered);
                }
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
