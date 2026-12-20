package cn.net.rms.confluxmap.core.model;

/**
 * Tile grid span specification: how many world units one LOD-0 tile edge spans and the
 * coarsest LOD the grid supports. 2D world tiles cover 256 blocks per edge up to LOD 4.
 */
public record TileGridSpec(int baseSpanUnits, int maxLod) {
    public static final TileGridSpec WORLD_2D = new TileGridSpec(256, 4);

    /** Units covered by one tile edge at {@code lod}. */
    public int spanUnits(final int lod) {
        return baseSpanUnits << lod;
    }
}
