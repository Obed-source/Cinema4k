package io.github.obedsource.cinema4k.inventory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

/**
 * Everything the plugin takes from a player when they enter a room, and gives back on leave.
 * Serialized with Bukkit's object streams so it works across server versions.
 */
public final class PlayerSnapshot {

    private static final int FORMAT = 1;

    final List<ItemStack> contents;
    final List<ItemStack> armor;
    final int totalExperience;
    final double health;
    final int food;
    final float saturation;
    final GameMode gameMode;
    final Location location;
    final List<PotionEffect> effects;

    private PlayerSnapshot(List<ItemStack> contents, List<ItemStack> armor, int totalExperience,
                           double health, int food, float saturation, GameMode gameMode,
                           Location location, List<PotionEffect> effects) {
        this.contents = contents;
        this.armor = armor;
        this.totalExperience = totalExperience;
        this.health = health;
        this.food = food;
        this.saturation = saturation;
        this.gameMode = gameMode;
        this.location = location;
        this.effects = effects;
    }

    /** Captures the player's state. Must run on the player's thread. */
    public static PlayerSnapshot capture(Player player) {
        List<ItemStack> contents = copy(player.getInventory().getContents());
        List<ItemStack> armor = copy(player.getInventory().getArmorContents());
        List<PotionEffect> effects = new ArrayList<>(player.getActivePotionEffects());
        return new PlayerSnapshot(
                contents,
                armor,
                player.getTotalExperience(),
                player.getHealth(),
                player.getFoodLevel(),
                player.getSaturation(),
                player.getGameMode(),
                player.getLocation().clone(),
                effects);
    }

    /** Puts the captured state back on the player. Must run on the player's thread. */
    public void applyTo(Player player) {
        player.getInventory().clear();
        player.getInventory().setContents(contents.toArray(new ItemStack[0]));
        player.getInventory().setArmorContents(armor.toArray(new ItemStack[0]));
        for (PotionEffect effect : player.getActivePotionEffects()) {
            player.removePotionEffect(effect.getType());
        }
        for (PotionEffect effect : effects) {
            player.addPotionEffect(effect);
        }
        player.setTotalExperience(totalExperience);
        player.setFoodLevel(food);
        player.setSaturation(saturation);
        player.setGameMode(gameMode);
        player.setHealth(Math.max(0.5, Math.min(health, player.getMaxHealth())));
    }

    /** Clears the inventory, armor and offhand so the room starts from an empty state. */
    public static void clearForRoom(Player player) {
        player.getInventory().clear();
    }

    public byte[] toBytes() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (BukkitObjectOutputStream out = new BukkitObjectOutputStream(bytes)) {
            out.writeInt(FORMAT);
            out.writeObject(new ArrayList<>(contents));
            out.writeObject(new ArrayList<>(armor));
            out.writeInt(totalExperience);
            out.writeDouble(health);
            out.writeInt(food);
            out.writeFloat(saturation);
            out.writeObject(gameMode.name());
            out.writeObject(location);
            out.writeObject(new ArrayList<>(effects));
        }
        return bytes.toByteArray();
    }

    @SuppressWarnings("unchecked")
    public static PlayerSnapshot fromBytes(byte[] data) throws IOException, ClassNotFoundException {
        try (BukkitObjectInputStream in = new BukkitObjectInputStream(new ByteArrayInputStream(data))) {
            int format = in.readInt();
            if (format != FORMAT) {
                throw new IOException("Unknown snapshot format " + format);
            }
            List<ItemStack> contents = (List<ItemStack>) in.readObject();
            List<ItemStack> armor = (List<ItemStack>) in.readObject();
            int exp = in.readInt();
            double health = in.readDouble();
            int food = in.readInt();
            float saturation = in.readFloat();
            GameMode mode = GameMode.valueOf((String) in.readObject());
            Location location = (Location) in.readObject();
            List<PotionEffect> effects = (List<PotionEffect>) in.readObject();
            return new PlayerSnapshot(contents, armor, exp, health, food, saturation, mode, location, effects);
        }
    }

    private static List<ItemStack> copy(ItemStack[] items) {
        List<ItemStack> list = new ArrayList<>(items.length);
        for (ItemStack item : items) {
            list.add(item == null ? null : item.clone());
        }
        return list;
    }
}
