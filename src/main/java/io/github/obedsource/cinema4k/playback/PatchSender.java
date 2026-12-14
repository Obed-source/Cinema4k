package io.github.obedsource.cinema4k.playback;

import java.util.List;

import org.bukkit.entity.Player;

/**
 * Sends map patches to players. The NMS implementation bundles all patches of a frame into one
 * packet, so the client applies the whole frame at once instead of a half-arrived frame.
 */
public interface PatchSender {

    /** Builds one patch packet without sending it. */
    Object patch(int mapId, int x, int y, int w, int h, byte[] data);

    /** Sends every patch of one frame as a single bundle. */
    void sendFrame(Player p, List<Object> packets);

    /** False while the player's connection still has unsent data queued. Skip frames for them. */
    boolean ready(Player p);

    /** Bytes still waiting to leave the server on the player's connection (0 when unknown). */
    default long pendingBytes(Player p) {
        return 0;
    }

    /** The NMS sender, or null when this server does not expose Mojang-mapped Paper classes. */
    static PatchSender nmsOrNull() {
        try {
            Class.forName("net.minecraft.network.protocol.game.ClientboundBundlePacket");
            return new NmsMapSender();
        } catch (Throwable t) {
            return null;
        }
    }
}
