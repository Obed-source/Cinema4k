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
 * A dictionary of small full-colour tiles (8x8 RGB) learned from one video.
 *
 * <p>The tiles become glyphs of a resource-pack font. The client already has every tile, so a
 * frame travels as one character per tile instead of one byte per pixel. That is what lets the
 * picture reach 60 fps on a normal connection, in full colour and without dithering.
 *
 * <p>The dictionary is a two-level tree: {@code tops} coarse clusters, each with {@code leavesPerTop}
 * tiles. Search compares a 48-value thumbnail of the tile (4x4 cells of 2x2 pixels) to pick the
 * branch and the best candidates, then the full 192 values to pick the tile. That keeps encoding
 * fast enough to run live.
 */
public final class GlyphCodebook {

    public static final int TILE = 8;
    /** Values per tile: 8 x 8 pixels x RGB. */
    public static final int FULL = TILE * TILE * 3;
    /** Values per thumbnail: 4 x 4 cells x RGB. */
    public static final int LO = 4 * 4 * 3;

    private static final int MAGIC = 0x43344743; // "C4GC"

    private final int tops;
    private final int leavesPerTop;
    /** size() x FULL, 0..255. */
    private final int[] leaf;
    /** size() x LO. */
    private final int[] leafLo;
    /** tops x LO. */
    private final int[] topLo;

    private GlyphCodebook(int tops, int leavesPerTop, int[] leaf) {
        this.tops = tops;
        this.leavesPerTop = leavesPerTop;
        this.leaf = leaf;
        int k = tops * leavesPerTop;
        this.leafLo = new int[k * LO];
        int[] full = new int[FULL];
        int[] lo = new int[LO];
        for (int i = 0; i < k; i++) {
            System.arraycopy(leaf, i * FULL, full, 0, FULL);
            thumbnail(full, lo);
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

    // ------------------------------------------------------------------ tiles

    /** Copies the 8x8 tile at tile column {@code tx}, row {@code ty} of an RGB frame into {@code out}. */
    public static void extract(byte[] rgb, int width, int tx, int ty, int[] out) {
        int o = 0;
        int base = (ty * TILE * width + tx * TILE) * 3;
        for (int y = 0; y < TILE; y++) {
            int p = base + y * width * 3;
            for (int i = 0; i < TILE * 3; i++) {
                out[o++] = rgb[p + i] & 0xFF;
            }
        }
    }

    /** 4x4 grid of 2x2 averages of a full tile. */
    public static void thumbnail(int[] full, int[] lo) {
        int o = 0;
        for (int cy = 0; cy < 4; cy++) {
            for (int cx = 0; cx < 4; cx++) {
                int a = ((cy * 2) * TILE + cx * 2) * 3;
                int b = a + 3;
                int c = a + TILE * 3;
                int d = c + 3;
                for (int ch = 0; ch < 3; ch++) {
                    lo[o++] = (full[a + ch] + full[b + ch] + full[c + ch] + full[d + ch]) >> 2;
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

    /**
     * Index of the closest tile.
     *
     * @param beam how many coarse branches to search (1 is fastest, 2 is a little more accurate)
     */
    public int nearest(int[] full, int[] lo, int beam) {
        // 1. best coarse branches by thumbnail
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
        // 2. best 3 leaves by thumbnail inside those branches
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
        // 3. exact choice among the candidates
        int best = c0;
        int bestD = dist(full, 0, leaf, c0 * FULL, FULL);
        if (c1 >= 0) {
            int d = dist(full, 0, leaf, c1 * FULL, FULL);
            if (d < bestD) {
                bestD = d;
                best = c1;
            }
        }
        if (c2 >= 0) {
            int d = dist(full, 0, leaf, c2 * FULL, FULL);
            if (d < bestD) {
                best = c2;
            }
        }
        return best;
    }

    // --------------------------------------------------------------- training

    /**
     * Learns a dictionary from sample tiles.
     *
     * @param samples      n x FULL values, 0..255
     * @param n            number of sample tiles
     * @param tops         coarse clusters (for example 64)
     * @param leavesPerTop tiles per coarse cluster (for example 64); tops * leavesPerTop is the glyph count
     */
    public static GlyphCodebook train(byte[] samples, int n, int tops, int leavesPerTop, long seed) {
        if (n <= 0) {
            throw new IllegalArgumentException("No sample tiles to learn from.");
        }
        Random random = new Random(seed);

        // Thumbnails of every sample: the coarse level is trained and searched on them.
        int[] lo = new int[n * LO];
        IntStream.range(0, n).parallel().forEach(i -> {
            int[] full = new int[FULL];
            int[] l = new int[LO];
            for (int d = 0; d < FULL; d++) {
                full[d] = samples[i * FULL + d] & 0xFF;
            }
            thumbnail(full, l);
            System.arraycopy(l, 0, lo, i * LO, LO);
        });

        // Coarse level: k-means on thumbnails over a subsample.
        int coarseN = Math.min(n, 60_000);
        int[] coarseIdx = sampleIndexes(n, coarseN, random);
        int[] topCent = kmeans(lo, LO, coarseIdx, tops, 10, random);

        // Assign every sample to its coarse cluster.
        int[] owner = new int[n];
        IntStream.range(0, n).parallel().forEach(i -> owner[i] = closest(lo, i * LO, topCent, tops, LO));

        // Fine level: k-means on full tiles inside each coarse cluster.
        int[] full = new int[n * FULL];
        for (int i = 0; i < n * FULL; i++) {
            full[i] = samples[i] & 0xFF;
        }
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

        int[] leaf = new int[tops * leavesPerTop * FULL];
        long[] seeds = new long[tops];
        for (int t = 0; t < tops; t++) {
            seeds[t] = random.nextLong();
        }
        IntStream.range(0, tops).parallel().forEach(t -> {
            Random r = new Random(seeds[t]);
            int[] m = members[t];
            int[] cent;
            if (m.length == 0) {
                // Empty branch: borrow random samples so every glyph is a real tile.
                cent = new int[leavesPerTop * FULL];
                for (int j = 0; j < leavesPerTop; j++) {
                    System.arraycopy(full, r.nextInt(n) * FULL, cent, j * FULL, FULL);
                }
            } else {
                int[] idx = m.length > 20_000 ? sampleFrom(m, 20_000, r) : m;
                cent = kmeans(full, FULL, idx, leavesPerTop, 8, r);
            }
            System.arraycopy(cent, 0, leaf, t * leavesPerTop * FULL, leavesPerTop * FULL);
        });
        return new GlyphCodebook(tops, leavesPerTop, leaf);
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

    /** Plain Lloyd k-means. Returns k x dims centroids (rounded ints). Empty clusters are re-seeded. */
    private static int[] kmeans(int[] data, int dims, int[] idx, int k, int iterations, Random r) {
        int m = idx.length;
        int[] cent = new int[k * dims];
        for (int c = 0; c < k; c++) {
            System.arraycopy(data, idx[r.nextInt(m)] * dims, cent, c * dims, dims);
        }
        int[] assign = new int[m];
        for (int it = 0; it < iterations; it++) {
            final int[] centNow = cent;
            IntStream.range(0, m).parallel().forEach(i -> assign[i] = closest(data, idx[i] * dims, centNow, k, dims));
            long[] sum = new long[k * dims];
            int[] cnt = new int[k];
            for (int i = 0; i < m; i++) {
                int c = assign[i];
                cnt[c]++;
                int src = idx[i] * dims;
                int dst = c * dims;
                for (int d = 0; d < dims; d++) {
                    sum[dst + d] += data[src + d];
                }
            }
            int[] next = new int[k * dims];
            for (int c = 0; c < k; c++) {
                if (cnt[c] == 0) {
                    System.arraycopy(data, idx[r.nextInt(m)] * dims, next, c * dims, dims);
                } else {
                    for (int d = 0; d < dims; d++) {
                        next[c * dims + d] = (int) ((sum[c * dims + d] + cnt[c] / 2) / cnt[c]);
                    }
                }
            }
            cent = next;
        }
        return cent;
    }

    // ------------------------------------------------------------ persistence

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeInt(MAGIC);
            out.writeInt(TILE);
            out.writeInt(tops);
            out.writeInt(leavesPerTop);
            for (int v : leaf) {
                out.writeByte(v);
            }
        }
    }

    public static GlyphCodebook load(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC || in.readInt() != TILE) {
                throw new IOException("Not a Cinema4k glyph codebook: " + file);
            }
            int tops = in.readInt();
            int leaves = in.readInt();
            int[] leaf = new int[tops * leaves * FULL];
            for (int i = 0; i < leaf.length; i++) {
                leaf[i] = in.readUnsignedByte();
            }
            return new GlyphCodebook(tops, leaves, leaf);
        }
    }

    /**
     * The glyph sheet: tiles laid out {@code perRow} to a row, fully opaque (the font measures a
     * glyph's width from its last non-transparent column, so every column must be opaque).
     */
    public byte[] sheetPng(int perRow) throws IOException {
        int k = size();
        int rows = (k + perRow - 1) / perRow;
        BufferedImage img = new BufferedImage(perRow * TILE, rows * TILE, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < k; i++) {
            int gx = (i % perRow) * TILE;
            int gy = (i / perRow) * TILE;
            int o = i * FULL;
            for (int y = 0; y < TILE; y++) {
                for (int x = 0; x < TILE; x++) {
                    int r = leaf[o++];
                    int g = leaf[o++];
                    int b = leaf[o++];
                    img.setRGB(gx + x, gy + y, 0xFF000000 | (r << 16) | (g << 8) | b);
                }
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}
