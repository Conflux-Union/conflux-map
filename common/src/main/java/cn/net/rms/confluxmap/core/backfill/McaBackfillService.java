package cn.net.rms.confluxmap.core.backfill;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.cache.RegionDiskCache;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.net.SummaryCodec;
import cn.net.rms.confluxmap.core.predict.PredictionDimensions;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.util.TileMath;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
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
    private final TileService tiles;
    private final MapExecutors executors;
    private final ConfluxConfig config;
    private final McaRegionScanner scanner;
    private final McaColumnBaker baker;
    private final Logger logger;
    private final LongSupplier clock;

    private final Set<Slot> inFlight = ConcurrentHashMap.newKeySet();
    /** Slot -> backing MCA mtime at scan time; a changed mtime re-opens the region. */
    private final Map<Slot, Long> doneRegions = new ConcurrentHashMap<>();
    private final Map<Slot, Long> cooldownUntil = new ConcurrentHashMap<>();
    private final AtomicInteger pendingScans = new AtomicInteger();

    private volatile SessionGuard.Session session = SessionGuard.Session.NONE;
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
        final TileService tiles,
        final MapExecutors executors,
        final ConfluxConfig config,
        final McaRegionScanner scanner,
        final McaColumnBaker baker,
        final Logger logger
    ) {
        this(mapWorlds, regionCaches, tiles, executors, config, scanner, baker, logger,
            System::currentTimeMillis);
    }

    /** Clock seam for tests. */
    public McaBackfillService(
        final MapWorldService mapWorlds,
        final RegionCacheService regionCaches,
        final TileService tiles,
        final MapExecutors executors,
        final ConfluxConfig config,
        final McaRegionScanner scanner,
        final McaColumnBaker baker,
        final Logger logger,
        final LongSupplier clock
    ) {
        this.mapWorlds = mapWorlds;
        this.regionCaches = regionCaches;
        this.tiles = tiles;
        this.executors = executors;
        this.config = config;
        this.scanner = scanner;
        this.baker = baker;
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
        final MapLayer layer = PredictionDimensions.layer(dimension);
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

    /** Offer a background save region without displacing the foreground viewport or its cursor.
     * Returns false while the caller should retain this region for a later tick. */
    public synchronized boolean offerSavedRegion(long token, int x, int z) {
        var current = session;
        if (!current.active() || current.token() != token || !current.world().isSingleplayer()
            || !config.reliefFillFromSave) return true;
        MapLayer layer = PredictionDimensions.layer(current.dimension());
        if (layer == null) return true;
        Slot slot = new Slot(layer, x, z);
        if (inFlight.contains(slot)) return false;
        long mtime = scanner.mtimeMs(current.dimension(), x, z);
        if (mtime == 0L || doneRegions.getOrDefault(slot, 0L) == mtime) return true;
        if (pendingScans.get() >= MAX_PENDING_SCANS - 1 || clock.getAsLong() < cooldownUntil.getOrDefault(slot, 0L))
            return false;
        if (inMemorySatisfied(current, layer, x, z, mtime)) {
            doneRegions.put(slot, mtime);
            return true;
        }
        submit(current, layer, slot, mtime);
        return false;
    }

    /** View is gone (screen closed): keep state but stop offering until the next push. */
    public synchronized void clearViewport() {
        viewport = null;
    }

    /** Session boundary: drop every queue and ledger; in-flight writes are token-checked anyway. */
    public synchronized void onSessionChanged(final SessionGuard.Session newSession) {
        session = newSession;
        viewport = null;
        lastPatrolAtMs = 0L;
        inFlight.clear();
        doneRegions.clear();
        cooldownUntil.clear();
        pendingScans.set(0);
    }

    private void offerRegions(final SessionGuard.Session session, final MapLayer layer, final ViewportRect rect) {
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
            final Long doneMtime = doneRegions.get(slot);
            final long mtime = scanner.mtimeMs(session.dimension(), regionX, regionZ);
            if (mtime == 0L) {
                continue; // no Anvil file for this region
            }
            if (doneMtime != null && doneMtime == mtime) {
                continue;
            }
            doneRegions.remove(slot);
            if (inFlight.contains(slot)) {
                continue;
            }
            final long now = clock.getAsLong();
            final Long cooling = cooldownUntil.get(slot);
            if (cooling != null && now < cooling) {
                continue;
            }
            if (inMemorySatisfied(session, layer, regionX, regionZ, mtime)) {
                doneRegions.put(slot, mtime);
                continue;
            }
            if (pendingScans.get() >= MAX_PENDING_SCANS) {
                return; // keep the cursor; the next push retries this region
            }
            submit(session, layer, slot, mtime);
        }
    }

    /**
     * Whether every chunk of the region already holds covered data: captured or
     * imported sources, or a REAL_SCAN whose revision still matches the MCA
     * mtime. Partially covered regions return false; the rescan's writes are
     * rejected per chunk by the priority gate.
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

    private void submit(
        final SessionGuard.Session session,
        final MapLayer layer,
        final Slot slot,
        final long mtime
    ) {
        inFlight.add(slot);
        pendingScans.incrementAndGet();
        final RegionDiskCache disk = regionCaches.current();
        final CompletableFuture<Void> load = disk != null
            ? disk.awaitRegionLoaded(layer.type(), slot.regionX(), slot.regionZ())
            : CompletableFuture.completedFuture(null);
        // Scans read whole MCA files and bake colors for seconds per region; the scan
        // pool keeps them from queueing ahead of tile composition behind a zoom.
        load.thenRunAsync(() -> scanAndStore(session, layer, slot, mtime), executors.scans())
            .whenComplete((ignored, error) -> {
                release(session, slot, error != null);
                if (error != null) {
                    logger.warn("mca-backfill: region {},{} failed", slot.regionX(), slot.regionZ(), error);
                }
            });
    }

    /** Worker thread: the region's disk copy has merged; decide freshness and scan. */
    private void scanAndStore(
        final SessionGuard.Session session,
        final MapLayer layer,
        final Slot slot,
        final long mtime
    ) {
        final long scanStartedAt = clock.getAsLong();
        if (mapWorlds.ifCurrent(session.token()) == null) {
            return;
        }
        final long now = clock.getAsLong();
        final Long cooling = cooldownUntil.get(slot);
        if (cooling != null && now < cooling) {
            return;
        }
        final DimensionId dimension = session.dimension();
        final int regionX = slot.regionX();
        final int regionZ = slot.regionZ();
        if (inMemorySatisfied(session, layer, regionX, regionZ, mtime)) {
            markDone(session, slot, mtime);
            return; // the awaited disk load already brought fresh data
        }
        final SummaryCodec.SampledRegion scanned = scanner.scanRegion(dimension, regionX, regionZ, mtime);
        if (scanned == null || scanner.mtimeMs(dimension, regionX, regionZ) != mtime) {
            // Unreadable, or the file changed mid-scan. Cooldown like an accepted scan:
            // a mutating file is mid-save (an immediate retry discards again), and the
            // release would otherwise let the same patrol resubmit within one push.
            coolDown(session, slot, scanStartedAt);
            return;
        }
        final MapWorld world = mapWorlds.ifCurrent(session.token());
        if (world == null) {
            return;
        }
        final List<ChunkSnapshot> snapshots =
            McaSnapshotConverter.toSnapshots(scanned, session.token(), baker);
        int accepted = 0;
        final RegionColumns region = world.store(layer).region(regionX, regionZ);
        final List<TileService.RegionUnit> units = new ArrayList<>(snapshots.size());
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
                units.add(new TileService.RegionUnit(snapshot.chunkX, snapshot.chunkZ));
            }
        }
        if (accepted > 0 && this.session.token() == session.token()) {
            tiles.markChunksStored(session.token(), dimension, layer, units);
            final RegionDiskCache disk = regionCaches.current();
            if (disk != null) {
                disk.flushRegionIfDirty(layer.type(), regionX, regionZ);
            }
        }
        // Partial regions can only gain chunks when the file changes. Record completion
        // after baking and storing so a failed conversion can be retried at the same mtime.
        markDone(session, slot, mtime);
        coolDown(session, slot, scanStartedAt);
    }

    private synchronized void markDone(SessionGuard.Session owner, Slot slot, long mtime) {
        if (owner.token() == session.token()) doneRegions.put(slot, mtime);
    }

    private synchronized void coolDown(SessionGuard.Session owner, Slot slot, long startedAt) {
        if (owner.token() == session.token()) cooldownUntil.put(slot, startedAt + RESCAN_COOLDOWN_MS);
    }

    private synchronized void release(SessionGuard.Session owner, Slot slot, boolean failed) {
        if (owner.token() != session.token() || !inFlight.remove(slot)) return;
        if (failed) coolDown(owner, slot, clock.getAsLong());
        pendingScans.decrementAndGet();
    }
}
