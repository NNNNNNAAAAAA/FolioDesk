// SPDX-License-Identifier: EPL-1.0
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

/** Reproduce restarting every morning before the old 24-hour timer could fire. */
public final class ScheduleSmoke28 {
    private static final long MINUTE = 60000L, DAY = 1440 * MINUTE;
    private static void expect(boolean ok, String step) { if (!ok) throw new AssertionError(step); }

    private static void checkClock(Path tmp) throws Exception {
        Path profile = Files.createDirectory(tmp.resolve("clock"));
        DeskStart.Config config = new DeskStart.Config();
        config.store = profile.toFile();
        config.dirs.add(new File("PrivateFixtureRoot"));
        config.interval = 1440;
        long time = 1700000000000L;
        Path state = profile.resolve("refresh.state");
        Path stats = profile.resolve("stats.txt");
        Files.write(stats, Collections.singletonList("100\t4096\t" + time), StandardCharsets.UTF_8);
        IndexSchedule legacy = IndexSchedule.load(config, time + 7 * DAY, false, true);
        expect(legacy.last == time && legacy.due(config, time + 7 * DAY), "legacy profile overdue");
        config.interval = 0;
        expect(!legacy.due(config, time + 7 * DAY), "respect manual only");
        IndexSchedule recovery = IndexSchedule.load(config, time + 7 * DAY, true, true);
        expect(!recovery.due(config, time + 7 * DAY), "no surprise startup when manual");
        config.watch = true;
        expect(recovery.due(config, time + 1), "watch-only crash recovery");
        config.interval = 1440;
        IndexSchedule stamp = legacy.finish(time, true, true, false);
        expect(stamp.saved() && Files.size(state) < 128, "bounded checkpoint");
        expect(!Files.readAllLines(state).get(0).contains("PrivateFixtureRoot"), "no paths");
        for (int i = 1; i < 24; i++) {
            long now = time + i * 60 * MINUTE;
            stamp = IndexSchedule.load(config, now, false, true);
            expect(!stamp.due(config, now) && stamp.last == time, "restart before deadline");
            stamp = stamp.finish(now, true, false, false);
            expect(stamp.last == time, "event did not postpone the daily check");
        }
        expect(stamp.due(config, time + DAY), "daily due");
        config.interval = 15;
        expect(stamp.due(config, time + 15 * MINUTE), "interval change uses same anchor");
        long retry = time + DAY;
        for (int pause : new int[]{5, 15, 30, 60, 60}) {
            stamp = stamp.finish(retry, false, true, false);
            retry += pause * MINUTE;
            stamp = IndexSchedule.load(config, retry - 1, false, true);
            IndexSchedule offline = IndexSchedule.load(config, retry - 1, false, false);
            expect(offline.last == 0 && offline.backingOff(retry - 1), "offline startup preserves retry");
            expect(stamp.last == time && stamp.backingOff(retry - 1) && !stamp.due(config, retry - 1)
                    && stamp.due(config, retry), "bounded retry " + pause);
        }
        IndexSchedule stopped = stamp.finish(retry, false, true, true);
        expect(stopped.last == time && stopped.retry == 0 && stopped.failures == 0, "manual stop");
        stamp = stamp.finish(retry, true, true, false);
        expect(!stamp.due(config, retry) && stamp.retry == 0, "recovery");
        config.watch = false;
        config.dark = !config.dark;
        expect(IndexSchedule.load(config, retry, false, true).last == retry, "cosmetic changes");
        expect(IndexSchedule.load(config, retry - DAY, false, true).last == 0, "future timestamp");
        expect(IndexSchedule.load(config, retry, false, false).last == 0, "missing index");
        config.archives = true;
        expect(IndexSchedule.load(config, retry, false, true).last == 0, "new archive rules");
        config.archives = false;
        config.dirs.add(new File("NewRoot"));
        expect(IndexSchedule.load(config, retry, false, true).last == 0, "new directory");
        config.dirs.remove(1);
        Files.write(state, new byte[600]);
        expect(IndexSchedule.load(config, retry, false, true).last == 0, "oversize checkpoint");
        Files.write(state, Collections.singletonList("corrupt"), StandardCharsets.UTF_8);
        expect(IndexSchedule.load(config, retry, false, true).last == 0, "invalid checkpoint");
        System.out.println("PASS: restart clock, legacy migration, manual mode, scope, cancellation and backoff");
    }

    private static void await(BooleanSupplier done, String reason) throws Exception {
        boolean[] ready = new boolean[1];
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < until) {
            SwingUtilities.invokeAndWait(() -> ready[0] = done.getAsBoolean());
            if (ready[0]) return;
            Thread.sleep(60);
        }
        throw new AssertionError(reason + " / " + DeskUI.meta.getText());
    }

    private static void tick() {
        DeskUI.auto.getActionListeners()[0].actionPerformed(null);
    }

    private static void integration(Path tmp, Path profile) throws Exception {
        Path docs = Files.createDirectory(tmp.resolve("fixture"));
        Path source = docs.resolve("sample.txt");
        Files.write(source, Arrays.asList("开机补查 validword"), StandardCharsets.UTF_8);
        DeskStart.Config config = new DeskStart.Config();
        config.dirs.add(docs.toFile());
        config.interval = 1440;
        config.useJournal = false;
        config.watch = true;
        config.reserve = 2;
        config.validate();
        config.save();
        DeskLibrary.init();
        DeskUI.extra = new File(DeskLibrary.base, "names.tsv");
        DeskUI.absent = new File(DeskLibrary.base, "absent.txt");
        DeskUI.readNames();
        LibraryStatus.begin();
        DeskUI.scheduleState = IndexSchedule.load(config, System.currentTimeMillis(), LibraryStatus.interrupted(), false);
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.window(false);
            DeskUI.schedule();
            DeskUI.auto.stop();
        });
        await(() -> DeskUI.monitor.ready, "watch registered");
        SwingUtilities.invokeAndWait(() -> {
            FolderMonitor watcher = DeskUI.monitor;
            DeskUI.schedule();
            DeskUI.auto.stop();
            expect(DeskUI.monitor == watcher, "settings save kept monitor");
            DeskUI.editedAt = System.nanoTime();
            tick();
            expect(!DeskUI.busy, "editing delays startup check");
            DeskUI.editedAt -= TimeUnit.MINUTES.toNanos(2);
            DeskUI.settings = true;
            tick();
            expect(!DeskUI.busy, "settings delays startup check");
            DeskUI.settings = false;
            tick();
            expect(DeskUI.busy, "missed timer and interruption coalesced");
        });
        await(() -> !DeskUI.busy && DeskUI.total == 1, "startup catch-up");
        long first = DeskUI.scheduleState.last;
        expect(first > 0 && !LibraryStatus.interrupted() && LibraryStatus.history().size() == 1, "one successful update");
        expect(IndexSchedule.load(config, System.currentTimeMillis(), false, true).last == first, "relaunch persists");
        SwingUtilities.invokeAndWait(() -> {
            tick();
            expect(!DeskUI.busy, "no duplicate after startup");
        });
        Path added = docs.resolve("added.txt");
        Files.write(added, Arrays.asList("新增 document"), StandardCharsets.UTF_8);
        await(() -> DeskUI.monitor.fast(), "detected real create");
        await(() -> DeskUI.monitor.due(System.nanoTime()), "native event coalesced");
        SwingUtilities.invokeAndWait(() -> {
            tick();
            expect(DeskUI.busy, "native event update");
        });
        await(() -> !DeskUI.busy && DeskUI.total == 2, "watch added file");
        expect(DeskUI.scheduleState.last == first && LibraryStatus.history().size() == 2, "event retained clock");
        expect(Files.size(profile.resolve("refresh.state")) < 128 && Files.exists(source), "non-destructive");
        SwingUtilities.invokeAndWait(() -> {
            DeskUI.monitor.close();
            DeskUI.frame.dispose();
        });
        System.out.println("PASS: real subtree event, single missed startup check, edit deferral and local delta");
    }

    public static void main(String[] args) {
        try {
            Path tmp = Files.createTempDirectory("FolioDesk-Schedule-");
            Path profile = Files.createDirectory(tmp.resolve("profile"));
            System.setProperty("desk.home", profile.toString());
            checkClock(tmp);
            integration(tmp, profile);
            System.exit(0);
        } catch (Throwable problem) { problem.printStackTrace(); System.exit(1); }
    }
}
