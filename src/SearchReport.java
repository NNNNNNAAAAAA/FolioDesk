// SPDX-License-Identifier: EPL-1.0

import java.io.File;
import java.util.*;

/** One bounded, memory-only report per search. Carries counts across continuations. */
final class SearchReport {
    static final int LIMIT = 200;
    static final String UNAVAILABLE = "文件不可读取或路径已变化";
    static final String CHANGED = "文件已更改，请更新索引";
    static final String TOO_LARGE = "文件超过 16 MiB";
    static final String EXCEL = "超过表格预览大小上限";
    static final String FORMAT = "格式暂不支持正文核验";
    static final String ARCHIVE = "压缩文档超出安全解包限制";
    static final String PARSE = "无法提取正文，文件可能损坏或受保护";
    private final Map<String, Integer> counts = new LinkedHashMap<>();
    private final List<String> examples = new ArrayList<>();
    private int total;

    void add(File file, String reason) {
        total++;
        counts.merge(reason, 1, Integer::sum);
        if (examples.size() < LIMIT) examples.add(reason + "\n    " + file.getPath());
    }

    void include(SearchReport other) {
        if (other == null) return;
        total += other.total;
        other.counts.forEach((key, value) -> counts.merge(key, value, Integer::sum));
        for (String line : other.examples) {
            if (examples.size() >= LIMIT) break;
            examples.add(line);
        }
    }

    int total() { return total; }

    long retainedBytes() {
        long bytes = 256 + 112L * counts.size();
        for (String line : examples) bytes += 64 + 2L * line.length();
        return bytes;
    }

    String details() {
        if (total == 0) return "本次查询未记录跳过项。";
        StringBuilder text = new StringBuilder("累计跳过 ").append(total)
            .append(" 次。同一个文件可能在不同步骤出现。\n");
        counts.forEach((reason, count) -> text.append("\n").append(reason).append("    ").append(count));
        text.append("\n\n").append(total > LIMIT ? "部分明细（前 " + LIMIT + " 项）" : "明细");
        for (String example : examples) text.append("\n\n").append(example);
        return text.toString();
    }
}
