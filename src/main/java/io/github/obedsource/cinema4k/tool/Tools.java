package io.github.obedsource.cinema4k.tool;

import java.util.List;

import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * Setup items. Each one is tagged in its PersistentDataContainer, so the plugin recognizes it
 * even if the player renames it or it is copied.
 */
public final class Tools {

    public enum Type { WAND, ENTRY }

    private final NamespacedKey key;

    public Tools(Plugin plugin) {
        this.key = new NamespacedKey(plugin, "tool");
    }

    public ItemStack create(Type type) {
        ItemStack item = switch (type) {
            case WAND -> build(Material.BLAZE_ROD, "Screen selector",
                    "Left click: first corner", "Right click: second corner");
            case ENTRY -> build(Material.ENDER_EYE, "Entry point",
                    "Right click: set the entry to where you stand");
        };
        ItemMeta meta = item.getItemMeta();
        meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, type.name());
        item.setItemMeta(meta);
        return item;
    }

    /** Returns the tool type if the item is a Cinema4k setup tool, otherwise null. */
    public Type typeOf(ItemStack item) {
        if (item == null || !item.hasItemMeta()) {
            return null;
        }
        PersistentDataContainer pdc = item.getItemMeta().getPersistentDataContainer();
        String value = pdc.get(key, PersistentDataType.STRING);
        if (value == null) {
            return null;
        }
        try {
            return Type.valueOf(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ItemStack build(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.AQUA + name);
        meta.setLore(List.of(lore));
        item.setItemMeta(meta);
        return item;
    }
}
