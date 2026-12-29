// SPDX-License-Identifier: EPL-1.0
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A successful library-wide check anchors the next interval. Individual events never postpone it. */
final class IndexSchedule {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final long HOUR = TimeUnit.HOURS.toMillis(1);
    private static final int[] BACKOFF = {5, 15, 30, 60};
    private final String scope;
    private final Path file;
    final long last, retry;
    final int failures;
    final boolean interrupted;
    private boolean saved = true;

    private IndexSchedule(Path file, String scope, long last, int failures, long retry, boolean interrupted) {
        this.file = file;
        this.scope = scope;
        this.last = last;
        this.failures = failures;
        this.retry = retry;
        this.interrupted = interrupted;
    }

    private static String scope(DeskStart.Config config) {
        String rules = "2.8.1\n" + config.analyzer + "\n" + config.archives + "\u0000" + config.include
                + "\u0000" + config.exclude + "\u0000" + config.roots();
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(rules.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static String[] fields(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 512)
            throw new IOException("Invalid index time");
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (lines.size() != 1) throw new IOException("Invalid index time");
        return lines.get(0).split("\t", -1);
    }

    static IndexSchedule load(DeskStart.Config config, long now, boolean interrupted, boolean complete) {
        Path file = config.box().toPath().resolve("refresh.state");
        String id = scope(config);
        try {
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                // Older profiles only recorded the coverage time, never the application's launch time.
                String[] row = fields(file.resolveSibling("stats.txt"));
                if (complete && row.length == 3 && row[0].matches("[0-9]+") && row[1].matches("[0-9]+")) {
                    long previous = Long.parseLong(row[2]);
                    if (previous > 0 && previous <= now)
                        return new IndexSchedule(file, id, previous, 0, 0, interrupted);
                }
            } else {
                String[] row = fields(file);
                if (row.length == 4 && id.equals(row[0])) {
                    long previous = Long.parseLong(row[1]), retry = Long.parseLong(row[3]);
                    int failures = Integer.parseInt(row[2]);
                    if (previous >= 0 && previous <= now && failures >= 0 && failures <= BACKOFF.length
                            && retry >= 0 && retry <= now + HOUR && (failures == 0) == (retry == 0))
                        return new IndexSchedule(file, id, complete ? previous : 0, failures, retry, interrupted);
                }
            }
        } catch (IOException | RuntimeException unreadable) { /* No reliable time. Reconcile when enabled. */ }
        return new IndexSchedule(file, id, 0, 0, 0, interrupted);
    }

    // Worker only. Persist after coverage, OCR queue handling and the final cancellation check.
    IndexSchedule finish(long now, boolean success, boolean libraryWide, boolean paused) {
        int count = success || paused ? 0 : Math.min(BACKOFF.length, failures + 1);
        long after = count == 0 ? 0 : now + TimeUnit.MINUTES.toMillis(BACKOFF[count - 1]);
        IndexSchedule next = new IndexSchedule(file, scope, success && libraryWide ? now : last, count, after, false);
        if (success && !libraryWide && failures == 0 && !interrupted && saved) return this;
        try {
            LibraryStatus.replace(file, Collections.singletonList(scope + "\t" + next.last + "\t" + count + "\t" + after));
        } catch (IOException | SecurityException unavailable) { next.saved = false; }
        return next;
    }

    boolean saved() { return saved; }

    boolean backingOff(long now) {
        return retry > now && retry - now <= HOUR;
    }

    boolean due(DeskStart.Config config, long now) {
        if (config.dirs.isEmpty() || (!config.watch && config.interval <= 0) || backingOff(now)) return false;
        return interrupted || failures > 0 || (config.interval > 0 && (last == 0 || now < last
                || now - last >= TimeUnit.MINUTES.toMillis(config.interval)));
    }

    private static String date(long at) {
        return DATE.format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()));
    }

    String label(DeskStart.Config config, long now, boolean paused) {
        if (config.dirs.isEmpty()) return "";
        if (paused) return "自动更新已暂停";
        if (interrupted) return "上次更新中断";
        if (failures > 0 && !config.watch && config.interval == 0) return "上次更新未完成";
        if (backingOff(now) && (config.interval > 0 || config.watch)) return date(retry) + " 重试";
        if (due(config, now)) return "待空闲补查";
        if (last == 0 || now < last) return "尚未核对目录";
        if (now - last >= 7 * 24 * HOUR) return "超过一周未核对";
        return date(last) + " 已核对";
    }

    String detail(DeskStart.Config config, long now, boolean paused) {
        if (config.dirs.isEmpty()) return "添加目录后可更新索引。";
        String start = last <= 0 || now < last ? "暂无成功核对时间" : "最近核对全部目录 " + date(last);
        String end;
        if (paused) end = "请手动更新以恢复";
        else if (!config.watch && config.interval <= 0) end = interrupted || failures > 0 ? "请手动更新重试" : "仅手动更新";
        else if (backingOff(now)) end = "上次未完成，" + date(retry) + " 后重试";
        else if (due(config, now)) end = "空闲后补一次增量更新";
        else if (config.interval > 0) end = "下次定时核对 " + date(last + TimeUnit.MINUTES.toMillis(config.interval));
        else end = "启动或目录变化后核对";
        return start + "    ·    " + end + (saved ? "" : "    ·    时间记录未保存");
    }
}
