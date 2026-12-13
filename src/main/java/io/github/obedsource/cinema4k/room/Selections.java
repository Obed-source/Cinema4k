package io.github.obedsource.cinema4k.room;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Location;

/** Per-player setup state: the two screen corners and the entry point, chosen with the setup tools. */
public final class Selections {

    public static final class Selection {
        public Location corner1;
        public Location corner2;
        public Location entry;
    }

    private final Map<UUID, Selection> selections = new ConcurrentHashMap<>();

    public Selection of(UUID player) {
        return selections.computeIfAbsent(player, k -> new Selection());
    }

    public void clear(UUID player) {
        selections.remove(player);
    }
}
