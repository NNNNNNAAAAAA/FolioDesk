// SPDX-License-Identifier: EPL-1.0

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Immutable filters shared by the search worker and the filter editor. */
final class QueryFilters {
    static final QueryFilters EMPTY = new QueryFilters("", "", "", "", "", false, false);
    final String path, extensions, minimum, maximum, exclude;
    final boolean sensitive, words;
    private final String pathKey;
    private final Set<String> allowed;
    private final long min, max;

    QueryFilters(String path, String extensions, String minimum, String maximum,
                 String exclude, boolean sensitive, boolean words) {
        this.path = bounded(path, 512, "路径");
        this.pathKey = normalized(this.path);
        this.minimum = bounded(minimum, 20, "最小值");
        this.maximum = bounded(maximum, 20, "最大值");
        this.min = size(this.minimum, true);
        this.max = size(this.maximum, false);
        if (min > max) throw new IllegalArgumentException("最小文件大小不能超过最大值。");
        this.exclude = bounded(exclude, 256, "排除词");
        this.sensitive = sensitive;
        this.words = words;
        Set<String> types = new LinkedHashSet<>();
        for (String part : bounded(extensions, 256, "扩展名").split("[\\s,，、;；]+")) {
            if (part.isEmpty()) continue;
            String value = part.replaceFirst("^\\*?\\.", "").toLowerCase(Locale.ROOT);
            if (!value.matches("[\\p{L}\\p{N}_+-]{1,32}"))
                throw new IllegalArgumentException("扩展名用逗号分隔，例如 pdf, xlsx, docx。");
            types.add(value);
        }
        this.allowed = Collections.unmodifiableSet(types);
        this.extensions = String.join(", ", types);
    }

    private static String bounded(String text, int limit, String field) {
        text = text.trim();
        if (text.length() > limit || text.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException(field + "不能包含控制字符或超过 " + limit + " 字符。");
        return text;
    }

    private static long size(String value, boolean lower) {
        if (value.isEmpty()) return lower ? 0 : Long.MAX_VALUE;
        if (value.matches("[0-9]{1,13}([.,][0-9]{1,6})?")) {
            try {
                return new BigDecimal(value.replace(',', '.')).multiply(BigDecimal.valueOf(DeskStart.MB))
                        .setScale(0, lower ? RoundingMode.CEILING : RoundingMode.FLOOR).longValueExact();
            } catch (ArithmeticException ignored) {}
        }
        throw new IllegalArgumentException("文件大小用 MiB 表示，例如 0.5 或 25。留空表示不限。");
    }

    boolean hasTextRules() { return sensitive || words || !exclude.isEmpty(); }
    boolean active() {
        return hasTextRules() || !allowed.isEmpty() || !path.isEmpty() || !minimum.isEmpty() || !maximum.isEmpty();
    }

    QueryFilters fileRulesOnly() {
        return hasTextRules() ? new QueryFilters(path, extensions, minimum, maximum, "", false, false) : this;
    }

    private static String normalized(String text) {
        return text.toLowerCase(Locale.ROOT).replace('\\', '/');
    }

    static int kind(String extension) {
        if ("PDF".equals(extension)) return 1;
        if (extension.matches("XLS[XMB]?|CSV|ET|ODS")) return 2;
        if (extension.matches("DOC[XM]?|RTF|TXT|WPS|ODT|MD")) return 3;
        if (extension.matches("PPT[XM]?|DPS|ODP")) return 4;
        return 5;
    }

    static long cutoff(int age, long now) {
        if (age <= 0 || age > 3) return Long.MIN_VALUE;
        return now - TimeUnit.DAYS.toMillis(age == 1 ? 7 : age == 2 ? 30 : 365);
    }

    boolean accept(File file, long modified, long bytes, long cutoff, int type) {
        if (modified < cutoff || bytes < min || bytes > max) return false;
        if (!pathKey.isEmpty() && !normalized(file.getPath()).contains(pathKey)) return false;
        if (type == 0 && allowed.isEmpty()) return true;
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1);
        if (!allowed.isEmpty() && !allowed.contains(ext.toLowerCase(Locale.ROOT))) return false;
        return type == 0 || kind(ext.toUpperCase(Locale.ROOT)) == type;
    }

    String key(int type, long cutoff) {
        return type + "\t" + cutoff + "\t" + pathKey + "\t" + extensions + "\t" + min + "\t" + max;
    }
}
