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
import cn.net.rms.confluxmap.core.predict.BaselineSampler;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.pyramid.DemandRegistry;
import cn.net.rms.confluxmap.core.pyramid.InputEpochs;
import cn.net.rms.confluxmap.core.pyramid.TileNode;
import cn.net.rms.confluxmap.core.pyramid.TilePlane;
import cn.net.rms.confluxmap.core.pyramid.TilePyramid;
import cn.net.rms.confluxmap.core.pyramid.TileScheduler;
import cn.net.rms.confluxmap.core.pyramid.TileUploadBus;
import cn.net.rms.confluxmap.core.pyramid.UploadMailbox;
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
import cn.net.rms.confluxmap.nativepredict.NativeLib;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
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

    @Test
    void chunkDeltaFullColumnInvalidatesSingleAndMixedBatches() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(40L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session);
            worlds.current().put(
                MapLayer.SURFACE,
                makeK1Snapshot(0, 0, 40L, (short) 64, makeFlatShell(64, 0xFF66AA44, 1L), 1L),
                SampleSource.REAL_LIVE
            );
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                new PredictionState(), () -> false
            );
            final ObliqueTileKey tileA = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
            );
            final DaylightAtmosphere.HourPreset p14 = DaylightAtmosphere.presetForHour(14);
            oblique.setViewport(MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 0, -1, -1, 32f, -32f, List.of(tileA), null);
            oblique.requestTile(tileA);
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()));
            oblique.resolveSynchronizedShadowSlot(p14);
            assertTrue(awaitTrue(() -> {
                final var s = oblique.shadowState(tileA);
                return s != null && s.isSlotComputed(3);
            }, 5000));
            assertTrue(oblique.isTileCurrent(tileA));

            // Single fullColumn chunk delta
            final var state1 = oblique.shadowState(tileA);
            final long rev1 = state1.revision();
            oblique.setShadowsEnabled(false);
            oblique.onChunksChanged(
                40L, DimensionId.OVERWORLD, MapLayer.SURFACE, List.of(ChunkDelta.fullColumn(0, 0))
            );
            assertTrue(oblique.shadowState(tileA) != state1 || oblique.shadowState(tileA).revision() > rev1,
                "Single fullColumn delta must invalidate shadow state");
            assertEquals(0, oblique.shadowState(tileA).computedMask(),
                "Single fullColumn delta must clear shadow computedMask");
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()),
                "Single fullColumn delta must trigger a fresh base tile upload");

            // Restore shadow slot, then test mixed batch with fullColumn first
            oblique.setShadowsEnabled(true);
            oblique.setViewport(MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 0, -1, -1, 32f, -32f, List.of(tileA), null);
            assertTrue(awaitTrue(() -> {
                final var s = oblique.shadowState(tileA);
                return s != null && s.isSlotComputed(3);
            }, 5000));
            final var state2 = oblique.shadowState(tileA);
            final long rev2 = state2.revision();
            oblique.setShadowsEnabled(false);
            oblique.onChunksChanged(
                40L, DimensionId.OVERWORLD, MapLayer.SURFACE,
                List.of(ChunkDelta.fullColumn(0, 0), new ChunkDelta(100, 100, 64, 64))
            );
            assertTrue(oblique.shadowState(tileA) != state2 || oblique.shadowState(tileA).revision() > rev2,
                "Mixed batch with fullColumn first must invalidate shadow state");
            assertEquals(0, oblique.shadowState(tileA).computedMask());
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()),
                "Mixed batch with fullColumn first must trigger a fresh base tile upload");

            // Restore shadow slot, then test mixed batch with fullColumn second via onShellsChanged
            oblique.setShadowsEnabled(true);
            oblique.setViewport(MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 0, -1, -1, 32f, -32f, List.of(tileA), null);
            assertTrue(awaitTrue(() -> {
                final var s = oblique.shadowState(tileA);
                return s != null && s.isSlotComputed(3);
            }, 5000));
            final var state3 = oblique.shadowState(tileA);
            final long rev3 = state3.revision();
            oblique.setShadowsEnabled(false);
            oblique.onShellsChanged(
                40L, DimensionId.OVERWORLD, MapLayer.SURFACE,
                List.of(new ChunkDelta(100, 100, 64, 64), ChunkDelta.fullColumn(0, 0))
            );
            assertTrue(oblique.shadowState(tileA) != state3 || oblique.shadowState(tileA).revision() > rev3,
                "Mixed batch with fullColumn second must invalidate shadow state");
            assertEquals(0, oblique.shadowState(tileA).computedMask());
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()),
                "Mixed batch with fullColumn second must trigger a fresh base tile upload");
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void shadowStatesSurviveEvictionDuringComposeAndClearOnInvalidationAndDisplacement() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(50L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session);
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                new PredictionState(), () -> false
            );
            final AtomicBoolean armed = new AtomicBoolean(false);
            final AtomicReference<CountDownLatch> enteredRef = new AtomicReference<>(new CountDownLatch(1));
            final AtomicReference<CountDownLatch> releaseRef = new AtomicReference<>(new CountDownLatch(1));
            oblique.setOverridePredictedSourceForTest(new CompositeColumnView.PredictedSource() {
                @Override
                public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                    if (armed.compareAndSet(true, false)) {
                        enteredRef.get().countDown();
                        try {
                            releaseRef.get().await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return new CompositeColumnView.K1Column(
                        true, false, (short) 64, 0xFF5FA83C, 0xFF447722, false, 0, 64, 0xFF5FA83C, 0
                    );
                }

                @Override
                public int defaultMinY() {
                    return 0;
                }

                @Override
                public int defaultMaxY() {
                    return 128;
                }
            });

            final ObliqueTileKey tileA = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
            );

            // (a) Eviction firing between compose start and commit must NOT drop the new commit's shadow state.
            oblique.setShadowsEnabled(false);
            armed.set(true);
            oblique.requestTile(tileA);
            assertTrue(enteredRef.get().await(5, TimeUnit.SECONDS));
            oblique.onTileEvicted(tileA);
            releaseRef.get().countDown();
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()));
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));
            assertNotNull(oblique.shadowState(tileA),
                "Committed tile must retain its ShadowTileState even if onTileEvicted raced during compose");

            // (b) invalidateAllBaseTiles racing mid-compose must reject the stale hit buffer and upload.
            enteredRef.set(new CountDownLatch(1));
            releaseRef.set(new CountDownLatch(1));
            armed.set(true);
            oblique.requestTile(tileA);
            assertTrue(enteredRef.get().await(5, TimeUnit.SECONDS));
            oblique.invalidateAllBaseTiles();
            releaseRef.get().countDown();
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));
            assertNull(oblique.shadowState(tileA),
                "Stale hit buffer composed before invalidateAllBaseTiles must not be inserted");
            assertEquals(0, uploadBus.mailbox().pending(),
                "Compose invalidated mid-flight by invalidateAllBaseTiles must not enqueue an upload");

            // (c) onUploadDisplaced must remove shadowState even when session no longer matches.
            oblique.requestTile(tileA);
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()));
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));
            assertNotNull(oblique.shadowState(tileA));
            final WorldIdentity otherWorld = new WorldIdentity("local", "other-world");
            worlds.switchSession(new SessionGuard.Session(51L, otherWorld, DimensionId.OVERWORLD));
            oblique.onUploadDisplaced(tileA);
            assertNull(oblique.shadowState(tileA),
                "onUploadDisplaced must release ShadowTileState even when session no longer matches");
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void tilePyramidCommitCallsDropAndAcceptHooksCorrectly() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        final InputEpochs epochs = new InputEpochs();
        final UploadMailbox mailbox = new UploadMailbox(k -> {});
        final TileScheduler<ObliqueTileKey> scheduler = new TileScheduler<>(executors, mailbox);
        final TilePyramid<ObliqueTileKey> pyramid = new TilePyramid<>(scheduler, epochs);
        pyramid.bindUploads(mailbox);

        final AtomicInteger accepted = new AtomicInteger();
        final AtomicInteger afterAccepted = new AtomicInteger();
        final AtomicInteger dropped = new AtomicInteger();
        final AtomicInteger pendingDuringAccept = new AtomicInteger(-1);
        final AtomicBoolean returnNull = new AtomicBoolean(false);
        final AtomicBoolean bumpEpochMidCompose = new AtomicBoolean(false);
        final AtomicBoolean clearPyramidMidCompose = new AtomicBoolean(false);

        final ObliqueTileSource.HitBufferLifecycle lifecycle = new ObliqueTileSource.HitBufferLifecycle() {
            @Override
            public void stage(
                final TileNode<ObliqueTileKey> node,
                final ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer,
                final long startSessionEpoch,
                final long startShadowEpoch
            ) {
            }

            @Override
            public void onCommitAccepted(final TileNode<ObliqueTileKey> node) {
                accepted.incrementAndGet();
                pendingDuringAccept.set(mailbox.pending());
            }

            @Override
            public void onCommitDropped(final TileNode<ObliqueTileKey> node) {
                dropped.incrementAndGet();
            }

            @Override
            public void afterCommitAccepted(final TileNode<ObliqueTileKey> node) {
                afterAccepted.incrementAndGet();
            }
        };

        final ObliqueTileKey key = new ObliqueTileKey(
            WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 0
        );
        final ObliqueAdmission admission = new ObliqueAdmission();
        pyramid.attachSource(new ObliqueTileSource(
            admission,
            k -> {
                if (bumpEpochMidCompose.get()) {
                    epochs.bump(InputEpochs.Input.MAP_COLOR_STYLE);
                }
                if (clearPyramidMidCompose.get()) {
                    pyramid.clearAll();
                }
                if (returnNull.get()) {
                    return null;
                }
                final CompositeColumnView view = new CompositeColumnView();
                view.setPredictedSource(new CompositeColumnView.PredictedSource() {
                    @Override
                    public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                        return new CompositeColumnView.K1Column(
                            true, false, (short) 64, 0xFF5FA83C, 0xFF447722, false, 0, 64, 0xFF5FA83C, 0
                        );
                    }

                    @Override
                    public int defaultMinY() {
                        return 0;
                    }

                    @Override
                    public int defaultMaxY() {
                        return 128;
                    }
                });
                return view;
            },
            lifecycle,
            () -> 1L,
            () -> 1L
        ));

        try {
            // 1. Null result drop
            returnNull.set(true);
            pyramid.requestTile(key);
            assertTrue(awaitTrue(pyramid::isIdleForTest, 5000));
            assertEquals(1, dropped.get());
            assertEquals(0, accepted.get());

            // 2. Replaced/forgotten node drop
            returnNull.set(false);
            clearPyramidMidCompose.set(true);
            pyramid.requestTile(key);
            assertTrue(awaitTrue(pyramid::isIdleForTest, 5000));
            assertEquals(2, dropped.get());
            assertEquals(0, accepted.get());

            // 3. Input snapshot mismatch drop
            clearPyramidMidCompose.set(false);
            bumpEpochMidCompose.set(true);
            pyramid.requestTile(key);
            assertTrue(awaitTrue(pyramid::isIdleForTest, 5000));
            assertEquals(3, dropped.get());
            assertEquals(0, accepted.get());

            // 4. Accepted commit invokes onCommitAccepted atomically after enqueue, then afterCommitAccepted
            bumpEpochMidCompose.set(false);
            pyramid.requestTile(key);
            assertTrue(awaitTrue(pyramid::isIdleForTest, 5000));
            assertEquals(1, accepted.get());
            assertEquals(1, afterAccepted.get());
            assertEquals(1, pendingDuringAccept.get(),
                "onCommitAccepted must observe the enqueued upload inside the same critical section");
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void requestTileIfNeededLeavesIdleQueuedUploadUntouched() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(60L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session);
            worlds.current().put(
                MapLayer.SURFACE,
                makeK1Snapshot(0, 0, 60L, (short) 64, makeFlatShell(64, 0xFF66AA44, 1L), 1L),
                SampleSource.REAL_LIVE
            );
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                new PredictionState(), () -> false
            );
            final ObliqueTileKey tileA = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
            );
            oblique.requestTileIfNeeded(tileA);
            assertTrue(awaitTrue(() -> uploadBus.mailbox().pending() == 1 && oblique.isIdleForTest(), 5000));
            assertTrue(oblique.isTileCurrent(tileA));

            // Repeated requestTileIfNeeded calls while upload is queued (IDLE + uploadQueued && !stale)
            // must NOT disrupt the queued upload or trigger a rework compose.
            oblique.requestTileIfNeeded(tileA);
            oblique.requestTileIfNeeded(tileA);
            assertTrue(oblique.isTileCurrent(tileA));
            assertTrue(oblique.isIdleForTest());

            final List<TileUpdate> firstDrain = uploadBus.drainUploads(16);
            assertEquals(1, firstDrain.size());
            assertEquals(tileA, firstDrain.get(0).key());
            oblique.requestTileIfNeeded(tileA);
            Thread.sleep(60L);
            assertEquals(0, uploadBus.mailbox().pending(),
                "Current GPU-resident tile must not recompose on requestTileIfNeeded");

            // After eviction, requestTileIfNeeded must recompose.
            oblique.onTileEvicted(tileA);
            oblique.requestTileIfNeeded(tileA);
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()));
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void shadowBackfillLoopDoesNotSpinOnDeterministicFailure() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        final ExecutorService shadowPool = Executors.newSingleThreadExecutor();
        final AtomicInteger shadowSubmissions = new AtomicInteger();
        final AtomicBoolean failInShadow = new AtomicBoolean(false);
        try {
            final SessionGuard.Session session = new SessionGuard.Session(70L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session);
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                new PredictionState(),
                task -> {
                    shadowSubmissions.incrementAndGet();
                    shadowPool.execute(task);
                },
                (v, s, d, f) -> null,
                () -> false
            );
            oblique.setOverridePredictedSourceForTest(new CompositeColumnView.PredictedSource() {
                @Override
                public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                    return new CompositeColumnView.K1Column(
                        true, false, (short) 64, 0xFF5FA83C, 0xFF447722, false, 0, 64, 0xFF5FA83C, 0
                    );
                }

                @Override
                public int defaultMinY() {
                    if (failInShadow.get()) {
                        throw new IllegalStateException("deterministic shadow boom");
                    }
                    return 0;
                }

                @Override
                public int defaultMaxY() {
                    return 128;
                }
            });

            final ObliqueTileKey tileA = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
            );
            oblique.setShadowsEnabled(false);
            oblique.requestTile(tileA);
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()));
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));
            assertNotNull(oblique.shadowState(tileA));

            shadowSubmissions.set(0);
            failInShadow.set(true);
            oblique.setShadowsEnabled(true);
            oblique.setViewport(MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 0, -1, -1, 32f, -32f, List.of(tileA), null);
            assertTrue(awaitTrue(() -> shadowSubmissions.get() > 0 && oblique.isIdleForTest(), 5000));
            final int afterFailure = shadowSubmissions.get();
            Thread.sleep(150L);
            assertEquals(afterFailure, shadowSubmissions.get(),
                "Shadow backfill loop must not spin-reschedule after a deterministic failure");
            assertTrue(afterFailure <= 2, "Expected bounded submissions on failure, got " + afterFailure);
            assertFalse(oblique.shadowState(tileA).isSlotComputed(3));

            // After chunk update clears failed slots and fault resolves, shadow slot computes cleanly.
            failInShadow.set(false);
            oblique.onChunkUpdated(MapLayer.SURFACE, 0, 0, 60, 70);
            assertTrue(awaitTrue(() -> oblique.shadowState(tileA).isSlotComputed(3), 5000));
        } finally {
            shadowPool.shutdownNow();
            executors.shutdown(5000);
        }
    }

    @Test
    void predictedColumnProviderCompletesFutureOnError() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final BaselineSampler failingSampler = new BaselineSampler() {
            private void fail() {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new AssertionError("synthetic native error");
            }

            @Override
            public boolean biomes(final int scale, final int x, final int z, final int w, final int h, final int[] out) {
                fail();
                return false;
            }

            @Override
            public boolean heights(final int x4, final int z4, final int w, final int h, final int[] outY) {
                fail();
                return false;
            }

            @Override
            public boolean overviewHeights(
                final int x, final int z, final int w, final int h, final int step, final int[] outY
            ) {
                fail();
                return false;
            }

            @Override
            public boolean endHeights(final int x4, final int z4, final int w, final int h, final int[] outY) {
                fail();
                return false;
            }
        };

        final PredictedColumnProvider provider = new PredictedColumnProvider(failingSampler, 123L, null, false);
        final AtomicReference<Throwable> t1Error = new AtomicReference<>();
        final AtomicReference<CompositeColumnView.K1Column> t2Result = new AtomicReference<>();
        final Thread t1 = new Thread(() -> {
            try {
                provider.sampleColumn(0, 0);
            } catch (final Throwable t) {
                t1Error.set(t);
            }
        });
        final Thread t2 = new Thread(() -> t2Result.set(provider.sampleColumn(0, 0)));

        t1.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        t2.start();
        Thread.sleep(50L);
        release.countDown();
        t1.join(5000);
        t2.join(5000);
        assertFalse(t1.isAlive());
        assertFalse(t2.isAlive(), "Concurrent joiner must not deadlock when sampler throws an Error");
        assertTrue(t1Error.get() instanceof AssertionError);
        assertEquals(CompositeColumnView.K1Column.UNKNOWN, t2Result.get());
    }

    @Test
    void tickAccelerationLockSupportsNegativeTimestampsAndConsecutiveIntervals() {
        final TickAccelerationLock lock = new TickAccelerationLock();
        long t = -10_000L;
        long day = 6_000L;
        // Alternating fast/normal intervals are NOT consecutive and must not trigger the lock.
        for (int i = 0; i < 8; i++) {
            final long dd = (i % 2 == 0) ? 8L : 2L;
            assertFalse(lock.update(t, day, 20.0f, false),
                "Non-consecutive fast intervals must not trigger lock");
            t += 100L;
            day += dd;
        }
        // Consecutive fast intervals starting at negative timestamps must trigger the lock.
        boolean locked = false;
        for (int i = 0; i < 6; i++) {
            locked = lock.update(t, day, 20.0f, false);
            t += 100L;
            day += 6L;
        }
        assertTrue(locked, "Sustained consecutive fast intervals at negative nowMs must trigger lock");
        // Stable normal speed at negative timestamps stays locked until 3s elapses, then unlocks.
        for (int i = 0; i < 20; i++) {
            t += 100L;
            day += 2L;
            assertTrue(lock.update(t, day, 20.0f, false));
        }
        t += 1_500L;
        day += 30L;
        assertFalse(lock.update(t, day, 20.0f, false), "Must unlock after 3s normal speed at negative nowMs");

        // DaylightAtmosphere.TickAccelerationGuard: negative timestamps, day wrap, /time set ignore, rollback.
        final DaylightAtmosphere.TickAccelerationGuard guard = new DaylightAtmosphere.TickAccelerationGuard();
        assertFalse(guard.update(-5_000L, 1_000L, 20.0f, false));
        assertFalse(guard.update(-3_500L, 11_000L, 20.0f, false), "Huge one-shot /time set jump must be ignored");
        assertFalse(guard.update(-2_500L, 23_980L, 20.0f, false));
        assertTrue(guard.update(-1_000L, 70L, 20.0f, false), "Day-cycle wrap acceleration must lock");
        assertFalse(guard.update(-2_000L, 70L, 20.0f, false), "Clock rollback must reset guard");
    }

    @Test
    void sessionTokenGuardFiltersStaleMutationsAndSessionChangeClearsPredictedCache() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = true;
        config.obliqueShowPrediction = true;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        final AtomicInteger samplerCreations = new AtomicInteger();
        final PredictionState predState = new PredictionState();
        predState.setSeed(42L, 21);
        try {
            final SessionGuard.Session s1 = new SessionGuard.Session(80L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(s1);
            worlds.current().put(
                MapLayer.SURFACE,
                makeK1Snapshot(0, 0, 80L, (short) 64, makeFlatShell(64, 0xFF66AA44, 1L), 1L),
                SampleSource.REAL_LIVE
            );
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                predState, executors.side(),
                (mcVer, seed, nativeDim, flags) -> {
                    samplerCreations.incrementAndGet();
                    return new BaselineSampler() {
                        @Override
                        public boolean biomes(final int scale, final int x, final int z, final int w, final int h, final int[] out) {
                            Arrays.fill(out, 1);
                            return true;
                        }

                        @Override
                        public boolean heights(final int x4, final int z4, final int w, final int h, final int[] outY) {
                            Arrays.fill(outY, 64);
                            return true;
                        }

                        @Override
                        public boolean endHeights(final int x4, final int z4, final int w, final int h, final int[] outY) {
                            Arrays.fill(outY, 0);
                            return true;
                        }
                    };
                },
                () -> true
            );
            oblique.onSessionChanged(s1);

            final ObliqueTileKey tileA = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
            );
            final DaylightAtmosphere.HourPreset p14 = DaylightAtmosphere.presetForHour(14);
            oblique.setViewport(MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 0, -1, -1, 32f, -32f, List.of(tileA), null);
            oblique.requestTile(tileA);
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()));
            oblique.resolveSynchronizedShadowSlot(p14);
            assertTrue(awaitTrue(() -> {
                final var s = oblique.shadowState(tileA);
                return s != null && s.isSlotComputed(3);
            }, 5000));

            // Stale session token (79 != 80) must be ignored by all mutation handlers.
            oblique.setShadowsEnabled(false);
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));
            final var stateBefore = oblique.shadowState(tileA);
            final long revBefore = stateBefore.revision();
            oblique.onChunksChanged(79L, DimensionId.OVERWORLD, MapLayer.SURFACE, List.of(ChunkDelta.fullColumn(0, 0)));
            oblique.onShellsChanged(79L, DimensionId.OVERWORLD, MapLayer.SURFACE, List.of(ChunkDelta.fullColumn(0, 0)));
            oblique.onRegionsLoaded(79L, DimensionId.OVERWORLD, MapLayer.SURFACE, List.of(new RegionCoord(0, 0)));
            assertTrue(oblique.isTileCurrent(tileA), "Stale session mutations must not invalidate active tiles");
            assertEquals(revBefore, oblique.shadowState(tileA).revision(),
                "Stale session mutations must not advance shadow revision");
            assertTrue(oblique.shadowState(tileA).computedMask() != 0);
            assertTrue(uploadBus.drainUploads(16).isEmpty(),
                "Stale session mutations must not schedule a base tile recompose");

            // Matching session token (80) must invalidate and trigger a fresh base tile upload.
            // Do not assert transient !isTileCurrent(tileA): onChunksChanged dispatches an async
            // recompose immediately, which can finish before the assertion under scheduler jitter.
            oblique.onChunksChanged(80L, DimensionId.OVERWORLD, MapLayer.SURFACE, List.of(ChunkDelta.fullColumn(0, 0)));
            final var stateAfter = oblique.shadowState(tileA);
            assertTrue(stateAfter != stateBefore || stateAfter.revision() > revBefore,
                "Matching session chunk delta must invalidate shadow state");
            assertEquals(0, stateAfter.computedMask());
            assertTrue(awaitUpload(uploadBus, tileA, new HashSet<>()),
                "Matching session chunk delta must trigger a fresh base tile upload");
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));

            // Session change clears cached predicted provider (verified when native library is present).
            if (NativeLib.available()) {
                final int countSession1 = samplerCreations.get();
                assertTrue(countSession1 >= 1);
                final SessionGuard.Session s2 = new SessionGuard.Session(81L, WORLD, DimensionId.OVERWORLD);
                worlds.switchSession(s2);
                oblique.onSessionChanged(s2);
                oblique.createColumnView(tileA);
                assertEquals(countSession1 + 1, samplerCreations.get(),
                    "onSessionChanged must clear cachedPredictedProvider");
            }
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void coarseK1PlatformWithoutResidentShellStaysSolid() {
        // K=1 columns carry no thickness, so a deck 117 blocks above the ocean is indistinguishable
        // from a tower and must stay watertight down to the foreground horizon like any other cliff.
        final CompositeColumnView view = k1OceanWorld(
            0, 2, -20, 16, DECK_K1, (wx, wz) -> wx >= 16 && wx < 28 && wz >= 64 && wz < 76
        );
        assertEquals("W:0-168 P:168-256", coarseColumnRuns(coarseNorthTile(2, view), 22));
    }

    @Test
    void coarseK1SteepIslandReturningToWaterStaysSolid() {
        // LOD 2 (1 block/px): a 30-block island with 40-block sheer shores. The ocean behind it
        // projects under the island, so a non-solid cliff shows water above the shoreline at py 238.
        final CompositeColumnView lod2 = k1OceanWorld(
            0, 2, -20, 16, CLIFF_K1, (wx, wz) -> wz >= 10 && wz < 40
        );
        assertEquals("W:0-185 L:185-238 W:238-256", coarseColumnRuns(coarseNorthTile(2, lod2), 22));

        // LOD 4 (4 blocks/px): the same island scaled up must not change shape with the sample step.
        final CompositeColumnView lod4 = k1OceanWorld(
            4, 6, -20, 16, CLIFF_K1, (wx, wz) -> wz >= -200 && wz < -50
        );
        final String runs = coarseColumnRuns(coarseNorthTile(4, lod4), 22);
        assertTrue(runs.endsWith("W:184-199 L:199-234 W:234-256"),
            "LOD 4 island must be solid down to the shoreline at py 234 (got \"" + runs + "\")");
    }

    @Test
    void coarseResidentShellColumnsMatchTheHillshadeSeedAtTheTileEdge() {
        // Uniform forest: a 4-block canopy at Y=80..77 over ground at Y=64, K=1 surface at the canopy
        // top. Every pixel column must render identically, including px=0, whose left neighbour is
        // the K=1 seed rather than the shell sweep of the previous pixel column.
        final CompositeColumnView view = new CompositeColumnView();
        final CompositeColumnView.K1Column canopy = new CompositeColumnView.K1Column(
            true, false, (short) 80, 0xFF2E7D32, 0xFF1B4D1E, false, 0, 80, 0xFF1B4D1E, 0
        );
        for (int cz = -26; cz <= 24; cz++) {
            for (int cx = -1; cx <= 16; cx++) {
                final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                final ChunkShell.Builder shell = new ChunkShell.Builder(
                    ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L
                );
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        cols[(lz << 4) | lx] = canopy;
                        shell.addSegment(lx, lz, 80, 4, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                            0xFF2E7D32, 0xFF1B4D1E, 15, 0, 16);
                        shell.addSegment(lx, lz, 64, 60, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                            0xFF6B8E3F, 0xFF4E6B2C, 15, 0, 12);
                    }
                }
                view.putK1Chunk(cx, cz, cols);
                view.putChunkShell(cx, cz, shell.build());
            }
        }
        final ObliqueTileKey key = new ObliqueTileKey(
            WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, 0
        );
        final ObliqueTileRasterizer.BaseTileResult res = ObliqueTileRasterizer.rasterizeBaseTile(
            key, ObliqueProjection.liteDefault(CardinalYaw.NORTH), view, new ObliqueTileRasterizer.Scratch()
        );
        final int[] px0 = coarsePixelColumn(res, 0);
        final int[] px1 = coarsePixelColumn(res, 1);
        final int differingPy = Arrays.mismatch(px0, px1);
        assertTrue(differingPy < 0, () -> "px=0 (seeded from K=1) must match px=1 (seeded from the shell sweep),"
            + " but py=" + differingPy + " differs: " + Integer.toHexString(px0[differingPy])
            + " vs " + Integer.toHexString(px1[differingPy]));
    }

    @Test
    void coarseResidentShellFloatingPlatformShowsOceanDirectlyBelow() {
        final CompositeColumnView view = new CompositeColumnView();
        final CompositeColumnView.K1Column ocean = new CompositeColumnView.K1Column(
            true, false, (short) 63, 0xFF2058B8, 0xFF1A4898, true, 12, 51, 0xFF3A4A58, 0
        );
        final CompositeColumnView.K1Column platform = new CompositeColumnView.K1Column(
            true, false, (short) 180, 0xFFF4F4F4, 0xFF909090, false, 0, 180, 0xFF909090, 0
        );
        for (int cz = -20; cz <= 16; cz++) {
            for (int cx = 0; cx <= 2; cx++) {
                final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                final ChunkShell.Builder shellBuilder = (cx == 1 && cz == 4)
                    ? new ChunkShell.Builder(ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L)
                    : null;
                if (shellBuilder != null) {
                    shellBuilder.chunkWaterArgb(0xFF2058B8);
                }
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        final int wx = (cx << 4) + lx;
                        final int wz = (cz << 4) + lz;
                        final boolean onPlatform = wx >= 16 && wx < 28 && wz >= 64 && wz < 76;
                        cols[(lz << 4) | lx] = onPlatform ? platform : ocean;
                        if (shellBuilder != null) {
                            if (onPlatform) {
                                // 2-block-thick floating deck at Y=180..179 above ocean Y=63
                                shellBuilder.addSegment(lx, lz, 180, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                    0xFFF4F4F4, 0xFF909090, 15, 0, 16);
                            }
                            shellBuilder.addSegment(lx, lz, 63, 1, ShellShape.FLUID_SURFACE, (short) 0,
                                (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                                0xFF2058B8, 0xFF1A4898, 15, 0, 16);
                            shellBuilder.addSegment(lx, lz, 51, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                                0xFF3A4A58, 0xFF2A3642, 0, 0, 16);
                        }
                    }
                }
                view.putK1Chunk(cx, cz, cols);
                if (shellBuilder != null) {
                    view.putChunkShell(cx, cz, shellBuilder.build());
                }
            }
        }
        final ObliqueProjection proj = ObliqueProjection.liteDefault(CardinalYaw.NORTH);
        final ObliqueTileKey key = new ObliqueTileKey(
            WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, -1
        );
        final ObliqueTileRasterizer.BaseTileResult res = ObliqueTileRasterizer.rasterizeBaseTile(
            key, proj, view, new ObliqueTileRasterizer.Scratch()
        );
        final int px = 22;
        int greyWallPixels = 0;
        int blueOceanBelowPixels = 0;
        int lowestPlatformPy = -1;
        for (int py = 0; py < ObliqueTileRasterizer.BASE_SIZE; py++) {
            final int argb = res.basePixels256()[py * ObliqueTileRasterizer.BASE_SIZE + px];
            final int r = (argb >>> 16) & 0xFF;
            final int g = (argb >>> 8) & 0xFF;
            final int b = argb & 0xFF;
            assertTrue(argb != 0xFF141822, "Must not leave void gap below resident shell platform at py=" + py);
            if (r > 220 && g > 220 && b > 220) {
                lowestPlatformPy = Math.max(lowestPlatformPy, py);
            } else if (Math.abs(r - g) < 8 && Math.abs(g - b) < 8 && r >= 70 && r <= 170) {
                greyWallPixels++;
                lowestPlatformPy = Math.max(lowestPlatformPy, py);
            } else if (lowestPlatformPy >= 0 && b > r + 25 && b > g) {
                blueOceanBelowPixels++;
            }
        }
        assertTrue(greyWallPixels <= 4,
            "Resident ChunkShell floating deck must keep its exact thin side wall (got " + greyWallPixels + " px)");
        assertTrue(blueOceanBelowPixels >= 50,
            "Ocean directly below the resident shell deck must be visible (got " + blueOceanBelowPixels + " px)");
    }

    @Test
    void coarseHillshadeRespondsToBothDepthAndLateralSlopes() {
        final CompositeColumnView view = new CompositeColumnView();
        // Flat baseline on x in [0, 32), lateral ridge rising left->right on x in [40, 52),
        // and falling left->right on x in [60, 72) at y=64..76.
        for (int cz = -2; cz <= 16; cz++) {
            for (int cx = 0; cx <= 5; cx++) {
                final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        final int wx = (cx << 4) + lx;
                        int y = 64;
                        if (wx >= 40 && wx < 52) {
                            y = 64 + (wx - 40); // rising +X => sun-shadowed side (dU > 0)
                        } else if (wx >= 60 && wx < 72) {
                            y = 76 - (wx - 60); // falling +X => sun-facing side (dU < 0)
                        }
                        cols[(lz << 4) | lx] = new CompositeColumnView.K1Column(
                            true, false, (short) y, 0xFF80A040, 0xFF607830, false, 0, y, 0xFF607830, 0
                        );
                    }
                }
                view.putK1Chunk(cx, cz, cols);
            }
        }
        final ObliqueProjection proj = ObliqueProjection.liteDefault(CardinalYaw.NORTH);
        final ObliqueTileKey key = new ObliqueTileKey(
            WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, 0
        );
        final ObliqueTileRasterizer.BaseTileResult res = ObliqueTileRasterizer.rasterizeBaseTile(
            key, proj, view, new ObliqueTileRasterizer.Scratch()
        );
        final int py = 60;
        final int flatGreen = (res.basePixels256()[py * ObliqueTileRasterizer.BASE_SIZE + 16] >>> 8) & 0xFF;
        final int shadowSlopeGreen = (res.basePixels256()[py * ObliqueTileRasterizer.BASE_SIZE + 46] >>> 8) & 0xFF;
        final int sunSlopeGreen = (res.basePixels256()[py * ObliqueTileRasterizer.BASE_SIZE + 66] >>> 8) & 0xFF;
        assertEquals(0xA0, flatGreen, "Flat terrain must keep exact unshaded base color");
        assertTrue(sunSlopeGreen > flatGreen + 4,
            "Sun-facing lateral slope must be brighter than flat (" + sunSlopeGreen + " vs " + flatGreen + ")");
        assertTrue(shadowSlopeGreen < flatGreen - 6,
            "Shadow-facing lateral slope must be darker than flat (" + shadowSlopeGreen + " vs " + flatGreen + ")");
    }

    @Test
    void coarseK1SteepCoastalCliffOverWaterStaysWatertight() {
        final CompositeColumnView view = new CompositeColumnView();
        final CompositeColumnView.K1Column ocean = new CompositeColumnView.K1Column(
            true, false, (short) 63, 0xFF2058B8, 0xFF1A4898, true, 12, 51, 0xFF3A4A58, 0
        );
        // 40-block sheer coastal plateau rising straight from ocean and never dropping back to water.
        final CompositeColumnView.K1Column cliff = new CompositeColumnView.K1Column(
            true, false, (short) 103, 0xFFB85C28, 0xFF7A3A1E, false, 0, 103, 0xFF7A3A1E, 0
        );
        for (int cz = -20; cz <= 16; cz++) {
            for (int cx = 0; cx <= 2; cx++) {
                final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        final int wz = (cz << 4) + lz;
                        cols[(lz << 4) | lx] = wz < 40 ? cliff : ocean;
                    }
                }
                view.putK1Chunk(cx, cz, cols);
            }
        }
        final ObliqueProjection proj = ObliqueProjection.liteDefault(CardinalYaw.NORTH);
        final ObliqueTileKey key = new ObliqueTileKey(
            WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, -1
        );
        final ObliqueTileRasterizer.BaseTileResult res = ObliqueTileRasterizer.rasterizeBaseTile(
            key, proj, view, new ObliqueTileRasterizer.Scratch(), true
        );
        final int px = 22;
        int cliffFrontHits = 0;
        for (int py = 0; py < ObliqueTileRasterizer.BASE_SIZE; py++) {
            final int argb = res.basePixels256()[py * ObliqueTileRasterizer.BASE_SIZE + px];
            assertTrue(argb != 0xFF141822, "Steep coastal cliff must never leak void at py=" + py);
            if ((py & 1) == 0) {
                final byte flags = res.hitBuffer().surfaceFlags[(py >>> 1) * ObliqueTileRasterizer.SHADOW_SIZE + (px >>> 1)];
                if ((flags & ObliqueTileRasterizer.SurfaceHitBuffer.HIT_FRONT_FACE) != 0) {
                    cliffFrontHits++;
                }
            }
        }
        assertTrue(cliffFrontHits >= 10,
            "Steep coastal cliff must record solid front-face shadow hits (got " + cliffFrontHits + ")");
    }

    @Test
    void waterOverlayAppliesTimeOfDaySheenAndSuppressesUnderShadow() {
        final ObliqueTileRasterizer.SurfaceHitBuffer hits = new ObliqueTileRasterizer.SurfaceHitBuffer();
        // Populate sunlit water texels across a range of world coordinates so ripple crests appear
        for (int sy = 0; sy < ObliqueTileRasterizer.SHADOW_SIZE; sy++) {
            for (int sx = 0; sx < ObliqueTileRasterizer.SHADOW_SIZE; sx++) {
                final int idx = sy * ObliqueTileRasterizer.SHADOW_SIZE + sx;
                hits.setHit(idx, sx + 0.5, 62.875f, sy + 0.5);
                hits.surfaceFlags[idx] = (byte) (ObliqueTileRasterizer.SurfaceHitBuffer.HIT_VALID
                    | ObliqueTileRasterizer.SurfaceHitBuffer.HIT_WATER);
            }
        }
        final int[] overlay14 = ObliqueShadowCache.unpackRgba8Overlay(
            null, DaylightAtmosphere.presetForHour(14), hits, null
        );
        final int[] overlay18 = ObliqueShadowCache.unpackRgba8Overlay(
            null, DaylightAtmosphere.presetForHour(18), hits, null
        );
        int minA14 = 255, maxA14 = 0, minA18 = 255, maxA18 = 0;
        for (int i = 0; i < overlay14.length; i++) {
            final int a14 = (overlay14[i] >>> 24) & 0xFF;
            final int a18 = (overlay18[i] >>> 24) & 0xFF;
            if (a14 < minA14) minA14 = a14;
            if (a14 > maxA14) maxA14 = a14;
            if (a18 < minA18) minA18 = a18;
            if (a18 > maxA18) maxA18 = a18;
        }
        assertTrue(maxA14 > minA14 + 8, "14:00 sunlit water must show ripple glint variation (" + minA14 + ".." + maxA14 + ")");
        assertTrue(maxA18 > maxA14, "18:00 sunset water reflection must be richer than 14:00 (" + maxA18 + " vs " + maxA14 + ")");
        // Check color temperature: 14:00 is cool sky-cyan (B > R), 18:00 is warm golden-amber (R > B)
        final int sample14 = overlay14[20 * ObliqueTileRasterizer.SHADOW_SIZE + 20];
        final int sample18 = overlay18[20 * ObliqueTileRasterizer.SHADOW_SIZE + 20];
        assertTrue((sample14 & 0xFF) > ((sample14 >>> 16) & 0xFF), "14:00 water sheen should be cool sky-tinted");
        assertTrue(((sample18 >>> 16) & 0xFF) > (sample18 & 0xFF), "18:00 water sheen should be warm sunset-tinted");

        // Fully shadowed water must emit shadow tint rather than bright water sheen
        final ObliqueShadowCache.TileShadowSlots slots = new ObliqueShadowCache.TileShadowSlots();
        final int slot14 = DaylightAtmosphere.presetForHour(14).shadowSlot();
        final byte[] allShadow = new byte[ObliqueShadowCache.BYTES_PER_SLOT];
        Arrays.fill(allShadow, (byte) 0xFF);
        slots.commitSlot(slot14, slots.generation(), allShadow);
        final int[] shadowed14 = ObliqueShadowCache.unpackRgba8Overlay(
            slots, DaylightAtmosphere.presetForHour(14), hits, null
        );
        final int darkPx = shadowed14[20 * ObliqueTileRasterizer.SHADOW_SIZE + 20];
        assertTrue(((darkPx >>> 16) & 0xFF) < 40 && ((darkPx >>> 8) & 0xFF) < 40,
            "Shadowed water must keep dark shadow RGB instead of bright sheen");
    }

    @Test
    void waterOverlayAppliesSoftContactAoAlongShorelineAndNotOpenOcean() {
        final CompositeColumnView view = new CompositeColumnView();
        final CompositeColumnView.K1Column ocean = new CompositeColumnView.K1Column(
            true, false, (short) 62, 0xFF2058B8, 0xFF1A4898, true, 12, 50, 0xFF3A4A58, 0
        );
        final CompositeColumnView.K1Column pierWall = new CompositeColumnView.K1Column(
            true, false, (short) 66, 0xFF8C6E48, 0xFF6B5233, false, 0, 66, 0xFF6B5233, 0
        );
        final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                // Raised pier wall along x=4; water everywhere else
                cols[(lz << 4) | lx] = (lx == 4) ? pierWall : ocean;
            }
        }
        view.putK1Chunk(0, 0, cols);

        final ObliqueTileRasterizer.SurfaceHitBuffer hits = new ObliqueTileRasterizer.SurfaceHitBuffer();
        // idx 0: water directly adjacent to pierWall at (5, 62, 8)
        hits.setHit(0, 5.5, 62.875f, 8.5);
        hits.surfaceFlags[0] = (byte) (ObliqueTileRasterizer.SurfaceHitBuffer.HIT_VALID
            | ObliqueTileRasterizer.SurfaceHitBuffer.HIT_WATER);
        // idx 1: open ocean water far from pierWall at (12, 62, 8)
        hits.setHit(1, 12.5, 62.875f, 8.5);
        hits.surfaceFlags[1] = (byte) (ObliqueTileRasterizer.SurfaceHitBuffer.HIT_VALID
            | ObliqueTileRasterizer.SurfaceHitBuffer.HIT_WATER);

        // Use fully shadowed slots so we isolate the AO contribution cleanly (sheen is suppressed under shadow)
        final ObliqueShadowCache.TileShadowSlots slots = new ObliqueShadowCache.TileShadowSlots();
        final int slot14 = DaylightAtmosphere.presetForHour(14).shadowSlot();
        final byte[] allShadow = new byte[ObliqueShadowCache.BYTES_PER_SLOT];
        Arrays.fill(allShadow, (byte) 0xFF);
        slots.commitSlot(slot14, slots.generation(), allShadow);

        final int[] overlay = ObliqueShadowCache.unpackRgba8Overlay(
            slots, DaylightAtmosphere.presetForHour(14), hits, view
        );
        final int shoreA = (overlay[0] >>> 24) & 0xFF;
        final int openOceanA = (overlay[1] >>> 24) & 0xFF;
        assertTrue(shoreA > openOceanA + 4,
            "Water next to raised pier/shoreline must receive contact AO (" + shoreA + " vs " + openOceanA + ")");
    }

    @Test
    void shellEventsInvalidateCoarseTilesThatReadResidentShells() throws Exception {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = false;
        final ViewportPinRegistry pins = new ViewportPinRegistry();
        final TileUploadBus uploadBus = new TileUploadBus();
        final WorldMutationBus mutations = new WorldMutationBus();
        try {
            final SessionGuard.Session session = new SessionGuard.Session(90L, WORLD, DimensionId.OVERWORLD);
            worlds.switchSession(session);
            final MapWorld world = worlds.current();
            // K=1 columns only: the LOD 2 tile composes before the chunk's shell exists.
            world.put(MapLayer.SURFACE, makeK1Snapshot(0, 0, 90L, (short) 64, null, 1L), SampleSource.REAL_LIVE);
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, uploadBus, pins, () -> null,
                new PredictionState(), () -> false
            );
            mutations.subscribe(oblique);
            final ObliqueTileKey lod2 = new ObliqueTileKey(
                WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, -1
            );
            oblique.requestTile(lod2);
            assertTrue(awaitUpload(uploadBus, lod2, new HashSet<>()));
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));

            // Live shell capture lands after the K=1 columns.
            assertTrue(world.putChunkShell(
                MapLayer.SURFACE, 90L, 0, 0, makeFlatShell(64, 0xFF66AA44, 2L), new int[4]
            ));
            mutations.fireShellsChanged(
                90L, DimensionId.OVERWORLD, MapLayer.SURFACE, List.of(new ChunkDelta(0, 0, 64, 68))
            );
            assertTrue(awaitUpload(uploadBus, lod2, new HashSet<>()),
                "A landed shell must invalidate and recompose the LOD 2 tiles that read it");
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));

            // Frame 2 hydration from disk is announced per region.
            mutations.fireRegionShellsHydrated(90L, DimensionId.OVERWORLD, MapLayer.Type.SURFACE, 0, 0);
            assertTrue(awaitUpload(uploadBus, lod2, new HashSet<>()),
                "Region shell hydration must invalidate and recompose coarse tiles");
            assertTrue(awaitTrue(oblique::isIdleForTest, 5000));
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void coarseHillshadeIsSeamlessAcrossTileBoundaryForEveryYaw() {
        // A 1:1 ramp along the view's u axis crosses the seam between tiles (0, 0) and (1, 0). px=255
        // of the left tile and px=0 of the right one sit on the same slope, so the K=1 seed standing
        // in for px=-1 must hand px=0 the ramp height instead of leaving it unshaded like flat ground.
        final int flat = 0xFF80A040;
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            final CompositeColumnView view = new CompositeColumnView();
            int minWx = Integer.MAX_VALUE;
            int maxWx = Integer.MIN_VALUE;
            int minWz = Integer.MAX_VALUE;
            int maxWz = Integer.MIN_VALUE;
            // View-space footprint of both tiles: u in [-1, 512), rz in [-410, 390).
            for (final double[] corner : new double[][] {{-1, -410}, {512, -410}, {-1, 390}, {512, 390}}) {
                final int wx = (int) Math.floor(yaw.viewToWorldX(corner[0], corner[1]));
                final int wz = (int) Math.floor(yaw.viewToWorldZ(corner[0], corner[1]));
                minWx = Math.min(minWx, wx);
                maxWx = Math.max(maxWx, wx);
                minWz = Math.min(minWz, wz);
                maxWz = Math.max(maxWz, wz);
            }
            for (int cz = minWz >> 4; cz <= maxWz >> 4; cz++) {
                for (int cx = minWx >> 4; cx <= maxWx >> 4; cx++) {
                    final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                    for (int lz = 0; lz < 16; lz++) {
                        for (int lx = 0; lx < 16; lx++) {
                            final int wx = (cx << 4) + lx;
                            final int wz = (cz << 4) + lz;
                            final int rise = Math.max(0, Math.min(64, (int) yaw.worldToRx(wx, wz) - 224));
                            cols[(lz << 4) | lx] = new CompositeColumnView.K1Column(
                                true, false, (short) (64 + rise), flat, 0xFF607830, false, 0, 64 + rise,
                                0xFF607830, 0
                            );
                        }
                    }
                    view.putK1Chunk(cx, cz, cols);
                }
            }
            final ObliqueProjection proj = ObliqueProjection.liteDefault(yaw);
            final ObliqueTileRasterizer.Scratch scratch = new ObliqueTileRasterizer.Scratch();
            final ObliqueTileRasterizer.BaseTileResult left = ObliqueTileRasterizer.rasterizeBaseTile(
                new ObliqueTileKey(WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, yaw, 2, 0, 0),
                proj, view, scratch
            );
            final ObliqueTileRasterizer.BaseTileResult right = ObliqueTileRasterizer.rasterizeBaseTile(
                new ObliqueTileKey(WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, yaw, 2, 1, 0),
                proj, view, scratch
            );
            final int leftEdge = coarseTopPixel(left, 255);
            final int rightEdge = coarseTopPixel(right, 0);
            assertTrue(leftEdge != flat, yaw + ": the ramp must be shaded away from flat ground");
            assertEquals(leftEdge, rightEdge, yaw + ": hillshade must continue across the tile seam");
            assertEquals(rightEdge, coarseTopPixel(right, 1),
                yaw + ": px=0 must match its interior neighbour");
        }
    }

    private static final int COARSE_VOID_ARGB = 0xFF141822;
    private static final CompositeColumnView.K1Column OCEAN_K1 = new CompositeColumnView.K1Column(
        true, false, (short) 63, 0xFF2058B8, 0xFF1A4898, true, 12, 51, 0xFF3A4A58, 0
    );
    private static final CompositeColumnView.K1Column CLIFF_K1 = new CompositeColumnView.K1Column(
        true, false, (short) 103, 0xFFB85C28, 0xFF7A3A1E, false, 0, 103, 0xFF7A3A1E, 0
    );
    private static final CompositeColumnView.K1Column DECK_K1 = new CompositeColumnView.K1Column(
        true, false, (short) 180, 0xFFF4F4F4, 0xFF909090, false, 0, 180, 0xFF909090, 0
    );

    /** K=1-only ocean world with {@code land} columns where {@code landAt} holds; no shells. */
    private static CompositeColumnView k1OceanWorld(
        final int minCx, final int maxCx, final int minCz, final int maxCz,
        final CompositeColumnView.K1Column land, final BiPredicate<Integer, Integer> landAt
    ) {
        final CompositeColumnView view = new CompositeColumnView();
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        cols[(lz << 4) | lx] = landAt.test((cx << 4) + lx, (cz << 4) + lz) ? land : OCEAN_K1;
                    }
                }
                view.putK1Chunk(cx, cz, cols);
            }
        }
        return view;
    }

    /** Rasterizes north-facing tile {@code (0, -1)} at {@code lod} from {@code view}. */
    private static ObliqueTileRasterizer.BaseTileResult coarseNorthTile(
        final int lod, final CompositeColumnView view
    ) {
        return ObliqueTileRasterizer.rasterizeBaseTile(
            new ObliqueTileKey(WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, lod, 0, -1),
            ObliqueProjection.liteDefault(CardinalYaw.NORTH), view, new ObliqueTileRasterizer.Scratch()
        );
    }

    /** The 256 base pixels of column {@code px}, top row first. */
    private static int[] coarsePixelColumn(final ObliqueTileRasterizer.BaseTileResult res, final int px) {
        final int[] column = new int[ObliqueTileRasterizer.BASE_SIZE];
        for (int py = 0; py < column.length; py++) {
            column[py] = res.basePixels256()[py * ObliqueTileRasterizer.BASE_SIZE + px];
        }
        return column;
    }

    /**
     * Run-length summary of column {@code px}: {@code V} void, {@code W} water, {@code L} warm land,
     * {@code P} neutral grey, for example {@code "W:0-185 L:185-238 W:238-256"}.
     */
    private static String coarseColumnRuns(final ObliqueTileRasterizer.BaseTileResult res, final int px) {
        final int[] column = coarsePixelColumn(res, px);
        final StringBuilder runs = new StringBuilder();
        char kind = 0;
        int start = 0;
        for (int py = 0; py <= column.length; py++) {
            final char next = py == column.length ? 0 : coarsePixelKind(column[py]);
            if (next != kind) {
                if (kind != 0) {
                    runs.append(kind).append(':').append(start).append('-').append(py).append(' ');
                }
                kind = next;
                start = py;
            }
        }
        return runs.toString().trim();
    }

    private static int coarseTopPixel(final ObliqueTileRasterizer.BaseTileResult res, final int px) {
        for (final int argb : coarsePixelColumn(res, px)) {
            if (argb != COARSE_VOID_ARGB) {
                return argb;
            }
        }
        return COARSE_VOID_ARGB;
    }

    private static char coarsePixelKind(final int argb) {
        final int r = (argb >>> 16) & 0xFF;
        final int g = (argb >>> 8) & 0xFF;
        final int b = argb & 0xFF;
        if (argb == COARSE_VOID_ARGB) {
            return 'V';
        }
        if (b > r + 25 && b > g) {
            return 'W';
        }
        if (r > g && r > b + 30) {
            return 'L';
        }
        if (Math.abs(r - g) < 8 && Math.abs(g - b) < 8) {
            return 'P';
        }
        return '?';
    }
}
