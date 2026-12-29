// SPDX-License-Identifier: EPL-1.0
import java.nio.ByteBuffer;
import java.security.*;
import java.util.*;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.StandardDirectoryReader;
import org.apache.lucene.util.BytesRef;

/** Bounded, process-only cache of unfiltered live document IDs, never document text or open readers. */
final class SearchCandidates {
    static final int LIMIT = 2 * 1024 * 1024;
    private static final int MAX_KEYS = 64;
    private static final Map<String, BitSet> recent = new LinkedHashMap<>(16, .75f, true);
    private static int bytes;
    private static long hits;

    static byte[] commit(IndexReader reader) {
        if (!(reader instanceof StandardDirectoryReader) || reader.maxDoc() > 2000000
                || (DeskLibrary.cfg != null && DeskLibrary.cfg.cacheMiB == 0)) return null;
        // A Lucene version number alone can be shared by independent roots and rebuilt indexes.
        // On readers without a committed segments ID just use the uncached path.
        return ((StandardDirectoryReader)reader).getSegmentInfos().getId();
    }

    static String key(byte[] commit, IndexReader reader, BytesRef term, boolean han, boolean ids) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            hash.update(commit);
            hash.update(ByteBuffer.allocate(16).putLong(((StandardDirectoryReader)reader).getVersion())
                    .putInt(reader.maxDoc()).putInt(reader.numDocs()).array());
            hash.update((byte)((han ? 1 : 0) | (ids ? 2 : 0)));
            hash.update(term.bytes, term.offset, term.length);
            return Base64.getEncoder().encodeToString(hash.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static int charge(BitSet ids) { return 512 + ids.size() / 8; }

    static synchronized BitSet get(String key) {
        BitSet ids = recent.get(key);
        if (ids == null) return null;
        hits++;
        // Plans narrow the returned set in place when intersecting anchors and applying filters.
        return (BitSet)ids.clone();
    }

    static synchronized void put(String key, BitSet ids) {
        if (charge(ids) > LIMIT || recent.containsKey(key)) return;
        BitSet copy = (BitSet)ids.clone();
        int weight = charge(copy);
        Iterator<BitSet> old = recent.values().iterator();
        while (bytes + weight > LIMIT || recent.size() >= MAX_KEYS) {
            bytes -= charge(old.next());
            old.remove();
        }
        recent.put(key, copy);
        bytes += weight;
    }

    static synchronized void clear() {
        recent.clear();
        bytes = 0;
        hits = 0;
    }

    static synchronized long hits() { return hits; }
    static synchronized int bytes() { return bytes; }
}
