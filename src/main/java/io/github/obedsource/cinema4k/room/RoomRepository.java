package io.github.obedsource.cinema4k.room;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

/** Saves and loads room definitions to rooms.yml. Members and sessions are not persisted. */
public final class RoomRepository {

    private final File file;
    private final Logger log;

    public RoomRepository(File file, Logger log) {
        this.file = file;
        this.log = log;
    }

    public List<Room> load() {
        List<Room> rooms = new ArrayList<>();
        if (!file.exists()) {
            return rooms;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection section = yaml.getConfigurationSection("rooms");
        if (section == null) {
            return rooms;
        }
        for (String id : section.getKeys(false)) {
            ConfigurationSection r = section.getConfigurationSection(id);
            if (r == null) {
                continue;
            }
            try {
                Location c1 = r.getLocation("corner1");
                Location c2 = r.getLocation("corner2");
                Location entry = r.getLocation("entry");
                if (c1 == null || c2 == null || entry == null) {
                    log.warning("Room '" + id + "' has missing data and was skipped.");
                    continue;
                }
                Room room = new Room(id, UUID.fromString(r.getString("owner")), c1, c2, entry,
                        r.getInt("capacity", 5),
                        Room.Visibility.valueOf(r.getString("visibility", "PRIVATE")));
                room.setJoinRequestsOpen(r.getBoolean("join-requests-open", true));
                room.setSaveInventory(r.getBoolean("save-inventory", true));
                room.setKeepOpenAfterEnd(r.getBoolean("keep-open-after-end", true));
                for (String mod : r.getStringList("moderators")) {
                    room.moderators().add(UUID.fromString(mod));
                }
                rooms.add(room);
            } catch (IllegalArgumentException e) {
                log.warning("Room '" + id + "' is invalid and was skipped: " + e.getMessage());
            }
        }
        return rooms;
    }

    public synchronized void save(Collection<Room> rooms) {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Room room : rooms) {
            String path = "rooms." + room.id() + ".";
            yaml.set(path + "owner", room.owner().toString());
            yaml.set(path + "corner1", room.corner1());
            yaml.set(path + "corner2", room.corner2());
            yaml.set(path + "entry", room.entry());
            yaml.set(path + "capacity", room.capacity());
            yaml.set(path + "visibility", room.visibility().name());
            yaml.set(path + "join-requests-open", room.joinRequestsOpen());
            yaml.set(path + "save-inventory", room.saveInventory());
            yaml.set(path + "keep-open-after-end", room.keepOpenAfterEnd());
            List<String> mods = new ArrayList<>();
            room.moderators().forEach(m -> mods.add(m.toString()));
            yaml.set(path + "moderators", mods);
        }
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            yaml.save(file);
        } catch (IOException e) {
            log.severe("Could not save rooms.yml: " + e.getMessage());
        }
    }
}
