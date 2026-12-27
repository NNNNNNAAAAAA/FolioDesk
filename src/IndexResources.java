// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Aggregate counters only. No queries, filenames or source paths in this history. */
final class IndexResources extends DeskLibrary {
    private static final String MAGIC = "FolioDesk resources 1";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final int LIMIT = 24;
    private static Path file() { return base.toPath().resolve("resource-history.tsv"); }
    static volatile String journalState = "等待下一次自动更新";
    static volatile String codecState = "";

    private static List<String> rows() throws IOException {
        Path path = file();
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return Collections.emptyList();
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || Files.size(path) > 16384 || !path.equals(path.toRealPath()))
            throw new IOException("更新统计不可用。");
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !MAGIC.equals(lines.get(0))) throw new IOException("更新统计文件格式异常。");
        return lines.subList(1, lines.size());
    }

    static void record(long elapsed, int count) {
        try {
            List<String> out = new ArrayList<>();
            out.add(MAGIC);
            out.add(System.currentTimeMillis() + "\t" + bytes(dir) + "\t"
                + Math.max(0, TimeUnit.NANOSECONDS.toMillis(elapsed)) + "\t" + Math.max(0, count));
            for (String line : rows()) {
                if (out.size() > LIMIT) break;
                if (line.matches("\\d{1,15}(?:\\t\\d{1,18}){3}")) out.add(line);
            }
            LibraryStatus.replace(file(), out);
        } catch (IOException | RuntimeException ignored) {
            // Diagnostics must not change the result of an otherwise valid update.
        }
    }

    static final class Snapshot {
        final LibraryStatus.Usage usage;
        final long heapUsed, heapMax, cacheBytes, cacheHits, cacheMisses, evictions;
        final long bytesSaved, readBytes, lastIndexMs;
        final int cacheEntries, cpuPercent;
        final boolean throttled;
        final String journal, compression, lastUpdate, trend;

        private Snapshot() {
            usage = new LibraryStatus.Usage();
            Runtime vm = Runtime.getRuntime();
            heapUsed = vm.totalMemory() - vm.freeMemory();
            heapMax = vm.maxMemory();
            long[] cache = IndexTextCache.summary();
            cacheBytes = cache[0];
            cacheEntries = (int)cache[1];
            cacheHits = cache[2];
            cacheMisses = cache[3];
            evictions = cache[4];
            bytesSaved = cache[5];
            readBytes = cache[6];
            cpuPercent = IndexThrottle.systemCpu();
            throttled = IndexThrottle.isSlowed();
            compression = !cfg.compactIndex ? "标准压缩" : codecState.isEmpty()
                    ? "后续写入使用高压缩" : codecState;
            journal = !cfg.useJournal ? "已关闭" : !cfg.watch && cfg.interval <= 0
                    ? "手动更新模式，未读取日志" : journalState;
            lastUpdate = LibraryStatus.mostRecent();
            StringBuilder trendText = new StringBuilder();
            List<long[]> stats = new ArrayList<>();
            try {
                for (String line : rows()) {
                    if (!line.matches("\\d{1,15}(?:\\t\\d{1,18}){3}")) continue;
                    String[] cells = line.split("\t");
                    stats.add(new long[]{Long.parseLong(cells[0]), Long.parseLong(cells[1]),
                        Long.parseLong(cells[2]), Long.parseLong(cells[3])});
                    if (stats.size() == LIMIT) break;
                }
            } catch (IOException | RuntimeException ignored) { /* Existing activity summaries remain available. */ }
            lastIndexMs = stats.isEmpty() ? 0 : stats.get(0)[2];
            for (int i = 0; i < stats.size(); i++) {
                long[] row = stats.get(i);
                if (i > 0) trendText.append('\n');
                String growth = "";
                if (i + 1 < stats.size()) {
                    long diff = row[1] - stats.get(i + 1)[1];
                    growth = diff == 0 ? "  持平" : (diff > 0 ? "  +" : "  −") + LibraryStatus.size(Math.abs(diff));
                }
                trendText.append(DATE.format(Instant.ofEpochMilli(row[0]).atZone(ZoneId.systemDefault())))
                    .append("    ").append(LibraryStatus.size(row[1])).append(growth)
                    .append(String.format(Locale.ROOT, "    %.1f 秒    %,d 条", row[2] / 1000.0, row[3]));
            }
            trend = stats.isEmpty() ? "更新索引后可查看占用变化和任务耗时" : trendText.toString();
        }
    }

    static Snapshot snapshot() { return new Snapshot(); }
}
