package cn.net.rms.confluxmap.core.oblique.mesh;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import java.util.Objects;

/**
 * Cache key for one Full Mode 3D mesh buffer.
 *
 * <p>Identifies a mesh by dimension, map layer type, LOD, chunk/tile grid coordinates (chunk
 * coordinates for detail LOD 0-4 chunk meshes, or tile grid coordinates for coarse tile meshes),
 * and the content epoch/version that produced it. Stale epochs can therefore coexist briefly and
 * be invalidated without touching fresh meshes.
 */
public record ChunkMeshKey(
    DimensionId dimension,
    MapLayer.Type layerType,
    int lod,
    int chunkX,
    int chunkZ,
    long contentEpoch
) {
    public ChunkMeshKey {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(layerType, "layerType");
    }

    /** Convenience factory for a detail LOD 0 chunk mesh key. */
    public static ChunkMeshKey chunk(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int chunkX,
        final int chunkZ,
        final long contentEpoch
    ) {
        return new ChunkMeshKey(dimension, layerType, 0, chunkX, chunkZ, contentEpoch);
    }

    public ChunkMeshKey withEpoch(final long newEpoch) {
        return new ChunkMeshKey(dimension, layerType, lod, chunkX, chunkZ, newEpoch);
    }
}
