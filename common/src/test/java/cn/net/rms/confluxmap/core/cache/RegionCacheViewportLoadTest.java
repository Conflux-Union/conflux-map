package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionCacheViewportLoadTest {
    @Test
    void queuedRegionReadsMergeBeforeInvalidatingTheirSharedParent(@TempDir final Path tempDir)
        throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(
                1L, new WorldIdentity("local", "batched-cache-test"), DimensionId.OVERWORLD
            );
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final ViewportPinRegistry viewportPins = new ViewportPinRegistry();
            final WorldMutationBus mutations = new WorldMutationBus();
            final TileService tiles = new TileService(
                mapWorlds, executors, new ConfluxConfig(), new DaylightModel(), viewportPins
            );
            mutations.subscribe(tiles);
            final java.util.ArrayList<Runnable> queued = new java.util.ArrayList<>();
            final RegionDiskCache cache = new RegionDiskCache(
                tempDir,
                session,
                mapWorlds,
                queued::add,
                mutations,
                viewportPins,
                LogManager.getLogger("RegionCacheViewportLoadTest")
            );
            for (int regionZ = 0; regionZ < 2; regionZ++) {
                for (int regionX = 0; regionX < 2; regionX++) {
                    writeRegion(tempDir, session, regionX, regionZ);
                }
            }
            final TileKey parent = new TileKey(
                session.world(), session.dimension(), MapLayer.SURFACE.cacheId(), 1, 0, 0
            );
            tiles.setViewport(MapLayer.SURFACE, 1, 0, 0, 0, 0);
            tiles.requestTile(parent);
            drainOne(tiles, parent);

            final List<RegionCoord> regions = new java.util.ArrayList<>();
            for (int regionZ = 0; regionZ < 2; regionZ++) {
                for (int regionX = 0; regionX < 2; regionX++) {
                    regions.add(new RegionCoord(regionX, regionZ));
                }
            }
            final List<java.util.concurrent.CompletableFuture<Void>> loads =
                cache.ensureRegionsLoadedAsync(MapLayer.Type.SURFACE, regions);

            assertEquals(1, queued.size(), "one IO drain must own the whole pending batch");
            queued.remove(0).run();
            assertTrue(loads.stream().allMatch(java.util.concurrent.CompletableFuture::isDone));
            drainOne(tiles, parent);
            // The upload lands inside commit before the worker releases its scheduler slot, so
            // the drain can observe the tile while the composition is still finishing.
            final long idleDeadline = System.nanoTime() + 5_000_000_000L;
            while (!tiles.isIdleForTest() && System.nanoTime() < idleDeadline) {
                Thread.sleep(10L);
            }
            assertTrue(tiles.isIdleForTest(), "compositions did not settle after the merged batch");
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void regionInvalidationFlushesBeforeTheEntireBatchDecodes(@TempDir final Path tempDir)
        throws Exception {
        final int regionCount = RegionDiskCache.INVALIDATE_FLUSH_REGIONS * 2 + 1;
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(
                1L, new WorldIdentity("local", "incremental-cache-test"), DimensionId.OVERWORLD
            );
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final ViewportPinRegistry viewportPins = new ViewportPinRegistry();
            final WorldMutationBus mutations = new WorldMutationBus();
            final TileService tiles = new TileService(
                mapWorlds, executors, new ConfluxConfig(), new DaylightModel(), viewportPins
            );
            mutations.subscribe(tiles);
            final java.util.ArrayList<Runnable> queued = new java.util.ArrayList<>();
            final RegionDiskCache cache = new RegionDiskCache(
                tempDir,
                session,
                mapWorlds,
                queued::add,
                mutations,
                viewportPins,
                LogManager.getLogger("RegionCacheViewportLoadTest")
            );
            final List<RegionCoord> regions = new java.util.ArrayList<>();
            for (int regionX = 0; regionX < regionCount; regionX++) {
                writeRegion(tempDir, session, regionX, 0);
                regions.add(new RegionCoord(regionX, 0));
            }

            final MapWorld world = mapWorlds.current();
            final boolean[] sawInvalidation = {false};
            final boolean[] tailMergedAtFirstInvalidation = {false};
            tiles.bindRealCoverageListener(key -> {
                if (sawInvalidation[0]) {
                    return;
                }
                sawInvalidation[0] = true;
                tailMergedAtFirstInvalidation[0] =
                    world.store(MapLayer.SURFACE).region(regionCount - 1, 0) != null;
            });
            tiles.setViewport(MapLayer.SURFACE, 0, 0, regionCount - 1, 0, 0);
            final TileKey firstTile = new TileKey(
                session.world(), session.dimension(), MapLayer.SURFACE.cacheId(), 0, 0, 0
            );
            tiles.requestTile(firstTile);

            final List<java.util.concurrent.CompletableFuture<Void>> loads =
                cache.ensureRegionsLoadedAsync(MapLayer.Type.SURFACE, regions);
            assertEquals(1, queued.size(), "one IO drain must own the whole pending batch");
            queued.remove(0).run();

            assertTrue(sawInvalidation[0], "viewport coverage must receive an invalidation");
            assertFalse(
                tailMergedAtFirstInvalidation[0],
                "first invalidation must fire before the batch tail has decoded"
            );
            assertTrue(loads.stream().allMatch(java.util.concurrent.CompletableFuture::isDone));
            assertNotNull(
                world.store(MapLayer.SURFACE).region(regionCount - 1, 0),
                "early flushing must not drop the batch tail"
            );
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void regionReadQueueRejectsWorkBeyondItsBound(@TempDir final Path tempDir) {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(
                1L, new WorldIdentity("local", "bounded-cache-test"), DimensionId.OVERWORLD
            );
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final java.util.ArrayList<Runnable> queued = new java.util.ArrayList<>();
            final RegionDiskCache cache = new RegionDiskCache(
                tempDir,
                session,
                mapWorlds,
                queued::add,
                null,
                null,
                LogManager.getLogger("RegionCacheViewportLoadTest")
            );

            for (int i = 0; i < RegionDiskCache.MAX_PENDING_REGION_LOADS; i++) {
                assertNotNull(cache.ensureRegionLoadedAsync(MapLayer.Type.SURFACE, i, 0));
            }
            assertNull(cache.ensureRegionLoadedAsync(MapLayer.Type.SURFACE, 999, 0));
            assertNotNull(
                cache.ensureRegionLoadedAsync(MapLayer.Type.SURFACE, 0, 0),
                "an already accepted region is still a successful no-op"
            );
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void cancellingSequentialRegionLoadStopsSchedulingMoreReads(@TempDir final Path tempDir) {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(
                1L, new WorldIdentity("local", "cancelled-cache-test"), DimensionId.OVERWORLD
            );
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final java.util.ArrayList<Runnable> queued = new java.util.ArrayList<>();
            final RegionDiskCache cache = new RegionDiskCache(
                tempDir,
                session,
                mapWorlds,
                queued::add,
                null,
                null,
                LogManager.getLogger("RegionCacheViewportLoadTest")
            );

            final java.util.concurrent.CompletableFuture<Void> loading = cache.awaitRegionsLoaded(
                MapLayer.Type.SURFACE, 0, 0, 16
            );
            assertEquals(1, queued.size());

            loading.cancel(true);
            queued.remove(0).run();

            assertEquals(0, queued.size());
            assertTrue(loading.isCancelled());
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void coarseViewportLoadsEveryCoveredFineRegion(@TempDir final Path tempDir) throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final WorldIdentity identity = new WorldIdentity("local", "viewport-cache-test");
            final SessionGuard.Session session = new SessionGuard.Session(1L, identity, DimensionId.OVERWORLD);
            final MapWorldService mapWorlds = new MapWorldService();
            final ViewportPinRegistry viewportPins = new ViewportPinRegistry();
            final WorldMutationBus mutations = new WorldMutationBus();
            final TileService tiles = new TileService(
                mapWorlds, executors, new ConfluxConfig(), new DaylightModel(), viewportPins
            );
            mutations.subscribe(tiles);
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, viewportPins,
                LogManager.getLogger("RegionCacheViewportLoadTest")
            );
            tiles.bindRegionCache(cache);
            cache.onSessionChanged(session);
            for (int regionZ = 0; regionZ < 2; regionZ++) {
                for (int regionX = 0; regionX < 2; regionX++) {
                    writeRegion(tempDir, session, regionX, regionZ);
                }
            }

            tiles.setViewport(MapLayer.SURFACE, 1, 0, 0, 0, 0);

            final MapWorld world = mapWorlds.current();
            awaitRegions(world, 2);
            for (int regionZ = 0; regionZ < 2; regionZ++) {
                for (int regionX = 0; regionX < 2; regionX++) {
                    assertNotNull(
                        world.store(MapLayer.SURFACE).region(regionX, regionZ),
                        "LOD1 viewport must restore fine region " + regionX + "," + regionZ
                    );
                }
            }
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void sweepKeepsActiveViewportRegionsResidentAndResetsCursorAfterEviction(@TempDir final Path tempDir)
        throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final WorldIdentity identity = new WorldIdentity("local", "viewport-eviction-test");
            final SessionGuard.Session session = new SessionGuard.Session(1L, identity, DimensionId.OVERWORLD);
            final MapWorldService mapWorlds = new MapWorldService();
            final ViewportPinRegistry viewportPins = new ViewportPinRegistry();
            final WorldMutationBus mutations = new WorldMutationBus();
            final TileService tiles = new TileService(
                mapWorlds, executors, new ConfluxConfig(), new DaylightModel(), viewportPins
            );
            mutations.subscribe(tiles);
            final RegionCacheService cacheService = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, viewportPins,
                LogManager.getLogger("RegionCacheViewportLoadTest")
            );
            tiles.bindRegionCache(cacheService);
            cacheService.onSessionChanged(session);
            writeRegion(tempDir, session, 20, 0);
            writeRegion(tempDir, session, 21, 0);

            final RegionDiskCache cache = cacheService.current();
            assertNotNull(cache);

            // Pin (20, 0) inside the open fullscreen viewport while leaving (21, 0) outside.
            tiles.setViewport(MapLayer.SURFACE, 0, 20, 20, 0, 0);
            final MapWorld world = mapWorlds.current();
            final long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline
                && world.store(MapLayer.SURFACE).region(20, 0) == null) {
                Thread.sleep(10L);
            }
            assertNotNull(world.store(MapLayer.SURFACE).region(20, 0));
            assertTrue(cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 21, 0).get() == null);
            assertNotNull(world.store(MapLayer.SURFACE).region(21, 0));

            // Player is at (0, 0), far beyond EVICT_DISTANCE_REGIONS from both (20, 0) and (21, 0).
            cache.sweepForTest(0, 0);
            assertNotNull(
                world.store(MapLayer.SURFACE).region(20, 0),
                "Active fullscreen viewport must protect visible far regions from sweep eviction"
            );
            assertFalse(
                world.store(MapLayer.SURFACE).region(21, 0) != null,
                "Far unpinned region should still be evicted from memory"
            );

            // Keeping the same viewport coordinates after an eviction must reload the evicted region.
            tiles.setViewport(MapLayer.SURFACE, 0, 21, 21, 0, 0);
            final long reloadDeadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < reloadDeadline
                && world.store(MapLayer.SURFACE).region(21, 0) == null) {
                Thread.sleep(10L);
            }
            assertNotNull(
                world.store(MapLayer.SURFACE).region(21, 0),
                "Viewport targeting an evicted region must reload it from disk"
            );
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void sweepEvictionRestartsTheTraversalOfAnUnchangedViewport(@TempDir final Path tempDir)
        throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final WorldIdentity identity = new WorldIdentity("local", "viewport-eviction-revisit-test");
            final SessionGuard.Session session = new SessionGuard.Session(1L, identity, DimensionId.OVERWORLD);
            final MapWorldService mapWorlds = new MapWorldService();
            final ViewportPinRegistry viewportPins = new ViewportPinRegistry();
            final WorldMutationBus mutations = new WorldMutationBus();
            final TileService tiles = new TileService(
                mapWorlds, executors, new ConfluxConfig(), new DaylightModel(), viewportPins
            );
            mutations.subscribe(tiles);
            final RegionCacheService cacheService = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, viewportPins,
                LogManager.getLogger("RegionCacheViewportLoadTest")
            );
            tiles.bindRegionCache(cacheService);
            cacheService.onSessionChanged(session);
            writeRegion(tempDir, session, 20, 0);

            final RegionDiskCache cache = cacheService.current();
            assertNotNull(cache);
            final MapWorld world = mapWorlds.current();

            tiles.setViewport(MapLayer.SURFACE, 0, 20, 20, 0, 0);
            assertNotNull(awaitRegion(world, 20, 0));

            // Closed, the viewport pins nothing: a sweep evicts the region, far from the player.
            tiles.clearViewport();
            cache.sweepForTest(0, 0);
            assertNull(
                world.store(MapLayer.SURFACE).region(20, 0),
                "an unpinned far region should be evicted from memory"
            );

            tiles.setViewport(MapLayer.SURFACE, 0, 20, 20, 0, 0);
            assertNotNull(
                awaitRegion(world, 20, 0),
                "an unchanged viewport must reload the regions a sweep evicted"
            );
        } finally {
            executors.shutdown(2_000L);
        }
    }

    /** Waits up to five seconds for the region {@code (regionX, regionZ)} to merge into the store. */
    private static RegionColumns awaitRegion(final MapWorld world, final int regionX, final int regionZ)
        throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            final RegionColumns region = world.store(MapLayer.SURFACE).region(regionX, regionZ);
            if (region != null) {
                return region;
            }
            Thread.sleep(10L);
        }
        return null;
    }

    private static void awaitRegions(final MapWorld world, final int regionsPerSide) throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            boolean complete = true;
            for (int z = 0; z < regionsPerSide; z++) {
                for (int x = 0; x < regionsPerSide; x++) {
                    complete &= world.store(MapLayer.SURFACE).region(x, z) != null;
                }
            }
            if (complete) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("coarse viewport did not restore all fine regions");
    }

    private static void drainOne(final TileService tiles, final TileKey key)
        throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            for (final cn.net.rms.confluxmap.core.tile.TileUpdate update : tiles.drainUploads(64)) {
                if (update.key().equals(key)) {
                    return;
                }
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("no upload arrived for " + key);
    }

    private static void writeRegion(
        final Path root,
        final SessionGuard.Session session,
        final int regionX,
        final int regionZ
    ) throws IOException {
        final byte[] source = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        source[0] = (byte) SampleSource.REAL_CACHED.ordinal();
        final short[] surfaceY = new short[RegionFileCodec.COLUMN_COUNT];
        final byte[] fluidDepth = new byte[RegionFileCodec.COLUMN_COUNT];
        final byte[] kind = new byte[RegionFileCodec.COLUMN_COUNT];
        java.util.Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        final RegionFileCodec.RegionData data = new RegionFileCodec.RegionData(
            regionX,
            regionZ,
            1L,
            source,
            new int[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            surfaceY,
            fluidDepth,
            kind,
            new String[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT],
            new byte[RegionFileCodec.COLUMN_COUNT]
        );
        final Path file = WorldStorageMigration.directory(
            root, session.world(), LogManager.getLogger("RegionCacheViewportLoadTest")
        ).resolve(session.dimension().fileName()).resolve(MapLayer.SURFACE.cacheId())
            .resolve("r." + regionX + "." + regionZ + ".cfr");
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file)) {
            RegionFileCodec.encode(out, MapLayer.Type.SURFACE.ordinal(), data);
        }
    }
}
