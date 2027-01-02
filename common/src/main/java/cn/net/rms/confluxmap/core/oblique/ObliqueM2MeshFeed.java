package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshCache;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshKey;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * M2 implementation of {@link ObliqueMeshFeed}: enumerates the frustum-visible 16x16-block chunks
 * within {@link FreeOrbitProjection#visibleWorldBounds(double, double)}, pins and serves all
 * cached meshes in a first pass (eliminating mid-frame LRU eviction flicker), and builds cache
 * misses either synchronously within a per-frame budget or asynchronously on background worker
 * threads so interactive rendering never blocks on meshing or native prediction sampling.
 */
public final class ObliqueM2MeshFeed implements ObliqueMeshFeed {
    private static final org.apache.logging.log4j.Logger LOGGER =
        org.apache.logging.log4j.LogManager.getLogger(ObliqueM2MeshFeed.class);

    /** Default maximum number of chunk meshes built synchronously per {@link #collectVisible} call. */
    public static final int DEFAULT_MAX_BUILDS_PER_FRAME = 8;
    /** Default cap on the bounded LRU set remembering chunks that meshed to nothing. */
    public static final int DEFAULT_EMPTY_KEY_CACHE_SIZE = 16_384;
    /** Maximum number of frustum-visible chunk cells collected per {@link #collectVisible} call. */
    public static final int MAX_VISIBLE_CHUNKS = 16_384;
    /** Default concurrent background worker tasks when an async executor is supplied. */
    public static final int DEFAULT_ASYNC_CONCURRENCY = 8;
    /** Upper bound on pending async build keys queued per frame (center-out priority). */
    public static final int MAX_ASYNC_QUEUE_SIZE = 4_096;
    /** Maximum meshes a single worker submission builds before yielding cooperatively to the pool. */
    private static final int MAX_WORKER_BATCH = 64;
    /**
     * Claim one key per lock acquisition so workers always pull the closest radial center-out tile,
     * deliver each finished mesh immediately without head-of-line blocking behind slow cubiomes
     * tiles, and switch to a new LOD or viewport with single-tile latency.
     */
    private static final int WORKER_POLL_BATCH = 1;

    private final ObliqueColumnSource view;
    private final ChunkMeshCache cache;
    private final int emptyKeyCacheSize;
    private final Executor asyncExecutor;
    private final int asyncConcurrency;
    /** Monotonic per-mesh revision counter shared by all entries emitted by this feed. */
    private final AtomicLong nextMeshRevision = new AtomicLong();

    private int maxBuildsPerFrame;
    private int buildsThisFrame;
    private long totalBuilds;
    private long totalCacheHits;
    private boolean terrainYBoundsCached;
    private int cachedGlobalMinY;
    private int cachedGlobalMaxY;

    /** Keys successfully cached through this feed, tracked so invalidation can be layer-scoped. */
    private final Set<ChunkMeshKey> populatedKeys = new HashSet<>();
    /** Mesh revision per cached key (including externally populated cache hits). */
    private final Map<ChunkMeshKey, Long> meshRevisions = new HashMap<>();
    /** Bounded access-order LRU of keys whose built mesh was empty (not put in the cache). */
    private final LinkedHashMap<ChunkMeshKey, Boolean> knownEmpty;
    /** Keys meshed at LOD 0 via K=1 fallback before lazy shell hydration completed. */
    private final Set<ChunkMeshKey> k1FallbackKeys = new HashSet<>();
    /**
     * Cached keys marked dirty by live world mutations in async mode: kept visible (stale-while-
     * revalidating) until the background worker commits the replacement mesh, preventing 1-frame
     * blank flicker when chunks capture or shells hydrate.
     */
    private final Set<ChunkMeshKey> staleKeys = new HashSet<>();
    /** Keys emitted during the current {@link #collectVisible} call, pinned against mid-frame eviction. */
    private final Set<ChunkMeshKey> emittedThisFrame = new HashSet<>();
    private final Consumer<ChunkMeshKey> evictionListener = this::onCacheKeyEvicted;

    /** Reusable scratch arrays for zero-allocation frustum culling and ring ordering. */
    private final int[] chunkBoundsScratch = new int[2];
    private final int[] lodResidentCountsScratch = new int[ChunkShellMesher.MAX_LOD + 1];
    private final LongSet visitedRegions = new LongSet();
    private final LongSet coveredCoarseFallbacks = new LongSet();
    private final LongSet selectedCoarseFallbacks = new LongSet();
    private final LongSet emittedCoarseFallbacks = new LongSet();
    private final FrustumPlanes frustum = new FrustumPlanes();
    private long[] candidateChunks = new long[1024];
    private int[] candidateRadii = new int[1024];
    private int[] ringCounts = new int[128];
    private int[] ringOffsets = new int[128];
    private long[] orderedChunks = new long[1024];
    private final List<MeshEntry> hitEntriesScratch = new ArrayList<>(512);
    private final List<ChunkMeshKey> missKeysScratch = new ArrayList<>(256);
    private final List<ChunkMeshKey> selectedCoarseKeysScratch = new ArrayList<>(128);
    private final List<ChunkMeshKey> uncoveredFinerMissesScratch = new ArrayList<>(128);
    private final List<ChunkMeshKey> upgradeKeysScratch = new ArrayList<>(64);

    /** Async background mesh build coordination (guarded by {@code this} except lock-free completion queue). */
    private final ArrayDeque<ChunkMeshKey> asyncQueue = new ArrayDeque<>();
    private final Set<ChunkMeshKey> asyncQueuedSet = new HashSet<>();
    private final Set<ChunkMeshKey> inFlightKeys = new HashSet<>();
    private final Set<ChunkMeshKey> cancelledInFlightKeys = new HashSet<>();
    private final ConcurrentLinkedQueue<CompletedBuild> completedAsyncBuilds =
        new ConcurrentLinkedQueue<>();
    private int activeWorkers;
    private volatile long feedGeneration;
    private int lastTargetLod = -1;
    private DimensionId lastTargetDimension;
    private MapLayer.Type lastTargetLayer;
    private long lastTargetEpoch;
    private long collectCallSerial;
    private long asyncFailureCount;
    private long lastFailureLogNanos;
    private final Map<ChunkMeshKey, Integer> failureCounts = new HashMap<>();
    private final Map<ChunkMeshKey, Long> failedRetryAfterCall = new HashMap<>();
    private final Map<Long, List<ChunkMeshKey>> knownEmptyByChunk = new HashMap<>();
    private int lastNearFocusChunkX;
    private int lastNearFocusChunkZ;
    private int lastNearReadyChunkRadius = -1;
    private static final int REGION_INVALIDATION_RING_SIZE = 256;
    private final long[] recentInvalidatedRegions = new long[REGION_INVALIDATION_RING_SIZE];
    private long regionInvalidationSerial;

    private record CompletedBuild(
        ChunkMeshKey key,
        ChunkMeshData mesh,
        boolean hadShellBeforeMesh,
        long generation,
        boolean failed
    ) {
    }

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
        this(view, cache, maxBuildsPerFrame, DEFAULT_EMPTY_KEY_CACHE_SIZE, null, 0);
    }

    public ObliqueM2MeshFeed(
        final ObliqueColumnSource view,
        final ChunkMeshCache cache,
        final int maxBuildsPerFrame,
        final int emptyKeyCacheSize
    ) {
        this(view, cache, maxBuildsPerFrame, emptyKeyCacheSize, null, 0);
    }

    /**
     * Creates a mesh feed backed by an asynchronous worker {@code asyncExecutor}. When
     * {@code maxBuildsPerFrame == 0}, {@link #collectVisible} never meshes on the caller/render
     * thread and instead streams cached/fallback-LOD meshes while scheduling prioritized center-out
     * builds onto {@code asyncExecutor}.
     */
    public ObliqueM2MeshFeed(
        final ObliqueColumnSource view,
        final ChunkMeshCache cache,
        final int maxBuildsPerFrame,
        final Executor asyncExecutor,
        final int asyncConcurrency
    ) {
        this(
            view,
            cache,
            maxBuildsPerFrame,
            DEFAULT_EMPTY_KEY_CACHE_SIZE,
            Objects.requireNonNull(asyncExecutor, "asyncExecutor"),
            Math.max(1, asyncConcurrency)
        );
    }

    private ObliqueM2MeshFeed(
        final ObliqueColumnSource view,
        final ChunkMeshCache cache,
        final int maxBuildsPerFrame,
        final int emptyKeyCacheSize,
        final Executor asyncExecutor,
        final int asyncConcurrency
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
        this.asyncExecutor = asyncExecutor;
        this.asyncConcurrency = asyncExecutor == null ? 0 : Math.max(1, asyncConcurrency);
        this.knownEmpty = new LinkedHashMap<ChunkMeshKey, Boolean>(64, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(final Map.Entry<ChunkMeshKey, Boolean> eldest) {
                if (size() > ObliqueM2MeshFeed.this.emptyKeyCacheSize) {
                    unindexKnownEmptyLocked(eldest.getKey());
                    return true;
                }
                return false;
            }
        };
    }

    private void markKnownEmptyLocked(final ChunkMeshKey key) {
        if (knownEmpty.put(key, Boolean.TRUE) == null) {
            final long chunkCoord = packCoords(key.chunkX(), key.chunkZ());
            knownEmptyByChunk.computeIfAbsent(chunkCoord, ignored -> new ArrayList<>(2)).add(key);
        }
    }

    private void unmarkKnownEmptyLocked(final ChunkMeshKey key) {
        if (knownEmpty.remove(key) != null) {
            unindexKnownEmptyLocked(key);
        }
    }

    private void unindexKnownEmptyLocked(final ChunkMeshKey key) {
        final long chunkCoord = packCoords(key.chunkX(), key.chunkZ());
        final List<ChunkMeshKey> bucket = knownEmptyByChunk.get(chunkCoord);
        if (bucket != null) {
            bucket.remove(key);
            if (bucket.isEmpty()) {
                knownEmptyByChunk.remove(chunkCoord);
            }
        }
    }

    public ObliqueColumnSource view() {
        return view;
    }

    @Override
    public synchronized void pauseAsyncBuilds() {
        feedGeneration++;
        asyncQueue.clear();
        asyncQueuedSet.clear();
        completedAsyncBuilds.clear();
        cancelledInFlightKeys.addAll(inFlightKeys);
    }

    private void ensureTerrainYBoundsLocked() {
        if (terrainYBoundsCached) {
            return;
        }
        final ObliqueColumnSource reader = view.freshReader();
        cachedGlobalMinY = reader.globalMinY();
        cachedGlobalMaxY = reader.globalMaxY();
        terrainYBoundsCached = true;
    }

    @Override
    public synchronized int terrainMinY(final int defaultMinY) {
        ensureTerrainYBoundsLocked();
        return Math.min(defaultMinY, cachedGlobalMinY);
    }

    @Override
    public synchronized int terrainMaxY(final int defaultMaxY) {
        ensureTerrainYBoundsLocked();
        return Math.max(defaultMaxY, cachedGlobalMaxY);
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

    /** Number of async worker builds that threw a recoverable exception and were not cached empty. */
    public synchronized long asyncFailureCount() {
        return asyncFailureCount;
    }

    @Override
    public synchronized int lastNearFocusChunkX() {
        return lastNearFocusChunkX;
    }

    @Override
    public synchronized int lastNearFocusChunkZ() {
        return lastNearFocusChunkZ;
    }

    @Override
    public synchronized int lastNearReadyChunkRadius() {
        return lastNearReadyChunkRadius;
    }

    private void recordInvalidatedRegionLocked(final int regionX, final int regionZ) {
        final long packed = packCoords(regionX, regionZ);
        if (regionInvalidationSerial > 0L) {
            final long prev = recentInvalidatedRegions[
                (int) ((regionInvalidationSerial - 1L) % REGION_INVALIDATION_RING_SIZE)
            ];
            if (prev == packed) {
                return;
            }
        }
        recentInvalidatedRegions[(int) (regionInvalidationSerial % REGION_INVALIDATION_RING_SIZE)] =
            packed;
        regionInvalidationSerial++;
    }

    private void onCacheKeyEvicted(final ChunkMeshKey evicted) {
        populatedKeys.remove(evicted);
        meshRevisions.remove(evicted);
        k1FallbackKeys.remove(evicted);
        staleKeys.remove(evicted);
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
        collectVisible(dimension, layerType, projection, lod, minY, maxY, contentEpoch, 0, sink);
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
        final int maxChunkRadius,
        final Consumer<MeshEntry> sink
    ) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(layerType, "layerType");
        Objects.requireNonNull(projection, "projection");
        Objects.requireNonNull(sink, "sink");
        final int effectiveLod = Math.max(
            ChunkShellMesher.MIN_LOD, Math.min(ChunkShellMesher.MAX_LOD, lod)
        );

        collectCallSerial++;
        buildsThisFrame = 0;
        lastNearReadyChunkRadius = -1;
        visitedRegions.clear();
        hitEntriesScratch.clear();
        missKeysScratch.clear();
        upgradeKeysScratch.clear();

        // On zoom/LOD changes, immediately clear the pending queue so workers pivot to the new
        // LOD on their very next poll (WORKER_POLL_BATCH == 1), while still letting already
        // in-flight valid meshes of the same dimension/layer/epoch commit into the cache for
        // instant hits on rapid back-and-forth zooming. Only cancel in-flight builds when the
        // session target (dimension, layer, or content epoch) actually changes.
        if (asyncExecutor != null && lastTargetLod >= 0) {
            final boolean sessionTargetChanged = !dimension.equals(lastTargetDimension)
                || lastTargetLayer != layerType
                || lastTargetEpoch != contentEpoch;
            if (sessionTargetChanged || lastTargetLod != effectiveLod) {
                asyncQueue.clear();
                asyncQueuedSet.clear();
                if (sessionTargetChanged) {
                    for (final ChunkMeshKey inFlight : inFlightKeys) {
                        if (!matchesSessionTarget(inFlight, dimension, layerType, contentEpoch)) {
                            cancelledInFlightKeys.add(inFlight);
                        }
                    }
                }
            }
        }
        lastTargetLod = effectiveLod;
        lastTargetDimension = dimension;
        lastTargetLayer = layerType;
        lastTargetEpoch = contentEpoch;

        // Integrate completed background builds without mid-batch eviction; collectVisible
        // re-pins all currently visible tiles in Phase 1/2 and trims excess once at the end.
        drainCompletedAsyncBuilds(false);
        emittedThisFrame.clear();

        final ObliqueColumnSource frameView = view.freshReader();
        final int loY = Math.min(minY, maxY);
        final int hiY = Math.max(minY, maxY);
        final FreeOrbitProjection.VisibleBounds bounds = projection.visibleWorldBounds(loY, hiY);
        int minChunkX = Math.floorDiv(bounds.minBlockX(), 16);
        int maxChunkX = Math.floorDiv(bounds.maxBlockX(), 16);
        int minChunkZ = Math.floorDiv(bounds.minBlockZ(), 16);
        int maxChunkZ = Math.floorDiv(bounds.maxBlockZ(), 16);
        if (minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
            cache.trimRetaining(emittedThisFrame, evictionListener);
            return;
        }

        // Extract exact 6-plane clip-space frustum so off-screen corners of the rotated/tilted
        // AABB are culled at region (256x256) and chunk (16x16) granularity.
        final FreeOrbitCamera camera = projection.camera();
        frustum.setFromViewProj(camera.viewProjectionMatrix());

        // Focus chunk: project screen center onto the terrain slab so low-pitch views prioritize
        // and cap around what is actually visible on screen rather than behind the bottom edge.
        final double focusRefY = Math.max(loY, Math.min(hiY, camera.centerY()));
        final FreeOrbitProjection.WorldXZ focusXZ = projection.screenToWorldAtY(
            camera.viewportWidth() * 0.5, camera.viewportHeight() * 0.5, focusRefY
        );
        final int focusChunkX = Math.max(
            minChunkX, Math.min(maxChunkX, Math.floorDiv(clampToInt(focusXZ.x()), 16))
        );
        final int focusChunkZ = Math.max(
            minChunkZ, Math.min(maxChunkZ, Math.floorDiv(clampToInt(focusXZ.z()), 16))
        );
        lastNearFocusChunkX = focusChunkX;
        lastNearFocusChunkZ = focusChunkZ;
        if (maxChunkRadius > 0) {
            minChunkX = Math.max(minChunkX, focusChunkX - maxChunkRadius);
            maxChunkX = Math.min(maxChunkX, focusChunkX + maxChunkRadius);
            minChunkZ = Math.max(minChunkZ, focusChunkZ - maxChunkRadius);
            maxChunkZ = Math.min(maxChunkZ, focusChunkZ + maxChunkRadius);
            if (minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
                cache.trimRetaining(emittedThisFrame, evictionListener);
                return;
            }
        }

        final int visibleCount = collectFrustumOrderedCells(
            minChunkX, maxChunkX, minChunkZ, maxChunkZ,
            focusChunkX, focusChunkZ, effectiveLod, loY, hiY + 1
        );
        if (visibleCount <= 0) {
            cache.trimRetaining(emittedThisFrame, evictionListener);
            return;
        }

        // LOD 1 uses coarse macro meshes and never reads Frame 2 shells, so only LOD 0 needs
        // detail-tier region hydration hooks.
        final boolean detailLod = effectiveLod == 0;
        final int tilesPerRegionShift = 4 - effectiveLod;
        cache.copyResidentCountsByLod(lodResidentCountsScratch);
        boolean anyCoarserLodResident = false;
        boolean anyFinerLodResident = false;
        for (int l = ChunkShellMesher.MIN_LOD; l <= ChunkShellMesher.MAX_LOD; l++) {
            if (lodResidentCountsScratch[l] > 0) {
                if (l > effectiveLod) {
                    anyCoarserLodResident = true;
                } else if (l < effectiveLod) {
                    anyFinerLodResident = true;
                }
            }
        }
        coveredCoarseFallbacks.clear();
        selectedCoarseFallbacks.clear();
        emittedCoarseFallbacks.clear();
        selectedCoarseKeysScratch.clear();
        uncoveredFinerMissesScratch.clear();

        // Phase 1: visit all visible chunks/macro-tiles, fire deduplicated region hydration hooks,
        // and immediately pin every cache hit in emittedThisFrame so Phase 2 builds can NEVER
        // evict an already-visible tile from the outer rings.
        for (int idx = 0; idx < visibleCount; idx++) {
            final long packed = orderedChunks[idx];
            final int tx = unpackX(packed);
            final int tz = unpackZ(packed);
            final int regionX = tx >> tilesPerRegionShift;
            final int regionZ = tz >> tilesPerRegionShift;
            if (visitedRegions.add(packCoords(regionX, regionZ))) {
                if (detailLod) {
                    frameView.onRegionVisitedForDetail(regionX, regionZ);
                } else {
                    frameView.onRegionVisitedForCoarse(regionX, regionZ);
                }
            }

            final ChunkMeshKey key = new ChunkMeshKey(
                dimension, layerType, effectiveLod, tx, tz, contentEpoch
            );
            final ChunkMeshData cached = cache.get(key);
            if (cached != null) {
                emittedThisFrame.add(key);
                if (anyCoarserLodResident) {
                    markCoveredCoarserParents(effectiveLod, tx, tz);
                }
                final boolean needsShellUpgrade = effectiveLod == 0
                    && k1FallbackKeys.contains(key)
                    && frameView.getShell(tx, tz) != null;
                final boolean needsStaleRebuild = staleKeys.contains(key);
                if (needsShellUpgrade || needsStaleRebuild) {
                    if (asyncExecutor != null && maxBuildsPerFrame == 0) {
                        // Stale-while-revalidating: keep drawing the resident mesh without any
                        // blank flicker while the async worker builds the replacement in-place.
                        totalCacheHits++;
                        if (!cached.isEmpty()) {
                            hitEntriesScratch.add(new MeshEntry(
                                key, cached,
                                cached.originX(), cached.originY(), cached.originZ(),
                                revisionFor(key)
                            ));
                        }
                        upgradeKeysScratch.add(key);
                    } else {
                        upgradeKeysScratch.add(key);
                    }
                    continue;
                }
                totalCacheHits++;
                if (!cached.isEmpty()) {
                    hitEntriesScratch.add(new MeshEntry(
                        key, cached,
                        cached.originX(), cached.originY(), cached.originZ(),
                        revisionFor(key)
                    ));
                }
                continue;
            }
            // Refresh access-order recency via get() instead of containsKey().
            if (knownEmpty.get(key) == null) {
                missKeysScratch.add(key);
            }
        }

        int minMissingRing = maxChunkRadius > 0 ? (maxChunkRadius + 1) : 0;
        final int macroChunks = 1 << effectiveLod;
        final int focusTx = focusChunkX >> effectiveLod;
        final int focusTz = focusChunkZ >> effectiveLod;

        // Phase 2: process shell upgrades and cache misses in center-out order.
        if (asyncExecutor != null && maxBuildsPerFrame == 0) {
            asyncQueue.clear();
            asyncQueuedSet.clear();
            for (int i = 0; i < upgradeKeysScratch.size(); i++) {
                enqueueAsyncKey(upgradeKeysScratch.get(i));
            }
            for (int i = 0; i < missKeysScratch.size(); i++) {
                final ChunkMeshKey missKey = missKeysScratch.get(i);
                final int tx = missKey.chunkX();
                final int tz = missKey.chunkZ();
                final boolean hasData = hasDataForCell(frameView, effectiveLod, tx, tz);
                if (hasData) {
                    if (maxChunkRadius > 0) {
                        final int ring = Math.max(
                            Math.abs(tx - focusTx),
                            Math.abs(tz - focusTz)
                        ) * macroChunks;
                        if (ring < minMissingRing) {
                            minMissingRing = ring;
                        }
                    }
                    if (asyncQueue.size() < MAX_ASYNC_QUEUE_SIZE) {
                        enqueueAsyncKey(missKey);
                    }
                }
                if (anyCoarserLodResident || anyFinerLodResident) {
                    selectFallbackForMiss(
                        dimension, layerType, effectiveLod, tx, tz, contentEpoch,
                        hasData, anyCoarserLodResident, anyFinerLodResident
                    );
                }
            }
            emitAtomicCoarseFallbacksAndHits(
                dimension, layerType, effectiveLod, contentEpoch, sink
            );
            lastNearReadyChunkRadius = maxChunkRadius > 0 ? Math.max(-1, minMissingRing - 1) : -1;
            hitEntriesScratch.clear();
            upgradeKeysScratch.clear();
            missKeysScratch.clear();
            selectedCoarseKeysScratch.clear();
            uncoveredFinerMissesScratch.clear();
            cache.trimRetaining(emittedThisFrame, evictionListener);
            scheduleAsyncWorkersLocked();
            return;
        }

        // Synchronous build path (and hybrid positive-budget path).
        for (int i = 0; i < upgradeKeysScratch.size(); i++) {
            final ChunkMeshKey key = upgradeKeysScratch.get(i);
            if (buildsThisFrame < maxBuildsPerFrame) {
                buildsThisFrame++;
                totalBuilds++;
                final boolean hadShellBeforeMesh =
                    effectiveLod == 0 && frameView.getShell(key.chunkX(), key.chunkZ()) != null;
                final ChunkMeshData upgraded = buildMeshForKey(frameView, key);
                staleKeys.remove(key);
                if (effectiveLod == 0 && !hadShellBeforeMesh) {
                    k1FallbackKeys.add(key);
                } else {
                    k1FallbackKeys.remove(key);
                }
                if (upgraded != null && !upgraded.isEmpty()) {
                    final long revision = nextMeshRevision.incrementAndGet();
                    emittedThisFrame.add(key);
                    if (anyCoarserLodResident) {
                        markCoveredCoarserParents(effectiveLod, key.chunkX(), key.chunkZ());
                    }
                    populatedKeys.add(key);
                    meshRevisions.put(key, revision);
                    cache.putRetaining(key, upgraded, emittedThisFrame, evictionListener);
                    hitEntriesScratch.add(new MeshEntry(
                        key, upgraded,
                        upgraded.originX(), upgraded.originY(), upgraded.originZ(),
                        revision
                    ));
                    continue;
                } else {
                    cache.remove(key);
                    populatedKeys.remove(key);
                    meshRevisions.remove(key);
                    markKnownEmptyLocked(key);
                    continue;
                }
            }
            final ChunkMeshData cached = cache.get(key);
            if (cached != null) {
                totalCacheHits++;
                emittedThisFrame.add(key);
                if (!cached.isEmpty()) {
                    hitEntriesScratch.add(new MeshEntry(
                        key, cached,
                        cached.originX(), cached.originY(), cached.originZ(),
                        revisionFor(key)
                    ));
                }
            }
        }
        upgradeKeysScratch.clear();

        if (asyncExecutor != null) {
            asyncQueue.clear();
            asyncQueuedSet.clear();
        }
        for (int i = 0; i < missKeysScratch.size(); i++) {
            final ChunkMeshKey key = missKeysScratch.get(i);
            final int tx = key.chunkX();
            final int tz = key.chunkZ();
            final boolean hasData = hasDataForCell(frameView, effectiveLod, tx, tz);
            if (buildsThisFrame >= maxBuildsPerFrame) {
                if (hasData) {
                    if (maxChunkRadius > 0) {
                        final int ring = Math.max(
                            Math.abs(tx - focusTx), Math.abs(tz - focusTz)
                        ) * macroChunks;
                        if (ring < minMissingRing) {
                            minMissingRing = ring;
                        }
                    }
                    if (asyncExecutor != null && asyncQueue.size() < MAX_ASYNC_QUEUE_SIZE) {
                        enqueueAsyncKey(key);
                    }
                }
                if (anyCoarserLodResident || anyFinerLodResident) {
                    selectFallbackForMiss(
                        dimension, layerType, effectiveLod, tx, tz, contentEpoch,
                        hasData, anyCoarserLodResident, anyFinerLodResident
                    );
                }
                continue;
            }
            if (!hasData) {
                if (anyCoarserLodResident || anyFinerLodResident) {
                    selectFallbackForMiss(
                        dimension, layerType, effectiveLod, tx, tz, contentEpoch,
                        false, anyCoarserLodResident, anyFinerLodResident
                    );
                }
                continue;
            }
            buildsThisFrame++;
            totalBuilds++;
            final boolean hadShellBeforeMesh =
                effectiveLod == 0 && frameView.getShell(tx, tz) != null;
            final ChunkMeshData built = buildMeshForKey(frameView, key);
            if (built == null || built.isEmpty()) {
                markKnownEmptyLocked(key);
                k1FallbackKeys.remove(key);
                continue;
            }
            if (effectiveLod == 0 && !hadShellBeforeMesh) {
                k1FallbackKeys.add(key);
            } else {
                k1FallbackKeys.remove(key);
            }
            final long revision = nextMeshRevision.incrementAndGet();
            emittedThisFrame.add(key);
            if (anyCoarserLodResident) {
                markCoveredCoarserParents(effectiveLod, tx, tz);
            }
            populatedKeys.add(key);
            meshRevisions.put(key, revision);
            cache.putRetaining(key, built, emittedThisFrame, evictionListener);
            hitEntriesScratch.add(new MeshEntry(
                key, built,
                built.originX(), built.originY(), built.originZ(),
                revision
            ));
        }
        emitAtomicCoarseFallbacksAndHits(
            dimension, layerType, effectiveLod, contentEpoch, sink
        );
        lastNearReadyChunkRadius = maxChunkRadius > 0 ? Math.max(-1, minMissingRing - 1) : -1;
        hitEntriesScratch.clear();
        missKeysScratch.clear();
        selectedCoarseKeysScratch.clear();
        uncoveredFinerMissesScratch.clear();
        cache.trimRetaining(emittedThisFrame, evictionListener);
        if (asyncExecutor != null) {
            scheduleAsyncWorkersLocked();
        }
    }

    private static ChunkMeshData buildMeshForKey(
        final ObliqueColumnSource source,
        final ChunkMeshKey key
    ) {
        final int lod = key.lod();
        if (lod <= 0) {
            return ChunkShellMesher.meshChunk(source, key.chunkX(), key.chunkZ(), 0);
        }
        return ChunkShellMesher.meshCoarseMacro(source, key.chunkX(), key.chunkZ(), lod);
    }

    private boolean hasDataForCell(
        final ObliqueColumnSource frameView,
        final int lod,
        final int tx,
        final int tz
    ) {
        if (lod <= 0) {
            return frameView.chunkYBounds(tx, tz, chunkBoundsScratch);
        }
        if (frameView.predictedSource() != null) {
            return true;
        }
        final int tilesPerRegionShift = 4 - lod;
        if (!frameView.regionYBounds(tx >> tilesPerRegionShift, tz >> tilesPerRegionShift, chunkBoundsScratch)) {
            return false;
        }
        if (lod >= ChunkShellMesher.MAX_LOD) {
            return true;
        }
        final int span = 1 << lod;
        final int baseCx = tx << lod;
        final int baseCz = tz << lod;
        for (int dz = 0; dz < span; dz++) {
            for (int dx = 0; dx < span; dx++) {
                if (frameView.chunkYBounds(baseCx + dx, baseCz + dz, chunkBoundsScratch)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Two-level (region 256x256 -> chunk/macro-tile) 6-plane frustum culling expanding outward in
     * region Chebyshev rings around the focus region so extreme zoom-outs stop as soon as
     * {@link #MAX_VISIBLE_CHUNKS} nearest cells are guaranteed, followed by O(N) counting sort.
     * At LOD 0 cells are 16x16 chunks; at LOD 1..4 cells are 32..256-block macro-tiles (reducing
     * visible mesh/draw counts by 4x..256x).
     */
    private int collectFrustumOrderedCells(
        final int minChunkX,
        final int maxChunkX,
        final int minChunkZ,
        final int maxChunkZ,
        final int focusChunkX,
        final int focusChunkZ,
        final int effectiveLod,
        final double loY,
        final double hiYExclusive
    ) {
        final int minTileX = minChunkX >> effectiveLod;
        final int maxTileX = maxChunkX >> effectiveLod;
        final int minTileZ = minChunkZ >> effectiveLod;
        final int maxTileZ = maxChunkZ >> effectiveLod;
        final int focusTileX = Math.max(minTileX, Math.min(maxTileX, focusChunkX >> effectiveLod));
        final int focusTileZ = Math.max(minTileZ, Math.min(maxTileZ, focusChunkZ >> effectiveLod));

        final int tilesPerRegionShift = 4 - effectiveLod;
        final int tilesPerRegion = 1 << tilesPerRegionShift;
        final double tileSpan = 16 << effectiveLod;

        final int minRx = minTileX >> tilesPerRegionShift;
        final int maxRx = maxTileX >> tilesPerRegionShift;
        final int minRz = minTileZ >> tilesPerRegionShift;
        final int maxRz = maxTileZ >> tilesPerRegionShift;
        final int focusRx = Math.max(minRx, Math.min(maxRx, focusTileX >> tilesPerRegionShift));
        final int focusRz = Math.max(minRz, Math.min(maxRz, focusTileZ >> tilesPerRegionShift));
        final int maxRegionRing = Math.max(
            Math.max(focusRx - minRx, maxRx - focusRx),
            Math.max(focusRz - minRz, maxRz - focusRz)
        );

        int count = 0;
        int maxRadius = 0;
        int saturatedRing = -1;
        for (int rr = 0; rr <= maxRegionRing; rr++) {
            final int rxLo = Math.max(minRx, focusRx - rr);
            final int rxHi = Math.min(maxRx, focusRx + rr);
            final int rzLo = Math.max(minRz, focusRz - rr);
            final int rzHi = Math.min(maxRz, focusRz + rr);
            for (int rz = rzLo; rz <= rzHi; rz++) {
                final boolean zEdge = rz == focusRz - rr || rz == focusRz + rr;
                final double regMinZ = rz * 256.0;
                final double regMaxZ = regMinZ + 256.0;
                final int tz0 = Math.max(minTileZ, rz << tilesPerRegionShift);
                final int tz1 = Math.min(maxTileZ, (rz << tilesPerRegionShift) + tilesPerRegion - 1);
                for (int rx = rxLo; rx <= rxHi; rx++) {
                    if (rr > 0 && !zEdge && rx != focusRx - rr && rx != focusRx + rr) {
                        continue;
                    }
                    final double regMinX = rx * 256.0;
                    final double regMaxX = regMinX + 256.0;
                    if (!frustum.intersectsAabb(
                        regMinX, loY, regMinZ, regMaxX, hiYExclusive, regMaxZ
                    )) {
                        continue;
                    }
                    final int tx0 = Math.max(minTileX, rx << tilesPerRegionShift);
                    final int tx1 = Math.min(maxTileX, (rx << tilesPerRegionShift) + tilesPerRegion - 1);
                    final boolean skipTileTest = tilesPerRegion == 1;
                    for (int tz = tz0; tz <= tz1; tz++) {
                        final double tMinZ = tz * tileSpan;
                        final double tMaxZ = tMinZ + tileSpan;
                        final int dz = Math.abs(tz - focusTileZ);
                        for (int tx = tx0; tx <= tx1; tx++) {
                            if (!skipTileTest) {
                                final double tMinX = tx * tileSpan;
                                if (!frustum.intersectsAabb(
                                    tMinX, loY, tMinZ, tMinX + tileSpan, hiYExclusive, tMaxZ
                                )) {
                                    continue;
                                }
                            }
                            if (count >= candidateChunks.length) {
                                final int nextCap = candidateChunks.length << 1;
                                candidateChunks = Arrays.copyOf(candidateChunks, nextCap);
                                candidateRadii = Arrays.copyOf(candidateRadii, nextCap);
                            }
                            final int dx = tx - focusTileX;
                            // Half-tile quantized Euclidean radius produces smooth radial
                            // center-out loading on widescreen viewports (avoiding Chebyshev
                            // vertical side strips) while preserving O(N) counting sort.
                            final int r = (int) (Math.sqrt((double) dx * dx + (double) dz * dz) * 2.0 + 0.5);
                            if (r > maxRadius) {
                                maxRadius = r;
                            }
                            candidateChunks[count] = packCoords(tx, tz);
                            candidateRadii[count] = r;
                            count++;
                        }
                    }
                }
            }
            if (count >= MAX_VISIBLE_CHUNKS) {
                if (saturatedRing < 0) {
                    saturatedRing = rr;
                } else if (rr >= saturatedRing + Math.max(1, (saturatedRing >> 1) + 1)) {
                    break;
                }
            }
        }
        if (count == 0) {
            return 0;
        }
        if (ringCounts.length <= maxRadius + 1) {
            final int cap = Math.max(maxRadius + 2, ringCounts.length << 1);
            ringCounts = new int[cap];
            ringOffsets = new int[cap];
        } else {
            Arrays.fill(ringCounts, 0, maxRadius + 1, 0);
        }
        for (int i = 0; i < count; i++) {
            ringCounts[candidateRadii[i]]++;
        }

        int total = 0;
        int cutoffRadius = maxRadius;
        int partialInCutoff = Integer.MAX_VALUE;
        for (int r = 0; r <= maxRadius; r++) {
            ringOffsets[r] = total;
            final int rc = ringCounts[r];
            if (total + rc >= MAX_VISIBLE_CHUNKS) {
                cutoffRadius = r;
                partialInCutoff = MAX_VISIBLE_CHUNKS - total;
                total = MAX_VISIBLE_CHUNKS;
                break;
            }
            total += rc;
        }
        if (orderedChunks.length < total) {
            orderedChunks = new long[Math.max(total, orderedChunks.length << 1)];
        }
        int partialTaken = 0;
        for (int i = 0; i < count; i++) {
            final int r = candidateRadii[i];
            if (r > cutoffRadius) {
                continue;
            }
            if (r == cutoffRadius) {
                if (partialTaken >= partialInCutoff) {
                    continue;
                }
                partialTaken++;
            }
            orderedChunks[ringOffsets[r]++] = candidateChunks[i];
        }
        return total;
    }

    // ---- Async background worker coordination ----------------------------------------

    private void enqueueAsyncKey(final ChunkMeshKey key) {
        if (asyncQueue.size() >= MAX_ASYNC_QUEUE_SIZE
            || inFlightKeys.contains(key)) {
            return;
        }
        final Long retryAfter = failedRetryAfterCall.get(key);
        if (retryAfter != null && collectCallSerial < retryAfter) {
            return;
        }
        if (!asyncQueuedSet.add(key)) {
            return;
        }
        asyncQueue.addLast(key);
    }

    private void scheduleAsyncWorkersLocked() {
        if (asyncExecutor == null) {
            return;
        }
        while (activeWorkers < asyncConcurrency && !asyncQueue.isEmpty()) {
            activeWorkers++;
            final long generation = feedGeneration;
            try {
                asyncExecutor.execute(() -> runAsyncWorkerLoop(generation));
            } catch (final RejectedExecutionException ignored) {
                activeWorkers--;
                break;
            }
        }
    }

    private void runAsyncWorkerLoop(final long expectedGeneration) {
        final ChunkMeshKey[] batchKeys = new ChunkMeshKey[WORKER_POLL_BATCH];
        final ChunkMeshData[] batchMeshes = new ChunkMeshData[WORKER_POLL_BATCH];
        final boolean[] batchHadShell = new boolean[WORKER_POLL_BATCH];
        final boolean[] batchFailed = new boolean[WORKER_POLL_BATCH];
        final Throwable[] batchErrors = new Throwable[WORKER_POLL_BATCH];
        try {
            int batchBuilt = 0;
            while (batchBuilt < MAX_WORKER_BATCH) {
                final int maxPoll = Math.min(WORKER_POLL_BATCH, MAX_WORKER_BATCH - batchBuilt);
                int polled = 0;
                synchronized (this) {
                    if (feedGeneration != expectedGeneration) {
                        return;
                    }
                    while (polled < maxPoll) {
                        final ChunkMeshKey nextKey = pollNextAsyncKeyLocked();
                        if (nextKey == null) {
                            break;
                        }
                        inFlightKeys.add(nextKey);
                        cancelledInFlightKeys.remove(nextKey);
                        batchKeys[polled++] = nextKey;
                    }
                }
                if (polled == 0) {
                    return;
                }

                int builtCount = 0;
                try {
                    for (int i = 0; i < polled; i++) {
                        if (feedGeneration != expectedGeneration) {
                            break;
                        }
                        final ChunkMeshKey nextKey = batchKeys[i];
                        ChunkMeshData built = null;
                        boolean hadShell = false;
                        boolean failed = false;
                        Throwable failure = null;
                        try {
                            // Fresh reader per build so long-lived workers never carry stale null
                            // region lookups across disk hydration or cache eviction.
                            final ObliqueColumnSource workerView = view.freshReader();
                            hadShell = nextKey.lod() == 0
                                && workerView.getShell(nextKey.chunkX(), nextKey.chunkZ()) != null;
                            built = buildMeshForKey(workerView, nextKey);
                        } catch (final Throwable t) {
                            if (t instanceof VirtualMachineError vmError) {
                                throw vmError;
                            }
                            failed = true;
                            failure = t;
                        }
                        batchMeshes[i] = built;
                        batchHadShell[i] = hadShell;
                        batchFailed[i] = failed;
                        batchErrors[i] = failure;
                        builtCount++;
                    }
                } finally {
                    ChunkMeshKey logKey = null;
                    Throwable logError = null;
                    synchronized (this) {
                        for (int i = 0; i < polled; i++) {
                            final ChunkMeshKey k = batchKeys[i];
                            inFlightKeys.remove(k);
                            final boolean cancelled = cancelledInFlightKeys.remove(k);
                            if (i < builtCount) {
                                if (batchFailed[i] && logError == null) {
                                    final long nowNanos = System.nanoTime();
                                    if (asyncFailureCount < 5L
                                        || nowNanos - lastFailureLogNanos >= 5_000_000_000L) {
                                        lastFailureLogNanos = nowNanos;
                                        logKey = k;
                                        logError = batchErrors[i];
                                    }
                                }
                                if (!cancelled && feedGeneration == expectedGeneration) {
                                    completedAsyncBuilds.offer(new CompletedBuild(
                                        k, batchMeshes[i], batchHadShell[i],
                                        expectedGeneration, batchFailed[i]
                                    ));
                                }
                            }
                            batchKeys[i] = null;
                            batchMeshes[i] = null;
                            batchErrors[i] = null;
                        }
                    }
                    if (logError != null && logKey != null) {
                        LOGGER.warn(
                            "ConfluxMap async oblique mesh build failed for chunk ({}, {}) lod {}",
                            logKey.chunkX(), logKey.chunkZ(), logKey.lod(), logError
                        );
                    }
                }
                batchBuilt += builtCount;
                if (builtCount < polled) {
                    return;
                }
            }
        } finally {
            synchronized (this) {
                activeWorkers = Math.max(0, activeWorkers - 1);
                if (!asyncQueue.isEmpty()) {
                    scheduleAsyncWorkersLocked();
                }
            }
        }
    }

    private ChunkMeshKey pollNextAsyncKeyLocked() {
        while (!asyncQueue.isEmpty()) {
            final ChunkMeshKey candidate = asyncQueue.pollFirst();
            asyncQueuedSet.remove(candidate);
            if (inFlightKeys.contains(candidate) || knownEmpty.get(candidate) != null) {
                continue;
            }
            return candidate;
        }
        return null;
    }

    private static boolean matchesSessionTarget(
        final ChunkMeshKey key,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final long contentEpoch
    ) {
        return key.contentEpoch() == contentEpoch
            && key.layerType() == layerType
            && key.dimension().equals(dimension);
    }

    private void drainCompletedAsyncBuilds(final boolean trimAfter) {
        boolean insertedAny = false;
        CompletedBuild done;
        while ((done = completedAsyncBuilds.poll()) != null) {
            if (done.generation() != feedGeneration) {
                continue;
            }
            final ChunkMeshKey key = done.key();
            if (done.failed()) {
                asyncFailureCount++;
                final int count = failureCounts.getOrDefault(key, 0) + 1;
                failureCounts.put(key, count);
                final long backoffCalls = Math.min(300L, 1L << Math.min(8, count));
                failedRetryAfterCall.put(key, collectCallSerial + backoffCalls);
                // Do NOT evict any existing cached mesh and do NOT poison knownEmpty on transient
                // worker failures; future visibility passes can retry after exponential backoff.
                continue;
            }
            failureCounts.remove(key);
            failedRetryAfterCall.remove(key);
            totalBuilds++;
            final ChunkMeshData built = done.mesh();
            staleKeys.remove(key);
            if (built == null || built.isEmpty()) {
                cache.remove(key);
                populatedKeys.remove(key);
                meshRevisions.remove(key);
                markKnownEmptyLocked(key);
                k1FallbackKeys.remove(key);
                continue;
            }
            unmarkKnownEmptyLocked(key);
            if (key.lod() == 0 && !done.hadShellBeforeMesh()) {
                k1FallbackKeys.add(key);
            } else {
                k1FallbackKeys.remove(key);
            }
            final long revision = nextMeshRevision.incrementAndGet();
            populatedKeys.add(key);
            meshRevisions.put(key, revision);
            // Defer LRU eviction so freshly completed tiles never evict each other mid-batch
            // when the visible working set approaches or temporarily exceeds cache.maxBytes().
            cache.putWithoutEviction(key, built, evictionListener);
            if (trimAfter) {
                emittedThisFrame.add(key);
            }
            insertedAny = true;
        }
        if (trimAfter && insertedAny) {
            cache.trimRetaining(emittedThisFrame, evictionListener);
        }
    }

    private void markCoveredCoarserParents(final int targetLod, final int tx, final int tz) {
        for (int coarser = targetLod + 1; coarser <= ChunkShellMesher.MAX_LOD; coarser++) {
            if (lodResidentCountsScratch[coarser] <= 0) {
                continue;
            }
            final int shift = coarser - targetLod;
            coveredCoarseFallbacks.add(packLodCoords(coarser, tx >> shift, tz >> shift));
        }
    }

    private static long packLodCoords(final int lod, final int tx, final int tz) {
        return (((long) (lod & 0x7)) << 60)
            | (((long) (tx & 0x3FFFFFFF)) << 30)
            | (tz & 0x3FFFFFFFL);
    }

    /**
     * Records the finest resident coarser ancestor covering a missing cell so coarse-to-fine LOD
     * transitions hold the entire coarse macro-tile atomically until every buildable visible child
     * finishes (eliminating both Z-fighting and outer-tile pop-out when zooming in from LOD 3/4).
     */
    private void selectFallbackForMiss(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int targetLod,
        final int tileX,
        final int tileZ,
        final long contentEpoch,
        final boolean hasData,
        final boolean anyCoarserLodResident,
        final boolean anyFinerLodResident
    ) {
        if (anyCoarserLodResident) {
            for (int coarser = targetLod + 1; coarser <= ChunkShellMesher.MAX_LOD; coarser++) {
                if (lodResidentCountsScratch[coarser] <= 0) {
                    continue;
                }
                final int delta = coarser - targetLod;
                final int ptx = tileX >> delta;
                final int ptz = tileZ >> delta;
                final long parentTag = packLodCoords(coarser, ptx, ptz);
                if (!hasData && coveredCoarseFallbacks.contains(parentTag)) {
                    // Unexplored void sibling next to resident fine children must not hold back
                    // the fine children forever because this miss will never be built.
                    continue;
                }
                if (selectedCoarseFallbacks.contains(parentTag)) {
                    return;
                }
                final ChunkMeshKey parentKey = new ChunkMeshKey(
                    dimension, layerType, coarser, ptx, ptz, contentEpoch
                );
                if (cache.get(parentKey) != null) {
                    emittedThisFrame.add(parentKey);
                    selectedCoarseFallbacks.add(parentTag);
                    selectedCoarseKeysScratch.add(parentKey);
                    return;
                }
            }
        }
        if (anyFinerLodResident) {
            uncoveredFinerMissesScratch.add(new ChunkMeshKey(
                dimension, layerType, targetLod, tileX, tileZ, contentEpoch
            ));
        }
    }

    private boolean isCoveredByCoarseSet(
        final LongSet coarseSet,
        final int lod,
        final int tileX,
        final int tileZ
    ) {
        for (int coarser = lod + 1; coarser <= ChunkShellMesher.MAX_LOD; coarser++) {
            final int delta = coarser - lod;
            if (coarseSet.contains(packLodCoords(coarser, tileX >> delta, tileZ >> delta))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Emits pairwise-disjoint coarse fallbacks (subsuming nested finer fallbacks), then emits all
     * target-LOD hits not temporarily covered by a held coarse parent (while keeping those hits
     * pinned in {@link #emittedThisFrame}), and finally emits finer-LOD fallbacks for any
     * remaining uncovered misses (when zooming out).
     */
    private void emitAtomicCoarseFallbacksAndHits(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int targetLod,
        final long contentEpoch,
        final Consumer<MeshEntry> sink
    ) {
        for (int lod = ChunkShellMesher.MAX_LOD; lod > targetLod; lod--) {
            for (int i = 0; i < selectedCoarseKeysScratch.size(); i++) {
                final ChunkMeshKey parentKey = selectedCoarseKeysScratch.get(i);
                if (parentKey.lod() != lod) {
                    continue;
                }
                final int ptx = parentKey.chunkX();
                final int ptz = parentKey.chunkZ();
                if (isCoveredByCoarseSet(emittedCoarseFallbacks, lod, ptx, ptz)) {
                    continue;
                }
                final ChunkMeshData fallback = cache.get(parentKey);
                if (fallback == null) {
                    continue;
                }
                if (!fallback.isEmpty()) {
                    sink.accept(new MeshEntry(
                        parentKey, fallback,
                        fallback.originX(), fallback.originY(), fallback.originZ(),
                        revisionFor(parentKey)
                    ));
                }
                emittedCoarseFallbacks.add(packLodCoords(lod, ptx, ptz));
            }
        }
        final boolean hasEmittedCoarse = !emittedCoarseFallbacks.isEmpty();
        for (int i = 0; i < hitEntriesScratch.size(); i++) {
            final MeshEntry entry = hitEntriesScratch.get(i);
            if (hasEmittedCoarse
                && isCoveredByCoarseSet(
                    emittedCoarseFallbacks, targetLod, entry.key().chunkX(), entry.key().chunkZ()
                )) {
                // Keep fine child pinned in emittedThisFrame until its remaining visible siblings
                // finish, then swap the entire macro-tile atomically without Z-fighting.
                continue;
            }
            sink.accept(entry);
        }
        for (int i = 0; i < uncoveredFinerMissesScratch.size(); i++) {
            final ChunkMeshKey missKey = uncoveredFinerMissesScratch.get(i);
            final int tx = missKey.chunkX();
            final int tz = missKey.chunkZ();
            if (hasEmittedCoarse
                && isCoveredByCoarseSet(emittedCoarseFallbacks, targetLod, tx, tz)) {
                continue;
            }
            for (int delta = 1; delta <= 2; delta++) {
                final int finer = targetLod - delta;
                if (finer < ChunkShellMesher.MIN_LOD || lodResidentCountsScratch[finer] <= 0) {
                    continue;
                }
                final int span = 1 << delta;
                final int baseX = tx << delta;
                final int baseZ = tz << delta;
                boolean emittedAny = false;
                for (int dz = 0; dz < span; dz++) {
                    for (int dx = 0; dx < span; dx++) {
                        if (tryEmitCachedLod(
                            dimension, layerType, finer, baseX + dx, baseZ + dz, contentEpoch, sink
                        )) {
                            emittedAny = true;
                        }
                    }
                }
                if (emittedAny) {
                    break;
                }
            }
        }
    }

    private boolean tryEmitCachedLod(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int lod,
        final int tileX,
        final int tileZ,
        final long contentEpoch,
        final Consumer<MeshEntry> sink
    ) {
        final ChunkMeshKey fallbackKey = new ChunkMeshKey(
            dimension, layerType, lod, tileX, tileZ, contentEpoch
        );
        if (emittedThisFrame.contains(fallbackKey)) {
            return false;
        }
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

    private static long packCoords(final int x, final int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }

    private static int unpackX(final long packed) {
        return (int) (packed >> 32);
    }

    private static int unpackZ(final long packed) {
        return (int) packed;
    }

    @Override
    public synchronized void invalidateChunks(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final List<ChunkDelta> chunks,
        final boolean detailOnly
    ) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(layerType, "layerType");
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        drainCompletedAsyncBuilds(true);
        final LongSet dirtyChunkCoords = new LongSet();
        final LongSet dirtyCoarseTiles = detailOnly ? null : new LongSet();
        final LongSet dirtyRegions = new LongSet();
        for (int i = 0; i < chunks.size(); i++) {
            final ChunkDelta c = chunks.get(i);
            if (!detailOnly) {
                final int rx = Math.floorDiv(c.chunkX(), 16);
                final int rz = Math.floorDiv(c.chunkZ(), 16);
                if (dirtyRegions.add(packCoords(rx, rz))) {
                    recordInvalidatedRegionLocked(rx, rz);
                }
            }
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    final int ncx = c.chunkX() + dx;
                    final int ncz = c.chunkZ() + dz;
                    final long coord = packCoords(ncx, ncz);
                    if (dirtyChunkCoords.add(coord)) {
                        pruneKnownEmptyChunkLocked(coord, dimension, layerType, true);
                    }
                    if (dirtyCoarseTiles != null) {
                        for (int l = 1; l <= ChunkShellMesher.MAX_LOD; l++) {
                            final int tx = ncx >> l;
                            final int tz = ncz >> l;
                            if (dirtyCoarseTiles.add(packLodCoords(l, tx, tz))) {
                                pruneKnownEmptyTileLocked(packCoords(tx, tz), dimension, layerType, l);
                            }
                        }
                    }
                }
            }
        }
        final Predicate<ChunkMeshKey> predicate = key -> {
            if (!key.dimension().equals(dimension) || key.layerType() != layerType) {
                return false;
            }
            final int klod = key.lod();
            if (klod == 0) {
                return dirtyChunkCoords.contains(packCoords(key.chunkX(), key.chunkZ()));
            }
            if (detailOnly || dirtyCoarseTiles == null) {
                return false;
            }
            return dirtyCoarseTiles.contains(packLodCoords(klod, key.chunkX(), key.chunkZ()));
        };
        invalidateMatchingLocked(predicate, asyncExecutor != null && maxBuildsPerFrame == 0, false);
    }

    private void pruneKnownEmptyTileLocked(
        final long tileCoord,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int targetLod
    ) {
        final List<ChunkMeshKey> bucket = knownEmptyByChunk.get(tileCoord);
        if (bucket == null) {
            return;
        }
        for (int i = bucket.size() - 1; i >= 0; i--) {
            final ChunkMeshKey key = bucket.get(i);
            if (key.dimension().equals(dimension)
                && key.layerType() == layerType
                && key.lod() == targetLod) {
                knownEmpty.remove(key);
                bucket.remove(i);
            }
        }
        if (bucket.isEmpty()) {
            knownEmptyByChunk.remove(tileCoord);
        }
    }

    private void pruneKnownEmptyChunkLocked(
        final long chunkCoord,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final boolean detailOnly
    ) {
        final List<ChunkMeshKey> bucket = knownEmptyByChunk.get(chunkCoord);
        if (bucket == null) {
            return;
        }
        for (int i = bucket.size() - 1; i >= 0; i--) {
            final ChunkMeshKey key = bucket.get(i);
            if (key.dimension().equals(dimension)
                && key.layerType() == layerType
                && (!detailOnly || key.lod() == 0)) {
                knownEmpty.remove(key);
                bucket.remove(i);
            }
        }
        if (bucket.isEmpty()) {
            knownEmptyByChunk.remove(chunkCoord);
        }
    }

    @Override
    public synchronized void invalidateRegionWithBorder(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ,
        final boolean detailOnly
    ) {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(layerType, "layerType");
        drainCompletedAsyncBuilds(true);
        if (!detailOnly) {
            recordInvalidatedRegionLocked(regionX, regionZ);
        }
        final int minCx = regionX * 16 - 1;
        final int maxCx = regionX * 16 + 16;
        final int minCz = regionZ * 16 - 1;
        final int maxCz = regionZ * 16 + 16;
        final Predicate<ChunkMeshKey> predicate = key -> {
            if (!key.dimension().equals(dimension)
                || key.layerType() != layerType
                || (detailOnly && key.lod() != 0)) {
                return false;
            }
            final int shift = Math.max(0, Math.min(ChunkShellMesher.MAX_LOD, key.lod()));
            final int keyMinCx = key.chunkX() << shift;
            final int keyMaxCx = keyMinCx + (1 << shift) - 1;
            final int keyMinCz = key.chunkZ() << shift;
            final int keyMaxCz = keyMinCz + (1 << shift) - 1;
            return keyMinCx <= maxCx && keyMaxCx >= minCx
                && keyMinCz <= maxCz && keyMaxCz >= minCz;
        };
        invalidateMatchingLocked(predicate, asyncExecutor != null && maxBuildsPerFrame == 0, true);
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
        drainCompletedAsyncBuilds(true);
        recordInvalidatedRegionLocked(regionX, regionZ);
        invalidateMatchingLocked(
            k -> matchesRegion(k, dimension, layerType, regionX, regionZ), false, true
        );
    }

    private void invalidateMatchingLocked(
        final Predicate<ChunkMeshKey> predicate,
        final boolean keepResidentStale,
        final boolean scanKnownEmpty
    ) {
        terrainYBoundsCached = false;
        if (keepResidentStale) {
            for (final ChunkMeshKey key : populatedKeys) {
                if (predicate.test(key)) {
                    staleKeys.add(key);
                }
            }
            for (final ChunkMeshKey key : meshRevisions.keySet()) {
                if (predicate.test(key)) {
                    staleKeys.add(key);
                }
            }
        } else {
            removeMatching(populatedKeys, predicate);
            removeRevisions(predicate);
            k1FallbackKeys.removeIf(predicate);
            staleKeys.removeIf(predicate);
        }
        if (scanKnownEmpty && !knownEmpty.isEmpty()) {
            final Iterator<ChunkMeshKey> it = knownEmpty.keySet().iterator();
            while (it.hasNext()) {
                final ChunkMeshKey key = it.next();
                if (predicate.test(key)) {
                    it.remove();
                    unindexKnownEmptyLocked(key);
                }
            }
        }
        if (!failureCounts.isEmpty()) {
            failureCounts.keySet().removeIf(predicate);
            failedRetryAfterCall.keySet().removeIf(predicate);
        }
        for (final ChunkMeshKey inFlight : inFlightKeys) {
            if (predicate.test(inFlight)) {
                cancelledInFlightKeys.add(inFlight);
            }
        }
        if (!asyncQueue.isEmpty()) {
            final Iterator<ChunkMeshKey> it = asyncQueue.iterator();
            while (it.hasNext()) {
                final ChunkMeshKey queued = it.next();
                if (predicate.test(queued)) {
                    it.remove();
                    asyncQueuedSet.remove(queued);
                }
            }
        }
    }

    @Override
    public synchronized void clear() {
        feedGeneration++;
        lastTargetLod = -1;
        lastTargetDimension = null;
        lastTargetLayer = null;
        lastTargetEpoch = 0L;
        regionInvalidationSerial += REGION_INVALIDATION_RING_SIZE + 1L;
        terrainYBoundsCached = false;
        completedAsyncBuilds.clear();
        asyncQueue.clear();
        asyncQueuedSet.clear();
        cancelledInFlightKeys.addAll(inFlightKeys);
        populatedKeys.clear();
        meshRevisions.clear();
        knownEmpty.clear();
        knownEmptyByChunk.clear();
        failureCounts.clear();
        failedRetryAfterCall.clear();
        k1FallbackKeys.clear();
        staleKeys.clear();
        emittedThisFrame.clear();
        cache.clear();
        buildsThisFrame = 0;
        totalBuilds = 0L;
        totalCacheHits = 0L;
    }

    private void removeRevisions(final Predicate<ChunkMeshKey> predicate) {
        final Iterator<Map.Entry<ChunkMeshKey, Long>> it = meshRevisions.entrySet().iterator();
        while (it.hasNext()) {
            final ChunkMeshKey key = it.next().getKey();
            if (predicate.test(key)) {
                it.remove();
                cache.remove(key);
            }
        }
    }

    private void removeMatching(
        final Set<ChunkMeshKey> keys,
        final Predicate<ChunkMeshKey> predicate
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
        if (!key.dimension().equals(dimension) || key.layerType() != layerType) {
            return false;
        }
        final int shift = Math.max(0, Math.min(ChunkShellMesher.MAX_LOD, key.lod()));
        return ((key.chunkX() << shift) >> 4) == regionX
            && ((key.chunkZ() << shift) >> 4) == regionZ;
    }

    /** 6-plane clip-space frustum extracted from a column-major OpenGL view-projection matrix. */
    private static final class FrustumPlanes {
        private final double[] nx = new double[6];
        private final double[] ny = new double[6];
        private final double[] nz = new double[6];
        private final double[] nd = new double[6];

        void setFromViewProj(final float[] m) {
            // Left: row3 + row0
            setPlane(0, m[3] + m[0], m[7] + m[4], m[11] + m[8], m[15] + m[12]);
            // Right: row3 - row0
            setPlane(1, m[3] - m[0], m[7] - m[4], m[11] - m[8], m[15] - m[12]);
            // Bottom: row3 + row1
            setPlane(2, m[3] + m[1], m[7] + m[5], m[11] + m[9], m[15] + m[13]);
            // Top: row3 - row1
            setPlane(3, m[3] - m[1], m[7] - m[5], m[11] - m[9], m[15] - m[13]);
            // Near: row3 + row2
            setPlane(4, m[3] + m[2], m[7] + m[6], m[11] + m[10], m[15] + m[14]);
            // Far: row3 - row2
            setPlane(5, m[3] - m[2], m[7] - m[6], m[11] - m[10], m[15] - m[14]);
        }

        private void setPlane(
            final int i, final double a, final double b, final double c, final double d
        ) {
            final double len = Math.sqrt(a * a + b * b + c * c);
            if (len > 1e-12) {
                final double inv = 1.0 / len;
                nx[i] = a * inv;
                ny[i] = b * inv;
                nz[i] = c * inv;
                nd[i] = d * inv;
            } else {
                nx[i] = 0.0;
                ny[i] = 0.0;
                nz[i] = 0.0;
                nd[i] = 1.0;
            }
        }

        boolean intersectsAabb(
            final double x0, final double y0, final double z0,
            final double x1, final double y1, final double z1
        ) {
            for (int i = 0; i < 6; i++) {
                final double px = nx[i] >= 0.0 ? x1 : x0;
                final double py = ny[i] >= 0.0 ? y1 : y0;
                final double pz = nz[i] >= 0.0 ? z1 : z0;
                if (nx[i] * px + ny[i] * py + nz[i] * pz + nd[i] < -0.5) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Small primitive open-addressing long set dedicated to per-frame/invalidation deduplication. */
    private static final class LongSet {
        private long[] values = new long[64];
        private boolean[] used = new boolean[64];
        private int size;
        private int threshold = 48;

        boolean isEmpty() {
            return size == 0;
        }

        void clear() {
            if (size > 0) {
                Arrays.fill(used, false);
                size = 0;
            }
        }

        boolean contains(final long value) {
            if (size == 0) {
                return false;
            }
            final int mask = values.length - 1;
            int slot = mix(value) & mask;
            while (used[slot]) {
                if (values[slot] == value) {
                    return true;
                }
                slot = (slot + 1) & mask;
            }
            return false;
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
