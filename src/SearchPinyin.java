// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;

/** Read the engine's existing nlp-lang dictionary on first explicit pinyin search. */
final class SearchPinyin {
    private static final String FIELD = "content";
    private static final int LOW = 0x4e00, HIGH = 0x9fff;
    private static final int MAX_PATHS = 12;
    private static String[][] dictionary;
    private static Set<String> syllables;
    private static final Set<Character> letters = new HashSet<>();
    private final String[][] readings;
    private final String query;
    private final boolean full, initials;
    private final boolean[] split;
    private final List<String[]> plans = new ArrayList<>();
    private boolean broad;

    // The JAR carries nlp-lang's Apache-2.0 LICENSE.txt and NOTICE.txt.
    // No additional tables on disk, network access or change to the index.
    private static synchronized String[][] load() {
        if (dictionary != null) return dictionary;
        String[][] rows = new String[HIGH - LOW + 1][];
        Map<String, String> unique = new HashMap<>();
        try (InputStream stream = SearchPinyin.class.getResourceAsStream("/pinyin.txt")) {
            if (stream == null) throw new IOException();
            try (BufferedReader input = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                int count = 0;
                for (String line; (line = input.readLine()) != null;) {
                    if (line.length() < 3 || line.charAt(1) != '=') continue;
                    int at = line.charAt(0) - LOW;
                    if (at < 0 || at >= rows.length) continue;
                    Set<String> words = new LinkedHashSet<>();
                    for (String word : line.substring(2).split(",")) {
                        int n = word.length();
                        if (n > 0 && Character.isDigit(word.charAt(n - 1))) word = word.substring(0, n - 1);
                        word = word.replace("u:", "v").replace('ü', 'v');
                        if (!word.isEmpty()) words.add(unique.computeIfAbsent(word, w -> w));
                    }
                    if (!words.isEmpty()) { rows[at] = words.toArray(new String[0]); count++; }
                }
                if (count < 1000) throw new IOException();
            }
        } catch (IOException | SecurityException ex) {
            throw new IllegalArgumentException("未能读取拼音表，请检查 DocFetcher 运行环境中的 nlp-lang。");
        }
        syllables = unique.keySet();
        for (String word : syllables) letters.add(word.charAt(0));
        dictionary = rows;
        return rows;
    }

    SearchPinyin(String source) {
        String normalized = source.trim().toLowerCase(Locale.ROOT).replace("u:", "v").replace('ü', 'v');
        StringBuilder text = new StringBuilder();
        split = new boolean[normalized.length() + 1];
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c >= 'a' && c <= 'z') text.append(c);
            else if (Character.isWhitespace(c) || c == '\'' || c == '’' || c == '-') split[text.length()] = true;
            else throw new IllegalArgumentException("请输入无声调的全拼或首字母，例如 caigouhetong 或 cght。");
        }
        if (text.length() < 2 || text.length() > 64)
            throw new IllegalArgumentException("拼音搜索需要 2 至 64 个字母，ü 也可以写成 v。");
        query = text.toString();
        readings = load();
        // Precompute valid spellings once. Limit ambiguous segmentations in
        // the Lucene plan, but never drop alternatives in actual verification.
        boolean[] valid = new boolean[query.length() + 1];
        valid[query.length()] = true;
        for (int i = query.length() - 1; i >= 0; i--) {
            for (int end = i + 1; end <= query.length() && end <= i + 7; end++) {
                if (end > i + 1 && split[end - 1]) break;
                if (valid[end] && syllables.contains(query.substring(i, end))) { valid[i] = true; break; }
            }
        }
        full = valid[0];
        if (full) segment(0, new ArrayList<>(), valid);
        initials = query.chars().allMatch(c -> letters.contains((char)c));
        if (initials) {
            String[] path = new String[query.length()];
            for (int i = 0; i < path.length; i++) path[i] = "*" + query.charAt(i);
            plans.add(path);
        }
        if (!initials && !full) throw new IllegalArgumentException("拼音组合无法识别，请输入全拼或首字母。");
        initialMasks = initials ? new long[readings.length] : null;
        syllableMasks = full ? new long[readings.length][] : null;
        prepareMasks();
    }

    private void segment(int offset, List<String> parts, boolean[] valid) {
        if (plans.size() >= MAX_PATHS) { broad = true; return; }
        if (offset == query.length()) { plans.add(parts.toArray(new String[0])); return; }
        for (int end = offset + 1; end <= query.length() && end <= offset + 7; end++) {
            if (end > offset + 1 && split[end - 1]) break;
            if (!valid[end]) continue;
            String word = query.substring(offset, end);
            if (!syllables.contains(word)) continue;
            parts.add(word);
            segment(end, parts, valid);
            parts.remove(parts.size() - 1);
            if (broad) return;
        }
    }

    private String[] words(int cp) {
        return cp < LOW || cp > HIGH ? null : readings[cp - LOW];
    }

    // Bit i means a spelling may start at query letter i. Precompute masks once
    // per query so 64 repeated initials do not retry 64 prefixes at each Han
    // character. The two arrays of source positions are reused across filenames.
    private final long[] initialMasks;
    private final long[][] syllableMasks;
    private final int[] offsets = new int[64], codes = new int[64];

    private void prepareMasks() {
        long[] letters = new long[128];
        Map<String, long[]> masks = new HashMap<>();
        for (int i = 0; i < query.length(); i++) {
            letters[query.charAt(i)] |= 1L << i;
            if (!full) continue;
            for (int end = i + 1; end <= query.length() && end <= i + 7; end++) {
                if (end > i + 1 && split[end - 1]) break;
                String word = query.substring(i, end);
                if (syllables.contains(word))
                    masks.computeIfAbsent(word, w -> new long[]{0, w.length() - 1})[0] |= 1L << i;
            }
        }
        for (int i = 0; i < readings.length; i++) {
            String[] row = readings[i];
            if (row == null) continue;
            for (String word : row) {
                if (initials && word.charAt(0) < letters.length) initialMasks[i] |= letters[word.charAt(0)];
                if (!full) continue;
                long[] pair = masks.get(word);
                if (pair == null) continue;
                long[] old = syllableMasks[i];
                if (old == null) syllableMasks[i] = pair;
                else {
                    long[] both = Arrays.copyOf(old, old.length + 2);
                    both[old.length] = pair[0];
                    both[old.length + 1] = pair[1];
                    syllableMasks[i] = both;
                }
            }
        }
    }

    // Only on a confirmed full-spelling hit, replay the masks backwards to
    // recover the UTF-16 start across different syllable lengths and readings.
    private int start(int count, long target) {
        int begin = -1;
        for (int i = count - 1; i >= 0 && target != 0; i--) {
            long[] masks = syllableMasks[codes[i & 63]];
            if (masks == null) break;
            long previous = 0;
            for (int m = 0; m < masks.length; m += 2)
                previous |= (target >>> masks[m + 1]) & masks[m];
            if ((previous & 1) != 0) begin = offsets[i & 63];
            target = previous >>> 1;
        }
        return begin;
    }

    SearchMatch scan(String text, Runnable poll, boolean firstOnly) {
        SearchMatch hit = null;
        final long last = 1L << (query.length() - 1);
        long abbreviated = 0, spelled = 0;
        int count = 0;
        for (int i = 0, steps = 0; i < text.length();) {
            if ((++steps & 1023) == 0) poll.run();
            if (Character.isWhitespace(text.charAt(i))) i = FragmentSearch.join(text, i);
            int code = text.charAt(i) - LOW;
            if (code < 0 || code >= readings.length || readings[code] == null) {
                abbreviated = spelled = 0;
                count = 0;
                i++;
                continue;
            }
            offsets[count & 63] = i++;
            codes[count++ & 63] = code;
            if (initials) abbreviated = ((abbreviated << 1) | 1) & initialMasks[code];
            if (full) {
                long possible = (spelled << 1) | 1;
                spelled = 0;
                long[] masks = syllableMasks[code];
                if (masks != null) {
                    for (int m = 0; m < masks.length; m += 2)
                        spelled |= (possible & masks[m]) << masks[m + 1];
                }
            }
            if (((abbreviated | spelled) & last) == 0) continue;
            int begin = (abbreviated & last) != 0
                ? offsets[(count - query.length()) & 63] : start(count, last);
            if (hit == null) hit = new SearchMatch();
            if (!hit.add(begin, i, 1) || firstOnly) break;
            abbreviated = spelled = 0;
            count = 0;
        }
        return hit;
    }

    BitSet candidates(IndexReader reader, int analyzer, Runnable poll) throws IOException {
        Terms terms = MultiFields.getTerms(reader, FIELD);
        if (terms == null) return new BitSet();
        // Ansj groups several Han characters into a single token. A broader
        // first/last-character postings filter avoids assuming token boundaries.
        if (analyzer != 0 || broad || !terms.hasPositions()) return broadCandidates(reader, terms, poll);
        Map<String, List<Term>> words = new HashMap<>();
        for (String[] path : plans)
            for (String part : path) words.computeIfAbsent(part, k -> new ArrayList<>());
        TermsEnum it = terms.iterator();
        if (it.seekCeil(new BytesRef("\u4e00")) == TermsEnum.SeekStatus.END) return new BitSet();
        BytesRef after = new BytesRef("\ua000");
        int count = 0;
        for (BytesRef token = it.term(); token != null && token.compareTo(after) < 0; token = it.next()) {
            if ((++count & 255) == 0) poll.run();
            String text = token.utf8ToString();
            if (text.length() != 1) return broadCandidates(reader, terms, poll);
            String[] row = words(text.charAt(0));
            if (row == null) continue;
            Term term = null;
            for (String syllable : row) {
                List<Term> spelled = words.get(syllable);
                List<Term> first = initials ? words.get("*" + syllable.charAt(0)) : null;
                if (spelled == null && first == null) continue;
                if (term == null) term = new Term(FIELD, token);
                if (spelled != null) spelled.add(term);
                if (first != null && (first.isEmpty() || first.get(first.size() - 1) != term)) first.add(term);
            }
        }
        BitSet ids = new BitSet();
        for (String[] path : plans) {
            poll.run();
            boolean present = true;
            for (String part : path) if (words.get(part).isEmpty()) { present = false; break; }
            if (!present) continue;
            if (path.length == 1) {
                for (Term term : words.get(path[0])) {
                    poll.run();
                    if (it.seekExact(term.bytes())) append(ids, it, reader, poll);
                }
                continue;
            }
            MultiPhraseQuery.Builder query = new MultiPhraseQuery.Builder();
            for (int i = 0; i < Math.min(path.length, 6); i++)
                query.add(words.get(path[i]).toArray(new Term[0]));
            FragmentSearch.collect(reader, query.build(), poll, ids);
        }
        return ids;
    }

    private BitSet broadCandidates(IndexReader reader, Terms terms, Runnable poll) throws IOException {
        TermsEnum it = terms.iterator();
        BitSet first = new BitSet(), last = new BitSet();
        int n = 0;
        for (BytesRef token = it.next(); token != null; token = it.next()) {
            if ((++n & 255) == 0) poll.run();
            if (token.length < 3) continue;
            boolean begin = false, finish = false;
            String term = token.utf8ToString();
            for (int i = 0; i < term.length() && (!begin || !finish); i++) {
                String[] row = words(term.charAt(i));
                if (row == null) continue;
                for (String w : row) {
                    begin |= initials && w.charAt(0) == query.charAt(0) || full && query.startsWith(w);
                    finish |= initials && w.charAt(0) == query.charAt(query.length() - 1) || full && query.endsWith(w);
                }
            }
            if (begin) append(first, it, reader, poll);
            if (finish) append(last, it, reader, poll);
        }
        first.and(last);
        return first;
    }

    private static void append(BitSet bits, TermsEnum it, IndexReader reader, Runnable poll) throws IOException {
        PostingsEnum postings = it.postings(null, PostingsEnum.NONE);
        Bits live = MultiFields.getLiveDocs(reader);
        int n = 0;
        for (int id = postings.nextDoc(); id != PostingsEnum.NO_MORE_DOCS; id = postings.nextDoc()) {
            if ((++n & 511) == 0) poll.run();
            if (live == null || live.get(id)) bits.set(id);
        }
    }
}
