package io.github.obedsource.cinema4k.listener;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;

import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.room.Selections;
import io.github.obedsource.cinema4k.tool.Tools;

/**
 * Handles the setup tools. Only players with {@code cinema.setup} can use them.
 * Setup tools cannot be dropped, moved between slots, or used to break or place blocks.
 */
public final class SetupListener implements Listener {

    private static final String PERMISSION = "cinema.setup";

    private final Tools tools;
    private final Selections selections;
    private final Messages messages;

    public SetupListener(Tools tools, Selections selections, Messages messages) {
        this.tools = tools;
        this.selections = selections;
        this.messages = messages;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        Tools.Type type = tools.typeOf(event.getItem());
        if (type == null) {
            return;
        }
        Player player = event.getPlayer();
        event.setCancelled(true);
        if (!player.hasPermission(PERMISSION)) {
            messages.send(player, "error.no-permission");
            return;
        }
        Selections.Selection selection = selections.of(player.getUniqueId());

        if (type == Tools.Type.WAND) {
            if (event.getAction() == Action.LEFT_CLICK_BLOCK && event.getClickedBlock() != null) {
                selection.corner1 = event.getClickedBlock().getLocation();
                messages.send(player, "setup.corner1", "%x%", str(selection.corner1.getBlockX()),
                        "%y%", str(selection.corner1.getBlockY()), "%z%", str(selection.corner1.getBlockZ()));
            } else if (event.getAction() == Action.RIGHT_CLICK_BLOCK && event.getClickedBlock() != null) {
                selection.corner2 = event.getClickedBlock().getLocation();
                messages.send(player, "setup.corner2", "%x%", str(selection.corner2.getBlockX()),
                        "%y%", str(selection.corner2.getBlockY()), "%z%", str(selection.corner2.getBlockZ()));
            }
        } else if (type == Tools.Type.ENTRY
                && (event.getAction() == Action.RIGHT_CLICK_BLOCK || event.getAction() == Action.RIGHT_CLICK_AIR)) {
            Location here = player.getLocation().clone();
            selection.entry = here;
            messages.send(player, "setup.entry");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (tools.typeOf(event.getPlayer().getInventory().getItemInMainHand()) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (tools.typeOf(event.getItemInHand()) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (tools.typeOf(event.getItemDrop().getItemStack()) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        ItemStack current = event.getCurrentItem();
        ItemStack cursor = event.getCursor();
        if (tools.typeOf(current) != null || tools.typeOf(cursor) != null) {
            if (event.getWhoClicked() instanceof Player) {
                event.setCancelled(true);
            }
        }
    }

    private static String str(int value) {
        return Integer.toString(value);
    }
}
