package io.github.obedsource.cinema4k.room;

import org.bukkit.Location;

/**
 * Validates a screen selection. A screen must be a flat plane: exactly one axis of the
 * selection has thickness 1. A 3D box is rejected, and so is a single block or a line.
 */
public final class WallValidator {

    /** Pixels per block edge on a map-based screen. */
    public static final int MAP_PIXELS = 128;

    public record Result(boolean valid, String error, int width, int height, String warning) {
        static Result invalid(String error) {
            return new Result(false, error, 0, 0, null);
        }
    }

    private WallValidator() {
    }

    /**
     * @param minWidth      hard minimum width in blocks (below this the selection is rejected)
     * @param minHeight     hard minimum height in blocks
     * @param strongWidth   recommended width for strong quality (below this only a warning is given)
     * @param strongHeight  recommended height for strong quality
     */
    public static Result validate(Location a, Location b, int minWidth, int minHeight,
                                  int strongWidth, int strongHeight,
                                  int maxWidth, int maxHeight, boolean strictStrong) {
        if (a == null || b == null || a.getWorld() == null || b.getWorld() == null
                || !a.getWorld().equals(b.getWorld())) {
            return Result.invalid("error.wall-not-flat");
        }

        int sx = Math.abs(a.getBlockX() - b.getBlockX()) + 1;
        int sy = Math.abs(a.getBlockY() - b.getBlockY()) + 1;
        int sz = Math.abs(a.getBlockZ() - b.getBlockZ()) + 1;

        int flatAxes = (sx == 1 ? 1 : 0) + (sy == 1 ? 1 : 0) + (sz == 1 ? 1 : 0);
        if (flatAxes == 0) {
            return Result.invalid("error.wall-not-flat");
        }
        if (flatAxes >= 2) {
            return Result.invalid("error.wall-too-small");
        }

        int width;
        int height;
        if (sx == 1) {
            width = sz;
            height = sy;
        } else if (sy == 1) {
            width = sx;
            height = sz;
        } else {
            width = sx;
            height = sy;
        }

        if (width < minWidth || height < minHeight) {
            return Result.invalid("error.wall-too-small");
        }

        // The box may be placed either way round, so a vertical screen is checked the same way.
        boolean fits = (width <= maxWidth && height <= maxHeight) || (width <= maxHeight && height <= maxWidth);
        if (!fits) {
            return Result.invalid("error.wall-too-large");
        }

        boolean belowStrong = width < strongWidth || height < strongHeight;
        if (belowStrong && strictStrong) {
            return Result.invalid("error.wall-too-small-strong");
        }
        String warning = belowStrong ? "wall.strong-warning" : null;
        return new Result(true, null, width, height, warning);
    }
}
