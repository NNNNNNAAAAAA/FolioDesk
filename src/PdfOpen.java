// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;

/** Read only when the user requests opening a PDF. Never alter Windows file associations. */
final class PdfOpen {
    static final int PAGE_LIMIT = 300;
    private static final long FILE_LIMIT = 50 * DeskStart.MB;

    static File editor(String path) throws IOException {
        File file = new File(path);
        if (!file.isAbsolute() || path.startsWith("\\\\") ||
            !file.getName().equalsIgnoreCase("PDFXEdit.exe") || !file.isFile() ||
            !file.toPath().toRealPath().equals(file.toPath().normalize()))
            throw new IOException("找不到已选的 PDF-XChange Editor。请在设置中心重新选择 PDFXEdit.exe。");
        return file.getCanonicalFile();
    }

    static List<String> command(File exe, File pdf, int page) {
        List<String> args = new ArrayList<>();
        args.add(exe.getAbsolutePath());
        if (page > 0) {
            args.add("/A");
            args.add("page=" + page);
        }
        args.add(pdf.getAbsolutePath());
        return args;
    }

    static int fromOcr(File file, String term) {
        return DeskLibrary.ocrView(file, term).page;
    }

    static int fromOcr(String text, String term, int pages) {
        if (text == null || text.isEmpty() || term.isEmpty() || (pages > 1 && text.indexOf('\f') < 0)) return 0;
        String[] parts = text.split("\f", -1);
        for (int i = 0; i < Math.min(pages, parts.length); i++)
            if (PreviewMatch.contains(parts[i], term)) return i + 1;
        return 0;
    }

    // The pinned runtime also contains the full indexing stack. Avoid initializing
    // that stack and its logging backend just to read the text layer of a PDF.
    static String pageClasspath() throws Exception {
        File lib = new File(PDDocument.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI()).getParentFile();
        String classes = DeskStart.classes().getCanonicalPath();
        StringJoiner paths = new StringJoiner(File.pathSeparator);
        paths.add(classes);
        for (String name : new String[]{"jna-3.2.7.jar", "pdfbox-2.0.35.jar", "fontbox-2.0.35.jar",
                "commons-logging-1.3.5.jar", "lucene-core-6.6.3.jar",
                "bcprov-jdk15on-160.jar", "bcpkix-jdk15on-160.jar"}) {
            File jar = new File(lib, name);
            if (!jar.isFile()) return classes + File.pathSeparator + new File(lib, "*");
            paths.add(jar.getAbsolutePath());
        }
        return paths.toString();
    }

    // Do not retain document contents or the search term in a second index.
    // A separate heap and time budget keep unusual PDFs from blocking search or consuming the index heap.
    static int findPage(File pdf, String term, BooleanSupplier cancel) throws InterruptedException {
        if (term.isEmpty() || term.length() > 1024 || pdf.length() > FILE_LIMIT || cancel.getAsBoolean()) return 0;
        Process p = null;
        try {
            String java = new File(System.getProperty("java.home"), "bin/java.exe").getCanonicalPath();
            p = new ProcessBuilder(java, "-Xmx192m", "-Djava.awt.headless=true", "-XX:TieredStopAtLevel=1",
                "-Ddesk.preview.han=" + PreviewMatch.han(), "-Ddesk.preview.ids=" + PreviewMatch.ids(),
                "-XX:+ExitOnOutOfMemoryError", "-cp", pageClasspath(), "PdfOpen")
                .redirectErrorStream(true).start();
            try (DataOutputStream input = new DataOutputStream(p.getOutputStream())) {
                input.writeUTF(pdf.getCanonicalPath());
                input.writeUTF(term);
            }
            final Process child = p;
            final int[] answer = {0};
            Thread drain = new Thread(() -> {
                try (BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = out.readLine()) != null) {
                        if (line.matches("FOLIO_PAGE=[0-9]{1,3}")) answer[0] = Integer.parseInt(line.substring(11));
                    }
                } catch (IOException ignored) {}
            }, "FolioDesk PDF page result");
            drain.setDaemon(true);
            drain.start();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!p.waitFor(100, TimeUnit.MILLISECONDS))
                if (cancel.getAsBoolean() || System.nanoTime() > until) return 0;
            drain.join(500);
            if (!drain.isAlive() && p.exitValue() == 0 && answer[0] > 0 && answer[0] <= PAGE_LIMIT) return answer[0];
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception ignored) {
            // Normal opening still works when the text layer is unavailable.
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
        }
        return 0;
    }

    private static final class Found extends IOException {
        final int page;
        Found(int page) { this.page = page; }
    }

    static int locate(File file, final String term) throws IOException {
        if (!file.isFile() || file.length() > FILE_LIMIT || term.isEmpty()) return 0;
        try (PDDocument pdf = PDDocument.load(file, MemoryUsageSetting.setupMainMemoryOnly(64 * DeskStart.MB))) {
            if (!pdf.getCurrentAccessPermission().canExtractContent()) return 0;
            final StringWriter buffer = new StringWriter();
            PDFTextStripper pages = new PDFTextStripper() {
                @Override protected void endPage(PDPage page) throws IOException {
                    super.endPage(page);
                    if (PreviewMatch.contains(buffer.toString(), term)) throw new Found(getCurrentPageNo());
                    buffer.getBuffer().setLength(0);
                }
            };
            pages.setEndPage(PAGE_LIMIT);
            try { pages.writeText(pdf, buffer); }
            catch (Found match) { return match.page; }
        }
        return 0;
    }

    public static void main(String[] args) {
        try (DataInputStream input = new DataInputStream(System.in)) {
            int page = locate(new File(input.readUTF()), input.readUTF());
            System.out.println("FOLIO_PAGE=" + page);
        } catch (Throwable problem) { System.exit(2); }
    }
}
