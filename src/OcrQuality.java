// SPDX-License-Identifier: EPL-1.0
import java.util.Arrays;
import java.util.Base64;

/** Conservative contrast and skew decisions on a single downsampled luminance
 * plane. The original, EXIF-oriented raster stays inside the Windows worker. */
final class OcrQuality {
    static final int SIDE = 384;
    static final OcrQuality KEEP = new OcrQuality(0, 0, 255);
    final int tenths, black, white;

    private OcrQuality(int angle, int black, int white) {
        this.tenths = angle;
        this.black = black;
        this.white = white;
    }

    static OcrQuality probe(String data) {
        String[] parts = data.split(" ", 4);
        if (parts.length != 4 || !"GRAY".equals(parts[0])) return KEEP;
        try {
            int width = Integer.parseInt(parts[1]), height = Integer.parseInt(parts[2]);
            if (width < 32 || height < 16 || width > SIDE || height > SIDE) return KEEP;
            return measure(Base64.getDecoder().decode(parts[3]), width, height);
        } catch (IllegalArgumentException invalid) { return KEEP; }
    }

    String command() {
        return this == KEEP ? "KEEP" : "FIX " + tenths + " " + black + " " + white;
    }

    private static int quantile(int[] histogram, int n) {
        int i = 0;
        while (i < 255 && (n -= histogram[i]) > 0) i++;
        return i;
    }

    static OcrQuality measure(byte[] pixels, int w, int h) {
        int n = pixels.length;
        if (w < 32 || h < 16 || w > SIDE || h > SIDE || n != w * h) return KEEP;
        int[] hist = new int[256];
        for (byte value : pixels) hist[value & 255]++;
        int paper = quantile(hist, n / 2);
        int ink = quantile(hist, Math.max(12, n / 300));
        int range = paper - ink;
        if (paper < 105 || range < 9 || paper - quantile(hist, n / 4) > Math.min(20, range / 3)
                || quantile(hist, n * 9 / 10) - paper > 18) return KEEP;

        int threshold = paper - range * 2 / 5;
        int count = 0;
        for (int i = 0; i < threshold; i++) count += hist[i];
        if (count < 45 || count > n / 4) return KEEP;
        // Rotation interpolates each stroke again. When most marks are too
        // thin for even a 2x2 neighbourhood, leave skew to Windows OCR's
        // text-angle mapping and the original high-resolution column crops.
        int tilt = supportsRotation(pixels, w, threshold, count) ? slope(pixels, w, h, threshold, count) : 0;
        // The darkest point samples separate thin dark type from faded ink.
        boolean faint = range <= 116 && ink >= 70 && quantile(hist, Math.max(4, n / 1000)) >= 60;
        if (!faint && tilt == 0) return KEEP;
        return new OcrQuality(tilt, faint ? ink : 0, faint ? paper : 255);
    }

    private static boolean supportsRotation(byte[] pixels, int width, int threshold, int ink) {
        int solid = 0;
        for (int i = width + 1; i < pixels.length; i++) {
            if ((pixels[i] & 255) < threshold && i % width != 0
                    && (pixels[i - 1] & 255) < threshold && (pixels[i - width] & 255) < threshold
                    && (pixels[i - width - 1] & 255) < threshold && ++solid * 4 >= ink) return true;
        }
        return false;
    }

    // A horizontal line at the correct angle concentrates ink in a small
    // number of rows. Reject weak maxima and shapes without a long baseline.
    private static int slope(byte[] pixels, int w, int h, int threshold, int count) {
        if (w < 90 || count < 90) return 0;
        int[] x = new int[count], y = new int[count];
        int left = w, right = 0, n = 0;
        for (int i = 0; i < pixels.length; i++) {
            if ((pixels[i] & 255) >= threshold) continue;
            x[n] = i % w;
            y[n] = i / w;
            left = Math.min(left, x[n]);
            right = Math.max(right, x[n++]);
        }
        if (right - left < Math.max(80, w / 4)) return 0;
        int[] bins = new int[h + SIDE / 2 + 8];
        long base = projection(x, y, bins, 0), best = base;
        int angle = 0;
        for (int a = -100; a <= 100; a += 5) {
            long score = projection(x, y, bins, a);
            if (score > best) { angle = a; best = score; }
        }
        if (best < base * 1.09 || Math.abs(angle) < 10 || Math.abs(angle) == 100) return 0;
        int coarse = angle;
        for (int a = coarse - 4; a <= coarse + 4; a++) {
            long score = projection(x, y, bins, a);
            if (score > best) { angle = a; best = score; }
        }
        return Math.abs(angle) >= 12 ? angle : 0;
    }

    private static long projection(int[] x, int[] y, int[] bins, int tenths) {
        Arrays.fill(bins, 0);
        double slope = Math.tan(Math.toRadians(tenths / 10.0));
        long sum = 0;
        for (int i = 0; i < x.length; i++) {
            int row = y[i] + (int)(SIDE / 4 + 0.5 - x[i] * slope);
            sum += 2 * bins[row]++ + 1;
        }
        return sum;
    }
}
