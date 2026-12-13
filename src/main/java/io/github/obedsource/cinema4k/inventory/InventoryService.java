package io.github.obedsource.cinema4k.inventory;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import io.github.obedsource.cinema4k.room.RoomSessions;
import io.github.obedsource.cinema4k.storage.InventoryJournal;
import io.github.obedsource.cinema4k.util.Schedulers;

/**
 * Moves players in and out of rooms while keeping their own items safe.
 *
 * <p>Entering with save-inventory on: snapshot, write it to the journal, then clear and teleport.
 * Leaving: claim the snapshot (marks it DONE), then apply it.
 * Joining the server: if a snapshot is still pending, it is applied. This covers disconnects and crashes.
 *
 * <p>Trade-off: the snapshot is marked DONE before it is applied. A crash in that
 * few-millisecond window loses the snapshot instead of duplicating items.
 */
public final class InventoryService {

    private final Plugin plugin;
    private final InventoryJournal journal;
    private final RoomSessions sessions;
    private final Logger log;

    public InventoryService(Plugin plugin, InventoryJournal journal, RoomSessions sessions) {
        this.plugin = plugin;
        this.journal = journal;
        this.sessions = sessions;
        this.log = plugin.getLogger();
    }

    /**
     * Puts the player in a room. If {@code saveInventory} is true, the inventory is stored first.
     * On failure the player is restored and the session is removed.
     */
    public CompletableFuture<Void> enter(Player player, String roomId, boolean saveInventory, Location entry) {
        UUID uuid = player.getUniqueId();
        CompletableFuture<Void> prepared;
        if (saveInventory) {
            prepared = Schedulers.onPlayer(plugin, player, () -> captureBytes(player))
                    .thenCompose(bytes -> journal.begin(uuid, roomId, bytes))
                    .thenApply(id -> null);
        } else {
            prepared = CompletableFuture.completedFuture(null);
        }
        return prepared.thenCompose(ignored -> Schedulers.onPlayer(plugin, player, () -> {
            if (saveInventory) {
                PlayerSnapshot.clearForRoom(player);
            }
            sessions.start(uuid, new RoomSessions.Session(roomId, saveInventory));
            sessions.allowInternalTeleport(uuid);
            return null;
        })).thenCompose(ignored -> player.teleportAsync(entry))
          .handle((ok, error) -> {
              sessions.clearInternalTeleport(uuid);
              if (error != null) {
                  log.warning("Could not enter room " + roomId + " for " + player.getName() + ": " + error);
                  sessions.end(uuid);
                  if (saveInventory) {
                      restore(player);
                  }
                  throw new java.util.concurrent.CompletionException(error);
              }
              return null;
          });
    }

    /**
     * Takes the player out of their room. Restores the stored inventory if the room saved it.
     * The player must be online.
     */
    public CompletableFuture<Void> leave(Player player, Location exit) {
        UUID uuid = player.getUniqueId();
        Optional<RoomSessions.Session> ended = sessions.end(uuid);
        if (ended.isEmpty() || !ended.get().saveInventory()) {
            return moveTo(player, exit);
        }
        return restore(player).thenCompose(ignored -> moveTo(player, exit));
    }

    /** Called when a player joins. Applies any snapshot left pending by a disconnect or crash. */
    public CompletableFuture<Void> restorePending(Player player) {
        return restore(player);
    }

    /**
     * Called when a player quits. The session is dropped but the snapshot stays in the journal,
     * so it is restored on the next join. Nothing is applied while the player is offline.
     */
    public void onQuit(UUID player) {
        sessions.end(player);
    }

    private CompletableFuture<Void> restore(Player player) {
        return journal.claim(player.getUniqueId()).thenCompose(claimed -> {
            if (claimed.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            byte[] data = claimed.get().data();
            return Schedulers.onPlayer(plugin, player, () -> {
                try {
                    PlayerSnapshot.fromBytes(data).applyTo(player);
                } catch (IOException | ClassNotFoundException e) {
                    throw new IllegalStateException("Corrupt snapshot " + claimed.get().id(), e);
                }
                return null;
            });
        });
    }

    private CompletableFuture<Void> moveTo(Player player, Location exit) {
        if (exit == null) {
            return CompletableFuture.completedFuture(null);
        }
        UUID uuid = player.getUniqueId();
        return Schedulers.onPlayer(plugin, player, () -> {
            sessions.allowInternalTeleport(uuid);
            return null;
        }).thenCompose(ignored -> player.teleportAsync(exit))
          .handle((ok, error) -> {
              sessions.clearInternalTeleport(uuid);
              return null;
          });
    }

    private static byte[] captureBytes(Player player) {
        try {
            return PlayerSnapshot.capture(player).toBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Could not serialize inventory", e);
        }
    }
}
