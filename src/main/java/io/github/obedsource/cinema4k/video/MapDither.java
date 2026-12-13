package io.github.obedsource.cinema4k.video;

import java.awt.Color;

import org.bukkit.map.MapPalette;

/**
 * Converts RGB frames to Minecraft map palette indexes using Floyd-Steinberg error diffusion.
 * Dithering hides banding; without it, gradients turn into hard color bands on maps.
 *
 * <p>Nearest-color lookups go through a 5-bit-per-channel table built once at startup,
 * so the per-pixel cost is a single array read.
 */
public final class MapDither {

    private static final int BITS = 5;
    private static final int LEVELS = 1 << BITS;
    private static final byte[] LOOKUP = new byte[LEVELS * LEVELS * LEVELS];
    /** Minecraft map colors: indexes 0-247 are valid; 248-255 do not exist. */
    static final int PALETTE_SIZE = 248;
    private static final int[][] PALETTE = new int[PALETTE_SIZE][3];

    static {
        for (int i = 0; i < PALETTE_SIZE; i++) {
            Color c = MapPalette.getColor((byte) i);
            PALETTE[i][0] = c.getRed();
            PALETTE[i][1] = c.getGreen();
            PALETTE[i][2] = c.getBlue();
        }
        for (int r = 0; r < LEVELS; r++) {
            for (int g = 0; g < LEVELS; g++) {
                for (int b = 0; b < LEVELS; b++) {
                    int cr = r * 255 / (LEVELS - 1);
                    int cg = g * 255 / (LEVELS - 1);
                    int cb = b * 255 / (LEVELS - 1);
                    LOOKUP[index(cr, cg, cb)] = MapPalette.matchColor(cr, cg, cb);
                }
            }
        }
    }

    private MapDither() {
    }

    private static int index(int r, int g, int b) {
        return ((r >> (8 - BITS)) << (2 * BITS)) | ((g >> (8 - BITS)) << BITS) | (b >> (8 - BITS));
    }

    /**
     * @param rgb    interleaved RGB bytes, length = width * height * 3
     * @return palette indexes, length = width * height
     */
    public static byte[] dither(byte[] rgb, int width, int height) {
        int n = width * height;
        float[] errR = new float[n];
        float[] errG = new float[n];
        float[] errB = new float[n];
        byte[] out = new byte[n];

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int p = y * width + x;
                int src = p * 3;
                int r = clamp(Byte.toUnsignedInt(rgb[src]) + Math.round(errR[p]));
                int g = clamp(Byte.toUnsignedInt(rgb[src + 1]) + Math.round(errG[p]));
                int b = clamp(Byte.toUnsignedInt(rgb[src + 2]) + Math.round(errB[p]));

                byte idx = LOOKUP[index(r, g, b)];
                out[p] = idx;
                int pr = PALETTE[Byte.toUnsignedInt(idx)][0];
                int pg = PALETTE[Byte.toUnsignedInt(idx)][1];
                int pb = PALETTE[Byte.toUnsignedInt(idx)][2];
                float er = r - pr;
                float eg = g - pg;
                float eb = b - pb;

                if (x + 1 < width) {
                    add(errR, errG, errB, p + 1, er * 7 / 16f, eg * 7 / 16f, eb * 7 / 16f);
                }
                if (y + 1 < height) {
                    if (x > 0) {
                        add(errR, errG, errB, p + width - 1, er * 3 / 16f, eg * 3 / 16f, eb * 3 / 16f);
                    }
                    add(errR, errG, errB, p + width, er * 5 / 16f, eg * 5 / 16f, eb * 5 / 16f);
                    if (x + 1 < width) {
                        add(errR, errG, errB, p + width + 1, er / 16f, eg / 16f, eb / 16f);
                    }
                }
            }
        }
        return out;
    }

    private static void add(float[] r, float[] g, float[] b, int p, float dr, float dg, float db) {
        r[p] += dr;
        g[p] += dg;
        b[p] += db;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }
}
