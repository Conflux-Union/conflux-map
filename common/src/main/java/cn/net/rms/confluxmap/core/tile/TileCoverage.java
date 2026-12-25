package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.model.TileCacheKey;

/**
 * Tracks how much of a resident tile's 256x256 pixel area has been composed into its GPU texture.
 * 2D {@code TileKey} uses {@link RegionCoverageMask}; 2.5D oblique tiles use the lightweight
 * zero-BitSet {@link FullTileCoverage}.
 */
public interface TileCoverage {
    /** Marks the supplied composed rectangle (tile-pixel coordinates) as covered. */
    void cover(TileUpdate.Rect changed);

    /** Whether the entire tile is covered so it can be drawn without stand-ins. */
    boolean isComplete();

    /** Builds the coverage tracker matching {@code key}'s grid kind and LOD. */
    static TileCoverage forKey(final TileCacheKey key) {
        final TileCacheKey supported = TileCacheKey.requireSupported(key);
        return switch (supported.kind()) {
            case WORLD_2D -> new RegionCoverageMask(supported.lod());
            case OBLIQUE_25D -> new FullTileCoverage();
        };
    }
}
