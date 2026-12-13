package io.github.obedsource.cinema4k.video.glyph;

import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.stream.IntStream;

import javax.imageio.ImageIO;

/**
 * A dictionary of small full-colour tiles learned from (part of) one video.
 *
 * <p>The tiles become glyphs of a resource-pack font. The client already has every tile, so a
 * frame travels as one character per tile instead of one byte per pixel.
 *
 * <p><b>Tile size.</b> A glyph always covers 8x8 font units on screen, but its texture can be 8x8 or
 * 16x16 pixels. 16x16 doubles the sharpness in each direction with the same number of glyphs, so it
 * costs the client and the network nothing extra.
 *
 * <p><b>Perceptual matching.</b> Tiles are compared in a luma-weighted YCbCr space (luma counts 4x
 * more than colour in squared distance): the eye notices wrong brightness far more than wrong hue,
 * so edges and faces come out sharper for the same dictionary size.
 *
 * <p><b>Search.</b> A two-level tree: {@code tops} coarse clusters, each with {@code leavesPerTop}
 * tiles. A 48-value thumbnail (4x4 cells) picks the branch and three candidates, then the full tile
 * picks the winner.
 */
public final class GlyphCodebook {

    /** Values per thumbnail: 4 x 4 cells x 3 channels. */
    public static final int LO = 4 * 4 * 3;

    private static final int MAGIC = 0x43344744; // "C4GD": version 2 (perceptual, any tile size)

    private final int tile;
    private final int full;
    private final int tops;
    private final int leavesPerTop;
    /** size() x full, perceptual values. */
    private final short[] leaf;
    /** size() x LO. */
    private final int[] leafLo;
    /** tops x LO. */
    private final int[] topLo;

    private GlyphCodebook(int tile, int tops, int leavesPerTop, short[] leaf) {
        this.tile = tile;
        this.full = tile * tile * 3;
        this.tops = tops;
        this.leavesPerTop = leavesPerTop;
        this.leaf = leaf;
        int k = tops * leavesPerTop;
        this.leafLo = new int[k * LO];
        int[] f = new int[full];
        int[] lo = new int[LO];
        for (int i = 0; i < k; i++) {
            for (int d = 0; d < full; d++) {
                f[d] = leaf[i * full + d];
            }
            thumbnail(f, tile, lo);
            System.arraycopy(lo, 0, leafLo, i * LO, LO);
        }
        this.topLo = new int[tops * LO];
        for (int t = 0; t < tops; t++) {
            for (int d = 0; d < LO; d++) {
                long sum = 0;
                for (int j = 0; j < leavesPerTop; j++) {
                    sum += leafLo[(t * leavesPerTop + j) * LO + d];
                }
                topLo[t * LO + d] = (int) (sum / leavesPerTop);
            }
        }
    }

    public int size() {
        return tops * leavesPerTop;
    }

    /** Pixels per side of a tile (8 or 16). */
    public int tile() {
        return tile;
    }

    public int fullSize() {
        return full;
    }

    // ------------------------------------------------------- colour space

    /**
     * RGB to the matching space: Y doubled (0..510), Cb and Cr signed. Squared distances then weigh
     * brightness 4x more than colour.
     */
    static void toPerceptual(int r, int g, int b, int[] out, int o) {
        int ys = 77 * r + 150 * g + 29 * b;          // 256 * Y
        out[o] = ys >> 7;                             // 2 * Y
        out[o + 1] = ((b << 8) - ys) * 144 >> 16;     // 0.564 * (B - Y)
        out[o + 2] = ((r << 8) - ys) * 183 >> 16;     // 0.713 * (R - Y)
    }

    static int toRgb(int y2, int cb, int cr) {
        double y = y2 / 2.0;
        int r = clamp(y + 1.403 * cr);
        int g = clamp(y - 0.344 * cb - 0.714 * cr);
        int b = clamp(y + 1.773 * cb);
        return (r << 16) | (g << 8) | b;
    }

    private static int clamp(double v) {
        return v < 0 ? 0 : (v > 255 ? 255 : (int) Math.round(v));
    }

    // ------------------------------------------------------------- tiles

    /** Copies the tile at tile column {@code tx}, row {@code ty} of an RGB frame, in matching space. */
    public static void extract(byte[] rgb, int width, int tile, int tx, int ty, int[] out) {
        int o = 0;
        int base = (ty * tile * width + tx * tile) * 3;
        for (int y = 0; y < tile; y++) {
            int p = base + y * width * 3;
            for (int x = 0; x < tile; x++, p += 3, o += 3) {
                toPerceptual(rgb[p] & 0xFF, rgb[p + 1] & 0xFF, rgb[p + 2] & 0xFF, out, o);
            }
        }
    }

    /** 4x4 grid of cell averages of a tile. */
    public static void thumbnail(int[] f, int tile, int[] lo) {
        int cell = tile / 4;
        int n = cell * cell;
        int o = 0;
        for (int cy = 0; cy < 4; cy++) {
            for (int cx = 0; cx < 4; cx++) {
                int s0 = 0;
                int s1 = 0;
                int s2 = 0;
                for (int y = 0; y < cell; y++) {
                    int p = ((cy * cell + y) * tile + cx * cell) * 3;
                    for (int x = 0; x < cell; x++, p += 3) {
                        s0 += f[p];
                        s1 += f[p + 1];
                        s2 += f[p + 2];
                    }
                }
                lo[o++] = s0 / n;
                lo[o++] = s1 / n;
                lo[o++] = s2 / n;
            }
        }
    }

    /** Half-resolution copy of a 16x16 tile (8x8 cells of 2x2), used to train faster. */
    static void halve(int[] f, int tile, int[] out) {
        int half = tile / 2;
        int o = 0;
        for (int y = 0; y < half; y++) {
            for (int x = 0; x < half; x++) {
                int a = ((2 * y) * tile + 2 * x) * 3;
                int b = a + 3;
                int c = a + tile * 3;
                int d = c + 3;
                for (int ch = 0; ch < 3; ch++) {
                    out[o++] = (f[a + ch] + f[b + ch] + f[c + ch] + f[d + ch]) >> 2;
                }
            }
        }
    }

    static int dist(int[] a, int ao, int[] b, int bo, int n) {
        int s = 0;
        for (int i = 0; i < n; i++) {
            int d = a[ao + i] - b[bo + i];
            s += d * d;
        }
        return s;
    }

    private static long dist(int[] a, short[] b, int bo, int n) {
        long s = 0;
        for (int i = 0; i < n; i++) {
            int d = a[i] - b[bo + i];
            s += d * d;
        }
        return s;
    }

    /**
     * Index of the closest tile.
     *
     * @param beam how many coarse branches to search (1 is fastest, 2 is a little more accurate)
     */
    public int nearest(int[] f, int[] lo, int beam) {
        int b1 = -1;
        int b2 = -1;
        int d1 = Integer.MAX_VALUE;
        int d2 = Integer.MAX_VALUE;
        for (int t = 0; t < tops; t++) {
            int d = dist(lo, 0, topLo, t * LO, LO);
            if (d < d1) {
                d2 = d1;
                b2 = b1;
                d1 = d;
                b1 = t;
            } else if (d < d2) {
                d2 = d;
                b2 = t;
            }
        }
        int c0 = -1;
        int c1 = -1;
        int c2 = -1;
        int e0 = Integer.MAX_VALUE;
        int e1 = Integer.MAX_VALUE;
        int e2 = Integer.MAX_VALUE;
        for (int pass = 0; pass < Math.min(beam, 2); pass++) {
            int t = pass == 0 ? b1 : b2;
            if (t < 0) {
                continue;
            }
            int start = t * leavesPerTop;
            for (int j = start; j < start + leavesPerTop; j++) {
                int e = dist(lo, 0, leafLo, j * LO, LO);
                if (e < e2) {
                    if (e < e0) {
                        e2 = e1; c2 = c1;
                        e1 = e0; c1 = c0;
                        e0 = e; c0 = j;
                    } else if (e < e1) {
                        e2 = e1; c2 = c1;
                        e1 = e; c1 = j;
                    } else {
                        e2 = e; c2 = j;
                    }
                }
            }
        }
        int best = c0;
        long bestD = dist(f, leaf, c0 * full, full);
        if (c1 >= 0) {
            long d = dist(f, leaf, c1 * full, full);
            if (d < bestD) {
                bestD = d;
                best = c1;
            }
        }
        if (c2 >= 0) {
            long d = dist(f, leaf, c2 * full, full);
            if (d < bestD) {
                best = c2;
            }
        }
        return best;
    }

    // ----------------------------------------------------------- training

    /**
     * Learns a dictionary from sample tiles.
     *
     * @param samples      n x (tile*tile*3) RGB values, 0..255
     * @param tops         coarse clusters (for example 64)
     * @param leavesPerTop tiles per coarse cluster; tops * leavesPerTop is the glyph count
     */
    public static GlyphCodebook train(byte[] samples, int n, int tile, int tops, int leavesPerTop, long seed) {
        if (n <= 0) {
            throw new IllegalArgumentException("No sample tiles to learn from.");
        }
        int full = tile * tile * 3;
        // Training compares 8x8 versions: for 16x16 tiles that is 4x cheaper and nearly as good.
        int proxyTile = Math.min(tile, 8);
        int proxy = proxyTile * proxyTile * 3;
        Random random = new Random(seed);

        int[] fullP = new int[n * full];
        int[] proxyP = new int[n * proxy];
        int[] lo = new int[n * LO];
        IntStream.range(0, n).parallel().forEach(i -> {
            int[] f = new int[full];
            int base = i * full;
            for (int p = 0; p < full; p += 3) {
                toPerceptual(samples[base + p] & 0xFF, samples[base + p + 1] & 0xFF, samples[base + p + 2] & 0xFF, f, p);
            }
            System.arraycopy(f, 0, fullP, base, full);
            int[] l = new int[LO];
            thumbnail(f, tile, l);
            System.arraycopy(l, 0, lo, i * LO, LO);
            if (tile == proxyTile) {
                System.arraycopy(f, 0, proxyP, i * proxy, proxy);
            } else {
                int[] h = new int[proxy];
                halve(f, tile, h);
                System.arraycopy(h, 0, proxyP, i * proxy, proxy);
            }
        });

        // Coarse level: k-means on thumbnails over a subsample.
        int[] coarseIdx = sampleIndexes(n, Math.min(n, 60_000), random);
        int[] topCent = kmeans(lo, LO, coarseIdx, tops, 10, random, null, 0);

        int[] owner = new int[n];
        IntStream.range(0, n).parallel().forEach(i -> owner[i] = closest(lo, i * LO, topCent, tops, LO));
        int[] counts = new int[tops];
        for (int o : owner) {
            counts[o]++;
        }
        int[][] members = new int[tops][];
        for (int t = 0; t < tops; t++) {
            members[t] = new int[counts[t]];
        }
        int[] fill = new int[tops];
        for (int i = 0; i < n; i++) {
            members[owner[i]][fill[owner[i]]++] = i;
        }

        // Fine level: k-means on 8x8 proxies inside each coarse cluster; the glyph is the mean of
        // its members at full resolution.
        short[] leaf = new short[tops * leavesPerTop * full];
        long[] seeds = new long[tops];
        for (int t = 0; t < tops; t++) {
            seeds[t] = random.nextLong();
        }
        int cap = Math.max(leavesPerTop * 24, 1500);
        IntStream.range(0, tops).parallel().forEach(t -> {
            Random r = new Random(seeds[t]);
            int[] m = members[t];
            int[] cent;
            if (m.length == 0) {
                cent = new int[leavesPerTop * full];
                for (int j = 0; j < leavesPerTop; j++) {
                    System.arraycopy(fullP, r.nextInt(n) * full, cent, j * full, full);
                }
            } else {
                int[] idx = m.length > cap ? sampleFrom(m, cap, r) : m;
                cent = kmeans(proxyP, proxy, idx, leavesPerTop, 7, r, fullP, full);
            }
            for (int d = 0; d < leavesPerTop * full; d++) {
                leaf[t * leavesPerTop * full + d] = (short) cent[d];
            }
        });
        return new GlyphCodebook(tile, tops, leavesPerTop, leaf);
    }

    private static int[] sampleIndexes(int n, int k, Random r) {
        int[] all = new int[n];
        for (int i = 0; i < n; i++) {
            all[i] = i;
        }
        return k >= n ? all : sampleFrom(all, k, r);
    }

    private static int[] sampleFrom(int[] from, int k, Random r) {
        int[] copy = from.clone();
        for (int i = 0; i < k; i++) {
            int j = i + r.nextInt(copy.length - i);
            int tmp = copy[i];
            copy[i] = copy[j];
            copy[j] = tmp;
        }
        int[] out = new int[k];
        System.arraycopy(copy, 0, out, 0, k);
        return out;
    }

    private static int closest(int[] data, int off, int[] cent, int k, int dims) {
        int best = 0;
        int bestD = Integer.MAX_VALUE;
        for (int c = 0; c < k; c++) {
            int d = dist(data, off, cent, c * dims, dims);
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        return best;
    }

    /**
     * Lloyd k-means on {@code data}. If {@code outData} is given, the returned centroids are the means
     * of the final clusters in that (higher resolution) space instead.
     */
    private static int[] kmeans(int[] data, int dims, int[] idx, int k, int iterations, Random r,
                                int[] outData, int outDims) {
        int m = idx.length;
        int[] cent = new int[k * dims];
        for (int c = 0; c < k; c++) {
            System.arraycopy(data, idx[r.nextInt(m)] * dims, cent, c * dims, dims);
        }
        int[] assign = new int[m];
        for (int it = 0; it <= iterations; it++) {
            final int[] centNow = cent;
            if (m > 20_000) {
                IntStream.range(0, m).parallel().forEach(i -> assign[i] = closest(data, idx[i] * dims, centNow, k, dims));
            } else {
                for (int i = 0; i < m; i++) {
                    assign[i] = closest(data, idx[i] * dims, centNow, k, dims);
                }
            }
            if (it == iterations) {
                break;
            }
            cent = means(data, dims, idx, assign, k, r);
        }
        if (outData == null) {
            return cent;
        }
        return means(outData, outDims, idx, assign, k, r);
    }

    private static int[] means(int[] data, int dims, int[] idx, int[] assign, int k, Random r) {
        long[] sum = new long[k * dims];
        int[] cnt = new int[k];
        for (int i = 0; i < idx.length; i++) {
            int c = assign[i];
            cnt[c]++;
            int src = idx[i] * dims;
            int dst = c * dims;
            for (int d = 0; d < dims; d++) {
                sum[dst + d] += data[src + d];
            }
        }
        int[] out = new int[k * dims];
        for (int c = 0; c < k; c++) {
            if (cnt[c] == 0) {
                System.arraycopy(data, idx[r.nextInt(idx.length)] * dims, out, c * dims, dims);
            } else {
                for (int d = 0; d < dims; d++) {
                    out[c * dims + d] = (int) Math.round((double) sum[c * dims + d] / cnt[c]);
                }
            }
        }
        return out;
    }

    // -------------------------------------------------------- persistence

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
            out.writeInt(MAGIC);
            out.writeInt(tile);
            out.writeInt(tops);
            out.writeInt(leavesPerTop);
            for (short v : leaf) {
                out.writeShort(v);
            }
        }
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    public static GlyphCodebook load(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16))) {
            if (in.readInt() != MAGIC) {
                throw new IOException("Not a Cinema4k glyph dictionary (v2): " + file);
            }
            int tile = in.readInt();
            int tops = in.readInt();
            int leaves = in.readInt();
            short[] leaf = new short[tops * leaves * tile * tile * 3];
            for (int i = 0; i < leaf.length; i++) {
                leaf[i] = in.readShort();
            }
            return new GlyphCodebook(tile, tops, leaves, leaf);
        }
    }

    /**
     * The glyph sheet: tiles laid out {@code perRow} to a row, fully opaque (the font measures a
     * glyph's width from its last non-transparent column, so every column must be opaque).
     */
    public byte[] sheetPng(int perRow) throws IOException {
        int k = size();
        int rows = (k + perRow - 1) / perRow;
        BufferedImage img = new BufferedImage(perRow * tile, rows * tile, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < k; i++) {
            int gx = (i % perRow) * tile;
            int gy = (i / perRow) * tile;
            int o = i * full;
            for (int y = 0; y < tile; y++) {
                for (int x = 0; x < tile; x++, o += 3) {
                    img.setRGB(gx + x, gy + y, 0xFF000000 | toRgb(leaf[o], leaf[o + 1], leaf[o + 2]));
                }
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** Renders tile {@code code} into an RGB image at (x, y); for previews and tests. */
    public void draw(int code, int[] argbOut, int width, int x, int y) {
        int o = code * full;
        for (int ty = 0; ty < tile; ty++) {
            for (int tx = 0; tx < tile; tx++, o += 3) {
                argbOut[(y + ty) * width + x + tx] = toRgb(leaf[o], leaf[o + 1], leaf[o + 2]);
            }
        }
    }
}
