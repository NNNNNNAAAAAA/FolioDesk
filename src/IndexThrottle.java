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
    private final boolean adaptive;
    private boolean slowed;
    private long nextSample;
    private static volatile boolean activeSlowdown;
    private static volatile long sampledAt;
    private static volatile int lastCpu = -1;
    private static volatile boolean underPressure;

    static boolean isSlowed() { return activeSlowdown; }

    static boolean pressure(int percent, long free, long total, boolean previous) {
        boolean memoryLow = total > 0 && free >= 0 && free < Math.min(total / 10, 1024L * 1024 * 1024);
        return memoryLow || percent >= (previous ? 72 : 85);
    }

    static synchronized int systemCpu() {
        long now = System.nanoTime();
        if (sampledAt != 0 && now - sampledAt < SECOND) return lastCpu;
        sampledAt = now;
        try {
            com.sun.management.OperatingSystemMXBean os =
                (com.sun.management.OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean();
            double fraction = os.getSystemCpuLoad();
            lastCpu = fraction >= 0 && fraction <= 1 ? (int)Math.round(100.0 * fraction) : -1;
            underPressure = pressure(lastCpu, os.getFreePhysicalMemorySize(), os.getTotalPhysicalMemorySize(), underPressure);
        } catch (RuntimeException | LinkageError unsupported) {
            lastCpu = -1;
            underPressure = false;
        }
        return lastCpu;
    }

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
        adaptive = DeskLibrary.cfg != null && DeskLibrary.cfg.adaptiveIndex;
        if (percent < 100 || adaptive) {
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
        if (active != null && (active.percent < 100 || active.adaptive)) active.pace(0);
    }

    static void read(int length) {
        IndexThrottle active = CURRENT.get();
        if (active != null && (active.percent < 100 || active.adaptive)) active.pace(length);
    }

    private void pace(int length) {
        long now = System.nanoTime();
        if (adaptive && (nextSample == 0 || now - nextSample >= 0)) {
            systemCpu();
            nextSample = now + SECOND;
            if (slowed != underPressure) {
                slowed = underPressure;
                activeSlowdown = slowed;
                read = 0;
                started = now;
                firstCpu = cpu == null ? 0 : cpu.getCurrentThreadCpuTime();
            }
        }
        if (!slowed && percent == 100) return;
        read += length;
        long elapsed = now - started;
        if (length == 0 && elapsed < 20_000_000L) return;
        long consumed = cpu == null ? 0 : Math.max(0, cpu.getCurrentThreadCpuTime() - firstCpu);
        long cpuTarget = consumed * 100 / (slowed ? Math.min(percent, 20) : percent);
        long ioTarget = read * SECOND / (slowed ? 4 * 1024 * 1024 : bytesPerSecond);
        if (slowed && cpu == null && elapsed >= 20_000_000L) cpuTarget = elapsed + 2_000_000L;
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
        activeSlowdown = previous != null && previous.slowed;
        if (lowered != null) {
            try { lowered.SetThreadPriority(lowered.GetCurrentThread(), 0x20000); }
            catch (RuntimeException | LinkageError unavailable) { /* No global changes. */ }
            lowered = null;
        }
    }
}
