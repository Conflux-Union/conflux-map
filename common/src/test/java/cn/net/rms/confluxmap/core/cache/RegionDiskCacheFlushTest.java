package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.pyramid.ViewportRegionPrefetch;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * All region-file writes must go through the single IO thread: worker-side
 * callers (backfill scans, terrain import) inline flushes race the IO-thread
 * sweep and session-end flush on the shared tmp path.
 */
class RegionDiskCacheFlushTest {
    private static final long TOKEN = 7L;

    @TempDir
    Path tempDir;

    private MapExecutors executors;
    private MapWorldService mapWorlds;
    private SessionGuard.Session session;
    private final List<Runnable> ioTasks = new ArrayList<>();

    @BeforeEach
    void setUp() {
        executors = new MapExecutors();
        mapWorlds = new MapWorldService();
        session = new SessionGuard.Session(
            TOKEN, new WorldIdentity("local", "flush-test"), DimensionId.OVERWORLD
        );
        mapWorlds.switchSession(session);
    }

    @AfterEach
    void tearDown() {
        executors.shutdown(1_000L);
    }

    @Test
    void flushRegionIfDirtyRunsOnTheIoExecutorNotTheCallerThread() throws Exception {
        final TileService tiles = new TileService(
            mapWorlds, executors, new ConfluxConfig(), new DaylightModel()
        );
        final RegionDiskCache disk = new RegionDiskCache(
            tempDir, session, mapWorlds, ioTasks::add, tiles, LogManager.getLogger("flush-test")
        );
        putChunk(0, 0);

        final Path cfr = cfrFile();

        disk.flushRegionIfDirty(MapLayer.SURFACE.type(), 0, 0);
        assertEquals(1, ioTasks.size(), "the flush is handed to the IO executor");
        assertFalse(Files.exists(cfr), "the caller thread must not have written the file itself");

        ioTasks.get(0).run();
        assertTrue(Files.exists(cfr), "running the IO task writes the region file");
    }

    @Test
    void snapshotIncludesDirtyTerrainAndOtherDimensionsAndIsIndependentOfLiveData() throws Exception {
        final Path root = tempDir.resolve("cache");
        final var logger = LogManager.getLogger("snapshot-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);
        putChunk(0, 0);
        final Path other = Path.of(DimensionId.END.fileName(), MapLayer.END_SURFACE.cacheId(), "r.1.2.cfr");
        final Path file = root.resolve("local/flush-test").resolve(other);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "before");
        Files.writeString(file.resolveSibling("r.1.2.cfr.tmp"), "partial");

        final long first = cache.saveSnapshot(session.world()).join().get(0);
        Files.writeString(file, "after");
        putChunk(1, 0);
        final List<Long> nodes = cache.saveSnapshot(session.world()).join();
        assertEquals(2, nodes.size());
        final MapSnapshots snapshots = new MapSnapshots(root, session.world());
        assertEquals("before", Files.readString(snapshots.at(first).resolve(other)));
        assertFalse(Files.exists(snapshots.at(first).resolve(other).resolveSibling("r.1.2.cfr.tmp")));
        assertTrue(cache.snapshots(new WorldIdentity("local", "another")).join().isEmpty());

        final var archive = new MapWorldService();
        final var archivedTiles = new TileService(archive, executors, new ConfluxConfig(), new DaylightModel());
        final var browser = new RegionCacheService(root, archive, executors, archivedTiles, logger, true);
        browser.browseSnapshot(session, first);
        browser.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertTrue(archive.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));
        assertFalse(archive.current().store(MapLayer.SURFACE).hasRealChunk(1, 0));
        assertTrue(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(1, 0));

        assertEquals(List.of(nodes.get(1)), cache.deleteSnapshot(session.world(), first).join());
        assertFalse(Files.exists(snapshots.at(first)));
        assertEquals("after", Files.readString(snapshots.at(nodes.get(1)).resolve(other)));
        assertEquals("after", Files.readString(file));
    }

    @Test
    void orphanStagingAndDeletingDirectoriesAreCleanedAndNeverListed() throws Exception {
        final Path root = tempDir.resolve("cache");
        final MapSnapshots snapshots = new MapSnapshots(root, session.world());
        final Path snapshotDir = snapshots.at(1).getParent();
        Files.createDirectories(snapshotDir.resolve(".saving-aborted/overworld/surface"));
        Files.createDirectories(snapshotDir.resolve(".deleting-aborted/overworld/surface"));
        Files.writeString(snapshotDir.resolve(".saving-aborted/overworld/surface/r.0.0.cfr"), "partial");
        Files.writeString(snapshotDir.resolve(".deleting-aborted/overworld/surface/r.0.0.cfr"), "old");

        assertEquals(List.of(), snapshots.list());
        assertFalse(Files.exists(snapshotDir.resolve(".saving-aborted")));
        assertFalse(Files.exists(snapshotDir.resolve(".deleting-aborted")));
    }

    @Test
    void missingSourceDirectoryAndSameMillisecondSavesSucceedMonotonically() throws Exception {
        final MapSnapshots snapshots = new MapSnapshots(tempDir.resolve("missing-cache"), session.world());
        final long first = snapshots.save(1_000L);
        final long second = snapshots.save(1_000L);
        assertEquals(1_000L, first);
        assertEquals(1_001L, second);
        assertEquals(List.of(1_000L, 1_001L), snapshots.list());
    }

    @Test
    void snapshotTimestampNeverMovesBackwardWhenWallClockRegresses() throws Exception {
        final MapSnapshots snapshots = new MapSnapshots(tempDir.resolve("missing-cache"), session.world());
        final long first = snapshots.save(2_000L);
        final long second = snapshots.save(1_500L);
        assertEquals(2_000L, first);
        assertEquals(2_001L, second);
        assertEquals(List.of(2_000L, 2_001L), snapshots.list());
    }

    @Test
    void flushForSnapshotMergesDirtyRegionWithoutLoadingOrRewritingUntouchedRegions() throws Exception {
        final Path root = tempDir.resolve("cache-merge");
        final var logger = LogManager.getLogger("snapshot-merge-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);

        // Seed two regions on disk: r.0.0 (chunk 0,0) and untouched r.5.5 (chunk 80,80).
        putChunk(0, 0, session.token());
        putChunk(80, 80, session.token());
        cache.saveSnapshot(session.world()).join();

        // Start a fresh session so neither region is resident in memory, then capture only chunk (1,0) in r.0.0.
        final var nextSession = new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension());
        cache.onSessionChanged(nextSession);
        // Drain the ending session's queued final flush before sampling the untouched file's mtime.
        executors.io().submit(() -> {}).get();
        final Path untouched = root.resolve("local/flush-test")
            .resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId())
            .resolve("r.5.5.cfr");
        final var untouchedTime = Files.getLastModifiedTime(untouched);
        putChunk(1, 0, nextSession.token());

        final List<Long> saved = cache.saveSnapshot(session.world()).join();
        assertEquals(2, saved.size());
        assertNull(
            mapWorlds.current().store(MapLayer.SURFACE).region(5, 5),
            "untouched disk regions must not be loaded into live MapWorld memory during snapshot save"
        );
        assertEquals(
            untouchedTime, Files.getLastModifiedTime(untouched),
            "untouched disk regions must not be rewritten during snapshot save"
        );

        final var archive = new MapWorldService();
        final var archivedTiles = new TileService(archive, executors, new ConfluxConfig(), new DaylightModel());
        final var browser = new RegionCacheService(root, archive, executors, archivedTiles, logger, true);
        browser.browseSnapshot(nextSession, saved.get(1));
        browser.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertTrue(archive.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));
        assertTrue(archive.current().store(MapLayer.SURFACE).hasRealChunk(1, 0));
    }

    @Test
    void snapshotFlushPreservesNewerLiveChunkOverOlderDiskChunk() throws Exception {
        final Path root = tempDir.resolve("cache-live-wins");
        final var logger = LogManager.getLogger("snapshot-live-wins-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);

        // Previous session persisted (0,0) and (2,0) at y=64.
        putChunk(0, 0, session.token(), (short) 64);
        putChunk(2, 0, session.token(), (short) 64);
        cache.saveSnapshot(session.world()).join();

        // New session captures updated terrain at (0,0) with y=95 before disk load finishes.
        final var nextSession = new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension());
        cache.onSessionChanged(nextSession);
        executors.io().submit(() -> {}).get();
        putChunk(0, 0, nextSession.token(), (short) 95);

        final List<Long> saved = cache.saveSnapshot(session.world()).join();
        assertEquals(2, saved.size());

        // Live memory must keep y=95 (not overwritten back to disk y=64).
        assertEquals(
            (short) 95,
            mapWorlds.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(0, 0),
            "saving a snapshot must not overwrite newer live memory with older disk data"
        );

        // Saved snapshot must contain y=95 for (0,0) AND preserve untouched disk chunk (2,0) at y=64.
        final var archive = new MapWorldService();
        final var archivedTiles = new TileService(archive, executors, new ConfluxConfig(), new DaylightModel());
        final var browser = new RegionCacheService(root, archive, executors, archivedTiles, logger, true);
        browser.browseSnapshot(nextSession, saved.get(1));
        browser.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertEquals((short) 95, archive.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(0, 0));
        assertEquals((short) 64, archive.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(32, 0));
    }

    @Test
    void snapshotFlushPersistsDirtyRegionEvenIfSessionRotatesWhileIoBlocked() throws Exception {
        final Path root = tempDir.resolve("cache-rotate-race");
        final var logger = LogManager.getLogger("snapshot-rotate-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);
        putChunk(0, 0, session.token(), (short) 80);

        final CountDownLatch ioStarted = new CountDownLatch(1);
        final CountDownLatch releaseIo = new CountDownLatch(1);
        executors.io().execute(() -> {
            ioStarted.countDown();
            try {
                releaseIo.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(ioStarted.await(5, TimeUnit.SECONDS));

        // Queue snapshot save while IO is blocked, then rotate to Nether before IO runs.
        final var future = cache.saveSnapshot(session.world());
        cache.onSessionChanged(new SessionGuard.Session(TOKEN + 1, session.world(), DimensionId.NETHER));
        releaseIo.countDown();

        final List<Long> saved = future.join();
        assertEquals(1, saved.size());
        final Path savedRegion = new MapSnapshots(root, session.world()).at(saved.get(0))
            .resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId())
            .resolve("r.0.0.cfr");
        assertTrue(Files.isRegularFile(savedRegion), "snapshot must contain the dirty region even after session rotation");
    }

    @Test
    void sessionEndFlushPreservesDiskChunkEvenIfQueuedLoadWasSkippedBySessionRotation() throws Exception {
        final Path root = tempDir.resolve("cache-skipped-load");
        final var logger = LogManager.getLogger("skipped-load-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);

        // First session persists chunk (0,0) at y=64.
        putChunk(0, 0, session.token(), (short) 64);
        cache.onSessionChanged(new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension()));
        executors.io().submit(() -> {}).get();

        // Second session captures chunk (1,0) at y=90, blocks IO, queues region load, then rotates session.
        final var second = new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension());
        putChunk(1, 0, second.token(), (short) 90);
        final CountDownLatch ioStarted = new CountDownLatch(1);
        final CountDownLatch releaseIo = new CountDownLatch(1);
        executors.io().execute(() -> {
            ioStarted.countDown();
            try {
                releaseIo.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(ioStarted.await(5, TimeUnit.SECONDS));
        cache.current().ensureRegionLoaded(MapLayer.SURFACE.type(), 0, 0);
        // Session rotates before drainRegionLoads runs: loadRegion sees stale token and skips merging (0,0),
        // yet flushAllOnSessionEnd runs right after and must still preserve (0,0) from disk.
        cache.onSessionChanged(new SessionGuard.Session(TOKEN + 2, session.world(), DimensionId.NETHER));
        releaseIo.countDown();
        executors.io().submit(() -> {}).get();

        final var verifyWorlds = new MapWorldService();
        final var verifyTiles = new TileService(verifyWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var verifyCache = new RegionCacheService(root, verifyWorlds, executors, verifyTiles, logger, true);
        verifyCache.onSessionChanged(new SessionGuard.Session(TOKEN + 3, session.world(), DimensionId.OVERWORLD));
        verifyCache.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertEquals((short) 64, verifyWorlds.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(0, 0));
        assertEquals((short) 90, verifyWorlds.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(16, 0));
    }

    @Test
    void flushMergeDoesNotLetLowerPriorityImportedChunkOverwriteDiskRealLiveChunk() throws Exception {
        final Path root = tempDir.resolve("cache-priority-merge");
        final var logger = LogManager.getLogger("priority-merge-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);

        // Persist REAL_LIVE chunk (0,0) at y=100.
        putChunk(0, 0, session.token(), (short) 100, SampleSource.REAL_LIVE);
        cache.onSessionChanged(new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension()));
        executors.io().submit(() -> {}).get();

        // Next session writes lower-priority IMPORTED chunk (0,0) at y=50 before disk load runs.
        putChunk(0, 0, TOKEN + 1, (short) 50, SampleSource.IMPORTED);
        final List<Long> saved = cache.saveSnapshot(session.world()).join();
        assertEquals(1, saved.size());

        final var archive = new MapWorldService();
        final var archivedTiles = new TileService(archive, executors, new ConfluxConfig(), new DaylightModel());
        final var browser = new RegionCacheService(root, archive, executors, archivedTiles, logger, true);
        browser.browseSnapshot(new SessionGuard.Session(TOKEN + 2, session.world(), session.dimension()), saved.get(0));
        browser.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertEquals(
            (short) 100,
            archive.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(0, 0),
            "lower-priority IMPORTED chunk must not overwrite higher-priority REAL_LIVE chunk on disk"
        );
    }

    @Test
    void sameWorldSessionChangeClearsQueuedTileUploadsSoPendingWorkReturnsFalse() throws Exception {
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        tiles.onSessionChanged(session);
        putChunk(0, 0, session.token(), (short) 70);
        tiles.markRegionsStored(
            session.token(), session.dimension(), MapLayer.SURFACE, List.of(new TileService.RegionUnit(0, 0))
        );
        tiles.requestTile(new cn.net.rms.confluxmap.core.model.TileKey(
            session.world(), session.dimension(), MapLayer.SURFACE.cacheId(), 0, 0, 0
        ));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!tiles.hasPendingWork() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        // Wait briefly for the worker to publish an un-drained upload into UploadMailbox.
        Thread.sleep(50);

        // Rotate to a new session token in the SAME world (timeline snapshot switch).
        tiles.onSessionChanged(new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension()));
        assertFalse(
            tiles.hasPendingWork(),
            "same-world session switch must clear stale uploadQueued flags so timeline playback never stalls"
        );
    }

    @Test
    void snapshotSaveFailsAndPreservesRegionFileWhenExistingDiskFileCannotBeDecoded() throws Exception {
        final Path root = tempDir.resolve("cache-corrupt");
        final var logger = LogManager.getLogger("snapshot-corrupt-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);
        putChunk(0, 0, session.token(), (short) 64);
        final long first = cache.saveSnapshot(session.world()).join().get(0);

        final var nextSession = new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension());
        cache.onSessionChanged(nextSession);
        executors.io().submit(() -> {}).get();
        final Path region = liveRegion(root, 0, 0);
        final byte[] corrupt = "corrupt region bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(region, corrupt);
        putChunk(1, 0, nextSession.token(), (short) 95);

        assertThrows(CompletionException.class, () -> cache.saveSnapshot(session.world()).join());
        assertArrayEquals(corrupt, Files.readAllBytes(region), "failed merge must not overwrite the existing file");
        assertEquals(
            List.of(first), cache.snapshots(session.world()).join(),
            "a failed snapshot save must not publish a new snapshot"
        );
    }

    @Test
    void snapshotSaveRetriesDirtyRegionAfterDiskReadRecoversAndPreservesOldAndNewChunks() throws Exception {
        final Path root = tempDir.resolve("cache-corrupt-retry");
        final var logger = LogManager.getLogger("snapshot-corrupt-retry-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);
        putChunk(0, 0, session.token(), (short) 64);
        final long first = cache.saveSnapshot(session.world()).join().get(0);

        final var nextSession = new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension());
        cache.onSessionChanged(nextSession);
        executors.io().submit(() -> {}).get();
        final Path region = liveRegion(root, 0, 0);
        final byte[] valid = Files.readAllBytes(region);
        Files.write(region, "corrupt region bytes".getBytes(StandardCharsets.UTF_8));
        putChunk(1, 0, nextSession.token(), (short) 95);

        assertThrows(CompletionException.class, () -> cache.saveSnapshot(session.world()).join());
        Files.write(region, valid);

        final List<Long> saved = cache.saveSnapshot(session.world()).join();
        assertEquals(2, saved.size());
        assertTrue(saved.contains(first));

        final var archive = new MapWorldService();
        final var archivedTiles = new TileService(archive, executors, new ConfluxConfig(), new DaylightModel());
        final var browser = new RegionCacheService(root, archive, executors, archivedTiles, logger, true);
        browser.browseSnapshot(
            new SessionGuard.Session(TOKEN + 2, session.world(), session.dimension()), saved.get(1)
        );
        browser.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertTrue(archive.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));
        assertTrue(archive.current().store(MapLayer.SURFACE).hasRealChunk(1, 0));
        assertEquals((short) 64, archive.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(0, 0));
        assertEquals((short) 95, archive.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(16, 0));
    }

    @Test
    void snapshotFlushRefusesToOverwriteExistingRegionWhenReadThrowsIoException() throws Exception {
        final var logger = LogManager.getLogger("io-failure-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final Path worldDir = tempDir.resolve("cache-io");
        final AtomicBoolean failRead = new AtomicBoolean();
        final RegionDiskCache disk = new RegionDiskCache(
            session, worldDir, mapWorlds, executors.io(), tiles, logger, false, false,
            file -> {
                if (failRead.get()) {
                    throw new IOException("simulated region read failure: " + file);
                }
                return Files.newInputStream(file);
            }
        );
        putChunk(0, 0, session.token(), (short) 64);
        disk.flushForSnapshot(mapWorlds.current());
        final Path region = worldDir.resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId())
            .resolve("r.0.0.cfr");
        final byte[] before = Files.readAllBytes(region);

        putChunk(1, 0, session.token(), (short) 95);
        failRead.set(true);
        assertThrows(IOException.class, () -> disk.flushForSnapshot(mapWorlds.current()));
        assertArrayEquals(before, Files.readAllBytes(region), "failed merge must not overwrite the existing file");

        disk.sweepForTest(100, 100);
        assertTrue(
            mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0)
                && mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(1, 0),
            "a region whose flush failed must not be evicted as if it were persisted"
        );

        failRead.set(false);
        disk.flushForSnapshot(mapWorlds.current());
        try (InputStream in = Files.newInputStream(region)) {
            final RegionFileCodec.RegionData data =
                RegionFileCodec.decode(in, 0, 0, MapLayer.SURFACE.type().ordinal());
            assertEquals(SampleSource.REAL_LIVE, SampleSource.byOrdinal(data.chunkSourceOrdinal()[0]));
            assertEquals(SampleSource.REAL_LIVE, SampleSource.byOrdinal(data.chunkSourceOrdinal()[1]));
            assertEquals((short) 64, data.surfaceY()[0]);
            assertEquals((short) 95, data.surfaceY()[16]);
        }
    }

    private Path liveRegion(final Path root, final int regionX, final int regionZ) {
        return root.resolve("local/flush-test")
            .resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId())
            .resolve(String.format("r.%d.%d.cfr", regionX, regionZ));
    }

    private void putChunk(final int chunkX, final int chunkZ) {
        putChunk(chunkX, chunkZ, TOKEN, (short) 64);
    }

    private void putChunk(final int chunkX, final int chunkZ, final long sessionToken) {
        putChunk(chunkX, chunkZ, sessionToken, (short) 64);
    }

    private void putChunk(final int chunkX, final int chunkZ, final long sessionToken, final short height) {
        putChunk(chunkX, chunkZ, sessionToken, height, SampleSource.REAL_LIVE);
    }

    private void putChunk(
        final int chunkX,
        final int chunkZ,
        final long sessionToken,
        final short height,
        final SampleSource source
    ) {
        putChunk(chunkX, chunkZ, sessionToken, height, source, 5L);
    }

    private void putChunk(
        final int chunkX,
        final int chunkZ,
        final long sessionToken,
        final short height,
        final SampleSource source,
        final long sourceRevision
    ) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, height);
        final String[] biomeId = new String[ChunkSnapshot.COLUMNS];
        Arrays.fill(biomeId, "minecraft:plains");
        final int[] color = new int[ChunkSnapshot.COLUMNS];
        Arrays.fill(color, 0xFF223344);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        mapWorlds.current().put(
            MapLayer.SURFACE,
            new ChunkSnapshot(chunkX, chunkZ, sessionToken, sourceRevision,
                surfaceY, biomeId, new byte[ChunkSnapshot.COLUMNS],
                color, color, new int[ChunkSnapshot.COLUMNS], kind,
                new byte[ChunkSnapshot.COLUMNS]),
            source
        );
    }

    private Path cfrFile() {
        return WorldStorageMigration.directory(tempDir, session.world(),
                LogManager.getLogger("flush-test"))
            .resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId())
            .resolve("r.0.0.cfr");
    }


    @Test
    void prefetchRetriesFailedRegionAfterSweepWithOneExtraRead() throws Exception {
        final var logger = LogManager.getLogger("prefetch-retry-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final Path worldDir = tempDir.resolve("prefetch-retry");
        final Path region = worldDir.resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId()).resolve("r.0.0.cfr");
        Files.createDirectories(region.getParent());
        final byte[] source = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        source[0] = (byte) SampleSource.REAL_CACHED.ordinal();
        final short[] surfaceY = new short[RegionFileCodec.COLUMN_COUNT];
        final byte[] kind = new byte[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        final RegionFileCodec.RegionData data = new RegionFileCodec.RegionData(
            0, 0, 1L, source, new int[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            new long[RegionFileCodec.CHUNK_TABLE_ENTRIES], surfaceY,
            new byte[RegionFileCodec.COLUMN_COUNT], kind,
            new String[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT], new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT], new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT], new byte[RegionFileCodec.COLUMN_COUNT]
        );
        try (var out = Files.newOutputStream(region)) {
            RegionFileCodec.encode(out, MapLayer.Type.SURFACE.ordinal(), data);
        }
        final AtomicBoolean failRead = new AtomicBoolean(true);
        final AtomicInteger reads = new AtomicInteger();
        final RegionDiskCache cache = new RegionDiskCache(
            session, worldDir, mapWorlds, executors.io(), tiles, logger, true, false,
            file -> {
                reads.incrementAndGet();
                if (failRead.get()) {
                    throw new IOException("simulated first prefetch read failure");
                }
                return Files.newInputStream(file);
            }
        );
        final ViewportRegionPrefetch prefetch = new ViewportRegionPrefetch(() -> cache);
        final ViewportRegionPrefetch.LayerViewportRect viewport =
            new ViewportRegionPrefetch.LayerViewportRect(
                MapLayer.Type.SURFACE, 1, 0, 0, 0, 0
            );

        prefetch.offer(viewport);
        executors.io().submit(() -> { }).get();
        assertEquals(1, reads.get());
        assertFalse(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));

        failRead.set(false);
        cache.sweepForTest(0, 0);
        prefetch.offer(viewport);
        executors.io().submit(() -> { }).get();

        assertTrue(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));
        assertEquals(2, reads.get(), "the same viewport must cause exactly one retry read");
    }
    @Test
    void ordinaryLoadFailureIsRetriedAfterSweepAndRecoversInTheSameCache() throws Exception {
        final var logger = LogManager.getLogger("load-region-retry-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final Path worldDir = tempDir.resolve("load-region-retry");
        final Path region = worldDir.resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId()).resolve("r.0.0.cfr");
        Files.createDirectories(region.getParent());
        final byte[] source = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        source[0] = (byte) SampleSource.REAL_CACHED.ordinal();
        final short[] surfaceY = new short[RegionFileCodec.COLUMN_COUNT];
        final byte[] kind = new byte[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        final RegionFileCodec.RegionData data = new RegionFileCodec.RegionData(
            0, 0, 1L, source, new int[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            new long[RegionFileCodec.CHUNK_TABLE_ENTRIES], surfaceY,
            new byte[RegionFileCodec.COLUMN_COUNT], kind,
            new String[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT], new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT], new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT], new byte[RegionFileCodec.COLUMN_COUNT]
        );
        try (var out = Files.newOutputStream(region)) {
            RegionFileCodec.encode(out, MapLayer.Type.SURFACE.ordinal(), data);
        }
        final AtomicBoolean failRead = new AtomicBoolean(true);
        final RegionDiskCache cache = new RegionDiskCache(
            session, worldDir, mapWorlds, executors.io(), tiles, logger, true, false,
            file -> {
                if (failRead.get()) {
                    throw new IOException("simulated first load failure");
                }
                return Files.newInputStream(file);
            }
        );

        cache.awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertFalse(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));

        failRead.set(false);
        cache.sweepForTest(0, 0);
        cache.awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertTrue(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0),
            "a later load attempt after the sweep must succeed in the same cache instance");
    }

    @Test
    void loadRegionDoesNotQuarantineOnOrdinaryIoFailureButQuarantinesCorruptFile() throws Exception {
        final var logger = LogManager.getLogger("load-region-io-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final Path worldDir = tempDir.resolve("load-region-io");
        final Path region = worldDir.resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId()).resolve("r.0.0.cfr");
        Files.createDirectories(region.getParent());
        final byte[] bytes = "not a region yet".getBytes(StandardCharsets.UTF_8);
        Files.write(region, bytes);
        final AtomicBoolean failRead = new AtomicBoolean(true);
        final RegionDiskCache ioFailCache = new RegionDiskCache(
            session, worldDir, mapWorlds, executors.io(), tiles, logger, true, false,
            file -> {
                if (failRead.get()) {
                    throw new IOException("simulated load IO failure");
                }
                return Files.newInputStream(file);
            }
        );

        ioFailCache.awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();

        assertArrayEquals(bytes, Files.readAllBytes(region));
        assertFalse(Files.exists(region.resolveSibling("r.0.0.cfr.bad")),
            "ordinary IO failure must not quarantine and move the region file");

        final Path corrupt = worldDir.resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId()).resolve("r.0.1.cfr");
        Files.write(corrupt, bytes);
        final RegionDiskCache corruptCache = new RegionDiskCache(
            session, worldDir, mapWorlds, executors.io(), tiles, logger, true, false, Files::newInputStream
        );
        corruptCache.awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 1).join();
        assertTrue(Files.exists(corrupt.resolveSibling("r.0.1.cfr.bad")),
            "a genuinely corrupt region file is quarantined");
    }

    @Test
    void readOnlyBrowserEvictsOffscreenRegionsWithoutWritingSnapshotAndReloadsOnReturn() throws Exception {
        final Path root = tempDir.resolve("cache-readonly-evict");
        final var logger = LogManager.getLogger("readonly-evict-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);

        // Save a snapshot containing two distant regions: (0,0) and (20,0).
        putChunk(0, 0, session.token(), (short) 64);
        putChunk(320, 0, session.token(), (short) 88);
        final long snapshotTs = cache.saveSnapshot(session.world()).join().get(0);
        final Path snapshotDir = new MapSnapshots(root, session.world()).at(snapshotTs);
        final Path snapRegion0 = snapshotDir.resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId()).resolve("r.0.0.cfr");
        final Path snapRegion20 = snapshotDir.resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId()).resolve("r.20.0.cfr");
        final byte[] bytes0Before = Files.readAllBytes(snapRegion0);
        final byte[] bytes20Before = Files.readAllBytes(snapRegion20);
        final var fixedMtime = java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000L);
        Files.setLastModifiedTime(snapRegion0, fixedMtime);
        Files.setLastModifiedTime(snapRegion20, fixedMtime);

        final var archive = new MapWorldService();
        final var archivedTiles = new TileService(archive, executors, new ConfluxConfig(), new DaylightModel());
        final var browser = new RegionCacheService(root, archive, executors, archivedTiles, logger, true);
        browser.browseSnapshot(new SessionGuard.Session(TOKEN + 1, session.world(), DimensionId.OVERWORLD), snapshotTs);
        browser.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        browser.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 20, 0).join();
        archivedTiles.setViewport(MapLayer.SURFACE, 0, 20, 20, 0, 0);
        final long epochBefore = browser.current().evictionEpoch();
        browser.current().sweepForTest(20, 0);
        assertNull(archive.current().store(MapLayer.SURFACE).region(0, 0));
        assertTrue(archive.current().store(MapLayer.SURFACE).hasRealChunk(320, 0));
        assertTrue(browser.current().evictionEpoch() > epochBefore);
        assertEquals(fixedMtime, Files.getLastModifiedTime(snapRegion0));
        assertEquals(fixedMtime, Files.getLastModifiedTime(snapRegion20));
        assertArrayEquals(bytes0Before, Files.readAllBytes(snapRegion0));
        assertArrayEquals(bytes20Before, Files.readAllBytes(snapRegion20));

        archivedTiles.setViewport(MapLayer.SURFACE, 0, 0, 0, 0, 0);
        browser.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        assertEquals((short) 64, archive.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(0, 0));
    }

    @Test
    void midBackfillDimensionSwitchPreservesUnmergedDiskChunksOnSessionEndFlush() throws Exception {
        final Path root = tempDir.resolve("cache-mid-backfill-switch");
        final var logger = LogManager.getLogger("mid-backfill-switch-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);

        // Session 1 persists three chunks (0,0), (1,0), (2,0) into r.0.0.cfr.
        putChunk(0, 0, session.token(), (short) 60);
        putChunk(1, 0, session.token(), (short) 61);
        putChunk(2, 0, session.token(), (short) 62);
        final var session2 = new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension());
        cache.onSessionChanged(session2);
        executors.io().submit(() -> {}).get();

        // Session 2 captures live chunk (3,0) so RegionColumns(0,0) exists in memory.
        putChunk(3, 0, session2.token(), (short) 93);
        final var region = mapWorlds.current().store(MapLayer.SURFACE).region(0, 0);

        final CountDownLatch switchQueued = new CountDownLatch(1);
        final Thread switcher = new Thread(() -> {
            switchQueued.countDown();
            cache.onSessionChanged(new SessionGuard.Session(TOKEN + 2, session.world(), DimensionId.NETHER));
        }, "mid-backfill-dimension-switcher");

        // Hold the RegionColumns monitor so loadRegion passes mapWorlds.ifCurrent(token) and parks
        // inside the first chunk's putChunkFromDisk while holding MapWorld.lifecycle.readLock().
        synchronized (region) {
            cache.current().ensureRegionLoaded(MapLayer.SURFACE.type(), 0, 0);
            // The switch must land inside the chunk loop, so wait for the IO thread to park.
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            boolean ioBlocked = false;
            while (!ioBlocked && System.nanoTime() < deadline) {
                ioBlocked = Thread.getAllStackTraces().entrySet().stream().anyMatch(entry ->
                    entry.getKey().getName().startsWith("ConfluxMap-IO")
                        && entry.getKey().getState() == Thread.State.BLOCKED
                );
                if (!ioBlocked) {
                    Thread.sleep(5L);
                }
            }
            assertTrue(ioBlocked, "the IO thread must be blocked on the region monitor before the switch");
            // Start the dimension switch thread so it queues on MapWorld.lifecycle.writeLock().
            switcher.start();
            assertTrue(switchQueued.await(5, TimeUnit.SECONDS));
            final long switchDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (switcher.getState() != Thread.State.WAITING && System.nanoTime() < switchDeadline) {
                Thread.sleep(5L);
            }
        }
        switcher.join(5_000L);
        assertFalse(switcher.isAlive(), "dimension switch must complete once region lock is released");
        executors.io().submit(() -> {}).get();

        // Re-read r.0.0.cfr from disk: all three original chunks plus live (3,0) must survive.
        final Path regionFile = liveRegion(root, 0, 0);
        try (InputStream in = Files.newInputStream(regionFile)) {
            final RegionFileCodec.RegionData data =
                RegionFileCodec.decode(in, 0, 0, MapLayer.SURFACE.type().ordinal());
            assertEquals(SampleSource.REAL_LIVE, SampleSource.byOrdinal(data.chunkSourceOrdinal()[0]), "chunk (0,0)");
            assertEquals(SampleSource.REAL_LIVE, SampleSource.byOrdinal(data.chunkSourceOrdinal()[1]), "chunk (1,0)");
            assertEquals(SampleSource.REAL_LIVE, SampleSource.byOrdinal(data.chunkSourceOrdinal()[2]), "chunk (2,0)");
            assertEquals(SampleSource.REAL_LIVE, SampleSource.byOrdinal(data.chunkSourceOrdinal()[3]), "chunk (3,0)");
            assertEquals((short) 60, data.surfaceY()[0]);
            assertEquals((short) 61, data.surfaceY()[16]);
            assertEquals((short) 62, data.surfaceY()[32]);
            assertEquals((short) 93, data.surfaceY()[48]);
        }
    }

    @Test
    void diskBackfillPreservesFreshRealLiveAcrossArrivalOrdersAndRevisions() throws Exception {
        final Path root = tempDir.resolve("cache-backfill-admission");
        final var logger = LogManager.getLogger("backfill-admission-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);

        // Persist four REAL_LIVE chunks on disk:
        // (0,0): legacy no-revision (Long.MIN_VALUE), y=64
        // (1,0): revision 100, y=64
        // (2,0): revision 200, y=80
        // (3,0): untouched by live capture, y=64
        putChunk(0, 0, session.token(), (short) 64, SampleSource.REAL_LIVE, Long.MIN_VALUE);
        putChunk(1, 0, session.token(), (short) 64, SampleSource.REAL_LIVE, 100L);
        putChunk(2, 0, session.token(), (short) 80, SampleSource.REAL_LIVE, 200L);
        putChunk(3, 0, session.token(), (short) 64, SampleSource.REAL_LIVE, 100L);
        final var session2 = new SessionGuard.Session(TOKEN + 1, session.world(), session.dimension());
        cache.onSessionChanged(session2);
        executors.io().submit(() -> {}).get();

        // Order A: live writes arrive BEFORE disk backfill completes.
        // (0,0): fresh REAL_LIVE without revision -> must beat legacy disk REAL_LIVE
        // (1,0): fresh REAL_LIVE with revision 150 -> must beat older disk revision 100
        // (2,0): lower revision than disk (100 vs 200), as after a world rollback -> must still win
        // (3,0): lower-priority IMPORTED -> higher-priority disk REAL_LIVE should win
        putChunk(0, 0, session2.token(), (short) 95, SampleSource.REAL_LIVE, Long.MIN_VALUE);
        putChunk(1, 0, session2.token(), (short) 96, SampleSource.REAL_LIVE, 150L);
        putChunk(2, 0, session2.token(), (short) 50, SampleSource.REAL_LIVE, 100L);
        putChunk(3, 0, session2.token(), (short) 40, SampleSource.IMPORTED, 300L);

        cache.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();

        final var region = mapWorlds.current().store(MapLayer.SURFACE).region(0, 0);
        assertEquals((short) 95, region.surfaceYAt(0, 0), "legacy disk REAL_LIVE must not overwrite fresh live sample");
        assertEquals((short) 96, region.surfaceYAt(16, 0), "older disk revision must not overwrite newer live revision");
        assertEquals((short) 50, region.surfaceYAt(32, 0),
            "a newer disk revision must not replace the live session's same-priority chunk");
        assertEquals((short) 64, region.surfaceYAt(48, 0), "higher-priority disk REAL_LIVE must beat lower-priority IMPORTED");
        assertEquals(SampleSource.REAL_LIVE, region.chunkSource(3, 0));

        // Order B: next session, the flushed region loads FIRST, then live capture refreshes it.
        final var session3 = new SessionGuard.Session(TOKEN + 2, session.world(), session.dimension());
        cache.onSessionChanged(session3);
        executors.io().submit(() -> {}).get();
        cache.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
        final var reloaded = mapWorlds.current().store(MapLayer.SURFACE).region(0, 0);
        assertEquals((short) 95, reloaded.surfaceYAt(0, 0),
            "next session must reload the live capture over legacy disk data");
        assertEquals((short) 96, reloaded.surfaceYAt(16, 0),
            "next session must reload the live capture over the older disk revision");
        assertEquals((short) 50, reloaded.surfaceYAt(32, 0),
            "next session must reload the live capture over the newer disk revision");
        putChunk(0, 0, session3.token(), (short) 110, SampleSource.REAL_LIVE, Long.MIN_VALUE);
        assertEquals((short) 110, mapWorlds.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(0, 0),
            "live capture must still refresh same-priority REAL_LIVE after disk load");
    }

    @Test
    void flushForSnapshotAndSaveSnapshotRejectSessionTokenMismatch() throws Exception {
        final Path root = tempDir.resolve("cache-token-mismatch");
        final var logger = LogManager.getLogger("token-mismatch-test");
        final var tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), new DaylightModel());
        final var cache = new RegionCacheService(root, mapWorlds, executors, tiles, logger);
        cache.onSessionChanged(session);
        putChunk(0, 0, session.token(), (short) 70);

        final RegionDiskCache disk = cache.current();
        assertThrows(IOException.class, () -> disk.flushForSnapshot(null),
            "flushForSnapshot(null) must fail instead of silently succeeding");

        // Rotate MapWorldService directly to simulate a token mismatch between cache and live MapWorld.
        final var rotated = new SessionGuard.Session(TOKEN + 1, session.world(), DimensionId.OVERWORLD);
        mapWorlds.switchSession(rotated);
        putChunk(0, 0, rotated.token(), (short) 88);

        assertThrows(IOException.class, () -> disk.flushForSnapshot(mapWorlds.current()),
            "flushForSnapshot with mismatched session token must fail instead of silently succeeding");
        assertThrows(CompletionException.class, () -> cache.saveSnapshot(session.world()).join(),
            "saveSnapshot must fail when live MapWorld token does not match RegionDiskCache token");
        assertTrue(cache.snapshots(session.world()).join().isEmpty(),
            "failed snapshot save due to token mismatch must not publish a snapshot");
    }
}
