// SPDX-License-Identifier: EPL-1.0
import com.sun.jna.Function;
import com.sun.jna.WString;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.*;

/** Source-preserving search folds, never applied to stored documents or query syntax. */
final class SearchVariants {
    private SearchVariants() {}

    // Load only on the first Han query. Windows NLS provides the mapping at
    // runtime. Separate characters prevent contextual substitutions from
    // invalidating a single-codepoint key or the preview's UTF-16 offsets.
    private static final int FIRST = 0x3400, END = 0xA000;
    private static final class Han {
        static final char[] simple = convert(0x02000000); // LCMAP_SIMPLIFIED_CHINESE
        static final char[] traditional = convert(0x04000000);
        static final String[] reverse = reverse();

        private static char[] convert(int flag) {
            try {
                if (!System.getProperty("os.name", "").startsWith("Windows")) return null;
                char[] source = new char[2 * (END - FIRST)], target = new char[source.length];
                for (int i = 0; i < source.length; i += 2) {
                    source[i] = (char)(FIRST + i / 2);
                    source[i + 1] = ' ';
                }
                int n = Function.getFunction("kernel32", "LCMapStringEx", Function.ALT_CONVENTION)
                    .invokeInt(new Object[]{new WString("zh-CN"), flag, source, source.length,
                        target, target.length, null, null, null});
                if (n != target.length) return null;
                char[] result = new char[END - FIRST];
                for (int i = 0; i < result.length; i++) {
                    char c = target[2 * i];
                    if (target[2 * i + 1] != ' ') return null;
                    result[i] = c >= FIRST && c < END ? c : source[2 * i];
                }
                return result;
            } catch (RuntimeException | LinkageError unavailable) {
                return null; // No NLS or JNA. Keep literal search usable.
            }
        }

        private static String[] reverse() {
            if (simple == null) return null;
            // Every spelling in a group must be searchable from any other.
            // For example, a single simplified character may have several
            // different traditional equivalents.
            String[] forms = new String[simple.length];
            for (int i = 0; i < simple.length; i++) {
                char src = (char)(i + FIRST), dest = simple[i];
                if (dest == src) continue;
                int k = dest - FIRST;
                forms[k] = (forms[k] == null ? String.valueOf(dest) : forms[k]) + src;
            }
            return forms;
        }
    }

    static boolean available() { return Han.simple != null; }

    // Only the single-threaded PDF/preview child reads this table. It must not
    // unpack another JNA dispatcher DLL just to match the current search term.
    private static char[] readerForms;

    static int simplified(int cp) {
        if (cp < FIRST || cp >= END) return cp;
        if (readerForms != null) {
            char mapped = readerForms[cp - FIRST];
            return mapped == 0 ? cp : mapped;
        }
        return Han.simple != null ? Han.simple[cp - FIRST] : cp;
    }

    // Only variants capable of comparing equal to a query character matter.
    // Send each non-identity pair once, including when several terms share it.
    static void sendPreviewTerm(DataOutput out, String term, boolean variants) throws IOException {
        out.writeUTF(term);
        BitSet forms = new BitSet();
        if (variants) for (int i = 0; i < term.length(); i++) {
            char ch = term.charAt(i);
            if (ch < FIRST || ch >= END) continue;
            String group = alternatives(ch);
            for (int j = 1; j < group.length(); j++) forms.set(group.charAt(j) - FIRST);
        }
        out.writeShort(forms.cardinality());
        for (int i = forms.nextSetBit(0); i >= 0; i = forms.nextSetBit(i + 1)) {
            out.writeChar(i + FIRST);
            out.writeChar(Han.simple[i]);
        }
    }

    // One bounded buffer per reader process. A reused reader may receive a
    // completely different query or switch from cross-script to literal matching.
    static String readPreviewTerm(DataInput in) throws IOException {
        String term = in.readUTF();
        int count = in.readUnsignedShort();
        if (count > END - FIRST) throw new IOException("Invalid character map");
        if (readerForms == null) readerForms = new char[END - FIRST];
        else Arrays.fill(readerForms, (char)0);
        for (int i = 0; i < count; i++) {
            char source = in.readChar(), target = in.readChar();
            if (source < FIRST || source >= END || target < FIRST || target >= END
                    || readerForms[source - FIRST] != 0) throw new IOException("Invalid character pair");
            readerForms[source - FIRST] = target;
        }
        return term;
    }

    static String alternatives(int cp) {
        int base = simplified(cp);
        String variants = base >= FIRST && base < END && Han.reverse != null ? Han.reverse[base - FIRST] : null;
        return variants == null ? new String(Character.toChars(cp)) : variants;
    }

    // Index-only searches can ask DocFetcher for the two common scripts.
    // Mixed spellings are covered by the per-position query during verification.
    static Set<String> spellings(String term, boolean variants) {
        Set<String> result = new LinkedHashSet<>();
        result.add(term);
        if (!variants || !term.codePoints().anyMatch(FragmentSearch::han) || !available()) return result;
        StringBuilder simple = new StringBuilder(term.length()), trad = new StringBuilder(term.length());
        int first = -1, last = -1;
        for (int i = 0; i < term.length(); i++) {
            char cp = (char)simplified(term.charAt(i));
            simple.append(cp);
            char t = cp >= FIRST && cp < END && Han.traditional != null ? Han.traditional[cp - FIRST] : cp;
            if (simplified(t) != cp) t = cp;
            trad.append(t);
            // Some ambiguous characters are left unchanged by the traditional
            // conversion (notably 采 in 采购). Try the reverse mapping too.
            String forms = cp >= FIRST && cp < END ? Han.reverse[cp - FIRST] : null;
            if (t == cp && forms != null) {
                if (first < 0) first = i;
                last = i;
            }
        }
        result.add(simple.toString());
        result.add(trad.toString());
        // Keep ambiguous substitutions independent (e.g. 採購合同).
        // At most two additional index-only queries, even for long text.
        if (first >= 0) {
            for (int position : new int[]{first, last}) {
                char before = trad.charAt(position);
                trad.setCharAt(position, Han.reverse[before - FIRST].charAt(1));
                result.add(trad.toString());
                trad.setCharAt(position, before);
                if (first == last) break;
            }
        }
        return result;
    }

    static int width(int cp) {
        if (cp >= 0xff01 && cp <= 0xff5e) return cp - 0xfee0;
        switch (cp) {
            case 0x2010: case 0x2011: case 0x2012: case 0x2013:
            case 0x2014: case 0x2212: case 0xfe63: return '-';
            default: return cp;
        }
    }

    static boolean number(String text) {
        return text.length() >= 2 && text.length() <= FragmentSearch.MAX_LENGTH
                && text.codePoints().anyMatch(cp -> width(cp) >= '0' && width(cp) <= '9');
    }

    static boolean compactModel(String text) {
        if (!number(text)) return false;
        int previous = 0;
        for (int i = 0; i < text.length(); i++) {
            int cp = width(text.charAt(i));
            int kind = cp >= '0' && cp <= '9' ? 1 : part(cp) ? 2 : 0;
            if (kind != 0 && previous != 0 && kind != previous) return true;
            previous = kind;
        }
        return false;
    }

    static boolean separator(int cp) { return "-_.,:/\\".indexOf(width(cp)) >= 0; }

    static boolean part(int cp) {
        cp = width(cp);
        return cp >= '0' && cp <= '9' || cp >= 'A' && cp <= 'Z' || cp >= 'a' && cp <= 'z';
    }

    // Joining arbitrary lines of digits could accidentally manufacture an ID
    // from unrelated amounts. Only allow a single wrapped line next to one of
    // the separators present in the identifier, never across a page boundary.
    static int wrap(String text, int at) {
        if (at == 0) return at;
        int left = text.codePointBefore(at);
        if (!part(left) && !separator(left)) return at;
        boolean line = false;
        int i = at;
        for (; i < text.length() && i - at < 32; i++) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n' || c == '\u2028') {
                if (line) return at;
                line = true;
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
            } else if (c != ' ' && c != '\t' && c != '\u3000') break;
        }
        if (!line || i >= text.length()) return at;
        int right = text.codePointAt(i);
        return separator(left) && part(right) || part(left) && separator(right) ? i : at;
    }
}
