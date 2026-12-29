// SPDX-License-Identifier: EPL-1.0

import com.sun.jna.Function;
import com.sun.jna.Memory;
import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.swing.*;

/** Opt-in background OCR. One page is the largest unit sent to the shared worker. */
final class OcrBackground extends DeskUI {
    interface Reader {
        OcrWorker.IdlePage read(File source, OcrPages pages, String language, OcrSession.Check gate) throws Exception;
    }

    private static final long IDLE = 60_000L;
    private static final Object EXIT_LOCK = new Object();
    private static javax.swing.Timer timer;
    private static boolean hooked;
    private static volatile boolean closing, inFlight;
    private static volatile long generation;
    private static volatile String status = "", problem = "";
    private static volatile OcrQueue pending = OcrQueue.EMPTY;
    private static volatile boolean damaged;
    private static volatile long cooldown;
    private static volatile int inBatch;
    private static volatile int written, failed;

    static boolean enabled() { return cfg.ocr && cfg.ocrIdle && cfg.batch > 0; }

    static int collectLimit() {
        if (!enabled()) return cfg.batch;
        if (damaged) return 0;
        return Math.max(0, OcrQueue.MAX - pending.jobs.size());
    }

    static boolean wanted(File file) {
        if (!cfg.ocrIdle) return needsOcr(file);
        if (!enabled() || damaged) return false;
        try {
            OcrQueue.Job old = pending.jobs.get(file);
            if (old != null && old.active() && old.key().equals(id(file))) return false;
            OcrQueue.Job job = OcrQueue.Job.capture(file);
            return job != null && job.needed();
        } catch (IOException | SecurityException | UnsupportedOperationException unavailable) { return false; }
    }

    static OcrQueue snapshot() { return pending; }
    static boolean damaged() { return damaged; }

    static String label() {
        if (!cfg.ocr) return "已关闭";
        if (!cfg.ocrIdle) return "已开启";
        if (cfg.batch == 0) return "仅手动";
        if (space) return "空间不足";
        if (damaged) return "队列异常";
        if (pending.paused) return "队列已暂停";
        if (!problem.isEmpty()) return "需检查队列";
        if (pending.active == 0) return written > 0 ? "后台已处理 " + written + " 页" : "后台待命";
        return (status.isEmpty() ? "待处理 " + pending.active + " 份" : status);
    }

    static String summary() {
        if (!cfg.ocr) return "离线 OCR 已关闭，保存设置后生效。";
        if (damaged || !problem.isEmpty()) return problem;
        if (!enabled()) return "请开启空闲识别，选择每批数量并保存设置。";
        if (pending.paused) return "队列已暂停。恢复后请关闭设置，等待电脑空闲。";
        if (space) return "已触发空间保护。请检查可用空间后手动更新索引。";
        if (stop) return "上次任务已停止。手动更新索引后继续。";
        if (pending.active == 0 && pending.jobs.size() >= OcrQueue.MAX)
            return "其他语言已占满队列。请切换原语言继续，或清空后重新更新索引。";
        return "本次运行已检查 " + written + " 页，失败 " + failed + " 份。"
                + (pending.active == 0 ? "更新索引后收集新任务。" : "关闭设置后，电脑空闲约 1 分钟继续。");
    }

    private static void redraw() {
        SwingUtilities.invokeLater(() -> { if (!closing && info != null && syncLabel != null) stats(); });
    }

    static void reload() {
        damaged = false;
        problem = status = "";
        pending = OcrQueue.EMPTY;
        if (!cfg.ocr) return;
        try {
            pending = OcrQueue.load();
            if (!readableOcr()) problem = "无法读取原有 OCR 缓存，后台识别已暂停。";
        } catch (IOException | SecurityException rejected) {
            damaged = true;
            problem = "无法读取后台队列。已保留原文件，请检查存储位置或清空队列。";
        }
    }

    // Only the shared worker mutates queue files. Publish after the atomic rename.
    private static void replace(OcrQueue next) throws IOException {
        if (next != pending) { next.save(); pending = next; }
    }

    static void enqueue(List<File> jobs) throws IOException {
        if (!enabled() || damaged || jobs.isEmpty()) return;
        try {
            replace(pending.append(jobs));
        } catch (IOException denied) {
            problem = "后台队列无法保存，已保留原队列。请检查可用空间和目录权限。";
            check();
        }
    }

    static void pause(boolean paused) throws IOException {
        if (damaged) throw new IOException("请先检查队列。");
        replace(new OcrQueue(paused, pending.jobs));
        if (!paused && readableOcr()) problem = "";
        status = "";
    }

    static void remove(OcrQueue.Job job) throws IOException {
        if (job != null && pending.jobs.get(job.file) == job) replace(pending.without(job));
    }

    static void promote(File file) throws IOException {
        if (!enabled() || damaged || !readableOcr()) throw new IOException("请先检查后台队列和已保存的 OCR 设置。");
        check();
        OcrQueue.Job job;
        try { job = OcrQueue.Job.capture(file); }
        catch (IOException | SecurityException | UnsupportedOperationException unavailable) { job = null; }
        if (job == null) throw new IOException("请选择资料目录内可用的本地文件，最大 50 MiB。");
        if (job.next() < 0) throw new IOException("已识别设置范围内的全部页面。");
        if (!job.needed()) throw new IOException("此页暂缓自动重试。请从识别失败记录手动重试。");
        if (pending.jobs.size() >= OcrQueue.MAX && !pending.jobs.containsKey(file))
            throw new IOException("队列已满。请先取消不需要的任务。");
        replace(pending.promote(job));
    }

    static void clear() throws IOException {
        OcrQueue.clear();
        pending = OcrQueue.EMPTY;
        damaged = false;
        problem = status = "";
        written = failed = 0;
    }

    private static void changed(OcrQueue.Job job) throws IOException {
        // Never attach old pages to a replacement. Only reschedule a still eligible revision.
        OcrQueue next = pending.without(job);
        replace(next.append(Collections.singletonList(job.file)));
    }

    /** Package-visible for fixture tests. No external process is needed to exercise queue semantics. */
    static void step(OcrSession.Check gate, Reader reader) throws Exception {
        if (!enabled() || damaged || pending.paused || !problem.isEmpty()) return;
        OcrQueue.Job job = pending.first();
        if (job == null) return;
        gate.run();
        check();
        if (!job.current()) { changed(job); return; }
        OcrPages request = job.request();
        if (request == null || OcrFailure.deferred(job.file, request)) { remove(job); return; }
        status = "剩 " + pending.active + " 份" + (job.pdf ? " · 第 " + request.label + " 页" : " · 图片");
        redraw();
        try {
            OcrText previous = job.record();
            if (recognizeIdle(job.file, job.key(), request, gate, reader)) {
                int before = previous == null ? 0 : previous.counted(cfg.ocrIdlePages);
                OcrText saved = job.record();
                written += job.pdf && saved != null ? Math.max(1, saved.counted(cfg.ocrIdlePages) - before) : 1;
            }
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (OcrCapacity full) {
            problem = full.getMessage();
            return;
        } catch (Exception failedPage) {
            gate.run();
            check();
            if (!job.current()) { changed(job); return; }
            OcrFailure.update(job.file, request, failedPage);
            failed++;
            remove(job);
            return;
        }
        OcrQueue next = pending.advance(job, cfg.batch);
        // Partial pages already live in the atomic cache. An in-memory rotation
        // needs no additional rewrite of up to a thousand queued paths.
        if (next.jobs.size() == pending.jobs.size()) pending = next;
        else replace(next);
    }

    /** DWORDs wrap every 49.7 days. A timestamp apparently in the future is not idle. */
    static long idleTime(int now, int last) {
        int age = now - last;
        return age < 0 ? 0 : age;
    }

    static long idleMillis() {
        try {
            Memory value = new Memory(8);
            value.setInt(0, 8);
            int ok = Function.getFunction("user32", "GetLastInputInfo", Function.ALT_CONVENTION)
                    .invokeInt(new Object[]{value});
            if (ok == 0) return -1;
            int now = Function.getFunction("kernel32", "GetTickCount", Function.ALT_CONVENTION)
                    .invokeInt(new Object[0]);
            return idleTime(now, value.getInt(4));
        } catch (LinkageError | RuntimeException unavailable) { return -1; }
    }

    private static boolean pressure() {
        try {
            com.sun.management.OperatingSystemMXBean os = (com.sun.management.OperatingSystemMXBean)
                    java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            return IndexThrottle.pressure(IndexThrottle.systemCpu(), os.getFreePhysicalMemorySize(),
                    os.getTotalPhysicalMemorySize(), false);
        } catch (LinkageError | RuntimeException unsupported) { return false; }
    }

    private static final class IdleGate implements OcrSession.Check {
        final long epoch = generation;
        final int requestAtStart = request;
        long checked;
        @Override public void run() throws IOException {
            if (closing || epoch != generation || settings || request != requestAtStart || querying || stop
                    || !enabled() || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException();
            long now = System.nanoTime();
            if (checked == 0 || now - checked >= TimeUnit.MILLISECONDS.toNanos(150)) {
                checked = now;
                long idle = idleMillis();
                if (idle < 0) problem = "Windows 空闲检测不可用，请检查后重新保存设置。";
                if (idle < IDLE) throw new InterruptedIOException();
            }
        }
    }

    private static void runPage(IdleGate gate) {
        try {
            gate.run();
            if (pressure()) { status = "系统忙，稍后继续"; return; }
            try (IndexThrottle priority = new IndexThrottle(0, () -> stop || closing)) {
                step(gate, OcrWorker::idle);
            }
            status = "";
            indexSize = LibraryStatus.used();
            if (++inBatch >= cfg.batch) {
                inBatch = 0;
                cooldown = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            }
        } catch (InterruptedIOException paused) {
            status = "";
        } catch (Exception | LinkageError unavailable) {
            if (!stop && gate.epoch == generation)
                problem = "后台识别已暂停，请检查存储位置及 Windows OCR 组件后重试。";
        } finally {
            synchronized (EXIT_LOCK) { inFlight = false; EXIT_LOCK.notifyAll(); }
            if (!closing) redraw();
        }
    }

    private static void tick() {
        if (closing || inFlight || pending.active == 0 || pending.paused || !enabled() || !problem.isEmpty()
                || stop || space || busy || autoPaused || settings || DeskTabs.anyQuery() || QuickSearch.visible()
                || (cooldown != 0 && System.nanoTime() - cooldown < 0)) return;
        inFlight = true;
        IdleGate gate = new IdleGate();
        worker.execute(() -> runPage(gate));
    }

    private static void onExit() {
        closing = true;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        synchronized (EXIT_LOCK) {
            while (inFlight && System.nanoTime() - end < 0) {
                try { EXIT_LOCK.wait(100); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); break; }
            }
        }
    }

    static void schedule() {
        generation++;
        if (timer != null) { timer.stop(); timer = null; }
        cooldown = 0;
        inBatch = 0;
        worker.execute(() -> { reload(); redraw(); });
        if (!enabled() || cfg.dirs.isEmpty()) return;
        if (!hooked) {
            Runtime.getRuntime().addShutdownHook(new Thread(OcrBackground::onExit, "FolioDesk OCR cleanup"));
            hooked = true;
        }
        timer = new javax.swing.Timer(2000, e -> tick());
        timer.start();
    }

    static void show(JDialog owner) { new OcrQueuePanel(owner).open(); }
}
