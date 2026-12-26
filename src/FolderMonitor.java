// SPDX-License-Identifier: EPL-1.0
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static java.nio.file.StandardWatchEventKinds.*;

/** One native Windows subtree registration per selected root. No polling of individual files. */
final class FolderMonitor implements AutoCloseable {
    private static final long QUIET = TimeUnit.SECONDS.toNanos(60);
    private static final long GAP = TimeUnit.MINUTES.toNanos(10);
    private final DeskStart.Config config;
    private volatile WatchService service;
    private volatile boolean closed;
    volatile boolean offline;
    volatile boolean ready;
    private long changes, acknowledged, started, changedAt, completedAt;
    private boolean completed;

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
                boolean dirty = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == OVERFLOW || !(event.context() instanceof Path)) {
                        dirty = true;
                        break;
                    }
                    Path path = ((Path) key.watchable()).resolve((Path) event.context());
                    // Include renames/deletes of whole directories, even with an extension whitelist.
                    if (!config.blocked(path.toString()) &&
                        (event.kind() != ENTRY_MODIFY || config.accepts(path.toString()))) {
                        dirty = true;
                        break;
                    }
                }
                if (dirty) changed(System.nanoTime());
                if (!key.reset()) throw new IOException();
            }
        } catch (Exception | LinkageError unavailable) {
            if (!closed) offline = true;
        } finally { ready = false; }
    }

    synchronized void changed(long now) {
        changes++;
        changedAt = now;
    }

    synchronized boolean due(long now) {
        return !closed && ready && changes != acknowledged && now - changedAt >= QUIET &&
            (!completed || now - completedAt >= GAP);
    }

    synchronized void beginUpdate() { started = changes; }

    synchronized void endUpdate(boolean success, long now) {
        if (success) acknowledged = started;
        completedAt = now;
        completed = true;
    }

    @Override public void close() {
        closed = true;
        WatchService active = service;
        if (active != null) try { active.close(); } catch (IOException ignored) {}
    }
}
