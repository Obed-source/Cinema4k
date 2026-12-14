package io.github.obedsource.cinema4k.playback;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;

/**
 * A video screen made of text displays, one per row of 8x8 tiles. Each row's text is a string of
 * glyphs from the video's own font (see {@code GlyphFont}), so a frame costs a few bytes per tile.
 *
 * <p>The displays are virtual: they exist only as packets on the viewers' clients. Create the screen
 * on the main thread; after that, every method is called from the playback thread only.
 */
public final class GlyphScreen {

    /** Font units to blocks for text displays (the renderer scales text by 0.025). */
    private static final double UNIT = 0.025;
    /** A single line's glyph box sits this many font units above the display's origin. */
    private static final double GLYPH_BOTTOM_UNITS = 2.0;

    private final TextDisplay[] rows;
    private final int[] ids;
    private final Key font;
    private final long[] version;
    private final Object[] rowPacket;
    private final Map<UUID, long[]> sent = new HashMap<>();
    private final Map<UUID, Player> spawned = new HashMap<>();
    final AtomicLong sentBytes = new AtomicLong();
    final AtomicLong droppedFrames = new AtomicLong();
    /** Per viewer, bytes allowed each second; 0 = no limit. Each entry is {window start ns, bytes in window}. */
    private long budgetBytesPerSecond;
    private final Map<UUID, long[]> windows = new HashMap<>();

    /** Caps what each viewer receives per second. A row over the cap waits for the next push. */
    void setBudget(long bytesPerSecond) {
        this.budgetBytesPerSecond = Math.max(0, bytesPerSecond);
    }

    private GlyphScreen(TextDisplay[] rows, Key font) {
        this.rows = rows;
        this.font = font;
        this.ids = new int[rows.length];
        for (int i = 0; i < rows.length; i++) {
            ids[i] = GlyphPackets.id(rows[i]);
        }
        this.version = new long[rows.length];
        this.rowPacket = new Object[rows.length];
    }

    /**
     * Builds the row displays in front of the wall. Main thread only.
     *
     * @param min,max    wall corners (inclusive block coordinates), a flat plane
     * @param viewerSide the side the audience stands on
     * @param cols,rows  tiles across and down
     * @param flip       turn the screen 180 degrees (if it shows from behind on some version)
     * @param probePlayer any online viewer, used to check that its connection can be reached (may be null)
     */
    public static GlyphScreen build(World world, int[] min, int[] max, BlockFace viewerSide,
                                    int cols, int rows, Key font, boolean flip, double yOffsetRows,
                                    Player probePlayer) {
        boolean flatX = min[0] == max[0];
        int dx = viewerSide == BlockFace.EAST ? 1 : (viewerSide == BlockFace.WEST ? -1 : 0);
        int dz = viewerSide == BlockFace.SOUTH ? 1 : (viewerSide == BlockFace.NORTH ? -1 : 0);

        double wallW = flatX ? (max[2] - min[2] + 1) : (max[0] - min[0] + 1);
        double wallH = max[1] - min[1] + 1;
        double gridUnitsW = cols * (double) GlyphCodebookSize.TILE;
        double gridUnitsH = rows * (double) GlyphCodebookSize.TILE;
        double scale = Math.min(wallW / (gridUnitsW * UNIT), wallH / (gridUnitsH * UNIT));
        double rowH = GlyphCodebookSize.TILE * UNIT * scale;

        // The plane just in front of the wall's visible face.
        double face;
        if (flatX) {
            face = dx > 0 ? max[0] + 1 + 0.02 : min[0] - 0.02;
        } else {
            face = dz > 0 ? max[2] + 1 + 0.02 : min[2] - 0.02;
        }
        double centerAlong = flatX ? (min[2] + max[2] + 1) / 2.0 : (min[0] + max[0] + 1) / 2.0;
        double centerY = (min[1] + max[1] + 1) / 2.0;
        double top = centerY + rows * rowH / 2.0 + yOffsetRows * rowH;

        // Yaw 0 shows the text to the south; the others follow Minecraft's yaw convention.
        float yaw = switch (viewerSide) {
            case SOUTH -> 0f;
            case WEST -> 90f;
            case NORTH -> 180f;
            default -> -90f;
        };
        if (flip) {
            yaw += 180f;
        }

        TextDisplay[] displays = new TextDisplay[rows];
        Transformation transform = new Transformation(new Vector3f(), new AxisAngle4f(),
                new Vector3f((float) scale, (float) scale, (float) scale), new AxisAngle4f());
        for (int r = 0; r < rows; r++) {
            double slotBottom = top - (r + 1) * rowH;
            double y = slotBottom - GLYPH_BOTTOM_UNITS * UNIT * scale;
            double x = flatX ? face : centerAlong;
            double z = flatX ? centerAlong : face;
            Location at = new Location(world, x, y, z, yaw, 0f);
            TextDisplay d = world.createEntity(at, TextDisplay.class);
            d.setBillboard(Display.Billboard.FIXED);
            d.setAlignment(TextDisplay.TextAlignment.CENTER);
            d.setLineWidth(1_000_000);
            d.setDefaultBackground(false);
            d.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
            d.setShadowed(false);
            d.setSeeThrough(false);
            d.setTextOpacity((byte) -1);
            d.setBrightness(new Display.Brightness(15, 15));
            d.setViewRange(4f);
            d.setTransformation(transform);
            d.text(Component.empty());
            displays[r] = d;
        }
        GlyphPackets.probe(displays[0], probePlayer);
        GlyphScreen screen = new GlyphScreen(displays, font);
        for (TextDisplay d : displays) {
            GlyphPackets.dirty(d); // clear the setup flags; spawning sends the full state anyway
        }
        return screen;
    }

    public int rows() {
        return rows.length;
    }

    /** Sets the text of the rows that changed. Playback thread only. */
    public void update(boolean[] changed, java.util.function.IntFunction<String> rowText) {
        for (int r = 0; r < rows.length; r++) {
            if (!changed[r]) {
                continue;
            }
            rows[r].text(Component.text(rowText.apply(r)).font(font));
            Object packet = GlyphPackets.dirty(rows[r]);
            if (packet != null) {
                rowPacket[r] = packet;
                version[r]++;
            }
        }
    }

    /**
     * Brings every viewer up to date in one bundle each. A new viewer gets the whole screen; a viewer
     * whose connection is still busy skips this frame and later receives the newest text of every row
     * it missed.
     */
    public void push(Collection<Player> viewers) {
        Set<UUID> present = new HashSet<>();
        for (Player p : viewers) {
            if (!p.isOnline()) {
                continue;
            }
            UUID id = p.getUniqueId();
            present.add(id);
            long[] have = sent.get(id);
            if (have == null) {
                GlyphPackets.widenWriteBuffer(p);
                List<Object> packets = new ArrayList<>(rows.length * 2);
                for (TextDisplay d : rows) {
                    packets.addAll(GlyphPackets.spawn(d));
                }
                GlyphPackets.sendBundle(p, packets);
                sent.put(id, version.clone());
                spawned.put(id, p);
                continue;
            }
            if (!GlyphPackets.ready(p)) {
                droppedFrames.incrementAndGet();
                continue;
            }
            long[] window = windows.computeIfAbsent(id, k -> new long[2]);
            long nowNanos = System.nanoTime();
            if (nowNanos - window[0] >= 1_000_000_000L) {
                window[0] = nowNanos;
                window[1] = 0;
            }
            if (budgetBytesPerSecond > 0 && window[1] >= budgetBytesPerSecond) {
                droppedFrames.incrementAndGet(); // over budget this second; rows stay pending and go later
                continue;
            }
            List<Object> packets = new ArrayList<>();
            for (int r = 0; r < rows.length; r++) {
                if (have[r] < version[r]) {
                    packets.add(rowPacket[r]);
                    have[r] = version[r];
                }
            }
            if (!packets.isEmpty()) {
                GlyphPackets.sendBundle(p, packets);
                long bytes = packets.size() * (long) estimateRowBytes();
                window[1] += bytes;
                sentBytes.addAndGet(bytes);
            }
        }
        windows.keySet().retainAll(present);
        // Viewers who left the room: remove the screen from their client.
        for (UUID id : new ArrayList<>(spawned.keySet())) {
            if (!present.contains(id)) {
                Player p = spawned.remove(id);
                sent.remove(id);
                if (p != null && p.isOnline()) {
                    GlyphPackets.sendBundle(p, List.of(GlyphPackets.remove(ids)));
                }
            }
        }
    }

    /** Removes the screen from everyone who has it. */
    public void destroy() {
        for (Player p : spawned.values()) {
            if (p.isOnline()) {
                try {
                    GlyphPackets.sendBundle(p, List.of(GlyphPackets.remove(ids)));
                } catch (RuntimeException ignored) {
                    // the player is disconnecting
                }
            }
        }
        spawned.clear();
        sent.clear();
    }

    private int rowBytes = 0;

    /** Rough wire size of one row update (3 bytes per tile, 1 per spacer, plus framing). */
    private int estimateRowBytes() {
        return rowBytes;
    }

    void setColumns(int cols) {
        this.rowBytes = cols * 4 + 24;
    }

    /** Tile size shared with the codec, without making this class depend on it at load time. */
    private static final class GlyphCodebookSize {
        static final int TILE = 8;
    }

    /** For callers that want the font of a room. */
    public static Key fontKey(String roomId) {
        return Key.key("cinema4k", "screen_" + roomId);
    }
}
