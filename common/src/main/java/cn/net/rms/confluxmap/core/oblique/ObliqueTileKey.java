package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileGridSpec;
import cn.net.rms.confluxmap.core.model.WorldIdentity;

/**
 * Pure spatial + camera-orientation tile key for 2.5D Lite Mode (Section 5.1).
 *
 * <p>Intentionally carries NO sun/time field: base terrain tiles are time-invariant and never
 * re-rasterized when day/night lighting advances.
 */
public record ObliqueTileKey(
    WorldIdentity world,
    DimensionId dimension,
    MapLayer baseLayer,
    CardinalYaw yaw,
    int lod,
    int uTile,
    int vTile
) implements TileCacheKey {

    @Override
    public Kind kind() {
        return Kind.OBLIQUE_25D;
    }

    @Override
    public String planeId() {
        return baseLayer.cacheId() + "|" + yaw.name();
    }

    @Override
    public int gridX() {
        return uTile;
    }

    @Override
    public int gridZ() {
        return vTile;
    }

    @Override
    public TileGridSpec gridSpec() {
        return TileGridSpec.OBLIQUE_25D;
    }

    @Override
    public ObliqueTileKey parentKey() {
        return new ObliqueTileKey(
            world, dimension, baseLayer, yaw,
            lod + 1,
            Math.floorDiv(uTile, 2),
            Math.floorDiv(vTile, 2)
        );
    }

    @Override
    public ObliqueTileKey childKey(final int quadrantX, final int quadrantZ) {
        if (lod <= 0) {
            throw new IllegalStateException("LOD 0 has no child tile");
        }
        return new ObliqueTileKey(
            world, dimension, baseLayer, yaw,
            lod - 1,
            uTile * 2 + (quadrantX & 1),
            vTile * 2 + (quadrantZ & 1)
        );
    }

    public int spanUnits() {
        return TileGridSpec.OBLIQUE_25D.spanUnits(lod);
    }

    public int originU() {
        return uTile * spanUnits();
    }

    public int originV() {
        return vTile * spanUnits();
    }
}
