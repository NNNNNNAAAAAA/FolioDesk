// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

/**
 * A content-addressed, local cache of complete parser results. No path, query,
 * filename, search hits, partial previews or OCR text enter this store.
 * A hit still requires reading and verifying the current source bytes.
 */
final class IndexTextCache extends DeskLibrary {
    private static final String DIRECTORY = "parsed-text-v1";
    private static final long FILE_LIMIT = 4 * MB;
    private static final int CHAR_LIMIT = 262144, TEXT_LIMIT = CHAR_LIMIT * 4;
    private static final int MAGIC = 0x46445431, HEADER = 4 + 64 + 4 + 32;
    private static final int MAX_ENTRIES = 2048;
    private static final long EXPIRY = TimeUnit.DAYS.toMillis(90);
    private static final LinkOption NO_LINK = LinkOption.NOFOLLOW_LINKS;
    private static Path activeDir;
    private static long hits, misses, evicted, inputBytes;
    private static long nextCheck, headroom, charged;
    private static int checkedLimit, checkedReserve;
    private static final Map<Path, Entry> inventory = new HashMap<>();

    private static void poll(BooleanSupplier cancel) {
        if (Thread.currentThread().isInterrupted() || (cancel != null && cancel.getAsBoolean()))
            throw new CancellationException();
    }

    private static Path root() {
        return base.toPath().toAbsolutePath().normalize().resolve(DIRECTORY);
    }

    // Reject redirects, even if a link is substituted after a previous scan.
    private static boolean directory(Path path, boolean create) throws IOException {
        if (!path.equals(root()) || !path.getParent().equals(path.getParent().toRealPath())) return false;
        if (Files.notExists(path, NO_LINK)) {
            if (!create) return false;
            Files.createDirectory(path);
        }
        BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, NO_LINK);
        return a.isDirectory() && !a.isOther() && !a.isSymbolicLink() && path.equals(path.toRealPath());
    }

    private static String hex(byte[] digest) {
        StringBuilder text = new StringBuilder(digest.length * 2);
        for (byte b : digest) text.append(Character.forDigit((b & 255) >>> 4, 16))
                                   .append(Character.forDigit(b & 15, 16));
        return text.toString();
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException missing) { throw new IllegalStateException(missing); }
    }

    // Parser name, type, engine version and relevant settings belong in the
    // identity. Two extensions or two parser policies must never be confused.
    private static String profile(Object settings, String parser, String ext) throws Exception {
        return "DocFetcher-1.1.27/1\n" + parser + '\n' + ext + '\n' + cfg.analyzer + '\n'
            + call(settings, "getTextExtensions") + '\n' + call(settings, "isHtmlPairing") + '\n'
            + call(settings, "isStoreRelativePaths") + '\n' + Locale.getDefault().toLanguageTag();
    }

    static final class Probe {
        private File file;
        private BasicFileAttributes start;
        private String profile, key;
        private Path folder;
        private long bytes;
        String text;

        long bytesRead() { return bytes; }

        private boolean current() throws IOException {
            BasicFileAttributes a = IndexDuplicates.attributes(file);
            return a != null && start != null && start.size() == a.size()
                && start.creationTime().equals(a.creationTime()) && start.lastModifiedTime().equals(a.lastModifiedTime())
                && Objects.equals(start.fileKey(), a.fileKey());
        }

        private String digest(BooleanSupplier cancel) throws IOException {
            poll(cancel);
            if (!current()) return null;
            MessageDigest hash = sha256();
            hash.update(profile.getBytes(StandardCharsets.UTF_8));
            hash.update((byte)0);
            byte[] buf = new byte[65536];
            try (InputStream in = Files.newInputStream(file.toPath(), StandardOpenOption.READ, NO_LINK)) {
                long n = 0;
                while (n < start.size()) {
                    int take = in.read(buf, 0, (int)Math.min(buf.length, start.size() - n));
                    if (take <= 0) return null;
                    n += take;
                    bytes += take;
                    IndexThrottle.read(take);
                    poll(cancel);
                    hash.update(buf, 0, take);
                }
                if (in.read() != -1) return null;
            }
            return current() ? hex(hash.digest()) : null;
        }

        void store(String body, BooleanSupplier cancel) {
            if (key == null || text != null || body == null || body.isEmpty() || body.length() > CHAR_LIMIT
                    || cfg.cacheMiB <= 0 || !folder.equals(root())) return;
            try {
                poll(cancel);
                byte[] raw = body.getBytes(StandardCharsets.UTF_8);
                if (raw.length > TEXT_LIMIT || !body.equals(new String(raw, StandardCharsets.UTF_8))) return;
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(data)) {
                    out.writeInt(MAGIC);
                    out.writeBytes(key);
                    out.writeInt(raw.length);
                    out.write(sha256().digest(raw));
                    try (GZIPOutputStream gzip = new GZIPOutputStream(out)) { gzip.write(raw); }
                }
                // Validate again after parsing. A concurrent rewrite with the
                // same timestamp and length must not publish the wrong body.
                if (!key.equals(digest(cancel))) return;
                publish(folder, key, data.toByteArray(), cancel);
            } catch (CancellationException cancelled) { throw cancelled; }
            catch (IOException | RuntimeException ignored) { /* Caching is optional. */ }
            finally { key = null; }
        }
    }

    static Probe probe(File file, Object config, String parser, BooleanSupplier cancel) {
        return probe(file, config, parser, cancel, false);
    }

    static Probe probeFormat(File file, String parser, BooleanSupplier cancel) {
        if (parser == null || !parser.startsWith("FolioFormat") || !FormatSupport.supported(file)
                || FormatSupport.isArchive(FormatSupport.extension(file.getName())) && !FormatSupport.current(parser))
            return new Probe();
        return probe(file, null, parser, cancel, true);
    }

    // Only cache complete, confirmed parser results. Never the short preview or search excerpt.
    static String extractFormat(File file, Object doc) throws Exception {
        String parser = doc == null ? null : (String)call(doc, "getParserName");
        Probe probe = probeFormat(file, parser, null);
        if (probe.text != null) return probe.text;
        String body = FormatSupport.extract(file);
        probe.store(body, null);
        return body;
    }

    private static Probe probe(File file, Object config, String parser, BooleanSupplier cancel, boolean format) {
        Probe p = new Probe();
        if (cfg == null || base == null || cfg.cacheMiB <= 0 || parser == null || (!format && config == null) || file == null)
            return p;
        int dot = file.getName().lastIndexOf('.');
        if (dot < 0 || !format && !(parser.equals("PdfParser") || parser.startsWith("MS")
                || parser.startsWith("OpenOffice") || parser.equals("RtfParser"))) return p;
        try {
            poll(cancel);
            p.start = IndexDuplicates.attributes(file);
            if (p.start == null || p.start.size() == 0 || p.start.size() > FILE_LIMIT) return p;
            p.file = file;
            // Archive member eligibility depends on the physical path, the rules and parser revision.
            // These inputs are hashed only, never persisted in the cache header.
            p.profile = format ? "FolioDesk/2.8\0" + parser + '\0' + file.getPath() + '\0' + cfg.include + '\0' + cfg.exclude
                    : profile(config, parser, file.getName().substring(dot + 1).toLowerCase(Locale.ROOT));
            p.folder = root();
            p.key = p.digest(cancel);
            if (p.key == null) return p;
            String candidate = read(p.folder, p.key, cancel);
            if (candidate != null && p.current()) {
                p.text = candidate;
                synchronized (IndexTextCache.class) { hits++; inputBytes += p.start.size(); }
            } else synchronized (IndexTextCache.class) { misses++; }
        } catch (CancellationException cancelled) { throw cancelled; }
        catch (Exception ignored) {
            if (p.key != null) synchronized (IndexTextCache.class) { misses++; }
            p.key = null;
        }
        return p;
    }

    private static final class Entry {
        Path path;
        BasicFileAttributes stamp;
        long used, charge;
        int raw;
    }

    private static DataInputStream open(Path path) throws IOException {
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(path, StandardOpenOption.READ, NO_LINK)));
    }

    private static int header(DataInputStream in, String key) throws IOException {
        if (in.readInt() != MAGIC) return -1;
        byte[] name = new byte[64];
        in.readFully(name);
        if (!key.equals(new String(name, StandardCharsets.US_ASCII))) return -1;
        int n = in.readInt();
        return n > 0 && n <= TEXT_LIMIT ? n : -1;
    }

    private static Entry inspect(Path path) throws IOException {
        String name = path.getFileName().toString();
        if (!name.matches("[a-f0-9]{64}\\.fdc")) return null;
        BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, NO_LINK);
        if (!a.isRegularFile() || a.isOther() || a.isSymbolicLink() || a.size() <= HEADER
                || a.size() > TEXT_LIMIT + 2048 || !path.toRealPath().equals(path)) return null;
        try (DataInputStream in = open(path)) {
            int length = header(in, name.substring(0, 64));
            if (length < 0) return null;
            Entry e = new Entry();
            e.raw = length;
            e.path = path;
            e.stamp = a;
            e.used = a.lastModifiedTime().toMillis();
            e.charge = ((a.size() + 4095) / 4096) * 4096;
            return e;
        }
    }

    private static synchronized String read(Path folder, String key, BooleanSupplier cancel) throws IOException {
        select(folder);
        if (!directory(folder, false)) return null;
        Path path = folder.resolve(key + ".fdc");
        if (Files.notExists(path, NO_LINK)) return null;
        Entry e = inspect(path);
        if (e == null) return null;
        Entry known = inventory.get(path);
        if (known != null) e.used = Math.max(e.used, known.used);
        if (System.currentTimeMillis() - e.used > EXPIRY) return null;
        try (DataInputStream in = open(path)) {
            if (header(in, key) != e.raw) return null;
            byte[] sha = new byte[32], body = new byte[e.raw];
            in.readFully(sha);
            try (GZIPInputStream gzip = new GZIPInputStream(in)) {
                int pos = 0;
                while (pos < body.length) {
                    poll(cancel);
                    int n = gzip.read(body, pos, Math.min(16384, body.length - pos));
                    if (n <= 0) return null;
                    pos += n;
                }
                if (gzip.read() != -1 || !MessageDigest.isEqual(sha, sha256().digest(body))) return null;
            }
            // In-memory recency avoids writes (including touching hard links) on hits.
            if (known != null) known.used = System.currentTimeMillis();
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private static long limit(int mib) {
        return Math.max(0, Math.min(mib, 256)) * MB;
    }

    private static void select(Path folder) {
        if (folder.equals(activeDir)) return;
        activeDir = folder;
        hits = misses = evicted = inputBytes = 0;
        inventory.clear();
        nextCheck = 0;
    }

    private static void scan(Path folder, BooleanSupplier cancel) throws IOException {
        select(folder);
        nextCheck = charged = 0;
        Map<Path, Entry> live = new HashMap<>();
        if (directory(folder, false)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, "*.fdc")) {
                int visited = 0;
                for (Path path : stream) {
                    poll(cancel);
                    if (++visited > 2 * MAX_ENTRIES) throw new IOException("解析缓存条目过多，已暂停写入。");
                    try {
                        Entry e = inspect(path);
                        if (e == null) continue;
                        Entry previous = inventory.get(path);
                        if (previous != null) e.used = Math.max(e.used, previous.used);
                        live.put(path, e);
                        charged += e.charge;
                    } catch (NoSuchFileException | EOFException gone) { /* Leave unknown entries alone. */ }
                }
            }
        }
        inventory.clear();
        inventory.putAll(live);
        checkedLimit = cfg.limit;
        checkedReserve = cfg.reserve;
        long capacity = checkedLimit * MB - storageBytes(cfg.store);
        if (!cfg.store.equals(home)) capacity -= storageBytes(new File(home, "temp"));
        headroom = Math.min(capacity, base.getUsableSpace() - checkedReserve * 1024L * MB);
        nextCheck = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    }

    // Only delete a leaf whose application signature, file identity, size and
    // timestamp still match the inspection. Never follow a redirected cache.
    private static boolean remove(Entry old) throws IOException {
        if (!directory(old.path.getParent(), false)) return false;
        Entry now;
        try { now = inspect(old.path); }
        catch (NoSuchFileException gone) { return false; }
        if (now == null || old.raw != now.raw || old.stamp.size() != now.stamp.size()
                || !old.stamp.creationTime().equals(now.stamp.creationTime())
                || !old.stamp.lastModifiedTime().equals(now.stamp.lastModifiedTime())
                || !Objects.equals(old.stamp.fileKey(), now.stamp.fileKey())) return false;
        Files.delete(old.path);
        inventory.remove(old.path);
        charged -= old.charge;
        return true;
    }

    private static long prune(long bytes, boolean clear, BooleanSupplier cancel) throws IOException {
        List<Entry> oldest = new ArrayList<>(inventory.values());
        oldest.sort(Comparator.comparingLong(e -> e.used));
        long removed = 0, stale = System.currentTimeMillis() - EXPIRY;
        for (Entry e : oldest) {
            poll(cancel);
            if (!clear && charged <= bytes && inventory.size() <= MAX_ENTRIES && e.used >= stale) break;
            if (remove(e)) {
                removed += e.stamp.size();
                if (!clear) evicted++;
            }
        }
        return removed;
    }

    private static synchronized void publish(Path folder, String key, byte[] bytes, BooleanSupplier cancel) throws IOException {
        long budget = limit(cfg.cacheMiB), charge = ((bytes.length + 4095L) / 4096) * 4096;
        if (charge > budget || !folder.equals(root())) return;
        poll(cancel);
        if (!folder.equals(activeDir) || checkedLimit != cfg.limit || checkedReserve != cfg.reserve ||
                nextCheck == 0 || System.nanoTime() - nextCheck >= 0) {
            scan(folder, cancel);
            prune(budget, false, cancel);
        }
        if (headroom <= charge + MB || base.getUsableSpace() <= cfg.reserve * 1024L * MB + charge + MB) return;
        Path target = folder.resolve(key + ".fdc");
        if (!directory(folder, true) || !Files.notExists(target, NO_LINK)) return;
        if (charged + charge > budget || inventory.size() >= MAX_ENTRIES)
            prune(Math.min(budget - charge, charged - 1), false, cancel);
        if (charged + charge > budget || inventory.size() >= MAX_ENTRIES) return;
        Path tmp = Files.createTempFile(folder.getParent(), "folio-", ".tmp");
        try {
            Files.write(tmp, bytes, StandardOpenOption.WRITE, NO_LINK);
            poll(cancel);
            if (!directory(folder, false) || !Files.notExists(target, NO_LINK)) return;
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            Entry e = inspect(target);
            if (e != null) {
                inventory.put(target, e);
                charged += e.charge;
                headroom -= e.charge;
            } else nextCheck = 0;
        } finally { Files.deleteIfExists(tmp); }
    }

    // A zero limit disables future lookups/writes. Existing text is only
    // removed by an explicit clear or by a positive lower storage budget.
    static synchronized void trim(int mib) throws IOException {
        if (mib <= 0 || cfg == null || base == null) return;
        scan(root(), null);
        prune(limit(mib), false, null);
    }

    static synchronized long clear() throws IOException {
        SearchCandidates.clear();
        scan(root(), null);
        return prune(0, true, null);
    }

    static synchronized long[] summary() {
        try { scan(root(), null); }
        catch (IOException | RuntimeException ignored) { nextCheck = 0; }
        long bytes = 0, raw = 0;
        for (Entry e : inventory.values()) { bytes += e.stamp.size(); raw += e.raw; }
        return new long[]{bytes, inventory.size(), hits, misses, evicted, Math.max(0, raw - bytes), inputBytes};
    }
}
