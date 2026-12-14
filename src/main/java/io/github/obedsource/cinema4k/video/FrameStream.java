package io.github.obedsource.cinema4k.video;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Decodes a source video on demand: ffmpeg scales each frame to the screen size and writes raw RGB,
 * and this class dithers it into map palette indexes. Nothing is stored per frame.
 *
 * <p><b>Read-ahead.</b> A reader thread pulls frames from ffmpeg into a few reusable buffers while the
 * playback thread dithers and sends the previous one, so reading and converting overlap.
 *
 * <p><b>Transport.</b> By default ffmpeg sends frames over a local TCP connection instead of its
 * standard output. On Windows a process pipe moves a large frame many times slower than loopback TCP
 * (a 6 MB frame took about 60 ms through the pipe), which alone kept big walls below real time.
 *
 * <p>Pause, seek and resume work by closing the stream and opening a new one at the target time.
 */
public final class FrameStream implements AutoCloseable {

    /** How frames travel from ffmpeg to the plugin. */
    public enum Transport { TCP, PIPE }

    private static final int BUFFERS = 4;

    private final Process process;
    private final ServerSocket server;
    private final int width;
    private final int height;
    private final boolean ordered;
    private final int fps;
    private final double startSeconds;

    private final BlockingQueue<byte[]> free = new ArrayBlockingQueue<>(BUFFERS);
    private final BlockingQueue<byte[]> filled = new ArrayBlockingQueue<>(BUFFERS);
    private static final byte[] END = new byte[0];
    private final Thread reader;
    private volatile boolean closed;
    private volatile IOException failure;

    private byte[] rgb;
    private boolean ended;
    /** Frames taken from the stream so far (the current frame's index is framesRead - 1). */
    private long framesRead;

    public FrameStream(String ffmpeg, Path input, double startSeconds, int width, int height,
                       int fps, boolean crop, boolean ordered) throws IOException {
        this(ffmpeg, input, startSeconds, width, height, fps, crop, ordered, Transport.TCP);
    }

    public FrameStream(String ffmpeg, Path input, double startSeconds, int width, int height,
                       int fps, boolean crop, boolean ordered, Transport transport) throws IOException {
        this.width = width;
        this.height = height;
        this.ordered = ordered;
        this.fps = fps;
        this.startSeconds = Math.max(0, startSeconds);
        for (int i = 0; i < BUFFERS; i++) {
            free.add(new byte[width * height * 3]);
        }
        String output;
        if (transport == Transport.TCP) {
            server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            server.setReceiveBufferSize(8 * 1024 * 1024);
            server.setSoTimeout(250);
            output = "tcp://127.0.0.1:" + server.getLocalPort();
        } else {
            server = null;
            output = "-";
        }
        List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-threads", "0",
                "-ss", String.format(java.util.Locale.ROOT, "%.3f", this.startSeconds),
                "-i", input.toString(), "-an",
                "-vf", VideoPipeline.filter(width, height, fps, crop),
                "-f", "rawvideo", "-pix_fmt", "rgb24", output));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
        if (server != null) {
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        }
        this.process = pb.start();
        this.reader = new Thread(this::readLoop, "Cinema4k-Reader");
        this.reader.setDaemon(true);
        this.reader.setPriority(Thread.MAX_PRIORITY);
        this.reader.start();
    }

    private void readLoop() {
        Socket socket = null;
        try {
            InputStream in;
            if (server != null) {
                // Wait for ffmpeg to connect, but stop early if it exits (bad file, bad codec).
                long deadline = System.nanoTime() + 20_000_000_000L;
                while (socket == null) {
                    try {
                        socket = server.accept();
                    } catch (SocketTimeoutException e) {
                        if (!process.isAlive()) {
                            throw new IOException("ffmpeg exited before sending frames (code " + process.exitValue() + ")");
                        }
                        if (System.nanoTime() > deadline) {
                            throw new IOException("ffmpeg did not connect for frames within 20 s", e);
                        }
                    }
                }
                socket.setReceiveBufferSize(8 * 1024 * 1024);
                in = socket.getInputStream();
            } else {
                in = process.getInputStream();
            }
            while (!closed) {
                byte[] buf = free.take();
                if (!VideoPipeline.readFully(in, buf)) {
                    break;
                }
                filled.put(buf);
            }
        } catch (IOException e) {
            if (!closed) {
                failure = e;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // closing
                }
            }
            filled.offer(END);
        }
    }

    /**
     * Moves to the next frame. Returns false at the end of the video. Blocks until ffmpeg has the
     * frame; frames read ahead are returned at once.
     */
    public boolean read() throws IOException {
        if (ended) {
            return false;
        }
        byte[] next;
        try {
            next = filled.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (next == END) {
            ended = true;
            if (failure != null) {
                throw failure;
            }
            return false;
        }
        if (rgb != null) {
            free.offer(rgb);
        }
        rgb = next;
        framesRead++;
        return true;
    }

    /** True when the next frame is already decoded, so {@link #read()} will not wait. */
    public boolean hasReadyFrame() {
        byte[] head = filled.peek();
        return head != null && head != END;
    }

    /** Index of the current frame from the start of this stream. */
    public long frameIndex() {
        return framesRead - 1;
    }

    /** Video time of the current frame, in seconds from the start of the film. */
    public double frameTime() {
        return startSeconds + Math.max(0, framesRead - 1) / (double) fps;
    }

    public int fps() {
        return fps;
    }

    public double startSeconds() {
        return startSeconds;
    }

    /** The raw RGB of the current frame. Valid until the next {@link #read()}. */
    public byte[] rgb() {
        return rgb;
    }

    /** Set for maps playback: the colour conversion keeps state (the previous frame) between frames. */
    private MapColorDither colorizer;

    public void setColorizer(MapColorDither colorizer) {
        this.colorizer = colorizer;
    }

    public MapColorDither colorizer() {
        return colorizer;
    }

    /** Converts the current frame into palette indexes. */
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
        closed = true;
        process.destroyForcibly();
        reader.interrupt();
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
                // closing
            }
        }
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
