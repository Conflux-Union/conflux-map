package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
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
     * Drops cached/known mesh state for chunks in region {@code (regionX, regionZ)} (16x16
     * chunks per region) belonging to {@code dimension} and {@code layerType}.
     */
    void invalidateRegion(
        DimensionId dimension,
        MapLayer.Type layerType,
        int regionX,
        int regionZ
    );

    /** Drops all cached and derived feed state (session clear). */
    void clear();
}
