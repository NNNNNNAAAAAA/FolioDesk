// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Explicitly requested, local-only duplicate checks. No file replacements or links. */
final class IndexDuplicates extends DeskLibrary {
    private static final long FILE_LIMIT = 64 * MB, READ_LIMIT = 2048 * MB;
    private static final int CANDIDATE_LIMIT = 100000, GROUP_LIMIT = 4096;
    private static volatile Map<File, Copy> verified = Collections.emptyMap();
    private final Map<Long, List<File>> sizes = new LinkedHashMap<>();
    private final Map<File, Copy> found = new HashMap<>();
    private final BooleanSupplier cancelled;
    private int candidates;
    private long reads;
    int groups, copies, skipped;
    long bytes;
    final StringBuilder examples = new StringBuilder();

    IndexDuplicates(BooleanSupplier cancelled) { this.cancelled = cancelled; }

    void accept(File file, long size) {
        if (size == 0) return;
        if (size > FILE_LIMIT || candidates >= CANDIDATE_LIMIT) { skipped++; return; }
        sizes.computeIfAbsent(size, n -> new ArrayList<>()).add(file);
        candidates++;
    }

    private static final class Copy {
        final File file;
        final BasicFileAttributes stamp;
        final String digest;
        List<Copy> group;

        Copy(File file, BasicFileAttributes stamp, String digest) {
            this.file = file;
            this.stamp = stamp;
            this.digest = digest;
        }

        boolean current() throws IOException {
            BasicFileAttributes now = attributes(file);
            return now != null && now.size() == stamp.size() &&
                now.creationTime().equals(stamp.creationTime()) && now.lastModifiedTime().equals(stamp.lastModifiedTime()) &&
                Objects.equals(stamp.fileKey(), now.fileKey());
        }
    }

    static BasicFileAttributes attributes(File file) throws IOException {
        if (!valid(file.getPath())) return null;
        Path path = file.toPath();
        BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isRegularFile() || a.isOther() || a.isSymbolicLink() || !path.equals(path.toRealPath())) return null;
        // Don't recall offline or cloud placeholder data just to find duplicates.
        if (File.separatorChar == '\\') {
            int flags = (Integer)Files.getAttribute(path, "dos:attributes", LinkOption.NOFOLLOW_LINKS);
            if ((flags & (0x400 | 0x1000 | 0x40000 | 0x400000)) != 0) return null;
        }
        return a;
    }

    private static InputStream open(File file) throws IOException {
        return Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    private static void poll(BooleanSupplier cancel) {
        if (cancel.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    // Only read files sharing an indexed size. Verify state again after the
    // stream closes so a concurrent save cannot seed the reuse table.
    private Copy digest(File file, long size, MessageDigest hash, byte[] buffer) throws IOException {
        BasicFileAttributes a = attributes(file);
        if (a == null || a.size() != size) return null;
        hash.reset();
        try (InputStream input = open(file)) {
            long length = 0;
            int n;
            while ((n = input.read(buffer)) != -1) {
                poll(cancelled);
                length += n;
                if (length > size) return null;
                IndexThrottle.read(n);
                hash.update(buffer, 0, n);
            }
            if (length != size) return null;
        }
        Copy result = new Copy(file, a, Base64.getEncoder().encodeToString(hash.digest()));
        return result.current() ? result : null;
    }

    String contentKey(File file, long size, MessageDigest hash, byte[] buffer) throws IOException {
        Copy copy = digest(file, size, hash, buffer);
        return copy == null ? null : copy.digest;
    }

    void scan() throws Exception {
        byte[] buffer = new byte[65536];
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        for (Map.Entry<Long, List<File>> entry : sizes.entrySet()) {
            poll(cancelled);
            List<File> files = entry.getValue();
            if (files.size() < 2) continue;
            long length = entry.getKey();
            Map<String, List<Copy>> byDigest = new LinkedHashMap<>();
            for (File file : new LinkedHashSet<>(files)) {
                if (length > READ_LIMIT - reads) { skipped++; continue; }
                reads += length;
                try {
                    Copy record = digest(file, length, hash, buffer);
                    if (record == null) { skipped++; continue; }
                    byDigest.computeIfAbsent(record.digest, k -> new ArrayList<>()).add(record);
                } catch (IOException | UnsupportedOperationException unreadable) { skipped++; }
            }
            for (List<Copy> group : byDigest.values()) if (group.size() > 1) {
                groups++;
                copies += group.size() - 1;
                bytes += length * (group.size() - 1);
                if (groups <= 20) {
                    examples.append("\n").append(group.size()).append(" 份，每份 ")
                        .append(LibraryStatus.size(length)).append('\n');
                    for (int i = 0; i < Math.min(group.size(), 4); i++)
                        examples.append("  ").append(group.get(i).file).append('\n');
                    if (group.size() > 4) examples.append("  …\n");
                }
                if (found.size() + group.size() <= GROUP_LIMIT)
                    for (Copy c : group) {
                        c.group = group;
                        found.put(c.file, c);
                    }
            }
        }
        poll(cancelled);
        verified = Collections.unmodifiableMap(found);
    }

    static void clear() { verified = Collections.emptyMap(); }

    // A group is only a lookup hint. The final comparison re-reads both
    // versions before the caller reuses content; never share file metadata.
    static String group(File file) {
        Copy found = verified.get(file);
        if (found == null) return null;
        try { return found.current() ? found.digest : null; }
        catch (IOException | UnsupportedOperationException changed) { return null; }
    }

    static boolean sameContent(File first, File second) throws IOException {
        return sameContent(first, second, () -> false);
    }

    static boolean sameContent(File first, File second, BooleanSupplier cancel) throws IOException {
        Map<File, Copy> snapshot = verified;
        Copy a = snapshot.get(first), b = snapshot.get(second);
        if (a == null || b == null || a == b || a.group != b.group ||
                !extension(first).equalsIgnoreCase(extension(second))) return false;
        try { return sameBytes(a, b, cancel); }
        catch (NoSuchFileException | EOFException changed) { return false; }
    }

    private static boolean sameBytes(Copy a, Copy b, BooleanSupplier cancel) throws IOException {
        if (!a.current() || !b.current()) return false;
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException unavailable) { return false; }
        byte[] left = new byte[65536], right = new byte[65536];
        try (DataInputStream one = new DataInputStream(open(a.file));
             DataInputStream two = new DataInputStream(open(b.file))) {
            for (long remaining = a.stamp.size(); remaining > 0; ) {
                if (cancel.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                int n = (int)Math.min(remaining, left.length);
                one.readFully(left, 0, n);
                two.readFully(right, 0, n);
                if (!Arrays.equals(left, right)) return false;
                hash.update(left, 0, n);
                IndexThrottle.read(n * 2);
                remaining -= n;
            }
            if (one.read() != -1 || two.read() != -1) return false;
        }
        return a.digest.equals(Base64.getEncoder().encodeToString(hash.digest())) && a.current() && b.current();
    }

    private static String extension(File f) {
        String name = f.getName();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    static String reuse(File file) throws IOException {
        Copy target = verified.get(file);
        if (!cfg.ocr || target == null || !imageFile(file.getName())) return null;
        for (Copy donor : target.group) {
            check();
            if (donor == target || !extension(donor.file).equalsIgnoreCase(extension(file))) continue;
            try {
                String text = reusableOcr(donor.file);
                if (text != null && !text.trim().isEmpty() && sameBytes(target, donor, () -> stop)) return text;
            } catch (IOException | UnsupportedOperationException changed) { check(); }
        }
        return null;
    }
}
