package cn.net.rms.confluxmap.core.model;

/**
 * Shared identity contract for every tile plane the generic pyramid and texture cache serve:
 * the 2D world tiles ({@link TileKey}) and the 2.5D oblique tiles. Only {@link TileKey} exists
 * on this branch; other implementations live in their own planes and implement this contract.
 *
 * <p>Deliberately free of any upper-layer dependency: coverage construction lives in
 * {@code core.tile.TileCoverage#forKey(TileCacheKey)} so {@code core.model} stays the bottom
 * layer of the module graph.
 */
public interface TileCacheKey {
    enum Kind {
        WORLD_2D,
        OBLIQUE_25D
    }

    Kind kind();

    WorldIdentity world();

    DimensionId dimension();

    /** Disambiguates planes: layerId for 2D; {@code baseLayer.cacheId() + "|" + yaw} for 2.5D. */
    String planeId();

    int lod();

    int gridX();

    int gridZ();

    TileGridSpec gridSpec();

    /** The enclosing tile one LOD coarser on the same plane. */
    TileCacheKey parentKey();

    /** The child tile one LOD finer in the given quadrant (0/1 on each axis). */
    TileCacheKey childKey(int quadrantX, int quadrantZ);

    static TileCacheKey requireSupported(final TileCacheKey key) {
        if (key == null || key.kind() == null) {
            throw new IllegalArgumentException("Unsupported null TileCacheKey");
        }
        return key;
    }
}
