package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshCache;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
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
 *   <li>LOD values are clamped centrally to {@code [ChunkShellMesher.MIN_LOD,
 *       ChunkShellMesher.MAX_LOD]}.</li>
 *   <li>The enumerated chunk window is capped to {@link #MAX_VISIBLE_CHUNKS} centered on the
 *       camera so extreme zoom-out never loops over millions of chunk cells.</li>
 *   <li>Visited regions are deduplicated per frame and reported to
 *       {@link ObliqueColumnSource#onRegionVisitedForDetail(int, int)} (LOD 0-1) or
 *       {@link ObliqueColumnSource#onRegionVisitedForCoarse(int, int)} (LOD 2+) so lazy
 *       region/shell hydration works in the 3D mesh feed too.</li>
 *   <li>Every freshly meshed {@link ChunkMeshData} receives a monotonically increasing
 *       revision value (backed by an {@link AtomicLong}) emitted as
 *       {@link MeshEntry#revision()}.</li>
 * </ul>
 */
public final class ObliqueM2MeshFeed implements ObliqueMeshFeed {
    /** Default maximum number of chunk meshes built per {@link #collectVisible} call. */
    public static final int DEFAULT_MAX_BUILDS_PER_FRAME = 8;
    /** Default cap on the bounded LRU set remembering chunks that meshed to nothing. */
    public static final int DEFAULT_EMPTY_KEY_CACHE_SIZE = 16_384;
    /** Maximum number of chunk cells enumerated per {@link #collectVisible} call. */
    public static final int MAX_VISIBLE_CHUNKS = 16_384;

    private final ObliqueColumnSource view;
    private final ChunkMeshCache cache;
    private final int emptyKeyCacheSize;
    /** Monotonic per-mesh revision counter shared by all entries emitted by this feed. */
    private final AtomicLong nextMeshRevision = new AtomicLong();

    private int maxBuildsPerFrame;
    private int buildsThisFrame;
    private long totalBuilds;
    private long totalCacheHits;

    /** Keys successfully cached through this feed, tracked so invalidation can be layer-scoped. */
    private final Set<ChunkMeshKey> populatedKeys = new HashSet<>();
    /** Mesh revision per cached key (including externally populated cache hits). */
    private final Map<ChunkMeshKey, Long> meshRevisions = new HashMap<>();
    /** Bounded access-order LRU of keys whose built mesh was empty (not put in the cache). */
    private final LinkedHashMap<ChunkMeshKey, Boolean> knownEmpty;
    /** Keys meshed at LOD 0 via K=1 fallback before lazy shell hydration completed. */
    private final Set<ChunkMeshKey> k1FallbackKeys = new HashSet<>();
    /** Keys emitted during the current {@link #collectVisible} call, pinned against mid-frame eviction. */
    private final Set<ChunkMeshKey> emittedThisFrame = new HashSet<>();
    /** Reusable scratch array for {@link ObliqueColumnSource#chunkYBounds}. */
    private final int[] chunkBoundsScratch = new int[2];
    /** Reusable per-frame deduplicated set of visited region coordinates. */
    private final LongSet visitedRegions = new LongSet();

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
        final int effectiveLod = Math.max(
            ChunkShellMesher.MIN_LOD, Math.min(ChunkShellMesher.MAX_LOD, lod)
        );

        buildsThisFrame = 0;
        visitedRegions.clear();
        emittedThisFrame.clear();

        final FreeOrbitProjection.VisibleBounds bounds = projection.visibleWorldBounds(minY, maxY);
        int minChunkX = Math.floorDiv(bounds.minBlockX(), 16);
        int maxChunkX = Math.floorDiv(bounds.maxBlockX(), 16);
        int minChunkZ = Math.floorDiv(bounds.minBlockZ(), 16);
        int maxChunkZ = Math.floorDiv(bounds.maxBlockZ(), 16);
        if (minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
            return;
        }

        final double camX = projection.camera().centerX();
        final double camZ = projection.camera().centerZ();
        final int rawCenterChunkX = Math.floorDiv(clampToInt(camX), 16);
        final int rawCenterChunkZ = Math.floorDiv(clampToInt(camZ), 16);

        // Safety cap: keep the enumerated chunk window centered on the camera and bounded in
        // cell count so extreme zoom-out never loops over millions of chunk cells.
        final long width = (long) maxChunkX - minChunkX + 1L;
        final long height = (long) maxChunkZ - minChunkZ + 1L;
        if (width > 0L && height > 0L && width * height > MAX_VISIBLE_CHUNKS) {
            final double scale = Math.sqrt(MAX_VISIBLE_CHUNKS / ((double) width * (double) height));
            final int capW = Math.max(1, (int) Math.floor(width * scale));
            final int capH = Math.max(1, (int) Math.floor(height * scale));
            final int[] xRange = centeredWindow(minChunkX, maxChunkX, rawCenterChunkX, capW);
            final int[] zRange = centeredWindow(minChunkZ, maxChunkZ, rawCenterChunkZ, capH);
            minChunkX = xRange[0];
            maxChunkX = xRange[1];
            minChunkZ = zRange[0];
            maxChunkZ = zRange[1];
        }

        // Visit visible chunks in center-out Chebyshev rings so chunks under the camera center
        // always build and appear first rather than spending the per-frame budget on far corners.
        final int centerChunkX = Math.max(minChunkX, Math.min(maxChunkX, rawCenterChunkX));
        final int centerChunkZ = Math.max(minChunkZ, Math.min(maxChunkZ, rawCenterChunkZ));
        final int maxRadius = Math.max(
            Math.max(centerChunkX - minChunkX, maxChunkX - centerChunkX),
            Math.max(centerChunkZ - minChunkZ, maxChunkZ - centerChunkZ)
        );
        final boolean detailLod = effectiveLod <= 1;

        visitChunk(
            dimension, layerType, effectiveLod, detailLod,
            centerChunkX, centerChunkZ, contentEpoch, sink
        );
        for (int r = 1; r <= maxRadius; r++) {
            final int zTop = centerChunkZ - r;
            final int zBot = centerChunkZ + r;
            final int xStart = Math.max(minChunkX, centerChunkX - r);
            final int xEnd = Math.min(maxChunkX, centerChunkX + r);
            if (zTop >= minChunkZ && zTop <= maxChunkZ) {
                for (int cx = xStart; cx <= xEnd; cx++) {
                    visitChunk(dimension, layerType, effectiveLod, detailLod, cx, zTop, contentEpoch, sink);
                }
            }
            if (zBot >= minChunkZ && zBot <= maxChunkZ) {
                for (int cx = xStart; cx <= xEnd; cx++) {
                    visitChunk(dimension, layerType, effectiveLod, detailLod, cx, zBot, contentEpoch, sink);
                }
            }
            final int xLeft = centerChunkX - r;
            final int xRight = centerChunkX + r;
            final int zStart = Math.max(minChunkZ, zTop + 1);
            final int zEnd = Math.min(maxChunkZ, zBot - 1);
            if (xLeft >= minChunkX && xLeft <= maxChunkX) {
                for (int cz = zStart; cz <= zEnd; cz++) {
                    visitChunk(dimension, layerType, effectiveLod, detailLod, xLeft, cz, contentEpoch, sink);
                }
            }
            if (xRight >= minChunkX && xRight <= maxChunkX) {
                for (int cz = zStart; cz <= zEnd; cz++) {
                    visitChunk(dimension, layerType, effectiveLod, detailLod, xRight, cz, contentEpoch, sink);
                }
            }
        }
    }

    private void visitChunk(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int effectiveLod,
        final boolean detailLod,
        final int chunkX,
        final int chunkZ,
        final long contentEpoch,
        final Consumer<MeshEntry> sink
    ) {
        final int regionX = Math.floorDiv(chunkX, 16);
        final int regionZ = Math.floorDiv(chunkZ, 16);
        if (visitedRegions.add(packRegion(regionX, regionZ))) {
            if (detailLod) {
                view.onRegionVisitedForDetail(regionX, regionZ);
            } else {
                view.onRegionVisitedForCoarse(regionX, regionZ);
            }
        }

        final ChunkMeshKey key = new ChunkMeshKey(
            dimension, layerType, effectiveLod, chunkX, chunkZ, contentEpoch
        );

        // Cache hit: emit immediately regardless of the per-frame build budget, unless an earlier
        // LOD 0 K=1 fallback can now be upgraded to a newly hydrated ChunkShell.
        final ChunkMeshData cached = cache.get(key);
        if (cached != null) {
            if (effectiveLod == 0
                && k1FallbackKeys.contains(key)
                && buildsThisFrame < maxBuildsPerFrame
                && view.getShell(chunkX, chunkZ) != null) {
                buildsThisFrame++;
                totalBuilds++;
                final ChunkMeshData upgraded = ChunkShellMesher.meshChunk(
                    view, chunkX, chunkZ, effectiveLod
                );
                k1FallbackKeys.remove(key);
                if (upgraded != null && !upgraded.isEmpty()) {
                    final long revision = nextMeshRevision.incrementAndGet();
                    emittedThisFrame.add(key);
                    cache.putRetaining(key, upgraded, emittedThisFrame);
                    populatedKeys.add(key);
                    meshRevisions.put(key, revision);
                    sink.accept(new MeshEntry(
                        key, upgraded,
                        upgraded.originX(), upgraded.originY(), upgraded.originZ(),
                        revision
                    ));
                    return;
                }
            }
            totalCacheHits++;
            emittedThisFrame.add(key);
            if (!cached.isEmpty()) {
                sink.accept(new MeshEntry(
                    key, cached,
                    cached.originX(), cached.originY(), cached.originZ(),
                    revisionFor(key)
                ));
            }
            return;
        }

        if (knownEmpty.containsKey(key)) {
            return;
        }
        if (buildsThisFrame >= maxBuildsPerFrame) {
            emitCachedFallbackLod(dimension, layerType, effectiveLod, chunkX, chunkZ, contentEpoch, sink);
            return;
        }
        // Only spend budget on chunks that actually hold explored/predicted data; absent
        // chunks are skipped for free and remain buildable once data arrives.
        if (!view.chunkYBounds(chunkX, chunkZ, chunkBoundsScratch)) {
            return;
        }

        buildsThisFrame++;
        totalBuilds++;
        final boolean hadShellBeforeMesh = effectiveLod == 0 && view.getShell(chunkX, chunkZ) != null;
        final ChunkMeshData built = ChunkShellMesher.meshChunk(
            view, chunkX, chunkZ, effectiveLod
        );
        if (built == null || built.isEmpty()) {
            // Remember the empty result so it is not re-meshed every frame.
            knownEmpty.put(key, Boolean.TRUE);
            k1FallbackKeys.remove(key);
            return;
        }
        if (effectiveLod == 0 && !hadShellBeforeMesh) {
            k1FallbackKeys.add(key);
        } else {
            k1FallbackKeys.remove(key);
        }
        final long revision = nextMeshRevision.incrementAndGet();
        emittedThisFrame.add(key);
        cache.putRetaining(key, built, emittedThisFrame);
        populatedKeys.add(key);
        meshRevisions.put(key, revision);
        sink.accept(new MeshEntry(
            key, built,
            built.originX(), built.originY(), built.originZ(),
            revision
        ));
    }

    /**
     * When the target LOD is not yet cached and this frame's build budget is full, emits the
     * nearest already-cached LOD for the same chunk so zooming across LOD thresholds never blanks
     * out the map while the target LOD streams in.
     */
    private void emitCachedFallbackLod(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int targetLod,
        final int chunkX,
        final int chunkZ,
        final long contentEpoch,
        final Consumer<MeshEntry> sink
    ) {
        final int maxDelta = ChunkShellMesher.MAX_LOD - ChunkShellMesher.MIN_LOD;
        for (int delta = 1; delta <= maxDelta; delta++) {
            final int coarser = targetLod + delta;
            if (coarser <= ChunkShellMesher.MAX_LOD) {
                if (tryEmitCachedLod(dimension, layerType, coarser, chunkX, chunkZ, contentEpoch, sink)) {
                    return;
                }
            }
            final int finer = targetLod - delta;
            if (finer >= ChunkShellMesher.MIN_LOD) {
                if (tryEmitCachedLod(dimension, layerType, finer, chunkX, chunkZ, contentEpoch, sink)) {
                    return;
                }
            }
        }
    }

    private boolean tryEmitCachedLod(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int lod,
        final int chunkX,
        final int chunkZ,
        final long contentEpoch,
        final Consumer<MeshEntry> sink
    ) {
        final ChunkMeshKey fallbackKey = new ChunkMeshKey(
            dimension, layerType, lod, chunkX, chunkZ, contentEpoch
        );
        final ChunkMeshData fallback = cache.get(fallbackKey);
        if (fallback == null) {
            return false;
        }
        emittedThisFrame.add(fallbackKey);
        if (!fallback.isEmpty()) {
            sink.accept(new MeshEntry(
                fallbackKey, fallback,
                fallback.originX(), fallback.originY(), fallback.originZ(),
                revisionFor(fallbackKey)
            ));
        }
        return true;
    }

    /** Revision for a cached mesh, assigning a fresh monotonic value to externally cached keys. */
    private long revisionFor(final ChunkMeshKey key) {
        Long revision = meshRevisions.get(key);
        if (revision == null) {
            revision = nextMeshRevision.incrementAndGet();
            meshRevisions.put(key, revision);
        }
        return revision;
    }

    private static int clampToInt(final double value) {
        if (value <= Integer.MIN_VALUE) {
            return Integer.MIN_VALUE;
        }
        if (value >= Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return (int) Math.floor(value);
    }

    private static int[] centeredWindow(
        final int min, final int max, final int center, final int size
    ) {
        final int clampedCenter = Math.max(min, Math.min(max, center));
        int start = clampedCenter - (size - 1) / 2;
        int end = start + size - 1;
        if (start < min) {
            start = min;
            end = Math.min(max, start + size - 1);
        }
        if (end > max) {
            end = max;
            start = Math.max(min, end - size + 1);
        }
        return new int[] { start, end };
    }

    private static long packRegion(final int regionX, final int regionZ) {
        return (((long) regionX) << 32) ^ (regionZ & 0xFFFFFFFFL);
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
        removeRevisions(predicateRegion(dimension, layerType, regionX, regionZ));
        knownEmpty.keySet().removeIf(
            k -> matchesRegion(k, dimension, layerType, regionX, regionZ)
        );
        k1FallbackKeys.removeIf(
            k -> matchesRegion(k, dimension, layerType, regionX, regionZ)
        );
    }

    @Override
    public synchronized void clear() {
        populatedKeys.clear();
        meshRevisions.clear();
        knownEmpty.clear();
        k1FallbackKeys.clear();
        emittedThisFrame.clear();
        cache.clear();
        buildsThisFrame = 0;
        totalBuilds = 0L;
        totalCacheHits = 0L;
    }

    private void removeRevisions(
        final java.util.function.Predicate<ChunkMeshKey> predicate
    ) {
        final Iterator<Map.Entry<ChunkMeshKey, Long>> it = meshRevisions.entrySet().iterator();
        while (it.hasNext()) {
            final ChunkMeshKey key = it.next().getKey();
            if (predicate.test(key)) {
                it.remove();
                cache.remove(key);
            }
        }
    }

    private static java.util.function.Predicate<ChunkMeshKey> predicateRegion(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
        return k -> matchesRegion(k, dimension, layerType, regionX, regionZ);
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

    /** Small primitive open-addressing long set dedicated to per-frame region deduplication. */
    private static final class LongSet {
        private long[] values = new long[64];
        private boolean[] used = new boolean[64];
        private int size;
        private int threshold = 48;

        void clear() {
            if (size > 0) {
                java.util.Arrays.fill(used, false);
                size = 0;
            }
        }

        boolean add(final long value) {
            if (size >= threshold) {
                grow();
            }
            final int mask = values.length - 1;
            int slot = mix(value) & mask;
            while (used[slot]) {
                if (values[slot] == value) {
                    return false;
                }
                slot = (slot + 1) & mask;
            }
            used[slot] = true;
            values[slot] = value;
            size++;
            return true;
        }

        private void grow() {
            final long[] oldValues = values;
            final boolean[] oldUsed = used;
            values = new long[oldValues.length << 1];
            used = new boolean[oldValues.length << 1];
            threshold = (int) (values.length * 0.75f);
            size = 0;
            final int mask = values.length - 1;
            for (int i = 0; i < oldValues.length; i++) {
                if (!oldUsed[i]) {
                    continue;
                }
                final long value = oldValues[i];
                int slot = mix(value) & mask;
                while (used[slot]) {
                    slot = (slot + 1) & mask;
                }
                used[slot] = true;
                values[slot] = value;
                size++;
            }
        }

        private static int mix(final long value) {
            long h = value * 0x9E3779B97F4A7C15L;
            h ^= h >>> 32;
            return (int) (h ^ (h >>> 16));
        }
    }
}
