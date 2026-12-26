// SPDX-License-Identifier: EPL-1.0
import java.io.File;
import java.nio.file.InvalidPathException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.MultiFields;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.Bits;

/** On-demand breakdown of active, live index records. No stat calls or source reads. */
final class IndexBreakdown extends DeskLibrary {
    private static final Set<String> FIELDS = new HashSet<>(Arrays.asList("uid", "parser", "size"));
    private static final Pattern SIMPLE = Pattern.compile("[a-z0-9][a-z0-9_+-]{0,15}");
    private static final String OTHER = "其他扩展名";
    private static final String NONE = "无扩展名";

    static final class Row {
        final String ext;
        int count, names, unknown;
        long bytes;
        Row(String ext) { this.ext = ext; }
        String rule() { return SIMPLE.matcher(ext).matches() ? "*." + ext : ""; }
        String label() { return rule().isEmpty() ? ext : "." + ext; }
        String suggestion() {
            if (count < 3 || names != count || rule().isEmpty()) return "";
            // Never suggest excluding documents merely because a parser failed.
            // Restrict proposals to reproducible build products and scratch files.
            return ext.matches("tmp|temp|bak|dmp|obj|pdb|pyc|class|part|cache|crdownload") ? rule() : "";
        }
        String sizeText() {
            if (unknown == count) return "—";
            String size = bytes < 1024 ? bytes + " B" : LibraryStatus.size(bytes);
            return (unknown == 0 ? "" : "≥ ") + size;
        }
    }

    static List<Row> scan(Set<String> stale, BooleanSupplier cancel) throws Exception {
        return scan(stale, cancel, null);
    }

    static List<Row> scan(Set<String> stale, BooleanSupplier cancel, IndexDuplicates candidates) throws Exception {
        Map<String, Row> rows = new HashMap<>();
        for (Map.Entry<File, Object> e : active.entrySet()) {
            if (cancel.getAsBoolean()) throw new CancellationException();
            try (Directory dir = (Directory)call(e.getValue(), "getLuceneDir");
                 DirectoryReader reader = DirectoryReader.open(dir)) {
                Bits live = MultiFields.getLiveDocs(reader);
                for (int i = 0; i < reader.maxDoc(); i++) {
                    if ((i & 127) == 0) {
                        if (cancel.getAsBoolean()) throw new CancellationException();
                        IndexThrottle.poll();
                    }
                    if (live != null && !live.get(i)) continue;
                    Document doc = reader.document(i, FIELDS);
                    String uid = doc.get("uid");
                    if (uid == null || !uid.startsWith("file://")) continue;
                    File file = new File(uid.substring(7));
                    try {
                        if (!file.toPath().startsWith(e.getKey().toPath()) || !valid(file.getPath())
                                || stale.contains(file.getPath())) continue;
                    } catch (InvalidPathException invalid) { continue; }
                    String name = file.getName();
                    int dot = name.lastIndexOf('.');
                    String ext = dot <= 0 ? NONE : name.substring(dot + 1).toLowerCase(Locale.ROOT);
                    if (dot > 0 && (!SIMPLE.matcher(ext).matches() ||
                            (rows.size() >= 512 && !rows.containsKey(ext)))) ext = OTHER;
                    Row row = rows.computeIfAbsent(ext, Row::new);
                    row.count++;
                    String parser = doc.get("parser");
                    if (parser == null || "FilenameParser".equals(parser)) row.names++;
                    try {
                        long length = Long.parseLong(doc.get("size"));
                        if (length < 0 || length > Long.MAX_VALUE - row.bytes) row.unknown++;
                        else {
                            row.bytes += length;
                            if (candidates != null) candidates.accept(file, length);
                        }
                    } catch (NumberFormatException missing) { row.unknown++; }
                }
            }
        }
        List<Row> sorted = new ArrayList<>(rows.values());
        sorted.sort(Comparator.comparingInt((Row r) -> r.count).reversed().thenComparing(r -> r.ext));
        return sorted;
    }
}
