package io.github.obedsource.cinema4k.playback;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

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
 * <p>Sync model: one clock per playback. Frame i is due at start + i / fps. The decoding thread
 * publishes frames on that clock and skips any it is behind on.
 *
 * <p>Two ways to get pixels to players:
 * <ul>
 *   <li>NMS (when available): the decoding thread sends patches of the changed area straight to
 *       each viewer. No renderer is attached to the maps, so Minecraft's item frame sync cannot
 *       overwrite them.</li>
 *   <li>Bukkit fallback: the main thread sends whole changed tiles with {@code Player.sendMap},
 *       once per tick (at most 20 per second).</li>
 * </ul>
 */
public final class PlaybackService {

    private static final class Session {
        final Wall wall;
        final FrameBuffer buffer = new FrameBuffer();
        final FrameStream stream;
        final List<Integer> mapIds;
        final PatchSender patches;
        final List<Player> startMembers;
        final AtomicBoolean needsKeyframe = new AtomicBoolean(true);
        final AtomicLong sendNanos = new AtomicLong();
        final AtomicLong sentBytes = new AtomicLong();
        Thread thread;
        BukkitTask tick;
        int ticks;
        long lastSent;
        boolean audioStarted;
        volatile boolean finished;
        /** Read by the decoding thread (NMS path); replaced by the main thread every few ticks. */
        volatile List<Player> viewers;
        Set<UUID> knownViewers = new HashSet<>();

        Session(Wall wall, FrameStream stream, List<Player> members, PatchSender patches, List<Integer> mapIds) {
            this.wall = wall;
            this.stream = stream;
            this.startMembers = members;
            this.patches = patches;
            this.mapIds = mapIds;
            this.viewers = members;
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
    private volatile Function<String, Collection<Player>> memberSource = id -> List.of();

    public PlaybackService(Plugin plugin, Messages messages, ResourcePackServer packs) {
        this.plugin = plugin;
        this.messages = messages;
        this.packs = packs;
    }

    /** Who is in a room right now. Set by the plugin so late joiners receive the picture too. */
    public void setMemberSource(Function<String, Collection<Player>> source) {
        this.memberSource = source;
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

        PatchSender patches = plugin.getConfig().getBoolean("video.nms", true) ? PatchSender.nmsOrNull() : null;
        if (patches == null) {
            plugin.getLogger().info("Cinema4k: using the Bukkit map path (about 20 fps max).");
        }

        int cols = width / Wall.TILE;
        int rows = height / Wall.TILE;
        MapView[] existing = reusableMaps(room.id(), cols * rows);
        Wall wall = Wall.build(world, min, max, side, cols, rows, existing, patches == null);
        List<Integer> mapIds = wall.mapIds();
        saveMapIds(room.id(), mapIds);

        FrameStream stream;
        try {
            stream = new FrameStream(plugin.getConfig().getString("video.ffmpeg-path", "ffmpeg"),
                    source, 0, width, height, fps, crop, ordered);
        } catch (IOException e) {
            wall.remove();
            members.forEach(p -> messages.send(p, "video.failed", "%reason%", "ffmpeg did not start"));
            return;
        }

        long frameNanos = 1_000_000_000L / Math.max(1, fps);
        Session active = new Session(wall, stream, List.copyOf(members), patches, mapIds);
        active.thread = new Thread(() -> decodeLoop(room.id(), active, frameNanos),
                "Cinema4k-Decode-" + room.id());
        active.thread.setDaemon(true);
        sessions.put(room.id(), active);
        active.thread.start();

        active.tick = Bukkit.getScheduler().runTaskTimer(plugin, () -> tick(room.id(), active), 1L, 1L);
    }

    /** Runs every server tick on the main thread. Refreshes viewers, sets the wall frame, starts the audio. */
    private void tick(String roomId, Session session) {
        if (sessions.get(roomId) != session) {
            if (session.tick != null) {
                session.tick.cancel();
            }
            return;
        }
        session.ticks++;
        if (session.ticks % 10 == 1) {
            refreshViewers(roomId, session);
        }

        FrameBuffer.Snapshot snapshot = session.buffer.latest();
        if (snapshot != null) {
            session.wall.setCurrent(snapshot);
            if (session.patches == null && snapshot.version() != session.lastSent) {
                // Bukkit path: send changed tiles. If a frame was missed, the diff is not enough: send all.
                boolean[] changed = snapshot.version() == session.lastSent + 1
                        ? snapshot.changed()
                        : Wall.allTiles(session.wall.cols() * session.wall.rows());
                session.wall.sendChanged(session.viewers, changed);
            }
            session.lastSent = snapshot.version();

            if (session.ticks % 100 == 0) {
                long render = session.wall.drainRenderNanos();
                long send = session.sendNanos.getAndSet(0);
                long bytes = session.sentBytes.getAndSet(0);
                plugin.getLogger().info("Cinema4k playback " + roomId + ": frame " + snapshot.version()
                        + ", render " + (render / 1_000_000L) + " ms, send " + (send / 1_000_000L)
                        + " ms, sent " + (bytes / 1024) + " KB over the last 100 ticks"
                        + (session.patches != null ? " (NMS)" : " (Bukkit)") + ".");
            }
            if (!session.audioStarted) {
                session.audioStarted = true;
                startAudio(roomId, session);
            }
        }
        if (session.finished) {
            stop(roomId);
        }
    }

    private void startAudio(String roomId, Session session) {
        ResourcePackServer.Pack pack = packsByRoom.get(roomId);
        if (pack == null) {
            plugin.getLogger().warning("No audio pack ready for " + roomId + "; the movie plays without sound.");
            return;
        }
        for (Player p : session.viewers) {
            if (p.isOnline()) {
                p.playSound(p.getLocation(), pack.soundKey(), SoundCategory.MASTER, 1f, 1f);
            }
        }
    }

    /** Updates the viewer list. A player who was not in the room before gets a full keyframe. */
    private void refreshViewers(String roomId, Session session) {
        List<Player> now = List.copyOf(memberSource.apply(roomId));
        Set<UUID> ids = new HashSet<>();
        for (Player p : now) {
            ids.add(p.getUniqueId());
            if (!session.knownViewers.contains(p.getUniqueId())) {
                session.needsKeyframe.set(true);
            }
        }
        session.knownViewers = ids;
        session.viewers = now;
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
        int keyframeEvery = (int) Math.max(1, 2_000_000_000L / frameNanos);
        long start = -1;
        long index = 0;
        long published = 0;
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

                if (session.patches != null) {
                    boolean keyframe = previous == null || published % keyframeEvery == 0
                            || session.needsKeyframe.getAndSet(false);
                    long sendStart = System.nanoTime();
                    sendPatches(session, previous, pixels, changed, width, keyframe);
                    session.sendNanos.addAndGet(System.nanoTime() - sendStart);
                }
                previous = pixels;
                published++;
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Playback stopped for " + roomId + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // The video ended or failed. The tick task removes the screen on the main thread.
        session.finished = true;
    }

    /** Sends the changed area of each changed tile (or the whole tile on a keyframe) to every viewer. */
    private static void sendPatches(Session s, byte[] previous, byte[] next, boolean[] changed,
                                    int width, boolean keyframe) {
        List<Player> viewers = s.viewers;
        if (viewers.isEmpty()) {
            return;
        }
        int cols = s.wall.cols();
        int rows = s.wall.rows();
        int tile = Wall.TILE;
        for (int ty = 0; ty < rows; ty++) {
            for (int tx = 0; tx < cols; tx++) {
                int index = ty * cols + tx;
                if (!keyframe && !changed[index]) {
                    continue;
                }
                int base = ty * tile * width + tx * tile;
                int minX = tile;
                int minY = tile;
                int maxX = -1;
                int maxY = -1;
                if (keyframe) {
                    minX = 0;
                    minY = 0;
                    maxX = tile - 1;
                    maxY = tile - 1;
                } else {
                    for (int y = 0; y < tile; y++) {
                        int row = base + y * width;
                        for (int x = 0; x < tile; x++) {
                            if (previous[row + x] != next[row + x]) {
                                if (x < minX) minX = x;
                                if (x > maxX) maxX = x;
                                if (y < minY) minY = y;
                                if (y > maxY) maxY = y;
                            }
                        }
                    }
                }
                if (maxX < 0) {
                    continue;
                }
                int w = maxX - minX + 1;
                int h = maxY - minY + 1;
                byte[] patch = new byte[w * h];
                for (int y = 0; y < h; y++) {
                    System.arraycopy(next, base + (minY + y) * width + minX, patch, y * w, w);
                }
                int mapId = s.mapIds.get(index);
                for (Player p : viewers) {
                    if (p.isOnline()) {
                        s.patches.sendPatch(p, mapId, minX, minY, w, h, patch);
                        s.sentBytes.addAndGet(patch.length);
                    }
                }
            }
        }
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
