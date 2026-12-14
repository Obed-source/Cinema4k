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
import java.util.concurrent.atomic.AtomicReference;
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
import io.github.obedsource.cinema4k.video.MapColorDither;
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

    /** Opens the decoder at a given time in the video. Used to jump after a long stall. */
    @FunctionalInterface
    private interface Reopen {
        FrameStream at(double seconds, int fps) throws IOException;
    }

    private static final class Session {
        final Wall wall;                // maps mode only
        final GlyphScreen glyph;        // glyph mode only
        final GlyphEncoder encoder;     // glyph mode only
        final FrameBuffer buffer = new FrameBuffer();
        volatile FrameStream stream;
        // Maps sending (set in startMaps): see buildPatches.
        int minChangedPixels;
        long budgetBytesPerFrame;
        int refreshEvery = 4;
        int[] stale = new int[0];
        /** Late joiners: the next audio segment each one is due to hear (main thread only). */
        final Map<UUID, Integer> lateAudio = new java.util.HashMap<>();
        /** Set when the session is created; null only in tests. */
        Reopen reopen;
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
        /** Set by the sender thread once frame 0 has been written to every viewer's connection. */
        volatile long firstSentNanos;
        /** Decoding rate in use now (lowered automatically when the server cannot keep up). */
        volatile int decodeFps;
        /** How far the picture was behind the sound at the last frame, in ms. */
        volatile long lagMs;
        /** The shared clock: the instant the sound was started. 0 until then. */
        volatile long t0;
        volatile boolean finished;
        /** The newest frame the decoder produced for the sender; replaced when the sender is busy. */
        final AtomicReference<PendingFrame> pending = new AtomicReference<>();
        /** Read by the decoding thread; replaced by the main thread every few ticks. */
        volatile List<Player> viewers;
        Set<UUID> knownViewers = new HashSet<>();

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

    /** A room's tile dictionary and the grid it was learned for. */
    private record GlyphAssets(GlyphCodebook book, int cols, int rows) {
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
        return "glyphs".equalsIgnoreCase(config().getString("video.mode", "maps"));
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
        // A viewer whose pack loads after the start hears the movie from the next segment boundary.
        for (Map.Entry<String, Session> entry : sessions.entrySet()) {
            Session session = entry.getValue();
            if (session.t0 != 0 && !session.audioPlayed.contains(player.getUniqueId())
                    && session.viewers.contains(player)) {
                joinAudioLate(entry.getKey(), session, player);
            }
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
                        GlyphAssets assets = prepareGlyphs(room);
                        String sheet = "screen_" + room.id();
                        extra.put("assets/cinema4k/textures/font/" + sheet + ".png",
                                assets.book().sheetPng(GlyphFont.SHEET_ROW));
                        extra.put("assets/cinema4k/font/" + sheet + ".json",
                                GlyphFont.fontJson("cinema4k", sheet, assets.book().size())
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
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

    private GlyphAssets prepareGlyphs(Room room) throws IOException, InterruptedException {
        Properties manifest = loadManifest(videoDir(room));
        int[] grid = glyphGrid(Integer.parseInt(manifest.getProperty("width")),
                Integer.parseInt(manifest.getProperty("height")));
        int w = grid[0] * GlyphCodebook.TILE;
        int h = grid[1] * GlyphCodebook.TILE;
        int tops = 64;
        int leaves = Math.max(1, Math.min(GlyphFont.maxGlyphs(), config().getInt("video.glyph.tiles", 4096)) / tops);
        Path cache = videoDir(room).resolve("glyph").resolve("codebook-" + w + "x" + h + "-" + (tops * leaves) + ".bin");
        if (Files.exists(cache)) {
            return new GlyphAssets(GlyphCodebook.load(cache), grid[0], grid[1]);
        }
        boolean crop = Boolean.parseBoolean(manifest.getProperty("crop", "false"));
        String scale = VideoPipeline.scaleFilter(w, h, crop);
        GlyphCodebook book = GlyphTrainer.train(Path.of(manifest.getProperty("source")),
                new GlyphTrainer.Settings(config().getString("video.ffmpeg-path", "ffmpeg"), w, h, scale,
                        tops, leaves, 150_000),
                plugin.getLogger());
        book.save(cache);
        return new GlyphAssets(book, grid[0], grid[1]);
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
        Path source = Path.of(manifest.getProperty("source"));
        int fps = mapsFps(manifest, source);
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
        session.thread.setPriority(Thread.MAX_PRIORITY);
        session.thread.start();
        if (session.patches != null) {
            Thread sender = new Thread(() -> sendLoop(room.id(), session), "Cinema4k-Send-" + room.id());
            sender.setDaemon(true);
            sender.setPriority(Thread.MAX_PRIORITY);
            sender.start();
        }
        session.tick = Bukkit.getScheduler().runTaskTimer(plugin, () -> tick(room.id(), session), 1L, 1L);
    }

    /** A frame waiting to be sent, with its number (the number drives the tile refresh rotation). */
    private record PendingFrame(long published, byte[] pixels) {
    }

    /**
     * Sends the newest frame, one at a time. If sending falls behind, the frames in between are dropped:
     * viewers get the latest picture, and the decoding clock is never delayed by the network.
     */
    private void sendLoop(String roomId, Session session) {
        try {
            while (sessions.get(roomId) == session) {
                PendingFrame frame = session.pending.getAndSet(null);
                if (frame == null) {
                    if (session.finished) {
                        return;
                    }
                    LockSupport.parkNanos(1_000_000L);
                    continue;
                }
                long start = System.nanoTime();
                sendFrame(session, frame.pixels(), frame.published());
                session.sendNanos.addAndGet(System.nanoTime() - start);
                if (frame.published() == 0) {
                    session.firstSentNanos = System.nanoTime();
                }
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.SEVERE, "Cinema4k sender crashed for " + roomId, t);
        }
    }

    private Session startGlyphs(Room room, Collection<Player> members, GlyphAssets assets, World world,
                                int[] min, int[] max, BlockFace side, Path source, boolean crop, String ffmpeg) {
        GlyphScreen screen;
        try {
            screen = GlyphScreen.build(world, min, max, side, assets.cols(), assets.rows(),
                    GlyphScreen.fontKey(room.id()),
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
        int w = assets.cols() * GlyphCodebook.TILE;
        int h = assets.rows() * GlyphCodebook.TILE;
        FrameStream stream;
        try {
            stream = new FrameStream(ffmpeg, source, 0, w, h, fps, crop, true, transport());
        } catch (IOException e) {
            members.forEach(p -> messages.send(p, "video.failed", "%reason%", "ffmpeg did not start"));
            return null;
        }
        GlyphEncoder encoder = new GlyphEncoder(assets.book(), assets.cols(), assets.rows(),
                config().getInt("video.glyph.beam", 1),
                config().getInt("video.glyph.skip-threshold", 768),
                Math.max(1, config().getInt("video.glyph.threads", Math.max(1, Runtime.getRuntime().availableProcessors() / 2))));
        plugin.getLogger().info("Cinema4k: room " + room.id() + " plays in glyph mode, " + assets.cols() + "x"
                + assets.rows() + " tiles (" + w + "x" + h + " px) at " + fps + " fps.");
        screen.setBudget(config().getInt("video.glyph.max-kb-per-viewer", 0) * 1024L);
        Session session = new Session(null, screen, encoder, stream, List.copyOf(members), null, List.of());
        session.reopen = (at, f) -> new FrameStream(ffmpeg, source, at, w, h, f, crop, true, transport());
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
        Wall wall = Wall.build(world, min, max, side, cols, rows, existing, patches == null,
                config().getBoolean("video.maps.glow-frames", true));
        List<Integer> mapIds = wall.mapIds();
        saveMapIds(room.id(), mapIds);
        FrameStream stream;
        try {
            stream = new FrameStream(ffmpeg, source, 0, width, height, fps, crop, ordered, transport());
        } catch (IOException e) {
            wall.remove();
            members.forEach(p -> messages.send(p, "video.failed", "%reason%", "ffmpeg did not start"));
            return null;
        }
        stream.setColorizer(new MapColorDither(mapDitherSettings()));
        Session session = new Session(wall, null, null, stream, List.copyOf(members), patches, mapIds);
        session.minChangedPixels = Math.max(0, config().getInt("video.maps.min-changed-pixels", 0));
        session.budgetBytesPerFrame = Math.max(0L, config().getLong("video.maps.max-kb-per-second", 0)) * 1024L / Math.max(1, fps);
        int refreshPerSecond = Math.max(0, config().getInt("video.maps.refresh-tiles-per-second", 30));
        session.refreshEvery = refreshPerSecond == 0 ? Integer.MAX_VALUE : Math.max(1, Math.round(fps / (float) refreshPerSecond));
        session.stale = new int[cols * rows];
        // The colour state (last frame) moves to the new decoder in decodeLoop, so a reopen does not churn.
        session.reopen = (at, f) -> new FrameStream(ffmpeg, source, at, width, height, f, crop, ordered, transport());
        return session;
    }

    /** The maps colour settings from config (video.maps.dither). Defaults match MCCinema's. */
    private MapColorDither.Settings mapDitherSettings() {
        MapColorDither.Settings d = MapColorDither.Settings.defaults();
        MapColorDither.Kernel kernel = switch (config().getString("video.maps.dither.kernel", "floyd-steinberg")
                .toLowerCase(java.util.Locale.ROOT)) {
            case "atkinson" -> MapColorDither.Kernel.ATKINSON;
            case "stucki" -> MapColorDither.Kernel.STUCKI;
            case "none" -> MapColorDither.Kernel.NONE;
            default -> MapColorDither.Kernel.FLOYD_STEINBERG;
        };
        return new MapColorDither.Settings(kernel,
                config().getDouble("video.maps.dither.strength", d.strength()),
                config().getInt("video.maps.dither.error-threshold", d.errorThreshold()),
                config().getBoolean("video.maps.dither.temporal.enabled", d.temporal()),
                config().getInt("video.maps.dither.temporal.threshold", d.temporalThreshold()),
                config().getInt("video.maps.dither.quantization-bits", d.quantBits()),
                config().getBoolean("video.maps.dither.adaptive", d.adaptive()));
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

        // Like MCCinema: sound and clock start as soon as frame 0 is out (start-delay-ms defaults to 0).
        // Nobody waits for slow packs: a viewer whose pack loads later joins at the next segment boundary.
        // Waiting for packs is still possible with audio.max-pack-wait-ms > 0.
        if (!session.audioStarted && session.firstFrameNanos != 0) {
            long held = System.nanoTime() - session.firstFrameNanos;
            boolean everyoneReady = session.viewers.stream()
                    .allMatch(p -> !p.isOnline() || packLoaded.contains(p.getUniqueId()));
            long maxWait = config().getLong("audio.max-pack-wait-ms", 0) * 1_000_000L;
            if (held >= config().getLong("audio.start-delay-ms", 0) * 1_000_000L
                    && (everyoneReady || held >= maxWait)) {
                session.audioStarted = true;
                startAudio(roomId, session);
                session.t0 = System.nanoTime();
            }
        }

        playLateSegments(roomId, session);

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
                    + " viewer-frames waited over the last 100 ticks, decoding at " + session.decodeFps
                    + " fps, picture " + session.lagMs + " ms behind the sound"
                    + (session.patches != null ? " (NMS)" : " (Bukkit)") + ".");
        }
    }

    // ----------------------------------------------------------------- audio

    /**
     * Plays the whole movie's sound as one continuous streamed file to every viewer whose pack is loaded.
     * One sound has no gaps. (Chained 5 s segments left a gap at every boundary: each non-preloaded
     * segment is loaded and decoded by the client when it starts, and server ticks add up to 50 ms.)
     * Segments are only used for viewers who join late, see {@link #joinAudioLate}.
     */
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
     * Sound for a viewer who was not ready at the start. Minecraft cannot start a sound part-way, so the
     * viewer hears the segments from the next boundary on, each started at its own boundary by
     * {@link #playLateSegments}. Main thread.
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
        session.audioPlayed.add(player.getUniqueId());
        session.lateAudio.put(player.getUniqueId(), index);
    }

    /** Starts each late joiner's next segment when its boundary is reached. Called every tick. */
    private void playLateSegments(String roomId, Session session) {
        if (session.lateAudio.isEmpty() || session.t0 == 0) {
            return;
        }
        ResourcePackServer.Pack pack = packsByRoom.get(roomId);
        if (pack == null) {
            return;
        }
        double segment = config().getDouble("audio.segment-seconds", 5.0);
        double elapsed = (System.nanoTime() - session.t0) / 1e9;
        var it = session.lateAudio.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            Player p = Bukkit.getPlayer(entry.getKey());
            if (p == null || !p.isOnline() || !session.viewers.contains(p)) {
                it.remove();
                continue;
            }
            int next = entry.getValue();
            while (next < pack.segmentCount() && elapsed >= next * segment) {
                playMovieSound(p, pack.segmentKey(next));
                next++;
            }
            if (next >= pack.segmentCount()) {
                it.remove();
            } else {
                entry.setValue(next);
            }
        }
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
        if (session.t0 != 0) {
            for (Player p : now) {
                if (p.isOnline() && packLoaded.contains(p.getUniqueId()) && !session.audioPlayed.contains(p.getUniqueId())) {
                    joinAudioLate(roomId, session, p);
                }
            }
        }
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
     * Plays the video on the shared clock.
     *
     * <ol>
     *   <li>Frame 0 is sent, and the loop waits until it has really left the server for every viewer
     *       (a whole wall is several MB). Only then does the tick start the sound: t0.</li>
     *   <li>Each frame is due at {@code t0 + offset + its video time}. The video time comes from the
     *       frame itself, never from a counter, so a skipped or slow frame cannot shift the timeline.</li>
     *   <li>Behind the clock with a newer frame already decoded: the late frame is dropped.</li>
     *   <li>Behind with nothing newer (the decoder itself is too slow): showing every late frame is what
     *       made the video run in slow motion. Instead, after 1.5 s of that, the decoder is reopened at
     *       the sound's position with a lower frame rate, step by step down to video.maps.min-fps.</li>
     *   <li>More than video.sync.hard-seek-seconds behind: reopen at the sound's position.</li>
     * </ol>
     */
    private void decodeLoop(String roomId, Session session, int fps) {
        long offset = config().getLong("audio.offset-ms", 0) * 1_000_000L;
        long hardSeekNanos = (long) (config().getDouble("video.sync.hard-seek-seconds", 2.0) * 1e9);
        int minFps = Math.max(1, config().getInt("video.maps.min-fps", 15));
        long adaptAfterNanos = 1_500_000_000L;
        long published = 0;
        byte[] previous = null;
        session.decodeFps = fps;
        try {
            // Frame 0: shown at once, then held still until it has reached the viewers and the sound starts.
            if (!session.stream.read()) {
                session.finished = true;
                return;
            }
            previous = showFrame(session, null, published++);
            waitForFirstFrameDelivery(roomId, session);
            session.firstFrameNanos = System.nanoTime();
            while (session.t0 == 0 && sessions.get(roomId) == session) {
                LockSupport.parkNanos(5_000_000L);
                if (session.glyphMode()) {
                    pushGlyphs(session); // spawns the screen for viewers whose pack just loaded
                }
            }
            long behindSince = 0;
            while (sessions.get(roomId) == session && session.stream.read()) {
                FrameStream stream = session.stream;
                long frameNanos = 1_000_000_000L / stream.fps();
                long now = System.nanoTime();
                long due = session.t0 + offset + (long) (stream.frameTime() * 1e9);
                long late = now - due;
                session.lagMs = Math.max(0, late / 1_000_000L);

                boolean tooSlow = behindSince != 0 && now - behindSince > adaptAfterNanos
                        && late > 250_000_000L && stream.fps() > minFps;
                if ((late > hardSeekNanos || tooSlow) && session.reopen != null) {
                    int nextFps = tooSlow ? Math.max(minFps, Math.round(stream.fps() * 0.75f)) : stream.fps();
                    double at = Math.max(0, (now - session.t0 - offset) / 1e9);
                    FrameStream fresh = session.reopen.at(at, nextFps);
                    fresh.setColorizer(stream.colorizer());
                    session.stream = fresh;
                    stream.close();
                    session.decodeFps = nextFps;
                    behindSince = 0;
                    plugin.getLogger().info("Cinema4k: room " + roomId + " was " + (late / 1_000_000L)
                            + " ms behind; decoder reopened at "
                            + String.format(java.util.Locale.ROOT, "%.1f", at) + " s"
                            + (tooSlow ? ", now " + nextFps + " fps (the server could not decode faster)" : "") + ".");
                    continue;
                }
                if (late > frameNanos) {
                    if (stream.hasReadyFrame()) {
                        session.skipped.incrementAndGet();
                        continue; // a newer frame is already decoded: drop this one
                    }
                    if (behindSince == 0) {
                        behindSince = now;
                    }
                } else {
                    behindSince = 0;
                }
                sleepUntil(due);
                previous = showFrame(session, previous, published++);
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
    private byte[] showFrame(Session session, byte[] previous, long published) {
        session.shown.incrementAndGet();
        if (session.glyphMode()) {
            long start = System.nanoTime();
            boolean[] changed = session.encoder.encode(session.stream.rgb());
            session.glyph.update(changed, session.encoder::rowText);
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
            // Hand the frame to the sender thread and go on: sending must never hold up the clock.
            session.pending.set(new PendingFrame(published, pixels));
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
     * Waits until frame 0 has left the server for every viewer: the sender thread has written it, and
     * each connection's outgoing buffer is empty. A whole wall can take seconds on a slow link; starting
     * the sound earlier is what made the sound begin before the picture. At most 10 s.
     */
    private void waitForFirstFrameDelivery(String roomId, Session session) {
        if (session.patches == null) {
            return;
        }
        long limit = System.nanoTime() + 10_000_000_000L;
        while (sessions.get(roomId) == session && System.nanoTime() < limit) {
            long sent = session.firstSentNanos;
            if (sent != 0 && System.nanoTime() - sent > 50_000_000L) {
                boolean drained = true;
                for (Player p : session.viewers) {
                    if (p.isOnline() && session.patches.pendingBytes(p) > 0) {
                        drained = false;
                        break;
                    }
                }
                if (drained) {
                    return;
                }
            }
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private FrameStream.Transport transport() {
        return "pipe".equalsIgnoreCase(config().getString("video.decoder-transport", "tcp"))
                ? FrameStream.Transport.PIPE : FrameStream.Transport.TCP;
    }

    /**
     * Playback rate for maps mode: video.maps.fps when set, otherwise the source's own frame rate (like
     * MCCinema), capped at video.maps.max-fps. The manifest's fps is only the last resort: it is the
     * rate the video was prepared with (15 by default), which made maps playback look choppy.
     */
    private int mapsFps(Properties manifest, Path source) {
        int configured = config().getInt("video.maps.fps", 0);
        int cap = Math.max(1, config().getInt("video.maps.max-fps", 60));
        if (configured > 0) {
            return Math.min(configured, cap);
        }
        double probed = VideoPipeline.probeFrameRate(config().getString("video.ffmpeg-path", "ffmpeg"), source);
        if (probed > 0) {
            return (int) Math.max(1, Math.min(cap, Math.round(probed)));
        }
        return Math.min(cap, Integer.parseInt(manifest.getProperty("fps", "30")));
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
        int refresh = s.refreshEvery != Integer.MAX_VALUE && published % s.refreshEvery == 0
                ? (int) ((published / s.refreshEvery) % tiles) : -1;

        for (Map.Entry<byte[], List<Player>> group : groups.entrySet()) {
            byte[] base = group.getKey();
            // What this group's clients will show after the patches: the old frame, with each sent tile replaced.
            byte[] merged = base == null ? next : base.clone();
            long[] bytes = new long[1];
            List<Object> packets = buildPatches(s, base, next, merged, refresh, bytes);
            for (Player p : group.getValue()) {
                if (!packets.isEmpty()) {
                    s.patches.sendFrame(p, packets);
                    s.sentBytes.addAndGet(bytes[0]);
                }
                s.lastFrames.put(p.getUniqueId(), merged);
            }
        }
    }

    /** A tile left behind this many frames is sent before anything else, whatever its size. */
    private static final int CRITICAL_STALENESS = 3;
    /** Even under a tight budget, at least this many tiles go out per frame (no starvation). */
    private static final int MIN_TILES_PER_FRAME = 4;

    private record Candidate(int index, int minX, int minY, int w, int h, int changed) {
    }

    /**
     * Patch packets that turn {@code base} into {@code next}. A null base means the whole frame.
     *
     * <p>Like MCCinema's dispatcher, without its checkerboard and noise filters (they leave tiles a frame
     * behind their neighbours, which shows as visible squares):
     * <ul>
     *   <li>tiles with fewer than {@code video.maps.min-changed-pixels} changes wait, but never more than
     *       {@value #CRITICAL_STALENESS} frames;</li>
     *   <li>with {@code video.maps.max-kb-per-second}, tiles are sent oldest-first, then biggest change
     *       first, until the frame's share is used; the rest wait for the next frame.</li>
     * </ul>
     * A tile that is not sent keeps the old picture in {@code merged}, so its change goes out later.
     */
    private static List<Object> buildPatches(Session s, byte[] base, byte[] next, byte[] merged,
                                             int refreshTile, long[] bytesOut) {
        int cols = s.wall.cols();
        int rows = s.wall.rows();
        int width = s.wall.pixelWidth();
        int tile = Wall.TILE;
        List<Candidate> candidates = new ArrayList<>();
        for (int ty = 0; ty < rows; ty++) {
            for (int tx = 0; tx < cols; tx++) {
                int index = ty * cols + tx;
                int origin = ty * tile * width + tx * tile;
                if (base == null || index == refreshTile) {
                    candidates.add(new Candidate(index, 0, 0, tile, tile, tile * tile));
                    continue;
                }
                int minX = tile;
                int minY = tile;
                int maxX = -1;
                int maxY = -1;
                int changedPixels = 0;
                for (int y = 0; y < tile; y++) {
                    int row = origin + y * width;
                    if (Arrays.equals(base, row, row + tile, next, row, row + tile)) {
                        continue;
                    }
                    for (int x = 0; x < tile; x++) {
                        if (base[row + x] != next[row + x]) {
                            changedPixels++;
                            if (x < minX) minX = x;
                            if (x > maxX) maxX = x;
                            if (y < minY) minY = y;
                            if (y > maxY) maxY = y;
                        }
                    }
                }
                if (maxX < 0) {
                    s.stale[index] = 0;
                    continue;
                }
                if (changedPixels < s.minChangedPixels && s.stale[index] < CRITICAL_STALENESS) {
                    s.stale[index]++;
                    continue;
                }
                candidates.add(new Candidate(index, minX, minY, maxX - minX + 1, maxY - minY + 1, changedPixels));
            }
        }
        if (s.budgetBytesPerFrame > 0 && base != null) {
            candidates.sort((a, b) -> {
                int byAge = Integer.compare(s.stale[b.index()], s.stale[a.index()]);
                return byAge != 0 ? byAge : Integer.compare(b.changed(), a.changed());
            });
        }
        List<Object> out = new ArrayList<>(candidates.size());
        long used = 0;
        for (Candidate c : candidates) {
            long size = (long) c.w() * c.h() + 16;
            boolean overBudget = s.budgetBytesPerFrame > 0 && base != null && used + size > s.budgetBytesPerFrame
                    && out.size() >= MIN_TILES_PER_FRAME && s.stale[c.index()] < CRITICAL_STALENESS;
            if (overBudget) {
                s.stale[c.index()]++;
                continue;
            }
            int tx = c.index() % cols;
            int ty = c.index() / cols;
            int origin = ty * tile * width + tx * tile;
            byte[] data = new byte[c.w() * c.h()];
            for (int y = 0; y < c.h(); y++) {
                System.arraycopy(next, origin + (c.minY() + y) * width + c.minX(), data, y * c.w(), c.w());
            }
            for (int y = 0; y < tile; y++) {
                System.arraycopy(next, origin + y * width, merged, origin + y * width, tile);
            }
            used += size;
            bytesOut[0] += data.length;
            s.stale[c.index()] = 0;
            out.add(s.patches.patch(s.mapIds.get(c.index()), c.minX(), c.minY(), c.w(), c.h(), data));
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
