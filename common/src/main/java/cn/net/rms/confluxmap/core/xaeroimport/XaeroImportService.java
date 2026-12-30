package cn.net.rms.confluxmap.core.xaeroimport;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.cache.RegionDiskCache;
import cn.net.rms.confluxmap.core.cache.RegionFileCodec;
import cn.net.rms.confluxmap.core.cache.RegionFileWriter;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.Logger;

/**
 * Materializes external world-map region data into the local cache. One import
 * run converts a single (container, dimension) dataset region by region:
 *
 * <ul>
 *   <li>the dimension of the live session goes through {@link MapWorld#put} with
 *       {@link SampleSource#IMPORTED} (after the disk copy of that region has
 *       merged into memory, so real cached chunks can never be displaced), and
 *       the region flushes immediately to keep memory bounded;</li>
 *   <li>any other dimension of the same world is merged straight into the disk
 *       cache files, where imported chunks fill only slots that hold no explored
 *       data.</li>
 * </ul>
 *
 * <p>All runs execute on one dedicated worker thread; the map screen polls
 * {@link #progress()} and can {@link #cancel()}.
 */
public final class XaeroImportService {
    public enum State { IDLE, RUNNING, DONE, CANCELLED, FAILED }

    /** One importable dataset: a container's dimension surface layer and its region count. */
    public record DimensionPlan(
        String container,
        DimensionId dimension,
        MapLayer layer,
        String layerId,
        String layerDisplayName,
        Path layerFolder,
        int regionCount,
        long lastModifiedMillis
    ) {}

    public record ScanResult(List<String> containers, List<DimensionPlan> dimensions) {
        public ScanResult {
            containers = List.copyOf(containers);
            dimensions = List.copyOf(dimensions);
        }

        /** Comma-joined matched container names, for summary display and single-container tests. */
        public String container() {
            return String.join(", ", containers);
        }
    }

    public record Progress(
        State state,
        DimensionId dimension,
        int totalRegions,
        int processedRegions,
        int importedChunks,
        int keptChunks,
        String message
    ) {
        public static Progress idle() {
            return new Progress(State.IDLE, null, 0, 0, 0, 0, null);
        }

        /**
         * Chunks scanned from the external dataset that were not merged into the local cache
         * (already present, protected by captured data, or left unwritten by a failure/cancel).
         * Derived from the two authoritative counters so {@code keptChunks + skippedChunks() ==
         * importedChunks}.
         */
        public int skippedChunks() {
            return Math.max(0, importedChunks - keptChunks);
        }
    }

    /** Region-file write primitive; overridable in tests to inject deterministic IO failures. */
    @FunctionalInterface
    interface RegionWriteOp {
        boolean write(Path file, RegionFileCodec.RegionData data, int layerOrdinal, Logger logger);
    }

    private static final int MAX_REGIONS_PER_IMPORT = 100_000;
    private static final long PREFETCH_POLL_MILLIS = 25L;

    private final MapWorldService mapWorlds;
    private final RegionCacheService regionCaches;
    private final WorldMutationBus mutations;
    private final Path cacheRoot;
    private final XaeroColumnBaker baker;
    private final Logger logger;
    private final RegionWriteOp regionWriter;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "ConfluxMap-XaeroImport");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicReference<Progress> progress = new AtomicReference<>(Progress.idle());
    private volatile boolean cancelRequested;

    public XaeroImportService(
        final MapWorldService mapWorlds,
        final RegionCacheService regionCaches,
        final WorldMutationBus mutations,
        final Path cacheRoot,
        final XaeroColumnBaker baker,
        final Logger logger
    ) {
        this(mapWorlds, regionCaches, mutations, cacheRoot, baker, logger, RegionFileWriter::writeAtomic);
    }

    XaeroImportService(
        final MapWorldService mapWorlds,
        final RegionCacheService regionCaches,
        final WorldMutationBus mutations,
        final Path cacheRoot,
        final XaeroColumnBaker baker,
        final Logger logger,
        final RegionWriteOp regionWriter
    ) {
        this.mapWorlds = mapWorlds;
        this.regionCaches = regionCaches;
        this.mutations = mutations == null ? new WorldMutationBus() : mutations;
        this.cacheRoot = cacheRoot;
        this.baker = baker;
        this.logger = logger;
        this.regionWriter = regionWriter;
    }

    /**
     * Finds the external dataset matching {@code worldMatchKey} (a server
     * address with port, or a singleplayer save folder name) and counts the
     * surface-layer regions per dimension. Returns null when no container
     * matches.
     */
    public ScanResult scan(final Path gameDir, final String worldMatchKey, final boolean singleplayer) {
        final String key = singleplayer ? worldMatchKey.toLowerCase(java.util.Locale.ROOT)
            : XaeroWorldMapLayout.addressKey(worldMatchKey);
        final List<XaeroWorldMapLayout.Container> containers = XaeroWorldMapLayout.containers(gameDir);
        logger.info("xaero-import: scanning {} (key '{}', singleplayer {}) -> {} container(s)",
            gameDir, key, singleplayer, containers.size());
        final List<String> matchedContainers = new ArrayList<>();
        final List<DimensionPlan> plans = new ArrayList<>();
        for (final XaeroWorldMapLayout.Container container : containers) {
            if (!matches(container.folderName(), key, singleplayer)) {
                continue;
            }
            matchedContainers.add(container.folderName());
            for (final XaeroWorldMapLayout.DimensionFolder dimension : XaeroWorldMapLayout.dimensions(container)) {
                final MapLayer layer = surfaceLayer(dimension.dimension());
                if (layer == null) {
                    continue;
                }
                for (final XaeroWorldMapLayout.SurfaceLayer surface
                    : XaeroWorldMapLayout.surfaceLayerFolders(dimension.dir())) {
                    plans.add(new DimensionPlan(
                        container.folderName(),
                        dimension.dimension(),
                        layer,
                        surface.layerId(),
                        surface.displayName(),
                        surface.dir(),
                        surface.regionCount(),
                        surface.lastModifiedMillis()
                    ));
                }
            }
        }
        if (matchedContainers.isEmpty()) {
            return null;
        }
        return new ScanResult(matchedContainers, plans);
    }

    private static boolean matches(final String folderName, final String key, final boolean singleplayer) {
        if (singleplayer) {
            // Save-name containers escape underscores differently across Xaero releases.
            return XaeroWorldMapLayout.unescapeContainerName(folderName).toLowerCase(java.util.Locale.ROOT).equals(key);
        }
        return key.equals(XaeroWorldMapLayout.containerAddressKey(folderName));
    }

    private static MapLayer surfaceLayer(final DimensionId dimension) {
        if (dimension.equals(DimensionId.OVERWORLD)) {
            return new MapLayer(MapLayer.Type.SURFACE, 0);
        }
        if (dimension.equals(DimensionId.NETHER)) {
            return new MapLayer(MapLayer.Type.NETHER_CEILING, 0);
        }
        if (dimension.equals(DimensionId.END)) {
            return new MapLayer(MapLayer.Type.END_SURFACE, 0);
        }
        return null;
    }

    public Progress progress() {
        return progress.get();
    }

    public boolean isIdle() {
        return progress.get().state() == State.IDLE || progress.get().state() == State.DONE
            || progress.get().state() == State.CANCELLED || progress.get().state() == State.FAILED;
    }

    public void cancel() {
        cancelRequested = true;
    }

    /** Starts importing one dimension plan on the worker thread, bound to the current session. */
    public synchronized void start(final DimensionPlan plan) {
        if (!isIdle()) {
            return;
        }
        cancelRequested = false;
        final SessionGuard.Session boundSession = currentSession();
        final int cappedTotal = Math.min(plan.regionCount(), MAX_REGIONS_PER_IMPORT);
        if (boundSession == null || !boundSession.active()) {
            progress.set(new Progress(State.CANCELLED, plan.dimension(), cappedTotal, 0, 0, 0, null));
            return;
        }
        progress.set(new Progress(State.RUNNING, plan.dimension(), cappedTotal, 0, 0, 0, null));
        worker.submit(() -> run(plan, boundSession));
    }

    private void run(final DimensionPlan plan, final SessionGuard.Session boundSession) {
        final RunCounters counters = new RunCounters();
        int processed = 0;
        boolean aborted = false;
        String failure = null;
        try {
            final boolean liveDimension = boundSession.dimension().equals(plan.dimension());
            final Path boundWorldDir = liveDimension
                ? null
                : WorldStorageMigration.directory(cacheRoot, boundSession.world(), logger);
            final List<XaeroRegionFile> regions = XaeroWorldMapLayout.surfaceRegions(plan.layerFolder());
            for (final XaeroRegionFile region : regions) {
                if (cancelRequested || !isSessionCurrent(boundSession)) {
                    aborted = true;
                    break;
                }
                if (processed >= MAX_REGIONS_PER_IMPORT) {
                    break;
                }
                final boolean regionAborted = importRegion(
                    region, plan, boundSession, liveDimension, boundWorldDir, counters
                );
                if (regionAborted) {
                    aborted = true;
                    break;
                }
                processed++;
                progress.set(new Progress(
                    State.RUNNING, plan.dimension(), Math.min(regions.size(), MAX_REGIONS_PER_IMPORT),
                    processed, counters.imported, counters.kept, null
                ));
            }
        } catch (final Throwable e) {
            failure = e.toString();
            logger.warn("xaero-import: import of {} failed ({})", plan.dimension(), failure);
            if (e instanceof Error error) {
                throw error;
            }
        } finally {
            final State end = failure != null ? State.FAILED
                : (cancelRequested || aborted) ? State.CANCELLED : State.DONE;
            progress.set(new Progress(
                end, plan.dimension(), progress.get().totalRegions(),
                processed, counters.imported, counters.kept, failure
            ));
        }
    }

    /**
     * Running totals shared with {@link #importRegion}. A region's kept count is committed per
     * written cache-region bucket, so a later write failure or cancellation still reports the
     * regions that were already written before stopping.
     */
    private static final class RunCounters {
        int imported;
        int kept;
    }

    private record PrefetchedRegion(int regionX, int regionZ, CompletableFuture<Void> load) {}

    /** Returns true when the run should stop as cancelled/session-changed rather than completed. */
    private boolean importRegion(
        final XaeroRegionFile region,
        final DimensionPlan plan,
        final SessionGuard.Session boundSession,
        final boolean liveDimension,
        final Path boundWorldDir,
        final RunCounters counters
    ) throws IOException {
        // One Xaero region covers four cache regions (512x512 vs 256x256 columns); route
        // tiles into per-cache-region buckets and then take the live or disk path.
        final RegionBuilder[] buckets = new RegionBuilder[4];
        final int[] importedByBucket = new int[4];
        final List<PrefetchedRegion> prefetched = liveDimension
            ? prefetchLiveRegions(plan, region, boundSession)
            : null;
        try (InputStream stream = region.open()) {
            final XaeroRegionReader.Result result = XaeroRegionReader.read(
                stream, region.regionX(), region.regionZ(), (chunkX, chunkZ, tile) -> {
                    final int bucket = bucketIndex(chunkX, chunkZ);
                    if (buckets[bucket] == null) {
                        buckets[bucket] = new RegionBuilder(
                            region.regionX() * 2 + (chunkX >> 4 & 1),
                            region.regionZ() * 2 + (chunkZ >> 4 & 1),
                            liveDimension
                        );
                    }
                    importedByBucket[bucket] += buckets[bucket].addTile(
                        tile, chunkX, chunkZ, boundSession.token(), plan.layer(), baker
                    );
                }
            );
            if (result instanceof XaeroRegionReader.Result.Skipped skip) {
                logger.info("xaero-import: skipped {} ({})", region.path().getFileName(), skip.reason());
                return false;
            }
        }
        counters.imported += sum(importedByBucket);
        if (cancelRequested || !isSessionCurrent(boundSession)) {
            return true;
        }
        if (prefetched != null
            && !awaitLivePrefetch(prefetched, importedByBucket, plan, boundSession)) {
            return true;
        }
        final List<CompletableFuture<Void>> liveFlushes = new ArrayList<>();
        for (final RegionBuilder bucket : buckets) {
            if (bucket == null) {
                continue;
            }
            final int keptChunks;
            if (liveDimension) {
                keptChunks = storeLive(bucket, plan, boundSession, liveFlushes);
            } else {
                keptChunks = storeToDisk(bucket, plan, boundWorldDir, boundSession);
            }
            if (keptChunks < 0) {
                return true;
            }
            if (!awaitLiveFlushes(liveFlushes, plan, boundSession)) {
                return true;
            }
            counters.kept += keptChunks;
        }
        return false;
    }

    private static int sum(final int[] values) {
        int total = 0;
        for (final int value : values) {
            total += value;
        }
        return total;
    }

    /** Which quarter of the Xaero region a chunk falls in: the cache-region offset (0..3). */
    private static int bucketIndex(final int chunkX, final int chunkZ) {
        return (chunkX >> 4 & 1) << 1 | (chunkZ >> 4 & 1);
    }

    /** Loads the disk copies of the cache regions this Xaero region feeds, before any import write. */
    private List<PrefetchedRegion> prefetchLiveRegions(
        final DimensionPlan plan,
        final XaeroRegionFile region,
        final SessionGuard.Session boundSession
    ) {
        final RegionDiskCache disk = regionCaches.ifCurrent(boundSession.token());
        if (disk == null) {
            return null;
        }
        final List<PrefetchedRegion> loads = new ArrayList<>(4);
        final int baseX = region.regionX() * 2;
        final int baseZ = region.regionZ() * 2;
        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                final CompletableFuture<Void> load =
                    disk.awaitRegionLoadedStrict(plan.layer().type(), baseX + dx, baseZ + dz);
                loads.add(new PrefetchedRegion(baseX + dx, baseZ + dz, load));
            }
        }
        return loads;
    }

    /**
     * Read-before-merge barrier for the live dimension, run only on the import worker thread (never
     * the game thread and never the IO executor that performs the loads). Waits for every cache
     * region fed by this Xaero region to merge its disk copy into the live MapWorld before any
     * IMPORTED write is applied, so preloaded and delayed-IO timings converge on the same final
     * state. Polls cancellation/session changes while waiting and fails the import on a disk read
     * error instead of merging on top of an unverified baseline.
     */
    private boolean awaitLivePrefetch(
        final List<PrefetchedRegion> prefetched,
        final int[] importedByBucket,
        final DimensionPlan plan,
        final SessionGuard.Session boundSession
    ) throws IOException {
        for (int i = 0; i < prefetched.size(); i++) {
            if (importedByBucket[i] <= 0) {
                continue;
            }
            final PrefetchedRegion region = prefetched.get(i);
            while (true) {
                if (cancelRequested || !isSessionCurrent(boundSession)) {
                    return false;
                }
                try {
                    region.load().get(PREFETCH_POLL_MILLIS, TimeUnit.MILLISECONDS);
                    break;
                } catch (final TimeoutException ignored) {
                    // Keep polling so cancellation and session switches stop the wait promptly.
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                } catch (final CancellationException | ExecutionException e) {
                    final Throwable cause = e instanceof ExecutionException && e.getCause() != null
                        ? e.getCause() : e;
                    throw new IOException(
                        "could not pre-read cache region r." + region.regionX() + "." + region.regionZ()
                            + " before importing " + plan.dimension(), cause
                    );
                }
            }
        }
        return true;
    }

    /** Live-session path: priority-gated puts, then immediate flush + tile invalidation. Returns -1 if aborted. */
    private int storeLive(
        final RegionBuilder bucket,
        final DimensionPlan plan,
        final SessionGuard.Session boundSession,
        final List<CompletableFuture<Void>> pendingFlushes
    ) {
        final MapWorld world = cancelRequested ? null : mapWorlds.ifCurrent(boundSession.token());
        if (world == null) {
            return -1;
        }
        final List<ChunkSnapshot> snapshots = bucket.snapshots();
        if (snapshots.isEmpty()) {
            return 0;
        }
        final List<ChunkDelta> deltas = new ArrayList<>(snapshots.size());
        int accepted = 0;
        for (final ChunkSnapshot snapshot : snapshots) {
            // Same-priority IMPORTED vs IMPORTED is settled deterministically by the writer: the
            // freshly imported snapshot replaces the preloaded disk copy (or is a no-op when the
            // content is byte-identical, keeping repeat imports at zero merged). Captured sources
            // (REAL_SCAN/REAL_CACHED/REAL_LIVE) outrank IMPORTED and are never displaced.
            if (world.put(plan.layer(), snapshot, SampleSource.IMPORTED)) {
                accepted++;
                deltas.add(ChunkDelta.fullColumn(snapshot.chunkX, snapshot.chunkZ));
            }
        }
        if (accepted > 0) {
            mutations.fireChunksChanged(
                boundSession.token(), boundSession.dimension(), plan.layer(), deltas
            );
        }
        // Always flush non-empty buckets even when accepted == 0: if an earlier import updated
        // memory but failed to write disk, the retry sees identical bytes in memory yet must
        // wait for flushRegionIfDirty to retry/verify persistence instead of reporting DONE.
        final RegionDiskCache disk = regionCaches.ifCurrent(boundSession.token());
        if (disk != null) {
            pendingFlushes.add(
                disk.flushRegionIfDirty(plan.layer().type(), bucket.regionX(), bucket.regionZ())
            );
        }
        return accepted;
    }

    /**
     * Waits for queued live-dimension region flushes to finish before the import may report DONE.
     * Polls cancellation/session changes instead of blocking forever; a persistence failure fails
     * the import with the offending region named in the error.
     */
    private boolean awaitLiveFlushes(
        final List<CompletableFuture<Void>> pendingFlushes,
        final DimensionPlan plan,
        final SessionGuard.Session boundSession
    ) throws IOException {
        for (final CompletableFuture<Void> flush : pendingFlushes) {
            while (true) {
                if (cancelRequested || !isSessionCurrent(boundSession)) {
                    return false;
                }
                try {
                    flush.get(PREFETCH_POLL_MILLIS, TimeUnit.MILLISECONDS);
                    break;
                } catch (final TimeoutException ignored) {
                    // Keep polling so cancellation and session switches stop the wait promptly.
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                } catch (final CancellationException | ExecutionException e) {
                    final Throwable cause = e instanceof ExecutionException && e.getCause() != null
                        ? e.getCause() : e;
                    throw new IOException(
                        "could not persist live cache region for " + plan.dimension() + ": " + cause,
                        cause
                    );
                }
            }
        }
        pendingFlushes.clear();
        return true;
    }

    /** Off-session path: merge into the existing region file, imported chunks fill only unexplored slots. Returns -1 if aborted. */
    private int storeToDisk(
        final RegionBuilder bucket,
        final DimensionPlan plan,
        final Path worldDir,
        final SessionGuard.Session boundSession
    ) throws IOException {
        final RegionFileCodec.RegionData imported = bucket.toRegionData();
        final Path file = worldDir.resolve(plan.dimension().fileName())
            .resolve(plan.layer().cacheId())
            .resolve(String.format("r.%d.%d.cfr", bucket.regionX(), bucket.regionZ()));
        synchronized (RegionFileWriter.lockFor(file)) {
            final RegionFileCodec.RegionData existing = readExisting(file, plan, bucket);
            final RegionFileCodec.RegionData toWrite;
            final int chunksToReport;
            if (existing == null) {
                toWrite = imported;
                chunksToReport = countImportedChunks(imported);
            } else {
                int importedChunks = 0;
                RegionFileCodec.RegionData merged = null;
                final byte[] existingSource = existing.chunkSourceOrdinal();
                final byte[] incomingSource = imported.chunkSourceOrdinal();
                final ChunkShell[] existingShells = existing.chunkShells();
                for (int chunkIndex = 0; chunkIndex < existingSource.length; chunkIndex++) {
                    if (SampleSource.byOrdinal(existingSource[chunkIndex]).isExplored()
                        || SampleSource.byOrdinal(incomingSource[chunkIndex]) != SampleSource.IMPORTED
                        || (existingShells != null && existingShells[chunkIndex] != null)) {
                        continue;
                    }
                    if (merged == null) {
                        merged = existing.copy(System.currentTimeMillis());
                    }
                    RegionFileCodec.copyChunkColumns(
                        imported, merged, chunkIndex % RegionColumns.CHUNKS, chunkIndex / RegionColumns.CHUNKS
                    );
                    importedChunks++;
                }
                if (importedChunks == 0) {
                    return 0;
                }
                toWrite = merged;
                chunksToReport = importedChunks;
            }
            if (cancelRequested || !isSessionCurrent(boundSession)) {
                return -1;
            }
            if (!regionWriter.write(file, toWrite, plan.layer().type().ordinal(), logger)) {
                // Both the new-file and merge branches must surface a failed write instead of
                // reporting 0 merged chunks and finishing as DONE.
                throw new IOException(
                    "failed to write cache region r." + bucket.regionX() + "." + bucket.regionZ()
                        + " (" + file + ")"
                );
            }
            return chunksToReport;
        }
    }

    private static int countImportedChunks(final RegionFileCodec.RegionData data) {
        int count = 0;
        for (final byte source : data.chunkSourceOrdinal()) {
            if (SampleSource.byOrdinal(source) == SampleSource.IMPORTED) {
                count++;
            }
        }
        return count;
    }

    private RegionFileCodec.RegionData readExisting(
        final Path file, final DimensionPlan plan, final RegionBuilder bucket
    ) throws IOException {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            final RegionFileCodec.IsolatedDecodeResult res = RegionFileCodec.decodeWithFrame2Isolation(
                in, bucket.regionX(), bucket.regionZ(), plan.layer().type().ordinal()
            );
            if (res.frame2Corrupt()) {
                logger.warn(
                    "xaero-import: Frame 2 shell data in {} corrupt ({}), preserving Frame 1 columns only",
                    file, res.frame2Error()
                );
            }
            return res.data();
        } catch (final NoSuchFileException missing) {
            // Only a confirmed missing file may be created from scratch; all other IO or decode
            // failures must preserve the existing on-disk region and fail the import.
            return null;
        } catch (final RegionFileCodec.RegionFileException e) {
            throw new IOException("existing region file is unreadable: " + file, e);
        }
    }

    private SessionGuard.Session currentSession() {
        final MapWorld world = mapWorlds.current();
        return world == null ? null : world.session();
    }

    private boolean isSessionCurrent(final SessionGuard.Session boundSession) {
        return mapWorlds.ifCurrent(boundSession.token()) != null;
    }

    /**
     * Column accumulator for one 256x256 cache region, fed by decoded tiles.
     * Chunks that end up with no data contribute nothing to the built region.
     */
    private static final class RegionBuilder {
        private final int regionX;
        private final int regionZ;
        private final boolean liveOnly;
        private final short[] surfaceY;
        private final String[] biomeId;
        private final byte[] fluidDepth;
        private final int[] baseArgb;
        private final int[] xaeroBaseArgb;
        private final int[] tintArgb;
        private final int[] overlayArgb;
        private final int[] xaeroOverlayArgb;
        private final byte[] kind;
        private final byte[] light;
        private final boolean[] chunkPresent;
        private final List<ChunkSnapshot> liveSnapshots;

        RegionBuilder(final int regionX, final int regionZ, final boolean liveOnly) {
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.liveOnly = liveOnly;
            if (liveOnly) {
                this.surfaceY = null;
                this.biomeId = null;
                this.fluidDepth = null;
                this.baseArgb = null;
                this.xaeroBaseArgb = null;
                this.tintArgb = null;
                this.overlayArgb = null;
                this.xaeroOverlayArgb = null;
                this.kind = null;
                this.light = null;
                this.chunkPresent = null;
                this.liveSnapshots = new ArrayList<>();
            } else {
                final int area = RegionColumns.SIZE * RegionColumns.SIZE;
                this.surfaceY = filledShort(ChunkSnapshot.NO_SURFACE);
                this.biomeId = new String[area];
                this.fluidDepth = new byte[area];
                this.baseArgb = new int[area];
                this.xaeroBaseArgb = new int[area];
                this.tintArgb = new int[area];
                this.overlayArgb = new int[area];
                this.xaeroOverlayArgb = new int[area];
                this.kind = new byte[area];
                this.light = new byte[area];
                this.chunkPresent = new boolean[RegionFileCodec.CHUNK_TABLE_ENTRIES];
                this.liveSnapshots = null;
            }
        }

        int regionX() {
            return regionX;
        }

        int regionZ() {
            return regionZ;
        }

        int addTile(final XaeroTileData tile, final int chunkX, final int chunkZ, final long token, final MapLayer layer, final XaeroColumnBaker baker) {
            final ChunkSnapshot snapshot = XaeroSnapshotConverter.toSnapshot(tile, chunkX, chunkZ, token, layer, baker);
            if (liveOnly) {
                liveSnapshots.add(snapshot);
                return 1;
            }
            chunkPresent[(chunkZ & 15) * RegionColumns.CHUNKS + (chunkX & 15)] = true;
            final int baseX = (chunkX & 15) * 16;
            final int baseZ = (chunkZ & 15) * 16;
            for (int z = 0; z < 16; z++) {
                final int from = z * 16;
                final int to = (baseZ + z) * RegionColumns.SIZE + baseX;
                System.arraycopy(snapshot.surfaceY, from, surfaceY, to, 16);
                System.arraycopy(snapshot.biomeId, from, biomeId, to, 16);
                System.arraycopy(snapshot.fluidDepth, from, fluidDepth, to, 16);
                System.arraycopy(snapshot.baseArgb, from, baseArgb, to, 16);
                System.arraycopy(snapshot.xaeroBaseArgb, from, xaeroBaseArgb, to, 16);
                System.arraycopy(snapshot.tintArgb, from, tintArgb, to, 16);
                System.arraycopy(snapshot.overlayArgb, from, overlayArgb, to, 16);
                System.arraycopy(snapshot.xaeroOverlayArgb, from, xaeroOverlayArgb, to, 16);
                System.arraycopy(snapshot.kind, from, kind, to, 16);
                System.arraycopy(snapshot.light, from, light, to, 16);
            }
            return 1;
        }

        List<ChunkSnapshot> snapshots() {
            return liveSnapshots;
        }
        RegionFileCodec.RegionData toRegionData() {
            final byte[] chunkSource = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
            final int[] chunkUpdateSeconds = new int[RegionFileCodec.CHUNK_TABLE_ENTRIES];
            final long[] chunkSourceRevision = new long[RegionFileCodec.CHUNK_TABLE_ENTRIES];
            final int now = (int) (System.currentTimeMillis() / 1000L);
            for (int i = 0; i < chunkSource.length; i++) {
                if (chunkPresent[i]) {
                    chunkSource[i] = (byte) SampleSource.IMPORTED.ordinal();
                    chunkUpdateSeconds[i] = now;
                    chunkSourceRevision[i] = Long.MIN_VALUE;
                }
            }
            return new RegionFileCodec.RegionData(
                regionX, regionZ, System.currentTimeMillis(),
                chunkSource, chunkUpdateSeconds, chunkSourceRevision,
                surfaceY, fluidDepth, kind, biomeId, baseArgb, xaeroBaseArgb,
                tintArgb, overlayArgb, xaeroOverlayArgb, light, null
            );
        }

        private static short[] filledShort(final short value) {
            final short[] array = new short[RegionColumns.SIZE * RegionColumns.SIZE];
            java.util.Arrays.fill(array, value);
            return array;
        }
    }
}
