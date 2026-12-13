package io.github.obedsource.cinema4k.playback;

/**
 * The latest decoded frame of a room, shared between the decoding thread (one writer) and
 * the main thread (map renderers read it). Each publish creates a new snapshot, so readers
 * never see a half-written frame.
 */
public final class FrameBuffer {

    public record Snapshot(int version, byte[] pixels) {
    }

    private volatile Snapshot latest;
    private int version;

    /** Single writer only: the decoding thread. */
    public void publish(byte[] pixels) {
        version++;
        latest = new Snapshot(version, pixels);
    }

    public Snapshot latest() {
        return latest;
    }
}
