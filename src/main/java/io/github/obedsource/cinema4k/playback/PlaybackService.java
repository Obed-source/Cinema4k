package io.github.obedsource.cinema4k.playback;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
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
public final class PlaybackService implements Listener {

    private static final class Session {
        final Wall wall;
        final FrameBuffer buffer = new FrameBuffer();
        final FrameStream stream;
        final List<Integer> mapIds;
        final PatchSender patches;
        final List<Player> startMembers;
        /** The last frame each viewer has. Missing = the viewer still needs the whole frame. */
        final Map<UUID, byte[]> lastFrames = new ConcurrentHashMap<>();
        final AtomicLong sendNanos = new AtomicLong();
        final AtomicLong sentBytes = new AtomicLong();
        final AtomicLong skipped = new AtomicLong();
        final AtomicLong notReady = new AtomicLong();
        /** Players who already got the room's sound. A sound is only played after their pack loaded. */
        final Set<UUID> audioPlayed = ConcurrentHashMap.newKeySet();
        boolean warnedSlow;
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

    /** Players whose audio pack is loaded on their client right now. */
    private final Set<UUID> packLoaded = ConcurrentHashMap.newKeySet();

    public PlaybackService(Plugin plugin, Messages messages, ResourcePackServer packs) {
        this.plugin = plugin;
        this.messages = messages;
        this.packs = packs;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    /**
     * Logs every pack status change so it is visible why sound does or does not play. When a player's
     * pack finishes loading during a movie, their sound starts right away.
     */
    @EventHandler
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        Player player = event.getPlayer();
        plugin.getLogger().info("Cinema4k: " + player.getName() + " resource pack status: " + event.getStatus());
        if (event.getStatus() != PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED) {
            packLoaded.remove(player.getUniqueId());
            return;
        }
        packLoaded.add(player.getUniqueId());
        for (Map.Entry<String, Session> entry : sessions.entrySet()) {
            Session session = entry.getValue();
            if (!session.audioStarted || session.audioPlayed.contains(player.getUniqueId())
                    || !session.viewers.contains(player)) {
                continue;
            }
            ResourcePackServer.Pack pack = packsByRoom.get(entry.getKey());
            if (pack != null) {
                session.audioPlayed.add(player.getUniqueId());
                player.playSound(player.getLocation(), pack.soundKey(), SoundCategory.MASTER, 1f, 1f);
            }
        }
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
                long skippedFrames = session.skipped.getAndSet(0);
                long notReady = session.notReady.getAndSet(0);
                plugin.getLogger().info("Cinema4k playback " + roomId + ": frame " + snapshot.version()
                        + ", render " + (render / 1_000_000L) + " ms, send " + (send / 1_000_000L)
                        + " ms, sent " + (bytes / 1024) + " KB, skipped " + skippedFrames
                        + " frames, " + notReady + " viewer-frames waited over the last 100 ticks"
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
            if (!p.isOnline()) {
                continue;
            }
            if (packLoaded.contains(p.getUniqueId())) {
                session.audioPlayed.add(p.getUniqueId());
                p.playSound(p.getLocation(), pack.soundKey(), SoundCategory.MASTER, 1f, 1f);
            } else {
                plugin.getLogger().info("Cinema4k: " + p.getName()
                        + " has not loaded the audio pack yet; the sound starts when it loads.");
            }
        }
    }

    /**
     * Updates the viewer list. A new viewer has no entry in {@code lastFrames}, so it gets the whole
     * frame. A viewer who left is forgotten.
     */
    private void refreshViewers(String roomId, Session session) {
        List<Player> now = List.copyOf(memberSource.apply(roomId));
        Set<UUID> ids = new HashSet<>();
        for (Player p : now) {
            ids.add(p.getUniqueId());
        }
        for (UUID gone : session.knownViewers) {
            if (!ids.contains(gone)) {
                session.lastFrames.remove(gone);
            }
        }
        session.knownViewers = ids;
        session.viewers = now;
    }

    /**
     * Waits until {@code due} with about 1 ms of accuracy. {@code Thread.sleep} can oversleep by a
     * whole frame on Windows (its timer resolution is ~15.6 ms), so the last part is a spin.
     */
    static void sleepUntil(long due) {
        long left;
        while ((left = due - System.nanoTime()) > 1_500_000L) {
            LockSupport.parkNanos(left - 1_000_000L);
        }
        while (System.nanoTime() < due) {
            Thread.onSpinWait();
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
        int fps = (int) Math.max(1, 1_000_000_000L / frameNanos);
        // Never skip more than this many frames in a row: at least ~5 fps reach the wall, even when
        // the decoder cannot keep up. Without this, one slow stretch could freeze the picture.
        int maxSkipInRow = Math.max(1, fps / 5);
        int skippedInRow = 0;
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
                long late = now - due;
                if (late > frameNanos && skippedInRow < maxSkipInRow) {
                    skippedInRow++;
                    session.skipped.incrementAndGet();
                    continue; // behind the clock: skip this frame, do not convert it
                }
                skippedInRow = 0;
                if (late > 1_000_000_000L && !session.warnedSlow) {
                    session.warnedSlow = true;
                    plugin.getLogger().warning("Cinema4k: the decoder is slower than " + fps
                            + " fps for room " + roomId + "; the picture will lag behind the audio."
                            + " Lower fps, use a smaller wall, or pre-render the video.");
                }
                sleepUntil(due);
                byte[] pixels = session.stream.dither();
                boolean[] changed = Wall.changedTiles(previous, pixels, width, cols, rows);
                session.buffer.publish(pixels, changed);

                if (session.patches != null) {
                    long sendStart = System.nanoTime();
                    sendFrame(session, pixels, published);
                    session.sendNanos.addAndGet(System.nanoTime() - sendStart);
                }
                previous = pixels;
                published++;
            }
        } catch (Throwable t) {
            // Any failure here would otherwise stop the thread silently and freeze the wall.
            plugin.getLogger().log(Level.SEVERE, "Playback crashed for " + roomId, t);
        }
        // The video ended or failed. The tick task removes the screen on the main thread.
        session.finished = true;
    }

    /**
     * Sends one frame to every viewer as a single bundle. Each viewer's diff is taken against the
     * last frame that viewer actually received, so a slow connection never gets a broken picture.
     * A viewer whose connection is still busy skips this frame and catches up on the next one.
     *
     * <p>Every 4th frame, one tile is resent whole, rotating across the wall. This repairs anything
     * lost or changed on the client without a periodic full-wall spike.
     */
    private static void sendFrame(Session s, byte[] next, long published) {
        List<Player> viewers = s.viewers;
        if (viewers.isEmpty()) {
            return;
        }
        // Viewers with the same base frame share one set of packets.
        IdentityHashMap<byte[], List<Player>> groups = new IdentityHashMap<>();
        for (Player p : viewers) {
            if (!p.isOnline()) {
                continue;
            }
            if (!s.patches.ready(p)) {
                s.notReady.incrementAndGet();
                continue;
            }
            groups.computeIfAbsent(s.lastFrames.get(p.getUniqueId()), k -> new ArrayList<>()).add(p);
        }
        int tiles = s.mapIds.size();
        int refresh = published % 4 == 0 ? (int) ((published / 4) % tiles) : -1;

        for (Map.Entry<byte[], List<Player>> group : groups.entrySet()) {
            long[] bytes = new long[1];
            List<Object> packets = buildPatches(s, group.getKey(), next, refresh, bytes);
            for (Player p : group.getValue()) {
                if (!packets.isEmpty()) {
                    s.patches.sendFrame(p, packets);
                    s.sentBytes.addAndGet(bytes[0]);
                }
                s.lastFrames.put(p.getUniqueId(), next);
            }
        }
    }

    /** Patch packets that turn {@code base} into {@code next}. A null base means the whole frame. */
    private static List<Object> buildPatches(Session s, byte[] base, byte[] next, int refreshTile, long[] bytesOut) {
        List<Object> out = new ArrayList<>();
        int cols = s.wall.cols();
        int rows = s.wall.rows();
        int width = s.wall.pixelWidth();
        int tile = Wall.TILE;
        for (int ty = 0; ty < rows; ty++) {
            for (int tx = 0; tx < cols; tx++) {
                int index = ty * cols + tx;
                int origin = ty * tile * width + tx * tile;
                int minX = 0;
                int minY = 0;
                int maxX = tile - 1;
                int maxY = tile - 1;
                if (base != null && index != refreshTile) {
                    minX = tile;
                    minY = tile;
                    maxX = -1;
                    maxY = -1;
                    for (int y = 0; y < tile; y++) {
                        int row = origin + y * width;
                        if (Arrays.equals(base, row, row + tile, next, row, row + tile)) {
                            continue;
                        }
                        for (int x = 0; x < tile; x++) {
                            if (base[row + x] != next[row + x]) {
                                if (x < minX) minX = x;
                                if (x > maxX) maxX = x;
                                if (y < minY) minY = y;
                                if (y > maxY) maxY = y;
                            }
                        }
                    }
                    if (maxX < 0) {
                        continue;
                    }
                }
                int w = maxX - minX + 1;
                int h = maxY - minY + 1;
                byte[] data = new byte[w * h];
                for (int y = 0; y < h; y++) {
                    System.arraycopy(next, origin + (minY + y) * width + minX, data, y * w, w);
                }
                bytesOut[0] += data.length;
                out.add(s.patches.patch(s.mapIds.get(index), minX, minY, w, h, data));
            }
        }
        return out;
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
