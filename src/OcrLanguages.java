// SPDX-License-Identifier: EPL-1.0

import java.util.*;

/** Stable language keys shared by settings, OCR cache records and retries. */
final class OcrLanguages {
    static final String AUTO = "auto-zh-en-de", MIXED = "mix-zh-en-de";
    static final String ZH = "zh-Hans-CN", EN = "en-US", DE = "de-DE";
    static final List<String> TAGS = Collections.unmodifiableList(Arrays.asList(ZH, EN, DE));

    private OcrLanguages() {}

    static String normalize(String value) {
        if (value == null) return AUTO;
        switch (value) {
            case ZH: case EN: case DE: case AUTO: case MIXED:
            case "mix-zh-en": case "mix-zh-de": case "mix-en-de": return value;
            default: return AUTO;
        }
    }

    static String combination(boolean zh, boolean en, boolean de) {
        if (zh && en && de) return MIXED;
        if (zh && en) return "mix-zh-en";
        if (zh && de) return "mix-zh-de";
        if (en && de) return "mix-en-de";
        throw new IllegalArgumentException("自定义组合至少需要两种语言。仅识别一种时，请选择“固定语言”。");
    }

    static List<String> tags(String value) {
        String key = normalize(value);
        switch (key) {
            case "mix-zh-en": return Arrays.asList(ZH, EN);
            case "mix-zh-de": return Arrays.asList(ZH, DE);
            case "mix-en-de": return Arrays.asList(EN, DE);
            case AUTO: case MIXED: return TAGS;
            default: return Collections.singletonList(key);
        }
    }

    static String label(String value) {
        switch (normalize(value)) {
            case ZH: return "简体中文";
            case EN: return "英语";
            case DE: return "德语";
            case "mix-zh-en": return "中文 + 英语";
            case "mix-zh-de": return "中文 + 德语";
            case "mix-en-de": return "英语 + 德语";
            case MIXED: return "多语言混合";
            default: return "智能自动";
        }
    }
}
