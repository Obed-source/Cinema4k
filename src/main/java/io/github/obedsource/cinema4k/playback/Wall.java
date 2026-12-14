package io.github.obedsource.cinema4k.playback;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.GlowItemFrame;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;

/**
 * A screen made of item frames, each showing one 128x128 map tile of the frame buffer.
 * Only axis-aligned flat walls are supported, matching the setup rules.
 *
 * <p>Must be created and removed on the main thread.
 */
public final class Wall {

    public static final int TILE = 128;

    private final List<UUID> frames = new ArrayList<>();
    private final List<MapView> views = new ArrayList<>();

    /**
     * The frame every tile draws this tick. The playback tick sets it once per tick, so all tiles
     * show the same frame and the picture stays in sync across the whole wall.
     */
    private volatile FrameBuffer.Snapshot current;

    private Wall() {
    }

    public void setCurrent(FrameBuffer.Snapshot snapshot) {
        this.current = snapshot;
    }

    private int cols;
    private int rows;

    int cols() {
        return cols;
    }

    int rows() {
        return rows;
    }

    int pixelWidth() {
        return cols * TILE;
    }

    FrameBuffer.Snapshot current() {
        return current;
    }

    /**
     * Places the item frames in front of the wall.
     *
     * @param minX/minY/minZ/maxX/maxY/maxZ bounding box of the selected screen (inclusive block coords)
     * @param viewerSide the block direction the audience stands in (the screen faces this way)
     * @param cols       tiles across
     * @param rows       tiles down
     */
    public static Wall build(World world, int[] min, int[] max, BlockFace viewerSide,
                             int cols, int rows, MapView[] existing, boolean renderers, boolean glow) {
        Wall wall = new Wall();
        wall.cols = cols;
        wall.rows = rows;
        boolean flatX = min[0] == max[0];
        int dx = viewerSide == BlockFace.EAST ? 1 : (viewerSide == BlockFace.WEST ? -1 : 0);
        int dz = viewerSide == BlockFace.SOUTH ? 1 : (viewerSide == BlockFace.NORTH ? -1 : 0);
        int depthFixed = flatX ? min[0] : min[2];

        // The viewer looks at the wall, so their forward is (-dx, 0, -dz) and their right is
        // forward x up = (dz, 0, -dx). Column 0 is the viewer's left edge.
        for (int row = 0; row < rows; row++) {
            for (int col = 0; col < cols; col++) {
                int y = max[1] - row;
                int along;
                if (flatX) {
                    along = dx > 0 ? max[2] - col : min[2] + col;
                } else {
                    along = dz > 0 ? min[0] + col : max[0] - col;
                }
                int bx = flatX ? depthFixed + dx : along;
                int bz = flatX ? along : depthFixed + dz;
                Location at = new Location(world, bx + 0.5, y + 0.5, bz + 0.5);
                BlockFace facing = viewerSide;

                MapView view = existing == null ? null : existing[row * cols + col];
                if (view == null) {
                    view = Bukkit.createMap(world);
                }
                for (MapRenderer r : new ArrayList<>(view.getRenderers())) {
                    view.removeRenderer(r);
                }
                view.setTrackingPosition(false);
                if (renderers) {
                    view.addRenderer(new TileRenderer(wall, row * cols + col, cols * TILE, col * TILE, row * TILE));
                } else {
                    // Packet mode: Minecraft still sends each map once when a player starts seeing its
                    // frame. Without a renderer that send is a blank map, which can land after our first
                    // frame and leave that tile black or stale. This renderer makes it the current picture.
                    view.addRenderer(new FirstViewRenderer(wall, cols * TILE, col * TILE, row * TILE));
                }
                wall.views.add(view);

                ItemStack map = new ItemStack(Material.FILLED_MAP);
                MapMeta meta = (MapMeta) map.getItemMeta();
                meta.setMapView(view);
                map.setItemMeta(meta);

                // Glow item frames draw their map at full brightness. Plain frames take the light level of
                // their block, so uneven room light shows every map as a slightly different square.
                Class<? extends ItemFrame> type = glow ? GlowItemFrame.class : ItemFrame.class;
                ItemFrame frame = world.spawn(at, type, f -> {
                    f.setFacingDirection(facing, true);
                    f.setVisible(false);
                    f.setFixed(true);
                    f.setItem(map, false);
                });
                wall.frames.add(frame.getUniqueId());
            }
        }
        return wall;
    }

    /** Map ids in tile order, saved so the next playback can reuse them. */
    public List<Integer> mapIds() {
        List<Integer> ids = new ArrayList<>();
        for (MapView view : views) {
            ids.add(view.getId());
        }
        return ids;
    }

    static boolean[] allTiles(int count) {
        boolean[] all = new boolean[count];
        java.util.Arrays.fill(all, true);
        return all;
    }

    /**
     * Sends the tiles that changed to each viewer, from the main thread. Players then receive
     * the frame right away, without waiting for Minecraft's item frame sync.
     */
    public void sendChanged(Collection<Player> viewers, boolean[] changed) {
        for (int i = 0; i < views.size(); i++) {
            if (!changed[i]) {
                continue;
            }
            for (Player p : viewers) {
                if (p.isOnline()) {
                    p.sendMap(views.get(i));
                }
            }
        }
    }

    /** Removes every item frame this wall created. */
    public void remove() {
        for (UUID id : frames) {
            Entity entity = Bukkit.getEntity(id);
            if (entity != null) {
                entity.remove();
            }
        }
        frames.clear();
    }

    /** Draws one 128x128 tile from the frame buffer. Runs on the main thread from the map renderer. */
    /**
     * Which tiles differ between two frames. Runs on the decoding thread, never on the main thread.
     * A null previous frame marks every tile as changed.
     */
    static boolean[] changedTiles(byte[] previous, byte[] next, int frameWidth, int cols, int rows) {
        boolean[] changed = new boolean[cols * rows];
        if (previous == null) {
            java.util.Arrays.fill(changed, true);
            return changed;
        }
        for (int ty = 0; ty < rows; ty++) {
            for (int tx = 0; tx < cols; tx++) {
                boolean diff = false;
                int base = ty * TILE * frameWidth + tx * TILE;
                for (int y = 0; y < TILE && !diff; y++) {
                    int row = base + y * frameWidth;
                    diff = !java.util.Arrays.equals(previous, row, row + TILE, next, row, row + TILE);
                }
                changed[ty * cols + tx] = diff;
            }
        }
        return changed;
    }

    /** Main-thread time spent drawing tiles since the last call, in nanoseconds. */
    long drainRenderNanos() {
        long n = renderNanos;
        renderNanos = 0;
        return n;
    }

    private long renderNanos;

    /**
     * Draws the current frame into a player's map canvas once, the first time Minecraft renders the map
     * for that player (when the frame comes into view). After that it does nothing, so the server does
     * not send map data of its own: the packets from the playback thread keep the picture moving.
     */
    static final class FirstViewRenderer extends MapRenderer {
        private final Wall wall;
        private final int frameWidth;
        private final int offsetX;
        private final int offsetY;
        private final java.util.Map<MapCanvas, Boolean> done = new java.util.WeakHashMap<>();

        FirstViewRenderer(Wall wall, int frameWidth, int offsetX, int offsetY) {
            super(true);
            this.wall = wall;
            this.frameWidth = frameWidth;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
        }

        @Override
        public void render(MapView map, MapCanvas canvas, org.bukkit.entity.Player player) {
            FrameBuffer.Snapshot snap = wall.current();
            if (snap == null || done.containsKey(canvas)) {
                return;
            }
            done.put(canvas, Boolean.TRUE);
            byte[] pixels = snap.pixels();
            for (int y = 0; y < TILE; y++) {
                int row = (offsetY + y) * frameWidth + offsetX;
                for (int x = 0; x < TILE; x++) {
                    canvas.setPixel(x, y, pixels[row + x]);
                }
            }
        }
    }

    static final class TileRenderer extends MapRenderer {
        private final Wall wall;
        private final int index;
        private final int frameWidth;
        private final int offsetX;
        private final int offsetY;
        private int lastVersion = -1;

        TileRenderer(Wall wall, int index, int frameWidth, int offsetX, int offsetY) {
            super(false);
            this.wall = wall;
            this.index = index;
            this.frameWidth = frameWidth;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
        }

        @Override
        public void render(MapView map, MapCanvas canvas, org.bukkit.entity.Player player) {
            FrameBuffer.Snapshot snap = wall.current();
            if (snap == null || snap.version() == lastVersion) {
                return;
            }
            long start = System.nanoTime();
            // If this map skipped a frame (for example it was created late), redraw the whole tile.
            boolean full = lastVersion != snap.version() - 1;
            lastVersion = snap.version();
            if (full || snap.changed()[index]) {
                byte[] pixels = snap.pixels();
                for (int y = 0; y < TILE; y++) {
                    int row = (offsetY + y) * frameWidth + offsetX;
                    for (int x = 0; x < TILE; x++) {
                        canvas.setPixel(x, y, pixels[row + x]);
                    }
                }
            }
            wall.renderNanos += System.nanoTime() - start;
        }
    }
}
