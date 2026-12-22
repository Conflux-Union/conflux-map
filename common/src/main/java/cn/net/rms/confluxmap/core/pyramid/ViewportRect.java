package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileCacheKey;

/**
 * One consumer's demand rect in tile coordinates. The plane/dimension gate stays with the
 * plane owner - one pyramid per plane, so this record carries only the tile-space window.
 */
public record ViewportRect(int lod, int minTileX, int maxTileX, int minTileZ, int maxTileZ) {

    /** The slot itself, not the ring around it. */
    public boolean contains(final TileCacheKey key) {
        return key.lod() == lod
            && key.gridX() >= minTileX && key.gridX() <= maxTileX
            && key.gridZ() >= minTileZ && key.gridZ() <= maxTileZ;
    }

    /** The slot plus its one-tile ring - the RING demand band. */
    public boolean containsPadded(final TileCacheKey key) {
        return key.lod() == lod
            && key.gridX() >= minTileX - 1 && key.gridX() <= maxTileX + 1
            && key.gridZ() >= minTileZ - 1 && key.gridZ() <= maxTileZ + 1;
    }

    /**
     * Squared distance between the rect's center and a tile's center, measured on a doubled
     * tile grid so an odd tile count per axis keeps an exact integer center. Four times the
     * real squared distance in tile units - ordering only.
     */
    public long centerDistanceSq(final TileCacheKey key) {
        final long dx = 2L * key.gridX() - minTileX - maxTileX;
        final long dz = 2L * key.gridZ() - minTileZ - maxTileZ;
        return dx * dx + dz * dz;
    }
}
