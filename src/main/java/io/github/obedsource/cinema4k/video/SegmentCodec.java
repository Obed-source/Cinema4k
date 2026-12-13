package io.github.obedsource.cinema4k.video;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Stores palette frames in one file per segment. Each segment is self-contained: its first frame
 * is stored against an all-zero reference, so seeking only needs to read one segment.
 *
 * <p>Layout: magic, width, height, frame count, then per frame a length and the deflated XOR
 * delta against the previous frame. Static scenes compress to almost nothing.
 */
public final class SegmentCodec {

    private static final int MAGIC = 0x43344B31; // "C4K1"

    private SegmentCodec() {
    }

    public static void write(Path file, int width, int height, byte[][] frames) throws IOException {
        Files.createDirectories(file.getParent());
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeInt(MAGIC);
            out.writeInt(width);
            out.writeInt(height);
            out.writeInt(frames.length);

            byte[] previous = new byte[width * height];
            for (byte[] frame : frames) {
                byte[] delta = new byte[frame.length];
                for (int i = 0; i < frame.length; i++) {
                    delta[i] = (byte) (frame[i] ^ previous[i]);
                }
                byte[] packed = deflate(delta);
                out.writeInt(packed.length);
                out.write(packed);
                previous = frame;
            }
        }
    }

    /** Reads every frame of a segment in order. Callers process frames as they arrive. */
    public static void read(Path file, FrameSink sink) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) {
                throw new IOException("Not a Cinema4k segment: " + file);
            }
            int width = in.readInt();
            int height = in.readInt();
            int count = in.readInt();
            byte[] previous = new byte[width * height];
            for (int f = 0; f < count; f++) {
                int length = in.readInt();
                byte[] packed = new byte[length];
                in.readFully(packed);
                byte[] delta = inflate(packed, width * height);
                byte[] frame = new byte[width * height];
                for (int i = 0; i < frame.length; i++) {
                    frame[i] = (byte) (delta[i] ^ previous[i]);
                }
                sink.accept(f, frame);
                previous = frame;
            }
        }
    }

    @FunctionalInterface
    public interface FrameSink {
        void accept(int index, byte[] frame) throws IOException;
    }

    private static byte[] deflate(byte[] input) {
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        deflater.setInput(input);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (!deflater.finished()) {
            int n = deflater.deflate(buffer);
            out.write(buffer, 0, n);
        }
        deflater.end();
        return out.toByteArray();
    }

    private static byte[] inflate(byte[] input, int expected) throws IOException {
        Inflater inflater = new Inflater();
        inflater.setInput(input);
        byte[] out = new byte[expected];
        try {
            int total = 0;
            while (total < expected) {
                int n = inflater.inflate(out, total, expected - total);
                if (n == 0 && (inflater.finished() || inflater.needsInput())) {
                    throw new EOFException("Truncated frame");
                }
                total += n;
            }
        } catch (java.util.zip.DataFormatException e) {
            throw new IOException("Corrupt frame", e);
        } finally {
            inflater.end();
        }
        return out;
    }
}
