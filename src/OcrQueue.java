// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.zip.CRC32;

/**
 * Bounded, per-library work list. No thumbnails or recognized text here. The
 * page cursor is derived from the durable OCR cache, not a second transaction.
 * All reads and writes are serialized on DeskUI.worker.
 */
final class OcrQueue {
    private static final int MAGIC = 0x464F5101;
    private static final int MAX_BYTES = 2 * 1024 * 1024, MAX_PATH = 4096;
    static final int MAX = DeskLibrary.OCR_ENTRIES;
    static final OcrQueue EMPTY = new OcrQueue(false, Collections.emptyMap());

    final boolean paused;
    final Map<File, Job> jobs;
    final int active;

    OcrQueue(boolean paused, Map<File, Job> jobs) {
        this.paused = paused;
        this.jobs = Collections.unmodifiableMap(new LinkedHashMap<>(jobs));
        int count = 0;
        for (Job job : jobs.values()) if (job.active()) count++;
        active = count;
    }

    static final class Job {
        final File file;
        final String language;
        final long modified, bytes;
        final boolean pdf;

        private Job(File file, String language, long modified, long bytes) {
            this.file = file;
            this.language = language;
            this.modified = modified;
            this.bytes = bytes;
            pdf = OcrPages.pdf(file);
        }

        static Job capture(File file) throws IOException {
            if (!eligible(file)) return null;
            // Offline files, cloud placeholders and reparse points must not be
            // opened as a side effect of a background queue.
            BasicFileAttributes a = IndexDuplicates.attributes(file);
            if (a == null) return null;
            long modified = a.lastModifiedTime().toMillis(), size = a.size();
            if (size > 50 * DeskStart.MB || modified < 0) return null;
            return new Job(file, DeskLibrary.cfg.language, modified, size);
        }

        private static boolean eligible(File file) {
            return file.isAbsolute() && !file.getPath().startsWith("\\\\")
                    && file.getPath().length() <= MAX_PATH
                    && file.toPath().equals(file.toPath().normalize())
                    && DeskLibrary.imageFile(file.getName());
        }

        boolean active() {
            return language.equals(DeskLibrary.cfg.language) && DeskLibrary.valid(file.getPath());
        }

        String key() {
            return language + "\t" + DeskLibrary.cfg.pages + "\t" + modified + "\t" + bytes + "\t" + file.getPath();
        }

        boolean current() {
            try {
                if (!active()) return false;
                BasicFileAttributes a = IndexDuplicates.attributes(file);
                return a != null && a.lastModifiedTime().toMillis() == modified && a.size() == bytes;
            } catch (IOException | SecurityException | UnsupportedOperationException unavailable) { return false; }
        }

        private int storedBytes() {
            // Two writeUTF lengths, ASCII mode, two longs, modified UTF-8 path.
            int n = 20 + language.length();
            String path = file.getPath();
            for (int i = 0; i < path.length(); i++) {
                char ch = path.charAt(i);
                n += ch > 0 && ch < 128 ? 1 : ch < 2048 ? 2 : 3;
            }
            return n;
        }

        OcrText record() { return DeskLibrary.cachedOcr(key()); }

        int next() {
            OcrText old = record();
            if (!pdf) return old == null ? 0 : -1;
            return old == null ? 1 : old.nextPage(DeskLibrary.cfg.ocrIdlePages);
        }

        String progress() {
            if (!pdf) return "图片";
            OcrText old = record();
            int target = DeskLibrary.cfg.ocrIdlePages;
            if (old != null && old.total > 0) target = Math.min(target, old.total);
            String limit = (old == null || old.total == 0 ? "最多 " : "") + target + " 页";
            return "已检查 " + (old == null ? 0 : old.counted(target)) + " / " + limit;
        }

        OcrPages request() throws IOException {
            int number = next();
            if (number < 0) return null;
            return OcrPages.parse(file, pdf ? Integer.toString(number) : "", 1);
        }

        boolean needed() {
            try {
                OcrPages request = request();
                return request != null && !OcrFailure.deferred(file, request);
            } catch (IOException invalid) { return false; }
        }
    }

    private static Path file() { return DeskLibrary.base.toPath().resolve("ocr-queue.dat"); }
    private static IOException invalid() { return new IOException("后台队列不可读取，请检查资料库存储位置。"); }

    private static void validate(Path path) throws IOException {
        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES))
            throw invalid();
    }

    static OcrQueue load() throws IOException {
        Path path = file();
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return EMPTY;
        validate(path);
        long size = Files.size(path);
        if (size < 13 || size > MAX_BYTES) throw invalid();
        byte[] content = new byte[(int)size - 4];
        CRC32 crc = new CRC32();
        try (DataInputStream source = new DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
            source.readFully(content);
            crc.update(content);
            if ((int)crc.getValue() != source.readInt() || source.read() != -1) throw invalid();
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(content))) {
            if (in.readInt() != MAGIC) throw invalid();
            boolean paused = in.readBoolean();
            int count = in.readInt();
            if (count < 0 || count > MAX) throw invalid();
            Map<File, Job> jobs = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                File file = new File(in.readUTF());
                String lang = in.readUTF();
                long modified = in.readLong(), bytes = in.readLong();
                if (!Job.eligible(file) || !lang.equals(OcrLanguages.normalize(lang))
                        || modified < 0 || bytes < 0 || bytes > 50 * DeskStart.MB || jobs.containsKey(file))
                    throw invalid();
                // Only lexical checks here. Never probe a path from another library.
                if (DeskLibrary.valid(file.getPath())) jobs.put(file, new Job(file, lang, modified, bytes));
            }
            if (in.read() != -1) throw invalid();
            return new OcrQueue(paused, jobs);
        } catch (InvalidPathException broken) { throw invalid(); }
    }

    void save() throws IOException {
        if (jobs.size() > MAX) throw invalid();
        Path path = file();
        validate(path);
        if (jobs.isEmpty() && !paused) { Files.deleteIfExists(path); return; }
        DeskLibrary.guard();
        DeskLibrary.check();
        Path tmp = Files.createTempFile(DeskLibrary.base.toPath(), "ocr-queue-", ".tmp");
        try {
            CRC32 crc = new CRC32();
            try (OutputStream stream = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                DataOutputStream out = new DataOutputStream(new java.util.zip.CheckedOutputStream(stream, crc));
                out.writeInt(MAGIC);
                out.writeBoolean(paused);
                out.writeInt(jobs.size());
                for (Job job : jobs.values()) {
                    out.writeUTF(job.file.getPath());
                    out.writeUTF(job.language);
                    out.writeLong(job.modified);
                    out.writeLong(job.bytes);
                    if (out.size() > MAX_BYTES - 4) throw new IOException("后台队列超过 2 MiB，已保留原队列。");
                }
                out.writeInt((int)crc.getValue());
                out.flush();
            }
            DeskLibrary.guard();
            DeskLibrary.check();
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    static void clear() throws IOException {
        Path path = file();
        validate(path);
        Files.deleteIfExists(path);
    }

    OcrQueue append(List<File> files) {
        Map<File, Job> next = new LinkedHashMap<>(jobs);
        int size = 13;
        for (Job job : jobs.values()) size += job.storedBytes();
        for (File file : files) {
            if (DeskLibrary.stop) break;
            if (next.size() >= MAX && !next.containsKey(file)) continue;
            try {
                Job job = Job.capture(file);
                if (job == null || !job.needed()) continue;
                Job old = next.get(file);
                int delta = job.storedBytes() - (old == null ? 0 : old.storedBytes());
                if (size + delta > MAX_BYTES) continue;
                next.put(file, job);
                size += delta;
            } catch (IOException | SecurityException | UnsupportedOperationException unavailable) {
                // A failed read belongs to the next coverage pass.
            }
        }
        return new OcrQueue(paused, next);
    }

    Job first() {
        for (Job job : jobs.values()) if (job.active()) return job;
        return null;
    }

    OcrQueue without(Job current) {
        Map<File, Job> next = new LinkedHashMap<>(jobs);
        next.remove(current.file, current);
        return new OcrQueue(paused, next);
    }

    OcrQueue promote(Job current) {
        Map<File, Job> next = new LinkedHashMap<>();
        next.put(current.file, current);
        for (Job job : jobs.values()) if (!job.file.equals(current.file)) next.put(job.file, job);
        return new OcrQueue(paused, next);
    }

    // Round-robin within one batch. Unstarted files wait until a slot opens.
    OcrQueue advance(Job current, int batch) {
        if (current.next() < 0) return without(current);
        if (batch <= 1 || active <= 1) return this;
        Map<File, Job> next = new LinkedHashMap<>();
        int count = 1;
        for (Job job : jobs.values()) {
            if (job == current) continue;
            next.put(job.file, job);
            if (job.active() && ++count == batch) next.put(current.file, current);
        }
        next.put(current.file, current);
        return new OcrQueue(paused, next);
    }
}
