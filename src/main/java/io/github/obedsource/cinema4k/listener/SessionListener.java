package io.github.obedsource.cinema4k.listener;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import io.github.obedsource.cinema4k.inventory.InventoryService;
import io.github.obedsource.cinema4k.room.RoomService;

/**
 * Join: applies any inventory left pending by a disconnect or crash.
 * Quit: releases the player's room seat. The inventory snapshot stays in the journal.
 */
public final class SessionListener implements Listener {

    private final InventoryService inventory;
    private final RoomService rooms;

    public SessionListener(InventoryService inventory, RoomService rooms) {
        this.inventory = inventory;
        this.rooms = rooms;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        inventory.restorePending(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        rooms.handleQuit(event.getPlayer().getUniqueId());
    }
}
