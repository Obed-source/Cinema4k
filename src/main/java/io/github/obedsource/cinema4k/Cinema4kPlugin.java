package io.github.obedsource.cinema4k;

import org.bukkit.plugin.java.JavaPlugin;

/**
 * Entry point. Kept free of global scheduler calls so it stays Folia-safe.
 * Feature modules (rooms, video, audio, inventory journal, teleport guard)
 * are registered here as they are implemented.
 */
public final class Cinema4kPlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getLogger().info("Cinema4k " + getDescription().getVersion() + " enabled (foundation build).");
    }

    @Override
    public void onDisable() {
        getLogger().info("Cinema4k disabled.");
    }
}
