// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** One retryable job, scoped to the exact file revision, recognition language and selected pages. */
final class OcrFailure {
    private static final int MAGIC = 0x464F4301, LIMIT = 200;
    private static volatile List<OcrFailure> history = Collections.emptyList();
    final File file;
    final String pages, reason, language;
    final long time;
    final OcrPages request;
    private final long modified, bytes;

    private OcrFailure(File file, OcrPages request, String language, long modified, long bytes, long time, String reason) {
        this.file = file;
        this.request = request;
        this.language = language;
        this.modified = modified;
        this.bytes = bytes;
        this.time = time;
        this.pages = request.label;
        this.reason = reason;
    }

    private boolean version(File f) {
        return file.equals(f) && modified == f.lastModified() && bytes == f.length();
    }

    private boolean same(OcrPages other) {
        return pages.equals(other.label) && request.explicit == other.explicit;
    }

    boolean retryable() throws IOException {
        return history.contains(this) && DeskLibrary.cfg.ocr && language.equals(DeskLibrary.cfg.language)
                && DeskLibrary.canRead(file) && version(file);
    }

    static boolean deferred(File f, OcrPages request) {
        long now = System.currentTimeMillis();
        for (OcrFailure item : history) {
            if (item.language.equals(DeskLibrary.cfg.language) && item.same(request) && item.version(f)
                    && now - item.time < 6 * 3600000L) return true;
        }
        return false;
    }

    static List<OcrFailure> list() {
        List<OcrFailure> visible = new ArrayList<>();
        if (DeskLibrary.cfg.ocr) for (OcrFailure item : history) {
            if (!item.language.equals(DeskLibrary.cfg.language)) continue;
            try {
                if (DeskLibrary.valid(item.file.getPath()) && DeskLibrary.canRead(item.file)
                        && item.version(item.file)) visible.add(item);
            } catch (IOException | InvalidPathException | SecurityException ignored) {
                // An unavailable document is not a retry candidate.
            }
        }
        return Collections.unmodifiableList(visible);
    }

    private static Path file() { return DeskLibrary.base.toPath().resolve("ocr-failures.dat"); }

    static void validatePath() throws IOException {
        Path path = file();
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("OCR 失败记录路径异常，请检查存储位置。");
    }

    static void clear() throws IOException {
        validatePath();
        Files.deleteIfExists(file());
        history = Collections.emptyList();
    }

    // Bind the action to the saved mode shown when the dialog was opened.
    // Publish the in-memory change only after the remaining records are safe.
    static void clearCurrent(String language) throws IOException {
        if (!DeskLibrary.cfg.ocr || !DeskLibrary.cfg.language.equals(language))
            throw new IOException("识别模式已更改，请重新打开失败记录。");
        List<OcrFailure> keep = new ArrayList<>(history);
        if (!keep.removeIf(item -> language.equals(item.language))) return;
        write(keep);
        history = Collections.unmodifiableList(keep);
    }

    static void read() {
        history = Collections.emptyList();
        Path path = file();
        if (!DeskLibrary.cfg.ocr || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            if (Files.size(path) > 2 * DeskStart.MB || in.readInt() != MAGIC) return;
            int count = in.readInt();
            if (count < 0 || count > LIMIT) return;
            List<OcrFailure> records = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                File f = new File(in.readUTF());
                String lang = in.readUTF(), pages = in.readUTF();
                int prefix = in.readInt();
                long modified = in.readLong(), bytes = in.readLong(), time = in.readLong();
                String reason = in.readUTF();
                if (reason.length() > 128 || !lang.matches("[A-Za-z0-9-]{2,40}") || !DeskLibrary.imageFile(f.getName())
                        || !f.isAbsolute() || time <= 0 || time > System.currentTimeMillis()) continue;
                try {
                    OcrPages request = OcrPages.parse(f, pages, prefix);
                    // Keep other modes even if their directory is currently offline or excluded.
                    // Check scope and revision before display or retry, not while reading metadata.
                    records.add(new OcrFailure(f, request, lang, modified, bytes, time, reason));
                } catch (IOException ignored) { /* invalid page specification */ }
            }
            if (in.read() < 0) history = Collections.unmodifiableList(records);
        } catch (IOException | InvalidPathException ignored) {
            // Damage to diagnostic metadata must not prevent use of good OCR text.
        }
    }

    private static void write(List<OcrFailure> entries) throws IOException {
        validatePath();
        if (entries.isEmpty()) { clear(); return; }
        DeskLibrary.guard();
        DeskLibrary.check();
        Path tmp = Files.createTempFile(DeskLibrary.base.toPath(), "ocr-failure-", ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(MAGIC);
                out.writeInt(entries.size());
                for (OcrFailure item : entries) {
                    out.writeUTF(item.file.getPath());
                    out.writeUTF(item.language);
                    out.writeUTF(item.request.explicit ? item.pages : "");
                    out.writeInt(item.request.numbers.length);
                    out.writeLong(item.modified);
                    out.writeLong(item.bytes);
                    out.writeLong(item.time);
                    out.writeUTF(item.reason);
                }
            }
            if (Files.size(tmp) > 2 * DeskStart.MB) throw new IOException("OCR 失败记录超过保护值");
            DeskLibrary.guard();
            DeskLibrary.check();
            Files.move(tmp, file(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    static void update(File f, OcrPages request, Exception error) {
        List<OcrFailure> next = new ArrayList<>();
        String language = DeskLibrary.cfg.language;
        if (error != null) {
            // Do not put document text, command lines or stack traces in the history.
            String reason = error.getMessage();
            if (error.getClass() != IOException.class || reason == null || reason.length() > 128
                    || !reason.matches("[\\p{IsHan}A-Za-z0-9 .,，。、]+"))
                reason = "识别未完成，请检查文件或 OCR 组件。";
            next.add(new OcrFailure(f, request, language, f.lastModified(), f.length(), System.currentTimeMillis(), reason));
        }
        for (OcrFailure old : history) {
            // Explicit success covers the identical automatic prefix. The reverse
            // is unsafe because an automatic request is allowed to stop at EOF.
            boolean cleared = old.same(request) || error == null && request.explicit && old.pages.equals(request.label);
            if (old.file.equals(f) && (!old.version(f) || old.language.equals(language) && cleared)) continue;
            if (next.size() < LIMIT) next.add(old);
        }
        if (error == null && next.size() == history.size()) return;
        history = Collections.unmodifiableList(next);
        try {
            write(next);
        } catch (IOException unavailable) {
            // Keep the in-session retry option. Never turn recognized text into a failed result.
            if (error != null) error.addSuppressed(unavailable);
        }
    }
}
