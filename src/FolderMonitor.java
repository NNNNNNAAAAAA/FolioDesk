// SPDX-License-Identifier: EPL-1.0
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static java.nio.file.StandardWatchEventKinds.*;

/** One native Windows subtree registration per selected root. No polling of individual files. */
final class FolderMonitor implements AutoCloseable {
    // A small, stable set of regular files can be committed quickly. Large
    // transfers, overflow and startup still share the inexpensive slow path.
    private static final long QUIET = TimeUnit.SECONDS.toNanos(60);
    private static final long GAP = TimeUnit.MINUTES.toNanos(10);
    private static final long SETTLE = TimeUnit.SECONDS.toNanos(4);
    private static final long SPACING = TimeUnit.SECONDS.toNanos(15);
    private long firstEvent;
    private boolean collecting;
    private final DeskStart.Config config;
    private volatile WatchService service;
    private volatile boolean closed;
    volatile boolean offline;
    volatile boolean ready;
    private long changes, acknowledged, started, changedAt, completedAt;
    private boolean completed, reconcile;
    // Windows File equality folds case. DocFetcher UIDs preserve spelling.
    private final Map<File, String> pending = new LinkedHashMap<>();
    private void changedAt(long now) {
        if (!collecting) { firstEvent = now; collecting = true; }
        changes++;
        changedAt = now;
    }

    FolderMonitor(DeskStart.Config config) {
        this.config = config;
        Thread watcher = new Thread(this::run, "FolioDesk directory changes");
        watcher.setDaemon(true);
        watcher.start();
    }

    private void run() {
        try (WatchService watch = FileSystems.getDefault().newWatchService()) {
            service = watch;
            if (closed) return;
            WatchEvent.Modifier subtree = (WatchEvent.Modifier)
                Class.forName("com.sun.nio.file.ExtendedWatchEventModifier").getField("FILE_TREE").get(null);
            for (File root : config.dirs) {
                if (closed) return;
                Path path = root.toPath();
                if (path.getParent() == null || !path.toRealPath().equals(path)) throw new IOException();
                path.register(watch, new WatchEvent.Kind<?>[]{ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY}, subtree);
            }
            // Reconcile edits made while the application was closed on the next idle cycle.
            changed(System.nanoTime());
            ready = true;
            while (!closed) {
                WatchKey key = watch.take();
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == OVERFLOW || !(event.context() instanceof Path)) {
                        changed(System.nanoTime());
                        break;
                    }
                    Path path = ((Path) key.watchable()).resolve((Path) event.context());
                    if (config.blocked(path.toString())) continue;
                    if (event.kind() == ENTRY_MODIFY && (!config.accepts(path.toString()) ||
                            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))) continue;
                    // Deletion can mean an entire folder even with a file whitelist.
                    changed(path.toFile(), System.nanoTime());
                }
                if (!key.reset()) throw new IOException();
            }
        } catch (Exception | LinkageError unavailable) {
            if (!closed) offline = true;
        } finally { ready = false; }
    }

    synchronized void changed(File file, long now) {
        if (DeskStart.Config.officeOwner(file.getName())) return;
        if (!reconcile) {
            String previous = pending.put(file, file.getPath());
            if (pending.size() > IndexDelta.MAX_FILES || (previous != null && !previous.equals(file.getPath()))) {
                changed(now);
                return;
            }
        }
        changedAt(now);
    }

    synchronized void changed(long now) {
        reconcile = true;
        pending.clear();
        changedAt(now);
    }

    synchronized boolean fast() {
        return config.watch && !reconcile && !pending.isEmpty() && pending.size() <= 16;
    }

    synchronized boolean due(long now) {
        if (closed || !ready || changes == acknowledged) return false;
        boolean fast = fast();
        long quiet = fast ? SETTLE : QUIET;
        long gap = fast ? SPACING : GAP;
        // An always-busy folder must not indefinitely postpone reconciliation.
        long max = fast ? TimeUnit.SECONDS.toNanos(45) : TimeUnit.MINUTES.toNanos(15);
        return (now - changedAt >= quiet || now - firstEvent >= max)
                && (!completed || now - completedAt >= gap);
    }

    synchronized IndexDelta beginUpdate() {
        started = changes;
        IndexDelta batch = closed || offline || !ready || reconcile || pending.isEmpty()
            ? null : new IndexDelta(pending.keySet());
        collecting = false;
        reconcile = false;
        pending.clear(); // Changes after this snapshot belong to the next cycle.
        return batch;
    }

    synchronized void endUpdate(boolean success, long now) {
        if (success) acknowledged = started;
        else changed(now);
        completedAt = now;
        completed = true;
    }

    @Override public void close() {
        closed = true;
        WatchService active = service;
        if (active != null) try { active.close(); } catch (IOException ignored) {}
    }
}
