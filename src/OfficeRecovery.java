// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;
import javax.swing.text.MutableAttributeSet;
import javax.swing.text.html.*;
import javax.swing.text.html.parser.ParserDelegator;

/** Narrow, read-only fallbacks. A suffix or magic number alone is never success. */
final class OfficeRecovery extends DeskLibrary {
    static final String WORD = "FolioFormat281Word";
    static final String BOOK = "FolioFormat281Workbook";
    static final String WEB = "FolioFormat281Html";

    static boolean sheet(String parser) { return BOOK.equals(parser) || WEB.equals(parser); }

    /**
     * 1.1.27 matches the first registered extension before doing any IO.
     * Reserve only xlsx for the streaming pass; the other OOXML types and
     * the old Excel renderer remain registered. No on-disk runtime changes.
     */
    @SuppressWarnings("unchecked")
    static synchronized void configure() throws Exception {
        for (Object parser : (List<?>)call(cls(M + "parse.ParseService"), "getParsers")) {
            if (!parser.getClass().getName().equals(M + "parse.MSOffice2007Parser$MSExcel2007Parser")) continue;
            java.lang.reflect.Method method = parser.getClass().getSuperclass().getDeclaredMethod("getExtensions");
            method.setAccessible(true);
            List<String> types = (List<String>)method.invoke(parser);
            if (types.equals(Arrays.asList("xlsx", "xlsm", "xltx", "xltm"))) {
                // A fixed-size list in this pinned runtime. A second xlsm has
                // no effect on the extension match. Preserve renderText by name.
                types.set(0, "xlsm");
            }
            if (types.equals(Arrays.asList("xlsm", "xlsm", "xltx", "xltm"))) return;
        }
        throw new IOException("当前运行库不支持 Excel 流式读取");
    }

    static String html(File file, BooleanSupplier cancel) throws IOException {
        if (file.length() < 12 || file.length() > 2 * MB) throw new WorkbookReader.Invalid();
        byte[] bytes = new byte[(int)file.length()];
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS))) {
            in.readFully(bytes);
            if (in.read() != -1) throw new WorkbookReader.Invalid();
        }
        String text;
        try { text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException bad) {
            try { text = Charset.forName("GB18030").newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
            catch (CharacterCodingException unreadable) { throw new WorkbookReader.Invalid(unreadable); }
        }
        String prefix = text.substring(0, Math.min(2048, text.length())).replace("\uFEFF", "").trim().toLowerCase(Locale.ROOT);
        if (text.indexOf('\0') >= 0 || !prefix.matches("(?s)(?:<!doctype\\s+html[^>]*>\\s*)?<(?:html|table|body)(?:\\s|>).*"))
            throw new WorkbookReader.Invalid();
        // Tokenize text only. Never create a URL, a Swing view or a browser.
        StringBuilder visible = new StringBuilder();
        new ParserDelegator().parse(new StringReader(text), new HTMLEditorKit.ParserCallback() {
            int hidden;
            boolean ignored(HTML.Tag t) {
                return t == HTML.Tag.HEAD || t == HTML.Tag.SCRIPT || t == HTML.Tag.STYLE || t == HTML.Tag.TITLE;
            }
            @Override public void handleStartTag(HTML.Tag t, MutableAttributeSet a, int pos) {
                if (ignored(t)) hidden++;
            }
            @Override public void handleEndTag(HTML.Tag t, int pos) {
                if (ignored(t) && hidden > 0) hidden--;
            }
            @Override public void handleText(char[] data, int pos) {
                if (hidden == 0) visible.append(data).append('\n');
            }
        }, true);
        if (cancel != null && cancel.getAsBoolean()) throw new InterruptedIOException();
        String body = visible.toString().trim();
        if (body.isEmpty()) throw new WorkbookReader.Invalid();
        return body;
    }

    // Validate the PNG envelope, chunk lengths, ordering and CRCs without ever
    // allocating a bitmap. A valid PNG has no JPEG EXIF parsing requirement.
    static boolean png(File file, BooleanSupplier cancel) throws IOException {
        long left = file.length();
        if (left < 57 || left > 64 * MB) return false;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)))) {
            if (in.readLong() != 0x89504E470D0A1A0AL) return false;
            left -= 8;
            CRC32 crc = new CRC32();
            byte[] data = new byte[16384];
            boolean pixels = false;
            for (int i = 0; i < 8192 && left >= 12; i++) {
                int n = in.readInt(), kind = in.readInt();
                if (n < 0 || n > left - 12 || (kind == 0x49484452) != (i == 0) || i == 0 && n != 13) return false;
                left -= n + 12L;
                crc.reset();
                for (int shift = 24; shift >= 0; shift -= 8) crc.update(kind >>> shift);
                for (int remaining = n; remaining > 0;) {
                    if (cancel != null && cancel.getAsBoolean()) throw new InterruptedIOException();
                    int step = Math.min(remaining, data.length);
                    in.readFully(data, 0, step);
                    crc.update(data, 0, step);
                    remaining -= step;
                }
                if ((int)crc.getValue() != in.readInt()) return false;
                if (i == 0) {
                    ByteBuffer head = ByteBuffer.wrap(data);
                    if (head.getInt() <= 0 || head.getInt() <= 0 || data[10] != 0 || data[11] != 0) return false;
                }
                if (kind == 0x49444154 && n > 0) pixels = true;
                if (kind == 0x49454E44) return pixels && n == 0 && left == 0 && in.read() == -1;
            }
        }
        return false;
    }

    static String word(File file, BooleanSupplier cancel) throws IOException {
        if (file.length() > FormatDocuments.MAX_SOURCE || !canRead(file)) throw new IOException("文档不可用");
        try (FormatBinary binary = new FormatBinary()) {
            String text = FormatSupport.read(file, binary, cfg, cancel, null);
            if (text.isEmpty()) throw new IOException("未读取到 Word 正文");
            return text;
        }
    }

    static Object fallback(File file, boolean legacy) throws Exception {
        String suffix = FormatSupport.extension(file.getName());
        String parser = "FilenameParser", text = "";
        try {
            switch (suffix) {
            case "jpg": case "jpeg":
                if (!png(file, () -> stop)) return null;
                break;
            case "docx":
                text = word(file, () -> stop);
                parser = WORD;
                break;
            case "xlsx":
                if (!legacy) return null;
                // Convert a pre-2.8.1 parse error into the same placeholder as
                // a new file. FormatSupport will stream it in the same pass.
                break;
            default: return null;
            }
        } catch (IOException | IllegalArgumentException bad) {
            check();
            return null;
        }
        Object result = cls(M + "parse.ParseResult").getConstructor(CharSequence.class).newInstance(text);
        return call(result, "setParserName", parser);
    }

    static String incomplete(File file) {
        try {
            if (file.length() > 256 || !canRead(file)) return "";
            byte[] tiny = new byte[(int)Math.min(256, file.length())];
            try (DataInputStream in = new DataInputStream(Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS))) {
                in.readFully(tiny);
                if (in.read() != -1) return "";
            }
            if (tiny.length == 0) return "文件为空，请从原始来源或备份恢复后重试";
            String suffix = FormatSupport.extension(file.getName());
            if ("jpg".equals(suffix) || "jpeg".equals(suffix)) {
                if (tiny.length < 4) return "图片内容不完整（仅 " + tiny.length + " 字节），请重新复制或下载原图";
            } else if ("pdf".equals(suffix)) {
                String s = new String(tiny, StandardCharsets.ISO_8859_1);
                if (s.startsWith("%PDF-") && !s.contains("%%EOF") && !s.contains("/Root"))
                    return "PDF 内容不完整（仅 " + tiny.length + " 字节，缺少文档根和结束标记），请恢复原件";
            }
        } catch (IOException | RuntimeException ignored) {}
        return "";
    }
}
