package com.opencheps.vision;

import android.graphics.Bitmap;
import android.util.Log;

import com.opencheps.util.Side;

public class PieceClassifier {

    private static final String TAG = "OC/Classifier";

    private static final char[] START_WHITE_POV = {
        'r','n','b','q','k','b','n','r',
        'p','p','p','p','p','p','p','p',
        '.','.','.','.','.','.','.','.',
        '.','.','.','.','.','.','.','.',
        '.','.','.','.','.','.','.','.',
        '.','.','.','.','.','.','.','.',
        'P','P','P','P','P','P','P','P',
        'R','N','B','Q','K','B','N','R'
    };

    private SquareSampler.Sample[] templates;
    private SquareSampler.Sample[] previousFrame;
    private char[] previousLabels;
    private char[] labels;
    private float emptyEdgeMax;
    private float occupiedEdgeMin;
    private float pieceColorThreshold;
    private float frameChangeThreshold;
    private float whitePieceLumAvg;
    private float blackPieceLumAvg;
    private boolean trained;
    private Side bootstrapSide;
    private final float[][] baseBackground = new float[2][3];

    public boolean isTrained() { return trained; }
    public Side bootstrapSide() { return bootstrapSide; }

    public synchronized boolean tryBootstrap(Bitmap bmp, BoardDetector.Board board) {
        if (board == null) return false;
        SquareSampler.Sample[] samples = sampleAll(bmp, board);
        if (samples == null) return false;

        float maxEmptyEdge = 0;
        int emptyCount = 0;
        for (int r = 2; r <= 5; r++) for (int f = 0; f < 8; f++) {
            float e = samples[r * 8 + f].edgeEnergy;
            if (e > maxEmptyEdge) maxEmptyEdge = e;
            emptyCount++;
        }

        float minOccupiedEdge = Float.MAX_VALUE;
        int occCount = 0;
        for (int r = 0; r < 8; r++) {
            if (r >= 2 && r <= 5) continue;
            for (int f = 0; f < 8; f++) {
                float e = samples[r * 8 + f].edgeEnergy;
                if (e < minOccupiedEdge) minOccupiedEdge = e;
                occCount++;
            }
        }

        if (minOccupiedEdge < maxEmptyEdge * 1.5f) {
            Log.i(TAG, "bootstrap reject: minOccupied=" + minOccupiedEdge
                    + " maxEmpty=" + maxEmptyEdge);
            return false;
        }

        emptyEdgeMax = maxEmptyEdge;
        occupiedEdgeMin = minOccupiedEdge;
        pieceColorThreshold = (maxEmptyEdge + minOccupiedEdge) * 0.5f;

        float topLumSum = 0, botLumSum = 0;
        int topN = 0, botN = 0;
        for (int f = 0; f < 8; f++) {
            for (int r : new int[]{0, 1}) {
                topLumSum += samples[r * 8 + f].meanLum;
                topN++;
            }
            for (int r : new int[]{6, 7}) {
                botLumSum += samples[r * 8 + f].meanLum;
                botN++;
            }
        }
        if (topN == 0 || botN == 0) return false;
        float topAvg = topLumSum / topN;
        float botAvg = botLumSum / botN;
        Side side = botAvg > topAvg ? Side.WHITE : Side.BLACK;

        char[] map = side == Side.WHITE ? START_WHITE_POV : flipLabels(START_WHITE_POV);
        // Learn the unhighlighted background of the two square colors.
        for (int parity = 0; parity < 2; parity++) {
            float[] sums = new float[3];
            int count = 0;
            for (int r = 2; r <= 5; r++) for (int f = 0; f < 8; f++) {
                if (((r + f) & 1) != parity) continue;
                float[] bg = backgroundRgb(bmp, board, r, f);
                for (int j = 0; j < 3; j++) sums[j] += bg[j];
                count++;
            }
            for (int j = 0; j < 3; j++) baseBackground[parity][j] = sums[j] / count;
        }
        templates = samples;
        labels = map;
        bootstrapSide = side;

        float whiteSum = 0; int whiteN = 0;
        float blackSum = 0; int blackN = 0;
        for (int i = 0; i < 64; i++) {
            char c = labels[i];
            if (c == '.') continue;
            float lum = samples[i].meanLum;
            if (Character.isUpperCase(c)) { whiteSum += lum; whiteN++; }
            else                          { blackSum += lum; blackN++; }
        }
        whitePieceLumAvg = whiteN > 0 ? whiteSum / whiteN : 0.7f;
        blackPieceLumAvg = blackN > 0 ? blackSum / blackN : 0.3f;

        previousFrame = samples;
        previousLabels = new char[64];
        for (int i = 0; i < 64; i++) previousLabels[i] = labels[i];

        float maxBootstrapNoise = 0;
        for (int i = 0; i < 64; i++) {
            if (labels[i] != '.') continue;
            for (int j = i + 1; j < 64; j++) {
                if (labels[j] != '.') continue;
                if ((((i/8)+(i%8))&1) != (((j/8)+(j%8))&1)) continue;
                float d = SquareSampler.lumDistance(samples[i].feature, samples[j].feature);
                if (d > maxBootstrapNoise) maxBootstrapNoise = d;
            }
        }
        frameChangeThreshold = Math.max(0.3f, maxBootstrapNoise * 2.0f + 0.1f);

        trained = true;
        Log.i(TAG, "BOOTSTRAPPED side=" + side
                + " emptyMax=" + maxEmptyEdge
                + " occMin=" + minOccupiedEdge
                + " thr=" + pieceColorThreshold
                + " frameChangeThr=" + frameChangeThreshold);
        return true;
    }

    public synchronized char[][] classifyBoard(Bitmap bmp, BoardDetector.Board board) {
        if (!trained) return null;
        SquareSampler.Sample[] samples = sampleAll(bmp, board);
        if (samples == null) return null;

        char[][] grid = new char[8][8];
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                int idx = r * 8 + f;
                if (previousFrame != null && previousLabels != null) {
                    float fd = SquareSampler.lumDistance(
                            samples[idx].feature, previousFrame[idx].feature);
                    if (fd < frameChangeThreshold) {
                        grid[r][f] = previousLabels[idx];
                        continue;
                    }
                }
                grid[r][f] = classifyOne(samples[idx], r, f);
            }
        }
        return grid;
    }

    public static final class Snapshot {
        public final char[][] grid;
        public final Side nextSide;
        public Snapshot(char[][] grid, Side nextSide) {
            this.grid = grid; this.nextSide = nextSide;
        }
    }

    // Read every square from the current image, independent of cached labels.
    public synchronized Snapshot readSnapshot(Bitmap bmp, BoardDetector.Board board) {
        if (!trained) return null;
        SquareSampler.Sample[] samples = sampleAll(bmp, board);
        if (samples == null) return null;
        char[][] grid = new char[8][8];
        for (int r = 0; r < 8; r++) for (int f = 0; f < 8; f++)
            grid[r][f] = classifyOne(samples[r * 8 + f], r, f);
        return new Snapshot(grid, highlightedNextSide(bmp, board, grid));
    }

    // Only infer the turn if two yellow-highlighted squares form an
    // unambiguous empty source and occupied destination. Otherwise abstain.
    private Side highlightedNextSide(Bitmap bmp, BoardDetector.Board board, char[][] grid) {
        int count = 0, empty = 0;
        char destination = '.';
        for (int r = 0; r < 8; r++) for (int f = 0; f < 8; f++) {
            float[] bg = backgroundRgb(bmp, board, r, f);
            float[] normal = baseBackground[(r + f) & 1];
            float delta = 0;
            for (int j = 0; j < 3; j++) {
                float d = bg[j] - normal[j]; delta += d * d;
            }
            if (delta < 0.025f || bg[0] < 0.55f || bg[1] < 0.55f
                    || Math.min(bg[0], bg[1]) - bg[2] < 0.13f
                    || Math.abs(bg[0] - bg[1]) > 0.22f) continue;
            count++;
            char p = grid[r][f];
            if (p == '.' || p == 0) empty++; else destination = p;
        }
        if (count != 2 || empty != 1 || destination == '.') return null;
        return Character.isUpperCase(destination) ? Side.BLACK : Side.WHITE;
    }

    private static float[] backgroundRgb(Bitmap bmp, BoardDetector.Board board, int r, int f) {
        int cx = Math.round(board.left + (f + 0.5f) * board.square);
        int cy = Math.round(board.top + (r + 0.5f) * board.square);
        int rad = Math.max(1, Math.round(board.square * 0.39f));
        float[][] channels = new float[3][4];
        int k = 0;
        for (int dy : new int[]{-rad, rad}) for (int dx : new int[]{-rad, rad}) {
            int x = Math.max(0, Math.min(bmp.getWidth() - 1, cx + dx));
            int y = Math.max(0, Math.min(bmp.getHeight() - 1, cy + dy));
            int p = bmp.getPixel(x, y);
            channels[0][k] = ((p >> 16) & 255) / 255f;
            channels[1][k] = ((p >> 8) & 255) / 255f;
            channels[2][k++] = (p & 255) / 255f;
        }
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            java.util.Arrays.sort(channels[i]);
            out[i] = (channels[i][1] + channels[i][2]) * 0.5f;
        }
        return out;
    }

    public synchronized void commitConfirmed(char[][] grid, Bitmap bmp, BoardDetector.Board board) {
        if (!trained || grid == null) return;
        SquareSampler.Sample[] samples = sampleAll(bmp, board);
        if (samples == null) return;
        previousFrame = samples;
        if (previousLabels == null) previousLabels = new char[64];
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                previousLabels[r * 8 + f] = grid[r][f] == 0 ? '.' : grid[r][f];
            }
        }
    }

    private SquareSampler.Sample[] sampleAll(Bitmap bmp, BoardDetector.Board board) {
        if (board.square < 8) return null;
        int rad = Math.max(4, (int) (board.square * 0.32f));
        SquareSampler.Sample[] samples = new SquareSampler.Sample[64];
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                int cx = Math.round(board.left + (f + 0.5f) * board.square);
                int cy = Math.round(board.top  + (r + 0.5f) * board.square);
                SquareSampler.Sample raw = SquareSampler.sample(bmp, cx, cy, rad);
                // Estimate the local square color outside the central piece crop.
                int corner = Math.round(board.square * 0.42f);
                float[] bg = new float[] {
                    pixelLum(bmp, cx - corner, cy - corner),
                    pixelLum(bmp, cx + corner, cy - corner),
                    pixelLum(bmp, cx - corner, cy + corner),
                    pixelLum(bmp, cx + corner, cy + corner)
                };
                java.util.Arrays.sort(bg);
                float background = (bg[1] + bg[2]) * 0.5f;
                float[] normalized = raw.feature.clone();
                for (int i = 0; i < normalized.length; i++) normalized[i] -= background;
                // Keep raw mean for initial board orientation, but compare local contrast.
                samples[r * 8 + f] = new SquareSampler.Sample(normalized,
                        raw.meanR, raw.meanG, raw.meanB, raw.meanLum, raw.edgeEnergy);
            }
        }
        return samples;
    }

    private static float pixelLum(Bitmap bmp, int x, int y) {
        x = Math.max(0, Math.min(bmp.getWidth() - 1, x));
        y = Math.max(0, Math.min(bmp.getHeight() - 1, y));
        int p = bmp.getPixel(x, y);
        return (0.299f * ((p >> 16) & 255) + 0.587f * ((p >> 8) & 255)
                + 0.114f * (p & 255)) / 255f;
    }

    private char[] flipLabels(char[] src) {
        char[] o = new char[64];
        for (int r = 0; r < 8; r++)
            for (int f = 0; f < 8; f++)
                o[r * 8 + f] = src[(7 - r) * 8 + (7 - f)];
        return o;
    }

    private char classifyOne(SquareSampler.Sample s, int r, int f) {
        if (s.edgeEnergy < pieceColorThreshold) return '.';

        // A king or queen has only one starting-square template. It must
        // remain recognizable on both square colors and highlighted squares.
        float best = Float.MAX_VALUE;
        char bestC = '.';
        for (int i = 0; i < templates.length; i++) {
            char tc = labels[i];
            if (tc == '.') continue;
            float d = shapeDistance(s.feature, templates[i].feature);
            if (d < best) { best = d; bestC = tc; }
        }
        return bestC;
    }

    private static float shapeDistance(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        if (n == 0) return Float.MAX_VALUE;
        float ma = 0, mb = 0;
        for (int i = 0; i < n; i++) { ma += a[i]; mb += b[i]; }
        ma /= n; mb /= n;
        float va = 0, vb = 0;
        for (int i = 0; i < n; i++) {
            float da = a[i] - ma, db = b[i] - mb;
            va += da * da; vb += db * db;
        }
        float sa = (float) Math.sqrt(va / n) + 0.03f;
        float sb = (float) Math.sqrt(vb / n) + 0.03f;
        float error = 0;
        for (int i = 0; i < n; i++) {
            float d = (a[i] - ma) / sa - (b[i] - mb) / sb;
            error += d * d;
        }
        float contrast = ma - mb;
        return error / n + 0.5f * contrast * contrast;
    }

    public synchronized void reset() {
        templates = null;
        labels = null;
        previousFrame = null;
        previousLabels = null;
        trained = false;
        bootstrapSide = null;
    }
}
