package io.github.obedsource.cinema4k.playback;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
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
                             int cols, int rows) {
        Wall wall = new Wall();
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

                MapView view = Bukkit.createMap(world);
                for (MapRenderer r : new ArrayList<>(view.getRenderers())) {
                    view.removeRenderer(r);
                }
                view.setTrackingPosition(false);
                view.addRenderer(new TileRenderer(wall, cols * TILE, col * TILE, row * TILE));
                wall.views.add(view);

                ItemStack map = new ItemStack(Material.FILLED_MAP);
                MapMeta meta = (MapMeta) map.getItemMeta();
                meta.setMapView(view);
                map.setItemMeta(meta);

                ItemFrame frame = (ItemFrame) world.spawn(at, ItemFrame.class, f -> {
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
    static final class TileRenderer extends MapRenderer {
        private final Wall wall;
        private final int frameWidth;
        private final int offsetX;
        private final int offsetY;
        private int lastVersion = -1;

        TileRenderer(Wall wall, int frameWidth, int offsetX, int offsetY) {
            super(false);
            this.wall = wall;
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
            lastVersion = snap.version();
            byte[] pixels = snap.pixels();
            for (int y = 0; y < TILE; y++) {
                int row = (offsetY + y) * frameWidth + offsetX;
                for (int x = 0; x < TILE; x++) {
                    byte value = pixels[row + x];
                    // Only write pixels that changed: most of a frame is the same as the last one.
                    if (canvas.getPixel(x, y) != value) {
                        canvas.setPixel(x, y, value);
                    }
                }
            }
        }
    }
}
