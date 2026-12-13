package io.github.obedsource.cinema4k.video.glyph;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Learns a tile dictionary straight from the source file, for the whole video or one scene.
 *
 * <p>Only keyframes are decoded ({@code -skip_frame nokey}), so sampling is fast. Tiles are kept with
 * reservoir sampling, so memory stays fixed whatever the length.
 */
public final class GlyphTrainer {

    private GlyphTrainer() {
    }

    /**
     * @param tile       glyph texture size in pixels (8 or 16)
     * @param maxSamples tiles kept for training
     */
    public record Settings(String ffmpeg, int width, int height, int tile, String scaleFilter,
                           int tops, int leavesPerTop, int maxSamples) {
    }

    /**
     * @param startSeconds  where the scene starts
     * @param lengthSeconds scene length, or a negative value for "to the end"
     */
    public static GlyphCodebook train(Path source, Settings s, double startSeconds, double lengthSeconds,
                                      String label, Logger log) throws IOException, InterruptedException {
        int tile = s.tile();
        int full = tile * tile * 3;
        int tilesX = s.width() / tile;
        int tilesY = s.height() / tile;
        byte[] reservoir = new byte[s.maxSamples() * full];
        Random random = new Random(0x4B1D ^ Double.doubleToLongBits(startSeconds));
        long seen = 0;
        int frames = 0;

        // Keyframes first; short or keyframe-poor scenes fall back to 2 frames per second.
        for (boolean keyframesOnly : new boolean[] {true, false}) {
            List<String> cmd = command(s, source, keyframesOnly, startSeconds, lengthSeconds);
            Process process = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            byte[] rgb = new byte[s.width() * s.height() * 3];
            try (InputStream in = process.getInputStream()) {
                while (readFully(in, rgb)) {
                    frames++;
                    for (int ty = 0; ty < tilesY; ty++) {
                        for (int tx = 0; tx < tilesX; tx++) {
                            long slot = seen < s.maxSamples() ? seen : (long) (random.nextDouble() * (seen + 1));
                            seen++;
                            if (slot < s.maxSamples()) {
                                int o = (int) slot * full;
                                int base = (ty * tile * s.width() + tx * tile) * 3;
                                for (int y = 0; y < tile; y++) {
                                    System.arraycopy(rgb, base + y * s.width() * 3, reservoir, o + y * tile * 3, tile * 3);
                                }
                            }
                        }
                    }
                }
            } finally {
                if (!process.waitFor(10, TimeUnit.MINUTES)) {
                    process.destroyForcibly();
                }
            }
            if (frames >= 30) {
                break;
            }
        }
        int n = (int) Math.min(seen, s.maxSamples());
        long start = System.nanoTime();
        GlyphCodebook book = GlyphCodebook.train(reservoir, n, tile, s.tops(), s.leavesPerTop(), 42L);
        log.info("Cinema4k glyphs: " + label + ": " + book.size() + " tiles of " + tile + "x" + tile + " px from "
                + n + " samples (" + frames + " frames) in " + (System.nanoTime() - start) / 1_000_000L + " ms.");
        return book;
    }

    private static List<String> command(Settings s, Path source, boolean keyframesOnly,
                                        double startSeconds, double lengthSeconds) {
        List<String> cmd = new ArrayList<>(List.of(s.ffmpeg(), "-hide_banner", "-loglevel", "error", "-threads", "0"));
        if (keyframesOnly) {
            cmd.addAll(List.of("-skip_frame", "nokey"));
        }
        if (startSeconds > 0) {
            cmd.addAll(List.of("-ss", String.format(Locale.ROOT, "%.3f", startSeconds)));
        }
        if (lengthSeconds > 0) {
            cmd.addAll(List.of("-t", String.format(Locale.ROOT, "%.3f", lengthSeconds)));
        }
        cmd.addAll(List.of("-i", source.toString(), "-an",
                "-vf", s.scaleFilter() + (keyframesOnly ? "" : ",fps=2") + ",format=rgb24",
                "-vsync", "0",
                "-f", "rawvideo", "-pix_fmt", "rgb24", "-"));
        return cmd;
    }

    static boolean readFully(InputStream in, byte[] buffer) throws IOException {
        int off = 0;
        while (off < buffer.length) {
            int n = in.read(buffer, off, buffer.length - off);
            if (n < 0) {
                return false;
            }
            off += n;
        }
        return true;
    }
}
