package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
import java.util.List;
import java.util.function.Consumer;

/**
 * Streams GPU-ready chunk meshes for the currently visible free-orbit viewport to a renderer
 * (Wave A / W1).
 *
 * <p>Implementations enumerate the chunks intersecting the camera's visible world bounds for a
 * dimension, layer type, LOD and content epoch, emitting a {@link MeshEntry} for every non-empty
 * mesh that is already cached or can be built within the frame budget.
 */
public interface ObliqueMeshFeed {
    /**
     * One visible chunk mesh ready to upload/draw.
     *
     * @param key     cache key identifying dimension, layer, LOD, chunk coords, and content epoch
     * @param data    immutable mesh geometry buffers
     * @param originX world-space X origin added to vertex-local positions
     * @param originY world-space Y origin added to vertex-local positions
     * @param originZ world-space Z origin added to vertex-local positions
     * @param revision monotonic per-mesh revision that changes whenever the mesh is rebuilt
     */
    record MeshEntry(
        ChunkMeshKey key,
        ChunkMeshData data,
        float originX,
        float originY,
        float originZ,
        long revision
    ) {
    }

    /**
     * Emits every currently visible non-empty chunk mesh to {@code sink}. Cache hits are emitted
     * immediately; cache misses are built up to the implementation's per-frame build budget and
     * skipped when the mesh is empty or the budget is exhausted (they remain eligible on later
     * frames).
     *
     * @param dimension    dimension whose chunks are streamed
     * @param layerType    map layer type (SURFACE, CAVE_AUTO, ...)
     * @param projection   current free-orbit projection supplying visible world bounds
     * @param lod          mesh level of detail (clamped to the implementation's supported range,
     *                     currently {@code 0..4})
     * @param minY         lowest world Y of the terrain slab in view
     * @param maxY         highest world Y of the terrain slab in view
     * @param contentEpoch content epoch used to key mesh cache entries
     * @param sink         receiver for each visible mesh entry
     */
    void collectVisible(
        DimensionId dimension,
        MapLayer.Type layerType,
        FreeOrbitProjection projection,
        int lod,
        int minY,
        int maxY,
        long contentEpoch,
        Consumer<MeshEntry> sink
    );

    /**
     * Collects visible meshes restricted to chunks within Chebyshev distance {@code maxChunkRadius}
     * of the viewport focus chunk (or unbounded when {@code maxChunkRadius <= 0}). Used by hybrid
     * near-mesh + far-heightfield-DDA rendering to keep LOD0 chunk work strictly near-field.
     */
    default void collectVisible(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final FreeOrbitProjection projection,
        final int lod,
        final int minY,
        final int maxY,
        final long contentEpoch,
        final int maxChunkRadius,
        final Consumer<MeshEntry> sink
    ) {
        collectVisible(dimension, layerType, projection, lod, minY, maxY, contentEpoch, sink);
    }

    /**
     * Optional underlying {@link ObliqueColumnSource} feeding this mesh feed, used by GPU
     * heightfield DDA renderers to sample K=1 region terrain without creating a duplicate view.
     */
    default ObliqueColumnSource columnSource() {
        return null;
    }

    /**
     * Softly pauses background async mesh building (cancels queued/in-flight work) while
     * keeping warm cached meshes resident for instant return (e.g. during auto-2D transitions).
     */
    default void pauseAsyncBuilds() {
    }

    /** Focus chunk X of the most recent radius-bounded {@link #collectVisible} call. */
    default int lastNearFocusChunkX() {
        return 0;
    }

    /** Focus chunk Z of the most recent radius-bounded {@link #collectVisible} call. */
    default int lastNearFocusChunkZ() {
        return 0;
    }

    /**
     * Largest Chebyshev chunk radius around {@code (lastNearFocusChunkX, lastNearFocusChunkZ)}
     * whose non-empty chunks are completely present in the most recent radius-bounded
     * {@link #collectVisible} call, or {@code -1} when no ring is complete.
     */
    default int lastNearReadyChunkRadius() {
        return -1;
    }

    /**
     * Propagates region invalidations recorded since {@code cursor} into {@code heightfield} and
     * returns the updated cursor.
     */
    default long syncHeightfieldInvalidations(
        final long cursor,
        final ObliqueHeightfieldField heightfield
    ) {
        return cursor;
    }

    /**
     * Drops cached/known mesh state for chunks in region {@code (regionX, regionZ)} (16x16
     * chunks per region) belonging to {@code dimension} and {@code layerType}.
     */
    void invalidateRegion(
        DimensionId dimension,
        MapLayer.Type layerType,
        int regionX,
        int regionZ
    );

    /**
     * Invalidates cached/known mesh state for {@code chunks} and their 1-chunk neighbor border
     * (so neighbor face culling, water edges, skirts, and corner AO re-stitch seamlessly).
     * When {@code detailOnly} is {@code true}, only detail meshes that consume {@code ChunkShell}s
     * need to be invalidated.
     */
    default void invalidateChunks(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final List<ChunkDelta> chunks,
        final boolean detailOnly
    ) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        final java.util.HashSet<Long> visitedRegions = new java.util.HashSet<>();
        for (final ChunkDelta c : chunks) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    final int rx = Math.floorDiv(c.chunkX() + dx, 16);
                    final int rz = Math.floorDiv(c.chunkZ() + dz, 16);
                    final long packed = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
                    if (visitedRegions.add(packed)) {
                        invalidateRegion(dimension, layerType, rx, rz);
                    }
                }
            }
        }
    }

    /**
     * Invalidates all chunks inside {@code (regionX, regionZ)} plus the 1-chunk border ring in
     * adjacent regions so cross-region face culling and AO re-stitch after disk load or shell
     * hydration.
     */
    default void invalidateRegionWithBorder(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ,
        final boolean detailOnly
    ) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                invalidateRegion(dimension, layerType, regionX + dx, regionZ + dz);
            }
        }
    }

    /** Drops all cached and derived feed state (session clear). */
    void clear();

    /** Conservative minimum world Y across loaded/predicted terrain (at most {@code defaultMinY}). */
    default int terrainMinY(final int defaultMinY) {
        return defaultMinY;
    }

    /** Conservative maximum world Y across loaded/predicted terrain (at least {@code defaultMaxY}). */
    default int terrainMaxY(final int defaultMaxY) {
        return defaultMaxY;
    }
}
