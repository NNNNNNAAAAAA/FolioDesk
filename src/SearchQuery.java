// SPDX-License-Identifier: EPL-1.0

import java.io.File;
import java.io.IOException;
import org.apache.lucene.index.IndexReader;
import java.util.*;
import java.util.regex.Matcher;

/** Shared matching semantics for filenames, verified plaintext and page-separated OCR. */
final class SearchQuery {
    static final int MAX_TERMS = 12;
    final String anchor;
    final boolean contextual, fullScan, quickSlides, hanVariants, idVariants, quickPanel;
    private final boolean whole;
    private final FragmentSearch.Needle anchorWord;
    private final SearchRegex regex;
    private final SearchPinyin pinyin;
    private final SearchFuzzy fuzzy;
    private final FragmentSearch.Needle[] positive, negative;
    private final int required;

    static int choose(String text, int mode, DeskSearch.Options options) {
        if (mode == DeskStart.Config.ADVANCED || mode == DeskStart.Config.REGEX || mode == DeskStart.Config.TERMS
                || mode == DeskStart.Config.PINYIN || mode == DeskStart.Config.FUZZY)
            return mode;
        if (options.wholeWords || options.caseSensitive || !options.exclude.trim().isEmpty())
            return DeskStart.Config.FRAGMENT;
        // Tokenizers can treat different punctuation as the same separator in part numbers.
        // Verify the literal identifier before displaying any smart result.
        if (mode == DeskStart.Config.PHRASE && options.smart && (options.resultLimit == DeskSearch.LIMIT || options.quickPanel)
                && (identifier(text) || options.idVariants && SearchVariants.compactModel(text)))
            return DeskStart.Config.FRAGMENT;
        if (mode != DeskStart.Config.AUTO) return mode;
        return DeskLibrary.cfg.analyzer == 0 && text.codePoints().allMatch(FragmentSearch::han)
            ? DeskStart.Config.PHRASE : DeskStart.Config.FRAGMENT;
    }

    static boolean infix(String text) {
        if (text.length() < 3 || text.length() > FragmentSearch.MAX_LENGTH) return false;
        int letters = 0, digits = 0;
        for (int i = 0; i < text.length(); i++) {
            int cp = SearchVariants.width(text.charAt(i));
            if (!SearchVariants.part(cp)) return false;
            if (cp >= '0' && cp <= '9') digits++;
            else letters++;
        }
        return digits > 0 || letters >= 4;
    }

    static boolean identifier(String text) {
        if (text.length() < 3 || text.length() > FragmentSearch.MAX_LENGTH
                || !text.codePoints().anyMatch(Character::isDigit)) return false;
        for (int i = 1; i + 1 < text.length(); i++) {
            if (SearchVariants.separator(text.charAt(i))
                    && Character.isLetterOrDigit(text.codePointBefore(i))
                    && Character.isLetterOrDigit(text.codePointAt(i + 1))) return true;
        }
        return false;
    }

    private static void split(String text, Set<String> include, Set<String> exclude) {
        boolean quoted = false, minus = false;
        StringBuilder token = new StringBuilder();
        for (int i = 0; i <= text.length(); i++) {
            char c = i == text.length() ? ' ' : text.charAt(i);
            if (c == '"') { quoted = !quoted; continue; }
            if (!quoted && (Character.isWhitespace(c) || ",，;；、".indexOf(c) >= 0)) {
                if (token.length() > 0) {
                    (minus ? exclude : include).add(token.toString());
                    token.setLength(0);
                }
                minus = false;
            } else if (c == '-' && !quoted && !minus && token.length() == 0 && include != exclude) {
                minus = true;
            } else token.append(c);
        }
        if (quoted) throw new IllegalArgumentException("关键词的双引号未闭合。");
    }

    private static FragmentSearch.Needle[] needles(Collection<String> terms, DeskSearch.Options options) {
        // A user may deliberately supply both scripts of the same word.
        // Count and highlight an occurrence once when they are equivalent.
        List<FragmentSearch.Needle> result = new ArrayList<>();
        for (String term : terms) {
            FragmentSearch.Needle next = new FragmentSearch.Needle(term, options.caseSensitive,
                options.wholeWords, options.hanVariants, options.idVariants);
            if (result.stream().noneMatch(next::equivalent)) result.add(next);
        }
        return result.toArray(new FragmentSearch.Needle[0]);
    }

    SearchQuery(String term, int mode, DeskSearch.Options options) {
        if (term.length() > FragmentSearch.MAX_LENGTH || options.exclude.length() > FragmentSearch.MAX_LENGTH)
            throw new IllegalArgumentException("搜索词和排除词各最多 256 个字符。");
        whole = options.wholeWords;
        quickPanel = options.quickPanel;
        Comparator<String> order = options.caseSensitive ? Comparator.naturalOrder() : String.CASE_INSENSITIVE_ORDER;
        Set<String> include = new TreeSet<>(order), exclude = new TreeSet<>(order);
        split(options.exclude, exclude, exclude);
        pinyin = mode == DeskStart.Config.PINYIN ? new SearchPinyin(term) : null;
        fuzzy = mode == DeskStart.Config.FUZZY ? new SearchFuzzy(term, options.caseSensitive, whole) : null;
        if (special()) {
            regex = null;
            anchor = "";
        } else if (mode == DeskStart.Config.REGEX) {
            regex = new SearchRegex(term, options.caseSensitive);
            anchor = regex.anchor;
        } else {
            regex = null;
            if (mode == DeskStart.Config.TERMS) split(term, include, exclude);
            else include.add(term);
            if (include.isEmpty()) throw new IllegalArgumentException("请至少输入一个需要包含的关键词。");
            anchor = include.stream().max(Comparator.comparingLong(t ->
                t.codePoints().filter(Character::isLetterOrDigit).count())).get();
        }
        if (include.size() > MAX_TERMS || exclude.size() > MAX_TERMS)
            throw new IllegalArgumentException("包含和排除各最多 12 个关键词。");
        hanVariants = regex == null && options.hanVariants && anchor.codePoints().anyMatch(FragmentSearch::han);
        idVariants = regex == null && options.idVariants && SearchVariants.number(anchor);
        positive = needles(include, options);
        negative = needles(exclude, options);
        anchorWord = positive.length == 1 ? positive[0] : positive.length == 0 ? null
            : new FragmentSearch.Needle(anchor, options.caseSensitive, whole, hanVariants, idVariants);
        required = (1 << Math.max(1, positive.length)) - 1;
        contextual = negative.length > 0 || positive.length > 1;
        fullScan = regex != null || contextual || special();
        quickSlides = !fullScan;
    }

    boolean special() { return pinyin != null || fuzzy != null; }

    BitSet candidates(IndexReader reader, int analyzer, Runnable poll) throws IOException {
        return pinyin != null ? pinyin.candidates(reader, analyzer, poll) : fuzzy.candidates(reader, analyzer, poll);
    }

    private boolean excluded(String text, Runnable check) {
        for (FragmentSearch.Needle word : negative)
            if (word.find(text, 0, check) != null) return true;
        return false;
    }

    boolean probe(String text, Runnable check) {
        if (text == null || text.isEmpty()) return false;
        if (regex != null || special()) return scan(text, check, true) != null;
        return anchorWord.find(text, 0, check) != null;
    }

    private SearchMatch scan(String text, Runnable check, boolean firstOnly) {
        if (text == null || text.isEmpty()) return null;
        SearchMatch hit = null;
        if (pinyin != null) hit = pinyin.scan(text, check, firstOnly);
        else if (fuzzy != null) hit = fuzzy.scan(text, check, firstOnly);
        else if (regex != null) {
            try {
                Matcher matcher = regex.matcher(text, check);
                int empty = 0;
                // A form feed is an explicit page boundary, including for
                // expressions such as .* and \s+. Preserve absolute offsets.
                pages: for (int start = 0; start < text.length();) {
                    int end = text.indexOf('\f', start);
                    if (end < 0) end = text.length();
                    matcher.region(start, end);
                    while (matcher.find()) {
                        if (matcher.end() == matcher.start()) {
                            if (++empty > 1024) throw new SearchRegex.Limit();
                            continue;
                        }
                        if (whole && !FragmentSearch.boundaries(text, matcher.start(), matcher.end())) continue;
                        if (hit == null) hit = new SearchMatch();
                        if (!hit.add(matcher.start(), matcher.end(), 1) || firstOnly) break pages;
                    }
                    start = end + 1;
                }
            } catch (StackOverflowError failure) {
                throw new SearchRegex.Limit();
            }
        } else {
            for (int i = 0; i < positive.length; i++) {
                int at = 0;
                while (at < text.length()) {
                    int[] match = positive[i].find(text, at, check);
                    if (match == null) break;
                    if (hit == null) hit = new SearchMatch();
                    if ((hit.count & 511) == 0) check.run();
                    if (!hit.add(match[0], match[1], 1 << i)) break;
                    at = match[1];
                }
            }
        }
        if (!firstOnly && hit != null) {
            hit.literal = positive.length == 1;
            hit.finish(text);
        }
        return hit;
    }

    // Positive terms may be distributed across sources. A negative in any
    // inspected source vetoes the file. Do not join the ends of two OCR pages.
    SearchMatch evaluate(File file, String body, String ocr, boolean partial, Runnable check) {
        String name = file.getName();
        check.run();
        if (excluded(name, check) || body != null && excluded(body, check)) return null;
        SearchMatch best = scan(body, check, false);
        int mask = best == null ? 0 : best.mask;
        if (ocr != null && !ocr.isEmpty() && (mask != required || negative.length > 0)) {
            int index = 0;
            for (int start = 0; start < ocr.length();) {
                int end = ocr.indexOf('\f', start);
                if (end < 0) end = ocr.length();
                String page = ocr.substring(start, end);
                if (excluded(page, check)) return null;
                if (mask != required) {
                    SearchMatch hit = scan(page, check, false);
                    if (hit != null) {
                        mask |= hit.mask;
                        if (best == null) {
                            best = hit;
                            best.ocr = true;
                            best.page = DeskLibrary.ocrPage(file, index);
                        }
                    }
                }
                index++;
                start = end + 1;
            }
        }
        if (mask != required) {
            SearchMatch hit = scan(name, check, false);
            if (hit != null) {
                mask |= hit.mask;
                if (best == null) { best = hit; best.filename = true; }
            }
        }
        if (best == null || mask != required) return null;
        if (partial || best.filename || best.ocr || best.mask != required) best.complete = false;
        return best;
    }
}
