package io.github.obedsource.cinema4k.playback;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.room.Room;
import io.github.obedsource.cinema4k.video.FrameStream;

/**
 * Plays a room's video on its wall: frames decode on a background thread and show on item-frame maps,
 * and the audio comes from a resource pack the members receive when the countdown starts.
 *
 * <p>Everything Bukkit-facing runs on the main thread. Only the decoding loop runs elsewhere.
 */
public final class PlaybackService {

    private static final class Session {
        final Wall wall;
        final FrameStream stream;
        final Thread thread;
        volatile boolean running = true;

        Session(Wall wall, FrameStream stream, Thread thread) {
            this.wall = wall;
            this.stream = stream;
            this.thread = thread;
        }
    }

    private final Plugin plugin;
    private final Messages messages;
    private final ResourcePackServer packs;
    private final ExecutorService background = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Cinema4k-Pack");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, ResourcePackServer.Pack> packsByRoom = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public PlaybackService(Plugin plugin, Messages messages, ResourcePackServer packs) {
        this.plugin = plugin;
        this.messages = messages;
        this.packs = packs;
    }

    /** Builds the room's audio pack in the background, then sends it to everyone in the room. */
    public void sendPack(Room room, Collection<Player> members) {
        Path audio = videoDir(room).resolve("audio").resolve("full.ogg");
        if (!Files.exists(audio)) {
            members.forEach(p -> messages.send(p, "video.not-ready"));
            return;
        }
        background.submit(() -> {
            try {
                ResourcePackServer.Pack pack = packs.publish(room.id(), audio);
                packsByRoom.put(room.id(), pack);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    for (Player p : members) {
                        p.setResourcePack(pack.url(), pack.sha1(), true);
                    }
                });
            } catch (IOException e) {
                plugin.getLogger().warning("Could not publish the audio pack for " + room.id() + ": " + e);
            }
        });
    }

    /** Starts the picture and sound for a room. Must be called on the main thread. */
    public void start(Room room, Collection<Player> members) {
        if (sessions.containsKey(room.id())) {
            return;
        }
        Path dir = videoDir(room);
        Properties manifest = new Properties();
        try (InputStream in = Files.newInputStream(dir.resolve("manifest.properties"))) {
            manifest.load(in);
        } catch (IOException e) {
            members.forEach(p -> messages.send(p, "video.not-ready"));
            return;
        }

        int width = Integer.parseInt(manifest.getProperty("width"));
        int height = Integer.parseInt(manifest.getProperty("height"));
        int fps = Integer.parseInt(manifest.getProperty("fps"));
        Path source = Path.of(manifest.getProperty("source"));
        boolean crop = Boolean.parseBoolean(manifest.getProperty("crop", "false"));
        boolean ordered = Boolean.parseBoolean(manifest.getProperty("ordered", "true"));

        World world = room.corner1().getWorld();
        int[] min = {Math.min(room.corner1().getBlockX(), room.corner2().getBlockX()),
                Math.min(room.corner1().getBlockY(), room.corner2().getBlockY()),
                Math.min(room.corner1().getBlockZ(), room.corner2().getBlockZ())};
        int[] max = {Math.max(room.corner1().getBlockX(), room.corner2().getBlockX()),
                Math.max(room.corner1().getBlockY(), room.corner2().getBlockY()),
                Math.max(room.corner1().getBlockZ(), room.corner2().getBlockZ())};
        BlockFace side = viewerSide(room.entry(), min, max);

        FrameBuffer buffer = new FrameBuffer();
        Wall wall = Wall.build(world, min, max, side, width / Wall.TILE, height / Wall.TILE, buffer);

        FrameStream stream;
        try {
            stream = new FrameStream(plugin.getConfig().getString("video.ffmpeg-path", "ffmpeg"),
                    source, 0, width, height, fps, crop, ordered);
        } catch (IOException e) {
            wall.remove();
            members.forEach(p -> messages.send(p, "video.failed", "%reason%", "ffmpeg did not start"));
            return;
        }

        long frameMillis = Math.max(1, 1000L / fps);
        Thread thread = new Thread(() -> decodeLoop(room.id(), stream, buffer, frameMillis), "Cinema4k-Decode-" + room.id());
        thread.setDaemon(true);
        sessions.put(room.id(), new Session(wall, stream, thread));
        thread.start();

        ResourcePackServer.Pack pack = packsByRoom.get(room.id());
        if (pack != null) {
            for (Player p : members) {
                p.playSound(p.getLocation(), pack.soundKey(), SoundCategory.MASTER, 1f, 1f);
            }
        }
    }

    /** Stops the room's playback and removes its screen. Must be called on the main thread. */
    public void stop(String roomId) {
        Session session = sessions.remove(roomId);
        if (session == null) {
            return;
        }
        session.running = false;
        session.stream.close();
        session.wall.remove();
    }

    public void shutdown() {
        for (String id : List.copyOf(sessions.keySet())) {
            Session session = sessions.remove(id);
            if (session != null) {
                session.running = false;
                session.stream.close();
            }
        }
        background.shutdownNow();
        packs.close();
    }

    private void decodeLoop(String roomId, FrameStream stream, FrameBuffer buffer, long frameMillis) {
        long next = System.currentTimeMillis();
        try {
            byte[] frame;
            while (sessions.containsKey(roomId) && (frame = stream.next()) != null) {
                buffer.publish(frame);
                next += frameMillis;
                long wait = next - System.currentTimeMillis();
                if (wait > 0) {
                    Thread.sleep(wait);
                }
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Playback stopped for " + roomId + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // The video ended or failed: remove the screen on the main thread.
        Bukkit.getScheduler().runTask(plugin, () -> stop(roomId));
    }

    private Path videoDir(Room room) {
        return plugin.getDataFolder().toPath().resolve("videos").resolve(room.id());
    }

    /** The side the audience is on: the side of the wall where the entry point is. */
    static BlockFace viewerSide(Location entry, int[] min, int[] max) {
        if (min[0] == max[0]) {
            return entry.getX() >= min[0] ? BlockFace.EAST : BlockFace.WEST;
        }
        return entry.getZ() >= min[2] ? BlockFace.SOUTH : BlockFace.NORTH;
    }
}
