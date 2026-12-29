// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.util.*;

/** A bounded, immutable-after-delivery preview prepared outside the Swing event thread. */
final class PreviewText extends DeskLibrary {
    String text;
    String source;
    final List<int[]> ranges = new ArrayList<>();
    private static final int CHARS = 16000, MARKS = 250;

    private PreviewText(String source, String text) {
        this.source = source;
        this.text = text;
    }

    static PreviewText read(DeskUI.Hit h, String term, int mode) {
        File f = new File(h.path);
        try {
            if (!canRead(f)) return new PreviewText("位置已变更", "当前文件不可用，请更新索引。");
            String cached = cfg.ocr ? cache.get(id(f)) : null;
            boolean hasOcr = cached != null && !cached.trim().isEmpty();
            if (h.time > 0 && h.time != f.lastModified())
                return new PreviewText("文件已修改", "索引里的版本与原文件不同，请更新索引后重试。");
            if (h.markup != null && (!h.ocrMatch || hasOcr)) {
                PreviewText prepared = new PreviewText(h.source, h.markup.text.replace('\r', ' ').replace('\f', '\n'));
                prepared.ranges.addAll(h.markup.ranges);
                return prepared;
            }
            if (hasOcr && (h.ocrMatch || h.ocrPreview || h.preview == null && (h.doc == null || h.kind == 5)))
                return recognized(f, term);
            if (h.preview != null) return excerpt(h.source, h.preview, term, null);
            if (h.doc != null && ("xlsx".equalsIgnoreCase(h.ext) || "docx".equalsIgnoreCase(h.ext))) {
                String parser = (String)call(h.doc, "getParserName");
                String literal = mode == Config.ADVANCED ? "" : term;
                if (OfficeRecovery.WORD.equals(parser)) {
                    String text = OfficeRecovery.word(f, () -> Thread.currentThread().isInterrupted());
                    return excerpt("Word 正文", text, literal, null);
                }
                if (OfficeRecovery.sheet(parser)) {
                    FragmentSearch.Needle needle = literal.isEmpty() ? null : PreviewMatch.needle(literal);
                    String text = WorkbookReader.window(f, () -> Thread.currentThread().isInterrupted(),
                            needle == null ? null : part -> needle.find(part, 0) != null, false);
                    if (h.time > 0 && h.time != f.lastModified() || !canRead(f))
                        return new PreviewText("文件已修改", "请更新索引后重试。");
                    return excerpt(OfficeRecovery.WEB.equals(parser) ? "网页正文（扩展名为 xlsx）" : "表格正文",
                            text, literal, null);
                }
            }
            if (FormatSupport.supported(f)) {
                String text = IndexTextCache.extractFormat(f, h.doc);
                if (text != null && !text.trim().isEmpty())
                    return excerpt(h.ext + " 正文", text, mode == Config.ADVANCED ? "" : term, null, FormatSupport.isArchive(h.ext));
            }
            if (h.doc == null || h.kind == 5)
                return excerpt("文件名", h.name + "\n\n此格式仅显示名称和位置。", term, null);
            long limit = h.kind == 2 ? cfg.preview * 1024L : 51200L;
            if (h.kb > limit || f.length() > limit * 1024L)
                return new PreviewText("正文预览", "超过预览上限。可直接打开文件。");
            Object hs = call(h.doc, "getHighlightedText");
            String body = (String)call(hs, "getString");
            if (body != null && !body.trim().isEmpty()) {
                List<?> engineRanges = (List<?>)call(hs, "getRanges");
                return excerpt("正文预览", body, mode == Config.ADVANCED ? "" : term, engineRanges);
            }
            if (hasOcr) return recognized(f, term);
            return new PreviewText("正文预览", "没有可预览的正文。扫描件可试用下方 OCR 识别。");
        } catch (Exception | LinkageError | OutOfMemoryError e) {
            return new PreviewText("正文预览", "无法读取正文，文件可能受保护、已移动或格式不受支持。");
        }
    }

    private static PreviewText recognized(File file, String term) {
        OcrView view = DeskLibrary.ocrView(file, term);
        return excerpt(view.page > 0 ? "OCR 第 " + view.page + " 页" : "OCR 文字", view.text, term, null);
    }

    /** A clipped passage still needs the containing entry. Keep absolute hit positions unchanged. */
    static String includeMember(String body, int hit, String excerpt, List<int[]> highlights) {
        if (highlights.isEmpty()) return excerpt;
        String heading = FormatSupport.memberHeading(body, hit);
        if (heading.isEmpty()) return excerpt;
        int at = excerpt.indexOf(heading);
        if (at >= 0 && at <= highlights.get(0)[0]) return excerpt;
        String prefix = heading + "\n";
        for (int[] range : highlights) {
            range[0] += prefix.length();
            range[1] += prefix.length();
        }
        return prefix + excerpt;
    }

    static PreviewText excerpt(String source, String original, String term, List<?> engine) {
        return excerpt(source, original, term, engine, false);
    }

    private static PreviewText excerpt(String source, String original, String term, List<?> engine, boolean archive) {
        List<int[]> marks = new ArrayList<>();
        int off = 0;
        FragmentSearch.Needle needle = term.isEmpty() ? null : PreviewMatch.needle(term);
        while (!term.isEmpty() && marks.size() < MARKS) {
            int[] range = needle.find(original, off);
            if (range == null || range[1] <= off) break;
            if (!marks.isEmpty() && range[0] - marks.get(0)[0] >= CHARS) break;
            marks.add(range);
            off = range[1];
        }
        if (marks.isEmpty() && engine != null) {
            for (Object r : engine) {
                try {
                    int start = r.getClass().getField("start").getInt(r);
                    int length = r.getClass().getField("length").getInt(r);
                    if (start >= 0 && length > 0 && start <= original.length() - length)
                        marks.add(new int[]{start, start + length});
                } catch (ReflectiveOperationException ignored) { break; }
                if (marks.size() == MARKS) break;
            }
        }
        int left = marks.isEmpty() ? 0 : Math.max(0, marks.get(0)[0] - 380);
        int right = Math.min(original.length(), left + CHARS);
        if (left > 0 && Character.isLowSurrogate(original.charAt(left))) --left;
        if (right < original.length() && Character.isLowSurrogate(original.charAt(right))) --right;
        String slice = original.substring(left, right).replace('\r', ' ').replace('\f', '\n');
        PreviewText p = new PreviewText(source, (left > 0 ? "…" : "") + slice + (right < original.length() ? "…" : ""));
        int shift = (left > 0 ? 1 : 0) - left;
        for (int[] range : marks)
            if (range[0] >= left && range[1] <= right)
                p.ranges.add(new int[]{range[0] + shift, range[1] + shift});
        if (archive && !marks.isEmpty()) p.text = includeMember(original, marks.get(0)[0], p.text, p.ranges);
        return p;
    }
}
