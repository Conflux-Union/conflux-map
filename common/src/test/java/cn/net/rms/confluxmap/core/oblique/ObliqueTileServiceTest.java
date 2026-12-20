package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.cache.RegionDiskCache;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.pyramid.DemandRegistry;
import cn.net.rms.confluxmap.core.pyramid.TilePlane;
import cn.net.rms.confluxmap.core.pyramid.TileUploadBus;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldMutationListener;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.ResidentTileHierarchy;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Step 3 verification suite for {@link ObliqueTileService}, {@link WorldCompositeColumnView},
 * {@link TickAccelerationLock}, and {@link ResidentTileHierarchy} yaw isolation under the
 * peer {@code TilePlane} + {@code WorldMutationBus} architecture.
 */
final class ObliqueTileServiceTest {
    private static final Logger LOGGER = LogManager.getLogger(ObliqueTileServiceTest.class);
    private static final WorldIdentity WORLD = new WorldIdentity("local", "oblique-test");

    @TempDir
    Path tempDir;

    private static boolean awaitTrue(final BooleanSupplier condition, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(10L);
        }
        return true;
    }

    private static boolean awaitUpload(
        final TileUploadBus uploadBus,
        final TileCacheKey target,
        final Set<TileCacheKey> drained
    ) throws InterruptedException {
        return awaitTrue(() -> {
            for (final TileUpdate update : uploadBus.drainUploads(16)) {
                drained.add(update.key());
            }
            return drained.contains(target);
        }, 5000);
    }

    private static ChunkShell makeFlatShell(final int y, final int color, final long rev) {
        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, rev
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                b.addSegment(lx, lz, y, 4, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    color, CompositeColumnView.darkenSide(color), 15, 0, 16);
            }
        }
        return b.build();
    }

    private static ChunkSnapshot makeK1Snapshot(
        final int chunkX, final int chunkZ, final long token, final short y,
        final ChunkShell shell, final long rev
    ) {
        final short[] sy = new short[ChunkSnapshot.COLUMNS];
        final String[] biomes = new String[ChunkSnapshot.COLUMNS];
        final byte[] fluid = new byte[ChunkSnapshot.COLUMNS];
        final int[] base = new int[ChunkSnapshot.COLUMNS];
        final int[] tint = new int[ChunkSnapshot.COLUMNS];
        final int[] overlay = new int[ChunkSnapshot.COLUMNS];
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        final byte[] light = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(sy, y);
        Arrays.fill(biomes, "minecraft:plains");
        Arrays.fill(base, 0xFF5FA83C);
        Arrays.fill(tint, 0xFFFFFFFF);
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        return new ChunkSnapshot(
            chunkX, chunkZ, token, rev, sy, biomes, fluid, base, base, tint, overlay, overlay, kind, light, shell
        );
    }

    @Test
    void cardinalYawIsolationInResidentTileHierarchy() {
        final ResidentTileHierarchy hierarchy = new ResidentTileHierarchy();
        final ObliqueTileKey northLod0 = new ObliqueTileKey(
            WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 0
        );
        final ObliqueTileKey northLod1 = (ObliqueTileKey) northLod0.parentKey();
        final ObliqueTileKey eastLod1 = new ObliqueTileKey(
            WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.EAST, 1, 0, 0
        );

        hierarchy.onAdded(northLod0);
        assertTrue(hierarchy.hasResidentDescendants(northLod1),
            "NORTH LOD 1 must see its resident NORTH LOD 0 child");
        assertFalse(hierarchy.hasResidentDescendants(eastLod1),
            "EAST LOD 1 must NEVER see a NORTH LOD 0 child (planeId yaw isolation)");

        hierarchy.onRemoved(northLod0);
        assertFalse(hierarchy.hasResidentDescendants(northLod1));
    }

    @Test
    void lod0TriggersLazyFrame2WhileLod2NeverHydratesFrame2() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        final WorldMutationBus mutations = new WorldMutationBus();
        try {
            // 1. Create a v8 region file on disk with a ChunkShell via RegionCacheService
            final RegionCacheService cacheService = new RegionCacheService(
                tempDir, worlds, executors, mutations, pins, LOGGER
            );
            final SessionGuard.Session s1 = new SessionGuard.Session(1L, WORLD, DimensionId.OVERWORLD);
            cacheService.onSessionChanged(s1);
            final ChunkShell shell = makeFlatShell(70, 0xFF4CAF50, 10L);
            worlds.current().put(MapLayer.SURFACE, makeK1Snapshot(0, 0, 1L, (short) 70, shell, 10L), SampleSource.REAL_LIVE);

            // 2. Rotate session -> triggers session-end flush; reload in session 2 via Frame 1 only -> NOT_LOADED
            final SessionGuard.Session s2 = new SessionGuard.Session(2L, WORLD, DimensionId.OVERWORLD);
            cacheService.onSessionChanged(s2);
            final RegionDiskCache disk2 = cacheService.current();
            assertNotNull(disk2);
            assertTrue(awaitTrue(() -> {
                try {
                    return java.nio.file.Files.walk(tempDir).anyMatch(p -> p.toString().endsWith(".cfr"));
                } catch (final java.io.IOException e) {
                    return false;
                }
            }, 5000));
            disk2.awaitRegionLoaded(MapLayer.SURFACE.type(), 0, 0).join();
            final RegionColumns reg = worlds.current().store(MapLayer.SURFACE).region(0, 0);
            assertNotNull(reg);
            assertEquals(RegionColumns.ShellLoadState.NOT_LOADED, reg.shellLoadState());

            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, cacheService::current,
                new PredictionState(), () -> false
            );
            mutations.subscribe(oblique);

            // 3. Rasterize LOD 2 coarse tile -> MUST keep ShellLoadState == NOT_LOADED (zero Frame 2 read!)
            final ObliqueTileKey lod2Key = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, -1
            );
            oblique.requestTile(lod2Key);
            final Set<TileCacheKey> drained = new HashSet<>();
            assertTrue(awaitUpload(uploadBus, lod2Key, drained));
            assertEquals(RegionColumns.ShellLoadState.NOT_LOADED, reg.shellLoadState(),
                "LOD 2-6 MUST NEVER trigger lazy Frame 2 shell hydration");
            assertNotNull(oblique.shadowState(lod2Key),
                "LOD 2 within MAX_SHADOW_LOD captures K=1 shadow hits without hydrating Frame 2");
            final ObliqueTileKey lod4Key = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 4, 0, -1
            );
            oblique.requestTile(lod4Key);
            assertTrue(awaitUpload(uploadBus, lod4Key, drained));
            assertNull(oblique.shadowState(lod4Key),
                "LODs above MAX_SHADOW_LOD must never allocate 5-slot shadow buffers");

            // 4. Rasterize LOD 0 detail tile -> MUST trigger lazy Frame 2 hydration to LOADED!
            final ObliqueTileKey lod0Key = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
            );
            oblique.requestTile(lod0Key);
            assertTrue(awaitTrue(() -> reg.shellLoadState() == RegionColumns.ShellLoadState.LOADED, 5000),
                "LOD 0 detail rasterization must trigger lazy Frame 2 shell hydration");
            assertNotNull(reg.chunkShell(0, 0));
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void synchronizedShadowSwitchAndOldNewBoundsDemolitionInvalidation() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(10L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session);
            final MapWorld world = worlds.current();
            world.put(MapLayer.SURFACE, makeK1Snapshot(0, 0, 10L, (short) 64, makeFlatShell(64, 0xFF66AA44, 1L), 1L), SampleSource.REAL_LIVE);
            world.put(MapLayer.SURFACE, makeK1Snapshot(4, 0, 10L, (short) 64, makeFlatShell(64, 0xFF66AA44, 1L), 1L), SampleSource.REAL_LIVE);

            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                new PredictionState(), () -> false
            );
            final ObliqueTileKey tileA = new ObliqueTileKey(WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1);
            final ObliqueTileKey tileB = new ObliqueTileKey(WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 1, -1);
            final List<ObliqueTileKey> visible = List.of(tileA, tileB);

            // Pin region bounds and publish viewport through the shared registry
            final ViewportPinRegistry.RegionBounds bounds =
                new ViewportPinRegistry.RegionBounds(MapLayer.Type.SURFACE, 0, 1, 0, 1);
            oblique.setViewport(MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 1, -1, -1, 64f, -32f, visible, bounds);
            assertTrue(pins.isPinned(MapLayer.Type.SURFACE, 0, 0),
                "2.5D viewport pin must protect covered regions against eviction");
            assertFalse(pins.isPinned(MapLayer.Type.SURFACE, 5, 5));

            oblique.demandTiles(visible, DemandRegistry.VIEWPORT);
            final Set<TileCacheKey> uploaded = new HashSet<>();
            assertTrue(awaitTrue(() -> {
                for (final TileUpdate u : uploadBus.drainUploads(16)) {
                    uploaded.add(u.key());
                }
                return uploaded.contains(tileA) && uploaded.contains(tileB);
            }, 5000));

            // Target 14:00 (slot 3) -> Tier 1 computes slot 3, Tier 2 backfills slot 4 (16:00)
            final DaylightAtmosphere.HourPreset p14 = DaylightAtmosphere.presetForHour(14);
            oblique.resolveSynchronizedShadowSlot(p14);
            assertTrue(awaitTrue(() -> {
                final var sA = oblique.shadowState(tileA);
                final var sB = oblique.shadowState(tileB);
                return sA != null && sB != null
                    && sA.isSlotComputed(3) && sB.isSlotComputed(3)
                    && sA.isSlotComputed(4) && sB.isSlotComputed(4);
            }, 5000), "2-tier backfill must compute Tier 1 target slot and Tier 2 next clockwise slot");
            assertEquals(3, oblique.resolveSynchronizedShadowSlot(p14));
            assertNotNull(oblique.unpackShadowOverlay(tileA, p14, 3));

            // Request slot 0 (08:00) while slot 3 is uniformly ready -> stays on slot 3 until BOTH compute slot 0!
            final DaylightAtmosphere.HourPreset p08 = DaylightAtmosphere.presetForHour(8);
            final int beforeReady = oblique.resolveSynchronizedShadowSlot(p08);
            assertTrue(beforeReady == 3 || beforeReady == 0);
            assertTrue(awaitTrue(() -> oblique.resolveSynchronizedShadowSlot(p08) == 0, 5000),
                "Whole screen must switch atomically to slot 0 once every visible tile finishes");

            // Demolish tall tower at chunk (0,0) [y=64..200] -> clears shadow computedMask on tileA AND neighbor tileB!
            final int[] deltaBounds = new int[4];
            final ChunkShell lowerShell = makeFlatShell(64, 0xFF777777, 5L);
            assertTrue(world.putChunkShell(MapLayer.SURFACE, 10L, 0, 0, lowerShell, deltaBounds));
            oblique.setShadowsEnabled(false); // freeze worker to inspect cleared mask deterministically
            oblique.onChunkUpdated(MapLayer.SURFACE, 0, 0, 64, 200);
            assertEquals(0, oblique.shadowState(tileA).computedMask(),
                "Demolition must clear 5-bit computedMask on affected tile");

            // Clearing viewport releases eviction pin
            oblique.clearViewport();
            assertFalse(pins.isPinned(MapLayer.Type.SURFACE, 0, 0));
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void regionsLoadedMutationInvalidatesAndRecomposesObliqueTiles() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        final WorldMutationBus mutations = new WorldMutationBus();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(20L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session);
            final MapWorld world = worlds.current();
            world.put(
                MapLayer.SURFACE,
                makeK1Snapshot(0, 0, 20L, (short) 70, makeFlatShell(70, 0xFF4CAF50, 1L), 1L),
                SampleSource.REAL_LIVE
            );
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                new PredictionState(), () -> false
            );
            mutations.subscribe(oblique);

            final ObliqueTileKey key = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, -1
            );
            oblique.requestTile(key);
            final Set<TileCacheKey> drained = new HashSet<>();
            assertTrue(awaitUpload(uploadBus, key, drained));
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));

            // Fire the disk-cache Frame 1 notification: every intersecting tile must recompose
            // without any explicit requestTile call.
            mutations.fireRegionsLoaded(
                20L, DimensionId.OVERWORLD, MapLayer.SURFACE, List.of(new RegionCoord(0, 0))
            );
            assertTrue(awaitUpload(uploadBus, key, new HashSet<>()),
                "WorldMutationBus.fireRegionsLoaded must invalidate covered 2.5D tiles and trigger recompose");
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void tickAccelerationLockTriggersOnSprintRateAndSlidingWindowAndIgnoresSingleTimeSet() {
        final TickAccelerationLock lock = new TickAccelerationLock();
        long t = 1_000L;
        long day = 6_000L;
        // Normal 20 tps for 2 seconds -> unlocked
        for (int i = 0; i < 20; i++) {
            assertFalse(lock.update(t, day, 20.0f, false));
            t += 100L;
            day += 2L;
        }
        // Isolated /time set +10000 jump -> MUST NOT false-trigger
        day += 10_000L;
        assertFalse(lock.update(t, day, 20.0f, false), "Single /time set jump must not false-lock");
        t += 100L;
        day += 2L;
        assertFalse(lock.update(t, day, 20.0f, false));

        // Direct TickRateManager sprint -> locks immediately
        assertTrue(lock.update(t, day, 20.0f, true));
        assertTrue(lock.isLocked());

        // Normal speed for 2.5s -> stays locked until full 3.0s stability window elapses
        for (int i = 0; i < 25; i++) {
            t += 100L;
            day += 2L;
            assertTrue(lock.update(t, day, 20.0f, false));
        }
        // Past 3.0s normal -> unlocks cleanly
        t += 700L;
        day += 14L;
        assertFalse(lock.update(t, day, 20.0f, false), "Must unlock after 3s of stable normal tick speed");

        // Universal sliding window (> 25 ticks/s without TickRateManager support on 1.17.1-1.20.2)
        boolean windowLocked = false;
        for (int i = 0; i < 10; i++) {
            t += 100L;
            day += 6L; // 60 ticks/s = 3x speed
            windowLocked = lock.update(t, day, 20.0f, false);
        }
        assertTrue(windowLocked, "Sliding window must detect sustained > 25 ticks/s acceleration");
    }

    @Test
    void tickAccelerationLockHandlesDayCycleWrapAcrossMidnight() {
        final TickAccelerationLock lock = new TickAccelerationLock();
        long t = 1_000L;
        long day = 23_985L;
        boolean locked = false;
        // 60 ticks/s (6 ticks per 100ms) crossing 23999 -> 0 midnight wrap cleanly
        for (int i = 0; i < 8; i++) {
            locked = lock.update(t, day, 20.0f, false);
            t += 100L;
            day = (day + 6L) % 24_000L;
        }
        assertTrue(locked, "Sustained acceleration across 23999 -> 0 day wrap must trigger lock");
    }

    @Test
    void shellHydrationMutationIsolatesThrowingListener() {
        final WorldMutationBus bus = new WorldMutationBus();
        final int[] delivered = {0};
        bus.subscribe(new WorldMutationListener() {
            @Override
            public void onRegionShellsHydrated(
                final long sessionToken,
                final DimensionId dimension,
                final MapLayer.Type layerType,
                final int regionX,
                final int regionZ
            ) {
                throw new IllegalStateException("boom");
            }
        });
        bus.subscribe(new WorldMutationListener() {
            @Override
            public void onRegionShellsHydrated(
                final long sessionToken,
                final DimensionId dimension,
                final MapLayer.Type layerType,
                final int regionX,
                final int regionZ
            ) {
                delivered[0]++;
            }
        });
        bus.fireRegionShellsHydrated(1L, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 2, -3);
        assertEquals(1, delivered[0], "Subsequent listeners must still receive shell hydration");
    }

    @Test
    void sessionChangeDiscardsObliqueUploadsAndNotifiesPeerCapacityFreed() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        final int[] capacityFreedNotifications = {0};
        uploadBus.registerPlane(new TilePlane() {
            @Override
            public boolean owns(final TileCacheKey key) {
                return key.kind() == TileCacheKey.Kind.WORLD_2D;
            }

            @Override
            public void requestTile(final TileCacheKey key) {
            }

            @Override
            public void onUploadsDrained(final List<TileUpdate> drained) {
            }

            @Override
            public void onUploadDisplaced(final TileCacheKey key) {
            }

            @Override
            public void onUploadCapacityFreed() {
                capacityFreedNotifications[0]++;
            }

            @Override
            public void onTileEvicted(final TileCacheKey key) {
            }
        });
        try {
            final SessionGuard.Session session1 = new SessionGuard.Session(30L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session1);
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                new PredictionState(), () -> false
            );
            final ObliqueTileKey key = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 0
            );
            uploadBus.mailbox().submit(TileUpdate.fullTile(key, new int[0]));
            assertEquals(1, uploadBus.mailbox().pending());

            final SessionGuard.Session session2 = new SessionGuard.Session(31L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session2);
            oblique.onSessionChanged(session2);

            assertEquals(0, uploadBus.mailbox().pending(), "Stale oblique uploads must be discarded");
            assertEquals(
                1, capacityFreedNotifications[0],
                "Peer planes must be notified when oblique session teardown frees mailbox capacity"
            );
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void tickAccelerationLockResetsOnBackwardClockJump() {
        final TickAccelerationLock lock = new TickAccelerationLock();
        lock.update(10_000L, 1000L, 20.0f, false);
        lock.update(10_200L, 1004L, 20.0f, false);
        // Backward clock jump must reset cleanly without sticking or throwing
        assertFalse(lock.update(5_000L, 1004L, 20.0f, false));
        assertFalse(lock.update(5_200L, 1008L, 20.0f, false));
    }

    @Test
    void shellsChangedInvalidatesOnlyObliquePlaneAndRespectsDimension() {
        final WorldMutationBus bus = new WorldMutationBus();
        final int[] chunksChangedCount = {0};
        final int[] shellsChangedCount = {0};
        bus.subscribe(new WorldMutationListener() {
            @Override
            public void onChunksChanged(
                final long sessionToken, final DimensionId dimension,
                final MapLayer layer, final List<ChunkDelta> chunks
            ) {
                chunksChangedCount[0] += chunks.size();
            }

            @Override
            public void onShellsChanged(
                final long sessionToken, final DimensionId dimension,
                final MapLayer layer, final List<ChunkDelta> chunks
            ) {
                shellsChangedCount[0] += chunks.size();
            }
        });
        bus.fireShellsChanged(1L, DimensionId.OVERWORLD, MapLayer.SURFACE, List.of(ChunkDelta.fullColumn(0, 0)));
        assertEquals(0, chunksChangedCount[0], "2D onChunksChanged listeners must not fire for shell-only updates");
        assertEquals(1, shellsChangedCount[0], "2.5D onShellsChanged listeners must receive shell updates");
    }
}
