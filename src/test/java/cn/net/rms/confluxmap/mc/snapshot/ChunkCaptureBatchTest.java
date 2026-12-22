package cn.net.rms.confluxmap.mc.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChunkCaptureBatchTest {
    @Test
    void oneCaptureBatchInvalidatesItsSharedParentOnce() throws InterruptedException {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(
                1L, new WorldIdentity("local", "capture-batch"), DimensionId.OVERWORLD
            );
            final MapWorldService worlds = new MapWorldService();
            worlds.switchSession(session);
            final TileService tiles = new TileService(
                worlds, executors, new ConfluxConfig(), new DaylightModel()
            );
            final WorldMutationBus mutations = new WorldMutationBus();
            mutations.subscribe(tiles);
            final ChunkCaptureService captures = new ChunkCaptureService(
                null, null, new ConfluxConfig(), worlds, executors, mutations, null,
                () -> 0, null, null, null, null
            );
            final TileKey parent = new TileKey(
                session.world(), session.dimension(), MapLayer.CAVE_AUTO.cacheId(), 4, 0, 0
            );
            tiles.setViewport(MapLayer.CAVE_AUTO, 4, 0, 0, 0, 0);
            tiles.requestTile(parent);
            drainOne(tiles, parent);

            captures.storeSnapshotsForTest(
                List.of(snapshot(8, 8), snapshot(9, 8)),
                MapLayer.CAVE_AUTO
            );

            drainOne(tiles, parent);
            assertTrue(tiles.isIdleForTest());
            assertEquals(2, captures.storedSnapshotCount());
        } finally {
            executors.shutdown(1_000L);
        }
    }

    private static ChunkSnapshot snapshot(final int chunkX, final int chunkZ) {
        return snapshot(chunkX, chunkZ, 1L, (short) 0);
    }

    private static ChunkSnapshot snapshot(
        final int chunkX, final int chunkZ, final long sessionToken, final short height
    ) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, height);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        return new ChunkSnapshot(
            chunkX,
            chunkZ,
            sessionToken,
            surfaceY,
            new String[ChunkSnapshot.COLUMNS],
            new byte[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            new int[ChunkSnapshot.COLUMNS],
            kind,
            new byte[ChunkSnapshot.COLUMNS]
        );
    }

    @Test
    void liveCaptureBeforeDiskBackfillIsNotOverwrittenByOlderDiskTerrain(@TempDir final Path tempDir)
        throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final WorldIdentity world = new WorldIdentity("local", "capture-backfill-race");
            final MapWorldService worlds = new MapWorldService();
            final ViewportPinRegistry viewportPins = new ViewportPinRegistry();
            final WorldMutationBus mutations = new WorldMutationBus();
            final TileService tiles = new TileService(
                worlds, executors, new ConfluxConfig(), new DaylightModel(), viewportPins
            );
            mutations.subscribe(tiles);
            final RegionCacheService regionCache = new RegionCacheService(
                tempDir, worlds, executors, mutations, viewportPins,
                LogManager.getLogger("capture-backfill-test")
            );
            final ChunkCaptureService captures = new ChunkCaptureService(
                null, null, new ConfluxConfig(), worlds, executors, mutations, null,
                () -> 0, regionCache, null, null, null
            );

            // Session 1 captures (0,0) and (2,0) at y=64 and flushes to disk.
            final SessionGuard.Session session1 = new SessionGuard.Session(1L, world, DimensionId.OVERWORLD);
            regionCache.onSessionChanged(session1);
            captures.storeSnapshotsForTest(
                List.of(snapshot(0, 0, 1L, (short) 64), snapshot(2, 0, 1L, (short) 64)),
                MapLayer.SURFACE
            );
            final SessionGuard.Session session2 = new SessionGuard.Session(2L, world, DimensionId.OVERWORLD);
            regionCache.onSessionChanged(session2);
            executors.io().submit(() -> {}).get();

            // Session 2 captures updated (0,0) at y=95; storeSnapshots triggers async disk load of r.0.0.cfr.
            captures.storeSnapshotsForTest(
                List.of(snapshot(0, 0, 2L, (short) 95)),
                MapLayer.SURFACE
            );
            regionCache.current().awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();

            final var region = worlds.current().store(MapLayer.SURFACE).region(0, 0);
            assertEquals((short) 95, region.surfaceYAt(0, 0),
                "stale disk backfill must not overwrite fresh REAL_LIVE capture");
            assertEquals((short) 64, region.surfaceYAt(32, 0),
                "unexplored neighbor chunk must still be backfilled from disk");
        } finally {
            executors.shutdown(1_000L);
        }
    }

    private static void drainOne(final TileService tiles, final TileKey key)
        throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (tiles.drainUploads(64).stream().anyMatch(update -> update.key().equals(key))) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("no upload arrived for " + key);
    }
}
