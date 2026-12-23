package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.Logger;

/**
 * Owns the on-disk region cache for one world session (see {@link RegionCacheService}, which
 * creates/discards instances of this class as sessions rotate). Only {@link MapLayer.Type#persistent()}
 * layers are ever touched - {@link #ensureRegionLoaded} no-ops immediately for a non-persistent
 * layer type, and every call site that drives it (the live-capture touch point, the tile demand
 * path) additionally gates on {@link MapLayer.Type#persistent()} itself before calling in, so
 * dynamic layers (CAVE_AUTO, NETHER_CURRENT, the Y-slices) never reach disk IO at all. The
 * periodic sweep ({@link #tick})
 * and the final flush walk every persistent layer type generically, so a newly-captured
 * persistent layer (SURFACE, NETHER_CEILING, END_SURFACE) just needs to start writing chunks to
 * start getting cached.
 *
 * <p>Schema v8 lifecycle guarantees (Sections 2.4, 3.1, 3.2):
 * <ul>
 *   <li>2D loads call {@link RegionFileCodec#decodeColumnsOnly}, never decompressing or allocating
 *       Frame 2 shells; regions with Frame 2 on disk transition to {@link RegionColumns.ShellLoadState#NOT_LOADED}.</li>
 *   <li>2.5D callers hydrate Frame 2 lazily via {@link #ensureShellLoadedAsync} (deduplicated via
 *       {@code shellLoadCompletions} and serialized under {@link RegionFileWriter#lockFor(Path)}),
 *       merging shells via {@link RegionColumns#mergeDiskShells} without touching v7 planes or
 *       bumping {@link RegionColumns#version()}, then broadcasting through {@link WorldMutationBus}.</li>
 *   <li>Flushes preserve on-disk Frame 2 for {@code NOT_LOADED} regions on the temporary flush copy
 *       only (never falsely flipping memory to {@code LOADED}), isolate Frame 2 corruption into
 *       {@code CORRUPT_FALLBACK} + auto-repair on rewrite, and skip clean regions on session end (#249).</li>
 *   <li>Distance-based and {@link ShellHeapBudgetMonitor} (96 MiB) whole-region evictions serialize
 *       under {@link RegionFileWriter#lockFor(Path)} and refuse to evict regions with in-flight
 *       column or shell loads or active viewport pins.</li>
 * </ul>
 *
 * <p>All file IO runs on {@link MapExecutors#io()}. Writes are atomic (tmp file, fsync, {@code
 * ATOMIC_MOVE}); unreadable or corrupt files are quarantined to {@code *.bad} and treated as empty
 * rather than crashing anything, mirroring {@code core.config.ConfigIo}.
 */
public final class RegionDiskCache implements RegionLoadAccess {
    private static final long FLUSH_INTERVAL_MS = 30_000L;
    private static final long READ_ONLY_SWEEP_INTERVAL_MS = 2_000L;
    private static final long SHELL_BUDGET_CHECK_INTERVAL_MS = 2_000L;
    private static final int EVICT_DISTANCE_REGIONS = 6;
    static final int MAX_PENDING_REGION_LOADS = 64;
    static final int MAX_PENDING_SHELL_LOADS = 64;
    /** Decoded regions per tile-invalidation flush: first tiles compose while the batch tail still decodes. */
    static final int INVALIDATE_FLUSH_REGIONS = 8;

    private static final MapLayer.Type[] PERSISTENT_LAYER_TYPES = Arrays.stream(MapLayer.Type.values())
        .filter(MapLayer.Type::persistent)
        .toArray(MapLayer.Type[]::new);

    /** Bounded read attempts for strict snapshot/export waits before reporting an actionable failure. */
    static final int SNAPSHOT_READ_MAX_ATTEMPTS = 3;

    private record RegionSlot(MapLayer.Type layer, int regionX, int regionZ) {
    }

    private record FlushResult(boolean written, int diskVersion, String failure) {
        static FlushResult unchanged(final int diskVersion) {
            return new FlushResult(false, diskVersion, null);
        }

        static FlushResult written(final int diskVersion) {
            return new FlushResult(true, diskVersion, null);
        }

        static FlushResult failed(final String failure) {
            return new FlushResult(false, -1, failure);
        }
    }

    private record WriteOutcome(int version, String failure) {
        static WriteOutcome ok(final int version) {
            return new WriteOutcome(version, null);
        }

        static WriteOutcome failed(final String failure) {
            return new WriteOutcome(-1, failure);
        }
    }

    /** One region that could not be persisted by a flush, with the path and underlying cause. */
    public record FlushFailure(
        MapLayer.Type layer, int regionX, int regionZ, Path path, Throwable cause
    ) {
        public String describe() {
            return layer.id() + " r." + regionX + "." + regionZ + " [" + path + "]: "
                + (cause == null ? "unknown failure" : cause);
        }
    }

    /** Aggregated flush failure whose message lists every failed region-path pair. */
    public static final class RegionFlushException extends RuntimeException {
        private final List<FlushFailure> failures;

        RegionFlushException(
            final String message, final List<FlushFailure> failures, final Throwable cause
        ) {
            super(message, cause);
            this.failures = List.copyOf(failures);
        }

        public List<FlushFailure> failures() {
            return failures;
        }
    }

    /**
     * A cache file exists (or a read IO error occurred) and could not be read. Interactive paths
     * keep degrading to empty regions and retry after a sweep; strict snapshot/export waits
     * surface this exception instead of baking blank background pixels into an export.
     */
    public static final class RegionReadException extends RuntimeException {
        private final Path path;
        private final MapLayer.Type layer;
        private final int regionX;
        private final int regionZ;
        private final boolean retryable;

        RegionReadException(
            final Path path,
            final MapLayer.Type layer,
            final int regionX,
            final int regionZ,
            final Throwable cause,
            final boolean retryable
        ) {
            super(
                "Failed to read region cache file " + path + " (" + layer.id()
                    + " r." + regionX + "." + regionZ + "): " + cause,
                cause
            );
            this.path = path;
            this.layer = layer;
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.retryable = retryable;
        }

        public Path path() {
            return path;
        }

        public MapLayer.Type layer() {
            return layer;
        }

        public int regionX() {
            return regionX;
        }

        public int regionZ() {
            return regionZ;
        }

        /** False for permanent corruption (already quarantined); only transient IO errors retry. */
        public boolean retryable() {
            return retryable;
        }
    }

    /**
     * Exactly one outcome: an accepted load's completion, a full queue to retry once capacity
     * frees, or the executor's rejection, handed back to the waiter unchanged.
     */
    private record ScheduleResult(
        CompletableFuture<Void> completion, boolean queueFull, RejectedExecutionException rejection
    ) {
        static ScheduleResult scheduled(final CompletableFuture<Void> completion) {
            return new ScheduleResult(completion, false, null);
        }
    }

    private record WaiterBridge(CompletableFuture<Void> load, CompletableFuture<Void> waiter) {
    }

    /** One accepted disk read carrying the exact completion handle created when it was queued. */
    private record QueuedLoad(RegionSlot slot, CompletableFuture<Void> completion) {
    }

    /** Opens an existing region file for the pre-write merge; overridable in tests to inject IO failures. */
    @FunctionalInterface
    interface RegionInputOpener {
        InputStream open(Path file) throws IOException;
    }

    private final Path baseDir;
    private final long token;
    private final DimensionId dimension;
    private final MapWorldService mapWorlds;
    private final Executor io;
    private final WorldMutationBus mutations;
    private final ViewportPinRegistry viewportPins;
    private final Logger logger;
    private final boolean quarantineCorruptFiles;
    private final boolean readOnly;
    private final RegionInputOpener openRegionInput;
    private final ShellHeapBudgetMonitor shellHeapBudgetMonitor;

    /** Regions whose on-disk chunks have actually been merged into the live {@link MapWorld}. */
    private final Set<RegionSlot> regionMergedFromDisk = ConcurrentHashMap.newKeySet();
    /** Completion handles for callers, such as export, that must compose after the disk merge. */
    private final Map<RegionSlot, CompletableFuture<Void>> regionLoadCompletions = new ConcurrentHashMap<>();
    /** Deduplication and in-flight tracking for 2.5D lazy Frame 2 shell hydration. */
    private final Map<RegionSlot, CompletableFuture<Void>> shellLoadCompletions = new ConcurrentHashMap<>();
    /** Bounds queued Frame 2 shell-hydration tasks during wide panning. */
    private final AtomicInteger pendingShellLoads = new AtomicInteger();
    /**
     * Guarded by {@code this}: FIFO waiters for callers parked because the load queue was full.
     * Insertion order is the promotion order; a cancelled waiter is pruned so it never holds a slot.
     */
    private final LinkedHashMap<RegionSlot, CompletableFuture<Void>> regionLoadWaiters = new LinkedHashMap<>();
    /** Regions whose last read failed with an ordinary IO error; cleared once a sweep allows retry. */
    private final Set<RegionSlot> regionLoadFailures = ConcurrentHashMap.newKeySet();
    /** Details of the last read failure per slot so strict snapshot/export waits can report it. */
    private final Map<RegionSlot, RegionReadException> regionReadFailures = new ConcurrentHashMap<>();
    /** Bounds queued disk reads when a wide coarse viewport covers hundreds of LOD-0 regions. */
    private final AtomicInteger pendingRegionLoads = new AtomicInteger();
    /** Guarded by {@code this}: accepted reads waiting for the single IO drain. */
    private final ArrayDeque<QueuedLoad> queuedRegionLoads = new ArrayDeque<>();
    /** Guarded by {@code this}: whether one IO runnable owns the queue. */
    private boolean regionLoadDrainScheduled;
    /** Last {@link RegionColumns#version()} known to match disk, per (layer, region). */
    private final Map<RegionSlot, Integer> flushedVersion = new ConcurrentHashMap<>();
    /** Increments whenever {@link #sweep} evicts at least one loaded region back to disk. */
    private final AtomicLong evictionEpoch = new AtomicLong();
    private volatile long lastSweepAtMs = System.currentTimeMillis();
    private volatile long lastShellBudgetCheckAtMs = System.currentTimeMillis();

    public RegionDiskCache(
        final Path root,
        final SessionGuard.Session session,
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final WorldMutationBus mutations,
        final ViewportPinRegistry viewportPins,
        final Logger logger
    ) {
        this(root, session, mapWorlds, executors.io(), mutations, viewportPins, logger, true, false);
    }

    RegionDiskCache(
        final Path root,
        final SessionGuard.Session session,
        final MapWorldService mapWorlds,
        final Executor io,
        final WorldMutationBus mutations,
        final ViewportPinRegistry viewportPins,
        final Logger logger
    ) {
        this(root, session, mapWorlds, io, mutations, viewportPins, logger, true, false);
    }

    RegionDiskCache(
        final Path root,
        final SessionGuard.Session session,
        final MapWorldService mapWorlds,
        final Executor io,
        final WorldMutationBus mutations,
        final ViewportPinRegistry viewportPins,
        final Logger logger,
        final boolean migrateLegacyStorage,
        final boolean readOnly
    ) {
        this(session, migrateLegacyStorage
            ? WorldStorageMigration.directory(root, session.world(), logger)
            : root.resolve(session.world().serverId()).resolve(session.world().worldId()),
            mapWorlds, io, mutations, viewportPins, logger, !readOnly, readOnly, Files::newInputStream);
    }

    RegionDiskCache(
        final SessionGuard.Session session, final Path worldDir, final MapWorldService mapWorlds,
        final Executor io, final WorldMutationBus mutations, final ViewportPinRegistry viewportPins,
        final Logger logger, final boolean quarantineCorruptFiles, final boolean readOnly,
        final RegionInputOpener openRegionInput
    ) {
        this(
            session, worldDir, mapWorlds, io, mutations, viewportPins, logger,
            quarantineCorruptFiles, readOnly, openRegionInput, new ShellHeapBudgetMonitor()
        );
    }

    RegionDiskCache(
        final SessionGuard.Session session, final Path worldDir, final MapWorldService mapWorlds,
        final Executor io, final WorldMutationBus mutations, final ViewportPinRegistry viewportPins,
        final Logger logger, final boolean quarantineCorruptFiles, final boolean readOnly,
        final RegionInputOpener openRegionInput, final ShellHeapBudgetMonitor shellHeapBudgetMonitor
    ) {
        this.baseDir = worldDir.resolve(session.dimension().fileName());
        this.token = session.token();
        this.dimension = session.dimension();
        this.mapWorlds = mapWorlds;
        this.io = io;
        this.mutations = mutations == null ? new WorldMutationBus() : mutations;
        this.viewportPins = viewportPins == null ? new ViewportPinRegistry() : viewportPins;
        this.logger = logger;
        this.quarantineCorruptFiles = quarantineCorruptFiles;
        this.readOnly = readOnly;
        this.openRegionInput = openRegionInput;
        this.shellHeapBudgetMonitor = shellHeapBudgetMonitor;
    }

    long token() {
        return token;
    }

    /**
     * Main/worker thread: the capture or tile path just touched {@code (regionX, regionZ)} in
     * {@code layerType}. No-ops immediately for a non-persistent layer type (belt-and-suspenders;
     * callers should already gate on {@link MapLayer.Type#persistent()} themselves). Otherwise, if
     * this (layer, region) pair has never been loaded this session, schedules an IO-thread read
     * that merges its cached chunks into the live {@link ColumnStore} as {@link
     * SampleSource#REAL_CACHED}. Cheap and safe to call repeatedly for the same region - only the
     * first caller wins the race and actually schedules work.
     */
    @Override
    public void ensureRegionLoaded(
        final MapLayer.Type layerType, final int regionX, final int regionZ
    ) {
        if (!layerType.persistent()) {
            return;
        }
        final CompletableFuture<Void> existing =
            regionLoadCompletions.get(new RegionSlot(layerType, regionX, regionZ));
        if (existing != null) {
            return;
        }
        synchronized (this) {
            ensureRegionLoadedAsync(layerType, regionX, regionZ);
        }
    }

    /**
     * Schedules the same bounded region load as {@link #ensureRegionLoaded}, returning a handle
     * that completes after the disk data has merged into the active {@link MapWorld}. Returns
     * {@code null} only while the bounded queue is full, allowing viewport callers to retry.
     */
    public CompletableFuture<Void> ensureRegionLoadedAsync(
        final MapLayer.Type layerType, final int regionX, final int regionZ
    ) {
        if (!layerType.persistent()) {
            return CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> existing =
            regionLoadCompletions.get(new RegionSlot(layerType, regionX, regionZ));
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            return scheduleRegionLoad(layerType, regionX, regionZ).completion();
        }
    }

    /**
     * 2D -> 2.5D lazy Frame 2 loader (Section 3.2.2).
     * Deduplicates concurrent requests per {@code (layerType, regionX, regionZ)} via
     * {@link #shellLoadCompletions}, reads only Frame 2 via {@link RegionFileCodec#decodeShellsOnly}
     * under {@link RegionFileWriter#lockFor(Path)}, and hydrates memory via
     * {@link RegionColumns#mergeDiskShells} without touching v7 planes or bumping {@code version}.
     * Always clears {@code shellLoadCompletions} in {@code finally}: transient {@link IOException}
     * leaves {@code NOT_LOADED} for retry, while Frame 2 format corruption enters
     * {@code CORRUPT_FALLBACK} and bumps {@code version++} for rewrite repair.
     */
    @Override
    public CompletableFuture<Void> ensureShellLoadedAsync(
        final MapLayer.Type layerType, final int regionX, final int regionZ
    ) {
        if (!layerType.persistent()) {
            return CompletableFuture.completedFuture(null);
        }
        final MapWorld world = mapWorlds.ifCurrent(token);
        if (world == null) {
            return CompletableFuture.completedFuture(null);
        }
        final RegionColumns region = world.store(new MapLayer(layerType, 0)).region(regionX, regionZ);
        if (region == null || region.shellLoadState() != RegionColumns.ShellLoadState.NOT_LOADED) {
            return CompletableFuture.completedFuture(null);
        }
        final RegionSlot slot = new RegionSlot(layerType, regionX, regionZ);
        final CompletableFuture<Void> already = shellLoadCompletions.get(slot);
        if (already != null) {
            return already;
        }
        if (pendingShellLoads.incrementAndGet() > MAX_PENDING_SHELL_LOADS) {
            pendingShellLoads.decrementAndGet();
            return CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> created = new CompletableFuture<>();
        final CompletableFuture<Void> existing = shellLoadCompletions.putIfAbsent(slot, created);
        if (existing != null) {
            pendingShellLoads.decrementAndGet();
            return existing;
        }
        try {
            io.execute(() -> loadShellsForRegion(slot, created));
            return created;
        } catch (final RuntimeException | Error e) {
            shellLoadCompletions.remove(slot, created);
            pendingShellLoads.decrementAndGet();
            created.completeExceptionally(e);
            if (e instanceof Error err) {
                throw err;
            }
            return created;
        }
    }

    private void loadShellsForRegion(final RegionSlot slot, final CompletableFuture<Void> completion) {
        boolean hydrated = false;
        Throwable failure = null;
        try {
            final MapWorld world = mapWorlds.ifCurrent(token);
            if (world == null) {
                return;
            }
            final RegionColumns region = world.store(new MapLayer(slot.layer, 0))
                .region(slot.regionX, slot.regionZ);
            if (region == null || region.shellLoadState() != RegionColumns.ShellLoadState.NOT_LOADED) {
                return;
            }
            final Path file = regionFile(slot.layer, slot.regionX, slot.regionZ);
            synchronized (RegionFileWriter.lockFor(file)) {
                // Re-check session liveness and region state under file lock in case a session
                // switch, eviction, or concurrent load happened while waiting on the lock.
                if (mapWorlds.ifCurrent(token) != world) {
                    return;
                }
                final RegionColumns current = world.store(new MapLayer(slot.layer, 0))
                    .region(slot.regionX, slot.regionZ);
                if (current != region || region.shellLoadState() != RegionColumns.ShellLoadState.NOT_LOADED) {
                    return;
                }
                if (!Files.exists(file)) {
                    region.mergeDiskShells(null, RegionColumns.ShellLoadState.ABSENT_ON_DISK);
                    return;
                }
                final ChunkShell[] shells;
                try (InputStream in = new BufferedInputStream(openRegionInput.open(file))) {
                    shells = RegionFileCodec.decodeShellsOnly(
                        in, slot.regionX, slot.regionZ, slot.layer.ordinal()
                    );
                } catch (final RegionFileCodec.RegionFileException e) {
                    if (readOnly) {
                        logger.warn(
                            "cache: Frame 2 shell data in {} corrupt ({}), falling back to K=1 (read-only cache)",
                            file, e.toString()
                        );
                    } else {
                        logger.warn(
                            "cache: Frame 2 shell data in {} corrupt ({}), falling back to K=1 and scheduling repair rewrite",
                            file, e.toString()
                        );
                    }
                    region.markShellCorruptFallback();
                    return;
                } catch (final IOException e) {
                    // Transient IO error: keep NOT_LOADED so caller may retry later with backoff
                    logger.warn(
                        "cache: transient IO error reading Frame 2 shells from {} ({}), keeping NOT_LOADED",
                        file, e.toString()
                    );
                    return;
                }

                if (shells != null) {
                    final int merged = region.mergeDiskShells(shells, RegionColumns.ShellLoadState.LOADED);
                    hydrated = merged > 0;
                } else {
                    region.mergeDiskShells(null, RegionColumns.ShellLoadState.ABSENT_ON_DISK);
                }
            }
            if (hydrated && mapWorlds.ifCurrent(token) == world) {
                mutations.fireRegionShellsHydrated(
                    token, dimension, slot.layer, slot.regionX, slot.regionZ
                );
            }
        } catch (final Throwable e) {
            failure = e;
            throw e;
        } finally {
            shellLoadCompletions.remove(slot, completion);
            pendingShellLoads.decrementAndGet();
            if (failure == null) {
                completion.complete(null);
            } else {
                completion.completeExceptionally(failure);
            }
        }
    }

    /**
     * Attempt of one bounded region load; callers must hold this cache's monitor. A null
     * completion with {@code queueFull} means retry once capacity frees, otherwise the executor
     * rejected the drain and no load can start.
     */
    private ScheduleResult scheduleRegionLoad(
        final MapLayer.Type layerType, final int regionX, final int regionZ
    ) {
        if (!layerType.persistent()) {
            return ScheduleResult.scheduled(CompletableFuture.completedFuture(null));
        }
        final RegionSlot slot = new RegionSlot(layerType, regionX, regionZ);
        final CompletableFuture<Void> existing = regionLoadCompletions.get(slot);
        if (existing != null) {
            return ScheduleResult.scheduled(existing);
        }
        if (pendingRegionLoads.get() >= MAX_PENDING_REGION_LOADS) {
            return new ScheduleResult(null, true, null);
        }
        final CompletableFuture<Void> completion = new LoadCompletion();
        final QueuedLoad queuedLoad = new QueuedLoad(slot, completion);
        regionLoadCompletions.put(slot, completion);
        pendingRegionLoads.incrementAndGet();
        queuedRegionLoads.addLast(queuedLoad);
        if (regionLoadDrainScheduled) {
            return ScheduleResult.scheduled(completion);
        }
        regionLoadDrainScheduled = true;
        try {
            io.execute(this::drainRegionLoads);
            return ScheduleResult.scheduled(completion);
        } catch (final RejectedExecutionException e) {
            regionLoadDrainScheduled = false;
            queuedRegionLoads.removeLastOccurrence(queuedLoad);
            pendingRegionLoads.decrementAndGet();
            regionLoadCompletions.remove(slot, completion);
            completion.completeExceptionally(e);
            return new ScheduleResult(null, false, e);
        }
    }

    /**
     * Atomically offers an ordered region batch to the bounded queue. Holding the cache monitor
     * across the whole offer prevents the IO drain from splitting one viewport slice into a run
     * of single-region invalidations.
     */
    @Override
    public synchronized List<CompletableFuture<Void>> ensureRegionsLoadedAsync(
        final MapLayer.Type layerType,
        final List<RegionCoord> regions
    ) {
        final List<CompletableFuture<Void>> accepted = new ArrayList<>(regions.size());
        for (final RegionCoord region : regions) {
            final CompletableFuture<Void> completion = ensureRegionLoadedAsync(
                layerType, region.regionX(), region.regionZ()
            );
            if (completion == null) {
                break;
            }
            accepted.add(completion);
        }
        return List.copyOf(accepted);
    }

    private void drainRegionLoads() {
        List<QueuedLoad> batch = List.of();
        int processed = 0;
        boolean drained = false;
        try {
            while (true) {
                synchronized (this) {
                    if (queuedRegionLoads.isEmpty()) {
                        regionLoadDrainScheduled = false;
                        drained = true;
                        return;
                    }
                    batch = new ArrayList<>(queuedRegionLoads);
                    queuedRegionLoads.clear();
                    processed = 0;
                }
                final Map<MapLayer.Type, List<RegionCoord>> merged =
                    new EnumMap<>(MapLayer.Type.class);
                int unflushed = 0;
                for (final QueuedLoad queued : batch) {
                    final RegionSlot slot = queued.slot();
                    final CompletableFuture<Void> completion = queued.completion();
                    final LoadCompletion loadCompletion =
                        completion instanceof LoadCompletion lc ? lc : null;
                    Throwable failure = null;
                    try {
                        if (loadRegion(slot.layer(), slot.regionX(), slot.regionZ(), loadCompletion)) {
                            merged.computeIfAbsent(slot.layer(), ignored -> new ArrayList<>())
                                .add(new RegionCoord(slot.regionX(), slot.regionZ()));
                        }
                    } catch (final Throwable e) {
                        failure = e;
                    }
                    processed++;
                    if (failure == null) {
                        completion.complete(null);
                    } else {
                        completion.completeExceptionally(failure);
                    }
                    if (completion.isCancelled() || failure != null) {
                        // A caller cancelled a directly-requested handle or the load threw an
                        // unexpected error; drop it so later awaits for this region can retry.
                        regionLoadCompletions.remove(slot, completion);
                    }
                    pumpRegionLoadWaiters(true);
                    if (++unflushed >= INVALIDATE_FLUSH_REGIONS) {
                        flushStoredRegions(merged);
                        unflushed = 0;
                    }
                    if (failure instanceof Error) {
                        flushStoredRegions(merged);
                        throw (Error) failure;
                    }
                }
                flushStoredRegions(merged);
            }
        } finally {
            if (!drained) {
                recoverDrainAfterFailure(batch, processed);
            }
        }
    }

    /**
     * Re-arms the queue after an unexpected exit from {@link #drainRegionLoads} so one failure can
     * never stall disk loading for the rest of the session.
     */
    private void recoverDrainAfterFailure(final List<QueuedLoad> batch, final int processed) {
        final List<QueuedLoad> abandoned = new ArrayList<>();
        final List<CompletableFuture<Void>> abandonedWaiters = new ArrayList<>();
        final RejectedExecutionException rejection;
        synchronized (this) {
            for (int i = batch.size() - 1; i >= processed; i--) {
                queuedRegionLoads.addFirst(batch.get(i));
            }
            regionLoadDrainScheduled = false;
            rejection = requeueDrainLocked();
            if (rejection != null) {
                abandoned.addAll(queuedRegionLoads);
                queuedRegionLoads.clear();
                for (final QueuedLoad queued : abandoned) {
                    pendingRegionLoads.decrementAndGet();
                    regionLoadCompletions.remove(queued.slot(), queued.completion());
                }
                abandonedWaiters.addAll(regionLoadWaiters.values());
                regionLoadWaiters.clear();
            }
        }
        for (final QueuedLoad queued : abandoned) {
            queued.completion().completeExceptionally(rejection);
        }
        for (final CompletableFuture<Void> waiter : abandonedWaiters) {
            waiter.completeExceptionally(rejection);
        }
    }

    /** Caller holds this cache's monitor; returns the rejection if the executor refused a drain. */
    private RejectedExecutionException requeueDrainLocked() {
        if (queuedRegionLoads.isEmpty()) {
            return null;
        }
        regionLoadDrainScheduled = true;
        try {
            io.execute(this::drainRegionLoads);
            return null;
        } catch (final RejectedExecutionException e) {
            regionLoadDrainScheduled = false;
            return e;
        }
    }

    /**
     * Promotes FIFO waiters into freed load capacity and bridges each waiter to the real load
     * completion. Callbacks are registered outside the cache monitor so waiter listeners never
     * run while the monitor is held.
     */
    private void pumpRegionLoadWaiters(final boolean releaseSlot) {
        final List<WaiterBridge> bridges = new ArrayList<>();
        final List<CompletableFuture<Void>> unavailable = new ArrayList<>();
        RejectedExecutionException rejection = null;
        synchronized (this) {
            if (releaseSlot) {
                // Release the finished slot atomically with waiter promotion so concurrent
                // callers cannot steal the freed capacity ahead of FIFO waiters.
                pendingRegionLoads.decrementAndGet();
            }
            final Iterator<Map.Entry<RegionSlot, CompletableFuture<Void>>> iterator =
                regionLoadWaiters.entrySet().iterator();
            while (iterator.hasNext()) {
                final Map.Entry<RegionSlot, CompletableFuture<Void>> entry = iterator.next();
                final CompletableFuture<Void> waiter = entry.getValue();
                if (waiter.isDone()) {
                    iterator.remove();
                    continue;
                }
                final RegionSlot slot = entry.getKey();
                final ScheduleResult scheduled =
                    scheduleRegionLoad(slot.layer, slot.regionX, slot.regionZ);
                if (scheduled.completion() == null) {
                    if (scheduled.queueFull()) {
                        // Still at capacity: keep the remaining waiters in FIFO order.
                        break;
                    }
                    // Executor is shut down; never leave a waiter hanging forever.
                    iterator.remove();
                    unavailable.add(waiter);
                    rejection = scheduled.rejection();
                    continue;
                }
                iterator.remove();
                bridges.add(new WaiterBridge(scheduled.completion(), waiter));
            }
        }
        for (final CompletableFuture<Void> waiter : unavailable) {
            waiter.completeExceptionally(rejection);
        }
        for (final WaiterBridge bridge : bridges) {
            bridge.load().whenComplete((ignored, error) -> {
                if (error == null) {
                    if (bridge.load() instanceof LoadCompletion load
                        && bridge.waiter() instanceof LoadCompletion waiter) {
                        waiter.readFailure = load.readFailure;
                    }
                    bridge.waiter().complete(null);
                } else {
                    bridge.waiter().completeExceptionally(error);
                }
            });
        }
    }

    /** One tile-invalidation wave covering the regions decoded since the previous flush. */
    private void flushStoredRegions(final Map<MapLayer.Type, List<RegionCoord>> merged) {
        if (merged.isEmpty()) {
            return;
        }
        for (final Map.Entry<MapLayer.Type, List<RegionCoord>> entry : merged.entrySet()) {
            mutations.fireRegionsLoaded(
                token, dimension, new MapLayer(entry.getKey(), 0), List.copyOf(entry.getValue())
            );
        }
        merged.clear();
    }

    /**
     * Waits for queue capacity when necessary, then completes after this region has loaded. When
     * the bounded load queue is full, the caller joins the cache's FIFO waiter table instead of
     * spinning on completed futures; duplicate awaits for the same slot share one waiter.
     */
    public CompletableFuture<Void> awaitRegionLoaded(
        final MapLayer.Type layerType, final int regionX, final int regionZ
    ) {
        final RegionSlot slot = new RegionSlot(layerType, regionX, regionZ);
        final CompletableFuture<Void> waiter;
        synchronized (this) {
            final ScheduleResult scheduled = scheduleRegionLoad(layerType, regionX, regionZ);
            if (scheduled.completion() != null) {
                return scheduled.completion();
            }
            if (!scheduled.queueFull()) {
                return CompletableFuture.failedFuture(scheduled.rejection());
            }
            final CompletableFuture<Void> existing = regionLoadWaiters.get(slot);
            if (existing != null && !existing.isDone()) {
                return existing;
            }
            waiter = new LoadCompletion();
            regionLoadWaiters.put(slot, waiter);
        }
        waiter.whenComplete((ignored, error) -> {
            if (waiter.isCancelled()) {
                synchronized (RegionDiskCache.this) {
                    if (regionLoadWaiters.get(slot) == waiter) {
                        regionLoadWaiters.remove(slot);
                    }
                }
            }
        });
        return waiter;
    }

    /**
     * Strict single-region load wait for callers that must not merge on top of an unverified disk
     * state (such as live-dimension terrain import). Delegates to {@link #awaitRegionsLoaded} with
     * a 1-region square so it shares the bounded retry and failed-slot cleanup and completes
     * exceptionally with {@link RegionReadException} when a read fails permanently or exhausts
     * its retry budget.
     */
    public CompletableFuture<Void> awaitRegionLoadedStrict(
        final MapLayer.Type layerType, final int regionX, final int regionZ
    ) {
        return awaitRegionsLoaded(layerType, regionX, regionZ, 1);
    }

    /**
     * Loads a square of regions one at a time. Cancelling the returned future stops scheduling
     * after the currently active region read, which keeps large non-viewport consumers bounded.
     * Missing region files are legitimate empty regions; an existing file that fails to read is
     * retried a bounded number of times and then reported as a {@link RegionReadException} so
     * snapshot/export callers never silently compose blank terrain.
     */
    @Override
    public CompletableFuture<Void> awaitRegionsLoaded(
        final MapLayer.Type layerType,
        final int baseRegionX,
        final int baseRegionZ,
        final int regionsPerSide
    ) {
        if (regionsPerSide <= 0) {
            throw new IllegalArgumentException("Region square must have a positive edge");
        }
        if (!layerType.persistent()) {
            return CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> result = new CompletableFuture<>();
        awaitNextRegion(layerType, baseRegionX, baseRegionZ, regionsPerSide, 0, 0, result);
        return result;
    }

    private void awaitNextRegion(
        final MapLayer.Type layerType,
        final int baseRegionX,
        final int baseRegionZ,
        final int regionsPerSide,
        final int startIndex,
        final int readAttempt,
        final CompletableFuture<Void> result
    ) {
        final int total = Math.multiplyExact(regionsPerSide, regionsPerSide);
        int index = startIndex;
        int attempt = readAttempt;
        // Iterate synchronously over already-completed regions so wide snapshots/exports never
        // recurse once per region on the caller's stack.
        while (index < total) {
            if (result.isDone()) {
                return;
            }
            final int regionX = baseRegionX + index % regionsPerSide;
            final int regionZ = baseRegionZ + index / regionsPerSide;
            final CompletableFuture<Void> step =
                awaitRegionLoaded(layerType, regionX, regionZ);
            if (!step.isDone()) {
                final int nextIndex = index;
                final int attemptAtAwait = attempt;
                // Cancelling result only stops advancing; step may be a handle shared with other
                // concurrent awaiters, so it must never be cancelled on this caller's behalf.
                step.whenComplete((ignored, error) -> {
                    if (result.isDone()) {
                        return;
                    }
                    if (error != null) {
                        result.completeExceptionally(error);
                        return;
                    }
                    final RegionSlot slot = new RegionSlot(layerType, regionX, regionZ);
                    final RegionReadException readFailure = readFailureOf(step);
                    if (readFailure != null) {
                        if (readFailure.retryable()
                            && attemptAtAwait + 1 < SNAPSHOT_READ_MAX_ATTEMPTS
                            && discardRecordedReadFailure(slot, step, readFailure)) {
                            awaitNextRegion(
                                layerType, baseRegionX, baseRegionZ, regionsPerSide,
                                nextIndex, attemptAtAwait + 1, result
                            );
                        } else {
                            result.completeExceptionally(readFailure);
                        }
                        return;
                    }
                    awaitNextRegion(
                        layerType, baseRegionX, baseRegionZ, regionsPerSide, nextIndex + 1, 0, result
                    );
                });
                return;
            }
            final Throwable error = failureOf(step);
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            final RegionSlot slot = new RegionSlot(layerType, regionX, regionZ);
            final RegionReadException readFailure = readFailureOf(step);
            if (readFailure != null) {
                if (readFailure.retryable()
                    && attempt + 1 < SNAPSHOT_READ_MAX_ATTEMPTS
                    && discardRecordedReadFailure(slot, step, readFailure)) {
                    attempt++;
                    continue;
                }
                result.completeExceptionally(readFailure);
                return;
            }
            attempt = 0;
            index++;
        }
        result.complete(null);
    }

    /**
     * Clears a failed read slot so a strict snapshot/export wait can retry it immediately instead
     * of waiting for the next periodic sweep. Returns true if either this caller cleared the failed
     * completion or another caller/sweep already moved the slot past that failed completion.
     */
    private synchronized boolean discardRecordedReadFailure(
        final RegionSlot slot,
        final CompletableFuture<Void> failedStep,
        final RegionReadException failure
    ) {
        final CompletableFuture<Void> current = regionLoadCompletions.get(slot);
        if (current != null && !current.isDone()) {
            // A fresh retry is already in flight; awaiting again will attach to it.
            return true;
        }
        if (current == failedStep || current == null || readFailureOf(current) != null) {
            regionReadFailures.remove(slot, failure);
            regionLoadFailures.remove(slot);
            if (current != null) {
                regionLoadCompletions.remove(slot, current);
            }
            return true;
        }
        // Slot already transitioned to a newer completed load; re-awaiting will observe it.
        return true;
    }

    private static RegionReadException readFailureOf(final CompletableFuture<Void> step) {
        return step instanceof LoadCompletion lc ? lc.readFailure : null;
    }

    private static final class LoadCompletion extends CompletableFuture<Void> {
        volatile RegionReadException readFailure;
    }

    private static Throwable failureOf(final CompletableFuture<Void> step) {
        try {
            step.join();
            return null;
        } catch (final CompletionException e) {
            return e.getCause() == null ? e : e.getCause();
        } catch (final CancellationException e) {
            return e;
        }
    }

    private boolean loadRegion(
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ,
        final LoadCompletion completion
    ) {
        final Path file = regionFile(layerType, regionX, regionZ);
        final RegionSlot slot = new RegionSlot(layerType, regionX, regionZ);
        final RegionFileCodec.ColumnsDecodeResult decoded;
        synchronized (RegionFileWriter.lockFor(file)) {
            regionLoadFailures.remove(slot);
            regionReadFailures.remove(slot);
            // Distinguish a missing cache file (legitimate empty/unexplored region) from a file
            // that exists but cannot be stat'ed/opened (permission error, lock, or IO failure).
            try {
                Files.readAttributes(file, BasicFileAttributes.class);
            } catch (final NoSuchFileException e) {
                return false;
            } catch (final IOException e) {
                recordReadFailure(layerType, regionX, regionZ, file, e, completion, true);
                return false;
            }
            try (InputStream raw = openRegionInput.open(file);
                 InputStream in = new BufferedInputStream(raw)) {
                // 2D-only decode: never reads, decompresses, or allocates Frame 2 shells (Section 2.4)
                decoded = RegionFileCodec.decodeColumnsOnly(in, regionX, regionZ, layerType.ordinal());
            } catch (final NoSuchFileException e) {
                // The file disappeared between the existence probe and open: treat as absent.
                return false;
            } catch (final RegionFileCodec.RegionFileException e) {
                if (quarantineCorruptFiles) {
                    logger.warn("cache: region file {} unreadable ({}), quarantining and treating as empty", file, e.toString());
                    quarantine(file);
                } else {
                    logger.warn("cache: region file {} unreadable ({}), treating as empty", file, e.toString());
                }
                // Corruption is permanent for strict waits even though interactive paths degrade
                // to an empty region after the file has been quarantined.
                recordReadFailure(layerType, regionX, regionZ, file, e, completion, false);
                return false;
            } catch (final IOException e) {
                // The file exists (or an IO error occurred while opening it) and the read failed.
                // Leave the file in place for retry; interactive paths keep degrading to empty,
                // while strict snapshot/export waits surface this failure and never panic-blank.
                recordReadFailure(layerType, regionX, regionZ, file, e, completion, true);
                return false;
            }
        }

        final MapWorld world = mapWorlds.ifCurrent(token);
        if (world == null) {
            return false;
        }
        final RegionFileCodec.RegionData data = decoded.data();
        final MapLayer layer = new MapLayer(layerType, 0);
        final ColumnStore store = world.store(layer);
        final RegionColumns existingBefore = store.region(regionX, regionZ);
        final int preLoadVersion = existingBefore != null ? existingBefore.version() : 0;
        final Integer priorFlushed = flushedVersion.get(slot);
        final boolean cleanBeforeLoad = existingBefore == null
            || preLoadVersion == 0
            || (priorFlushed != null && preLoadVersion <= priorFlushed);

        int merged = 0;
        for (int chunkLocalZ = 0; chunkLocalZ < RegionColumns.CHUNKS; chunkLocalZ++) {
            for (int chunkLocalX = 0; chunkLocalX < RegionColumns.CHUNKS; chunkLocalX++) {
                final int chunkIndex = chunkLocalZ * RegionColumns.CHUNKS + chunkLocalX;
                final SampleSource stored = SampleSource.byOrdinal(data.chunkSourceOrdinal()[chunkIndex]);
                if (!stored.isExplored()) {
                    continue;
                }
                final ChunkSnapshot snapshot = extractChunkSnapshot(data, chunkLocalX, chunkLocalZ, token);
                final MapWorld.PutResult outcome = world.putFromDisk(layer, snapshot, stored);
                if (outcome == MapWorld.PutResult.SESSION_INACTIVE) {
                    return false;
                }
                if (outcome == MapWorld.PutResult.ACCEPTED) {
                    merged++;
                }
            }
        }
        if (mapWorlds.ifCurrent(token) != world) {
            return false;
        }
        RegionColumns regionAfter = store.region(regionX, regionZ);
        boolean discoveredShellOnly = false;
        if (regionAfter == null && decoded.hasSurfaceShell()) {
            regionAfter = store.ensureRegionForDiskShells(regionX, regionZ);
            discoveredShellOnly = true;
        }
        if (regionAfter != null) {
            regionAfter.markDiskShellPresence(decoded.hasSurfaceShell());
            // #249 clean read-only tracking: if every chunk came straight from disk without any
            // unflushed live writes before or during load, record flushedVersion so session-end
            // flush skips untouched NOT_LOADED regions without triggering Frame 2 reads/rewrites.
            final int postLoadVersion = regionAfter.version();
            if (cleanBeforeLoad
                && (existingBefore == null || regionAfter == existingBefore)
                && postLoadVersion == preLoadVersion + merged) {
                flushedVersion.put(slot, postLoadVersion);
            }
            regionMergedFromDisk.add(slot);
        }
        if (merged > 0 || discoveredShellOnly) {
            logger.info("cache: loaded region r.{}.{} layer={} ({} chunks, shellsOnDisk={}) from disk",
                regionX, regionZ, layerType.id(), merged, decoded.hasSurfaceShell());
            return true;
        }
        return false;
    }

    private void recordReadFailure(
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ,
        final Path file,
        final Throwable cause,
        final LoadCompletion completion,
        final boolean retryable
    ) {
        final RegionSlot slot = new RegionSlot(layerType, regionX, regionZ);
        final RegionReadException failure =
            new RegionReadException(file, layerType, regionX, regionZ, cause, retryable);
        if (completion != null) {
            completion.readFailure = failure;
        }
        regionLoadFailures.add(slot);
        regionReadFailures.put(slot, failure);
        logger.warn(
            "cache: region file {} could not be read ({}), recording {} read failure for strict waits",
            file, cause.toString(), retryable ? "retryable" : "permanent"
        );
    }

    private static ChunkSnapshot extractChunkSnapshot(
        final RegionFileCodec.RegionData data,
        final int chunkLocalX,
        final int chunkLocalZ,
        final long token
    ) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        final String[] biomeId = new String[ChunkSnapshot.COLUMNS];
        final byte[] fluidDepth = new byte[ChunkSnapshot.COLUMNS];
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        final int[] baseArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] xaeroBaseArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] tintArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] overlayArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] xaeroOverlayArgb = new int[ChunkSnapshot.COLUMNS];
        final byte[] light = new byte[ChunkSnapshot.COLUMNS];
        final int baseX = chunkLocalX * 16;
        final int baseZ = chunkLocalZ * 16;
        for (int z = 0; z < 16; z++) {
            final int srcRow = (baseZ + z) * RegionColumns.SIZE + baseX;
            final int dstRow = z * 16;
            System.arraycopy(data.surfaceY(), srcRow, surfaceY, dstRow, 16);
            System.arraycopy(data.biomeId(), srcRow, biomeId, dstRow, 16);
            System.arraycopy(data.fluidDepth(), srcRow, fluidDepth, dstRow, 16);
            System.arraycopy(data.kind(), srcRow, kind, dstRow, 16);
            System.arraycopy(data.baseArgb(), srcRow, baseArgb, dstRow, 16);
            System.arraycopy(data.xaeroBaseArgb(), srcRow, xaeroBaseArgb, dstRow, 16);
            System.arraycopy(data.biomeTint(), srcRow, tintArgb, dstRow, 16);
            System.arraycopy(data.overlayArgb(), srcRow, overlayArgb, dstRow, 16);
            System.arraycopy(data.xaeroOverlayArgb(), srcRow, xaeroOverlayArgb, dstRow, 16);
            System.arraycopy(data.light(), srcRow, light, dstRow, 16);
        }
        final int chunkX = (data.rx() << 4) + chunkLocalX;
        final int chunkZ = (data.rz() << 4) + chunkLocalZ;
        return new ChunkSnapshot(
            chunkX, chunkZ, token,
            data.chunkSourceRevision()[chunkLocalZ * RegionColumns.CHUNKS + chunkLocalX],
            surfaceY, biomeId, fluidDepth,
            baseArgb, xaeroBaseArgb, tintArgb, overlayArgb, xaeroOverlayArgb, kind, light
        );
    }

    /**
     * Main thread, once per client tick: drives the 30s-debounced flush and the ~6-region
     * eviction sweep. Self-throttles internally, so it's cheap to call unconditionally every
     * tick - the actual IO-thread sweep only runs when the interval has elapsed.
     */
    public void tick(final int playerRegionX, final int playerRegionZ) {
        final long now = System.currentTimeMillis();
        final long interval = readOnly ? READ_ONLY_SWEEP_INTERVAL_MS : FLUSH_INTERVAL_MS;
        if (now - lastSweepAtMs >= interval) {
            lastSweepAtMs = now;
            lastShellBudgetCheckAtMs = now;
            try {
                io.execute(() -> sweep(playerRegionX, playerRegionZ));
            } catch (final RejectedExecutionException ignored) {
                // IO executor is shutting down; skip the periodic sweep without crashing the tick.
            }
            return;
        }
        // In read-write mode, enforce the 96 MiB ChunkShell heap cap on a 2s cadence so rapid
        // 2.5D panning cannot accumulate unbounded shell heap during the 30s flush window.
        if (!readOnly && now - lastShellBudgetCheckAtMs >= SHELL_BUDGET_CHECK_INTERVAL_MS) {
            lastShellBudgetCheckAtMs = now;
            try {
                io.execute(() -> enforceShellBudgetOnly(playerRegionX, playerRegionZ));
            } catch (final RejectedExecutionException ignored) {
                // IO executor is shutting down.
            }
        }
    }

    private void enforceShellBudgetOnly(final int playerRegionX, final int playerRegionZ) {
        final MapWorld world = mapWorlds.ifCurrent(token);
        if (world == null) {
            return;
        }
        final int evicted = shellHeapBudgetMonitor.enforceBudget(
            world,
            PERSISTENT_LAYER_TYPES,
            playerRegionX,
            playerRegionZ,
            viewportPins::isPinned,
            (layer, store, region) -> {
                final FlushResult res = flushIfDirty(region, layer);
                return tryEvictRegionSerialized(layer, store, region, res.diskVersion());
            }
        );
        if (evicted > 0) {
            evictionEpoch.incrementAndGet();
            logger.info("cache: evicted {} regions to enforce ChunkShell heap budget", evicted);
        }
    }

    /** Monotonic counter bumped whenever {@link #sweep} evicts any region back to disk. */
    @Override
    public long evictionEpoch() {
        return evictionEpoch.get();
    }

    public boolean loadingRegions() {
        return pendingRegionLoads.get() > 0;
    }

    /** Test-support only: runs one flush + eviction + shell heap budget sweep immediately. */
    void sweepForTest(final int playerRegionX, final int playerRegionZ) {
        sweep(playerRegionX, playerRegionZ);
    }

    private boolean hasInFlightLoads(final RegionSlot slot) {
        final CompletableFuture<Void> colFut = regionLoadCompletions.get(slot);
        if (colFut != null && !colFut.isDone()) {
            return true;
        }
        final CompletableFuture<Void> shellFut = shellLoadCompletions.get(slot);
        return shellFut != null && !shellFut.isDone();
    }

    private boolean tryEvictRegionSerialized(
        final MapLayer.Type type,
        final ColumnStore store,
        final RegionColumns region,
        final int diskVersion
    ) {
        if (diskVersion < 0) {
            return false;
        }
        final RegionSlot slot = new RegionSlot(type, region.regionX, region.regionZ);
        final Path file = regionFile(type, region.regionX, region.regionZ);
        synchronized (RegionFileWriter.lockFor(file)) {
            synchronized (this) {
                if (hasInFlightLoads(slot)
                    || viewportPins.isPinned(type, region.regionX, region.regionZ)) {
                    return false;
                }
                final CompletableFuture<Void> removedCol =
                    removeCompletedFuture(regionLoadCompletions, slot);
                if (!store.evictIfUnchanged(region, diskVersion)) {
                    if (removedCol != null) {
                        regionLoadCompletions.putIfAbsent(slot, removedCol);
                    }
                    return false;
                }
                flushedVersion.remove(slot);
                regionMergedFromDisk.remove(slot);
                removeCompletedFuture(shellLoadCompletions, slot);
            }
        }
        mutations.fireRegionEvicted(token, dimension, type, region.regionX, region.regionZ);
        return true;
    }

    private boolean tryEvictReadOnlyRegion(
        final MapLayer.Type type,
        final ColumnStore store,
        final RegionColumns region
    ) {
        final RegionSlot slot = new RegionSlot(type, region.regionX, region.regionZ);
        final Path file = regionFile(type, region.regionX, region.regionZ);
        synchronized (RegionFileWriter.lockFor(file)) {
            synchronized (this) {
                if (hasInFlightLoads(slot)
                    || viewportPins.isPinned(type, region.regionX, region.regionZ)) {
                    return false;
                }
                final CompletableFuture<Void> removedCol =
                    removeCompletedFuture(regionLoadCompletions, slot);
                if (!store.evictIfUnchanged(region, region.version())) {
                    if (removedCol != null) {
                        regionLoadCompletions.putIfAbsent(slot, removedCol);
                    }
                    return false;
                }
                regionMergedFromDisk.remove(slot);
                removeCompletedFuture(shellLoadCompletions, slot);
            }
        }
        mutations.fireRegionEvicted(token, dimension, type, region.regionX, region.regionZ);
        return true;
    }

    private static CompletableFuture<Void> removeCompletedFuture(
        final Map<RegionSlot, CompletableFuture<Void>> map,
        final RegionSlot slot
    ) {
        final CompletableFuture<Void> completion = map.get(slot);
        if (completion != null && completion.isDone() && map.remove(slot, completion)) {
            return completion;
        }
        return null;
    }

    private void sweep(final int playerRegionX, final int playerRegionZ) {
        final boolean allowRetry = !regionLoadFailures.isEmpty();
        if (allowRetry) {
            final List<RegionSlot> failed = new ArrayList<>(regionLoadFailures);
            regionLoadFailures.removeAll(failed);
            for (final RegionSlot slot : failed) {
                regionReadFailures.remove(slot);
                final CompletableFuture<Void> completion = regionLoadCompletions.get(slot);
                if (completion != null && completion.isDone()) {
                    regionLoadCompletions.remove(slot, completion);
                }
            }
        }
        final MapWorld world = mapWorlds.ifCurrent(token);
        if (world == null) {
            return;
        }
        int flushed = 0;
        int evicted = 0;
        for (final MapLayer.Type type : PERSISTENT_LAYER_TYPES) {
            final ColumnStore store = world.store(new MapLayer(type, 0));
            for (final RegionColumns region : store.allRegions()) {
                final boolean farAway = chebyshev(region.regionX, region.regionZ, playerRegionX, playerRegionZ) > EVICT_DISTANCE_REGIONS;
                final boolean evictCandidate =
                    farAway && !viewportPins.isPinned(type, region.regionX, region.regionZ);
                if (readOnly) {
                    if (evictCandidate && tryEvictReadOnlyRegion(type, store, region)) {
                        evicted++;
                    }
                    continue;
                }
                final FlushResult result = flushIfDirty(region, type);
                flushed += result.written() ? 1 : 0;
                if (evictCandidate
                    && tryEvictRegionSerialized(type, store, region, result.diskVersion())) {
                    evicted++;
                }
            }
        }

        // Section 3.2.5: enforce bounded resident ChunkShell heap budget (default 96 MiB)
        if (readOnly) {
            evicted += shellHeapBudgetMonitor.enforceBudget(
                world,
                PERSISTENT_LAYER_TYPES,
                playerRegionX,
                playerRegionZ,
                viewportPins::isPinned,
                (layer, store, region) -> tryEvictReadOnlyRegion(layer, store, region)
            );
        } else {
            evicted += shellHeapBudgetMonitor.enforceBudget(
                world,
                PERSISTENT_LAYER_TYPES,
                playerRegionX,
                playerRegionZ,
                viewportPins::isPinned,
                (layer, store, region) -> {
                    final FlushResult res = flushIfDirty(region, layer);
                    return tryEvictRegionSerialized(layer, store, region, res.diskVersion());
                }
            );
        }

        if (flushed > 0) {
            logger.info("cache: flushed {} regions", flushed);
        }
        if (evicted > 0 || allowRetry) {
            evictionEpoch.incrementAndGet();
        }
        if (evicted > 0) {
            logger.info("cache: evicted {} regions from memory (kept on disk)", evicted);
        }
    }

    /**
     * Queues a flush of one region that may hold unwritten changes onto the IO
     * thread; worker-thread callers (backfill scans, terrain import) must not
     * race the sweep and session-end flush on the target file. The returned future
     * completes exceptionally with a {@link RegionFlushException} if the IO executor
     * rejects the work or the region cannot be persisted; fire-and-forget callers may
     * ignore it.
     */
    public CompletableFuture<Void> flushRegionIfDirty(
        final MapLayer.Type layerType, final int regionX, final int regionZ
    ) {
        if (readOnly) {
            return CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> done = new CompletableFuture<>();
        try {
            io.execute(() -> runRegionFlush(layerType, regionX, regionZ, done));
        } catch (final RejectedExecutionException rejected) {
            done.completeExceptionally(regionFlushFailure(
                layerType, regionX, regionZ, regionFile(layerType, regionX, regionZ), rejected
            ));
        }
        return done;
    }

    private void runRegionFlush(
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ,
        final CompletableFuture<Void> done
    ) {
        try {
            final MapWorld world = mapWorlds.ifCurrent(token);
            if (world == null) {
                done.complete(null);
                return;
            }
            final RegionColumns region =
                world.store(new MapLayer(layerType, 0)).region(regionX, regionZ);
            if (region == null) {
                done.complete(null);
                return;
            }
            final FlushResult result = flushIfDirty(region, layerType);
            if (result.diskVersion() < 0) {
                final String reason = result.failure() == null ? "unknown write failure" : result.failure();
                done.completeExceptionally(regionFlushFailure(
                    layerType, regionX, regionZ, regionFile(layerType, regionX, regionZ),
                    new IOException(reason)
                ));
                return;
            }
            done.complete(null);
        } catch (final Throwable failure) {
            done.completeExceptionally(failure);
        }
    }

    private static RegionFlushException regionFlushFailure(
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ,
        final Path file,
        final Throwable cause
    ) {
        final FlushFailure failure =
            new FlushFailure(layerType, regionX, regionZ, file, cause);
        return new RegionFlushException(
            "Region cache flush failed for " + failure.describe(), List.of(failure), cause
        );
    }

    /**
     * Runs on the IO executor before the snapshot copy, using the {@link MapWorld} captured
     * when the save was requested so a subsequent session rotation queued behind this task
     * cannot skip flushing the dirty regions.
     */
    void flushForSnapshot(final MapWorld world) throws IOException {
        if (world == null || world.session().token() != token) {
            throw new IOException("Session changed before region cache could flush for snapshot");
        }
        for (final MapLayer.Type type : PERSISTENT_LAYER_TYPES) {
            for (final RegionColumns region : world.store(new MapLayer(type, 0)).allRegions()) {
                final FlushResult result = flushIfDirty(region, type);
                if (result.diskVersion() < 0) {
                    final Path file = regionFile(type, region.regionX, region.regionZ);
                    throw new IOException(
                        "Could not persist region " + type.id() + " r." + region.regionX + "."
                            + region.regionZ + " [" + file + "] for snapshot: " + result.failure()
                    );
                }
            }
        }
    }

    private FlushResult flushIfDirty(final RegionColumns region, final MapLayer.Type type) {
        final RegionSlot slot = new RegionSlot(type, region.regionX, region.regionZ);
        final int versionAtDecision = region.version();
        final Integer last = flushedVersion.get(slot);
        if (last != null && versionAtDecision <= last) {
            return FlushResult.unchanged(last);
        }
        final WriteOutcome outcome = writeRegion(region, type);
        if (outcome.version() < 0) {
            final Path file = regionFile(type, region.regionX, region.regionZ);
            final String failure = outcome.failure() == null ? "unknown write failure" : outcome.failure();
            logger.warn(
                "cache: failed to flush {} r.{}.{} [{}]: {}",
                type.id(), region.regionX, region.regionZ, file, failure
            );
            return FlushResult.failed(failure);
        }
        flushedVersion.put(slot, outcome.version());
        return FlushResult.written(outcome.version());
    }

    /**
     * Session-end final flush with the #249 dirty check: skips regions whose
     * {@code version <= flushedVersion} so read-only 2D browsing of many {@code NOT_LOADED} v8
     * regions triggers zero Frame 2 reads or rewrites. Called by {@link RegionCacheService} with a
     * {@link MapWorld} reference captured directly before the session's {@code current} pointer was
     * swapped, so this deliberately trusts the world it was handed.
     *
     * <p>Every savable region is attempted best-effort; any write failure, execution exception, or
     * IO executor rejection completes the returned future exceptionally with a
     * {@link RegionFlushException} naming every failed region/path. Work always stays on the IO
     * executor so callers on the client thread never block on disk writes.
     */
    CompletableFuture<Void> flushAllOnSessionEnd(final MapWorld world) {
        final CompletableFuture<Void> done = new CompletableFuture<>();
        if (world == null) {
            final String message = "Session-end region cache flush failed: no world supplied for "
                + baseDir;
            logger.error("cache: {}", message);
            done.completeExceptionally(new RegionFlushException(message, List.of(), null));
            return done;
        }
        try {
            io.execute(() -> runSessionEndFlush(world, done));
        } catch (final RejectedExecutionException rejected) {
            final String message = "Session-end region cache flush rejected by IO executor for "
                + baseDir;
            final RegionFlushException failure =
                new RegionFlushException(message, List.of(), rejected);
            logger.error("cache: {}", message, rejected);
            done.completeExceptionally(failure);
        }
        return done;
    }

    private void runSessionEndFlush(final MapWorld world, final CompletableFuture<Void> done) {
        final List<FlushFailure> failures = new ArrayList<>();
        int flushed = 0;
        try {
            for (final MapLayer.Type type : PERSISTENT_LAYER_TYPES) {
                final ColumnStore store;
                try {
                    store = world.store(new MapLayer(type, 0));
                } catch (final Throwable e) {
                    failures.add(new FlushFailure(type, 0, 0, baseDir, e));
                    continue;
                }
                for (final RegionColumns region : store.allRegions()) {
                    final Path file = regionFile(type, region.regionX, region.regionZ);
                    try {
                        final FlushResult result = flushIfDirty(region, type);
                        if (result.written()) {
                            flushed++;
                        } else if (result.diskVersion() < 0) {
                            failures.add(new FlushFailure(
                                type, region.regionX, region.regionZ, file,
                                new IOException(result.failure())
                            ));
                        }
                    } catch (final Throwable e) {
                        failures.add(
                            new FlushFailure(type, region.regionX, region.regionZ, file, e)
                        );
                    }
                }
            }
        } catch (final Throwable e) {
            failures.add(new FlushFailure(PERSISTENT_LAYER_TYPES[0], 0, 0, baseDir, e));
        }
        if (flushed > 0) {
            logger.info("cache: flushed {} regions", flushed);
        }
        if (failures.isEmpty()) {
            done.complete(null);
            return;
        }
        final RegionFlushException failure = flushFailure(failures);
        logger.error("cache: {}", failure.getMessage(), failure);
        done.completeExceptionally(failure);
    }

    private static RegionFlushException flushFailure(final List<FlushFailure> failures) {
        final StringBuilder message = new StringBuilder("Session-end region cache flush failed for ")
            .append(failures.size()).append(" region(s): ");
        for (int i = 0; i < failures.size(); i++) {
            if (i > 0) {
                message.append("; ");
            }
            message.append(failures.get(i).describe());
        }
        final Throwable cause = failures.get(0).cause();
        return new RegionFlushException(message.toString(), failures, cause);
    }

    private WriteOutcome writeRegion(final RegionColumns region, final MapLayer.Type type) {
        final int size = RegionColumns.SIZE;
        final short[] surfaceY = new short[size * size];
        final String[] biomeId = new String[size * size];
        final byte[] fluidDepth = new byte[size * size];
        final int[] baseArgb = new int[size * size];
        final int[] xaeroBaseArgb = new int[size * size];
        final int[] tintArgb = new int[size * size];
        final int[] overlayArgb = new int[size * size];
        final int[] xaeroOverlayArgb = new int[size * size];
        final byte[] kind = new byte[size * size];
        final byte[] light = new byte[size * size];
        final byte[] chunkSource = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final int[] chunkUpdateSeconds = new int[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final long[] chunkSourceRevision = new long[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final ChunkShell[] chunkShells = new ChunkShell[RegionFileCodec.CHUNK_TABLE_ENTRIES];

        // Atomic snapshot under single RegionColumns monitor (Section 3.2.1)
        final RegionColumns.FlushSnapshot snap = region.copyForFlushWithShells(
            surfaceY, biomeId, fluidDepth, baseArgb, xaeroBaseArgb,
            tintArgb, overlayArgb, xaeroOverlayArgb, kind, light,
            chunkSource, chunkUpdateSeconds, chunkSourceRevision, chunkShells
        );
        final int copiedVersion = snap.version();
        final RegionColumns.ShellLoadState copiedShellState = snap.shellLoadState();

        final Path file = regionFile(type, region.regionX, region.regionZ);
        final RegionSlot slot = new RegionSlot(type, region.regionX, region.regionZ);
        final RegionFileCodec.RegionData data = new RegionFileCodec.RegionData(
            region.regionX, region.regionZ, System.currentTimeMillis(),
            chunkSource, chunkUpdateSeconds, chunkSourceRevision,
            surfaceY, fluidDepth, kind, biomeId,
            baseArgb, xaeroBaseArgb, tintArgb, overlayArgb, xaeroOverlayArgb, light,
            chunkShells
        );

        synchronized (RegionFileWriter.lockFor(file)) {
            final boolean mergedColumns = regionMergedFromDisk.contains(slot);
            boolean mergedUnhydratedDiskShells = false;
            if (copiedShellState == RegionColumns.ShellLoadState.CORRUPT_FALLBACK) {
                // Frame 2 on disk is known corrupt: preserve valid Frame 1 if not merged, skip corrupt Frame 2
                if (!mergedColumns) {
                    final String mergeError = mergeMissingColumnsOnlyFromDisk(file, type, data);
                    if (mergeError != null) {
                        return WriteOutcome.failed(mergeError);
                    }
                }
            } else if (!mergedColumns) {
                final DiskMergeOutcome mergeOutcome = mergeMissingChunksFromDisk(file, type, data, region);
                if (!mergeOutcome.ok()) {
                    return WriteOutcome.failed(mergeOutcome.error());
                }
                mergedUnhydratedDiskShells = mergeOutcome.mergedDiskShells();
            } else if (copiedShellState == RegionColumns.ShellLoadState.NOT_LOADED) {
                // Section 3.2.3: never wipe unhydrated Frame 2 on disk; merge into flush copy ONLY!
                final String mergeError = mergeDiskShellsForFlush(file, type, data, region);
                if (mergeError != null) {
                    return WriteOutcome.failed(mergeError);
                }
            }

            final IOException writeFailure =
                RegionFileWriter.writeAtomicWithFailure(file, data, type.ordinal(), logger);
            if (writeFailure != null) {
                return WriteOutcome.failed("atomic write failed: " + writeFailure);
            }
            if (copiedShellState == RegionColumns.ShellLoadState.ABSENT_ON_DISK && mergedUnhydratedDiskShells) {
                // Disk shells were merged into the flush copy only (not hydrated into memory):
                // transition ABSENT_ON_DISK -> NOT_LOADED so future flushes never wipe them.
                region.markDiskShellPresence(true);
            } else {
                region.onFlushSucceeded(copiedShellState, data.hasAnyShell());
            }
            return WriteOutcome.ok(copiedVersion);
        }
    }

    private record DiskMergeOutcome(boolean ok, boolean mergedDiskShells, String error) {
        static DiskMergeOutcome ok(final boolean mergedDiskShells) {
            return new DiskMergeOutcome(true, mergedDiskShells, null);
        }

        static DiskMergeOutcome failed(final String error) {
            return new DiskMergeOutcome(false, false, error);
        }
    }

    /**
     * Merges unexplored-in-memory chunks and shells from disk (with Frame 2 corruption isolation)
     * before overwriting a region that was never merged into memory this session.
     * Returns {@code ok == true} only when the existing file is confirmed absent or was decoded
     * successfully; an existing file whose contents cannot be read or decoded must block the
     * write so the live data cannot clobber unexplored disk chunks.
     */
    private DiskMergeOutcome mergeMissingChunksFromDisk(
        final Path file,
        final MapLayer.Type type,
        final RegionFileCodec.RegionData target,
        final RegionColumns liveRegion
    ) {
        final InputStream opened;
        try {
            opened = openRegionInput.open(file);
        } catch (final NoSuchFileException e) {
            // The file genuinely does not exist yet, so creating it is safe.
            return DiskMergeOutcome.ok(false);
        } catch (final IOException e) {
            return DiskMergeOutcome.failed(regionMergeFailed(file, e));
        }
        try (InputStream in = new BufferedInputStream(opened)) {
            final RegionFileCodec.IsolatedDecodeResult res = RegionFileCodec.decodeWithFrame2Isolation(
                in, target.rx(), target.rz(), type.ordinal()
            );
            final RegionFileCodec.RegionData disk = res.data();
            if (res.frame2Corrupt()) {
                logger.warn(
                    "cache: existing Frame 2 in {} corrupt during flush merge ({}), discarding corrupt Frame 2 and rewriting clean v8",
                    file, res.frame2Error()
                );
            }
            boolean mergedDiskShells = false;
            final ChunkShell[] diskShells = disk.chunkShells();
            for (int chunkLocalZ = 0; chunkLocalZ < RegionColumns.CHUNKS; chunkLocalZ++) {
                for (int chunkLocalX = 0; chunkLocalX < RegionColumns.CHUNKS; chunkLocalX++) {
                    final int chunkIndex = chunkLocalZ * RegionColumns.CHUNKS + chunkLocalX;
                    final SampleSource liveSource = SampleSource.byOrdinal(target.chunkSourceOrdinal()[chunkIndex]);
                    final SampleSource diskSource = SampleSource.byOrdinal(disk.chunkSourceOrdinal()[chunkIndex]);
                    final boolean keepLiveColumns = !diskSource.isExplored()
                        || (liveSource.isExplored() && liveSource.overrides(diskSource));
                    final ChunkShell diskShell = diskShells != null ? diskShells[chunkIndex] : null;
                    if (!keepLiveColumns) {
                        final ChunkShell preservedLiveShell =
                            target.chunkShells() != null ? target.chunkShells()[chunkIndex] : null;
                        RegionFileCodec.copyChunkColumns(disk, target, chunkLocalX, chunkLocalZ);
                        if (target.chunkShells() != null) {
                            if (preservedLiveShell != null) {
                                target.chunkShells()[chunkIndex] = preservedLiveShell;
                                if (diskShell != null && mergeOneDiskShellIntoFlushTarget(target, chunkIndex, diskShell)) {
                                    mergedDiskShells = true;
                                }
                            } else if (diskShell != null) {
                                mergedDiskShells = true;
                            }
                        }
                    } else if (diskShell != null && mergeOneDiskShellIntoFlushTarget(target, chunkIndex, diskShell)) {
                        // Preserve higher-priority / non-superseded disk shell even if live wrote K=1
                        mergedDiskShells = true;
                    }
                }
            }
            return DiskMergeOutcome.ok(mergedDiskShells);
        } catch (final IOException | RegionFileCodec.RegionFileException e) {
            return DiskMergeOutcome.failed(regionMergeFailed(file, e));
        }
    }

    /**
     * Merges only Frame 1 columns when memory is in {@code CORRUPT_FALLBACK} (skips known-corrupt
     * Frame 2). Returns {@code null} on success or a failure description.
     */
    private String mergeMissingColumnsOnlyFromDisk(
        final Path file,
        final MapLayer.Type type,
        final RegionFileCodec.RegionData target
    ) {
        final InputStream opened;
        try {
            opened = openRegionInput.open(file);
        } catch (final NoSuchFileException e) {
            return null;
        } catch (final IOException e) {
            return regionMergeFailed(file, e);
        }
        try (InputStream in = new BufferedInputStream(opened)) {
            final RegionFileCodec.RegionData disk = RegionFileCodec.decodeColumnsOnly(
                in, target.rx(), target.rz(), type.ordinal()
            ).data();
            for (int chunkLocalZ = 0; chunkLocalZ < RegionColumns.CHUNKS; chunkLocalZ++) {
                for (int chunkLocalX = 0; chunkLocalX < RegionColumns.CHUNKS; chunkLocalX++) {
                    final int chunkIndex = chunkLocalZ * RegionColumns.CHUNKS + chunkLocalX;
                    final SampleSource liveSource = SampleSource.byOrdinal(target.chunkSourceOrdinal()[chunkIndex]);
                    final SampleSource diskSource = SampleSource.byOrdinal(disk.chunkSourceOrdinal()[chunkIndex]);
                    if (!diskSource.isExplored() || (liveSource.isExplored() && liveSource.overrides(diskSource))) {
                        continue;
                    }
                    final ChunkShell preservedLiveShell =
                        target.chunkShells() != null ? target.chunkShells()[chunkIndex] : null;
                    RegionFileCodec.copyChunkColumns(disk, target, chunkLocalX, chunkLocalZ);
                    if (preservedLiveShell != null && target.chunkShells() != null) {
                        target.chunkShells()[chunkIndex] = preservedLiveShell;
                    }
                }
            }
            return null;
        } catch (final IOException | RegionFileCodec.RegionFileException e) {
            return regionMergeFailed(file, e);
        }
    }

    /**
     * Section 3.2.3: reads ONLY Frame 2 shells from disk and merges them into the temporary flush
     * copy {@code target} without hydrating memory {@code liveRegion.chunkShells[]}. Returns
     * {@code null} on success or a failure description.
     */
    private String mergeDiskShellsForFlush(
        final Path file,
        final MapLayer.Type type,
        final RegionFileCodec.RegionData target,
        final RegionColumns liveRegion
    ) {
        final InputStream opened;
        try {
            opened = openRegionInput.open(file);
        } catch (final NoSuchFileException e) {
            return null;
        } catch (final IOException e) {
            return regionMergeFailed(file, e);
        }
        try (InputStream in = new BufferedInputStream(opened)) {
            final ChunkShell[] diskShells = RegionFileCodec.decodeShellsOnly(
                in, target.rx(), target.rz(), type.ordinal()
            );
            if (diskShells != null) {
                for (int i = 0; i < RegionFileCodec.CHUNK_TABLE_ENTRIES; i++) {
                    if (diskShells[i] != null) {
                        mergeOneDiskShellIntoFlushTarget(target, i, diskShells[i]);
                    }
                }
            }
            return null;
        } catch (final RegionFileCodec.RegionFileException e) {
            // Disk Frame 2 is corrupt: skip corrupt shells and allow clean v8 rewrite to heal it
            logger.warn(
                "cache: Frame 2 in {} corrupt during NOT_LOADED flush merge ({}), rewriting clean v8",
                file, e.toString()
            );
            return null;
        } catch (final IOException e) {
            // Transient IO failure: refuse to overwrite so intact disk Frame 2 cannot be wiped
            return regionMergeFailed(file, e);
        }
    }

    private static boolean mergeOneDiskShellIntoFlushTarget(
        final RegionFileCodec.RegionData target,
        final int chunkIndex,
        final ChunkShell diskShell
    ) {
        final ChunkShell[] targetShells = target.chunkShells();
        if (targetShells == null) {
            return false;
        }
        final ChunkShell liveShell = targetShells[chunkIndex];
        if (liveShell != null) {
            if (RegionColumns.shouldShellReplace(liveShell, diskShell.shellSource(), diskShell.shellRevision())) {
                targetShells[chunkIndex] = diskShell;
                return true;
            }
            return false;
        }
        // Live chunk has no shell: preserve disk shell unless superseded by higher-priority or newer same-source live K=1 chunk
        final SampleSource liveSource = SampleSource.byOrdinal(target.chunkSourceOrdinal()[chunkIndex]);
        final long liveRev = target.chunkSourceRevision()[chunkIndex];
        if (RegionColumns.shouldClearExistingShell(diskShell, liveSource, liveRev)) {
            return false;
        }
        targetShells[chunkIndex] = diskShell;
        return true;
    }

    private String regionMergeFailed(final Path file, final Exception error) {
        logger.warn(
            "cache: existing region file {} unreadable during flush merge ({}), refusing to overwrite it",
            file, error.toString()
        );
        return "existing region file unreadable during flush merge (" + error + ")";
    }

    private void quarantine(final Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bad"), StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            logger.warn("cache: could not quarantine {} ({})", file, e.toString());
        }
    }

    Path regionFile(final MapLayer.Type type, final int regionX, final int regionZ) {
        return baseDir.resolve(new MapLayer(type, 0).cacheId()).resolve(String.format("r.%d.%d.cfr", regionX, regionZ));
    }

    private static int chebyshev(final int x1, final int z1, final int x2, final int z2) {
        return Math.max(Math.abs(x1 - x2), Math.abs(z1 - z2));
    }
}
