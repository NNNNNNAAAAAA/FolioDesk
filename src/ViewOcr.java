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
    private static int pixel(String value, int edge) {
        long n = Long.parseLong(value);
        if (n < -100000 || n > 200000) throw new IllegalArgumentException();
        return (int)Math.round(n * edge / 100000.0);
    }

    private static boolean han(int cp) { return Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN; }

    static List<VisualPage.Spot> read(BufferedReader reader, int page, String term, int w, int h) throws IOException {
        return find(decode(reader, w, h), page, term);
    }

    private static VisualPage.Lines decode(BufferedReader reader, int w, int h) throws IOException {
        VisualPage.Lines words = new VisualPage.Lines();
        int last = -1, count = 0, bytes = 0;
        for (String line; (line = reader.readLine()) != null;) {
            if (++count > 5000 || (bytes += line.length()) > 1_000_000) throw new IOException("文字框过多，请选择较小图片");
            String[] data = line.split(" ", 6);
            if (data.length != 6) throw new IOException("OCR 坐标不可用");
            try {
                int row = Integer.parseInt(data[0]);
                int x = pixel(data[1], w), y = pixel(data[2], h);
                int right = pixel(data[3], w), bottom = pixel(data[4], h);
                String word = new String(Base64.getDecoder().decode(data[5]), StandardCharsets.UTF_8).trim();
                if (word.isEmpty()) continue;
                Rectangle box = new Rectangle(x, y, right - x, bottom - y).intersection(new Rectangle(w, h));
                if (box.isEmpty() || row < 0 || row < last) throw new IllegalArgumentException();
                if (last != row) words.separator('\n');
                else if (words.text.length() > 0) {
                    int before = words.text.codePointBefore(words.text.length());
                    int after = word.codePointAt(0);
                    if (!(han(before) && han(after))) words.separator(' ');
                }
                words.word(word, box);
                last = row;
            } catch (IllegalArgumentException ex) { throw new IOException("OCR 坐标不可用"); }
        }
        return words;
    }

    static List<VisualPage.Spot> find(VisualPage.Lines words, int page, String term) {
        VisualPage result = new VisualPage();
        words.locate(result, page, term, "OCR · 第 " + page + " 页");
        for (VisualPage.Spot spot : result.matches) spot.ocr = true;
        return result.matches;
    }

    // The compact path streams a palette BMP. A page needs one byte per pixel
    // in the receiver and only a header and one scanline in the sender.
    static int bitmapLength(int width, int height) throws IOException {
        VisualPage.dimensions(width, height);
        return 1078 + ((width + 3) & ~3) * height;
    }

    static void grayBitmap(BufferedImage image, OutputStream output) throws IOException {
        int w = image.getWidth(), h = image.getHeight(), size = bitmapLength(w, h);
        java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(1078).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        header.putShort((short)0x4d42).putInt(size).putInt(0).putInt(1078);
        header.putInt(40).putInt(w).putInt(h).putShort((short)1).putShort((short)8).putInt(0);
        header.putInt(size - 1078).putInt(3780).putInt(3780).putInt(256).putInt(0);
        for (int c = 0; c < 256; c++) header.putInt(0x010101 * c);
        output.write(header.array());
        int[] rgb = new int[w];
        byte[] line = new byte[(w + 3) & ~3];
        for (int y = h - 1; y >= 0; y--) {
            image.getRGB(0, y, w, 1, rgb, 0, w);
            for (int x = 0; x < w; x++) {
                int c = rgb[x];
                line[x] = (byte)((77 * (c >> 16 & 255) + 150 * (c >> 8 & 255) + 29 * (c & 255) + 128) >> 8);
            }
            output.write(line);
        }
    }

    static VisualPage.Lines scan(PreviewPipe task, BufferedImage image) throws Exception {
        VisualPage.dimensions(image.getWidth(), image.getHeight());
        String exe = System.getenv("SystemRoot") + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe";
        String script = new File(DeskStart.classes(), "DeskOCR.ps1").getCanonicalPath();
        ProcessBuilder command = new ProcessBuilder(exe, "-NoLogo", "-NoProfile", "-NonInteractive",
                "-WindowStyle", "Hidden", "-File", script, "-Language", task.conf.language, "-Boxes");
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
