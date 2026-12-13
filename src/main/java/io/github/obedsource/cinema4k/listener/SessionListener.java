package io.github.obedsource.cinema4k.listener;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import io.github.obedsource.cinema4k.inventory.InventoryService;

/** Restores pending inventories on join and drops room sessions on quit. */
public final class SessionListener implements Listener {

    private final InventoryService inventory;

    public SessionListener(InventoryService inventory) {
        this.inventory = inventory;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        inventory.restorePending(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        inventory.onQuit(event.getPlayer().getUniqueId());
    }
}
