package io.github.obedsource.cinema4k.video;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * Turns a downloaded video into the files a room plays from:
 * <ul>
 *   <li>{@code video/seg-NNNNN.c4k}: palette frames, one file per segment</li>
 *   <li>{@code audio/aNNNNN.ogg}: mono Ogg Vorbis audio, one file per segment (only when present)</li>
 *   <li>{@code manifest.properties}: geometry, fps and counts</li>
 * </ul>
 *
 * <p>ffmpeg does the decoding and scaling and streams raw RGB to stdout. This class dithers each
 * frame and writes it straight to disk, so memory use stays around one segment at a time.
 */
public final class VideoPipeline {

    public record Options(String ffmpeg, int width, int height, int fps, int segmentSeconds,
                          boolean crop, int maxSeconds) {
    }

    public record Result(int frames, int segments, double durationSeconds, boolean hasAudio) {
    }

    public Result process(Path input, Path outDir, Options o) throws IOException, InterruptedException {
        Path videoDir = outDir.resolve("video");
        Files.createDirectories(videoDir);

        int frameBytes = o.width() * o.height() * 3;
        int perSegment = o.fps() * o.segmentSeconds();
        String scale = o.crop()
                ? "scale=" + o.width() + ":" + o.height() + ":force_original_aspect_ratio=increase,crop="
                        + o.width() + ":" + o.height()
                : "scale=" + o.width() + ":" + o.height() + ":force_original_aspect_ratio=decrease,pad="
                        + o.width() + ":" + o.height() + ":(ow-iw)/2:(oh-ih)/2:black";
        String filter = scale + ",fps=" + o.fps() + ",format=rgb24";

        List<String> cmd = List.of(o.ffmpeg(), "-hide_banner", "-loglevel", "error",
                "-i", input.toString(), "-an", "-t", String.valueOf(o.maxSeconds()),
                "-vf", filter, "-f", "rawvideo", "-pix_fmt", "rgb24", "-");
        Process process = new ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();

        int frames = 0;
        int segments = 0;
        List<byte[]> batch = new ArrayList<>(perSegment);
        byte[] rgb = new byte[frameBytes];
        try (InputStream in = process.getInputStream()) {
            while (readFully(in, rgb)) {
                batch.add(MapDither.dither(rgb, o.width(), o.height()));
                frames++;
                if (batch.size() == perSegment) {
                    SegmentCodec.write(videoDir.resolve(segmentName(segments)), o.width(), o.height(),
                            batch.toArray(new byte[0][]));
                    segments++;
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) {
            SegmentCodec.write(videoDir.resolve(segmentName(segments)), o.width(), o.height(),
                    batch.toArray(new byte[0][]));
            segments++;
        }
        if (!process.waitFor(30, TimeUnit.MINUTES) || process.exitValue() != 0) {
            throw new IOException("ffmpeg failed to decode the video (exit " + process.exitValue() + ")");
        }

        boolean hasAudio = extractAudio(o, input, outDir.resolve("audio"));

        double duration = (double) frames / o.fps();
        Properties manifest = new Properties();
        manifest.setProperty("format", "c4k1");
        manifest.setProperty("width", String.valueOf(o.width()));
        manifest.setProperty("height", String.valueOf(o.height()));
        manifest.setProperty("fps", String.valueOf(o.fps()));
        manifest.setProperty("segment-seconds", String.valueOf(o.segmentSeconds()));
        manifest.setProperty("frames", String.valueOf(frames));
        manifest.setProperty("segments", String.valueOf(segments));
        manifest.setProperty("duration-seconds", String.valueOf(duration));
        manifest.setProperty("audio", String.valueOf(hasAudio));
        try (OutputStream out = Files.newOutputStream(outDir.resolve("manifest.properties"))) {
            manifest.store(out, "Cinema4k video manifest");
        }
        return new Result(frames, segments, duration, hasAudio);
    }

    /** Extracts mono Ogg Vorbis in fixed-length segments. Returns false when the source has no audio. */
    private boolean extractAudio(Options o, Path input, Path audioDir) throws IOException, InterruptedException {
        Files.createDirectories(audioDir);
        List<String> cmd = List.of(o.ffmpeg(), "-hide_banner", "-loglevel", "error",
                "-i", input.toString(), "-vn", "-ac", "1", "-c:a", "libvorbis", "-b:a", "64k",
                "-t", String.valueOf(o.maxSeconds()),
                "-f", "segment", "-segment_time", String.valueOf(o.segmentSeconds()),
                "-reset_timestamps", "1",
                audioDir.resolve("a%05d.ogg").toString());
        Process process = new ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!process.waitFor(30, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            return false;
        }
        return process.exitValue() == 0 && Files.exists(audioDir.resolve("a00000.ogg"));
    }

    static String segmentName(int index) {
        return String.format("seg-%05d.c4k", index);
    }

    /** Fills the buffer completely. Returns false at end of stream, including a partial last frame. */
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
