package io.github.obedsource.cinema4k.playback;

import org.bukkit.entity.Player;

/**
 * Sends a rectangle of one map's pixels straight to one player. The NMS implementation can be
 * called from any thread; the Bukkit fallback in {@link PlaybackService} runs on the main thread.
 */
public interface PatchSender {

    void sendPatch(Player p, int mapId, int x, int y, int w, int h, byte[] data);

    /** The NMS sender, or null when this server does not expose Mojang-mapped Paper classes. */
    static PatchSender nmsOrNull() {
        try {
            Class.forName("net.minecraft.network.protocol.game.ClientboundMapItemDataPacket");
            return new NmsMapSender();
        } catch (Throwable t) {
            return null;
        }
    }
}
