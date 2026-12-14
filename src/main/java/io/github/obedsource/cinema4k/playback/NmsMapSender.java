package io.github.obedsource.cinema4k.playback;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import io.netty.channel.Channel;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

/**
 * Map patches through NMS. Compiled against the Mojang-mapped Paper 1.21.4 server jar; it is only
 * loaded when {@link PatchSender#nmsOrNull()} succeeds.
 *
 * <p>Packets are written straight to the Netty channel, as vanilla does. Going through
 * {@code connection.send} from a non-main thread would queue them in Paper's pending actions,
 * which only the main thread flushes.
 */
final class NmsMapSender implements PatchSender {

    @Override
    public Object patch(int mapId, int x, int y, int w, int h, byte[] data) {
        return new ClientboundMapItemDataPacket(new MapId(mapId), (byte) 0, true,
                Optional.empty(), Optional.of(new MapItemSavedData.MapPatch(x, y, w, h, data)));
    }

    @Override
    @SuppressWarnings("unchecked")
    public void sendFrame(Player p, List<Object> packets) {
        List<Packet<? super ClientGamePacketListener>> list = new ArrayList<>(packets.size());
        for (Object packet : packets) {
            list.add((Packet<? super ClientGamePacketListener>) packet);
        }
        channel(p).writeAndFlush(new ClientboundBundlePacket(list));
    }

    @Override
    public boolean ready(Player p) {
        Channel channel = channel(p);
        // Netty's default limit (64 KB) is smaller than one frame of a wall, so a single frame made
        // the channel "not writable" and the next frames were skipped. Give video a few frames of room.
        if (channel.config().getWriteBufferWaterMark().high() < 1024 * 1024) {
            channel.config().setWriteBufferWaterMark(new io.netty.channel.WriteBufferWaterMark(512 * 1024, 1024 * 1024));
        }
        return channel.isActive() && channel.isWritable();
    }

    @Override
    public long pendingBytes(Player p) {
        Channel channel = channel(p);
        if (!channel.isActive()) {
            return 0;
        }
        long high = channel.config().getWriteBufferWaterMark().high();
        return channel.isWritable()
                ? Math.max(0, high - channel.bytesBeforeUnwritable())
                : high + channel.bytesBeforeWritable();
    }

    private static Channel channel(Player p) {
        return ((CraftPlayer) p).getHandle().connection.connection.channel;
    }
}
