package com.opencheps.vision;

import android.graphics.Bitmap;
import android.util.Log;

public class BoardDetector {

    public static class Board {
        public final int left, top, side;
        public final float square;
        public final double confidence;
        public Board(int left, int top, int side, double confidence) {
            this.left = left; this.top = top; this.side = side;
            this.square = side / 8f;
            this.confidence = confidence;
        }
    }

    private static final String TAG = "OC/Detector";
    private static final int WORK_MAX_EDGE = 360;
    private static final double ACCEPT_THRESHOLD = 18.0;

    public static Board locate(Bitmap src) {
        if (src == null) return null;
        long t0 = System.nanoTime();

        int W0 = src.getWidth(), H0 = src.getHeight();
        float scale = (float) WORK_MAX_EDGE / Math.max(W0, H0);
        int W = Math.max(64, Math.round(W0 * scale));
        int H = Math.max(64, Math.round(H0 * scale));

        Bitmap work = (scale < 0.999f)
                ? Bitmap.createScaledBitmap(src, W, H, true)
                : src;

        int[] argb = new int[W * H];
        work.getPixels(argb, 0, W, 0, 0, W, H);
        if (work != src) work.recycle();

        int[] gray = new int[W * H];
        for (int i = 0; i < gray.length; i++) {
            int p = argb[i];
            int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
            gray[i] = (r * 299 + g * 587 + b * 114) / 1000;
        }

        int Wp = W + 1;
        long[] ii = new long[Wp * (H + 1)];
        for (int y = 0; y < H; y++) {
            long row = 0;
            int srcBase = y * W;
            int dstBase = (y + 1) * Wp;
            int prevBase = y * Wp;
            for (int x = 0; x < W; x++) {
                row += gray[srcBase + x];
                ii[dstBase + x + 1] = ii[prevBase + x + 1] + row;
            }
        }

        int minSide = Math.max(80, Math.min(W, H) / 3);
        int maxSide = (int) (Math.min(W, H) * 0.98);

        Candidate best = null;

        int sizeStep = Math.max(4, (maxSide - minSide) / 24);
        for (int s = minSide; s <= maxSide; s += sizeStep) {
            int cell = s / 8;
            if (cell < 5) continue;
            int corrected = cell * 8;
            int posStep = Math.max(3, cell / 2);
            for (int y = 0; y + corrected < H; y += posStep) {
                for (int x = 0; x + corrected < W; x += posStep) {
                    double score = checkerScore(ii, Wp, x, y, cell);
                    if (best == null || score > best.score) {
                        best = new Candidate(x, y, corrected, cell, score);
                    }
                }
            }
        }

        if (best == null) return null;

        Candidate refined = refine(ii, Wp, W, H, best);

        // Edge-to-edge portrait chessboards need fractional square sizes.
        if (W <= H) {
            float fullCell = W / 8f;
            for (int y = 0; y + W <= H; y++) {
                double score = checkerScore(ii, Wp, 0, y, fullCell);
                if (score > refined.score) {
                    refined = new Candidate(0, y, W, Math.round(fullCell), score);
                }
            }
        }

        long elapsed = (System.nanoTime() - t0) / 1_000_000;
        Log.d(TAG, "locate: " + W + "x" + H + " best=" + refined.score
                + " bbox=(" + refined.x + "," + refined.y + ",s=" + refined.side + ")"
                + " in " + elapsed + " ms");

        if (refined.score < ACCEPT_THRESHOLD) return null;

        int left = Math.round(refined.x * (float) W0 / W);
        int top = Math.round(refined.y * (float) H0 / H);
        int side = Math.round(refined.side * (float) W0 / W);
        if (refined.x == 0 && refined.side == W && H0 >= W0) {
            // Refit the full-width board at capture resolution. The checker
            // score is intentionally tolerant of offsets, unlike its boundaries.
            side = W0;
            top = snapFullWidthTop(src, top, side);
        }
        return new Board(left, top, side, refined.score);
    }

    private static int snapFullWidthTop(Bitmap src, int approximate, int side) {
        int w = src.getWidth(), h = src.getHeight();
        int radius = Math.max(3, side / 32);
        int lo = Math.max(2, approximate - radius);
        int hi = Math.min(h - side - 2, approximate + radius);
        if (lo > hi) return Math.max(0, Math.min(h - side, approximate));
        int[] pixels = new int[w * h];
        src.getPixels(pixels, 0, w, 0, 0, w, h);
        float[] edges = new float[h];
        for (int y = 2; y < h - 1; y++) {
            float sum = 0;
            for (int x = 2; x < w - 2; x += 3) {
                int a = pixels[(y - 1) * w + x], b = pixels[y * w + x];
                int aa = pixels[(y - 2) * w + x], bb = pixels[(y + 1) * w + x];
                sum += Math.abs(lum(a) - lum(b)) + 0.5f * Math.abs(lum(aa) - lum(bb));
            }
            edges[y] = sum;
        }
        float best = -1;
        int top = approximate;
        for (int y = lo; y <= hi; y++) {
            float score = edges[y] + edges[y + side];
            for (int row = 1; row < 8; row++) {
                int k = y + Math.round(row * side / 8f);
                score += 0.5f * edges[k];
            }
            if (score > best) { best = score; top = y; }
        }
        return top;
    }

    private static int lum(int p) {
        return (299 * ((p >> 16) & 255) + 587 * ((p >> 8) & 255)
                + 114 * (p & 255)) / 1000;
    }

    private static Candidate refine(long[] ii, int Wp, int W, int H, Candidate c) {
        Candidate best = c;
        int cell = c.cell;
        for (int dy = -cell; dy <= cell; dy += 2) {
            for (int dx = -cell; dx <= cell; dx += 2) {
                int x = c.x + dx, y = c.y + dy;
                if (x < 0 || y < 0 || x + c.side >= W || y + c.side >= H) continue;
                double sc = checkerScore(ii, Wp, x, y, cell);
                if (sc > best.score) best = new Candidate(x, y, c.side, cell, sc);
            }
        }
        for (int ds = -cell / 4; ds <= cell / 4; ds += 2) {
            int newCell = cell + ds / 8;
            if (newCell < 5) continue;
            int newSide = newCell * 8;
            int x = best.x, y = best.y;
            if (x + newSide >= W || y + newSide >= H) continue;
            double sc = checkerScore(ii, Wp, x, y, newCell);
            if (sc > best.score) best = new Candidate(x, y, newSide, newCell, sc);
        }
        return best;
    }

    private static double checkerScore(long[] ii, int Wp, int x0, int y0, float cell) {
        int samp = Math.max(2, (int) (cell / 5));
        int inset = Math.max(2, (int) (cell / 6));

        double[] light = new double[32];
        double[] dark  = new double[32];
        int li = 0, di = 0;

        double[] corners = new double[4];

        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                int cx = x0 + Math.round(f * cell);
                int cy = y0 + Math.round(r * cell);
                int right = x0 + Math.round((f + 1) * cell);
                int bottom = y0 + Math.round((r + 1) * cell);

                corners[0] = boxMean(ii, Wp, cx + inset,                cy + inset,                samp);
                corners[1] = boxMean(ii, Wp, right - inset - samp,  cy + inset,                samp);
                corners[2] = boxMean(ii, Wp, cx + inset,                bottom - inset - samp,  samp);
                corners[3] = boxMean(ii, Wp, right - inset - samp,  bottom - inset - samp,  samp);

                sort4(corners);
                double median = (corners[1] + corners[2]) * 0.5;

                if (((r + f) & 1) == 0) light[li++] = median;
                else                    dark[di++]  = median;
            }
        }

        double meanL = mean(light), meanD = mean(dark);
        double sigmaL = std(light, meanL), sigmaD = std(dark, meanD);

        double sep = Math.abs(meanL - meanD);
        double noiseFloor = 4.0;
        return sep * sep / (noiseFloor + sigmaL + sigmaD);
    }

    private static void sort4(double[] a) {
        double t;
        if (a[0] > a[1]) { t = a[0]; a[0] = a[1]; a[1] = t; }
        if (a[2] > a[3]) { t = a[2]; a[2] = a[3]; a[3] = t; }
        if (a[0] > a[2]) { t = a[0]; a[0] = a[2]; a[2] = t; }
        if (a[1] > a[3]) { t = a[1]; a[1] = a[3]; a[3] = t; }
        if (a[1] > a[2]) { t = a[1]; a[1] = a[2]; a[2] = t; }
    }

    private static double mean(double[] a) {
        double s = 0; for (double v : a) s += v; return s / a.length;
    }

    private static double std(double[] a, double m) {
        double s = 0;
        for (double v : a) { double d = v - m; s += d * d; }
        return Math.sqrt(s / a.length);
    }

    private static double boxMean(long[] ii, int Wp, int x, int y, int s) {
        int x2 = x + s, y2 = y + s;
        long sum = ii[y2 * Wp + x2] - ii[y * Wp + x2] - ii[y2 * Wp + x] + ii[y * Wp + x];
        return (double) sum / (s * s);
    }

    private static final class Candidate {
        final int x, y, side, cell;
        final double score;
        Candidate(int x, int y, int side, int cell, double score) {
            this.x = x; this.y = y; this.side = side; this.cell = cell; this.score = score;
        }
    }
}
