// SPDX-License-Identifier: EPL-1.0

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.InvalidPathException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.apache.lucene.document.Document;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;

/**
 * Literal fragments against an existing DocFetcher index, on the search worker.
 * The content field has postings but no stored text or offsets. Only read the
 * source of an in-scope candidate to confirm an actual body match. Never treat
 * the presence of a token (which may be from metadata) as a verified result.
 */
final class FragmentSearch extends DeskLibrary {
    static final int MAX_CHECKS = 192, MAX_SECONDS = 20, MAX_LENGTH = 256;
    static final long MAX_DOCUMENT = 16 * MB, MAX_BYTES = 128 * MB;
    private static final String FIELD = "content";
    private static final Pattern SUPPORTED_PARSER = Pattern.compile(
        "TextParser|PdfParser|RtfParser|MS[A-Za-z0-9]+Parser|OpenOfficeParser");
    private static final Pattern SUPPORTED_NAME = Pattern.compile(
        "(?iu).*\\.(txt|md|log|csv|tsv|pdf|rtf|doc[xm]?|xls[xbm]?|ppt[xm]?|od[pts])");
    private static final Set<String> FIELDS = new HashSet<>(Arrays.asList("uid", "parser", "size", "last_modified"));

    static final class Result {
        final List<Match> matches = new ArrayList<>();
        int scanned, checked, skipped;
        boolean truncated;
        String note = "";
    }

    static final class Match {
        final String path, preview;
        final boolean filename;
        final long time, kb;
        final int start, end;

        Match(File file, boolean filename, String text, int[] range) {
            path = file.getPath();
            this.filename = filename;
            time = file.lastModified();
            kb = (file.length() + 1023) / 1024;
            int left = Math.max(0, range[0] - 360), right = Math.min(text.length(), range[1] + 1400);
            if (left > 0 && Character.isLowSurrogate(text.charAt(left))) left--;
            if (right < text.length() && Character.isLowSurrogate(text.charAt(right))) right++;
            preview = (left > 0 ? "…" : "") + text.substring(left, right) + (right < text.length() ? "…" : "");
            start = range[0] - left + (left > 0 ? 1 : 0);
            end = start + range[1] - range[0];
        }
    }

    private static boolean han(int cp) {
        return cp >= 0x3000 && Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
    }

    // Only collapse line breaks between Han characters. Preserve punctuation,
    // spaces within a line and offsets in the original Java/Swing text.
    private static int join(String text, int at) {
        if (at == 0 || !han(text.codePointBefore(at))) return at;
        boolean line = false;
        int i = at;
        while (i < text.length() && i - at < 64) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n' || c == '\f' || c == '\u2028' || c == '\u2029') line = true;
            else if (c != ' ' && c != '\t' && c != '\u3000') break;
            i++;
        }
        return line && i < text.length() && han(text.codePointAt(i)) ? i : at;
    }

    private static int fold(int cp) {
        if (cp < 128) return cp >= 'A' && cp <= 'Z' ? cp + 32 : cp;
        return Character.toLowerCase(Character.toUpperCase(cp));
    }

    // One KMP table per query, reused over filenames and candidates. The ring
    // tracks original offsets even for supplementary characters and newlines.
    private static final class Needle {
        final int[] chars, prefix, offsets;
        int length;

        Needle(String term) {
            chars = new int[term.length()];
            prefix = new int[term.length()];
            offsets = new int[term.length()];
            for (int i = 0; i < term.length();) {
                if (Character.isWhitespace(term.charAt(i))) i = join(term, i);
                int cp = term.codePointAt(i);
                i += Character.charCount(cp);
                chars[length++] = fold(cp);
            }
            for (int i = 1, n = 0; i < length; i++) {
                while (n > 0 && chars[i] != chars[n]) n = prefix[n - 1];
                if (chars[i] == chars[n]) n++;
                prefix[i] = n;
            }
        }

        int[] find(String text, int from) { return find(text, from, null); }

        int[] find(String text, int from, Runnable check) {
            if (length == 0) return null;
            int ring = 0, matched = 0;
            for (int i = Math.max(0, from); i < text.length();) {
                if (check != null && (i & 4095) == 0) check.run();
                if (Character.isWhitespace(text.charAt(i))) i = join(text, i);
                offsets[ring++] = i;
                if (ring == length) ring = 0;
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                cp = fold(cp);
                while (matched > 0 && cp != chars[matched]) matched = prefix[matched - 1];
                if (cp == chars[matched] && ++matched == length) return new int[]{offsets[ring], i};
            }
            return null;
        }
    }

    static int[] find(String text, String term, int from) {
        if (term == null || text == null || term.isEmpty() || from >= text.length()) return null;
        return new Needle(term).find(text, from);
    }

    static boolean contains(String text, String term) { return find(text, term, 0) != null; }

    private static void poll(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean()))
            throw new CancellationException();
    }

    private static int kind(int cp, int analyzer) {
        if (han(cp)) return 1;
        if (Character.isLetter(cp)) return 2;
        // The standard tokenizer keeps adjacent ASCII digits and letters in
        // one token, whereas Ansj may split them at either transition.
        if (analyzer == 0 && cp >= '0' && cp <= '9') return 2;
        return Character.isDigit(cp) ? 3 : 0;
    }

    /**
     * StandardAnalyzer indexes individual Han characters with positions. For
     * Ansj an input character may occur inside a longer token. For a Latin or
     * numeric fragment use containment in the term dictionary, not a prefix
     * query. The original, unescaped user input never enters a query parser.
     */
    static final class Plan {
        final Query phrase;
        final BytesRef[] anchors;

        Plan(String term, int analyzer) {
            List<Query> clauses = new ArrayList<>();
            Set<String> partial = new LinkedHashSet<>();
            for (int i = 0; i < term.length();) {
                int cp = term.codePointAt(i), group = kind(cp, analyzer), begin = i;
                i += Character.charCount(cp);
                if (group == 0) continue;
                while (i < term.length() && group == kind(term.codePointAt(i), analyzer))
                    i += Character.charCount(term.codePointAt(i));
                String run = term.substring(begin, i);
                if (group == 1) {
                    if (analyzer == 0) {
                        String[] words = run.codePoints().limit(24).mapToObj(Character::toChars)
                            .map(String::new).toArray(String[]::new);
                        clauses.add(new PhraseQuery(FIELD, words));
                    } else {
                        run.codePoints().forEach(x -> partial.add(new String(Character.toChars(x))));
                    }
                } else {
                    StringBuilder normalized = new StringBuilder(run.length());
                    run.codePoints().forEach(x -> normalized.appendCodePoint(Character.toLowerCase(x)));
                    partial.add(normalized.toString());
                }
            }
            BooleanQuery.Builder query = new BooleanQuery.Builder();
            clauses.stream().limit(6).forEach(q -> query.add(q, BooleanClause.Occur.MUST));
            phrase = clauses.isEmpty() ? null : query.build();
            anchors = partial.stream().sorted(Comparator.comparingInt(String::length).reversed()).limit(5)
                .map(BytesRef::new).toArray(BytesRef[]::new);
        }

        boolean empty() { return phrase == null && anchors.length == 0; }

        private static boolean contains(BytesRef token, BytesRef needle) {
            int end = token.offset + token.length - needle.length;
            outer: for (int i = token.offset; i <= end; i++) {
                if (token.bytes[i] != needle.bytes[needle.offset]) continue;
                for (int j = 1; j < needle.length; j++)
                    if (token.bytes[i + j] != needle.bytes[needle.offset + j]) continue outer;
                return true;
            }
            return false;
        }

        BitSet candidates(IndexReader reader, BooleanSupplier cancelled) throws IOException {
            poll(cancelled);
            BitSet selected = new BitSet();
            if (phrase != null) {
                IndexSearcher search = new IndexSearcher(reader);
                search.setQueryCache(null);
                search.search(phrase, new SimpleCollector() {
                    int base;
                    public boolean needsScores() { return false; }
                    protected void doSetNextReader(LeafReaderContext ctx) { base = ctx.docBase; }
                    public void collect(int id) {
                        poll(cancelled);
                        selected.set(base + id);
                    }
                });
                if (selected.isEmpty()) return selected;
            }
            if (anchors.length == 0) return selected;
            Terms terms = MultiFields.getTerms(reader, FIELD);
            if (terms == null) return new BitSet();
            TermsEnum cursor = terms.iterator();
            PostingsEnum postings = null;
            Bits live = MultiFields.getLiveDocs(reader);
            BitSet[] documents = new BitSet[anchors.length];
            for (int i = 0; i < documents.length; i++) documents[i] = new BitSet();
            int count = 0;
            for (BytesRef token = cursor.next(); token != null; token = cursor.next()) {
                if ((count++ & 511) == 0) poll(cancelled);
                int hits = 0;
                for (int i = 0; i < anchors.length; i++)
                    if (contains(token, anchors[i])) hits |= 1 << i;
                if (hits == 0) continue;
                postings = cursor.postings(postings, PostingsEnum.NONE);
                for (int id = postings.nextDoc(); id != PostingsEnum.NO_MORE_DOCS; id = postings.nextDoc()) {
                    if ((count++ & 511) == 0) poll(cancelled);
                    if ((live != null && !live.get(id)) || (phrase != null && !selected.get(id))) continue;
                    for (int bits = hits; bits != 0; bits &= bits - 1)
                        documents[Integer.numberOfTrailingZeros(bits)].set(id);
                }
            }
            for (int i = 1; i < documents.length; i++) documents[0].and(documents[i]);
            return documents[0];
        }
    }

    private final Result result = new Result();
    private final Map<File, Match> found = new LinkedHashMap<>();
    private final Needle needle;
    private final Plan plan;
    private final Set<String> stale;
    private final Map<File, Object> roots;
    private final BooleanSupplier cancelled;
    private final IntConsumer progress;
    private final int limit;
    private int percent = -1;
    // Charge source sizes once per attempted candidate and use a cooperative
    // deadline. A synchronous DocFetcher renderer may finish after the deadline.
    private long remaining = MAX_BYTES, started;
    private FragmentSlides slides;

    private FragmentSearch(String term, Set<String> stale, int limit, BooleanSupplier cancel,
                           IntConsumer progress, File scope) {
        // Restrict both the in-memory name scan and Lucene candidates before
        // applying shared limits. An unindexed selection must never widen to all roots.
        if (scope == null) roots = active;
        else {
            Object index = active.get(scope);
            roots = index == null ? Collections.emptyMap() : Collections.singletonMap(scope, index);
        }
        this.stale = stale == null ? Collections.emptySet() : stale;
        this.limit = Math.min(5000, Math.max(0, limit));
        this.cancelled = cancel;
        this.progress = progress;
        needle = new Needle(term);
        plan = new Plan(term, cfg.analyzer);
    }

    private void report(int value) {
        poll(cancelled);
        if (progress != null && value > percent) progress.accept(percent = value);
    }

    private void truncate(String note) {
        result.truncated = true;
        result.note = note;
    }

    private File eligible(File root, String uid) {
        if (uid == null || !uid.startsWith("file://")) return null;
        File file = new File(uid.substring(7));
        try {
            if (!file.toPath().startsWith(root.toPath()) || !valid(file.getPath())
                    || stale.contains(file.getPath())) return null;
            if (canRead(file)) return file;
        } catch (IOException | InvalidPathException | SecurityException ignored) {}
        result.skipped++;
        return null;
    }

    private void record(File file, boolean filename, String text, int[] range) {
        if (found.size() >= limit && !found.containsKey(file)) {
            truncate("仅显示前 " + limit + " 条");
        } else {
            found.put(file, new Match(file, filename, text, range));
        }
    }

    // DocFetcher already keeps the filename tree in memory. Look at names
    // directly, including punctuation and files with no extracted body.
    private void names() throws Exception {
        Method getName = cls(M + "TreeNode").getMethod("getName");
        Method getId = cls(M + "Document").getMethod("getUniqueId");
        int rootNumber = 0;
        for (Map.Entry<File, Object> e : roots.entrySet()) {
            List<?> documents = (List<?>)call(call(e.getValue(), "getRootFolder"), "getDocumentsDeep");
            int n = 0;
            for (Object doc : documents) {
                if ((n++ & 255) == 0) report((int)(20 * (rootNumber + (double)n / documents.size()) / roots.size()));
                result.scanned++;
                String name = (String)getName.invoke(doc);
                int[] range = needle.find(name, 0);
                if (range == null) continue;
                File file = eligible(e.getKey(), (String)getId.invoke(doc));
                if (file != null) record(file, true, name, range);
                if (result.truncated) return;
            }
            rootNumber++;
        }
    }

    // Avoid parsing large OOXML archives even when their compressed file looks
    // small. Use central-directory sizes without extracting files to disk.
    private boolean smallArchive(ZipFile zip) {
        long left = 32 * MB;
        if (zip.size() > 4096) return false;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        Set<String> names = new HashSet<>();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            long n = entry.getSize();
            if (n < 0 || n > left || !names.add(entry.getName())) return false;
            left -= n;
        }
        return true;
    }

    private void checkRead() {
        poll(cancelled);
        if (expired()) throw new CancellationException();
    }

    private void verify(File file, Document doc, Object config, String parser) throws Exception {
        String name = file.getName();
        long length = file.length(), modified = file.lastModified();
        if (length > MAX_DOCUMENT || !Long.toString(length).equals(doc.get("size"))
                || !Long.toString(modified).equals(doc.get("last_modified"))
                || (parser.startsWith("MSExcel") && length > cfg.preview * MB)
                || !SUPPORTED_PARSER.matcher(parser).matches() || !SUPPORTED_NAME.matcher(name).matches()) {
            result.skipped++;
            return;
        }
        if (result.checked >= MAX_CHECKS) { truncate("已核验 " + MAX_CHECKS + " 份候选"); return; }
        if (length > remaining) { truncate("已达候选文件大小上限 128 MB"); return; }
        result.checked++;
        remaining -= length;
        String body = null;
        if (parser.contains("2007") || parser.startsWith("OpenOffice")) {
            try (ZipFile zip = new ZipFile(file)) {
                if (!smallArchive(zip)) { result.skipped++; return; }
                if (parser.equals("MSPowerPoint2007Parser")
                        && name.toLowerCase(Locale.ROOT).endsWith(".pptx")) {
                    if (slides == null) slides = new FragmentSlides(this::checkRead);
                    body = slides.match(zip, s -> needle.find(s, 0, this::checkRead) != null);
                }
            }
        }
        checkRead();
        if (body == null) body = (String)call(cls(M + "parse.ParseService"), "renderText", config, file, name, parser);
        checkRead();
        if (body == null || file.length() != length || file.lastModified() != modified || !canRead(file)) {
            result.skipped++;
            return;
        }
        int[] range = needle.find(body, 0, this::checkRead);
        if (range != null) record(file, false, body, range);
    }

    private boolean expired() {
        if (System.nanoTime() - started <= TimeUnit.SECONDS.toNanos(MAX_SECONDS)) return false;
        truncate("正文核验达到 " + MAX_SECONDS + " 秒");
        return true;
    }

    private void bodies() throws Exception {
        int rootNumber = 0;
        started = System.nanoTime();
        for (Map.Entry<File, Object> e : roots.entrySet()) {
            report(20 + 79 * rootNumber / roots.size());
            Object config = call(e.getValue(), "getConfig");
            try (Directory directory = (Directory)call(e.getValue(), "getLuceneDir");
                    DirectoryReader reader = DirectoryReader.open(directory)) {
                BitSet ids = plan.candidates(reader, () -> {
                    poll(cancelled);
                    return expired();
                });
                int processed = 0, target = Math.min(ids.cardinality(), MAX_CHECKS);
                for (int id = ids.nextSetBit(0); id >= 0; id = ids.nextSetBit(id + 1)) {
                    double fraction = Math.min(1, (double)processed++ / target);
                    report(20 + (int)(79 * (rootNumber + fraction) / roots.size()));
                    if (expired()) return;
                    Document doc = reader.document(id, FIELDS);
                    String parser = doc.get("parser");
                    if (parser == null || parser.equals("FilenameParser")) continue;
                    File file = eligible(e.getKey(), doc.get("uid"));
                    if (file == null) continue;
                    try {
                        verify(file, doc, config, parser);
                    } catch (CancellationException ex) {
                        throw ex;
                    } catch (Exception ex) {
                        // One inaccessible, encrypted or malformed document must
                        // not discard the verified matches from all other files.
                        result.skipped++;
                    }
                    if (result.truncated) return;
                }
            }
            rootNumber++;
        }
    }

    static Result search(String term, Set<String> stale, int limit, BooleanSupplier cancelled,
                         IntConsumer progress) throws Exception {
        return search(term, stale, limit, cancelled, progress, null);
    }

    static Result search(String term, Set<String> stale, int limit, BooleanSupplier cancelled,
                         IntConsumer progress, File scope) throws Exception {
        poll(cancelled);
        if (term == null || term.trim().isEmpty()) return new Result();
        if (term.length() > MAX_LENGTH) {
            Result bad = new Result();
            bad.note = "精确片段最多 " + MAX_LENGTH + " 个字符";
            bad.truncated = true;
            return bad;
        }
        FragmentSearch run = new FragmentSearch(term, stale, limit, cancelled, progress, scope);
        run.report(0);
        run.names();
        if (!run.result.truncated) {
            if (run.plan.empty()) run.result.note = "纯符号不核验正文";
            else try {
                run.bodies();
            } catch (CancellationException ex) {
                if (!run.result.truncated) throw ex;
            }
        }
        run.result.matches.addAll(run.found.values());
        run.report(100);
        return run.result;
    }
}
