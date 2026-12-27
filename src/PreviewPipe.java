// SPDX-License-Identifier: EPL-1.0

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;
import org.apache.pdfbox.pdmodel.PDDocument;

/** Serial, cancellable bridge to the bounded preview JVM or the local OCR service. */
final class PreviewPipe {
    private static Thread daemon(Runnable r, String name) {
        Thread thread = new Thread(r, name);
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    }

    private static final ExecutorService TASKS = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(1), r -> daemon(r, "FolioDesk preview"),
            new ThreadPoolExecutor.DiscardOldestPolicy());
    private static final ScheduledThreadPoolExecutor WATCH = new ScheduledThreadPoolExecutor(1,
            r -> daemon(r, "FolioDesk preview timeout"));
    static { WATCH.setRemoveOnCancelPolicy(true); }

    /** Hold only the warmed JVM for one reader. A completed request owns no open document. */
    static final class Session implements AutoCloseable {
        private File file;
        private long bytes, stamp, generation;
        private ScheduledFuture<?> timer;
        private Process idle;
        private boolean closed;

        synchronized Process parked() { return idle; }

        synchronized Process take(File source, long size, long modified) {
            if (closed) throw new CancellationException();
            if (idle == null) return null;
            if (!file.equals(source) || stamp != modified || bytes != size || !idle.isAlive()) {
                retire();
                return null;
            }
            Process result = idle;
            idle = null;
            ++generation;
            timer.cancel(false);
            return result;
        }

        synchronized boolean park(Process child, File source, long size, long modified) {
            if (closed || idle != null || !child.isAlive()) return false;
            file = source;
            bytes = size;
            stamp = modified;
            idle = child;
            long token = ++generation;
            timer = WATCH.schedule(() -> {
                synchronized (this) { if (token == generation) retire(); }
            }, 12, TimeUnit.SECONDS);
            return true;
        }

        synchronized void retire() {
            if (idle == null) return;
            final Process previous = idle;
            idle = null;
            ++generation;
            timer.cancel(false);
            WATCH.execute(() -> dispose(previous));
        }

        @Override public synchronized void close() {
            closed = true;
            retire();
        }
    }

    final Session session;
    final DeskUI.Hit hit;
    final DeskStart.Config conf = DeskLibrary.cfg;
    final File file, temp = DeskLibrary.temp, base = DeskLibrary.base;
    final String term;
    final int wanted;
    final boolean scan;
    final Map<Integer, Integer> cached = new TreeMap<>();
    private volatile Process child;
    private volatile boolean cancelled, timeout;
    private long size, modified;

    PreviewPipe(DeskUI.Hit hit, String term, int wanted, boolean scan) {
        this(hit, term, wanted, scan, null);
    }

    PreviewPipe(DeskUI.Hit hit, String term, int wanted, boolean scan, Session session) {
        this.session = session;
        this.hit = hit;
        file = new File(hit.path);
        this.term = term;
        this.wanted = wanted;
        this.scan = scan;
    }

    synchronized void cancel() {
        cancelled = true;
        Process process = child;
        if (process != null) WATCH.execute(() -> { if (process.isAlive()) process.destroyForcibly(); });
    }

    private boolean obsolete() {
        return cancelled || DeskLibrary.cfg != conf || Thread.currentThread().isInterrupted();
    }

    private void changed(boolean first) throws IOException {
        if (obsolete()) throw new CancellationException();
        if (!DeskLibrary.canRead(file)) throw new IOException("原件不可用，请更新索引");
        if (first) {
            modified = file.lastModified();
            size = file.length();
            long cap = hit.kind == 2 ? conf.preview : 50;
            if (hit.ext.matches("TXT|CSV|MD|LOG")) cap = Math.min(cap, 4);
            if (size > cap * DeskStart.MB) throw new IOException("原件超过 " + cap + " MiB 预览上限");
        }
        if (hit.time > 0 && hit.time != modified || size != file.length() || modified != file.lastModified())
            throw new IOException("文件已改变，请更新索引");
    }

    private void cachedPages() {
        if (!conf.ocr || term.isEmpty() || hit.kind != 1 && !DocumentRenderer.picture(hit.ext)) return;
        String text = DeskLibrary.cache.get(DeskLibrary.id(file));
        if (text == null) return;
        int offset = 0;
        for (String section : text.split("\f", -1)) {
            int number = hit.kind == 1 ? DeskLibrary.ocrPage(file, offset) : 1;
            if (number > 0 && FragmentSearch.contains(section, term)) cached.put(number, offset);
            offset++;
        }
    }

    private <T> void run(Callable<T> code, Consumer<T> ok, Consumer<String> error) {
        TASKS.execute(() -> {
            try {
                if (obsolete()) return;
                T result = code.call();
                SwingUtilities.invokeLater(() -> { if (!obsolete()) ok.accept(result); });
            } catch (CancellationException ignored) {
            } catch (Exception | OutOfMemoryError | LinkageError failure) {
                String note = timeout ? "读取超时，请缩小范围或打开原件" :
                        failure.getClass().equals(IOException.class) && failure.getMessage() != null
                            && failure.getMessage().matches("[\\p{IsHan}0-9 A-Za-z，。]+")
                            ? failure.getMessage() : "无法载入预览，可切回文本或打开原件";
                SwingUtilities.invokeLater(() -> { if (!obsolete()) error.accept(note); });
            }
        });
    }

    void preview(Consumer<VisualPage> ok, Consumer<String> error) {
        run(() -> {
            changed(true);
            cachedPages();
            return document();
        }, ok, error);
    }

    void boxes(BufferedImage image, int page, Consumer<List<VisualPage.Spot>> ok, Consumer<String> error) {
        run(() -> {
            changed(false);
            if (!conf.ocr || !conf.language.matches("[a-zA-Z0-9-]{2,40}")) throw new IOException("请先启用文字识别");
            if (session != null) session.retire();
            List<VisualPage.Spot> boxes = ViewOcr.locate(this, image, page);
            changed(false);
            return boxes;
        }, ok, error);
    }

    Process start(ProcessBuilder builder, int seconds) throws IOException {
        if (obsolete()) throw new CancellationException();
        return watch(builder.directory(temp).redirectErrorStream(true).start(), seconds);
    }

    private Process watch(Process running, int seconds) {
        timeout = false;
        child = running;
        expiry = WATCH.schedule(() -> {
            if (running.isAlive()) {
                timeout = true;
                running.destroyForcibly();
            }
        }, seconds, TimeUnit.SECONDS);
        if (obsolete()) { finish(running); throw new CancellationException(); }
        return running;
    }

    private ScheduledFuture<?> expiry;
    void finish(Process p) {
        if (expiry != null) expiry.cancel(false);
        child = null;
        dispose(p);
    }

    private static void dispose(Process p) {
        if (p.isAlive()) {
            p.destroyForcibly();
            try { p.waitFor(4, TimeUnit.SECONDS); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        }
        for (Closeable stream : new Closeable[]{p.getInputStream(), p.getOutputStream(), p.getErrorStream()}) {
            try { stream.close(); } catch (IOException ignored) {}
        }
    }

    // The pinned jars avoid starting the entire indexing and logging stack on each page.
    private String classpath() throws Exception {
        String cp = PdfOpen.pageClasspath();
        if (!hit.ext.matches("DOC|XLSX?") || cp.endsWith("*")) return cp;
        File lib = new File(PDDocument.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParentFile();
        for (String name : new String[]{"poi-3.17.jar", "poi-scratchpad-3.17.jar", "commons-codec-1.10.jar",
                "commons-io-2.4.jar", "commons-collections4-4.1.jar"}) {
            File jar = new File(lib, name);
            if (!jar.isFile()) return DeskStart.classes().getCanonicalPath() + File.pathSeparator + new File(lib, "*");
            cp += File.pathSeparator + jar.getAbsolutePath();
        }
        return cp;
    }

    private Process renderer() throws Exception {
        if (session != null) {
            Process warmed = session.take(file, size, modified);
            if (warmed != null) return watch(warmed, 24);
        }
        String java = new File(System.getProperty("java.home"), "bin/java.exe").getCanonicalPath();
        Path catalog = base.toPath().resolve(".pdfbox.cache");
        File fonts = Files.exists(catalog, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(catalog, LinkOption.NOFOLLOW_LINKS) ? temp : base;
        ProcessBuilder command = new ProcessBuilder(java, "-Xms16m", "-Xmx192m", "-XX:+UseSerialGC",
                "-XX:TieredStopAtLevel=1", "-Djava.awt.headless=true", "-Djava.io.tmpdir=" + temp,
                "-Duser.home=" + temp, "-Dpdfbox.fontcache=" + fonts, "-cp", classpath(), "DocumentRenderer");
        if (session != null) command.command().add("--session");
        return start(command, hit.kind == 1 ? 40 : 24);
    }

    private VisualPage document() throws Exception {
        int target = wanted;
        if (target == 0 && hit.ocrMatch && cached.containsKey(hit.ocrPage)) target = hit.ocrPage;
        if (target == 0 && !cached.isEmpty() && hit.kind == 1) target = cached.keySet().iterator().next();
        Process p = renderer();
        boolean parked = false;
        try {
            DataOutputStream input = new DataOutputStream(new BufferedOutputStream(p.getOutputStream()));
            input.writeUTF(file.getCanonicalPath());
            input.writeLong(size);
            input.writeLong(modified);
            input.writeInt(target);
            input.writeUTF(term);
            input.writeBoolean(scan);
            input.flush();
            VisualPage result;
            try {
                DataInputStream out = new DataInputStream(new BufferedInputStream(p.getInputStream(), 65536));
                result = VisualPage.receive(out);
            } catch (IOException problem) {
                if (p.waitFor(1, TimeUnit.SECONDS)) {
                    switch (p.exitValue()) {
                        case DocumentRenderer.LOCKED: throw new IOException("原件已加密或不允许读取");
                        case DocumentRenderer.LARGE: throw new IOException("文档超出预览内存上限");
                        case DocumentRenderer.CHANGED: throw new IOException("文件已改变，请更新索引");
                        default: break;
                    }
                }
                throw new IOException("原件无法预览，请切回文本或打开文件");
            }
            changed(false);
            if (session == null) {
                if (!p.waitFor(2, TimeUnit.SECONDS) || p.exitValue() != 0) throw new IOException("预览进程未完成");
            } else if (result.total > 1) {
                synchronized (this) {
                    if (expiry.cancel(false) && !obsolete()) {
                        child = null;
                        parked = session.park(p, file, size, modified);
                    }
                }
            }
            return result;
        } finally { if (!parked) finish(p); }
    }
}
