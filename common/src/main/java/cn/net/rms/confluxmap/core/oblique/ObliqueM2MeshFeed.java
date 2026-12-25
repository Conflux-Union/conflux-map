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
    /** Default maximum number of chunk meshes built synchronously per {@link #collectVisible} call. */
    public static final int DEFAULT_MAX_BUILDS_PER_FRAME = 8;
    /** Default cap on the bounded LRU set remembering chunks that meshed to nothing. */
    public static final int DEFAULT_EMPTY_KEY_CACHE_SIZE = 16_384;
    /** Maximum number of frustum-visible chunk cells collected per {@link #collectVisible} call. */
    public static final int MAX_VISIBLE_CHUNKS = 16_384;
    /** Default concurrent background worker tasks when an async executor is supplied. */
    public static final int DEFAULT_ASYNC_CONCURRENCY = 4;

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
    private final LongSet visitedRegions = new LongSet();
    private final FrustumPlanes frustum = new FrustumPlanes();
    private long[] candidateChunks = new long[1024];
    private int[] candidateRadii = new int[1024];
    private int[] ringCounts = new int[128];
    private int[] ringOffsets = new int[128];
    private long[] orderedChunks = new long[1024];
    private final List<MeshEntry> hitEntriesScratch = new ArrayList<>(512);
    private final List<ChunkMeshKey> missKeysScratch = new ArrayList<>(256);
    private final List<ChunkMeshKey> upgradeKeysScratch = new ArrayList<>(64);

    /** Async background mesh build coordination (guarded by {@code this} except lock-free completion queue). */
    private final ArrayDeque<ChunkMeshKey> asyncQueue = new ArrayDeque<>();
    private final Set<ChunkMeshKey> asyncQueuedSet = new HashSet<>();
    private final Set<ChunkMeshKey> inFlightKeys = new HashSet<>();
    private final Set<ChunkMeshKey> cancelledInFlightKeys = new HashSet<>();
    private final ConcurrentLinkedQueue<CompletedBuild> completedAsyncBuilds =
        new ConcurrentLinkedQueue<>();
    private int activeWorkers;
    private long feedGeneration;

    private record CompletedBuild(
        ChunkMeshKey key,
        ChunkMeshData mesh,
        boolean hadShellBeforeMesh,
        long generation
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
                return size() > ObliqueM2MeshFeed.this.emptyKeyCacheSize;
            }
        };
    }

    public ObliqueColumnSource view() {
        return view;
    }

    @Override
    public int terrainMinY(final int defaultMinY) {
        return Math.min(defaultMinY, view.freshReader().globalMinY());
    }

    @Override
    public int terrainMaxY(final int defaultMaxY) {
        return Math.max(defaultMaxY, view.freshReader().globalMaxY());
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
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(layerType, "layerType");
        Objects.requireNonNull(projection, "projection");
        Objects.requireNonNull(sink, "sink");
        final int effectiveLod = Math.max(
            ChunkShellMesher.MIN_LOD, Math.min(ChunkShellMesher.MAX_LOD, lod)
        );

        buildsThisFrame = 0;
        visitedRegions.clear();
        hitEntriesScratch.clear();
        missKeysScratch.clear();
        upgradeKeysScratch.clear();

        // Integrate completed background builds before enumerating this frame's cache hits,
        // retaining last frame's emitted set so freshly finished builds don't evict visible peers.
        drainCompletedAsyncBuilds();
        emittedThisFrame.clear();

        final ObliqueColumnSource frameView = view.freshReader();
        final int loY = Math.min(minY, maxY);
        final int hiY = Math.max(minY, maxY);
        final FreeOrbitProjection.VisibleBounds bounds = projection.visibleWorldBounds(loY, hiY);
        final int minChunkX = Math.floorDiv(bounds.minBlockX(), 16);
        final int maxChunkX = Math.floorDiv(bounds.maxBlockX(), 16);
        final int minChunkZ = Math.floorDiv(bounds.minBlockZ(), 16);
        final int maxChunkZ = Math.floorDiv(bounds.maxBlockZ(), 16);
        if (minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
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

        final int visibleCount = collectFrustumOrderedChunks(
            minChunkX, maxChunkX, minChunkZ, maxChunkZ,
            focusChunkX, focusChunkZ, loY, hiY + 1
        );
        if (visibleCount <= 0) {
            return;
        }

        final boolean detailLod = effectiveLod <= 1;

        // Phase 1: visit all visible chunks, fire deduplicated region hydration hooks, and
        // immediately pin every cache hit in emittedThisFrame so Phase 2 builds can NEVER evict
        // an already-visible chunk from the outer rings.
        for (int idx = 0; idx < visibleCount; idx++) {
            final long packed = orderedChunks[idx];
            final int cx = unpackX(packed);
            final int cz = unpackZ(packed);
            final int regionX = Math.floorDiv(cx, 16);
            final int regionZ = Math.floorDiv(cz, 16);
            if (visitedRegions.add(packCoords(regionX, regionZ))) {
                if (detailLod) {
                    frameView.onRegionVisitedForDetail(regionX, regionZ);
                } else {
                    frameView.onRegionVisitedForCoarse(regionX, regionZ);
                }
            }

            final ChunkMeshKey key = new ChunkMeshKey(
                dimension, layerType, effectiveLod, cx, cz, contentEpoch
            );
            final ChunkMeshData cached = cache.get(key);
            if (cached != null) {
                emittedThisFrame.add(key);
                final boolean needsShellUpgrade = effectiveLod == 0
                    && k1FallbackKeys.contains(key)
                    && frameView.getShell(cx, cz) != null;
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
            if (!knownEmpty.containsKey(key)) {
                missKeysScratch.add(key);
            }
        }

        for (int i = 0; i < hitEntriesScratch.size(); i++) {
            sink.accept(hitEntriesScratch.get(i));
        }
        hitEntriesScratch.clear();

        // Phase 2: process shell upgrades and cache misses in center-out order.
        if (asyncExecutor != null && maxBuildsPerFrame == 0) {
            asyncQueue.clear();
            asyncQueuedSet.clear();
            for (int i = 0; i < upgradeKeysScratch.size(); i++) {
                enqueueAsyncKey(upgradeKeysScratch.get(i));
            }
            for (int i = 0; i < missKeysScratch.size(); i++) {
                final ChunkMeshKey missKey = missKeysScratch.get(i);
                emitCachedFallbackLod(
                    dimension, layerType, effectiveLod,
                    missKey.chunkX(), missKey.chunkZ(), contentEpoch, sink
                );
                if (frameView.chunkYBounds(missKey.chunkX(), missKey.chunkZ(), chunkBoundsScratch)) {
                    enqueueAsyncKey(missKey);
                }
            }
            upgradeKeysScratch.clear();
            missKeysScratch.clear();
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
                final ChunkMeshData upgraded = ChunkShellMesher.meshChunk(
                    frameView, key.chunkX(), key.chunkZ(), effectiveLod
                );
                staleKeys.remove(key);
                if (effectiveLod == 0 && !hadShellBeforeMesh) {
                    k1FallbackKeys.add(key);
                } else {
                    k1FallbackKeys.remove(key);
                }
                if (upgraded != null && !upgraded.isEmpty()) {
                    final long revision = nextMeshRevision.incrementAndGet();
                    emittedThisFrame.add(key);
                    cache.putRetaining(key, upgraded, emittedThisFrame, evictionListener);
                    populatedKeys.add(key);
                    meshRevisions.put(key, revision);
                    sink.accept(new MeshEntry(
                        key, upgraded,
                        upgraded.originX(), upgraded.originY(), upgraded.originZ(),
                        revision
                    ));
                    continue;
                } else {
                    cache.remove(key);
                    populatedKeys.remove(key);
                    meshRevisions.remove(key);
                    knownEmpty.put(key, Boolean.TRUE);
                    continue;
                }
            }
            final ChunkMeshData cached = cache.get(key);
            if (cached != null) {
                totalCacheHits++;
                emittedThisFrame.add(key);
                if (!cached.isEmpty()) {
                    sink.accept(new MeshEntry(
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
            final int cx = key.chunkX();
            final int cz = key.chunkZ();
            if (buildsThisFrame >= maxBuildsPerFrame) {
                emitCachedFallbackLod(
                    dimension, layerType, effectiveLod, cx, cz, contentEpoch, sink
                );
                if (asyncExecutor != null
                    && frameView.chunkYBounds(cx, cz, chunkBoundsScratch)) {
                    enqueueAsyncKey(key);
                }
                continue;
            }
            if (!frameView.chunkYBounds(cx, cz, chunkBoundsScratch)) {
                continue;
            }
            buildsThisFrame++;
            totalBuilds++;
            final boolean hadShellBeforeMesh =
                effectiveLod == 0 && frameView.getShell(cx, cz) != null;
            final ChunkMeshData built = ChunkShellMesher.meshChunk(
                frameView, cx, cz, effectiveLod
            );
            if (built == null || built.isEmpty()) {
                knownEmpty.put(key, Boolean.TRUE);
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
            cache.putRetaining(key, built, emittedThisFrame, evictionListener);
            populatedKeys.add(key);
            meshRevisions.put(key, revision);
            sink.accept(new MeshEntry(
                key, built,
                built.originX(), built.originY(), built.originZ(),
                revision
            ));
        }
        missKeysScratch.clear();
        if (asyncExecutor != null) {
            scheduleAsyncWorkersLocked();
        }
    }

    /**
     * Two-level (region 256x256 -> chunk 16x16) 6-plane frustum culling followed by O(N) counting
     * sort by Chebyshev distance from {@code (focusChunkX, focusChunkZ)}, capped to
     * {@link #MAX_VISIBLE_CHUNKS}.
     */
    private int collectFrustumOrderedChunks(
        final int minChunkX,
        final int maxChunkX,
        final int minChunkZ,
        final int maxChunkZ,
        final int focusChunkX,
        final int focusChunkZ,
        final double loY,
        final double hiYExclusive
    ) {
        final int minRx = Math.floorDiv(minChunkX, 16);
        final int maxRx = Math.floorDiv(maxChunkX, 16);
        final int minRz = Math.floorDiv(minChunkZ, 16);
        final int maxRz = Math.floorDiv(maxChunkZ, 16);

        int count = 0;
        int maxRadius = 0;
        for (int rz = minRz; rz <= maxRz; rz++) {
            final double regMinZ = rz * 256.0;
            final double regMaxZ = regMinZ + 256.0;
            final int cz0 = Math.max(minChunkZ, rz * 16);
            final int cz1 = Math.min(maxChunkZ, rz * 16 + 15);
            for (int rx = minRx; rx <= maxRx; rx++) {
                final double regMinX = rx * 256.0;
                final double regMaxX = regMinX + 256.0;
                if (!frustum.intersectsAabb(
                    regMinX, loY, regMinZ, regMaxX, hiYExclusive, regMaxZ
                )) {
                    continue;
                }
                final int cx0 = Math.max(minChunkX, rx * 16);
                final int cx1 = Math.min(maxChunkX, rx * 16 + 15);
                for (int cz = cz0; cz <= cz1; cz++) {
                    final double cMinZ = cz * 16.0;
                    final double cMaxZ = cMinZ + 16.0;
                    final int dz = Math.abs(cz - focusChunkZ);
                    for (int cx = cx0; cx <= cx1; cx++) {
                        final double cMinX = cx * 16.0;
                        if (!frustum.intersectsAabb(
                            cMinX, loY, cMinZ, cMinX + 16.0, hiYExclusive, cMaxZ
                        )) {
                            continue;
                        }
                        if (count >= candidateChunks.length) {
                            final int nextCap = candidateChunks.length << 1;
                            candidateChunks = Arrays.copyOf(candidateChunks, nextCap);
                            candidateRadii = Arrays.copyOf(candidateRadii, nextCap);
                        }
                        final int r = Math.max(Math.abs(cx - focusChunkX), dz);
                        if (r > maxRadius) {
                            maxRadius = r;
                        }
                        candidateChunks[count] = packCoords(cx, cz);
                        candidateRadii[count] = r;
                        count++;
                    }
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
        if (inFlightKeys.contains(key) || !asyncQueuedSet.add(key)) {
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
        try {
            while (true) {
                final ChunkMeshKey nextKey;
                synchronized (this) {
                    if (feedGeneration != expectedGeneration) {
                        return;
                    }
                    nextKey = pollNextAsyncKeyLocked();
                    if (nextKey == null) {
                        return;
                    }
                    inFlightKeys.add(nextKey);
                    cancelledInFlightKeys.remove(nextKey);
                }

                ChunkMeshData built = null;
                boolean hadShell = false;
                try {
                    final ObliqueColumnSource workerView = view.freshReader();
                    hadShell = nextKey.lod() == 0
                        && workerView.getShell(nextKey.chunkX(), nextKey.chunkZ()) != null;
                    built = ChunkShellMesher.meshChunk(
                        workerView, nextKey.chunkX(), nextKey.chunkZ(), nextKey.lod()
                    );
                } catch (final Throwable t) {
                    if (t instanceof VirtualMachineError vmError) {
                        throw vmError;
                    }
                }

                synchronized (this) {
                    inFlightKeys.remove(nextKey);
                    final boolean cancelled = cancelledInFlightKeys.remove(nextKey);
                    if (!cancelled && feedGeneration == expectedGeneration) {
                        completedAsyncBuilds.offer(
                            new CompletedBuild(nextKey, built, hadShell, expectedGeneration)
                        );
                    }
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
            if (inFlightKeys.contains(candidate) || knownEmpty.containsKey(candidate)) {
                continue;
            }
            return candidate;
        }
        return null;
    }

    private void drainCompletedAsyncBuilds() {
        CompletedBuild done;
        while ((done = completedAsyncBuilds.poll()) != null) {
            if (done.generation() != feedGeneration) {
                continue;
            }
            totalBuilds++;
            final ChunkMeshKey key = done.key();
            final ChunkMeshData built = done.mesh();
            staleKeys.remove(key);
            if (built == null || built.isEmpty()) {
                cache.remove(key);
                populatedKeys.remove(key);
                meshRevisions.remove(key);
                knownEmpty.put(key, Boolean.TRUE);
                k1FallbackKeys.remove(key);
                continue;
            }
            knownEmpty.remove(key);
            if (key.lod() == 0 && !done.hadShellBeforeMesh()) {
                k1FallbackKeys.add(key);
            } else {
                k1FallbackKeys.remove(key);
            }
            final long revision = nextMeshRevision.incrementAndGet();
            cache.putRetaining(key, built, emittedThisFrame, evictionListener);
            populatedKeys.add(key);
            meshRevisions.put(key, revision);
        }
    }

    /**
     * When the target LOD is not yet cached and this frame's build budget is full (or building
     * asynchronously), emits the nearest already-cached LOD for the same chunk so zooming across
     * LOD thresholds never blanks out the map while the target LOD streams in.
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
        drainCompletedAsyncBuilds();
        final LongSet dirtyChunkCoords = new LongSet();
        for (int i = 0; i < chunks.size(); i++) {
            final ChunkDelta c = chunks.get(i);
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    dirtyChunkCoords.add(packCoords(c.chunkX() + dx, c.chunkZ() + dz));
                }
            }
        }
        final Predicate<ChunkMeshKey> predicate = key -> key.dimension().equals(dimension)
            && key.layerType() == layerType
            && (!detailOnly || key.lod() == 0)
            && dirtyChunkCoords.contains(packCoords(key.chunkX(), key.chunkZ()));
        invalidateMatchingLocked(predicate, asyncExecutor != null && maxBuildsPerFrame == 0);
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
        drainCompletedAsyncBuilds();
        final int minCx = regionX * 16 - 1;
        final int maxCx = regionX * 16 + 16;
        final int minCz = regionZ * 16 - 1;
        final int maxCz = regionZ * 16 + 16;
        final Predicate<ChunkMeshKey> predicate = key -> key.dimension().equals(dimension)
            && key.layerType() == layerType
            && (!detailOnly || key.lod() == 0)
            && key.chunkX() >= minCx && key.chunkX() <= maxCx
            && key.chunkZ() >= minCz && key.chunkZ() <= maxCz;
        invalidateMatchingLocked(predicate, asyncExecutor != null && maxBuildsPerFrame == 0);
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
        drainCompletedAsyncBuilds();
        invalidateMatchingLocked(k -> matchesRegion(k, dimension, layerType, regionX, regionZ), false);
    }

    private void invalidateMatchingLocked(
        final Predicate<ChunkMeshKey> predicate,
        final boolean keepResidentStale
    ) {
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
        knownEmpty.keySet().removeIf(predicate);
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
        completedAsyncBuilds.clear();
        asyncQueue.clear();
        asyncQueuedSet.clear();
        cancelledInFlightKeys.addAll(inFlightKeys);
        populatedKeys.clear();
        meshRevisions.clear();
        knownEmpty.clear();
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
        return key.dimension().equals(dimension)
            && key.layerType() == layerType
            && Math.floorDiv(key.chunkX(), 16) == regionX
            && Math.floorDiv(key.chunkZ(), 16) == regionZ;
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
