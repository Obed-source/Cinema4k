package io.github.obedsource.cinema4k;

import java.io.File;
import java.sql.SQLException;

import org.bukkit.plugin.java.JavaPlugin;

import io.github.obedsource.cinema4k.inventory.InventoryService;
import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.listener.SessionListener;
import io.github.obedsource.cinema4k.listener.TeleportGuard;
import io.github.obedsource.cinema4k.room.RoomSessions;
import io.github.obedsource.cinema4k.storage.InventoryJournal;

/**
 * Entry point. Kept free of global scheduler calls so it stays Folia-safe.
 * Rooms, video, audio and commands are added as they are implemented.
 */
public final class Cinema4kPlugin extends JavaPlugin {

    private InventoryJournal journal;
    private RoomSessions sessions;
    private InventoryService inventory;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Messages messages = new Messages(this);
        sessions = new RoomSessions();

        try {
            journal = new InventoryJournal(new File(getDataFolder(), "inventory.db"), getLogger());
        } catch (SQLException e) {
            getLogger().severe("Could not open the inventory journal. Disabling Cinema4k: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        inventory = new InventoryService(this, journal, sessions);
        journal.pendingCount().thenAccept(count -> {
            if (count > 0) {
                getLogger().info(count + " inventory snapshot(s) pending restore; they will be applied on join.");
            }
        });

        getServer().getPluginManager().registerEvents(new TeleportGuard(sessions, messages), this);
        getServer().getPluginManager().registerEvents(new SessionListener(inventory), this);

        getLogger().info("Cinema4k " + getDescription().getVersion() + " enabled.");
    }

    @Override
    public void onDisable() {
        if (journal != null) {
            journal.close();
        }
        getLogger().info("Cinema4k disabled.");
    }
}
