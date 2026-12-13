package io.github.obedsource.cinema4k.video.glyph;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Learns a video's tile dictionary straight from its source file.
 *
 * <p>Only keyframes are decoded ({@code -skip_frame nokey}), so even a two-hour film is sampled
 * from start to end in well under a minute. Tiles are kept with reservoir sampling, so memory stays
 * fixed whatever the length.
 */
public final class GlyphTrainer {

    private GlyphTrainer() {
    }

    public record Settings(String ffmpeg, int width, int height, String scaleFilter,
                           int tops, int leavesPerTop, int maxSamples) {
    }

    public static GlyphCodebook train(Path source, Settings s, Logger log) throws IOException, InterruptedException {
        int tilesX = s.width() / GlyphCodebook.TILE;
        int tilesY = s.height() / GlyphCodebook.TILE;
        byte[] reservoir = new byte[s.maxSamples() * GlyphCodebook.FULL];
        Random random = new Random(0x4B1D);
        long seen = 0;
        int frames = 0;

        // Keyframes first; short or keyframe-poor sources fall back to 2 frames per second.
        List<List<String>> attempts = List.of(
                command(s, source, true),
                command(s, source, false));
        for (List<String> cmd : attempts) {
            Process process = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            byte[] rgb = new byte[s.width() * s.height() * 3];
            int[] tile = new int[GlyphCodebook.FULL];
            try (InputStream in = process.getInputStream()) {
                while (readFully(in, rgb)) {
                    frames++;
                    for (int ty = 0; ty < tilesY; ty++) {
                        for (int tx = 0; tx < tilesX; tx++) {
                            long slot = seen < s.maxSamples() ? seen : (long) (random.nextDouble() * (seen + 1));
                            seen++;
                            if (slot < s.maxSamples()) {
                                GlyphCodebook.extract(rgb, s.width(), tx, ty, tile);
                                int o = (int) slot * GlyphCodebook.FULL;
                                for (int i = 0; i < GlyphCodebook.FULL; i++) {
                                    reservoir[o + i] = (byte) tile[i];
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
        log.info("Cinema4k glyphs: learning " + (s.tops() * s.leavesPerTop()) + " tiles from " + n
                + " samples (" + frames + " frames).");
        long start = System.nanoTime();
        GlyphCodebook book = GlyphCodebook.train(reservoir, n, s.tops(), s.leavesPerTop(), 42L);
        log.info("Cinema4k glyphs: dictionary ready in " + (System.nanoTime() - start) / 1_000_000L + " ms.");
        return book;
    }

    private static List<String> command(Settings s, Path source, boolean keyframesOnly) {
        List<String> cmd = new ArrayList<>(List.of(s.ffmpeg(), "-hide_banner", "-loglevel", "error", "-threads", "0"));
        if (keyframesOnly) {
            cmd.addAll(List.of("-skip_frame", "nokey"));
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
