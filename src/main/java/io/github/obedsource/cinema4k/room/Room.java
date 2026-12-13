package io.github.obedsource.cinema4k.room;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Location;

/**
 * A cinema room: a flat screen (two opposite corners), an entry point, and its settings.
 * Player membership is not stored here; see {@link RoomService}.
 */
public final class Room {

    public enum Visibility { PRIVATE, PUBLIC }

    public enum State { READY, COUNTDOWN, PLAYING, ENDED }

    private final String id;
    private final UUID owner;
    private final Set<UUID> moderators = ConcurrentHashMap.newKeySet();
    private final Location corner1;
    private final Location corner2;
    private final Location entry;

    private volatile int capacity;
    private volatile Visibility visibility;
    private volatile boolean joinRequestsOpen = true;
    private volatile boolean saveInventory = true;
    private volatile boolean keepOpenAfterEnd = true;
    private volatile State state = State.READY;

    public Room(String id, UUID owner, Location corner1, Location corner2, Location entry,
                int capacity, Visibility visibility) {
        this.id = id;
        this.owner = owner;
        this.corner1 = corner1.clone();
        this.corner2 = corner2.clone();
        this.entry = entry.clone();
        this.capacity = capacity;
        this.visibility = visibility;
    }

    public String id() {
        return id;
    }

    public UUID owner() {
        return owner;
    }

    public Set<UUID> moderators() {
        return moderators;
    }

    public Location corner1() {
        return corner1;
    }

    public Location corner2() {
        return corner2;
    }

    public Location entry() {
        return entry.clone();
    }

    public int capacity() {
        return capacity;
    }

    public void setCapacity(int capacity) {
        this.capacity = capacity;
    }

    public Visibility visibility() {
        return visibility;
    }

    public void setVisibility(Visibility visibility) {
        this.visibility = visibility;
    }

    public boolean joinRequestsOpen() {
        return joinRequestsOpen;
    }

    public void setJoinRequestsOpen(boolean open) {
        this.joinRequestsOpen = open;
    }

    public boolean saveInventory() {
        return saveInventory;
    }

    public void setSaveInventory(boolean save) {
        this.saveInventory = save;
    }

    public boolean keepOpenAfterEnd() {
        return keepOpenAfterEnd;
    }

    public void setKeepOpenAfterEnd(boolean keep) {
        this.keepOpenAfterEnd = keep;
    }

    public State state() {
        return state;
    }

    public void setState(State state) {
        this.state = state;
    }

    /** Owners and moderators can manage the room and are never subject to the save-inventory setting. */
    public boolean canManage(UUID player) {
        return player.equals(owner) || moderators.contains(player);
    }
}
