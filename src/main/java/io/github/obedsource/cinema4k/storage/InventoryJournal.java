package io.github.obedsource.cinema4k.storage;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * Durable record of player inventories taken while they are inside a room.
 *
 * <p>Rows are written before the inventory is cleared and the player is teleported,
 * so a disconnect or crash never loses the original items. A row moves from
 * {@code PENDING} to {@code DONE} in the same transaction that claims it, so a
 * snapshot is applied at most once.
 *
 * <p>All database work runs on one dedicated thread. Callers never block the server thread.
 */
public final class InventoryJournal implements AutoCloseable {

    public static final String PENDING = "PENDING";
    public static final String DONE = "DONE";

    /** A snapshot claimed for restoration. */
    public record Claimed(long id, byte[] data) {
    }

    private final Logger log;
    private final Connection connection;
    private final ExecutorService io;

    public InventoryJournal(File file, Logger log) throws SQLException {
        this.log = log;
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
        this.io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Cinema4k-Journal");
            t.setDaemon(true);
            return t;
        });
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=FULL");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS inventory_journal (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        player_uuid TEXT NOT NULL,
                        room_id TEXT NOT NULL,
                        status TEXT NOT NULL,
                        data BLOB NOT NULL,
                        created_at INTEGER NOT NULL
                    )""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_journal_player ON inventory_journal(player_uuid, status)");
        }
    }

    /** Stores a snapshot as PENDING. Completes with the row id once it is on disk. */
    public CompletableFuture<Long> begin(UUID player, String roomId, byte[] data) {
        return CompletableFuture.supplyAsync(() -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO inventory_journal(player_uuid, room_id, status, data, created_at) VALUES (?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, player.toString());
                ps.setString(2, roomId);
                ps.setString(3, PENDING);
                ps.setBytes(4, data);
                ps.setLong(5, System.currentTimeMillis());
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    keys.next();
                    return keys.getLong(1);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Journal write failed", e);
            }
        }, io);
    }

    /**
     * Atomically finds the oldest PENDING snapshot for a player and marks it DONE.
     * The caller must apply the returned data. Empty if nothing is pending.
     */
    public CompletableFuture<Optional<Claimed>> claim(UUID player) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                connection.setAutoCommit(false);
                try {
                    Claimed result = null;
                    try (PreparedStatement ps = connection.prepareStatement(
                            "SELECT id, data FROM inventory_journal WHERE player_uuid = ? AND status = ? ORDER BY id LIMIT 1")) {
                        ps.setString(1, player.toString());
                        ps.setString(2, PENDING);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                result = new Claimed(rs.getLong(1), rs.getBytes(2));
                            }
                        }
                    }
                    if (result != null) {
                        try (PreparedStatement ps = connection.prepareStatement(
                                "UPDATE inventory_journal SET status = ? WHERE id = ?")) {
                            ps.setString(1, DONE);
                            ps.setLong(2, result.id());
                            ps.executeUpdate();
                        }
                    }
                    connection.commit();
                    return Optional.ofNullable(result);
                } catch (SQLException e) {
                    connection.rollback();
                    throw e;
                } finally {
                    connection.setAutoCommit(true);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Journal claim failed", e);
            }
        }, io);
    }

    /** Returns how many snapshots are still PENDING across all players. Useful for startup logs. */
    public CompletableFuture<Integer> pendingCount() {
        return CompletableFuture.supplyAsync(() -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT COUNT(*) FROM inventory_journal WHERE status = ?")) {
                ps.setString(1, PENDING);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Journal count failed", e);
            }
        }, io);
    }

    @Override
    public void close() {
        io.shutdown();
        try {
            if (!io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                log.warning("Journal writes did not finish before shutdown.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            connection.close();
        } catch (SQLException e) {
            log.warning("Could not close inventory journal: " + e.getMessage());
        }
    }
}
