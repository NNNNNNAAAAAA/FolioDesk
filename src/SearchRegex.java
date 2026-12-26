// SPDX-License-Identifier: EPL-1.0

import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Bounded Java regular expressions. User input is never interpolated into a Lucene query. */
final class SearchRegex {
    static final int MAX_LENGTH = 256, MAX_REPEAT = 4096;
    private static final int MAX_STEPS = 32_000_000;
    private static final long MAX_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    private final Pattern pattern;
    final String anchor;

    static final class Limit extends IllegalArgumentException {
        Limit() { super("正则匹配过于复杂，已停止。请缩短表达式，减少重复和分支。"); }
    }

    SearchRegex(String source, boolean sensitive) {
        if (source.length() > MAX_LENGTH) throw new IllegalArgumentException("正则表达式最多 256 个字符。");
        validate(source);
        try {
            int flags = Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
            pattern = Pattern.compile(source, sensitive ? flags : flags | Pattern.CASE_INSENSITIVE);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("正则表达式有误，请检查第 " + Math.max(1, e.getIndex() + 1) + " 个字符附近。");
        } catch (StackOverflowError failure) {
            throw new Limit();
        }
        anchor = prefix(source);
    }

    // Disallow operations that can repeat an empty sub-expression without
    // touching the guarded input. Other backtracking has a per-source budget.
    private static void validate(String s) {
        boolean[] complex = new boolean[17];
        int depth = 0, bracket = 0;
        boolean closedComplex = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                if (++i == s.length()) break;
                char next = s.charAt(i);
                if (Character.isDigit(next) || next == 'k' || next == 'Q' || next == 'E')
                    throw new IllegalArgumentException("正则不支持反向引用和引用块，请使用字符类或转义符。");
                closedComplex = false;
                continue;
            }
            if (c == '[') { bracket++; closedComplex = false; continue; }
            if (bracket > 0) { if (c == ']') bracket--; continue; }
            if (c == '(') {
                if (s.startsWith("(?:", i)) i += 2;
                else if (s.startsWith("(?", i))
                    throw new IllegalArgumentException("正则不支持环视、内联选项或命名组。大小写请用搜索选项设置。");
                if (++depth >= complex.length) throw new Limit();
                complex[depth] = false;
                closedComplex = false;
            } else if (c == ')') {
                if (depth == 0) throw new IllegalArgumentException("正则括号不配对。");
                closedComplex = complex[depth--];
                complex[depth] |= closedComplex;
            } else {
                if (c == '+' || c == '*' || c == '?' || c == '{') {
                    if (closedComplex) throw new Limit();
                    complex[depth] = true;
                    if (c == '{' && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1))) {
                        int n = 0;
                        for (int k = i + 1; k < s.length(); k++) {
                            char ch = s.charAt(k);
                            if (ch == ',') n = 0;
                            else if (ch >= '0' && ch <= '9') {
                                n = 10 * n + ch - '0';
                                if (n > MAX_REPEAT) throw new Limit();
                            } else break;
                        }
                    }
                }
                if (c == '|' || c == '^' || c == '$') complex[depth] = true;
                closedComplex = false;
            }
        }
    }

    // Only use a mandatory leading literal. Alternation or optional prefixes
    // fall back to a live-document scan ordered by the same continuation cursor.
    private static String prefix(String source) {
        if (source.indexOf('|') >= 0) return "";
        int start = source.startsWith("^") ? 1 : 0, i = start;
        while (i < source.length() && Character.isLetterOrDigit(source.codePointAt(i)))
            i += Character.charCount(source.codePointAt(i));
        if (i > start && i < source.length() && "*?{".indexOf(source.charAt(i)) >= 0)
            i = source.offsetByCodePoints(i, -1);
        return source.substring(start, i);
    }

    Matcher matcher(String text, Runnable check) {
        return pattern.matcher(new Guarded(text, check));
    }

    private static final class Guarded implements CharSequence {
        private final String text;
        private final Runnable check;
        private final long deadline = System.nanoTime() + MAX_NANOS;
        private int remaining;

        Guarded(String text, Runnable check) {
            this.text = text;
            this.check = check;
            remaining = (int)Math.min(MAX_STEPS, 65536L + 64L * text.length());
        }

        private void step() {
            if (--remaining < 0) throw new Limit();
            if ((remaining & 511) == 0) {
                check.run();
                if (System.nanoTime() - deadline >= 0) throw new Limit();
            }
        }

        public int length() { step(); return text.length(); }
        public char charAt(int index) { step(); return text.charAt(index); }
        public CharSequence subSequence(int from, int to) { step(); return text.subSequence(from, to); }
        public String toString() { return text; }
    }
}
