package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
        mapWorlds.current().put(MapLayer.SURFACE, snapshot(0, 0, TOKEN, (short) 64), SampleSource.REAL_CACHED);

        final Path cfr = cfrFile();

        disk.flushRegionIfDirty(MapLayer.SURFACE.type(), 0, 0);
        assertEquals(1, ioTasks.size(), "the flush is handed to the IO executor");
        assertFalse(Files.exists(cfr), "the caller thread must not have written the file itself");

        ioTasks.get(0).run();
        assertTrue(Files.exists(cfr), "running the IO task writes the region file");
    }

    @Test
    void exportSnapshotsRoundTripWithoutPersistingCaves() throws Exception {
        final TileService tiles = new TileService(
            mapWorlds, executors, new ConfluxConfig(), new DaylightModel()
        );
        final RegionDiskCache disk = new RegionDiskCache(
            tempDir, session, mapWorlds, Runnable::run, tiles, LogManager.getLogger("snapshot-test")
        );
        final var world = mapWorlds.current();
        for (final MapLayer layer : List.of(
            MapLayer.CAVE_AUTO, MapLayer.caveSlice(-32), MapLayer.NETHER_CURRENT, MapLayer.netherSlice(-16)
        )) {
            assertTrue(world.put(layer, snapshot(-16, -32, TOKEN, (short) -40), SampleSource.REAL_LIVE));
            final var region = world.store(layer).region(-1, -2);
            final int version = region.version();
            final byte[] bytes = RegionDiskCache.encodeSnapshot(region, layer.type());
            assertEquals(version, region.version());
            final var decoded = RegionFileCodec.decode(
                new ByteArrayInputStream(bytes), -1, -2, layer.type().ordinal()
            );
            assertEquals(-40, decoded.surfaceY()[0]);
            assertEquals("minecraft:plains", decoded.biomeId()[0]);
            assertEquals(0xFF223344, decoded.baseArgb()[0]);
            assertEquals(SampleSource.REAL_LIVE.ordinal(), decoded.chunkSourceOrdinal()[0]);
            assertEquals(5L, decoded.chunkSourceRevision()[0]);
        }
        disk.checkpoint(world).join();
        disk.sweepForTest(0, 0);
        disk.flushAllOnSessionEnd(world);
        try (var paths = Files.walk(tempDir)) {
            assertFalse(paths.anyMatch(file -> file.getFileName().toString().endsWith(".cfr")));
        }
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
        mapWorlds.current().put(MapLayer.SURFACE, snapshot(chunkX, chunkZ, sessionToken, height), source);
    }

    private static ChunkSnapshot snapshot(final int chunkX, final int chunkZ, final long sessionToken, final short height) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, height);
        final String[] biomeId = new String[ChunkSnapshot.COLUMNS];
        Arrays.fill(biomeId, "minecraft:plains");
        final int[] color = new int[ChunkSnapshot.COLUMNS];
        Arrays.fill(color, 0xFF223344);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        return new ChunkSnapshot(chunkX, chunkZ, sessionToken, 5L,
            surfaceY, biomeId, new byte[ChunkSnapshot.COLUMNS],
            color, color, new int[ChunkSnapshot.COLUMNS], kind,
            new byte[ChunkSnapshot.COLUMNS]);
    }

    private Path cfrFile() {
        return WorldStorageMigration.directory(tempDir, session.world(),
                LogManager.getLogger("flush-test"))
            .resolve(DimensionId.OVERWORLD.fileName())
            .resolve(MapLayer.SURFACE.cacheId())
            .resolve("r.0.0.cfr");
    }
}
