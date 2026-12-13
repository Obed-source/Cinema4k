package io.github.obedsource.cinema4k.listener;

import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.room.RoomService;

/**
 * Enforces the rules from config.yml for players inside a room.
 * Owners and moderators are exempt from every rule here; the teleport guard is separate and applies to everyone.
 */
public final class RulesListener implements Listener {

    private final Plugin plugin;
    private final RoomService rooms;
    private final Messages messages;

    public RulesListener(Plugin plugin, RoomService rooms, Messages messages) {
        this.plugin = plugin;
        this.rooms = rooms;
        this.messages = messages;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamageByEntity(EntityDamageByEntityEvent event) {
        if (!rule("no-pvp") || !(event.getEntity() instanceof Player victim)) {
            return;
        }
        if (event.getDamager() instanceof Player attacker && (rooms.isRestricted(victim.getUniqueId())
                || rooms.isRestricted(attacker.getUniqueId()))) {
            deny(event, attacker);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!rule("no-damage") || !(event.getEntity() instanceof Player player)) {
            return;
        }
        if (rooms.isRestricted(player.getUniqueId())) {
            deny(event, player);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (rule("no-drop") && rooms.isRestricted(event.getPlayer().getUniqueId())) {
            deny(event, event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (!rule("no-pickup") || !(event.getEntity() instanceof Player player)) {
            return;
        }
        if (rooms.isRestricted(player.getUniqueId())) {
            deny(event, player);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (rule("no-block-break") && rooms.isRestricted(event.getPlayer().getUniqueId())) {
            deny(event, event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (rule("no-block-place") && rooms.isRestricted(event.getPlayer().getUniqueId())) {
            deny(event, event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        ItemStack item = event.getItem();
        boolean potion = item.getType() == Material.POTION || item.getType() == Material.SPLASH_POTION
                || item.getType() == Material.LINGERING_POTION;
        boolean relevant = potion ? rule("no-potions") : rule("no-food");
        if (relevant && rooms.isRestricted(event.getPlayer().getUniqueId())) {
            deny(event, event.getPlayer());
        }
    }

    /** Stops thrown potions and ender pearls (the pearl teleport itself is blocked by the teleport guard). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onProjectile(ProjectileLaunchEvent event) {
        if (!(event.getEntity().getShooter() instanceof Player player)) {
            return;
        }
        EntityType type = event.getEntityType();
        boolean potion = type == EntityType.POTION;
        boolean pearl = type == EntityType.ENDER_PEARL;
        if ((potion && rule("no-potions") || pearl && rule("no-ender-pearls"))
                && rooms.isRestricted(player.getUniqueId())) {
            deny(event, player);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFlight(PlayerToggleFlightEvent event) {
        if (rule("no-fly") && event.isFlying() && rooms.isRestricted(event.getPlayer().getUniqueId())) {
            deny(event, event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (!rule("no-commands") || !rooms.isRestricted(event.getPlayer().getUniqueId())) {
            return;
        }
        String message = event.getMessage().toLowerCase();
        if (message.startsWith("/cinema") || message.startsWith("/cine")) {
            return;
        }
        deny(event, event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVehicle(VehicleEnterEvent event) {
        if (!rule("no-vehicle") || !(event.getEntered() instanceof Player player)) {
            return;
        }
        if (rooms.isRestricted(player.getUniqueId())) {
            deny(event, player);
        }
    }

    private boolean rule(String key) {
        return plugin.getConfig().getBoolean("rules." + key, false);
    }

    private void deny(org.bukkit.event.Event event, Player player) {
        if (event instanceof Cancellable cancellable) {
            cancellable.setCancelled(true);
        }
        messages.send(player, "rules.denied");
    }
}
