// SPDX-License-Identifier: EPL-1.0

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** Preview OCR operates on the displayed raster only. No path, cache writes or temporary images. */
final class ViewOcr {
    private static int percent(String value) {
        int n = Integer.parseInt(value);
        if (n < -100000 || n > 200000) throw new IllegalArgumentException();
        return Math.max(0, Math.min(n, 100000));
    }

    private static int pixel(int value, int edge) {
        return (int)Math.round(value * (double)edge / 100000.0);
    }

    private static boolean han(int cp) { return Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN; }

    static OcrFusion.Word parse(String line, int last) throws IOException {
        String[] data = line.split(" ", 6);
        if (data.length != 6) throw new IOException("OCR 坐标不可用");
        try {
            int row = Integer.parseInt(data[0]);
            int x = percent(data[1]), y = percent(data[2]), right = percent(data[3]), bottom = percent(data[4]);
            String word = new String(Base64.getDecoder().decode(data[5]), StandardCharsets.UTF_8).trim();
            if (word.isEmpty()) return null;
            if (x >= right || y >= bottom || row < 0 || row < last || row > 5000
                    || word.indexOf('\f') >= 0 || word.indexOf('\n') >= 0 || word.indexOf('\r') >= 0)
                throw new IllegalArgumentException();
            return new OcrFusion.Word(row, x, y, right, bottom, word);
        } catch (IllegalArgumentException ex) { throw new IOException("OCR 坐标不可用"); }
    }

    static List<VisualPage.Spot> read(BufferedReader reader, int page, String term, int w, int h) throws IOException {
        return find(decode(reader, w, h), page, term);
    }

    private static VisualPage.Lines decode(BufferedReader reader, int w, int h) throws IOException {
        VisualPage.Lines words = new VisualPage.Lines();
        int last = -1, count = 0, bytes = 0;
        for (String line; (line = reader.readLine()) != null;) {
            if (++count > 5000 || (bytes += line.length()) > 1_000_000) throw new IOException("文字框过多，请选择较小图片");
            OcrFusion.Word word = parse(line, last);
            if (word != null) {
                append(words, word, last, w, h);
                last = word.row;
            }
        }
        return words;
    }

    // Width zero builds only the searchable string, without allocating glyphs or rectangles.
    static VisualPage.Lines layout(OcrSession.Result result, int w, int h) throws IOException {
        VisualPage.Lines words = new VisualPage.Lines();
        words.ocrLanguage = result.label();
        int last = -1;
        for (OcrFusion.Word word : result.words) {
            append(words, word, last, w, h);
            last = word.row;
        }
        return words;
    }

    private static void append(VisualPage.Lines words, OcrFusion.Word word, int last, int w, int h) throws IOException {
        Rectangle box = null;
        if (w > 0) {
            int x = pixel(word.left, w), y = pixel(word.top, h);
            box = new Rectangle(x, y, pixel(word.right, w) - x, pixel(word.bottom, h) - y);
            if (box.isEmpty()) throw new IOException("OCR 坐标不可用");
        }
        if (last != word.row) words.separator('\n');
        else if (words.text.length() > 0) {
            int before = words.text.codePointBefore(words.text.length());
            if (!(han(before) && han(word.text.codePointAt(0)))) words.separator(' ');
        }
        words.word(word.text, box);
    }

    static List<VisualPage.Spot> find(VisualPage.Lines words, int page, String term) {
        VisualPage result = new VisualPage();
        words.locate(result, page, term, "OCR · 第 " + page + " 页"
                + (words.ocrLanguage.isEmpty() ? "" : " · " + words.ocrLanguage));
        for (VisualPage.Spot spot : result.matches) spot.ocr = true;
        return result.matches;
    }

    // The session needs the exact image length so the same pipe can subsequently
    // carry language requests. Stream one aligned scanline at a time, never a temp PNG.
    static int bitmapLength(int width, int height) throws IOException {
        return bitmapLength(width, height, true);
    }

    private static int bitmapLength(int width, int height, boolean gray) throws IOException {
        VisualPage.dimensions(width, height);
        return (gray ? 1078 : 54) + (((gray ? width : width * 3) + 3) & ~3) * height;
    }

    static void grayBitmap(BufferedImage image, OutputStream output) throws IOException {
        bitmap(image, output, true);
    }

    private static void bitmap(BufferedImage image, OutputStream output, boolean gray) throws IOException {
        int w = image.getWidth(), h = image.getHeight(), size = bitmapLength(w, h, gray);
        int start = gray ? 1078 : 54, palette = gray ? 256 : 0;
        java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(start).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        header.putShort((short)0x4d42).putInt(size).putInt(0).putInt(start);
        header.putInt(40).putInt(w).putInt(h).putShort((short)1).putShort((short)(gray ? 8 : 24)).putInt(0);
        header.putInt(size - start).putInt(3780).putInt(3780).putInt(palette).putInt(0);
        for (int c = 0; c < palette; c++) header.putInt(0x010101 * c);
        output.write(header.array());
        int[] rgb = new int[w];
        byte[] line = new byte[(size - start) / h];
        for (int y = h - 1; y >= 0; y--) {
            image.getRGB(0, y, w, 1, rgb, 0, w);
            for (int x = 0; x < w; x++) {
                int c = rgb[x];
                if (gray) line[x] = (byte)((77 * (c >> 16 & 255) + 150 * (c >> 8 & 255) + 29 * (c & 255) + 128) >> 8);
                else {
                    line[x * 3] = (byte)c;
                    line[x * 3 + 1] = (byte)(c >> 8);
                    line[x * 3 + 2] = (byte)(c >> 16);
                }
            }
            output.write(line);
        }
    }

    private static VisualPage.Lines multilingual(PreviewPipe task, BufferedImage image) throws Exception {
        boolean gray = PreviewPipe.compact();
        int width = image.getWidth(), height = image.getHeight();
        ProcessBuilder command = OcrSession.command("-Session", "-Boxes", "-InputBytes",
                Integer.toString(bitmapLength(width, height, gray)));
        Process process = task.start(command, 26);
        try {
            BufferedOutputStream pipe = new BufferedOutputStream(process.getOutputStream(), 32768);
            bitmap(image, pipe, gray);
            pipe.flush();
            OcrSession session = new OcrSession(process, task::checkOcr);
            return layout(session.recognize(task.conf.language), width, height);
        } finally { task.finish(process); }
    }

    static VisualPage.Lines scan(PreviewPipe task, BufferedImage image) throws Exception {
        VisualPage.dimensions(image.getWidth(), image.getHeight());
        return OcrWorker.serial(task::checkOcr, () -> scanNow(task, image));
    }

    private static VisualPage.Lines scanNow(PreviewPipe task, BufferedImage image) throws Exception {
        if (OcrSession.multi(task.conf.language)) return multilingual(task, image);
        ProcessBuilder command = OcrSession.command("-Language", task.conf.language, "-Boxes");
        boolean compact = PreviewPipe.compact();
        if (compact) {
            command.command().add("-InputBytes");
            command.command().add(Integer.toString(bitmapLength(image.getWidth(), image.getHeight())));
        }
        Process process = task.start(command, 26);
        try {
            try (OutputStream pipe = new BufferedOutputStream(process.getOutputStream(), 32768)) {
                if (compact) grayBitmap(image, pipe);
                else try (MemoryCacheImageOutputStream memory = new MemoryCacheImageOutputStream(pipe)) {
                    if (!ImageIO.write(image, "png", memory)) throw new IOException("图片转换不可用");
                }
            }
            VisualPage.Lines words;
            try (BufferedReader out = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                words = decode(out, image.getWidth(), image.getHeight());
            }
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw new IOException("OCR 读取超时");
            if (process.exitValue() == 21) throw new IOException("OCR 语言包不可用");
            if (process.exitValue() == 23) throw new IOException("当前页文字框过多");
            if (process.exitValue() != 0) throw new IOException("当前页无法识别，请检查 OCR 组件");
            return words;
        } finally { task.finish(process); }
    }
}
