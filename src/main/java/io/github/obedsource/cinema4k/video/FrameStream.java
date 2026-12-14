package io.github.obedsource.cinema4k.video;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;

/**
 * Decodes a source video on demand: ffmpeg scales each frame to the screen size and writes raw RGB,
 * and this class dithers it into map palette indexes. Nothing is stored per frame.
 *
 * <p>Pause, seek and resume work by closing the stream and opening a new one at the target time.
 * ffmpeg seeks quickly with {@code -ss} before the input, so restarting at the nearest segment
 * boundary costs well under a second.
 */
public final class FrameStream implements AutoCloseable {

    private final Process process;
    private final InputStream in;
    private final int width;
    private final int height;
    private final boolean ordered;
    private final byte[] rgb;

    public FrameStream(String ffmpeg, Path input, double startSeconds, int width, int height,
                       int fps, boolean crop, boolean ordered) throws IOException {
        this.width = width;
        this.height = height;
        this.ordered = ordered;
        this.rgb = new byte[width * height * 3];
        List<String> cmd = List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-threads", "0",
                "-ss",String.format(java.util.Locale.ROOT, "%.3f", Math.max(0, startSeconds)),
                "-i", input.toString(), "-an",
                "-vf", VideoPipeline.filter(width, height, fps, crop),
                "-f", "rawvideo", "-pix_fmt", "rgb24", "-");
        this.process = new ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        this.in = process.getInputStream();
    }

    /**
     * Reads the next raw frame without converting it. Returns false at the end of the video.
     * Use this to skip frames cheaply when playback is behind the clock.
     */
    public boolean read() throws IOException {
        return VideoPipeline.readFully(in, rgb);
    }

    /** The raw RGB of the frame most recently read with {@link #read()}. Reused between reads. */
    public byte[] rgb() {
        return rgb;
    }

    /** Set for maps playback: the colour conversion keeps state (the previous frame) between frames. */
    private MapColorDither colorizer;

    public void setColorizer(MapColorDither colorizer) {
        this.colorizer = colorizer;
    }

    /** Converts the frame most recently read with {@link #read()} into palette indexes. */
    public byte[] dither() {
        if (colorizer != null) {
            return colorizer.dither(rgb, width, height);
        }
        return ordered
                ? MapDither.ditherOrdered(rgb, width, height)
                : MapDither.dither(rgb, width, height);
    }

    /** Next frame as palette indexes, or null at the end of the video. */
    public byte[] next() throws IOException {
        return read() ? dither() : null;
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    @Override
    public void close() {
        process.destroyForcibly();
    }
}
