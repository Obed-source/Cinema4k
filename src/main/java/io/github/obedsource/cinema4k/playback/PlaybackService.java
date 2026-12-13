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
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.map.MapView;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.room.Room;
import io.github.obedsource.cinema4k.video.FrameStream;

/**
 * Plays a room's video on its wall and its audio through a resource pack.
 *
 * <p>Sync model: a decoding thread fills a {@link FrameBuffer}. One main-thread task runs every tick.
 * It takes the newest frame, hands it to the whole wall, and starts the audio on the same tick the
 * first frame appears. Every tile therefore draws the same frame, and the sound starts with the picture.
 */
public final class PlaybackService {

    private static final class Session {
        final Wall wall;
        final FrameBuffer buffer = new FrameBuffer();
        final FrameStream stream;
        final List<Player> members;
        Thread thread;
        BukkitTask tick;
        int ticks;
        long lastSent;
        boolean audioStarted;
        volatile boolean finished;

        Session(Wall wall, FrameStream stream, List<Player> members) {
            this.wall = wall;
            this.stream = stream;
            this.members = members;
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

        int cols = width / Wall.TILE;
        int rows = height / Wall.TILE;
        MapView[] existing = reusableMaps(room.id(), cols * rows);
        Wall wall = Wall.build(world, min, max, side, cols, rows, existing);
        saveMapIds(room.id(), wall.mapIds());

        FrameStream stream;
        try {
            stream = new FrameStream(plugin.getConfig().getString("video.ffmpeg-path", "ffmpeg"),
                    source, 0, width, height, fps, crop, ordered);
        } catch (IOException e) {
            wall.remove();
            members.forEach(p -> messages.send(p, "video.failed", "%reason%", "ffmpeg did not start"));
            return;
        }

        // One session object shared by the decoder and the tick, so both use the same frame buffer.
        long frameNanos = 1_000_000_000L / Math.max(1, fps);
        Session active = new Session(wall, stream, List.copyOf(members));
        active.thread = new Thread(() -> decodeLoop(room.id(), active, frameNanos),
                "Cinema4k-Decode-" + room.id());
        active.thread.setDaemon(true);
        sessions.put(room.id(), active);
        active.thread.start();

        active.tick = Bukkit.getScheduler().runTaskTimer(plugin, () -> tick(room.id(), active), 1L, 1L);
    }

    /** Runs every server tick on the main thread. Sets the wall's frame and starts the audio. */
    private void tick(String roomId, Session session) {
        if (sessions.get(roomId) != session) {
            if (session.tick != null) {
                session.tick.cancel();
            }
            return;
        }
        FrameBuffer.Snapshot snapshot = session.buffer.latest();
        if (snapshot == null) {
            return;
        }
        session.wall.setCurrent(snapshot);
        if (snapshot.version() != session.lastSent) {
            // Send only the tiles that changed. If a frame was missed, the diff is not enough: send all.
            boolean[] changed = snapshot.version() == session.lastSent + 1
                    ? snapshot.changed()
                    : Wall.allTiles(session.wall.cols() * session.wall.rows());
            session.wall.sendChanged(session.members, changed);
            session.lastSent = snapshot.version();
        }
        session.ticks++;
        if (session.ticks % 100 == 0) {
            long render = session.wall.drainRenderNanos();
            plugin.getLogger().info("Cinema4k playback " + roomId + ": frame " + snapshot.version()
                    + ", render " + (render / 1_000_000L) + " ms over the last 100 ticks.");
        }
        if (!session.audioStarted) {
            session.audioStarted = true;
            ResourcePackServer.Pack pack = packsByRoom.get(roomId);
            if (pack == null) {
                plugin.getLogger().warning("No audio pack ready for " + roomId + "; the movie plays without sound.");
            } else {
                for (Player p : session.members) {
                    if (p.isOnline()) {
                        p.playSound(p.getLocation(), pack.soundKey(), SoundCategory.MASTER, 1f, 1f);
                    }
                }
            }
        }
        if (session.finished) {
            stop(roomId);
        }
    }

    /** Stops the room's playback and removes its screen. Must be called on the main thread. */
    public void stop(String roomId) {
        Session session = sessions.remove(roomId);
        if (session == null) {
            return;
        }
        if (session.tick != null) {
            session.tick.cancel();
        }
        session.stream.close();
        session.wall.remove();
    }

    public void shutdown() {
        for (String id : List.copyOf(sessions.keySet())) {
            Session session = sessions.remove(id);
            if (session != null) {
                if (session.tick != null) {
                    session.tick.cancel();
                }
                session.stream.close();
            }
        }
        background.shutdownNow();
        packs.close();
    }

    /**
     * Publishes frames on a clock: frame i is due at start + i / fps. If decoding falls behind,
     * frames are skipped without converting them, so the picture stays on time with the audio.
     */
    private void decodeLoop(String roomId, Session session, long frameNanos) {
        int cols = session.wall.cols();
        int rows = session.wall.rows();
        int width = session.wall.pixelWidth();
        long start = -1;
        long index = 0;
        byte[] previous = null;
        try {
            while (sessions.containsKey(roomId) && session.stream.read()) {
                long now = System.nanoTime();
                if (start < 0) {
                    start = now;
                }
                long due = start + index * frameNanos;
                index++;
                if (now - due > frameNanos) {
                    continue; // behind the clock: skip this frame, do not convert it
                }
                long wait = due - now;
                if (wait > 0) {
                    Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L));
                }
                byte[] pixels = session.stream.dither();
                boolean[] changed = Wall.changedTiles(previous, pixels, width, cols, rows);
                session.buffer.publish(pixels, changed);
                previous = pixels;
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Playback stopped for " + roomId + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // The video ended or failed. The tick task removes the screen on the main thread.
        session.finished = true;
    }

    /** Map ids saved for this room, reused so each playback does not create new map files. */
    private MapView[] reusableMaps(String roomId, int count) {
        List<Integer> ids = mapIdsFile().getIntegerList(roomId);
        if (ids.size() != count) {
            return null;
        }
        MapView[] views = new MapView[count];
        for (int i = 0; i < count; i++) {
            views[i] = Bukkit.getMap(ids.get(i));
        }
        return views;
    }

    private void saveMapIds(String roomId, List<Integer> ids) {
        YamlConfiguration file = mapIdsFile();
        file.set(roomId, ids);
        try {
            file.save(mapIdsPath().toFile());
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save map ids for " + roomId + ": " + e.getMessage());
        }
    }

    private YamlConfiguration mapIdsFile() {
        return YamlConfiguration.loadConfiguration(mapIdsPath().toFile());
    }

    private Path mapIdsPath() {
        return plugin.getDataFolder().toPath().resolve("maps.yml");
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
