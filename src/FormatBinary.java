// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import javax.swing.text.DefaultStyledDocument;
import javax.swing.text.rtf.RTFEditorKit;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * Isolate legacy Office, RTF and embedded PDF parsers from the search JVM.
 * The child sees bounded byte buffers, never a path supplied by a document.
 * Only one child is retained for the duration of a format update.
 */
final class FormatBinary implements AutoCloseable {
    interface Check { void run() throws IOException; }
    private final java.util.Set<String> warm = new java.util.HashSet<>();
    private Process child;
    boolean cold(String kind) { return child == null || !child.isAlive() || !warm.contains(kind); }
    private ExecutorService pipe;
    private DataInputStream in;
    private DataOutputStream out;

    private void start() throws IOException {
        if (child != null && child.isAlive()) return;
        close();
        File bin = new File(System.getProperty("java.home"), "bin");
        File exe = new File(bin, File.separatorChar == '\\' ? "java.exe" : "java");
        String temp = System.getProperty("java.io.tmpdir");
        child = new ProcessBuilder(exe.getAbsolutePath(), "-Xms8m", "-Xmx96m", "-Xss1m", "-XX:+UseSerialGC",
                "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-Duser.home=" + temp,
                "-Djava.io.tmpdir=" + temp, "-Dpdfbox.fontcache=" + temp, "-cp",
                System.getProperty("java.class.path"), "FormatBinary").redirectErrorStream(true).start();
        in = new DataInputStream(new BufferedInputStream(child.getInputStream()));
        out = new DataOutputStream(new BufferedOutputStream(child.getOutputStream()));
        pipe = Executors.newSingleThreadExecutor(job -> {
            Thread t = new Thread(job, "FolioDesk document reader");
            t.setDaemon(true);
            return t;
        });
    }

    String text(String kind, byte[] input, Check check) throws IOException {
        check.run();
        if (input.length > FormatDocuments.MAX_SOURCE) throw new FormatDocuments.Limit();
        try { start(); }
        catch (IOException unavailable) { throw new FormatDocuments.Retry(unavailable); }
        DataOutputStream toChild = out;
        DataInputStream fromChild = in;
        Future<String> reply = pipe.submit(() -> {
            toChild.writeUTF(kind);
            toChild.writeInt(input.length);
            toChild.write(input);
            toChild.flush();
            int n = fromChild.readInt();
            if (n == -1) return "";
            if (n < 0 || n > FormatDocuments.MAX_CHARS * 4) throw new IOException("读取器返回的文档过长");
            byte[] data = new byte[n];
            fromChild.readFully(data);
            return new String(data, StandardCharsets.UTF_8);
        });
        try {
            for (;;) {
                check.run();
                try {
                    String result = reply.get(100, TimeUnit.MILLISECONDS);
                    warm.add(kind);
                    return result;
                }
                catch (TimeoutException pending) { /* check the caller's deadline */ }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已停止文档解析");
        } catch (ExecutionException failed) {
            close();
            throw new FormatDocuments.Retry(failed);
        } finally {
            if (!reply.isDone()) {
                reply.cancel(true);
                close();
            }
        }
    }

    @Override public void close() {
        Process p = child;
        child = null;
        warm.clear();
        if (p != null) {
            if (p.isAlive()) p.destroyForcibly();
            try { p.getInputStream().close(); } catch (IOException ignored) {}
            try { p.getOutputStream().close(); } catch (IOException ignored) {}
        }
        if (pipe != null) pipe.shutdownNow();
        pipe = null;
        in = null;
        out = null;
    }

    private static String parse(String kind, byte[] data) throws Exception {
        ByteArrayInputStream bytes = new ByteArrayInputStream(data);
        if ("pdf".equals(kind)) {
            try (PDDocument pdf = PDDocument.load(bytes, MemoryUsageSetting.setupMainMemoryOnly(32L << 20))) {
                if (pdf.isEncrypted() || !pdf.getCurrentAccessPermission().canExtractContent()
                        || pdf.getNumberOfPages() > 120) return "";
                return new PDFTextStripper().getText(pdf);
            }
        }
        if ("rtf".equals(kind)) {
            DefaultStyledDocument doc = new DefaultStyledDocument();
            new RTFEditorKit().read(bytes, doc, 0);
            return doc.getText(0, doc.getLength());
        }
        String reader;
        switch (kind) {
            case "doc": reader = "hwpf.extractor.WordExtractor"; break;
            case "xls": reader = "hssf.extractor.ExcelExtractor"; break;
            case "ppt": reader = "hslf.extractor.PowerPointExtractor"; break;
            default: throw new IOException("未知文档类型");
        }
        // Use the POI libraries already present in the pinned DocFetcher runtime.
        Class<?> ole = Class.forName("org.apache.poi.poifs.filesystem.POIFSFileSystem");
        Class<?> extractor = Class.forName("org.apache.poi." + reader);
        try (Closeable fs = (Closeable)ole.getConstructor(InputStream.class).newInstance(bytes);
             Closeable parser = (Closeable)extractor.getConstructor(ole).newInstance(fs)) {
            return (String)extractor.getMethod("getText").invoke(parser);
        }
    }

    public static void main(String[] args) throws IOException {
        DataInputStream source = new DataInputStream(new BufferedInputStream(System.in));
        DataOutputStream sink = new DataOutputStream(new BufferedOutputStream(System.out));
        PrintStream quiet = new PrintStream(new OutputStream() {
            @Override public void write(int ignored) {}
            @Override public void write(byte[] b, int off, int len) {}
        });
        System.setOut(quiet);
        System.setErr(quiet);
        java.util.Timer guard = new java.util.Timer(true);
        for (;;) {
            String kind;
            try { kind = source.readUTF(); } catch (EOFException done) { return; }
            int n = source.readInt();
            if (n < 0 || n > FormatDocuments.MAX_SOURCE) return;
            byte[] data = new byte[n];
            source.readFully(data);
            java.util.TimerTask timeout = new java.util.TimerTask() {
                @Override public void run() { Runtime.getRuntime().halt(124); }
            };
            guard.schedule(timeout, 35000L);
            byte[] result = null;
            try {
                String text = parse(kind, data);
                if (text != null && text.length() <= FormatDocuments.MAX_CHARS)
                    result = text.getBytes(StandardCharsets.UTF_8);
            } catch (Exception | LinkageError | StackOverflowError ignored) {
                // A failed reader may never cause binary garbage to enter the index.
            } finally { timeout.cancel(); }
            sink.writeInt(result == null ? -1 : result.length);
            if (result != null) sink.write(result);
            sink.flush();
        }
    }
}
