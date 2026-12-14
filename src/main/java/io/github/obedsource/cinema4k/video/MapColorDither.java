package io.github.obedsource.cinema4k.video;

import java.awt.Color;
import java.util.stream.IntStream;

import org.bukkit.map.MapPalette;

/**
 * Turns RGB frames into map palette indexes for the maps path.
 *
 * <ul>
 *   <li>Nearest colour from a 128x128x128 table, using the redmean distance.</li>
 *   <li>Serpentine error diffusion (Floyd-Steinberg, Atkinson or Stucki). Rows are split into bands that
 *       run on all cores; the error does not cross a band edge, which keeps the bands independent.</li>
 *   <li>Diffusion strength, an error threshold (small errors are not spread), and error quantisation.</li>
 *   <li>Temporal stability: a pixel whose colour barely changed since the last frame keeps its palette index.</li>
 *   <li>Adaptive tuning per frame: moving scenes get more temporal stability and less diffusion, flat scenes too.</li>
 * </ul>
 *
 * Written for Cinema4k from the behaviour of the MCCinema dithering settings; no code is copied.
 * One instance per playing screen, because it keeps the previous frame.
 */
public final class MapColorDither {

    /** How the error of one pixel is spread to its neighbours. */
    public enum Kernel { FLOYD_STEINBERG, ATKINSON, STUCKI, NONE }

    /** The user-facing settings. */
    public record Settings(Kernel kernel, double strength, int errorThreshold,
                           boolean temporal, int temporalThreshold, int quantBits, boolean adaptive) {
        public static Settings defaults() {
            return new Settings(Kernel.FLOYD_STEINBERG, 0.8, 4, true, 4, 2, true);
        }
    }

    private static final int BITS = 7;                      // 128 levels per channel
    private static final int LEVELS = 1 << BITS;
    private static final int PALETTE_SIZE = 248;            // indexes 0..247, as in MapDither
    private static final int FIRST_OPAQUE = 4;              // 0..3 are transparent in the client
    private static final int[][] PALETTE = new int[PALETTE_SIZE][3];

    static {
        for (int i = 0; i < PALETTE_SIZE; i++) {
            Color c = MapPalette.getColor((byte) i);
            PALETTE[i][0] = c.getRed();
            PALETTE[i][1] = c.getGreen();
            PALETTE[i][2] = c.getBlue();
        }
    }

    /** The 2M-cell table, built on first use in {@link #buildTable()}, so no worker waits on a class init. */
    private static final class Lut {
        static final byte[] TABLE = buildTable();
    }

    /** Runs in the outer class, which is already initialised. */
    private static byte[] buildTable() {
        byte[] table = new byte[LEVELS * LEVELS * LEVELS];
        // Each cell covers two 8-bit values; its centre is (2c + 1).
        IntStream.range(0, LEVELS).parallel().forEach(r -> {
            int cr = r * 2 + 1;
            for (int g = 0; g < LEVELS; g++) {
                int cg = g * 2 + 1;
                for (int b = 0; b < LEVELS; b++) {
                    table[(r << (2 * BITS)) | (g << BITS) | b] = nearest(cr, cg, b * 2 + 1);
                }
            }
        });
        return table;
    }

    /** Redmean distance: weights the red and blue difference by the average red of the two colours. */
    private static byte nearest(int r, int g, int b) {
        int best = Integer.MAX_VALUE;
        int bestIndex = FIRST_OPAQUE;
        // Indexes 0-3 are the transparent entries: the client shows the block behind them. Black pixels
        // matched index 0 and the wall showed through. They are never valid picture colours.
        for (int i = FIRST_OPAQUE; i < PALETTE_SIZE; i++) {
            int[] p = PALETTE[i];
            int rm = (r + p[0]) >> 1;
            int dr = r - p[0];
            int dg = g - p[1];
            int db = b - p[2];
            int d = (((512 + rm) * dr * dr) >> 8) + 4 * dg * dg + (((767 - rm) * db * db) >> 8);
            if (d < best) {
                best = d;
                bestIndex = i;
            }
        }
        return (byte) bestIndex;
    }

    private static final int[][] STUCKI = {
            {1, 0, 8}, {2, 0, 4},
            {-2, 1, 2}, {-1, 1, 4}, {0, 1, 8}, {1, 1, 4}, {2, 1, 2},
            {-2, 2, 1}, {-1, 2, 2}, {0, 2, 4}, {1, 2, 2}, {2, 2, 1}};
    private static final float STUCKI_DIVISOR = 42f;
    private static final int[][] FLOYD = {{1, 0, 7}, {-1, 1, 3}, {0, 1, 5}, {1, 1, 1}};
    private static final float FLOYD_DIVISOR = 16f;
    private static final int[][] ATKINSON = {{1, 0, 1}, {2, 0, 1}, {-1, 1, 1}, {0, 1, 1}, {1, 1, 1}, {0, 2, 1}};
    private static final float ATKINSON_DIVISOR = 8f;

    private final Settings base;
    private int width;
    private int height;
    private byte[] previousRgb;   // last frame's source colours, copied (the caller reuses its buffer)
    private byte[] previousOut;   // last frame's palette indexes (returned to the caller, never changed)
    private byte[] prevAdj;       // last frame's error-adjusted colours, 3 bytes per pixel
    private byte[] spareAdj;      // the other buffer: becomes this frame's colours
    private float[] err;         // 3 floats per pixel, reused between frames
    private int bands;

    public MapColorDither(Settings settings) {
        this.base = settings;
    }

    /** One frame: interleaved RGB in, palette indexes out. */
    public byte[] dither(byte[] rgb, int w, int h) {
        int n = w * h;
        if (w != width || h != height || err == null) {
            width = w;
            height = h;
            err = new float[n * 3];
            previousRgb = null;
            previousOut = null;
            prevAdj = null;
            // The error does not cross band edges, so each edge can show as a faint line. MCCinema keeps
            // bands at least 32 rows tall; 64 rows makes the lines rarer still, at little cost in speed.
            bands = Math.max(1, Math.min(h / 64, Runtime.getRuntime().availableProcessors()));
        }
        java.util.Arrays.fill(err, 0f);
        byte[] out = new byte[n];

        Tuning t = base.adaptive() ? tuneFor(rgb) : Tuning.of(base);
        boolean useTemporal = t.temporal && prevAdj != null && previousOut != null;
        float strength = (float) t.strength;
        // Two colour buffers swap roles each frame instead of allocating 3 bytes per pixel every frame
        // (with a large wall that garbage alone caused collector pauses: the picture stopped dead).
        if (spareAdj == null || spareAdj.length != n * 3 || spareAdj == prevAdj) {
            spareAdj = new byte[n * 3];
        }
        byte[] curAdj = spareAdj;

        IntStream.range(0, bands).parallel().forEach(band -> {
            int y0 = band * h / bands;
            int y1 = (band + 1) * h / bands;
            for (int y = y0; y < y1; y++) {
                boolean forward = (y & 1) == 0; // serpentine: alternate the scan direction each row
                for (int xi = 0; xi < w; xi++) {
                    int x = forward ? xi : w - 1 - xi;
                    int p = y * w + x;
                    int s = p * 3;
                    int r = clamp(Byte.toUnsignedInt(rgb[s]) + Math.round(err[s]));
                    int g = clamp(Byte.toUnsignedInt(rgb[s + 1]) + Math.round(err[s + 1]));
                    int b = clamp(Byte.toUnsignedInt(rgb[s + 2]) + Math.round(err[s + 2]));

                    // Compare the error-adjusted colour with last frame's, not the raw source colour:
                    // the error carries from pixel to pixel, so a small input change would otherwise
                    // flip the whole row. Keeping the index keeps the error the same, so the flip stops here.
                    int idx;
                    if (useTemporal && adjustedDistance(r, g, b, prevAdj, s) <= t.temporalThreshold) {
                        idx = Byte.toUnsignedInt(previousOut[p]); // keep the old colour: no churn
                    } else {
                        idx = Byte.toUnsignedInt(Lut.TABLE[(r >> 1) << (2 * BITS) | (g >> 1) << BITS | (b >> 1)]);
                    }
                    out[p] = (byte) idx;
                    curAdj[s] = (byte) r;
                    curAdj[s + 1] = (byte) g;
                    curAdj[s + 2] = (byte) b;

                    float er = (r - PALETTE[idx][0]) * strength;
                    float eg = (g - PALETTE[idx][1]) * strength;
                    float eb = (b - PALETTE[idx][2]) * strength;
                    if (Math.max(Math.abs(er), Math.max(Math.abs(eg), Math.abs(eb))) < t.errorThreshold) {
                        continue; // too small to be worth spreading
                    }
                    er = quantise(er, t.quantBits);
                    eg = quantise(eg, t.quantBits);
                    eb = quantise(eb, t.quantBits);
                    diffuse(x, y, w, y1, forward ? 1 : -1, er, eg, eb);
                }
            }
        });

        // Remember this frame for the next one.
        if (previousRgb == null || previousRgb.length != rgb.length) {
            previousRgb = new byte[rgb.length];
        }
        System.arraycopy(rgb, 0, previousRgb, 0, rgb.length);
        spareAdj = prevAdj;
        prevAdj = curAdj;
        previousOut = out;
        return out;
    }

    /** Sum of the per-channel differences between an error-adjusted colour and a stored one. */
    private static int adjustedDistance(int r, int g, int b, byte[] stored, int s) {
        return Math.abs(r - Byte.toUnsignedInt(stored[s]))
                + Math.abs(g - Byte.toUnsignedInt(stored[s + 1]))
                + Math.abs(b - Byte.toUnsignedInt(stored[s + 2]));
    }

    /** Spreads the error to neighbours that are inside the same band (rows before {@code bandEnd}). */
    private void diffuse(int x, int y, int w, int bandEnd, int dir, float er, float eg, float eb) {
        int[][] kernel;
        float divisor;
        switch (base.kernel()) {
            case FLOYD_STEINBERG -> { kernel = FLOYD; divisor = FLOYD_DIVISOR; }
            case ATKINSON -> { kernel = ATKINSON; divisor = ATKINSON_DIVISOR; }
            case STUCKI -> { kernel = STUCKI; divisor = STUCKI_DIVISOR; }
            default -> { return; }
        }
        for (int[] k : kernel) {
            int nx = x + k[0] * dir;
            int ny = y + k[1];
            if (nx < 0 || nx >= w || ny >= bandEnd) {
                continue;
            }
            int q = (ny * w + nx) * 3;
            float f = k[2] / divisor;
            err[q] += er * f;
            err[q + 1] += eg * f;
            err[q + 2] += eb * f;
        }
    }

    private static float quantise(float v, int bits) {
        if (bits <= 0) {
            return v;
        }
        int step = 1 << bits;
        return Math.round(v / step) * step;
    }

    private static int colourDistance(byte[] a, int ai, byte[] b, int bi) {
        return Math.abs(Byte.toUnsignedInt(a[ai]) - Byte.toUnsignedInt(b[bi]))
                + Math.abs(Byte.toUnsignedInt(a[ai + 1]) - Byte.toUnsignedInt(b[bi + 1]))
                + Math.abs(Byte.toUnsignedInt(a[ai + 2]) - Byte.toUnsignedInt(b[bi + 2]));
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    // ------------------------------------------------------------ adaptive tuning

    /** The numbers used for one frame. */
    private record Tuning(double strength, int errorThreshold, boolean temporal, int temporalThreshold, int quantBits) {
        static Tuning of(Settings s) {
            return new Tuning(s.strength(), s.errorThreshold(), s.temporal(), s.temporalThreshold(), s.quantBits());
        }
    }

    /**
     * Motion is the share of pixels that changed a lot since the last frame. Flat is the share of pixels
     * whose neighbours are almost the same colour. Thresholds are the defaults of the MCCinema config.
     */
    private Tuning tuneFor(byte[] rgb) {
        Settings s = base;
        int n = width * height;
        byte[] prev = previousRgb;
        int changed = 0;
        if (prev != null && prev.length == rgb.length) {
            changed = (int) IntStream.range(0, n).parallel()
                    .filter(p -> colourDistance(rgb, p * 3, prev, p * 3) > 12)
                    .count();
        }
        double motion = changed / (double) Math.max(1, n);
        int flatCount = IntStream.range(0, height - 1).parallel().map(y -> {
            int count = 0;
            for (int x = 0; x < width - 1; x++) {
                int p = (y * width + x) * 3;
                if (colourDistance(rgb, p, rgb, p + 3) + colourDistance(rgb, p, rgb, p + width * 3) < 8) {
                    count++;
                }
            }
            return count;
        }).sum();
        double flat = flatCount / (double) Math.max(1, n);

        if (motion >= 0.12) {
            return new Tuning(s.strength() * 0.80, clampInt(s.errorThreshold() + 4, 0, 255),
                    true, clampInt(s.temporalThreshold() + 6, 0, 255),
                    clampInt(s.quantBits() + 1, 0, 7));
        }
        if (motion <= 0.05 && flat >= 0.70) {
            return new Tuning(s.strength() * 0.65, clampInt(s.errorThreshold() + 8, 0, 255),
                    true, clampInt(s.temporalThreshold() + 10, 0, 255),
                    clampInt(s.quantBits() + 2, 0, 7));
        }
        return Tuning.of(s);
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
