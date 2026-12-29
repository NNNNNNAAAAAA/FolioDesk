// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** One raster per child. Only a short language tag crosses the pipe for each additional pass. */
final class OcrSession {
    private static final String ZH = OcrLanguages.ZH, EN = OcrLanguages.EN, DE = OcrLanguages.DE;
    private static final int PASS_LIMIT = 5000, WIRE_LIMIT = 3_000_256;
    private static final String MISSING = "没有可用的识别语言，请在文字识别中检测语言包";
    private final Process child;
    private final InputStream input;
    private final Check check;
    private final byte[] buffer = new byte[16384];
    private int at, end, bytes;

    interface Check { void run() throws IOException; }

    OcrSession(Process child, Check check) {
        this.child = child;
        this.input = child.getInputStream();
        this.check = check;
    }

    static boolean multi(String mode) {
        return OcrLanguages.normalize(mode).equals(mode) && !OcrLanguages.TAGS.contains(mode);
    }

    static ProcessBuilder command(String... args) throws IOException {
        String exe = System.getenv("SystemRoot") + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe";
        String script;
        try { script = new File(DeskStart.classes(), "DeskOCR.ps1").getCanonicalPath(); }
        catch (Exception ex) { throw new IOException("找不到文字识别脚本", ex); }
        ProcessBuilder pb = new ProcessBuilder(exe, "-NoLogo", "-NoProfile", "-NonInteractive",
                "-WindowStyle", "Hidden", "-File", script);
        pb.command().addAll(Arrays.asList(args));
        return pb.redirectErrorStream(true);
    }

    static List<String> installed() throws IOException {
        Process p = command("-ListLanguages").start();
        try {
            p.getOutputStream().close();
            long start = System.nanoTime();
            List<String> result = new OcrSession(p, () -> {
                if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(12))
                    throw new IOException("检测语言包超时");
            }).languages();
            requireSuccess(p);
            return result;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消检测");
        } finally {
            if (p.isAlive()) p.destroyForcibly();
            for (Closeable stream : new Closeable[]{p.getOutputStream(), p.getInputStream(), p.getErrorStream()})
                try { stream.close(); } catch (IOException ignored) {}
        }
    }

    private static IOException failure(int status) {
        if (status == 21) return new IOException(MISSING);
        if (status == 22) return new IOException("图片像素尺寸超过 OCR 保护值");
        if (status == 23) return new IOException("当前页文字框过多，请选择较小图片");
        return new IOException("识别失败，请检查 Windows OCR 组件");
    }

    private static void requireSuccess(Process p) throws IOException, InterruptedException {
        if (!p.waitFor(3, TimeUnit.SECONDS)) throw new IOException("OCR 读取超时");
        if (p.exitValue() != 0) throw failure(p.exitValue());
    }

    // Poll in bounded chunks so a cancelled index job can terminate a hung OCR call.
    private String line() throws IOException, InterruptedException {
        return line(100000);
    }

    // The child waits for this decision before emitting anything else. The
    // sample and command are shared by all requested languages on this page.
    OcrQuality prepare() throws IOException, InterruptedException {
        String header = line(200000);
        if (!header.startsWith("GRAY ") && !header.equals("NONE")) throw failure(-1);
        OcrQuality quality = OcrQuality.probe(header);
        check.run();
        OutputStream commands = child.getOutputStream();
        commands.write((quality.command() + "\n").getBytes(StandardCharsets.US_ASCII));
        commands.flush();
        if (quality != OcrQuality.KEEP) {
            // Confirm actual application, including an optional GDI+ fallback.
            // Keep the text-only reader from losing bytes to this line buffer.
            String result = line();
            if (result.equals("ORIGINAL")) quality = OcrQuality.KEEP;
            else if (!result.equals("ADJUSTED")) throw failure(-1);
            check.run();
            commands.write("READ\n".getBytes(StandardCharsets.US_ASCII));
            commands.flush();
        }
        bytes = 0;
        return quality;
    }

    private String line(int limit) throws IOException, InterruptedException {
        ByteArrayOutputStream data = new ByteArrayOutputStream(96);
        while (true) {
            if (at == end) {
                check.run();
                while (input.available() == 0 && child.isAlive()) {
                    if (!child.waitFor(25, TimeUnit.MILLISECONDS)) check.run();
                }
                at = 0;
                end = input.read(buffer);
                if (end < 0) throw failure(child.isAlive() ? -1 : child.exitValue());
                if ((bytes += end) > WIRE_LIMIT) throw new IOException("OCR 输出超过保护值");
            }
            int from = at;
            while (at < end && buffer[at] != '\n') at++;
            data.write(buffer, from, at - from);
            if (data.size() > limit) throw new IOException("OCR 输出行过长");
            if (at < end) {
                at++;
                String line = data.toString("US-ASCII");
                return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            }
        }
    }

    private List<String> languages() throws IOException, InterruptedException {
        String header = line();
        if (!header.startsWith("LANG ")) throw failure(-1);
        List<String> result = new ArrayList<>(3);
        if (header.length() > 5) for (String id : header.substring(5).split(",", -1)) {
            if (!OcrLanguages.TAGS.contains(id) || result.contains(id)) throw failure(-1);
            result.add(id);
        }
        return result;
    }

    static List<String> eligible(String mode, List<String> available) throws IOException {
        if (!multi(mode)) throw new IOException("OCR 语言设置无效");
        List<String> tags = new ArrayList<>(3);
        for (String tag : OcrLanguages.tags(mode)) if (available.contains(tag)) tags.add(tag);
        if (tags.isEmpty()) throw new IOException(MISSING);
        return tags;
    }

    // A Chinese first pass can recover both scripts. Never classify serial numbers
    // as a language. A Latin pass also recovers hyphens, decimal points and dates.
    static String next(String mode, List<String> allowed, Map<String, List<OcrFusion.Word>> passes) {
        if (passes.size() >= allowed.size()) return null;
        boolean auto = OcrLanguages.AUTO.equals(mode);
        if (!auto || passes.isEmpty()) {
            for (String tag : allowed) if (!passes.containsKey(tag)) return tag;
            return null;
        }
        List<OcrFusion.Word> first = passes.values().iterator().next();
        String kind = OcrFusion.detect(first);
        if (passes.size() == 1 && passes.containsKey(ZH)) {
            boolean latin = false, number = false, han = false;
            for (OcrFusion.Word word : first) {
                for (int i = 0; i < word.text.length(); ) {
                    int cp = word.text.codePointAt(i);
                    i += Character.charCount(cp);
                    Character.UnicodeScript script = Character.UnicodeScript.of(cp);
                    latin |= script == Character.UnicodeScript.LATIN;
                    han |= script == Character.UnicodeScript.HAN;
                    number |= Character.isDigit(cp);
                }
            }
            if (han && !latin && !number) return null;
            String preferred = kind.contains("de") ? DE : EN;
            if (allowed.contains(preferred)) return preferred;
            if (allowed.contains(DE)) return DE;
        }
        // If Chinese OCR damaged an umlaut, only the Latin pass may reveal it.
        // Do one more read for evidence of the other language or an empty result.
        for (String tag : Arrays.asList(EN, DE)) {
            if (!allowed.contains(tag) || passes.containsKey(tag)) continue;
            String code = tag.substring(0, 2);
            boolean empty = true;
            for (Map.Entry<String, List<OcrFusion.Word>> entry : passes.entrySet()) {
                if (ZH.equals(entry.getKey())) continue;
                if (!entry.getValue().isEmpty()) empty = false;
                if (OcrFusion.detect(entry.getValue()).contains(code)) return tag;
            }
            if (empty || kind.contains(code)) return tag;
        }
        return null;
    }

    private List<OcrFusion.Word> readPass(String language) throws IOException, InterruptedException {
        check.run();
        OutputStream commands = child.getOutputStream();
        commands.write((language + "\n").getBytes(StandardCharsets.US_ASCII));
        commands.flush();
        List<OcrFusion.Word> words = new ArrayList<>();
        int count = 0, chars = 0, previous = -1;
        while (true) {
            String data = line();
            if (data.equals("END")) return words;
            if (++count > PASS_LIMIT || (chars += data.length()) > 1_000_000) throw failure(23);
            OcrFusion.Word word = ViewOcr.parse(data, previous);
            if (word != null) {
                words.add(word);
                previous = word.row;
            }
        }
    }

    static final class Result {
        final List<OcrFusion.Word> words;
        final String detected;
        final List<String> used, missing;
        Result(List<OcrFusion.Word> words, Set<String> used, String mode, List<String> allowed) {
            this.words = words;
            this.detected = OcrFusion.detect(words);
            this.used = new ArrayList<>(used);
            this.missing = new ArrayList<>(OcrLanguages.tags(mode));
            this.missing.removeAll(allowed);
        }
        String label() {
            if ("unknown".equals(detected)) return "语言未确定";
            return detected.replace("zh", "中文").replace("en", "英语").replace("de", "德语").replace("-", " + ");
        }
    }

    /** A manual job retains just the language names, never the pages or words. */
    static final class Report {
        private final Set<String> found = new LinkedHashSet<>(), missing = new LinkedHashSet<>();
        private boolean multi, corrected, enhanced;
        void prepared(OcrQuality quality) {
            corrected |= quality.tenths != 0;
            enhanced |= quality.black != 0;
        }
        void add(Result page) {
            multi = true;
            if (!page.detected.equals("unknown")) Collections.addAll(found, page.detected.split("-"));
            for (String id : page.missing) missing.add(OcrLanguages.label(id));
        }
        String status(String text) {
            String note = text.isEmpty() ? "未识别到文字" : "OCR 已完成";
            String quality = (corrected ? " · 已纠偏" : "") + (enhanced ? " · 已增强对比度" : "");
            if (!multi) return (text.isEmpty() ? note : note + "，可用连续词组检索") + quality;
            if (!text.isEmpty()) {
                List<String> labels = new ArrayList<>();
                if (found.contains("zh")) labels.add("中文");
                if (found.contains("en")) labels.add("英语");
                if (found.contains("de")) labels.add("德语");
                note += labels.isEmpty() ? " · 语言未确定" : " · 检测到" + String.join("、", labels);
            }
            if (!missing.isEmpty()) note += " · 缺少" + String.join("、", missing) + "语言包";
            return note + quality;
        }
    }

    Result recognize(String mode) throws IOException, InterruptedException {
        List<String> allowed = eligible(mode, languages());
        Map<String, List<OcrFusion.Word>> passes = new LinkedHashMap<>();
        String tag;
        while ((tag = next(mode, allowed, passes)) != null) {
            passes.put(tag, readPass(tag));
        }
        child.getOutputStream().close();
        requireSuccess(child);
        check.run();
        try {
            List<OcrFusion.Word> merged = passes.size() == 1 ? passes.values().iterator().next() : OcrFusion.merge(passes);
            if (merged.size() > PASS_LIMIT) throw failure(23);
            return new Result(merged, passes.keySet(), mode, allowed);
        } catch (IllegalArgumentException crowded) { throw failure(23); }
    }
}
