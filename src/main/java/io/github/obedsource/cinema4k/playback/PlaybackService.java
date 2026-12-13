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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.configuration.file.FileConfiguration;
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
import io.github.obedsource.cinema4k.video.VideoPipeline;
import io.github.obedsource.cinema4k.video.glyph.GlyphCodebook;
import io.github.obedsource.cinema4k.video.glyph.GlyphEncoder;
import io.github.obedsource.cinema4k.video.glyph.GlyphFont;
import io.github.obedsource.cinema4k.video.glyph.GlyphTrainer;

/**
 * Plays a room's video on its wall and its audio through a resource pack.
 *
 * <p><b>Clock.</b> One clock per playback, shared by picture and sound. The first frame is shown and
 * held still for {@code audio.start-delay-ms} (the client absorbs the cost of the new screen while
 * nothing moves). Then the sound is played and that instant becomes {@code t0}. Frame i is due at
 * {@code t0 + audio.offset-ms + i / fps}. A player whose pack loads late hears the audio from the
 * next segment boundary, in sync, instead of from the beginning.
 *
 * <p><b>Picture.</b> Two modes:
 * <ul>
 *   <li>{@code glyphs} (default): the video is drawn with text displays whose font is a tile
 *       dictionary learned from the video and shipped in the room's resource pack. A frame costs a
 *       few bytes per 8x8 tile, so 60 fps fits a normal connection, in full colour.</li>
 *   <li>{@code maps}: item frames with maps. NMS patches from the decoding thread, or the Bukkit
 *       {@code sendMap} fallback at about 20 fps.</li>
 * </ul>
 */
public final class PlaybackService implements Listener {

    private static final class Session {
        final Wall wall;                // maps mode only
        final GlyphScreen glyph;        // glyph mode only
        final GlyphEncoder encoder;     // glyph mode only
        final FrameBuffer buffer = new FrameBuffer();
        final FrameStream stream;
        final List<Integer> mapIds;
        final PatchSender patches;
        final List<Player> startMembers;
        /** The last frame each viewer has. Missing = the viewer still needs the whole frame. */
        final Map<UUID, byte[]> lastFrames = new ConcurrentHashMap<>();
        final AtomicLong sendNanos = new AtomicLong();
        final AtomicLong encodeNanos = new AtomicLong();
        final AtomicLong sentBytes = new AtomicLong();
        final AtomicLong skipped = new AtomicLong();
        final AtomicLong notReady = new AtomicLong();
        final AtomicLong shown = new AtomicLong();
        /** Players who already got the room's sound. A sound is only played after their pack loaded. */
        final Set<UUID> audioPlayed = ConcurrentHashMap.newKeySet();
        boolean warnedSlow;
        Thread thread;
        BukkitTask tick;
        int ticks;
        long lastSent;
        boolean audioStarted;
        /** Set by the decoding thread once frame 0 is on the wall. */
        volatile long firstFrameNanos;
        /** The shared clock: the instant the sound was started. 0 until then. */
        volatile long t0;
        volatile boolean finished;
        /** Read by the decoding thread; replaced by the main thread every few ticks. */
        volatile List<Player> viewers;
        Set<UUID> knownViewers = new HashSet<>();
        // Glyph scenes: which dictionary (and font) is on screen, and the next one loading.
        String roomId;
        List<Path> scenes = List.of();
        double sceneSeconds;
        int fps;
        int scene;
        java.util.concurrent.CompletableFuture<GlyphCodebook> nextScene;

        Session(Wall wall, GlyphScreen glyph, GlyphEncoder encoder, FrameStream stream, List<Player> members,
                PatchSender patches, List<Integer> mapIds) {
            this.wall = wall;
            this.glyph = glyph;
            this.encoder = encoder;
            this.stream = stream;
            this.startMembers = members;
            this.patches = patches;
            this.mapIds = mapIds;
            this.viewers = members;
        }

        boolean glyphMode() {
            return glyph != null;
        }
    }

    /**
     * A room's tile dictionaries: one per scene, each saved to {@code scenes[i]}. {@code first} is the
     * first scene's dictionary, already in memory.
     *
     * @param tile         glyph texture size in pixels (8 or 16)
     * @param sceneSeconds length of each scene; scene i starts at i * sceneSeconds
     */
    private record GlyphAssets(int cols, int rows, int tile, double sceneSeconds, List<Path> scenes,
                               GlyphCodebook first) {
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
    private final Map<String, Future<?>> packJobs = new ConcurrentHashMap<>();
    private final Map<String, GlyphAssets> glyphAssets = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private volatile Function<String, Collection<Player>> memberSource = id -> List.of();

    /** Players whose room pack is loaded on their client right now. */
    private final Set<UUID> packLoaded = ConcurrentHashMap.newKeySet();

    public PlaybackService(Plugin plugin, Messages messages, ResourcePackServer packs) {
        this.plugin = plugin;
        this.messages = messages;
        this.packs = packs;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    private FileConfiguration config() {
        return plugin.getConfig();
    }

    private boolean glyphModeConfigured() {
        return "glyphs".equalsIgnoreCase(config().getString("video.mode", "glyphs"));
    }

    /**
     * Logs every pack status change. When a player's pack finishes loading during a movie, the
     * screen appears for them on the next frame, and their sound joins at the next segment boundary.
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
            if (session.t0 == 0 || session.audioPlayed.contains(player.getUniqueId())
                    || !session.viewers.contains(player)) {
                continue;
            }
            joinAudioLate(entry.getKey(), session, player);
        }
    }

    /** Who is in a room right now. Set by the plugin so late joiners receive the picture too. */
    public void setMemberSource(Function<String, Collection<Player>> source) {
        this.memberSource = source;
    }

    // ------------------------------------------------------------------ pack

    /**
     * Builds the room's pack in the background, then sends it to everyone in the room. In glyph mode
     * the pack also carries the video's tile font; the dictionary is learned on the first play and
     * cached next to the video.
     */
    public void sendPack(Room room, Collection<Player> members) {
        Path dir = videoDir(room);
        Path audio = dir.resolve("audio").resolve("full.ogg");
        if (!Files.exists(audio)) {
            members.forEach(p -> messages.send(p, "video.not-ready"));
            return;
        }
        List<Player> targets = List.copyOf(members);
        Future<?> job = background.submit(() -> {
            try {
                Map<String, byte[]> extra = new LinkedHashMap<>();
                if (glyphModeConfigured()) {
                    try {
                        GlyphAssets assets = prepareGlyphs(room, extra);
                        glyphAssets.put(room.id(), assets);
                    } catch (Exception e) {
                        plugin.getLogger().log(Level.WARNING, "Cinema4k: could not prepare the glyph screen for "
                                + room.id() + "; this room will use maps.", e);
                        glyphAssets.remove(room.id());
                    }
                }
                List<Path> segments = audioSegments(dir.resolve("audio"));
                ResourcePackServer.Pack pack = packs.publish(room.id(), audio, segments, extra);
                packsByRoom.put(room.id(), pack);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    for (Player p : targets) {
                        if (p.isOnline()) {
                            p.setResourcePack(pack.url(), pack.sha1(), true);
                        }
                    }
                });
            } catch (IOException e) {
                plugin.getLogger().warning("Could not publish the pack for " + room.id() + ": " + e);
            }
        });
        packJobs.put(room.id(), job);
    }

    /** Glyph grid for a wall: the configured columns, and rows that keep the wall's shape. */
    private int[] glyphGrid(int wallPixelW, int wallPixelH) {
        int cols = Math.max(8, config().getInt("video.glyph.columns", 64));
        int rows = Math.max(1, (int) Math.round(cols * (double) wallPixelH / wallPixelW));
        return new int[] {cols, rows};
    }

    /**
     * Learns (or loads from cache) one dictionary per scene and adds each scene's font to the pack.
     * The video is cut into equal scenes of at least {@code min-scene-seconds}, at most {@code scenes}.
     */
    private GlyphAssets prepareGlyphs(Room room, Map<String, byte[]> packFiles) throws IOException, InterruptedException {
        Path dir = videoDir(room);
        Properties manifest = loadManifest(dir);
        int[] grid = glyphGrid(Integer.parseInt(manifest.getProperty("width")),
                Integer.parseInt(manifest.getProperty("height")));
        int tile = config().getInt("video.glyph.glyph-pixels", 16) >= 16 ? 16 : 8;
        int w = grid[0] * tile;
        int h = grid[1] * tile;
        int tops = 64;
        int leaves = Math.max(1, Math.min(GlyphFont.maxGlyphs(), config().getInt("video.glyph.tiles", 8192)) / tops);

        // Scene split. The duration comes from the audio segments written when the video was processed.
        double duration = Integer.parseInt(manifest.getProperty("audio-segments", "0"))
                * Double.parseDouble(manifest.getProperty("segment-seconds", "5"));
        int maxScenes = Math.max(1, config().getInt("video.glyph.scenes", 8));
        double minScene = Math.max(10, config().getDouble("video.glyph.min-scene-seconds", 60));
        int count = duration <= 0 ? 1 : (int) Math.max(1, Math.min(maxScenes, Math.ceil(duration / minScene)));
        double sceneSeconds = duration <= 0 ? Double.MAX_VALUE : duration / count;

        boolean crop = Boolean.parseBoolean(manifest.getProperty("crop", "false"));
        GlyphTrainer.Settings settings = new GlyphTrainer.Settings(
                config().getString("video.ffmpeg-path", "ffmpeg"), w, h, tile,
                VideoPipeline.scaleFilter(w, h, crop), tops, leaves, tile == 16 ? 40_000 : 120_000);
        Path source = Path.of(manifest.getProperty("source"));

        List<Path> scenes = new ArrayList<>(count);
        GlyphCodebook first = null;
        for (int i = 0; i < count; i++) {
            Path cache = dir.resolve("glyph").resolve("v2-" + w + "x" + h + "-g" + tile + "-" + (tops * leaves)
                    + "-scene" + i + "of" + count + ".bin");
            GlyphCodebook book;
            if (Files.exists(cache)) {
                book = GlyphCodebook.load(cache);
            } else {
                double start = count == 1 ? 0 : i * sceneSeconds;
                double length = (count == 1 || i == count - 1) ? -1 : sceneSeconds;
                book = GlyphTrainer.train(source, settings, start, length,
                        "room " + room.id() + " scene " + (i + 1) + "/" + count, plugin.getLogger());
                book.save(cache);
            }
            String name = GlyphScreen.fontName(room.id(), i);
            packFiles.put("assets/cinema4k/textures/font/" + name + ".png", book.sheetPng(GlyphFont.SHEET_ROW));
            packFiles.put("assets/cinema4k/font/" + name + ".json",
                    GlyphFont.fontJson("cinema4k", name, book.size()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            scenes.add(cache);
            if (i == 0) {
                first = book;
            }
        }
        plugin.getLogger().info("Cinema4k glyphs: room " + room.id() + " has " + count + " scene dictionaries of "
                + (tops * leaves) + " tiles, " + tile + "x" + tile + " px each.");
        return new GlyphAssets(grid[0], grid[1], tile, sceneSeconds, List.copyOf(scenes), first);
    }

    private static List<Path> audioSegments(Path audioDir) throws IOException {
        if (!Files.isDirectory(audioDir)) {
            return List.of();
        }
        try (var files = Files.list(audioDir)) {
            return files.filter(p -> p.getFileName().toString().matches("a\\d{5}\\.ogg")).sorted().toList();
        }
    }

    // ----------------------------------------------------------------- start

    /** Starts the picture and sound for a room. Must be called on the main thread. */
    public void start(Room room, Collection<Player> members) {
        start(room, members, 0);
    }

    private void start(Room room, Collection<Player> members, int waitedSeconds) {
        if (sessions.containsKey(room.id())) {
            return;
        }
        // Glyph mode needs the room's dictionary and pack. If they are still being built, wait.
        if (glyphModeConfigured()) {
            Future<?> job = packJobs.get(room.id());
            int maxWait = config().getInt("video.glyph.max-prepare-seconds", 300);
            if (job != null && !job.isDone() && waitedSeconds < maxWait) {
                if (waitedSeconds % 10 == 0) {
                    plugin.getLogger().info("Cinema4k: preparing the glyph screen for " + room.id()
                            + " (" + waitedSeconds + " s)...");
                }
                Bukkit.getScheduler().runTaskLater(plugin, () -> start(room, members, waitedSeconds + 1), 20L);
                return;
            }
        }
        Properties manifest;
        try {
            manifest = loadManifest(videoDir(room));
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
        String ffmpeg = config().getString("video.ffmpeg-path", "ffmpeg");

        Session active = null;
        GlyphAssets assets = glyphModeConfigured() ? glyphAssets.get(room.id()) : null;
        if (assets != null) {
            active = startGlyphs(room, members, assets, world, min, max, side, source, crop, ffmpeg);
        } else if (glyphModeConfigured()) {
            plugin.getLogger().warning("Cinema4k: no glyph dictionary for " + room.id()
                    + " (was the pack sent?); falling back to maps.");
        }
        if (active == null) {
            active = startMaps(room, members, world, min, max, side, width, height, fps, source, crop, ordered, ffmpeg);
        }
        if (active == null) {
            return;
        }
        Session session = active;
        int playFps = session.glyphMode() ? Math.max(1, config().getInt("video.glyph.fps", 60)) : fps;
        sessions.put(room.id(), session);
        session.thread = new Thread(() -> decodeLoop(room.id(), session, playFps),
                "Cinema4k-Decode-" + room.id());
        session.thread.setDaemon(true);
        session.thread.start();
        session.tick = Bukkit.getScheduler().runTaskTimer(plugin, () -> tick(room.id(), session), 1L, 1L);
    }

    private Session startGlyphs(Room room, Collection<Player> members, GlyphAssets assets, World world,
                                int[] min, int[] max, BlockFace side, Path source, boolean crop, String ffmpeg) {
        GlyphScreen screen;
        try {
            screen = GlyphScreen.build(world, min, max, side, assets.cols(), assets.rows(),
                    GlyphScreen.fontKey(room.id(), 0),
                    config().getBoolean("video.glyph.flip", false),
                    config().getDouble("video.glyph.y-offset-rows", 0.0),
                    members.stream().filter(Player::isOnline).findFirst().orElse(null));
            screen.setColumns(assets.cols());
        } catch (Throwable t) {
            // Unsupported server internals (for example a Spigot server or a changed packet).
            plugin.getLogger().log(Level.WARNING, "Cinema4k: the glyph screen is not supported on this server;"
                    + " falling back to maps.", t);
            return null;
        }
        int fps = Math.max(1, config().getInt("video.glyph.fps", 60));
        int w = assets.cols() * assets.tile();
        int h = assets.rows() * assets.tile();
        FrameStream stream;
        try {
            stream = new FrameStream(ffmpeg, source, 0, w, h, fps, crop, true);
        } catch (IOException e) {
            members.forEach(p -> messages.send(p, "video.failed", "%reason%", "ffmpeg did not start"));
            return null;
        }
        GlyphEncoder encoder = new GlyphEncoder(assets.first(), assets.cols(), assets.rows(),
                config().getInt("video.glyph.beam", 1),
                config().getInt("video.glyph.skip-threshold", 768),
                Math.max(1, config().getInt("video.glyph.threads", Math.max(1, Runtime.getRuntime().availableProcessors() / 2))));
        plugin.getLogger().info("Cinema4k: room " + room.id() + " plays in glyph mode, " + assets.cols() + "x"
                + assets.rows() + " glyphs (" + w + "x" + h + " px) at " + fps + " fps, "
                + assets.scenes().size() + " scene(s).");
        Session session = new Session(null, screen, encoder, stream, List.copyOf(members), null, List.of());
        session.roomId = room.id();
        session.scenes = assets.scenes();
        session.sceneSeconds = assets.sceneSeconds();
        session.fps = fps;
        session.scene = 0;
        session.nextScene = prefetchScene(session, 1);
        return session;
    }

    private Session startMaps(Room room, Collection<Player> members, World world, int[] min, int[] max,
                              BlockFace side, int width, int height, int fps, Path source, boolean crop,
                              boolean ordered, String ffmpeg) {
        PatchSender patches = config().getBoolean("video.nms", true) ? PatchSender.nmsOrNull() : null;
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
            stream = new FrameStream(ffmpeg, source, 0, width, height, fps, crop, ordered);
        } catch (IOException e) {
            wall.remove();
            members.forEach(p -> messages.send(p, "video.failed", "%reason%", "ffmpeg did not start"));
            return null;
        }
        return new Session(wall, null, null, stream, List.copyOf(members), patches, mapIds);
    }

    // ------------------------------------------------------------------ tick

    /** Runs every server tick on the main thread: viewers, Bukkit map sends, audio start, logs. */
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

        if (!session.glyphMode()) {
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
            }
        }

        // Start the sound once frame 0 has been on the wall for the start delay and every viewer has
        // the pack (or the wait ran out). That instant is t0, the clock for picture and sound.
        if (!session.audioStarted && session.firstFrameNanos != 0) {
            long held = System.nanoTime() - session.firstFrameNanos;
            boolean everyoneReady = session.viewers.stream()
                    .allMatch(p -> !p.isOnline() || packLoaded.contains(p.getUniqueId()));
            long maxWait = config().getLong("audio.max-pack-wait-ms", 15000) * 1_000_000L;
            if (held >= config().getLong("audio.start-delay-ms", 1000) * 1_000_000L
                    && (everyoneReady || held >= maxWait)) {
                session.audioStarted = true;
                startAudio(roomId, session);
                session.t0 = System.nanoTime();
            }
        }

        if (session.ticks % 100 == 0) {
            logStats(roomId, session);
        }
        if (session.finished) {
            stop(roomId);
        }
    }

    private void logStats(String roomId, Session session) {
        long shown = session.shown.getAndSet(0);
        long skippedFrames = session.skipped.getAndSet(0);
        long encode = session.encodeNanos.getAndSet(0);
        long send = session.sendNanos.getAndSet(0);
        if (session.glyphMode()) {
            long bytes = session.glyph.sentBytes.getAndSet(0);
            long dropped = session.glyph.droppedFrames.getAndSet(0);
            plugin.getLogger().info(String.format(java.util.Locale.ROOT,
                    "Cinema4k playback %s (glyphs): %.1f fps shown, encode %.2f ms/frame, send %.2f ms/frame,"
                            + " ~%d KB/s per viewer, %d frames skipped by the decoder, %d viewer-frames waited.",
                    roomId, shown / 5.0, shown == 0 ? 0 : encode / 1e6 / shown, shown == 0 ? 0 : send / 1e6 / shown,
                    bytes / 1024 / 5 / Math.max(1, session.viewers.size()), skippedFrames, dropped));
        } else {
            long render = session.wall.drainRenderNanos();
            long bytes = session.sentBytes.getAndSet(0);
            long notReady = session.notReady.getAndSet(0);
            plugin.getLogger().info("Cinema4k playback " + roomId + ": " + (shown / 5.0) + " fps shown, render "
                    + (render / 1_000_000L) + " ms, send " + (send / 1_000_000L) + " ms, sent " + (bytes / 1024)
                    + " KB, skipped " + skippedFrames + " frames, " + notReady
                    + " viewer-frames waited over the last 100 ticks"
                    + (session.patches != null ? " (NMS)" : " (Bukkit)") + ".");
        }
    }

    // ----------------------------------------------------------------- audio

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
                playMovieSound(p, pack.soundKey());
            } else {
                plugin.getLogger().info("Cinema4k: " + p.getName()
                        + " has not loaded the pack yet; their sound joins at the next segment once it loads.");
            }
        }
    }

    /**
     * Sound for a player who was not ready when the movie started. Minecraft cannot start a sound
     * part-way, so the player waits for the next segment boundary and hears that segment, in sync.
     */
    private void joinAudioLate(String roomId, Session session, Player player) {
        ResourcePackServer.Pack pack = packsByRoom.get(roomId);
        if (pack == null || pack.segmentCount() == 0) {
            return;
        }
        double segment = config().getDouble("audio.segment-seconds", 5.0);
        double elapsed = (System.nanoTime() - session.t0) / 1e9;
        int index = (int) Math.ceil(elapsed / segment);
        if (index >= pack.segmentCount()) {
            return;
        }
        double wait = index * segment - elapsed;
        session.audioPlayed.add(player.getUniqueId());
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline() && sessions.get(roomId) == session) {
                playMovieSound(player, pack.segmentKey(index));
            }
        }, Math.max(0L, Math.round(wait * 20.0)));
    }

    /** The sound follows the player, so walking around the room does not fade it. */
    private static void playMovieSound(Player p, String key) {
        p.playSound(p, key, SoundCategory.MASTER, 1f, 1f);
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

    // ------------------------------------------------------------------ stop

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
        if (session.wall != null) {
            session.wall.remove();
        }
        // The glyph screen is removed by the decoding thread when it sees the session is gone.
    }

    public void shutdown() {
        for (String id : List.copyOf(sessions.keySet())) {
            Session session = sessions.remove(id);
            if (session != null) {
                if (session.tick != null) {
                    session.tick.cancel();
                }
                session.stream.close();
                if (session.glyph != null) {
                    session.glyph.destroy();
                }
            }
        }
        background.shutdownNow();
        packs.close();
    }

    // ---------------------------------------------------------------- decode

    /**
     * Shows frame 0 and holds it until the sound starts (t0). Then frame i is due at
     * t0 + offset + i / fps. If decoding falls behind, frames are skipped without converting them,
     * at most fps / 5 in a row so the picture never freezes.
     */
    private void decodeLoop(String roomId, Session session, int fps) {
        long frameNanos = 1_000_000_000L / fps;
        int maxSkipInRow = Math.max(1, fps / 5);
        int skippedInRow = 0;
        long offset = config().getLong("audio.offset-ms", 0) * 1_000_000L;
        long index = 0;
        long published = 0;
        byte[] previous = null;
        try {
            // Frame 0: shown at once, then held still until the sound starts.
            if (!session.stream.read()) {
                session.finished = true;
                return;
            }
            previous = showFrame(session, null, published++, 0);
            session.firstFrameNanos = System.nanoTime();
            while (session.t0 == 0 && sessions.get(roomId) == session) {
                LockSupport.parkNanos(20_000_000L);
                if (session.glyphMode()) {
                    pushGlyphs(session); // spawns the screen for viewers whose pack just loaded
                }
            }
            index = 1;
            while (sessions.get(roomId) == session && session.stream.read()) {
                long now = System.nanoTime();
                long due = session.t0 + offset + index * 1_000_000_000L / fps;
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
                            + " Lower the fps or the screen size.");
                }
                sleepUntil(due);
                previous = showFrame(session, previous, published++, index - 1);
            }
        } catch (Throwable t) {
            // Any failure here would otherwise stop the thread silently and freeze the wall.
            plugin.getLogger().log(Level.SEVERE, "Playback crashed for " + roomId, t);
        } finally {
            if (session.glyph != null) {
                session.glyph.destroy();
                session.encoder.close();
            }
        }
        // The video ended or failed. The tick task removes the screen on the main thread.
        session.finished = true;
    }

    /** Encodes and sends the frame most recently read. Returns what the maps path diffs against next. */
    private byte[] showFrame(Session session, byte[] previous, long published, long frameIndex) {
        session.shown.incrementAndGet();
        if (session.glyphMode()) {
            long start = System.nanoTime();
            switchSceneIfNeeded(session, frameIndex);
            boolean[] changed = session.encoder.encode(session.stream.rgb());
            session.glyph.update(changed, session.encoder::rowText, GlyphScreen.fontKey(session.roomId, session.scene));
            long encoded = System.nanoTime();
            session.encodeNanos.addAndGet(encoded - start);
            pushGlyphs(session);
            session.sendNanos.addAndGet(System.nanoTime() - encoded);
            return null;
        }
        int cols = session.wall.cols();
        int rows = session.wall.rows();
        int width = session.wall.pixelWidth();
        byte[] pixels = session.stream.dither();
        boolean[] changed = Wall.changedTiles(previous, pixels, width, cols, rows);
        session.buffer.publish(pixels, changed);
        if (session.patches != null) {
            long sendStart = System.nanoTime();
            sendFrame(session, pixels, published);
            session.sendNanos.addAndGet(System.nanoTime() - sendStart);
        }
        return pixels;
    }

    /** Glyph viewers are only those whose pack (with the font) is loaded; others would see boxes. */
    private void pushGlyphs(Session session) {
        List<Player> ready = new ArrayList<>(session.viewers.size());
        for (Player p : session.viewers) {
            if (packLoaded.contains(p.getUniqueId())) {
                ready.add(p);
            }
        }
        session.glyph.push(ready);
    }

    /**
     * At a scene boundary: swap in that scene's dictionary (prefetched while the previous scene
     * played) and its font. The encoder then sends every row once with the new font.
     */
    private void switchSceneIfNeeded(Session session, long frameIndex) {
        if (session.scenes.size() <= 1) {
            return;
        }
        double t = frameIndex / (double) session.fps;
        int wanted = (int) Math.min(session.scenes.size() - 1, Math.floor(t / session.sceneSeconds));
        if (wanted == session.scene) {
            return;
        }
        GlyphCodebook book = null;
        try {
            if (wanted == session.scene + 1 && session.nextScene != null) {
                book = session.nextScene.join();
            }
            if (book == null) {
                book = GlyphCodebook.load(session.scenes.get(wanted));
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Cinema4k: could not load scene " + wanted + "; keeping scene "
                    + session.scene + ".", e);
            session.sceneSeconds = Double.MAX_VALUE; // stop retrying every frame
            return;
        }
        session.encoder.setBook(book);
        session.scene = wanted;
        session.nextScene = prefetchScene(session, wanted + 1);
    }

    private java.util.concurrent.CompletableFuture<GlyphCodebook> prefetchScene(Session session, int index) {
        if (index >= session.scenes.size()) {
            return null;
        }
        Path file = session.scenes.get(index);
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return GlyphCodebook.load(file);
            } catch (IOException e) {
                return null;
            }
        });
    }

    private static Properties loadManifest(Path dir) throws IOException {
        Properties manifest = new Properties();
        try (InputStream in = Files.newInputStream(dir.resolve("manifest.properties"))) {
            manifest.load(in);
        }
        return manifest;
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
