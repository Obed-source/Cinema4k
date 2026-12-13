package io.github.obedsource.cinema4k.lang;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

/** Loads lang/en.yml or lang/es.yml from the jar, with English as fallback for missing keys. */
public final class Messages {

    private final YamlConfiguration lang;
    private final YamlConfiguration fallback;

    public Messages(Plugin plugin) {
        String code = plugin.getConfig().getString("language", "en");
        this.fallback = load(plugin, "en");
        this.lang = "en".equalsIgnoreCase(code) ? fallback : load(plugin, code.toLowerCase());
    }

    public String get(String key) {
        String value = lang.getString(key, fallback.getString(key, key));
        return ChatColor.translateAlternateColorCodes('&', value);
    }

    public void send(CommandSender to, String key) {
        to.sendMessage(get("prefix") + get(key));
    }

    private static YamlConfiguration load(Plugin plugin, String code) {
        try (InputStream in = plugin.getResource("lang/" + code + ".yml")) {
            if (in == null) {
                plugin.getLogger().warning("Missing lang/" + code + ".yml, using English keys.");
                return new YamlConfiguration();
            }
            return YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (IOException e) {
            plugin.getLogger().warning("Could not read lang/" + code + ".yml: " + e.getMessage());
            return new YamlConfiguration();
        }
    }
}
