package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshCache;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * M2 implementation of {@link ObliqueMeshFeed}: enumerates the 16x16-block chunks intersecting
 * {@link FreeOrbitProjection#visibleWorldBounds(double, double)}, serves cached meshes from a
 * {@link ChunkMeshCache}, and builds cache misses with {@link ChunkShellMesher} over a
 * {@link CompositeColumnView} (or any {@link ObliqueColumnSource}) within a configurable
 * per-frame build budget.
 *
 * <ul>
 *   <li>Visible chunk range uses {@code Math.floorDiv(blockCoord, 16)} so negative chunk
 *       coordinates are handled identically to positive ones.</li>
 *   <li>Chunks without explored/predicted data ({@code chunkYBounds == false}) are skipped
 *       without consuming the build budget or polluting the cache.</li>
 *   <li>Empty meshes ({@code data.isEmpty()}) are never cached or emitted; a bounded LRU set of
 *       recently observed empty keys avoids rebuilding them every frame.</li>
 *   <li>{@link #invalidateRegion} is scoped to the requested dimension and layer type and
 *       removes matching keys from both the shared cache and the feed's bookkeeping.</li>
 * </ul>
 */
public final class ObliqueM2MeshFeed implements ObliqueMeshFeed {
    /** Default maximum number of chunk meshes built per {@link #collectVisible} call. */
    public static final int DEFAULT_MAX_BUILDS_PER_FRAME = 8;
    /** Default cap on the bounded LRU set remembering chunks that meshed to nothing. */
    public static final int DEFAULT_EMPTY_KEY_CACHE_SIZE = 16_384;

    private final ObliqueColumnSource view;
    private final ChunkMeshCache cache;
    private final int emptyKeyCacheSize;

    private int maxBuildsPerFrame;
    private int buildsThisFrame;
    private long totalBuilds;
    private long totalCacheHits;

    /** Keys successfully cached through this feed, tracked so invalidation can be layer-scoped. */
    private final Set<ChunkMeshKey> populatedKeys = new HashSet<>();
    /** Bounded access-order LRU of keys whose built mesh was empty (not put in the cache). */
    private final LinkedHashMap<ChunkMeshKey, Boolean> knownEmpty;
    /** Reusable scratch array for {@link ObliqueColumnSource#chunkYBounds}. */
    private final int[] chunkBoundsScratch = new int[2];

    public ObliqueM2MeshFeed(final CompositeColumnView view) {
        this(view, new ChunkMeshCache(), DEFAULT_MAX_BUILDS_PER_FRAME);
    }

    public ObliqueM2MeshFeed(final CompositeColumnView view, final int maxBuildsPerFrame) {
        this(view, new ChunkMeshCache(), maxBuildsPerFrame);
    }

    public ObliqueM2MeshFeed(final CompositeColumnView view, final ChunkMeshCache cache) {
        this(view, cache, DEFAULT_MAX_BUILDS_PER_FRAME);
    }

    public ObliqueM2MeshFeed(
        final CompositeColumnView view,
        final ChunkMeshCache cache,
        final int maxBuildsPerFrame
    ) {
        this((ObliqueColumnSource) view, cache, maxBuildsPerFrame);
    }

    public ObliqueM2MeshFeed(
        final ObliqueColumnSource view,
        final ChunkMeshCache cache,
        final int maxBuildsPerFrame
    ) {
        this(view, cache, maxBuildsPerFrame, DEFAULT_EMPTY_KEY_CACHE_SIZE);
    }

    public ObliqueM2MeshFeed(
        final ObliqueColumnSource view,
        final ChunkMeshCache cache,
        final int maxBuildsPerFrame,
        final int emptyKeyCacheSize
    ) {
        this.view = Objects.requireNonNull(view, "view");
        this.cache = Objects.requireNonNull(cache, "cache");
        if (maxBuildsPerFrame < 0) {
            throw new IllegalArgumentException(
                "maxBuildsPerFrame must be >= 0: " + maxBuildsPerFrame
            );
        }
        if (emptyKeyCacheSize <= 0) {
            throw new IllegalArgumentException(
                "emptyKeyCacheSize must be positive: " + emptyKeyCacheSize
            );
        }
        this.maxBuildsPerFrame = maxBuildsPerFrame;
        this.emptyKeyCacheSize = emptyKeyCacheSize;
        this.knownEmpty = new LinkedHashMap<ChunkMeshKey, Boolean>(64, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(final Map.Entry<ChunkMeshKey, Boolean> eldest) {
                return size() > ObliqueM2MeshFeed.this.emptyKeyCacheSize;
            }
        };
    }

    public ObliqueColumnSource view() {
        return view;
    }

    public ChunkMeshCache cache() {
        return cache;
    }

    public synchronized int maxBuildsPerFrame() {
        return maxBuildsPerFrame;
    }

    public synchronized void setMaxBuildsPerFrame(final int maxBuildsPerFrame) {
        if (maxBuildsPerFrame < 0) {
            throw new IllegalArgumentException(
                "maxBuildsPerFrame must be >= 0: " + maxBuildsPerFrame
            );
        }
        this.maxBuildsPerFrame = maxBuildsPerFrame;
    }

    /** Builds attempted during the most recent {@link #collectVisible} call. */
    public synchronized int buildsThisFrame() {
        return buildsThisFrame;
    }

    /** Cumulative number of mesh builds attempted (including ones that produced empty meshes). */
    public synchronized long totalBuilds() {
        return totalBuilds;
    }

    /** Cumulative number of cache hits observed while collecting visible chunks. */
    public synchronized long totalCacheHits() {
        return totalCacheHits;
    }

    /** Number of chunks currently remembered as having produced an empty mesh. */
    public synchronized int knownEmptyCount() {
        return knownEmpty.size();
    }

    @Override
    public synchronized void collectVisible(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final FreeOrbitProjection projection,
        final int lod,
        final int minY,
        final int maxY,
        final long contentEpoch,
        final Consumer<MeshEntry> sink
    ) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(layerType, "layerType");
        Objects.requireNonNull(projection, "projection");
        Objects.requireNonNull(sink, "sink");
        if (lod < ChunkShellMesher.MIN_LOD || lod > ChunkShellMesher.MAX_LOD) {
            throw new IllegalArgumentException(
                "lod must be in [" + ChunkShellMesher.MIN_LOD + ", "
                    + ChunkShellMesher.MAX_LOD + "]: " + lod
            );
        }

        buildsThisFrame = 0;

        final FreeOrbitProjection.VisibleBounds bounds = projection.visibleWorldBounds(minY, maxY);
        final int minChunkX = Math.floorDiv(bounds.minBlockX(), 16);
        final int maxChunkX = Math.floorDiv(bounds.maxBlockX(), 16);
        final int minChunkZ = Math.floorDiv(bounds.minBlockZ(), 16);
        final int maxChunkZ = Math.floorDiv(bounds.maxBlockZ(), 16);

        for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
            for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
                final ChunkMeshKey key = new ChunkMeshKey(
                    dimension, layerType, lod, chunkX, chunkZ, contentEpoch
                );

                // Cache hit: emit immediately regardless of the per-frame build budget.
                final ChunkMeshData cached = cache.get(key);
                if (cached != null) {
                    totalCacheHits++;
                    if (!cached.isEmpty()) {
                        sink.accept(new MeshEntry(
                            key, cached,
                            cached.originX(), cached.originY(), cached.originZ(),
                            contentEpoch
                        ));
                    }
                    continue;
                }

                if (knownEmpty.containsKey(key)) {
                    continue;
                }
                if (buildsThisFrame >= maxBuildsPerFrame) {
                    continue;
                }
                // Only spend budget on chunks that actually hold explored/predicted data; absent
                // chunks are skipped for free and remain buildable once data arrives.
                if (!view.chunkYBounds(chunkX, chunkZ, chunkBoundsScratch)) {
                    continue;
                }

                buildsThisFrame++;
                totalBuilds++;
                final ChunkMeshData built = ChunkShellMesher.meshChunk(view, chunkX, chunkZ, lod);
                if (built == null || built.isEmpty()) {
                    // Remember the empty result so it is not re-meshed every frame.
                    knownEmpty.put(key, Boolean.TRUE);
                    continue;
                }
                cache.put(key, built);
                populatedKeys.add(key);
                sink.accept(new MeshEntry(
                    key, built,
                    built.originX(), built.originY(), built.originZ(),
                    contentEpoch
                ));
            }
        }
    }

    @Override
    public synchronized void invalidateRegion(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(layerType, "layerType");
        removeMatching(populatedKeys, k -> matchesRegion(k, dimension, layerType, regionX, regionZ));
        knownEmpty.keySet().removeIf(
            k -> matchesRegion(k, dimension, layerType, regionX, regionZ)
        );
    }

    @Override
    public synchronized void clear() {
        populatedKeys.clear();
        knownEmpty.clear();
        cache.clear();
        buildsThisFrame = 0;
        totalBuilds = 0L;
        totalCacheHits = 0L;
    }

    private void removeMatching(
        final Set<ChunkMeshKey> keys,
        final java.util.function.Predicate<ChunkMeshKey> predicate
    ) {
        final Iterator<ChunkMeshKey> it = keys.iterator();
        while (it.hasNext()) {
            final ChunkMeshKey key = it.next();
            if (predicate.test(key)) {
                it.remove();
                cache.remove(key);
            }
        }
    }

    private static boolean matchesRegion(
        final ChunkMeshKey key,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
        return key.dimension().equals(dimension)
            && key.layerType() == layerType
            && Math.floorDiv(key.chunkX(), 16) == regionX
            && Math.floorDiv(key.chunkZ(), 16) == regionZ;
    }
}
