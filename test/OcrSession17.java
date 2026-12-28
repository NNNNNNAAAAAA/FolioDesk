// SPDX-License-Identifier: EPL-1.0

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Decision and pipe checks, independent of installed language packs and display hardware. */
public final class OcrSession17 {
    static final String ZH = OcrLanguages.ZH, EN = OcrLanguages.EN, DE = OcrLanguages.DE;
    static final String AUTO = OcrLanguages.AUTO, MIX = OcrLanguages.MIXED;

    private static void expect(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class Replay extends Process {
        final ByteArrayOutputStream commands = new ByteArrayOutputStream();
        final InputStream response;
        int code;
        Replay(String data) {
            response = new ByteArrayInputStream(data.getBytes(StandardCharsets.US_ASCII));
        }
        public OutputStream getOutputStream() { return commands; }
        public InputStream getInputStream() { return response; }
        public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        public void destroy() {}
        public int waitFor() { return code; }
        public int exitValue() { return code; }
    }

    private static String row(int y, int x, String text) {
        return y + " " + x + " " + (y * 10000) + " " + (x + 15000) + " " + (y * 10000 + 1000)
                + " " + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)) + "\r\n";
    }

    private static OcrSession.Result check(String mode, String languages, String body, String... sequence) throws Exception {
        Replay replay = new Replay("LANG " + languages + "\r\n" + body);
        OcrSession.Result result = new OcrSession(replay, () -> {}).recognize(mode);
        String expected = String.join("\n", sequence) + "\n";
        expect(expected.equals(replay.commands.toString("US-ASCII")), "unexpected pass sequence " + replay.commands);
        expect(result.used.equals(Arrays.asList(sequence)), "language order");
        return result;
    }

    private static void reject(String wire, int code) throws Exception {
        Replay replay = new Replay(wire);
        replay.code = code;
        try {
            new OcrSession(replay, () -> {}).recognize(AUTO);
            throw new AssertionError("invalid result was accepted");
        } catch (IOException expected) {
            expect(!expected.getMessage().contains("PRIVATE"), "never echo child output");
        }
    }

    private static void serial() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<Boolean> first = worker.submit(() -> OcrWorker.serial(() -> {}, () -> {
            started.countDown();
            return release.await(5, TimeUnit.SECONDS);
        }));
        try {
            expect(started.await(5, TimeUnit.SECONDS), "first page never acquired a slot");
            try {
                OcrWorker.serial(() -> { throw new InterruptedIOException("cancel while waiting"); },
                        () -> { throw new AssertionError("parallel recognition"); });
                throw new AssertionError("waiting job did not stop");
            } catch (InterruptedIOException expected) {}
            try {
                OcrWorker.serial(() -> {
                    if (release.getCount() != 0) throw new CancellationException();
                }, () -> { throw new AssertionError("busy worker entered"); });
                throw new AssertionError("missed cancellation");
            } catch (CancellationException expected) {}
        } finally {
            release.countDown();
            worker.shutdown();
        }
        expect(first.get(5, TimeUnit.SECONDS), "waiting cancelled the active job");
        try {
            OcrWorker.serial(() -> {}, () -> { throw new IOException("test"); });
            throw new AssertionError("lost OCR error");
        } catch (IOException expected) {}
        long start = System.nanoTime();
        expect(OcrWorker.serial(() -> {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(2)) throw new IOException("permit leak");
        }, () -> true), "failed to retry");
    }

    public static void main(String[] args) throws Exception {
        serial();
        String all = String.join(",", OcrLanguages.TAGS);
        String zh = row(0, 0, "采购合同");
        String de = row(1, 0, "Prüfbericht") + row(1, 19000, "Größe");
        String en = row(2, 0, "Purchase") + row(2, 19000, "Order");
        String end = "END\r\n";
        expect(!OcrSession.multi("mix-de-zh") && !OcrSession.multi("en-US"), "strict mode key");
        expect(check(AUTO, all, zh + end, ZH).detected.equals("zh"), "pure Chinese");
        expect(check(AUTO, all, zh + de + end + de + end, ZH, DE).detected.equals("zh-de"), "German");
        expect(check(AUTO, all, en + end + en + end, ZH, EN).detected.equals("en"), "English");
        expect(check(AUTO, all, zh + de + en + end + de + end + en + end, ZH, DE, EN).detected
                .equals("zh-en-de"), "three-language page");
        check(AUTO, all, row(0, 0, "AX") + row(0, 19000, "902") + end + row(0, 0, "AX-902") + end, ZH, EN);
        check(AUTO, all, zh + row(1, 0, "125.50") + end + row(1, 0, "125.50") + end, ZH, EN);
        check(AUTO, all, end + end + end, ZH, EN, DE);
        OcrSession.Report report = new OcrSession.Report();
        report.add(check(AUTO, ZH, zh + en + end, ZH));
        String note = report.status("文字");
        expect(note.contains("中文") && note.contains("英语") && note.contains("缺少") && note.contains("德语"), note);
        check(AUTO, DE, de + end, DE);
        check(AUTO, EN + "," + DE, de + end + de + end, EN, DE);
        check(MIX, all, zh + end + en + end + de + end, ZH, EN, DE);
        check(MIX, EN + "," + DE, en + end + de + end, EN, DE);
        check("mix-zh-de", all, zh + end + de + end, ZH, DE);
        check("mix-zh-en", DE + "," + EN, en + end, EN);
        check("mix-en-de", all, en + end + de + end, EN, DE);
        try {
            OcrSession.eligible("mix-en-de", Collections.singletonList(ZH));
            throw new AssertionError("selected languages missing");
        } catch (IOException expected) {}
        String head = "LANG " + ZH + "\r\n";
        reject("LANG \r\n", 0);
        reject("LANG PRIVATE\r\n", 0);
        reject(head + zh, 0);
        reject(head + zh + end, 22);
        reject(head + "PRIVATE\r\n", 0);
        reject(head + "0 0 0 9 2 ???\r\n" + end, 0);
        reject(head + row(0, 0, "a\fb") + end, 0);
        reject(head + row(0, 0, "a\nb") + end, 0);
        reject(head + row(1, 0, "X") + row(0, 0, "Y") + end, 0);
        reject(head + row(0, 130000, "X") + end, 0);
        StringBuilder many = new StringBuilder(head);
        for (int i = 0; i <= 5000; i++) many.append(row(0, 0, "x"));
        reject(many.append(end).toString(), 0);
        Replay cancelled = new Replay(head + zh + end);
        try {
            new OcrSession(cancelled, () -> { throw new InterruptedIOException("cancelled"); }).recognize(AUTO);
            throw new AssertionError("cancelled");
        } catch (InterruptedIOException expected) {
            expect(cancelled.commands.size() == 0, "no command after cancellation");
        }
        System.out.println("PASS: language routing, missing packs, bounded sessions, invalid frames and cancellation");
    }
}
