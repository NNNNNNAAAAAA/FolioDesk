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
        VisualPage result = new VisualPage();
        words.locate(result, page, term, "OCR · 第 " + page + " 页");
        for (VisualPage.Spot spot : result.matches) spot.ocr = true;
        return result.matches;
    }

    static List<VisualPage.Spot> locate(PreviewPipe task, BufferedImage image, int page) throws Exception {
        VisualPage.dimensions(image.getWidth(), image.getHeight());
        String exe = System.getenv("SystemRoot") + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe";
        String script = new File(DeskStart.classes(), "DeskOCR.ps1").getCanonicalPath();
        ProcessBuilder command = new ProcessBuilder(exe, "-NoLogo", "-NoProfile", "-NonInteractive",
                "-WindowStyle", "Hidden", "-File", script, "-Language", task.conf.language, "-Boxes");
        Process process = task.start(command, 26);
        try {
            try (OutputStream pipe = process.getOutputStream();
                 MemoryCacheImageOutputStream memory = new MemoryCacheImageOutputStream(pipe)) {
                if (!ImageIO.write(image, "png", memory)) throw new IOException("图片转换不可用");
            }
            List<VisualPage.Spot> boxes;
            try (BufferedReader out = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                boxes = read(out, page, task.term, image.getWidth(), image.getHeight());
            }
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw new IOException("OCR 读取超时");
            if (process.exitValue() == 21) throw new IOException("OCR 语言包不可用");
            if (process.exitValue() == 23) throw new IOException("当前页文字框过多");
            if (process.exitValue() != 0) throw new IOException("当前页无法识别，请检查 OCR 组件");
            return boxes;
        } finally { task.finish(process); }
    }
}
