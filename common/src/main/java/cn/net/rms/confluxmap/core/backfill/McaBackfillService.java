package cn.net.rms.confluxmap.core.backfill;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.cache.RegionDiskCache;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.net.SummaryCodec;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.util.TileMath;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import org.apache.logging.log4j.Logger;

/**
 * Backfills the live map from the singleplayer world's own Anvil region files.
 * The fullscreen map viewport is reported every frame; regions that hold no
 * fresh map data but exist as {@code .mca} on disk get scanned on the worker
 * pool and merged as {@link SampleSource#REAL_SCAN}, so captured/synchronized
 * data always wins and the prediction underlay is masked by real terrain.
 *
 * <p>Freshness rides in the chunk {@code sourceRevision}: the backing MCA
 * file's mtime. A cached REAL_SCAN chunk whose revision no longer matches the
 * file mtime is rescanned (subject to a per-region cooldown, since one Anvil
 * save touches every region inside one file at once). The same revision ranks
 * the chunk in sync arbitration, where the mtime's magnitude outranks
 * tick-based revisions by design: real scanned terrain beats corrected
 * predictions of the same world.
 */
public final class McaBackfillService {
    private static final int MAX_PENDING_SCANS = 4;
    private static final int MAX_OFFERS_PER_PASS = 8;
    private static final long RESCAN_COOLDOWN_MS = 5_000L;
    /**
     * The patrol stats MCA files and walks chunk tables, while pushes arrive once per
     * rendered frame; files change on autosave time scales, so this loses nothing.
     */
    private static final long PATROL_INTERVAL_MS = 200L;

    /** One cache-region unit of backfill work, per layer. */
    private record Slot(MapLayer layer, int regionX, int regionZ) {
    }

    private final MapWorldService mapWorlds;
    private final RegionCacheService regionCaches;
    private final WorldMutationBus mutations;
    private final MapExecutors executors;
    private final ConfluxConfig config;
    private final McaRegionScanner scanner;
    private final McaColumnBaker baker;
    private final IntFunction<String> biomeNamer;
    private final Logger logger;
    private final LongSupplier clock;

    /** Per-session scan ledger; atomically replaced on session change so old workers never pollute new sessions. */
    private static final class SessionLedger {
        final Set<Slot> inFlight = ConcurrentHashMap.newKeySet();
        /** Slot -> backing MCA mtime at scan time; a changed mtime re-opens the region. */
        final Map<Slot, Long> doneRegions = new ConcurrentHashMap<>();
        final Map<Slot, Long> cooldownUntil = new ConcurrentHashMap<>();
        final AtomicInteger pendingScans = new AtomicInteger();

        void release(final Slot slot) {
            if (inFlight.remove(slot)) {
                pendingScans.decrementAndGet();
            }
        }
    }

    private volatile SessionLedger ledger = new SessionLedger();

    private volatile SessionGuard.Session session = SessionGuard.Session.NONE;
    /**
     * Controls whether 2.5D Frame 2 hydration and {@link McaRegionScanner#scanRegionShells}
     * run alongside 2D column backfill. Defaults to {@code true} for standalone core tests;
     * the live client gates this on active 2.5D view state so 2D mode pays zero shell cost.
     */
    private volatile boolean shellBackfillActive = true;
    private ViewportRect viewport;
    /** Row-major position inside the current viewport's region expansion; reset on rect change. */
    private long cursor;
    /** Clock stamp of the last patrol; pushes inside {@link #PATROL_INTERVAL_MS} skip it. */
    private long lastPatrolAtMs;

    private record ViewportRect(int lod, int minTileX, int maxTileX, int minTileZ, int maxTileZ) {
    }

    public McaBackfillService(
        final MapWorldService mapWorlds,
        final RegionCacheService regionCaches,
        final WorldMutationBus mutations,
        final MapExecutors executors,
        final ConfluxConfig config,
        final McaRegionScanner scanner,
        final McaColumnBaker baker,
        final IntFunction<String> biomeNamer,
        final Logger logger
    ) {
        this(mapWorlds, regionCaches, mutations, executors, config, scanner, baker, biomeNamer,
            logger, System::currentTimeMillis);
    }

    /** Clock seam for tests. */
    public McaBackfillService(
        final MapWorldService mapWorlds,
        final RegionCacheService regionCaches,
        final WorldMutationBus mutations,
        final MapExecutors executors,
        final ConfluxConfig config,
        final McaRegionScanner scanner,
        final McaColumnBaker baker,
        final IntFunction<String> biomeNamer,
        final Logger logger,
        final LongSupplier clock
    ) {
        this.mapWorlds = mapWorlds;
        this.regionCaches = regionCaches;
        this.mutations = mutations == null ? new WorldMutationBus() : mutations;
        this.executors = executors;
        this.config = config;
        this.scanner = scanner;
        this.baker = baker;
        this.biomeNamer = biomeNamer;
        this.logger = logger;
        this.clock = clock;
    }

    /** Render-thread viewport push, same shape as the tile/prediction services. */
    public synchronized void reportViewport(
        final DimensionId dimension,
        final int lod,
        final int minTileX,
        final int maxTileX,
        final int minTileZ,
        final int maxTileZ
    ) {
        final SessionGuard.Session current = session;
        if (!config.mcaBackfillEnabled || !current.active()
            || !current.world().isSingleplayer() || !current.dimension().equals(dimension)) {
            return;
        }
        final MapLayer layer = surfaceLayer(dimension);
        if (layer == null || lod < 0 || lod > TileMath.MAX_LOD) {
            return;
        }
        final ViewportRect rect = new ViewportRect(lod, minTileX, maxTileX, minTileZ, maxTileZ);
        if (!rect.equals(viewport)) {
            viewport = rect;
            cursor = 0;
        }
        final long now = clock.getAsLong();
        if (now - lastPatrolAtMs < PATROL_INTERVAL_MS) {
            return;
        }
        lastPatrolAtMs = now;
        offerRegions(current, layer, rect);
    }

    /** View is gone (screen closed): keep state but stop offering until the next push. */
    public synchronized void clearViewport() {
        viewport = null;
    }

    public boolean isShellBackfillActive() {
        return shellBackfillActive;
    }

    /**
     * Enables or disables 2.5D {@link ChunkShell} hydration and MCA extraction. When transitioning
     * from disabled to enabled, clears {@code doneRegions} and cooldown stamps so regions previously
     * marked done with 2D columns only are immediately re-evaluated for 2.5D shells.
     */
    public synchronized void setShellBackfillActive(final boolean active) {
        if (this.shellBackfillActive == active) {
            return;
        }
        this.shellBackfillActive = active;
        if (active) {
            final SessionLedger currentLedger = ledger;
            currentLedger.doneRegions.clear();
            currentLedger.cooldownUntil.clear();
            cursor = 0;
            lastPatrolAtMs = 0L;
        }
    }

    private boolean shouldScanShells(final MapLayer layer) {
        return shellBackfillActive && layerNeedsShells(layer) && scanner.supportsShellScan();
    }

    /** Persistent map layer owned by the backfill for a dimension, or null when unsupported. */
    private static MapLayer surfaceLayer(final DimensionId dimension) {
        if (dimension.equals(DimensionId.NETHER)) {
            return MapLayer.NETHER_CEILING;
        }
        if (dimension.equals(DimensionId.OVERWORLD)) {
            return MapLayer.SURFACE;
        }
        if (dimension.equals(DimensionId.END)) {
            return MapLayer.END_SURFACE;
        }
        return null;
    }

    /** Session boundary: swap to a fresh ledger so in-flight scans from the old session cannot affect the new one. */
    public void onSessionChanged(final SessionGuard.Session newSession) {
        synchronized (this) {
            session = newSession;
            ledger = new SessionLedger();
            viewport = null;
            lastPatrolAtMs = 0L;
        }
    }

    private void offerRegions(final SessionGuard.Session session, final MapLayer layer, final ViewportRect rect) {
        final SessionLedger currentLedger = ledger;
        final int regionsPerTile = 1 << rect.lod();
        final long tileWidth = (long) rect.maxTileX() - rect.minTileX() + 1L;
        final long tileHeight = (long) rect.maxTileZ() - rect.minTileZ() + 1L;
        if (tileWidth <= 0L || tileHeight <= 0L) {
            return;
        }
        final long total = tileWidth * tileHeight * (long) regionsPerTile * regionsPerTile;
        for (int pass = 0; pass < MAX_OFFERS_PER_PASS; pass++) {
            // The cursor wraps: once every region is visited, later passes keep patrolling so
            // a region whose backing MCA file changed since its scan gets re-opened. Fresh
            // done regions cost one mtime stat; only expired ones do real work.
            final long index = Math.floorMod(cursor, total);
            cursor++;
            final long tileIndex = index / ((long) regionsPerTile * regionsPerTile);
            final int regionIndex = (int) (index % ((long) regionsPerTile * regionsPerTile));
            final int tileX = rect.minTileX() + (int) (tileIndex % tileWidth);
            final int tileZ = rect.minTileZ() + (int) (tileIndex / tileWidth);
            final int regionX = tileX * regionsPerTile + regionIndex % regionsPerTile;
            final int regionZ = tileZ * regionsPerTile + regionIndex / regionsPerTile;
            final Slot slot = new Slot(layer, regionX, regionZ);
            final Long doneMtime = currentLedger.doneRegions.get(slot);
            final long mtime = scanner.mtimeMs(session.dimension(), regionX, regionZ);
            if (mtime == 0L) {
                continue; // no Anvil file for this region
            }
            if (doneMtime != null && doneMtime == mtime) {
                continue;
            }
            currentLedger.doneRegions.remove(slot);
            if (currentLedger.inFlight.contains(slot)) {
                continue;
            }
            final long now = clock.getAsLong();
            final Long cooling = currentLedger.cooldownUntil.get(slot);
            if (cooling != null && now < cooling) {
                continue;
            }
            if (inMemorySatisfied(session, layer, regionX, regionZ, mtime)) {
                currentLedger.doneRegions.put(slot, mtime);
                continue;
            }
            if (currentLedger.pendingScans.get() >= MAX_PENDING_SCANS) {
                cursor--;
                return; // keep the cursor; the next push retries this region
            }
            submit(session, currentLedger, layer, slot, mtime);
        }
    }

    /** Whether this backfill layer also supports persistent 2.5D {@link ChunkShell}s. */
    private static boolean layerNeedsShells(final MapLayer layer) {
        return layer.type() == MapLayer.Type.SURFACE || layer.type() == MapLayer.Type.END_SURFACE;
    }

    /**
     * Whether every chunk of the region already holds covered data: captured or
     * imported sources, or a REAL_SCAN whose revision still matches the MCA
     * mtime (plus fresh {@link ChunkShell}s when the scanner supports 2.5D shell extraction).
     */
    private boolean inMemorySatisfied(
        final SessionGuard.Session session,
        final MapLayer layer,
        final int regionX,
        final int regionZ,
        final long mtime
    ) {
        final MapWorld world = mapWorlds.ifCurrent(session.token());
        if (world == null) {
            return true;
        }
        final RegionColumns region = world.store(layer).region(regionX, regionZ);
        if (region == null) {
            return false;
        }
        if (!columnsSatisfied(region, mtime)) {
            return false;
        }
        if (shouldScanShells(layer)) {
            if (region.shellLoadState() == RegionColumns.ShellLoadState.NOT_LOADED) {
                return false;
            }
            for (int localZ = 0; localZ < RegionColumns.CHUNKS; localZ++) {
                for (int localX = 0; localX < RegionColumns.CHUNKS; localX++) {
                    final ChunkShell shell = region.chunkShell(localX, localZ);
                    if (shell == null) {
                        return false;
                    }
                    if (shell.shellSource() == SampleSource.REAL_SCAN
                        && shell.shellRevision() != mtime) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean columnsSatisfied(final RegionColumns region, final long mtime) {
        if (region == null) {
            return false;
        }
        for (int localZ = 0; localZ < RegionColumns.CHUNKS; localZ++) {
            for (int localX = 0; localX < RegionColumns.CHUNKS; localX++) {
                final SampleSource source = region.chunkSource(localX, localZ);
                if (source == SampleSource.UNKNOWN || source == SampleSource.PREDICTED) {
                    return false;
                }
                if (source == SampleSource.REAL_SCAN
                    && region.chunkSourceRevision(localX, localZ) != mtime) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean[] buildNeedShellMask(
        final RegionColumns region,
        final MapLayer layer,
        final long mtime
    ) {
        if (!shouldScanShells(layer)) {
            return null;
        }
        final boolean[] mask = new boolean[RegionColumns.CHUNKS * RegionColumns.CHUNKS];
        boolean any = false;
        for (int localZ = 0; localZ < RegionColumns.CHUNKS; localZ++) {
            for (int localX = 0; localX < RegionColumns.CHUNKS; localX++) {
                final ChunkShell shell = region == null ? null : region.chunkShell(localX, localZ);
                if (shell == null
                    || (shell.shellSource() == SampleSource.REAL_SCAN && shell.shellRevision() != mtime)) {
                    mask[localZ * RegionColumns.CHUNKS + localX] = true;
                    any = true;
                }
            }
        }
        return any ? mask : null;
    }

    private void submit(
        final SessionGuard.Session session,
        final SessionLedger currentLedger,
        final MapLayer layer,
        final Slot slot,
        final long mtime
    ) {
        if (!currentLedger.inFlight.add(slot)) {
            return;
        }
        currentLedger.pendingScans.incrementAndGet();
        final RegionDiskCache disk = regionCaches.ifCurrent(session.token());
        CompletableFuture<Void> load = disk != null
            ? disk.awaitRegionLoaded(layer.type(), slot.regionX(), slot.regionZ())
            : CompletableFuture.completedFuture(null);
        if (disk != null && shouldScanShells(layer)) {
            load = load.thenCompose(ignored ->
                disk.ensureShellLoadedAsync(layer.type(), slot.regionX(), slot.regionZ())
            );
        }
        // Scans read whole MCA files and bake colors for seconds per region; the scan
        // pool keeps them from queueing ahead of tile composition behind a zoom.
        load.thenRunAsync(() -> scanAndStore(session, currentLedger, layer, slot, mtime), executors.scans())
            .whenComplete((ignored, error) -> {
                if (error != null) {
                    logger.warn("mca-backfill: region {},{} failed", slot.regionX(), slot.regionZ(), error);
                }
                currentLedger.release(slot);
            });
    }

    /** Worker thread: the region's disk copy has merged; decide freshness and scan. */
    private void scanAndStore(
        final SessionGuard.Session session,
        final SessionLedger currentLedger,
        final MapLayer layer,
        final Slot slot,
        final long mtime
    ) {
        final long scanStartedAt = clock.getAsLong();
        final MapWorld initialWorld = mapWorlds.ifCurrent(session.token());
        if (initialWorld == null) {
            return;
        }
        final long now = clock.getAsLong();
        final Long cooling = currentLedger.cooldownUntil.get(slot);
        if (cooling != null && now < cooling) {
            return;
        }
        final DimensionId dimension = session.dimension();
        final int regionX = slot.regionX();
        final int regionZ = slot.regionZ();
        final boolean shellScanEnabled = shouldScanShells(layer);
        final RegionColumns existingRegion = initialWorld.store(layer).region(regionX, regionZ);
        final boolean shellsNotHydrated = existingRegion != null
            && existingRegion.shellLoadState() == RegionColumns.ShellLoadState.NOT_LOADED
            && shellScanEnabled;
        final boolean needColumns = !columnsSatisfied(existingRegion, mtime);
        final boolean[] needShellMask = shellsNotHydrated
            ? null
            : buildNeedShellMask(existingRegion, layer, mtime);
        if (shellsNotHydrated && !needColumns) {
            // ensureShellLoadedAsync hit queue-full or transient IO error; do not rescan .mca
            // as if shells were missing, and cool down before retrying hydration.
            currentLedger.cooldownUntil.put(slot, scanStartedAt + RESCAN_COOLDOWN_MS);
            return;
        }
        if (!needColumns && needShellMask == null) {
            currentLedger.doneRegions.put(slot, mtime);
            return; // the awaited disk load already brought fresh columns and shells
        }

        SummaryCodec.SampledRegion scanned = null;
        if (needColumns) {
            scanned = scanner.scanRegion(dimension, regionX, regionZ, mtime);
            if (scanned == null || scanner.mtimeMs(dimension, regionX, regionZ) != mtime) {
                // Unreadable, or the file changed mid-scan. Cooldown like an accepted scan:
                // a mutating file is mid-save (an immediate retry discards again), and the
                // release would otherwise let the same patrol resubmit within one push.
                currentLedger.cooldownUntil.put(slot, scanStartedAt + RESCAN_COOLDOWN_MS);
                return;
            }
        }

        ChunkShell[] scannedShells = null;
        if (needShellMask != null) {
            scannedShells = scanner.scanRegionShells(
                dimension, regionX, regionZ, mtime, needShellMask, baker
            );
            if (scannedShells == null || scanner.mtimeMs(dimension, regionX, regionZ) != mtime) {
                currentLedger.cooldownUntil.put(slot, scanStartedAt + RESCAN_COOLDOWN_MS);
                return;
            }
        }

        final MapWorld world = mapWorlds.ifCurrent(session.token());
        if (world == null) {
            return;
        }
        int accepted = 0;
        final List<ChunkDelta> deltas = new ArrayList<>();
        if (scanned != null) {
            final List<ChunkSnapshot> snapshots =
                McaSnapshotConverter.toSnapshots(scanned, session.token(), baker, biomeNamer);
            final RegionColumns region = world.store(layer).region(regionX, regionZ);
            for (final ChunkSnapshot snapshot : snapshots) {
                // A rescan re-offers identical data; re-accepting it bumps the region
                // version and invalidates tiles for nothing, and the priority gate cannot
                // see this (REAL_SCAN overrides itself), so (source, revision) gates the put.
                final int localX = snapshot.chunkX & (RegionColumns.CHUNKS - 1);
                final int localZ = snapshot.chunkZ & (RegionColumns.CHUNKS - 1);
                if (region != null
                    && region.chunkSource(localX, localZ) == SampleSource.REAL_SCAN
                    && region.chunkSourceRevision(localX, localZ) == mtime) {
                    continue;
                }
                if (world.put(layer, snapshot, SampleSource.REAL_SCAN)) {
                    accepted++;
                    deltas.add(ChunkDelta.fullColumn(snapshot.chunkX, snapshot.chunkZ));
                }
            }
        }

        int acceptedShells = 0;
        final List<ChunkDelta> shellDeltas = new ArrayList<>();
        if (scannedShells != null) {
            final int[] oldNewBounds = new int[4];
            final int baseChunkX = regionX << 4;
            final int baseChunkZ = regionZ << 4;
            for (int localZ = 0; localZ < RegionColumns.CHUNKS; localZ++) {
                for (int localX = 0; localX < RegionColumns.CHUNKS; localX++) {
                    final ChunkShell shell = scannedShells[localZ * RegionColumns.CHUNKS + localX];
                    if (shell == null) {
                        continue;
                    }
                    final int chunkX = baseChunkX + localX;
                    final int chunkZ = baseChunkZ + localZ;
                    if (!world.putChunkShell(layer, session.token(), chunkX, chunkZ, shell, oldNewBounds)) {
                        continue;
                    }
                    acceptedShells++;
                    int minY = ChunkDelta.UNKNOWN_MIN_Y;
                    int maxY = ChunkDelta.UNKNOWN_MAX_Y;
                    if (oldNewBounds[0] != ChunkSnapshot.NO_SURFACE) {
                        minY = oldNewBounds[0];
                        maxY = oldNewBounds[1];
                    }
                    if (oldNewBounds[2] != ChunkSnapshot.NO_SURFACE) {
                        minY = Math.min(minY, oldNewBounds[2]);
                        maxY = Math.max(maxY, oldNewBounds[3]);
                    }
                    shellDeltas.add(new ChunkDelta(chunkX, chunkZ, minY, maxY));
                }
            }
        }

        // Contents fully absorbed (or declined by higher-priority sources); mark done only after
        // conversion and storage succeeded so a conversion failure never suppresses future retries.
        // If 2.5D shell backfill was enabled mid-scan while this scan only collected 2D columns,
        // leave the region unmarked/uncooled so the next patrol immediately backfills Frame 2 shells.
        final boolean upgradedToShellsMidScan = !shellScanEnabled && shouldScanShells(layer);
        if (!upgradedToShellsMidScan) {
            currentLedger.doneRegions.put(slot, mtime);
        }
        if (accepted > 0) {
            mutations.fireChunksChanged(session.token(), dimension, layer, deltas);
        }
        if (acceptedShells > 0) {
            mutations.fireShellsChanged(session.token(), dimension, layer, shellDeltas);
        }
        if (accepted > 0 || acceptedShells > 0) {
            final RegionDiskCache disk = regionCaches.ifCurrent(session.token());
            if (disk != null) {
                disk.flushRegionIfDirty(layer.type(), regionX, regionZ);
            }
        }
        // The cooldown runs from the scan start, not the write, so a slow tail
        // cannot stretch the throttle window.
        if (!upgradedToShellsMidScan) {
            currentLedger.cooldownUntil.put(slot, scanStartedAt + RESCAN_COOLDOWN_MS);
        }
    }
}
