package io.github.obedsource.cinema4k.playback;

/**
 * The latest decoded frame of a room, shared between the decoding thread (one writer) and
 * the main thread (the wall reads it). Each publish creates a new snapshot, so readers never
 * see a half-written frame.
 *
 * <p>{@code changed[i]} says whether tile {@code i} differs from the previous published frame.
 * The decoder computes it off the main thread, so the main thread only draws the tiles that moved.
 */
public final class FrameBuffer {

    public record Snapshot(int version, byte[] pixels, boolean[] changed) {
    }

    private volatile Snapshot latest;
    private int version;

    /** Single writer only: the decoding thread. */
    public void publish(byte[] pixels, boolean[] changed) {
        version++;
        latest = new Snapshot(version, pixels, changed);
    }

    public Snapshot latest() {
        return latest;
    }
}
