package cn.net.rms.confluxmap.core.model;

/**
 * Tile grid span specification: how many world/column units one LOD-0 tile edge spans and the
 * coarsest LOD the grid supports. 2D world tiles cover 256 blocks per edge up to LOD 4; 2.5D
 * oblique tiles use their own grid up to LOD 6.
 */
public record TileGridSpec(int baseSpanUnits, int maxLod) {
    public static final TileGridSpec WORLD_2D = new TileGridSpec(256, 4);
    public static final TileGridSpec OBLIQUE_25D = new TileGridSpec(64, 6);

    /** Units (blocks for 2D, composite columns for 2.5D) covered by one tile edge at {@code lod}. */
    public int spanUnits(final int lod) {
        return baseSpanUnits << lod;
    }
}
