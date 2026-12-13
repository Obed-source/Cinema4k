package io.github.obedsource.cinema4k.playback;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;

import io.netty.channel.Channel;
import io.netty.channel.WriteBufferWaterMark;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * The NMS side of the glyph screen. The text displays are real but unspawned Bukkit entities:
 * the Bukkit API configures them, and their synced data is read here and sent as packets. Nothing
 * is added to the world, and every packet is written straight to the player's Netty channel, so it
 * leaves at once from any thread (Paper would otherwise queue packets sent off the main thread).
 */
final class GlyphPackets {

    private GlyphPackets() {
    }

    static int id(TextDisplay display) {
        return handle(display).getId();
    }

    /** Spawn packet plus every non-default value (current text included). */
    static List<Object> spawn(TextDisplay display) {
        Entity e = handle(display);
        UUID uuid = e.getUUID();
        List<Object> out = new ArrayList<>(2);
        out.add(new ClientboundAddEntityPacket(e.getId(), uuid, e.getX(), e.getY(), e.getZ(),
                e.getXRot(), e.getYRot(), e.getType(), 0, Vec3.ZERO, e.getYRot()));
        List<SynchedEntityData.DataValue<?>> values = e.getEntityData().getNonDefaultValues();
        if (values != null && !values.isEmpty()) {
            out.add(new ClientboundSetEntityDataPacket(e.getId(), values));
        }
        return out;
    }

    /** Values changed since the last call (clears the dirty flags). Null when nothing changed. */
    static Object dirty(TextDisplay display) {
        Entity e = handle(display);
        List<SynchedEntityData.DataValue<?>> values = e.getEntityData().packDirty();
        return values == null || values.isEmpty() ? null : new ClientboundSetEntityDataPacket(e.getId(), values);
    }

    /**
     * Builds every packet type once without sending anything, so a server whose internals differ
     * fails here (and the room falls back to maps) instead of in the middle of a movie.
     */
    @SuppressWarnings("unchecked")
    static void probe(TextDisplay display, Player anyOnline) {
        List<Packet<? super ClientGamePacketListener>> list = new ArrayList<>();
        for (Object packet : spawn(display)) {
            list.add((Packet<? super ClientGamePacketListener>) packet);
        }
        list.add((Packet<? super ClientGamePacketListener>) remove(new int[] {id(display)}));
        new ClientboundBundlePacket(list);
        if (anyOnline != null) {
            channel(anyOnline).isWritable();
        }
    }

    static Object remove(int[] ids) {
        return new ClientboundRemoveEntitiesPacket(ids);
    }

    /** Writes packets as one bundle: the client applies all of them in the same frame. */
    @SuppressWarnings("unchecked")
    static void sendBundle(Player p, List<Object> packets) {
        if (packets.isEmpty()) {
            return;
        }
        List<Packet<? super ClientGamePacketListener>> list = new ArrayList<>(packets.size());
        for (Object packet : packets) {
            list.add((Packet<? super ClientGamePacketListener>) packet);
        }
        channel(p).writeAndFlush(new ClientboundBundlePacket(list));
    }

    static boolean ready(Player p) {
        Channel ch = channel(p);
        return ch.isActive() && ch.isWritable();
    }

    /**
     * Netty's default limit (64 KB) flips a channel to "not writable" after one large frame. Video
     * needs a few frames of room, so the limit is raised for players watching a screen.
     */
    static void widenWriteBuffer(Player p) {
        Channel ch = channel(p);
        WriteBufferWaterMark mark = ch.config().getWriteBufferWaterMark();
        if (mark.high() < 1024 * 1024) {
            ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(512 * 1024, 1024 * 1024));
        }
    }

    private static Entity handle(TextDisplay display) {
        return ((CraftEntity) display).getHandle();
    }

    private static Channel channel(Player p) {
        return ((CraftPlayer) p).getHandle().connection.connection.channel;
    }
}
