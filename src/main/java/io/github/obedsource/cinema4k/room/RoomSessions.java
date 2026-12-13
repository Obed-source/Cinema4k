package io.github.obedsource.cinema4k.room;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks which players are currently inside a room, and which teleports the plugin itself
 * is allowed to perform. Thread-safe: it is read from event handlers and from async callbacks.
 */
public final class RoomSessions {

    /** A player's active room. {@code saveInventory} is the room's setting at the time of entry. */
    public record Session(String roomId, boolean saveInventory) {
    }

    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final Set<UUID> internalTeleports = ConcurrentHashMap.newKeySet();

    public void start(UUID player, Session session) {
        sessions.put(player, session);
    }

    public Optional<Session> end(UUID player) {
        return Optional.ofNullable(sessions.remove(player));
    }

    public Optional<Session> get(UUID player) {
        return Optional.ofNullable(sessions.get(player));
    }

    public boolean isInRoom(UUID player) {
        return sessions.containsKey(player);
    }

    /** Marks the next teleport of this player as one the plugin performed itself. */
    public void allowInternalTeleport(UUID player) {
        internalTeleports.add(player);
    }

    public void clearInternalTeleport(UUID player) {
        internalTeleports.remove(player);
    }

    public boolean isInternalTeleport(UUID player) {
        return internalTeleports.contains(player);
    }
}
