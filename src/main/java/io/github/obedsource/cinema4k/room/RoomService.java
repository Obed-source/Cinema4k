package io.github.obedsource.cinema4k.room;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import io.github.obedsource.cinema4k.inventory.InventoryService;
import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.util.Schedulers;

/**
 * Owns all rooms: creation, joining, join requests, membership, and countdowns.
 *
 * <p>Membership is tracked with reservations made under one lock, so a room can never
 * go over its capacity even when several players join at the same moment.
 */
public final class RoomService {

    public enum JoinResult {
        JOINED, NOT_FOUND, ALREADY_IN_ROOM, FULL, ENDED, REQUEST_SENT, REQUEST_DISABLED, ALREADY_REQUESTED, FAILED
    }

    public enum ActionResult {
        OK, NOT_FOUND, NO_PERMISSION, NO_REQUEST, NOT_ONLINE, EMPTY, OCCUPIED
    }

    private final Plugin plugin;
    private final RoomRepository repository;
    private final RoomSessions sessions;
    private final InventoryService inventory;
    private final Messages messages;

    private final Object lock = new Object();
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Map<String, Set<UUID>> reservations = new HashMap<>();
    private final Map<String, Set<UUID>> requests = new HashMap<>();
    private final Map<String, Set<UUID>> approved = new HashMap<>();
    private final Map<UUID, Location> returnPoints = new ConcurrentHashMap<>();
    private final Set<UUID> joining = ConcurrentHashMap.newKeySet();
    private volatile BiConsumer<Room, Collection<Player>> onCountdown = (room, members) -> { };
    private volatile BiConsumer<Room, Collection<Player>> onStart = (room, members) -> { };

    public RoomService(Plugin plugin, RoomRepository repository, RoomSessions sessions,
                       InventoryService inventory, Messages messages) {
        this.plugin = plugin;
        this.repository = repository;
        this.sessions = sessions;
        this.inventory = inventory;
        this.messages = messages;
    }

    public void load() {
        for (Room room : repository.load()) {
            rooms.put(room.id(), room);
        }
        plugin.getLogger().info("Loaded " + rooms.size() + " room(s).");
    }

    public Collection<Room> rooms() {
        return rooms.values();
    }

    public Optional<Room> find(String id) {
        return Optional.ofNullable(rooms.get(id));
    }

    public int occupancy(String roomId) {
        synchronized (lock) {
            Set<UUID> set = reservations.get(roomId);
            return set == null ? 0 : set.size();
        }
    }

    /** Writes room definitions to disk. Call after changing any room setting. */
    public void persist() {
        synchronized (lock) {
            repository.save(rooms.values());
        }
    }

    public Room create(String id, UUID owner, Location corner1, Location corner2, Location entry,
                       int capacity, Room.Visibility visibility) {
        synchronized (lock) {
            if (rooms.containsKey(id)) {
                throw new IllegalArgumentException("A room named '" + id + "' already exists.");
            }
            Room room = new Room(id, owner, corner1, corner2, entry, capacity, visibility);
            rooms.put(id, room);
            repository.save(rooms.values());
            return room;
        }
    }

    public ActionResult delete(UUID actor, boolean admin, String roomId) {
        Room room = rooms.get(roomId);
        if (room == null) {
            return ActionResult.NOT_FOUND;
        }
        if (!admin && !room.owner().equals(actor)) {
            return ActionResult.NO_PERMISSION;
        }
        synchronized (lock) {
            if (occupancy(roomId) > 0) {
                return ActionResult.OCCUPIED;
            }
            rooms.remove(roomId);
            requests.remove(roomId);
            approved.remove(roomId);
            repository.save(rooms.values());
        }
        return ActionResult.OK;
    }

    /** Joins a room. Private rooms send a request instead unless the player is approved or manages the room. */
    public CompletableFuture<JoinResult> join(Player player, String roomId) {
        UUID uuid = player.getUniqueId();
        Room room = rooms.get(roomId);
        if (room == null) {
            return CompletableFuture.completedFuture(JoinResult.NOT_FOUND);
        }
        if (sessions.isInRoom(uuid) || !joining.add(uuid)) {
            return CompletableFuture.completedFuture(JoinResult.ALREADY_IN_ROOM);
        }

        boolean manager = room.canManage(uuid);
        JoinResult early = null;
        if (room.state() == Room.State.ENDED && !room.keepOpenAfterEnd()) {
            early = JoinResult.ENDED;
        } else if (room.visibility() == Room.Visibility.PRIVATE && !manager && !isApproved(roomId, uuid)) {
            early = requestAccess(player, room);
        } else if (!reserve(room, uuid)) {
            early = JoinResult.FULL;
        }
        if (early != null) {
            joining.remove(uuid);
            return CompletableFuture.completedFuture(early);
        }

        boolean save = room.saveInventory() || manager;
        return Schedulers.onPlayer(plugin, player, () -> player.getLocation().clone())
                .thenCompose(origin -> {
                    returnPoints.put(uuid, origin);
                    return inventory.enter(player, roomId, save, room.entry());
                })
                .handle((ignored, error) -> {
                    joining.remove(uuid);
                    if (error != null) {
                        release(roomId, uuid);
                        returnPoints.remove(uuid);
                        plugin.getLogger().warning("Join failed for " + player.getName() + " in " + roomId + ": " + error);
                        return JoinResult.FAILED;
                    }
                    broadcast(room, messages.format("room.joined-broadcast", "%player%", player.getName()));
                    if (occupancy(roomId) >= room.capacity()) {
                        startCountdown(room);
                    }
                    return JoinResult.JOINED;
                });
    }

    /** Leaves the player's current room and restores their stored inventory when the room saved it. */
    public CompletableFuture<Boolean> leave(Player player) {
        UUID uuid = player.getUniqueId();
        Optional<RoomSessions.Session> session = sessions.get(uuid);
        if (session.isEmpty()) {
            return CompletableFuture.completedFuture(false);
        }
        release(session.get().roomId(), uuid);
        Location exit = returnPoints.remove(uuid);
        return inventory.leave(player, exit).thenApply(ignored -> true);
    }

    /** Owner or moderator approves a pending request and lets the player in. */
    public ActionResult accept(UUID actor, String roomId, String targetName) {
        Room room = rooms.get(roomId);
        if (room == null) {
            return ActionResult.NOT_FOUND;
        }
        if (!room.canManage(actor)) {
            return ActionResult.NO_PERMISSION;
        }
        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null) {
            return ActionResult.NOT_ONLINE;
        }
        synchronized (lock) {
            Set<UUID> pending = requests.get(roomId);
            if (pending == null || !pending.remove(target.getUniqueId())) {
                return ActionResult.NO_REQUEST;
            }
            approved.computeIfAbsent(roomId, k -> new HashSet<>()).add(target.getUniqueId());
        }
        join(target, roomId).thenAccept(result -> {
            if (result == JoinResult.JOINED) {
                target.sendMessage(messages.format("join.joined", "%room%", roomId));
            } else {
                target.sendMessage(messages.format("join.failed"));
            }
        });
        return ActionResult.OK;
    }

    public ActionResult deny(UUID actor, String roomId, String targetName) {
        Room room = rooms.get(roomId);
        if (room == null) {
            return ActionResult.NOT_FOUND;
        }
        if (!room.canManage(actor)) {
            return ActionResult.NO_PERMISSION;
        }
        Player target = Bukkit.getPlayerExact(targetName);
        synchronized (lock) {
            Set<UUID> pending = requests.get(roomId);
            if (target == null || pending == null || !pending.remove(target.getUniqueId())) {
                return ActionResult.NO_REQUEST;
            }
        }
        target.sendMessage(messages.format("request.denied", "%room%", roomId));
        return ActionResult.OK;
    }

    /** Starts the countdown now, even if the room is not full. */
    public ActionResult start(UUID actor, String roomId) {
        Room room = rooms.get(roomId);
        if (room == null) {
            return ActionResult.NOT_FOUND;
        }
        if (!room.canManage(actor)) {
            return ActionResult.NO_PERMISSION;
        }
        if (occupancy(roomId) == 0) {
            return ActionResult.EMPTY;
        }
        startCountdown(room);
        return ActionResult.OK;
    }

    /**
     * True when the player is inside a room and is a plain member (not owner or moderator).
     * Room rules apply only to plain members.
     */
    public boolean isRestricted(UUID uuid) {
        Optional<RoomSessions.Session> session = sessions.get(uuid);
        if (session.isEmpty()) {
            return false;
        }
        Room room = rooms.get(session.get().roomId());
        return room != null && !room.canManage(uuid);
    }

    /** The room a player is currently in, if any. */
    public Optional<Room> roomOf(UUID uuid) {
        return sessions.get(uuid).map(s -> rooms.get(s.roomId()));
    }

    /** Releases every reservation a player holds. Called on quit so seats are not lost. */
    public void handleQuit(UUID uuid) {
        synchronized (lock) {
            for (Set<UUID> set : reservations.values()) {
                set.remove(uuid);
            }
        }
        returnPoints.remove(uuid);
        joining.remove(uuid);
        sessions.end(uuid);
        inventory.onQuit(uuid);
    }

    private JoinResult requestAccess(Player player, Room room) {
        if (!room.joinRequestsOpen()) {
            return JoinResult.REQUEST_DISABLED;
        }
        synchronized (lock) {
            Set<UUID> pending = requests.computeIfAbsent(room.id(), k -> new HashSet<>());
            if (!pending.add(player.getUniqueId())) {
                return JoinResult.ALREADY_REQUESTED;
            }
        }
        String text = messages.format("request.received",
                "%player%", player.getName(), "%room%", room.id());
        for (UUID manager : managers(room)) {
            Player online = Bukkit.getPlayer(manager);
            if (online != null) {
                online.sendMessage(text);
            }
        }
        player.sendMessage(messages.format("request.sent", "%room%", room.id()));
        return JoinResult.REQUEST_SENT;
    }

    /**
     * Called when a countdown starts (members receive the audio pack) and when the movie starts.
     * Set by the playback layer; both default to no-ops.
     */
    public void setPlaybackHooks(BiConsumer<Room, Collection<Player>> onCountdown,
                                 BiConsumer<Room, Collection<Player>> onStart) {
        this.onCountdown = onCountdown;
        this.onStart = onStart;
    }

    /** Online players currently in the room. */
    public List<Player> onlineMembers(String roomId) {
        Set<UUID> ids;
        synchronized (lock) {
            Set<UUID> set = reservations.get(roomId);
            ids = set == null ? Set.of() : new HashSet<>(set);
        }
        List<Player> online = new ArrayList<>();
        for (UUID id : ids) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) {
                online.add(p);
            }
        }
        return online;
    }

    private void startCountdown(Room room) {
        synchronized (lock) {
            if (room.state() != Room.State.READY) {
                return;
            }
            room.setState(Room.State.COUNTDOWN);
        }
        int seconds = plugin.getConfig().getInt("rooms.countdown-seconds", 10);
        broadcast(room, messages.format("room.countdown", "%seconds%", String.valueOf(seconds)));
        onCountdown.accept(room, onlineMembers(room.id()));
        Schedulers.runLater(plugin, seconds * 1000L, () -> {
            synchronized (lock) {
                if (room.state() != Room.State.COUNTDOWN) {
                    return;
                }
                room.setState(Room.State.PLAYING);
            }
            broadcast(room, messages.format("room.started"));
            onStart.accept(room, onlineMembers(room.id()));
        });
    }

    private boolean reserve(Room room, UUID uuid) {
        synchronized (lock) {
            Set<UUID> set = reservations.computeIfAbsent(room.id(), k -> new HashSet<>());
            if (set.size() >= room.capacity()) {
                return false;
            }
            return set.add(uuid);
        }
    }

    private void release(String roomId, UUID uuid) {
        synchronized (lock) {
            Set<UUID> set = reservations.get(roomId);
            if (set != null) {
                set.remove(uuid);
            }
        }
    }

    private boolean isApproved(String roomId, UUID uuid) {
        synchronized (lock) {
            Set<UUID> set = approved.get(roomId);
            return set != null && set.contains(uuid);
        }
    }

    private Set<UUID> managers(Room room) {
        Set<UUID> all = new HashSet<>(room.moderators());
        all.add(room.owner());
        return all;
    }

    private void broadcast(Room room, String text) {
        Set<UUID> members;
        synchronized (lock) {
            Set<UUID> set = reservations.get(room.id());
            members = set == null ? Set.of() : new HashSet<>(set);
        }
        for (UUID member : members) {
            Player p = Bukkit.getPlayer(member);
            if (p != null) {
                p.sendMessage(text);
            }
        }
    }
}
