package io.github.obedsource.cinema4k.video.glyph;

/**
 * Maps dictionary tiles to characters of a resource-pack font, and writes that font.
 *
 * <p>Tile {@code i} is the character {@code BASE + i}. The range starts at U+4E00 so every
 * character is one UTF-16 unit and 3 bytes on the wire. The font is only used for the screen's
 * text, so it can redefine any character.
 *
 * <p>Bitmap glyphs advance by their width plus 1 unit, which would leave a 1-unit gap between
 * tiles. A spacer character with an advance of -1 follows each tile and closes that gap.
 */
public final class GlyphFont {

    public static final char BASE = '一';
    /** Spacer that pulls the next tile 1 unit to the left. ASCII, so it costs 1 byte. */
    public static final char SPACER = '!';
    /** Glyphs per row in the sheet. */
    public static final int SHEET_ROW = 64;
    /** Glyph height in font units. Equal to the tile size, so 1 tile pixel = 1 font unit. */
    public static final int HEIGHT = GlyphCodebook.TILE;

    private GlyphFont() {
    }

    /** Max tiles a font can hold with this character range. */
    public static int maxGlyphs() {
        return 0x9FFF - BASE + 1;
    }

    /** {@code assets/<namespace>/font/<name>.json} for a sheet stored at {@code <namespace>:font/<sheet>.png}. */
    public static String fontJson(String namespace, String sheet, int glyphs) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"providers\":[{\"type\":\"bitmap\",\"file\":\"")
                .append(namespace).append(":font/").append(sheet).append(".png\",")
                .append("\"ascent\":").append(HEIGHT - 1).append(",\"height\":").append(HEIGHT)
                .append(",\"chars\":[");
        int rows = (glyphs + SHEET_ROW - 1) / SHEET_ROW;
        for (int r = 0; r < rows; r++) {
            if (r > 0) {
                sb.append(',');
            }
            sb.append('"');
            for (int c = 0; c < SHEET_ROW; c++) {
                int i = r * SHEET_ROW + c;
                // Cells past the last glyph map to U+0000, which the font format treats as "no glyph".
                char ch = i < glyphs ? (char) (BASE + i) : '\u0000';
                sb.append(String.format("\\u%04x", (int) ch));
            }
            sb.append('"');
        }
        sb.append("]},{\"type\":\"space\",\"advances\":{\"").append(SPACER).append("\":-1}}]}");
        return sb.toString();
    }

    /** The text for one row of tile indexes: tile, spacer, tile, spacer, ... */
    public static String row(int[] codes, int offset, int count) {
        char[] out = new char[count * 2];
        for (int i = 0; i < count; i++) {
            out[i * 2] = (char) (BASE + codes[offset + i]);
            out[i * 2 + 1] = SPACER;
        }
        return new String(out);
    }
}
