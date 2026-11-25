package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;

/**
 * One consumer's demand rect in tile coordinates (§3.2). Geometry parity with the viewport
 * rects it replaces: {@link #contains} from {@code TileService}'s viewport,
 * {@link #containsPadded} (the one-tile ring) and {@link #centerDistanceSq} from
 * {@code PredictionTileService}. The plane/dimension gate stays with the plane owner - one
 * pyramid per plane, so this record carries only the tile-space window.
 */
public record ViewportRect(int lod, int minTileX, int maxTileX, int minTileZ, int maxTileZ) {

    /** The slot itself, not the ring around it. */
    public boolean contains(final TileKey key) {
        return key.lod() == lod
            && key.tileX() >= minTileX && key.tileX() <= maxTileX
            && key.tileZ() >= minTileZ && key.tileZ() <= maxTileZ;
    }

    /** The slot plus its one-tile ring - the RING demand band. */
    public boolean containsPadded(final TileKey key) {
        return key.lod() == lod
            && key.tileX() >= minTileX - 1 && key.tileX() <= maxTileX + 1
            && key.tileZ() >= minTileZ - 1 && key.tileZ() <= maxTileZ + 1;
    }

    /**
     * Squared distance between the rect's center and a tile's center, measured on a doubled
     * tile grid so an odd tile count per axis keeps an exact integer center. Four times the
     * real squared distance in tile units - ordering only.
     */
    public long centerDistanceSq(final TileKey key) {
        final long dx = 2L * key.tileX() - minTileX - maxTileX;
        final long dz = 2L * key.tileZ() - minTileZ - maxTileZ;
        return dx * dx + dz * dz;
    }
}
