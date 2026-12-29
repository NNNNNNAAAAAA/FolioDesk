// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.lang.ref.WeakReference;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;

/** Collapse duplicate watch notifications across commits. Only a bounded
 * fingerprint is kept, and only for the lifetime of the exact published tree
 * object. Backdated edits and equal-length replacements are checked by bytes. */
final class IndexReuse extends DeskLibrary {
    private static final long MAX = 4 * MB;
    private static final int CAP = 512;
    private static final Map<File, Stamp> recent = new LinkedHashMap<File, Stamp>(64,.75f,true) {
        protected boolean removeEldestEntry(Map.Entry<File, Stamp> e) { return size() > CAP; }
    };
    private static Config session;
    private static volatile long avoided;

    static final class Stamp {
        private final long modified, size;
        private final byte[] fingerprint;
        private WeakReference<Object> owner;
        Stamp(BasicFileAttributes a, byte[] hash) {
            modified = a.lastModifiedTime().toMillis();
            size = a.size();
            fingerprint = hash;
        }
    }

    static long saved() { return avoided; }

    static void reset() {
        session = cfg;
        recent.clear();
    }

    // Only the serialized index worker owns the map. Any read failure or
    // uncertainty takes the ordinary parser path, never a partial match.
    static Stamp read(File file, BasicFileAttributes a) {
        if (session != cfg) reset();
        if (a == null || a.size() <= 0 || a.size() > MAX || cfg.cacheMiB == 0) return null;
        try (InputStream input = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[(int)Math.min(a.size(), 65536L)];
            long size = 0;
            while (!stop && size < a.size()) {
                int n = input.read(buf,0,(int)Math.min(buf.length,a.size()-size));
                if (n <= 0) return null;
                IndexThrottle.read(n);
                hash.update(buf,0,n);
                size += n;
            }
            return stop || input.read() != -1 ? null : new Stamp(a,hash.digest());
        } catch (IOException | GeneralSecurityException | RuntimeException unavailable) {
            return null;
        }
    }

    private static boolean same(Stamp a, Stamp b) {
        return a != null && b != null && a.modified == b.modified && a.size == b.size &&
                Arrays.equals(a.fingerprint, b.fingerprint);
    }
    static boolean known(File file, Stamp now, Object document) {
        Stamp last = recent.get(file);
        if (document == null || !same(last,now) || last.owner.get() != document) {
            recent.remove(file);
            return false;
        }
        avoided++;
        return true;
    }

    static void remember(File file, Stamp before, BasicFileAttributes a, Object document) {
        if (before == null || document == null || !same(before, read(file,a))) return;
        before.owner = new WeakReference<>(document);
        recent.put(file,before);
    }
}
