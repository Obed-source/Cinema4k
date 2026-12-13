package io.github.obedsource.cinema4k.video.glyph;

import java.util.concurrent.ForkJoinPool;
import java.util.stream.IntStream;

/**
 * Turns RGB frames into tile indexes, one per 8x8 tile, row by row.
 *
 * <p>A tile whose thumbnail barely moved since it was last encoded keeps its old index without a
 * search. Static parts of the picture therefore cost nothing, and they stop shimmering. Rows are
 * encoded in parallel.
 */
public final class GlyphEncoder {

    private final GlyphCodebook book;
    private final int cols;
    private final int rows;
    private final int width;
    private final int beam;
    private final int skipThreshold;
    private final ForkJoinPool pool;

    private final int[] codes;
    private final int[] lastLo;
    private boolean first = true;

    /**
     * @param cols          tiles across (frame width = cols * 8)
     * @param rows          tiles down (frame height = rows * 8)
     * @param skipThreshold squared thumbnail distance under which a tile is left as it was
     * @param threads       encoding threads
     */
    public GlyphEncoder(GlyphCodebook book, int cols, int rows, int beam, int skipThreshold, int threads) {
        this.book = book;
        this.cols = cols;
        this.rows = rows;
        this.width = cols * GlyphCodebook.TILE;
        this.beam = Math.max(1, Math.min(2, beam));
        this.skipThreshold = skipThreshold;
        this.pool = new ForkJoinPool(Math.max(1, threads));
        this.codes = new int[cols * rows];
        this.lastLo = new int[cols * rows * GlyphCodebook.LO];
    }

    public int cols() {
        return cols;
    }

    public int rows() {
        return rows;
    }

    /** Current tile indexes, row-major. Do not modify. */
    public int[] codes() {
        return codes;
    }

    /** Encodes a frame. Returns which rows changed (all rows on the first frame). */
    public boolean[] encode(byte[] rgb) {
        boolean[] changed = new boolean[rows];
        boolean all = first;
        first = false;
        try {
            pool.submit(() -> IntStream.range(0, rows).parallel().forEach(ty -> {
                int[] full = new int[GlyphCodebook.FULL];
                int[] lo = new int[GlyphCodebook.LO];
                boolean rowChanged = all;
                for (int tx = 0; tx < cols; tx++) {
                    int t = ty * cols + tx;
                    GlyphCodebook.extract(rgb, width, tx, ty, full);
                    GlyphCodebook.thumbnail(full, lo);
                    int base = t * GlyphCodebook.LO;
                    if (!all && GlyphCodebook.dist(lo, 0, lastLo, base, GlyphCodebook.LO) <= skipThreshold) {
                        continue;
                    }
                    int code = book.nearest(full, lo, beam);
                    System.arraycopy(lo, 0, lastLo, base, GlyphCodebook.LO);
                    if (code != codes[t]) {
                        codes[t] = code;
                        rowChanged = true;
                    }
                }
                changed[ty] = rowChanged;
            })).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
        return changed;
    }

    public String rowText(int ty) {
        return GlyphFont.row(codes, ty * cols, cols);
    }

    public void close() {
        pool.shutdownNow();
    }
}
