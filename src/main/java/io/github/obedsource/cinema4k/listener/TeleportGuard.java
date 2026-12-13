package io.github.obedsource.cinema4k.listener;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.room.RoomSessions;

/**
 * Blocks every teleport away from a room, regardless of source: vanilla commands, ender pearls,
 * chorus fruit, portals, and other plugins. Nobody is exempt, including operators.
 *
 * <p>The plugin's own entry and exit teleports are allowed through a short internal flag.
 * A movement check is a backstop for teleports that bypass the events.
 */
public final class TeleportGuard implements Listener {

    /** A move longer than this in one event is treated as a teleport. */
    private static final double MAX_STEP_SQUARED = 8.0 * 8.0;

    private final RoomSessions sessions;
    private final Messages messages;

    public TeleportGuard(RoomSessions sessions, Messages messages) {
        this.sessions = sessions;
        this.messages = messages;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onTeleport(PlayerTeleportEvent event) {
        block(event, event.getPlayer());
    }

    /** PlayerPortalEvent is a separate event class in Bukkit, so it needs its own handler. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onPortal(PlayerPortalEvent event) {
        block(event, event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        if (!sessions.isInRoom(player.getUniqueId()) || sessions.isInternalTeleport(player.getUniqueId())) {
            return;
        }
        if (event.getTo() == null || event.getFrom().getWorld() != event.getTo().getWorld()) {
            return;
        }
        if (event.getFrom().distanceSquared(event.getTo()) > MAX_STEP_SQUARED) {
            event.setTo(event.getFrom());
            messages.send(player, "teleport.blocked");
        }
    }

    private void block(org.bukkit.event.Cancellable event, Player player) {
        if (!sessions.isInRoom(player.getUniqueId())) {
            return;
        }
        if (sessions.isInternalTeleport(player.getUniqueId())) {
            return;
        }
        event.setCancelled(true);
        messages.send(player, "teleport.blocked");
    }
}
