package io.github.obedsource.cinema4k.playback;

import java.util.Optional;

import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

/**
 * Sends map patches with the same packet the server uses for map updates. Compiled against the
 * Mojang-mapped Paper 1.21.4 server jar; it is only loaded when {@link PatchSender#nmsOrNull()} succeeds.
 */
final class NmsMapSender implements PatchSender {

    @Override
    public void sendPatch(Player p, int mapId, int x, int y, int w, int h, byte[] data) {
        MapItemSavedData.MapPatch patch = new MapItemSavedData.MapPatch(x, y, w, h, data);
        ClientboundMapItemDataPacket packet = new ClientboundMapItemDataPacket(
                new MapId(mapId), (byte) 0, true, Optional.empty(), Optional.of(patch));
        ((CraftPlayer) p).getHandle().connection.send(packet);
    }
}
