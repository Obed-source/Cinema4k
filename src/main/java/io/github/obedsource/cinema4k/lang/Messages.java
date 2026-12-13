package io.github.obedsource.cinema4k.lang;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

/**
 * Loads lang/en.yml or lang/es.yml from the jar. Missing keys fall back to English,
 * and then to the key name itself so nothing is ever silently blank.
 */
public final class Messages {

    private final YamlConfiguration lang;
    private final YamlConfiguration fallback;

    public Messages(Plugin plugin) {
        String code = plugin.getConfig().getString("language", "en");
        this.fallback = load(plugin, "en");
        this.lang = "en".equalsIgnoreCase(code) ? fallback : load(plugin, code.toLowerCase());
    }

    /** Text without the prefix. Pairs of placeholder and value: {@code text(key, "%room%", "lobby")}. */
    public String text(String key, String... pairs) {
        String value = lang.getString(key, fallback.getString(key, key));
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            value = value.replace(pairs[i], pairs[i + 1]);
        }
        return ChatColor.translateAlternateColorCodes('&', value);
    }

    /** Text with the prefix, ready to send. */
    public String format(String key, String... pairs) {
        return text("prefix") + text(key, pairs);
    }

    public void send(CommandSender to, String key, String... pairs) {
        to.sendMessage(format(key, pairs));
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
