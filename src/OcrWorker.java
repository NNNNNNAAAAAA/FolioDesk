// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.Callable;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** The indexing worker owns at most one PDF renderer and one Windows OCR process. */
final class OcrWorker implements Closeable {
    static final int MAX_TEXT = 18000;
    private static final long FILE_TIME = TimeUnit.MINUTES.toNanos(4);
    private static final long PAGE_TIME = TimeUnit.SECONDS.toNanos(75);
    private static final int MAX_OUTPUT = 2 * 1024 * 1024;
    private static final Semaphore OCR = new Semaphore(1, true);
    private final long started = System.nanoTime();
    private final String language;
    private final OcrSession.Report report;
    private final OcrSession.Check gate;
    private final Path scratch;

    private OcrWorker(String language, OcrSession.Report report) throws IOException {
        this(language, report, null);
    }

    private OcrWorker(String language, OcrSession.Report report, OcrSession.Check gate) throws IOException {
        if (!language.matches("[a-zA-Z0-9-]{2,40}")) throw new IOException("OCR 语言设置无效");
        this.language = language;
        this.report = report;
        this.gate = gate;
        scratch = Files.createTempDirectory(DeskLibrary.temp.toPath(), "foliodesk-ocr-");
    }

    static String recognize(File source, int pages, String language) throws Exception {
        return recognize(source, OcrPages.parse(source, "", pages), language);
    }

    static String recognize(File source, OcrPages pages, String language) throws Exception {
        return recognize(source, pages, language, null);
    }

    static String recognize(File source, OcrPages pages, String language, OcrSession.Report report) throws Exception {
        try (OcrWorker worker = new OcrWorker(language, report)) {
            if (OcrPages.pdf(source)) return worker.pdf(source, pages);
            String text = worker.image(source);
            if (text.length() > MAX_TEXT) throw new IOException("识别文字超过单文件保护值，已保留原结果");
            return text;
        }
    }

    static final class IdlePage {
        final String text; // null only when an older cache already covered the last physical page
        final int total;
        IdlePage(String text, int total) { this.text = text; this.total = total; }
    }

    static IdlePage idle(File source, OcrPages pages, String language, OcrSession.Check gate) throws Exception {
        gate.run();
        if (pages.numbers.length != 1) throw new IOException("后台一次仅识别一页。");
        try (OcrWorker worker = new OcrWorker(language, null, gate)) {
            if (!OcrPages.pdf(source)) return new IdlePage(worker.image(source), 0);
            String result = worker.pdf(source, pages);
            int total;
            try (DataInputStream input = new DataInputStream(
                    Files.newInputStream(worker.scratch.resolve(OcrPage.PAGE_COUNT), LinkOption.NOFOLLOW_LINKS))) {
                total = input.readInt();
                if (total < 1 || (result == null) != (pages.numbers[0] > total) || input.read() != -1)
                    throw new IOException("无法核对 PDF 页数。");
            }
            return new IdlePage(result, total);
        }
    }

    @Override public void close() throws IOException {
        // Windows may hold an image briefly after its reader has exited. Only clear
        // regular files in this run's private folder. Never recurse or follow links.
        for (int attempt = 0;; attempt++) {
            try {
                BasicFileAttributes a = Files.readAttributes(scratch, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!a.isDirectory() || a.isOther() || a.isSymbolicLink())
                    throw new IOException("OCR 临时目录已改变，已停止清理。");
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(scratch)) {
                    for (Path path : entries)
                        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(path);
                }
                Files.deleteIfExists(scratch);
                return;
            } catch (FileSystemException e) {
                if (attempt >= 8) throw e;
                try { Thread.sleep(100); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw e; }
            }
        }
    }

    private void checkDeadline(long phase) throws IOException {
        if (gate != null) gate.run();
        DeskLibrary.check();
        long now = System.nanoTime();
        if (now - started >= FILE_TIME || now - phase >= PAGE_TIME) throw new IOException("OCR 超时，已停止当前文件");
    }

    private static void finish(Process process) throws Exception {
        if (process.isAlive()) {
            process.destroyForcibly();
            if (!process.waitFor(5, TimeUnit.SECONDS)) throw new IOException("OCR 进程未能及时退出");
        }
        process.getInputStream().close();
        process.getErrorStream().close();
        process.getOutputStream().close();
    }

    private String pdf(File source, OcrPages pages) throws Exception {
        String java = new File(System.getProperty("java.home"), "bin/java.exe").getCanonicalPath();
        String cp = PdfOpen.pageClasspath();
        // Reuse only PDFBox's small system-font catalog, never rendered pages.
        Path fonts = DeskLibrary.base.toPath();
        Path catalog = fonts.resolve(".pdfbox.cache");
        if (Files.exists(catalog, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(catalog, LinkOption.NOFOLLOW_LINKS))
            fonts = scratch;
        ProcessBuilder command = new ProcessBuilder(java, "-Xmx192m", "-Djava.awt.headless=true", "-XX:TieredStopAtLevel=1",
                "-Djava.io.tmpdir=" + scratch, "-Dpdfbox.fontcache=" + fonts, "-Dfoliodesk.pageCount=" + (gate != null),
                "-cp", cp, "OcrPage");
        Path ready = scratch.resolve(OcrPage.READY);
        byte[] discard = new byte[8192];
        int output = 0;
        StringBuilder text = new StringBuilder();
        long phase = System.nanoTime();
        Process renderer = command.directory(DeskLibrary.temp).redirectErrorStream(true).start();
        try (DataOutputStream input = new DataOutputStream(renderer.getOutputStream())) {
            input.writeUTF(source.getCanonicalPath());
            input.writeInt(pages.explicit ? -pages.numbers.length : pages.numbers.length);
            if (pages.explicit) for (int page : pages.numbers) input.writeInt(page);
            input.flush();
            int received = 0;
            while (!renderer.waitFor(100, TimeUnit.MILLISECONDS)) {
                checkDeadline(phase);
                InputStream messages = renderer.getInputStream();
                while (messages.available() > 0) {
                    int n = messages.read(discard);
                    if (n < 0) break;
                    output += n;
                    if (output > MAX_OUTPUT) throw new IOException("PDF 渲染输出过大");
                }
                if (!Files.isRegularFile(ready, LinkOption.NOFOLLOW_LINKS)) continue;
                if (received >= pages.numbers.length) throw new IOException("PDF 渲染页数异常");
                if (received++ > 0) text.append('\f');
                text.append(image(ready.toFile()));
                Files.delete(ready);
                if (text.length() > MAX_TEXT)
                    throw new IOException("识别文字超过单文件保护值，请选择较少的 PDF 页。");
                input.write(1);
                input.flush();
                phase = System.nanoTime();
            }
            checkDeadline(phase);
            switch (renderer.exitValue()) {
                case OcrPage.PAGE_MISSING:
                    if (gate != null) return null;
                    throw new IOException("选择的页码超出此 PDF 的总页数，请检查页码。");
                case OcrPage.LOCKED: throw new IOException("此 PDF 已加密或限制文本提取");
                case OcrPage.NO_MEMORY: throw new IOException("此 PDF 渲染超出内存保护值");
                case 0:
                    if (received > 0 && (!pages.explicit || received == pages.numbers.length)) return text.toString();
                    break;
                default: break;
            }
            throw new IOException("无法渲染 PDF，请检查文件是否损坏。");
        } finally {
            finish(renderer);
        }
    }

    // The preview and index have separate executors. Yield between PDF pages
    // and keep both cancellation and the original deadlines active in the queue.
    static <T> T serial(OcrSession.Check check, Callable<T> work) throws Exception {
        while (!OCR.tryAcquire(75, TimeUnit.MILLISECONDS)) check.run();
        try {
            check.run();
            return work.call();
        } finally { OCR.release(); }
    }

    private String image(File source) throws Exception {
        long phase = System.nanoTime();
        return serial(() -> checkDeadline(phase), () -> readImage(source, phase));
    }

    private String readImage(File source, long phase) throws Exception {
        boolean multi = OcrSession.multi(language);
        ProcessBuilder command = multi ? OcrSession.command("-Session") : OcrSession.command("-Language", language);
        Process proc = command.directory(DeskLibrary.temp).start();
        try {
            // Send the local path on stdin so command lines don't reveal document names.
            OutputStream stdin = proc.getOutputStream();
            stdin.write((source.getCanonicalPath() + "\n").getBytes(StandardCharsets.UTF_8));
            if (multi) {
                stdin.flush();
                OcrSession session = new OcrSession(proc, () -> checkDeadline(phase));
                OcrSession.Result page = session.recognize(language);
                if (report != null) report.add(page);
                return ViewOcr.layout(page, 0, 0).text.toString();
            }
            stdin.close();
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            InputStream stdout = proc.getInputStream();
            byte[] buffer = new byte[8192];
            boolean done;
            do {
                done = proc.waitFor(100, TimeUnit.MILLISECONDS);
                checkDeadline(phase);
                while (done || stdout.available() > 0) {
                    int n = stdout.read(buffer);
                    if (n < 0) break;
                    if (text.size() + n > MAX_OUTPUT) throw new IOException("OCR 输出超过保护值");
                    text.write(buffer, 0, n);
                }
            } while (!done);
            if (proc.exitValue() == 21) throw new IOException("OCR 语言包不可用，请检查 Windows 语言设置。");
            if (proc.exitValue() == 22) throw new IOException("图片像素尺寸超过 OCR 保护值。");
            if (proc.exitValue() != 0) throw new IOException("识别失败，请检查图片及 Windows OCR 组件。");
            String data = text.toString("UTF-8").replace("\f", "\n").trim();
            return data.replaceAll("(?<=\\p{IsHan})[ \\t]+(?=\\p{IsHan})", "");
        } finally {
            finish(proc);
        }
    }
}
