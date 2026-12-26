// SPDX-License-Identifier: EPL-1.0
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.win32.StdCallLibrary;

/**
 * Cooperative limits for our worker, never the UI, the JVM or the machine.
 * DocFetcher's cancel points are the only safe places to yield inside a parser.
 */
final class IndexThrottle implements AutoCloseable {
    private static final ThreadLocal<IndexThrottle> CURRENT = new ThreadLocal<>();
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private final IndexThrottle previous;
    private final int percent, bytesPerSecond;
    private final BooleanSupplier cancelled;
    private final ThreadMXBean cpu;
    private long started, firstCpu, read;
    private NativePriority lowered;

    interface NativePriority extends StdCallLibrary {
        Pointer GetCurrentThread();
        boolean SetThreadPriority(Pointer thread, int priority);
    }

    IndexThrottle(int speed, BooleanSupplier cancelled) {
        this.cancelled = cancelled;
        previous = CURRENT.get();
        percent = speed == 0 ? 30 : speed == 1 ? 70 : 100;
        bytesPerSecond = (speed == 0 ? 8 : 48) * 1024 * 1024;
        ThreadMXBean bean = null;
        if (percent < 100) {
            try {
                ThreadMXBean candidate = ManagementFactory.getThreadMXBean();
                if (candidate.isCurrentThreadCpuTimeSupported() && candidate.isThreadCpuTimeEnabled()) bean = candidate;
            } catch (RuntimeException unavailable) { /* I/O pacing remains active. */ }
            if (speed == 0 && previous == null && java.io.File.separatorChar == '\\') {
                try {
                    NativePriority api = (NativePriority)Native.loadLibrary("kernel32", NativePriority.class);
                    // THREAD_MODE_BACKGROUND_BEGIN lowers CPU and I/O scheduling
                    // priority only on the current thread. Restore in close().
                    if (api.SetThreadPriority(api.GetCurrentThread(), 0x10000)) lowered = api;
                } catch (LinkageError | RuntimeException unsupported) { /* Portable fallback below. */ }
            }
        }
        cpu = bean;
        firstCpu = cpu == null ? 0 : cpu.getCurrentThreadCpuTime();
        started = System.nanoTime();
        CURRENT.set(this);
    }

    static void poll() {
        IndexThrottle active = CURRENT.get();
        if (active != null && active.percent < 100) active.pace(0);
    }

    static void read(int length) {
        IndexThrottle active = CURRENT.get();
        if (active != null && active.percent < 100) active.pace(length);
    }

    private void pace(int length) {
        read += length;
        long elapsed = System.nanoTime() - started;
        if (length == 0 && elapsed < 20_000_000L) return;
        long consumed = cpu == null ? 0 : Math.max(0, cpu.getCurrentThreadCpuTime() - firstCpu);
        long cpuTarget = consumed * 100 / percent;
        long ioTarget = read * SECOND / bytesPerSecond;
        // Don't stall for seconds on the first callback after a long, opaque
        // parser call. Check for cancellation every 10 ms while pacing.
        long target = Math.min(elapsed + 150_000_000L, Math.max(cpuTarget, ioTarget));
        while (target > elapsed && !cancelled.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(Math.min(target - elapsed, 10_000_000L));
            elapsed = System.nanoTime() - started;
        }
        if (elapsed >= SECOND) {
            read = 0;
            started = System.nanoTime();
            firstCpu = cpu == null ? 0 : cpu.getCurrentThreadCpuTime();
        }
    }

    @Override public void close() {
        if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        if (lowered != null) {
            try { lowered.SetThreadPriority(lowered.GetCurrentThread(), 0x20000); }
            catch (RuntimeException | LinkageError unavailable) { /* No global changes. */ }
            lowered = null;
        }
    }
}
