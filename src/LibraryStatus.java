// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Only summary counters go into this bounded, per-library local activity log. */
final class LibraryStatus {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final int KEEP = 24;
    private static Path file(String name) { return DeskLibrary.base.toPath().resolve(name); }

    static void replace(Path target, List<String> lines) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), "folio-", ".tmp");
        try {
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    static void begin() throws IOException {
        replace(file("refresh.pending"), Collections.singletonList(DATE.format(LocalDateTime.now())));
    }

    static boolean interrupted() {
        return Files.exists(file("refresh.pending"));
    }

    static List<String> history() {
        Path path = file("activity.log");
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 65536)
                return Collections.emptyList();
            return Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (IOException e) { return Collections.emptyList(); }
    }

    static boolean record(String outcome, int roots, int files, int fallback, int warnings,
                          int ocrCount, int ocrFailed, long elapsed) {
        // Release an unfinished USN directory map after an interrupted index or coverage pass.
        IndexJournal.abort();
        try {
            List<String> recent = new ArrayList<>();
            recent.add(String.format(Locale.ROOT,
                "%s  %s  ·  %d 个目录  ·  %,d 条  ·  %.1f 秒\t文件名补查 %,d    警告 %,d    OCR 已检查 %d 份 / 失败 %d 份",
                DATE.format(LocalDateTime.now()), outcome, roots, files, elapsed / 1e9,
                fallback, warnings, ocrCount + ocrFailed, ocrFailed));
            for (String line : history()) {
                if (recent.size() == KEEP) break;
                if (line.length() <= 300) recent.add(line);
            }
            replace(file("activity.log"), recent);
            IndexResources.record(elapsed, files);
            Files.deleteIfExists(file("refresh.pending"));
            return true;
        } catch (IOException e) { return false; }
    }

    static String mostRecent() {
        if (interrupted()) return "上次更新意外中断，请重新更新索引";
        List<String> lines = history();
        if (lines.isEmpty()) return "";
        String row = lines.get(0);
        int end = row.indexOf("  ·");
        return end < 0 ? "" : row.substring(0, end);
    }

    static String size(long n) {
        return n >= 1024L * DeskStart.MB ? String.format("%.2f GiB", n / (1024.0 * DeskStart.MB))
            : n >= DeskStart.MB ? String.format("%.1f MiB", n / (double)DeskStart.MB)
            : n == 0 ? "0" : String.format("%.1f KiB", n / 1024.0);
    }

    private static long externalTemp() {
        return DeskLibrary.cfg.store.equals(DeskStart.home) ? 0 :
            DeskLibrary.bytes(new File(DeskStart.home, "temp"));
    }

    static long used() { return DeskLibrary.bytes(DeskLibrary.cfg.store) + externalTemp(); }

    static final class Usage {
        final long indexes, ocr, temp, other, total, free;
        final List<String> log;
        Usage() {
            File store = DeskLibrary.cfg.store;
            long ix = 0, cached = 0, scratch = 0;
            for (File root : new File[]{store, new File(store, "Ansj")}) {
                ix += DeskLibrary.bytes(new File(root, "indexes"));
                cached += DeskLibrary.bytes(new File(root, "ocr.gz"));
                cached += DeskLibrary.bytes(new File(root, "ocr-failures.dat"));
                cached += DeskLibrary.bytes(new File(root, "ocr-queue.dat"));
                scratch += DeskLibrary.bytes(new File(root, "temp"));
            }
            indexes = ix;
            ocr = cached;
            temp = scratch + externalTemp();
            total = used();
            other = Math.max(0, total - indexes - ocr - temp);
            free = Math.min(Math.min(store.getUsableSpace(), DeskStart.home.getUsableSpace()),
                Math.min(DeskLibrary.dir.getUsableSpace(), DeskLibrary.temp.getUsableSpace()));
            log = history();
        }
    }
}
