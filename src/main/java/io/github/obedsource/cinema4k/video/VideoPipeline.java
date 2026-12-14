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
                          boolean crop, int maxSeconds, boolean ordered) {
    }

    public record Result(int frames, int segments, double durationSeconds, boolean hasAudio) {
    }

    /** ffmpeg filter that fits the source into the screen size and sets the frame rate. */
    static String filter(int width, int height, int fps, boolean crop) {
        return scaleFilter(width, height, crop) + ",fps=" + fps + ",format=rgb24";
    }

    /**
     * The source's average frame rate from ffprobe (next to ffmpeg), or -1 if it cannot be read.
     */
    public static double probeFrameRate(String ffmpegPath, Path source) {
        Path ff = Path.of(ffmpegPath);
        String name = ff.getFileName().toString().replace("ffmpeg", "ffprobe");
        String ffprobe = ff.getParent() == null ? name : ff.getParent().resolve(name).toString();
        try {
            Process p = new ProcessBuilder(ffprobe, "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=avg_frame_rate", "-of", "csv=p=0", source.toString())
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return -1;
            }
            String first = out.lines().findFirst().orElse("").trim();
            String[] parts = first.split("/");
            double value = parts.length == 2
                    ? Double.parseDouble(parts[0]) / Double.parseDouble(parts[1])
                    : Double.parseDouble(first);
            return Double.isFinite(value) && value > 0 ? value : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /** Fits the source into width x height: crop to fill, or letterbox with black bars. */
    public static String scaleFilter(int width, int height, boolean crop) {
        return crop
                ? "scale=" + width + ":" + height + ":force_original_aspect_ratio=increase,crop="
                        + width + ":" + height
                : "scale=" + width + ":" + height + ":force_original_aspect_ratio=decrease,pad="
                        + width + ":" + height + ":(ow-iw)/2:(oh-ih)/2:black";
    }

    /**
     * Prepares a source for playback without storing frames. Writes the mono Ogg audio segments
     * and a manifest. Video frames are decoded from the source when a room plays.
     */
    public Result prepare(Path input, Path outDir, Options o) throws IOException, InterruptedException {
        Files.createDirectories(outDir);
        boolean hasAudio = extractAudio(o, input, outDir.resolve("audio"));
        int audioSegments = hasAudio ? countSegments(outDir.resolve("audio")) : 0;
        if (hasAudio) {
            extractFullAudio(o, input, outDir.resolve("audio").resolve("full.ogg"));
        }

        Properties manifest = new Properties();
        manifest.setProperty("format", "c4k2-source");
        manifest.setProperty("source", input.toAbsolutePath().toString());
        manifest.setProperty("width", String.valueOf(o.width()));
        manifest.setProperty("height", String.valueOf(o.height()));
        manifest.setProperty("fps", String.valueOf(o.fps()));
        manifest.setProperty("segment-seconds", String.valueOf(o.segmentSeconds()));
        manifest.setProperty("max-seconds", String.valueOf(o.maxSeconds()));
        manifest.setProperty("crop", String.valueOf(o.crop()));
        manifest.setProperty("ordered", String.valueOf(o.ordered()));
        manifest.setProperty("audio", String.valueOf(hasAudio));
        manifest.setProperty("audio-segments", String.valueOf(audioSegments));
        try (OutputStream out = Files.newOutputStream(outDir.resolve("manifest.properties"))) {
            manifest.store(out, "Cinema4k playback manifest");
        }
        return new Result(0, audioSegments, 0, hasAudio);
    }

    private static int countSegments(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            return (int) files.filter(p -> p.getFileName().toString().endsWith(".ogg")).count();
        }
    }

    /** Frame-by-frame conversion to stored segments. Kept for benchmarks; playback does not use it. */
    public Result process(Path input, Path outDir, Options o) throws IOException, InterruptedException {
        Path videoDir = outDir.resolve("video");
        Files.createDirectories(videoDir);

        int frameBytes = o.width() * o.height() * 3;
        int perSegment = o.fps() * o.segmentSeconds();
        String filter = filter(o.width(), o.height(), o.fps(), o.crop());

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
                batch.add(o.ordered()
                        ? MapDither.ditherOrdered(rgb, o.width(), o.height())
                        : MapDither.dither(rgb, o.width(), o.height()));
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

    /** One continuous mono Ogg file, used for playback. The segments remain for future seeking. */
    private static void extractFullAudio(Options o, Path input, Path target) throws IOException, InterruptedException {
        List<String> cmd = List.of(o.ffmpeg(), "-hide_banner", "-loglevel", "error", "-y",
                "-i", input.toString(), "-vn", "-ac", "1", "-c:a", "libvorbis", "-b:a", "64k",
                "-t", String.valueOf(o.maxSeconds()), target.toString());
        Process process = new ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!process.waitFor(30, TimeUnit.MINUTES) || process.exitValue() != 0) {
            throw new IOException("Could not build the playback audio file.");
        }
    }

    static String segmentName(int index) {
        return String.format("seg-%05d.c4k", index);
    }

    private static final int READ_PIECE = 64 * 1024;

    /**
     * Fills the buffer completely. Returns false at end of stream, including a partial last frame.
     * Reads in 64 KB pieces: on Windows, one read of a whole 6 MB frame from a process pipe takes about
     * 60 ms, while 64 KB pieces take about 5 ms.
     */
    static boolean readFully(InputStream in, byte[] buffer) throws IOException {
        int off = 0;
        while (off < buffer.length) {
            int n = in.read(buffer, off, Math.min(READ_PIECE, buffer.length - off));
            if (n < 0) {
                return false;
            }
            off += n;
        }
        return true;
    }
}
