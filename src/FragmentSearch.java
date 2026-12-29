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
import org.apache.lucene.util.BytesRefBuilder;
import org.apache.lucene.util.CharsRefBuilder;

/**
 * Literal fragments against an existing DocFetcher index, on the search worker.
 * The content field has postings but no stored text or offsets. Only read the
 * source of an in-scope candidate to confirm an actual body match. Never treat
 * the presence of a token (which may be from metadata) as a verified result.
 */
final class FragmentSearch extends DeskLibrary {
    static final int MAX_CHECKS = 192, MAX_SECONDS = 20, MAX_LENGTH = 256;
    static final long MAX_DOCUMENT = 16 * MB, MAX_BYTES = 128 * MB;
    static final int LARGE_LIBRARY = 20000, LARGE_SUPPLEMENT_MS = 750;
    private static final String FIELD = "content";
    private static final Pattern SUPPORTED_PARSER = Pattern.compile(
        "TextParser|PdfParser|RtfParser|MS[A-Za-z0-9]+Parser|OpenOfficeParser");
    private static final Pattern SUPPORTED_NAME = Pattern.compile(
        "(?iu).*\\.(txt|md|log|csv|tsv|pdf|rtf|doc[xm]?|xls[xbm]?|ppt[xm]?|od[pts])");
    private static final Set<String> FIELDS = new HashSet<>(Arrays.asList("uid", "parser", "size", "last_modified"));

    static final class Result {
        final List<Match> matches = new ArrayList<>();
        final SearchReport report = new SearchReport();
        int scanned, checked, skipped, reused, cached;
        boolean truncated;
        String note = "";
        Position next;
    }

    static final class Match {
        final String path, preview;
        final boolean filename;
        final long time, kb;
        final int start, end;

        final SearchMatch markup;

        Match(File file, SearchMatch markup) {
            path = file.getPath();
            this.markup = markup;
            filename = markup.filename;
            time = file.lastModified();
            kb = (file.length() + 1023) / 1024;
            preview = markup.text;
            start = markup.ranges.get(0)[0];
            end = markup.ranges.get(0)[1];
        }
    }

    static boolean han(int cp) {
        return cp >= 0x3000 && Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
    }

    // Only collapse line breaks between Han characters. Preserve punctuation,
    // spaces within a line and offsets in the original Java/Swing text.
    static int join(String text, int at) {
        if (at == 0 || !han(text.codePointBefore(at))) return at;
        boolean line = false;
        int i = at;
        while (i < text.length() && i - at < 64) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n' || c == '\u2028' || c == '\u2029') line = true;
            else if (c != ' ' && c != '\t' && c != '\u3000') break;
            i++;
        }
        return line && i < text.length() && han(text.codePointAt(i)) ? i : at;
    }

    static int fold(int cp) {
        if (cp < 128) return cp >= 'A' && cp <= 'Z' ? cp + 32 : cp;
        return Character.toLowerCase(Character.toUpperCase(cp));
    }

    // One KMP table per query, reused over filenames and candidates. The ring
    // tracks original offsets even for supplementary characters and newlines.
    static final class Needle {
        private final boolean sensitive, whole, hanVariants, idVariants;
        final int[] chars, prefix, offsets;
        int length;

        Needle(String term) { this(term, false, false); }

        Needle(String term, boolean sensitive, boolean whole) {
            this(term, sensitive, whole, false, false);
        }

        Needle(String term, boolean sensitive, boolean whole, boolean hanVariants, boolean idVariants) {
            this.sensitive = sensitive;
            this.whole = whole;
            this.hanVariants = hanVariants && term.codePoints().anyMatch(FragmentSearch::han);
            this.idVariants = idVariants && SearchVariants.number(term);
            chars = new int[term.length()];
            prefix = new int[term.length()];
            offsets = new int[term.length()];
            for (int i = 0; i < term.length();) {
                if (Character.isWhitespace(term.charAt(i))) i = skipBreak(term, i);
                int cp = term.codePointAt(i);
                i += Character.charCount(cp);
                chars[length++] = normalize(cp);
            }
            for (int i = 1, n = 0; i < length; i++) {
                while (n > 0 && chars[i] != chars[n]) n = prefix[n - 1];
                if (chars[i] == chars[n]) n++;
                prefix[i] = n;
            }
        }

        private int skipBreak(String text, int at) {
            int joined = join(text, at);
            return idVariants && joined == at ? SearchVariants.wrap(text, at) : joined;
        }

        private int normalize(int cp) {
            if (hanVariants) cp = SearchVariants.simplified(cp);
            if (idVariants) cp = SearchVariants.width(cp);
            return sensitive ? cp : fold(cp);
        }

        boolean equivalent(Needle other) {
            if (length != other.length) return false;
            for (int i = 0; i < length; i++) if (chars[i] != other.chars[i]) return false;
            return true;
        }

        int[] find(String text, int from) { return find(text, from, null); }

        int[] find(String text, int from, Runnable check) {
            if (length == 0) return null;
            int ring = 0, matched = 0, steps = 0;
            for (int i = Math.max(0, from); i < text.length();) {
                if (check != null && (++steps & 4095) == 0) check.run();
                if (Character.isWhitespace(text.charAt(i))) i = skipBreak(text, i);
                offsets[ring++] = i;
                if (ring == length) ring = 0;
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                cp = normalize(cp);
                while (matched > 0 && cp != chars[matched]) matched = prefix[matched - 1];
                if (cp == chars[matched] && ++matched == length) {
                    if (!whole || boundaries(text, offsets[ring], i)) return new int[]{offsets[ring], i};
                    matched = prefix[matched - 1];
                }
            }
            return null;
        }
    }

    private static boolean word(int cp) {
        return cp == '_' || (!han(cp) && Character.isLetterOrDigit(cp));
    }

    static boolean boundaries(String text, int start, int end) {
        return (start == 0 || !word(text.codePointAt(start)) || !word(text.codePointBefore(start)))
            && (end == text.length() || !word(text.codePointBefore(end)) || !word(text.codePointAt(end)));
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

    static void collect(IndexReader reader, Query query, Runnable check, BitSet selected) throws IOException {
        IndexSearcher search = new IndexSearcher(reader);
        search.setQueryCache(null);
        search.search(query, new SimpleCollector() {
            int base;
            public boolean needsScores() { return false; }
            protected void doSetNextReader(LeafReaderContext ctx) { check.run(); base = ctx.docBase; }
            public void collect(int id) {
                check.run();
                selected.set(base + id);
            }
        });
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
        final boolean foldHanTokens, foldIdTokens;

        Plan(String term, int analyzer) {
            this(term, analyzer, false, false);
        }

        Plan(String term, int analyzer, boolean hanVariants, boolean idVariants) {
            foldHanTokens = hanVariants && analyzer != 0;
            foldIdTokens = idVariants;
            if (foldHanTokens || foldIdTokens) {
                StringBuilder normalized = new StringBuilder(term.length());
                for (int i = 0; i < term.length();) {
                    int cp = term.codePointAt(i);
                    i += Character.charCount(cp);
                    if (foldHanTokens) cp = SearchVariants.simplified(cp);
                    if (foldIdTokens) cp = SearchVariants.width(cp);
                    normalized.appendCodePoint(cp);
                }
                term = normalized.toString();
            }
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
                    if (analyzer == 0 && hanVariants) {
                        // Synonyms per position keep mixed-script matching
                        // linear, even when each character has several forms.
                        MultiPhraseQuery.Builder phrase = new MultiPhraseQuery.Builder();
                        run.codePoints().limit(24).forEach(point -> phrase.add(
                            SearchVariants.alternatives(point).codePoints()
                                .mapToObj(ch -> new Term(FIELD, new String(Character.toChars(ch))))
                                .toArray(Term[]::new)));
                        clauses.add(phrase.build());
                    } else if (analyzer == 0) {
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
                collect(reader, phrase, () -> poll(cancelled), selected);
                if (selected.isEmpty()) return selected;
            }
            if (anchors.length == 0) return selected;
            BitSet[] documents = postings(reader, cancelled, phrase == null ? null : selected, anchors,
                foldHanTokens, foldIdTokens);
            for (int i = 1; i < documents.length; i++) documents[0].and(documents[i]);
            return documents[0];
        }

        // For a short identifier a union of one or two character fragments
        // selects most of a large library. A single edit leaves BOTH sides of
        // one omitted character intact. A transposition leaves a complete
        // swapped token. Account for either case in one dictionary traversal.
        static BitSet shortWord(IndexReader reader, BooleanSupplier cancel, String raw) throws IOException {
            String word = raw.toLowerCase(Locale.ROOT);
            int span = word.length() - 1;
            BytesRef[] terms = new BytesRef[3 * span]; // at most 30 distinct bits
            for (int i = 0; i < span; i++) {
                terms[i] = new BytesRef(word.substring(0, i + 1));
                terms[span + i] = new BytesRef(word.substring(span - i));
                terms[2 * span + i] = new BytesRef(word.substring(0, i) + word.charAt(i + 1)
                    + word.charAt(i) + word.substring(i + 2));
            }
            BitSet[] documents = postings(reader, cancel, null, terms);
            BitSet ids = documents[span - 1];
            ids.or(documents[2 * span - 1]);
            for (int cut = 1; cut < span; cut++) {
                BitSet both = documents[cut - 1];
                both.and(documents[2 * span - cut - 1]);
                ids.or(both);
            }
            for (int i = 2 * span; i < terms.length; i++) ids.or(documents[i]);
            return ids;
        }

        // Scan the dictionary once for all three fuzzy alternatives. A Latin
        // or numeric infix may be in the middle of any indexed token.
        static BitSet union(IndexReader reader, BooleanSupplier cancelled, Plan[] plans) throws IOException {
            List<BytesRef> parts = new ArrayList<>();
            BitSet ids = new BitSet();
            for (Plan plan : plans) {
                if (plan.phrase != null) ids.or(plan.candidates(reader, cancelled));
                else Collections.addAll(parts, plan.anchors);
            }
            if (parts.isEmpty()) return ids;
            BitSet[] docs = postings(reader, cancelled, null, parts.toArray(new BytesRef[0]));
            int offset = 0;
            for (Plan plan : plans) {
                if (plan.phrase != null || plan.anchors.length == 0) continue;
                BitSet group = docs[offset++];
                for (int i = 1; i < plan.anchors.length; i++) group.and(docs[offset++]);
                ids.or(group);
            }
            return ids;
        }

        private static BitSet[] postings(IndexReader reader, BooleanSupplier cancelled, BitSet selected,
                                         BytesRef[] anchors) throws IOException {
            return postings(reader, cancelled, selected, anchors, false, false);
        }

        // Normalize only non-ASCII terms, reusing two scratch buffers for
        // the entire dictionary. Do not copy matching document bodies here.
        private static BytesRef normalized(BytesRef token, boolean han, boolean ids,
                                            CharsRefBuilder chars, BytesRefBuilder bytes) {
            int end = token.offset + token.length;
            for (int i = token.offset; i < end; i++) {
                if (token.bytes[i] >= 0) continue;
                chars.copyUTF8Bytes(token);
                boolean changed = false;
                for (int j = 0; j < chars.length(); j++) {
                    char c = chars.charAt(j);
                    if (c < 128) continue;
                    int mapped = han ? SearchVariants.simplified(c) : c;
                    if (ids) mapped = SearchVariants.width(mapped);
                    if (mapped == c) continue;
                    chars.setCharAt(j, (char)Character.toLowerCase(mapped));
                    changed = true;
                }
                if (!changed) return token;
                bytes.copyChars(chars.chars(), 0, chars.length());
                return bytes.get();
            }
            return token;
        }

        private static BitSet[] postings(IndexReader reader, BooleanSupplier cancelled, BitSet selected,
                                         BytesRef[] anchors, boolean han, boolean ids) throws IOException {
            // Cache only complete anchor sets. A query narrowed by a Han phrase,
            // metadata or filters must never poison a later, broader lookup.
            byte[] commit = selected == null && anchors.length <= 5 ? SearchCandidates.commit(reader) : null;
            String[] keys = commit == null ? null : new String[anchors.length];
            BitSet[] documents = new BitSet[anchors.length];
            int missing = 0;
            for (int i = 0; i < documents.length; i++) {
                if (keys != null) {
                    keys[i] = SearchCandidates.key(commit, reader, anchors[i], han, ids);
                    documents[i] = SearchCandidates.get(keys[i]);
                }
                if (documents[i] == null) {
                    missing |= 1 << i;
                    documents[i] = new BitSet();
                }
            }
            poll(cancelled);
            if (missing == 0) return documents;
            Terms terms = MultiFields.getTerms(reader, FIELD);
            if (terms == null) return documents;
            TermsEnum cursor = terms.iterator();
            PostingsEnum postings = null;
            Bits live = MultiFields.getLiveDocs(reader);
            CharsRefBuilder chars = new CharsRefBuilder();
            BytesRefBuilder bytes = new BytesRefBuilder();
            int count = 0;
            for (BytesRef token = cursor.next(); token != null; token = cursor.next()) {
                if ((count++ & 511) == 0) poll(cancelled);
                BytesRef key = han || ids ? normalized(token, han, ids, chars, bytes) : token;
                int hits = 0;
                for (int bits = missing; bits != 0; bits &= bits - 1) {
                    int i = Integer.numberOfTrailingZeros(bits);
                    if (contains(key, anchors[i])) hits |= 1 << i;
                }
                if (hits == 0) continue;
                postings = cursor.postings(postings, PostingsEnum.NONE);
                for (int id = postings.nextDoc(); id != PostingsEnum.NO_MORE_DOCS; id = postings.nextDoc()) {
                    if ((count++ & 511) == 0) poll(cancelled);
                    if ((live != null && !live.get(id)) || (selected != null && !selected.get(id))) continue;
                    for (int bits = hits; bits != 0; bits &= bits - 1)
                        documents[Integer.numberOfTrailingZeros(bits)].set(id);
                }
            }
            poll(cancelled);
            if (keys != null) for (int i = 0; i < keys.length; i++)
                if ((missing & (1 << i)) != 0) SearchCandidates.put(keys[i], documents[i]);
            return documents;
        }
    }


    /** A cursor contains no open handles or extracted text. The candidate bitset
     * only has meaning for the exact same Lucene commit and configured roots. */
    static final class Position {
        // A null root is a planning-only pause. No partially collected IDs
        // can be resumed safely, so Continue recomputes them on a fresh reader.
        final File root;
        final List<File> order;
        final long version;
        final int id;
        final BitSet ids;
        final Map<File, String> pending;

        Position(FragmentSearch run, File root, long version, int id, BitSet ids) {
            this.root = root;
            this.order = new ArrayList<>(run.roots.keySet());
            this.version = version;
            this.id = id;
            this.ids = ids;
            this.pending = new LinkedHashMap<>(run.pending);
        }

        static IllegalArgumentException expired() {
            return new IllegalArgumentException("索引或目录已更新，请重新搜索。");
        }
    }

    private final Result result = new Result();
    private final Map<File, Match> found = new LinkedHashMap<>();
    private final Map<File, String> pending = new LinkedHashMap<>();
    private final SearchQuery query;
    private final Plan plan;
    private final Set<String> stale;
    private final Map<File, Object> roots;
    private final File requestedRoot;
    private final BooleanSupplier cancelled;
    private final IntConsumer progress;
    private final DeskSearch.Filter filter;
    private final Map<File, String> ocr;
    private final Set<File> seen;
    private final int limit, allowance;
    private final boolean supplement;
    private boolean large;
    private int pendingChars;
    private long bodyStarted;
    private int percent = -1;
    private long remaining = MAX_BYTES;
    private final long started = System.nanoTime();
    private FragmentSlides slides;
    private FormatBinary formatBinary;

    private FragmentSearch(SearchQuery query, Set<String> stale, int limit, BooleanSupplier cancel,
                           IntConsumer progress, File scope, DeskSearch.Filter filter,
                           Map<File, String> ocr, Set<File> seen, int allowance, boolean supplement) {
        this.requestedRoot = scope;
        this.supplement = supplement;
        if (scope == null) roots = active;
        else {
            roots = new LinkedHashMap<>();
            for (Map.Entry<File, Object> e : active.entrySet())
                if (scope.toPath().startsWith(e.getKey().toPath())) roots.put(e.getKey(), e.getValue());
        }
        this.stale = stale == null ? Collections.emptySet() : stale;
        this.limit = Math.min(DeskSearch.LIMIT, Math.max(0, limit));
        this.cancelled = cancel;
        this.progress = progress;
        this.query = query;
        this.filter = filter;
        this.ocr = ocr;
        this.seen = seen;
        this.allowance = Math.min(allowance, query.quickPanel ? 12 : MAX_CHECKS);
        if (query.quickPanel) remaining = 8 * MB;
        plan = new Plan(query.anchor, cfg.analyzer, query.hanVariants, query.idVariants);
    }

    private void checkQuery() { poll(cancelled); }
    private boolean expired() {
        return System.nanoTime() - started > TimeUnit.SECONDS.toNanos(MAX_SECONDS);
    }

    private static final class Deadline extends RuntimeException {}

    private boolean slowSupplement() {
        if (query.quickPanel) return System.nanoTime() - started > TimeUnit.MILLISECONDS.toNanos(1500);
        return supplement && large && System.nanoTime() - started > TimeUnit.MILLISECONDS.toNanos(LARGE_SUPPLEMENT_MS);
    }

    // Before the candidate set is ready there is no stable resume position.
    private void checkPlanning() {
        checkQuery();
        if (expired() || slowSupplement()) throw new Deadline();
    }

    private void report(int value) {
        checkQuery();
        if (progress != null && value > percent) progress.accept(percent = value);
    }

    private void truncate(String note) {
        result.truncated = true;
        result.note = note;
    }

    private void skip(File file, String reason) {
        result.skipped++;
        result.report.add(file, reason);
    }

    private boolean eligible(File file, File root) {
        if (seen.contains(file)) return false;
        try {
            // Cached OCR or a supplementary name can predate the first index.
            if (root != null && !file.toPath().startsWith(root.toPath())) return false;
            if (requestedRoot != null && !file.toPath().startsWith(requestedRoot.toPath())) return false;
            if (!valid(file.getPath())) return false;
            if (stale.contains(file.getPath())) {
                skip(file, SearchReport.CHANGED);
                return false;
            }
            if (canRead(file)) return filter == null || filter.accept(file, file.lastModified(), file.length());
        } catch (IOException | InvalidPathException | SecurityException ignored) {}
        skip(file, SearchReport.UNAVAILABLE);
        return false;
    }

    private void record(File file, SearchMatch markup) {
        if (markup == null) return;
        if (found.size() >= limit && !found.containsKey(file)) {
            truncate("结果已达上限，请缩小检索范围");
        } else {
            found.put(file, new Match(file, markup));
        }
    }

    // Exclusions and AND queries may need text from the same file. Defer these
    // names/OCR entries until we have also seen their indexed body, if any.
    private void metadata(File file, File root, String uid) {
        if (found.containsKey(file) || pending.containsKey(file) || !eligible(file, root)) return;
        boolean indexedRoot = root != null;
        if (!indexedRoot && query.contextual) {
            for (File dir : roots.keySet()) {
                if (file.toPath().startsWith(dir.toPath())) { indexedRoot = true; break; }
            }
        }
        if (query.contextual && indexedRoot) {
            if (pending.size() >= DeskSearch.LIMIT) {
                truncate("文件名或 OCR 待核验候选已达 " + DeskSearch.LIMIT + " 份，请缩小范围");
                return;
            }
            String key = uid != null ? uid : "file://" + file.getPath().replace('\\', '/');
            pendingChars += key.length() + file.getPath().length();
            if (pendingChars > 1024 * 1024) {
                truncate("待核验文件路径过多，请缩小检索范围");
                return;
            }
            pending.put(file, key);
        } else {
            record(file, query.evaluate(file, null, ocr.get(file), true, this::checkPlanning));
        }
    }

    private void names(List<String> extras) throws Exception {
        large = extras.size() >= LARGE_LIBRARY;
        Method getName = cls(M + "TreeNode").getMethod("getName");
        Method getId = cls(M + "Document").getMethod("getUniqueId");
        int rootNumber = 0;
        for (Map.Entry<File, Object> e : roots.entrySet()) {
            List<?> documents = (List<?>)call(call(e.getValue(), "getRootFolder"), "getDocumentsDeep");
            large |= (long)result.scanned + documents.size() + extras.size() >= LARGE_LIBRARY;
            int n = 0;
            for (Object doc : documents) {
                if ((n++ & 255) == 0) {
                    checkPlanning();
                    report((int)(20 * (rootNumber + (double)n / documents.size()) / roots.size()));
                }
                result.scanned++;
                String name = (String)getName.invoke(doc);
                if (!query.probe(name, this::checkPlanning)) continue;
                String uid = (String)getId.invoke(doc);
                if (uid != null && uid.startsWith("file://")) metadata(new File(uid.substring(7)), e.getKey(), uid);
                if (result.truncated) return;
            }
            // The upstream file tree excludes solid archives. Their physical records
            // live in the same Lucene index and still participate in filename matches.
            if (cfg.archives) {
                List<String> paths = new ArrayList<>();
                FormatSupport.archivePaths(e.getValue(), paths, () -> { checkPlanning(); return false; });
                for (String path : paths) {
                    checkPlanning();
                    result.scanned++;
                    File file = new File(path);
                    if (query.probe(file.getName(), this::checkPlanning)) metadata(file, e.getKey(), null);
                    if (result.truncated) return;
                }
            }
            rootNumber++;
        }
        for (String row : extras) {
            checkPlanning();
            int tab = row.indexOf('\t');
            if (tab <= 0) continue;
            File f = new File(row.substring(0, tab));
            if (query.probe(f.getName(), this::checkPlanning)) metadata(f, null, null);
            if (result.truncated) return;
        }
        for (Map.Entry<File, String> entry : ocr.entrySet()) {
            checkPlanning();
            for (String page : entry.getValue().split("\f", -1)) {
                if (query.probe(page, this::checkPlanning)) {
                    metadata(entry.getKey(), null, null);
                    break;
                }
            }
            if (result.truncated) return;
        }
    }

    private BitSet select(File root, DirectoryReader reader) throws IOException {
        Bits live = MultiFields.getLiveDocs(reader);
        BitSet ids;
        if (query.special()) {
            ids = query.candidates(reader, cfg.analyzer, this::checkPlanning);
        } else if (plan.empty()) {
            ids = new BitSet(reader.maxDoc());
            for (int i = 0; i < reader.maxDoc(); i++) {
                if ((i & 511) == 0) checkPlanning();
                if (live == null || live.get(i)) ids.set(i);
            }
        } else {
            ids = plan.candidates(reader, () -> { checkPlanning(); return false; });
        }
        for (Iterator<Map.Entry<File, String>> it = pending.entrySet().iterator(); it.hasNext();) {
            checkPlanning();
            Map.Entry<File, String> e = it.next();
            File file = e.getKey();
            if (!file.toPath().startsWith(root.toPath())) continue;
            PostingsEnum docs = MultiFields.getTermDocsEnum(reader, "uid", new BytesRef(e.getValue()));
            boolean present = false;
            if (docs != null) {
                for (int d = docs.nextDoc(); d != PostingsEnum.NO_MORE_DOCS; d = docs.nextDoc()) {
                    if (live != null && !live.get(d)) continue;
                    ids.set(d);
                    present = true;
                }
            }
            if (!present && eligible(file, root)) {
                record(file, query.evaluate(file, null, ocr.get(file), true, this::checkPlanning));
            }
            it.remove();
            if (result.truncated) break;
        }
        return ids;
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

    // Pause before reading the next eligible document. Finish an in-flight
    // synchronous parser first; do not silently drop it on a deadline boundary.
    // Only the current batch can hold parsed text, and only after an explicit
    // duplicate inspection. Source-specific metadata, filenames and OCR never
    // come from the donor. Re-read both copies before trusting a cached body.
    private static final class Parsed {
        final File file;
        final Object config;
        final String text;
        Parsed(File f, Object config, String text) {
            file = f;
            this.config = config;
            this.text = text;
        }
    }

    private final Map<String, Parsed> parsed = new HashMap<>();
    private int retainedChars;

    private String reuse(String key, File file, Object config, long length) {
        Parsed old = parsed.get(key);
        if (old == null || old.config != config || remaining < 2 * length) return null;
        remaining -= 2 * length;
        try {
            if (IndexDuplicates.sameContent(old.file, file,
                    () -> cancelled != null && cancelled.getAsBoolean())) {
                result.reused++;
                return old.text;
            }
        } catch (IOException | UnsupportedOperationException | SecurityException changed) {
            checkQuery();
        }
        return null;
    }

    private String verify(File file, Document doc, Object config, String parser) throws Exception {
        String name = file.getName();
        boolean workbook = OfficeRecovery.sheet(parser);
        boolean word = OfficeRecovery.WORD.equals(parser);
        boolean extension = FormatSupport.supported(file) || word || workbook;
        if (FormatSupport.isArchive(FormatSupport.extension(name))
                && (parser == null || !FormatSupport.current(parser))) {
            if (query.contextual) record(file, query.evaluate(file, null, ocr.get(file), true, this::checkQuery));
            return null;
        }
        if (!extension && (parser == null || parser.equals("FilenameParser"))) {
            if (query.contextual) record(file, query.evaluate(file, null, ocr.get(file), true, this::checkQuery));
            return null;
        }
        long length = file.length(), modified = file.lastModified();
        if (query.quickPanel && extension) { skip(file, SearchReport.FORMAT); return null; }
        if (length > (query.quickPanel ? 4 * MB : workbook ? WorkbookReader.MAX_FILE : MAX_DOCUMENT)) { skip(file, SearchReport.TOO_LARGE); return null; }
        if (!Long.toString(length).equals(doc.get("size")) || !Long.toString(modified).equals(doc.get("last_modified"))) {
            skip(file, SearchReport.CHANGED);
            return null;
        }
        if (!extension && parser.startsWith("MSExcel") && length > cfg.preview * MB) {
            skip(file, SearchReport.EXCEL);
            return null;
        }
        if (!extension && (!SUPPORTED_PARSER.matcher(parser).matches() || !SUPPORTED_NAME.matcher(name).matches())) {
            skip(file, SearchReport.FORMAT);
            return null;
        }
        if (result.checked >= allowance) return "本批已核验 " + result.checked + " 份候选";
        if (length > remaining) return query.quickPanel ? "快速核验已达上限" : "本批候选文件大小已达上限 128 MB";
        result.checked++;
        remaining -= length;
        if (workbook || word) {
            String text;
            try {
                text = word ? OfficeRecovery.word(file, cancelled) :
                        WorkbookReader.window(file, cancelled, part -> query.probe(part, this::checkQuery), query.fullScan);
            } catch (FormatDocuments.Limit limit) {
                skip(file, workbook ? "复杂查询核验上限约 839 万字符，请使用普通关键词搜索" : SearchReport.PARSE);
                return null;
            }
            checkQuery();
            if (file.length() != length || file.lastModified() != modified || !canRead(file)) {
                skip(file, SearchReport.CHANGED);
                return null;
            }
            record(file, query.evaluate(file, text, ocr.get(file), workbook && !query.fullScan, this::checkQuery));
            return null;
        }
        // Extraction can depend on the extension and the current set of archive
        // exclusions. Never reuse another file's cache, even for equal bytes.
        if (extension) {
            IndexTextCache.Probe format = remaining >= 2 * length ?
                    IndexTextCache.probeFormat(file, parser, cancelled) : null;
            if (format != null) remaining -= format.bytesRead();
            String text = format == null ? null : format.text;
            if (text == null) {
                if (formatBinary == null) formatBinary = new FormatBinary();
                text = FormatSupport.extract(file, formatBinary, cancelled);
            } else result.cached++;
            checkQuery();
            if (text == null || file.length() != length || file.lastModified() != modified || !canRead(file)) {
                skip(file, text == null ? SearchReport.PARSE : SearchReport.CHANGED);
                return null;
            }
            if (format != null && format.text == null && remaining >= length) {
                long charged = format.bytesRead();
                format.store(text, cancelled);
                remaining -= format.bytesRead() - charged;
            }
            SearchMatch match = query.evaluate(file, text, ocr.get(file), false, this::checkQuery);
            if (match != null && !match.filename && !match.ocr && !match.positions.isEmpty()
                    && FormatSupport.isArchive(FormatSupport.extension(name)))
                match.text = PreviewText.includeMember(text, match.positions.get(0), match.text, match.ranges);
            record(file, match);
            return null;
        }
        String body = null;
        if (parser.contains("2007") || parser.startsWith("OpenOffice")) {
            try (ZipFile zip = new ZipFile(file)) {
                if (!smallArchive(zip)) { skip(file, SearchReport.ARCHIVE); return null; }
                if (query.quickSlides && parser.equals("MSPowerPoint2007Parser")
                        && name.toLowerCase(Locale.ROOT).endsWith(".pptx")) {
                    if (slides == null) slides = new FragmentSlides(this::checkQuery);
                    body = slides.match(zip, s -> query.probe(s, this::checkQuery));
                }
            }
        }
        checkQuery();
        boolean partial = body != null;
        String key = null;
        if (body == null && !parser.equals("TextParser") && length > 0 && length <= 4 * MB) {
            String group = IndexDuplicates.group(file);
            if (group != null) {
                key = parser + "/" + group;
                body = reuse(key, file, config, length);
            }
        }
        IndexTextCache.Probe probe = null;
        if (body == null && cfg.cacheMiB > 0 && length > 0 && length <= 4 * MB && remaining >= 2 * length
                && !parser.equals("TextParser")) {
            probe = IndexTextCache.probe(file, config, parser, cancelled);
            remaining -= probe.bytesRead();
            body = probe.text;
            if (body != null) result.cached++;
        }
        if (body == null) body = (String)call(cls(M + "parse.ParseService"), "renderText", config, file, name, parser);
        checkQuery();
        if (body == null || file.length() != length || file.lastModified() != modified || !canRead(file)) {
            skip(file, body == null ? SearchReport.PARSE : SearchReport.CHANGED);
            return null;
        }
        if (probe != null && probe.text == null && remaining >= length) {
            long charged = probe.bytesRead();
            probe.store(body, cancelled);
            remaining -= probe.bytesRead() - charged;
        }
        if (key != null && !parsed.containsKey(key) && parsed.size() < 12 && !body.isEmpty()
                && body.length() <= 262144 && retainedChars + body.length() <= 1048576) {
            parsed.put(key, new Parsed(file, config, body));
            retainedChars += body.length();
        }
        record(file, query.evaluate(file, body, ocr.get(file), partial, this::checkQuery));
        return null;
    }

    private void bodies(Position resume) throws Exception {
        int rootNumber = 0;
        for (Map.Entry<File, Object> e : roots.entrySet()) {
            File root = e.getKey();
            if (resume != null && !resume.root.equals(root)) { rootNumber++; continue; }
            report(20 + 79 * rootNumber / roots.size());
            Object config = call(e.getValue(), "getConfig");
            try (Directory directory = (Directory)call(e.getValue(), "getLuceneDir");
                    DirectoryReader reader = DirectoryReader.open(directory)) {
                int start = 0;
                BitSet ids;
                if (resume != null) {
                    if (resume.version != reader.getVersion()) throw Position.expired();
                    start = resume.id;
                    ids = resume.ids;
                    resume = null;
                } else {
                    ids = select(root, reader);
                    if (result.truncated) return;
                }
                if (bodyStarted == 0) bodyStarted = System.nanoTime();
                int processed = 0, target = Math.min(ids.cardinality(), allowance);
                for (int id = ids.nextSetBit(start); id >= 0; id = ids.nextSetBit(id + 1)) {
                    double fraction = Math.min(1, (double)processed++ / target);
                    report(20 + (int)(79 * (rootNumber + fraction) / roots.size()));
                    String stop = null;
                    if (expired()) stop = "本批已达 " + MAX_SECONDS + " 秒";
                    else if (slowSupplement()) stop = "首批补查已暂停，可继续核验";
                    else if (supplement && System.nanoTime() - bodyStarted > TimeUnit.SECONDS.toNanos(3))
                        stop = "首批补查已达 3 秒，可继续核验";
                    else {
                        Document doc = reader.document(id, FIELDS);
                        String uid = doc.get("uid");
                        if (uid == null || !uid.startsWith("file://")) continue;
                        File file = new File(uid.substring(7));
                        if (!eligible(file, root)) continue;
                        try {
                            stop = verify(file, doc, config, doc.get("parser"));
                        } catch (CancellationException | SearchRegex.Limit ex) {
                            throw ex;
                        } catch (Exception ex) {
                            // Malformed or encrypted input is local to this candidate.
                            skip(file, SearchReport.PARSE);
                        }
                    }
                    if (stop != null) {
                        result.next = new Position(this, root, reader.getVersion(), id, ids);
                        truncate(stop);
                    }
                    if (result.truncated) return;
                }
            }
            rootNumber++;
        }
    }

    static Result run(SearchQuery query, Set<String> stale, int limit, BooleanSupplier cancel,
                      IntConsumer progress, File scope, DeskSearch.Filter filter, List<String> names,
                      Map<File, String> ocr, Position resume, Set<File> seen, int allowance,
                      boolean supplement) throws Exception {
        if (!DeskSearch.validScope(scope)) {
            if (resume != null) throw Position.expired();
            Result empty = new Result();
            empty.note = "此目录不在已配置的范围内，或当前不可用";
            if (progress != null) progress.accept(100);
            return empty;
        }
        FragmentSearch run = new FragmentSearch(query, stale, limit, cancel, progress, scope,
            filter, ocr, seen, allowance, supplement);
        run.report(0);
        try {
            if (resume != null) {
                if (!resume.order.equals(new ArrayList<>(run.roots.keySet()))) throw Position.expired();
                if (resume.root == null) resume = null;
            }
            if (resume == null) run.names(names);
            else run.pending.putAll(resume.pending);
            if (!run.result.truncated) {
                if (run.plan.empty() && !query.fullScan) run.result.note = "纯符号不核验正文";
                else run.bodies(resume);
            }
        } catch (Deadline stop) {
            if (run.slowSupplement()) {
                run.result.next = new Position(run, null, 0, 0, new BitSet());
                run.truncate("首批补查已暂停，可继续核验");
            } else run.truncate("筛选候选已达 " + MAX_SECONDS + " 秒，请缩小检索范围");
        } finally {
            if (run.formatBinary != null) run.formatBinary.close();
        }
        if (run.result.reused > 0) run.result.note += (run.result.note.isEmpty() ? "" : "  ·  ")
                + "复用 " + run.result.reused + " 份相同正文";
        if (run.result.cached > 0) run.result.note += (run.result.note.isEmpty() ? "" : "  ·  ")
                + "读入 " + run.result.cached + " 份正文缓存";
        run.result.matches.addAll(run.found.values());
        run.report(100);
        return run.result;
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
        return run(new SearchQuery(term, Config.FRAGMENT, new DeskSearch.Options()), stale, limit,
            cancelled, progress, scope, null, Collections.emptyList(), Collections.emptyMap(),
            null, Collections.emptySet(), MAX_CHECKS, false);
    }
}
