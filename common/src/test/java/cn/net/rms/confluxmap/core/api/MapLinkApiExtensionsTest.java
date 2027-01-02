package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.ActionApi;
import cn.net.rms.confluxmap.api.EventRegistration;
import cn.net.rms.confluxmap.api.IconApi;
import cn.net.rms.confluxmap.api.MapDataApi;
import cn.net.rms.confluxmap.api.MarkerApi;
import cn.net.rms.confluxmap.api.OverlayApi;
import cn.net.rms.confluxmap.api.OverlayApi.ApiPolygon;
import cn.net.rms.confluxmap.api.OverlayApi.Point2D;
import cn.net.rms.confluxmap.api.PositionApi;
import cn.net.rms.confluxmap.api.PositionApi.ApiPosition;
import cn.net.rms.confluxmap.api.TerrainApi;
import cn.net.rms.confluxmap.api.TerrainApi.ExternalTerrainChunk;
import cn.net.rms.confluxmap.api.TerrainApi.TerrainWriteResult;
import cn.net.rms.confluxmap.bridge.GameBridge;
import cn.net.rms.confluxmap.bridge.PlayerView;
import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointAvailability;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.predict.PredictionTileService;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldMutationListener;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.waypoint.WaypointService;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioral, geometric, concurrency, and disk-persistence tests covering all three
 * Issue #342 API extensions: icons & dynamic positions, hole-supporting polygon overlays,
 * and external terrain chunk writes.
 */
final class MapLinkApiExtensionsTest {
    private static final WorldIdentity WORLD = new WorldIdentity("server", "maplink-test");
    private static final DimensionId OVERWORLD = DimensionId.OVERWORLD;
    private static final DimensionId NETHER = DimensionId.NETHER;

    @TempDir
    Path tempDir;

    private final AtomicLong clockMs = new AtomicLong(1_000L);
    private MapExecutors executors;
    private SessionGuard guard;
    private MapWorldService mapWorlds;
    private RegionCacheService regionCaches;
    private WorldMutationBus mutations;
    private CustomMarkerService markers;
    private CustomIconService icons;
    private DynamicPositionService positions;
    private PolygonOverlayService overlays;
    private ExternalTerrainService terrain;
    private ConfluxMapApiImpl api;

    @BeforeEach
    void setUp() {
        executors = new MapExecutors();
        guard = new SessionGuard();
        mapWorlds = new MapWorldService();
        mutations = new WorldMutationBus();
        regionCaches = new RegionCacheService(
            tempDir.resolve("cache"), mapWorlds, executors, mutations,
            new ViewportPinRegistry(), LogManager.getLogger()
        );
        final DaylightModel daylight = new DaylightModel();
        final TileService tiles = new TileService(mapWorlds, executors, new ConfluxConfig(), daylight);
        final PredictionTileService prediction = new PredictionTileService(guard, new PredictionState(), executors, tiles);
        final WaypointService waypoints = new WaypointService(tempDir.resolve("waypoints"), executors, LogManager.getLogger());
        markers = new CustomMarkerService(LogManager.getLogger());
        icons = new CustomIconService();
        positions = new DynamicPositionService(clockMs::get);
        overlays = new PolygonOverlayService();
        terrain = new ExternalTerrainService(
            guard, mapWorlds, regionCaches, mutations, tempDir.resolve("cache"), LogManager.getLogger()
        );
        final GameBridge bridge = new GameBridge() {
            @Override public SessionGuard.Session session() { return guard.current(); }
            @Override public Optional<PlayerView> player(final float tickDelta) { return Optional.empty(); }
            @Override public boolean isCameraDetached() { return false; }
            @Override public boolean isOnRenderThread() { return true; }
            @Override public void runOnRenderThread(final Runnable task) { task.run(); }
        };
        final ActionApi noopActions = new ActionApi() {
            @Override public void openFullscreenMap() {}
            @Override public void closeFullscreenMap() {}
            @Override public void openWaypointList() {}
            @Override public void openWaypointEditor(final UUID id) {}
            @Override public CompletableFuture<TeleportResult> requestTeleport(final UUID id) {
                return CompletableFuture.completedFuture(TeleportResult.NO_SESSION);
            }
            @Override public LayerOverride layerOverride() { return LayerOverride.AUTO; }
            @Override public void setLayerOverride(final LayerOverride override) {}
            @Override public MapDataApi.ApiLayer activeLayer() { return MapDataApi.ApiLayer.SURFACE; }
        };
        api = new ConfluxMapApiImpl(
            "test", bridge, waypoints, guard, mapWorlds, tiles, prediction, daylight,
            markers, icons, positions, overlays, terrain, noopActions,
            List::of, () -> new SharedWaypointAvailability(false, false, false)
        );
    }

    @AfterEach
    void tearDown() {
        api.shutdown();
        regionCaches.onSessionChanged(SessionGuard.Session.NONE);
        executors.shutdown(2000L);
    }

    @Test
    void newApiFacadesDoNotLeakInternalServiceMethods() {
        assertEquals(Set.of("registerIcon", "unregisterIcon", "hasIcon"), publicMethodsOf(api.icons()));
        assertEquals(Set.of("registerSource", "positions"), publicMethodsOf(api.positions()));
        assertEquals(Set.of("registerLayer", "polygons"), publicMethodsOf(api.overlays()));
        assertEquals(Set.of("writeChunks", "writeChunk"), publicMethodsOf(api.terrain()));
    }

    @Test
    void iconRegistryCopiesPixelsReplacesSafelyAndGuardsStaleHandles() {
        final int[] pixels = new int[] {0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFFFFFFFF};
        final EventRegistration first = api.icons().registerIcon("maplink", "alex", 2, 2, pixels);
        pixels[0] = 0; // Mutating caller array must not affect stored snapshot.

        assertTrue(api.icons().hasIcon("maplink", "alex"));
        final CustomIconService.IconImage firstImg = icons.find("maplink", "alex");
        assertNotNull(firstImg);
        assertEquals(0xFFFF0000, firstImg.argb()[0]);

        // Replace in place and verify closing stale handle does NOT remove the replacement.
        final int[] updated = new int[] {0xFF112233, 0xFF445566, 0xFF778899, 0xFFAABBCC};
        final EventRegistration second = api.icons().registerIcon("maplink", "alex", 2, 2, updated);
        first.close();
        assertTrue(api.icons().hasIcon("maplink", "alex"));
        final CustomIconService.IconImage secondImg = icons.find("maplink", "alex");
        assertNotNull(secondImg);
        assertTrue(secondImg.revision() > firstImg.revision());
        assertEquals(0xFF112233, secondImg.argb()[0]);

        second.close();
        assertFalse(api.icons().hasIcon("maplink", "alex"));
        assertNull(icons.find("maplink", "alex"));

        // Validation guards.
        assertFalse(api.icons().hasIcon(null, "alex"));
        assertFalse(api.icons().unregisterIcon("maplink", null));
        assertThrows(IllegalArgumentException.class, () -> api.icons().registerIcon("", "k", 1, 1, new int[1]));
        assertThrows(IllegalArgumentException.class, () -> api.icons().registerIcon("o", "k", 0, 1, new int[0]));
        assertThrows(
            IllegalArgumentException.class,
            () -> api.icons().registerIcon("o", "k", IconApi.MAX_ICON_SIZE + 1, 1, new int[IconApi.MAX_ICON_SIZE + 1])
        );
        assertThrows(IllegalArgumentException.class, () -> api.icons().registerIcon("o", "k", 2, 2, new int[3]));
    }

    @Test
    void staticMarkerIconKeyFlowsThroughRenderMarkers() {
        final MarkerApi.ApiMarker withIcon = new MarkerApi.ApiMarker(
            "home", "minecraft:overworld", 10, 64, 20, "Home", 0xFF2ECC71,
            null, true, true, 0, "icon:home"
        );
        try (var ignored = api.markers().registerProvider("maplink", () -> List.of(withIcon))) {
            markers.tick();
            final List<CustomMarkerService.RenderMarker> rendered = markers.renderMarkers(OVERWORLD, true);
            assertEquals(1, rendered.size());
            assertEquals("maplink", rendered.get(0).ownerId());
            assertEquals("icon:home", rendered.get(0).iconKey());
        }
    }

    @Test
    void dynamicPositionsInterpolateSmoothlySnapOnTeleportAndEnforceOwnership() {
        try (PositionApi.PositionSource source = api.positions().registerSource("maplink")) {
            assertThrows(IllegalStateException.class, () -> api.positions().registerSource("maplink"));

            clockMs.set(1_000L);
            source.publish(List.of(new ApiPosition(
                "player-1", "minecraft:overworld", 0.0, 64.0, 0.0,
                "Alex", 350f, 0xFF3498DB, "avatar:alex", null, true, true, 1
            )));

            clockMs.set(1_100L);
            source.publish(List.of(new ApiPosition(
                "player-1", "minecraft:overworld", 10.0, 74.0, -20.0,
                "Alex", 10f, 0xFF3498DB, "avatar:alex", null, true, true, 1
            )));

            // Halfway between t=1100 and t=1200 (interval 100ms): alpha = 0.5.
            final List<DynamicPositionService.RenderPosition> mid = positions.renderPositions(OVERWORLD, true, 1_150L);
            assertEquals(1, mid.size());
            assertEquals(5.0, mid.get(0).x(), 1e-6);
            assertEquals(69.0, mid.get(0).y(), 1e-6);
            assertEquals(-10.0, mid.get(0).z(), 1e-6);
            // Shortest arc from 350° to 10° passes through 0° (360°).
            assertEquals(360f, mid.get(0).yawDegrees(), 1e-3f);
            assertEquals("avatar:alex", mid.get(0).iconKey());

            // Past interval clamps to latest sample.
            final List<DynamicPositionService.RenderPosition> end = positions.renderPositions(OVERWORLD, false, 1_500L);
            assertEquals(10.0, end.get(0).x(), 1e-6);

            // Large teleport jump (> 256 blocks) snaps immediately instead of streaking.
            clockMs.set(1_200L);
            source.publish(List.of(new ApiPosition(
                "player-1", "minecraft:overworld", 1000.0, 64.0, 1000.0,
                "Alex", 0f, 0xFF3498DB, "avatar:alex", null, true, true, 1
            )));
            final List<DynamicPositionService.RenderPosition> snapped = positions.renderPositions(OVERWORLD, true, 1_250L);
            assertEquals(1000.0, snapped.get(0).x(), 1e-6);
            assertEquals(1000.0, snapped.get(0).z(), 1e-6);

            source.clear();
            assertTrue(api.positions().positions().isEmpty());
        }

        // Closed source rejects publish and releases ownerId.
        final PositionApi.PositionSource closed = api.positions().registerSource("maplink");
        closed.close();
        assertThrows(IllegalStateException.class, () -> closed.publish(List.of()));
    }

    @Test
    void polygonTriangulatorHandlesConcaveShapesHolesMultipleHolesAndLargeBatches() {
        // 1. Donut: 100x100 square with a 40x40 centered hole -> exact area = 10000 - 1600 = 8400.
        final List<Point2D> outer = List.of(
            new Point2D(0, 0), new Point2D(100, 0), new Point2D(100, 100), new Point2D(0, 100)
        );
        final List<Point2D> hole = List.of(
            new Point2D(30, 30), new Point2D(70, 30), new Point2D(70, 70), new Point2D(30, 70)
        );
        final PolygonTriangulator.Triangulation donut = PolygonTriangulator.triangulate(outer, List.of(hole));
        assertNotNull(donut);
        assertEquals(8400.0, totalTriangleArea(donut), 1e-6);
        // Label anchor must fall inside solid ring, NOT inside the hole (30..70, 30..70).
        final boolean labelInsideHole = donut.labelX() > 30.0 && donut.labelX() < 70.0
            && donut.labelZ() > 30.0 && donut.labelZ() < 70.0;
        assertFalse(labelInsideHole, "label anchor should lie on solid fill, not inside the hole");

        // 2. Two holes: 100x100 minus two 20x20 holes -> 10000 - 800 = 9200.
        final List<Point2D> hole1 = List.of(
            new Point2D(10, 10), new Point2D(30, 10), new Point2D(30, 30), new Point2D(10, 30)
        );
        final List<Point2D> hole2 = List.of(
            new Point2D(60, 60), new Point2D(80, 60), new Point2D(80, 80), new Point2D(60, 80)
        );
        final PolygonTriangulator.Triangulation twoHoles = PolygonTriangulator.triangulate(outer, List.of(hole1, hole2));
        assertNotNull(twoHoles);
        assertEquals(9200.0, totalTriangleArea(twoHoles), 1e-6);

        // 3. Concave L-shape: 100x100 minus top-right 50x50 -> 7500.
        final List<Point2D> lShape = List.of(
            new Point2D(0, 0), new Point2D(100, 0), new Point2D(100, 50),
            new Point2D(50, 50), new Point2D(50, 100), new Point2D(0, 100)
        );
        final PolygonTriangulator.Triangulation concave = PolygonTriangulator.triangulate(lShape, List.of());
        assertNotNull(concave);
        assertEquals(7500.0, totalTriangleArea(concave), 1e-6);

        // 4. Stress test: 250 polygons x 200 vertices each (50,000 total vertices) via OverlayApi.
        final List<ApiPolygon> batch = new ArrayList<>(250);
        for (int p = 0; p < 250; p++) {
            final List<Point2D> circle = new ArrayList<>(200);
            final double cx = (p % 25) * 100.0;
            final double cz = (p / 25) * 100.0;
            for (int v = 0; v < 200; v++) {
                final double angle = (v / 200.0) * Math.PI * 2.0;
                circle.add(new Point2D(cx + Math.cos(angle) * 40.0, cz + Math.sin(angle) * 40.0));
            }
            batch.add(new ApiPolygon(
                "poly-" + p, "minecraft:overworld", circle, null,
                0x403498DB, 0xFF3498DB, 1.5f, null, false, true, p % 5
            ));
        }
        try (OverlayApi.OverlayLayer layer = api.overlays().registerLayer("claims")) {
            assertThrows(IllegalStateException.class, () -> api.overlays().registerLayer("claims"));
            layer.publish(batch);
            final List<PolygonOverlayService.CompiledPolygon> compiled = overlays.renderPolygons(OVERWORLD, false);
            assertEquals(250, compiled.size());
            assertTrue(overlays.renderPolygons(OVERWORLD, true).isEmpty());
            assertEquals(250, api.overlays().polygons().size());
            for (final PolygonOverlayService.CompiledPolygon poly : compiled) {
                assertTrue(poly.triangleIndices().length >= 3);
            }
        }
        assertTrue(api.overlays().polygons().isEmpty());
    }

    @Test
    void polygonTriangulatorHandlesDegenerateInputsWithoutHangingOrThrowing() {
        // Collinear zero-area polygon.
        final List<Point2D> collinear = List.of(
            new Point2D(0, 0), new Point2D(10, 0), new Point2D(20, 0)
        );
        final PolygonTriangulator.Triangulation collinearTri = PolygonTriangulator.triangulate(collinear, List.of());
        assertNotNull(collinearTri);
        assertEquals(0.0, totalTriangleArea(collinearTri), 1e-6);

        // Self-intersecting bowtie polygon.
        final List<Point2D> bowtie = List.of(
            new Point2D(0, 0), new Point2D(10, 10), new Point2D(10, 0), new Point2D(0, 10)
        );
        assertNotNull(PolygonTriangulator.triangulate(bowtie, List.of()));

        // Duplicate closing vertex & consecutive duplicates.
        final List<Point2D> dupClosing = List.of(
            new Point2D(0, 0), new Point2D(0, 0), new Point2D(10, 0),
            new Point2D(10, 10), new Point2D(0, 10), new Point2D(0, 0)
        );
        final PolygonTriangulator.Triangulation dupTri = PolygonTriangulator.triangulate(dupClosing, List.of());
        assertNotNull(dupTri);
        assertEquals(100.0, totalTriangleArea(dupTri), 1e-6);

        // Non-finite coordinates rejected cleanly.
        assertNull(PolygonTriangulator.triangulate(
            List.of(new Point2D(Double.NaN, 0), new Point2D(10, 0), new Point2D(10, 10)),
            List.of()
        ));

        // Hole outside outer ring does not crash.
        final List<Point2D> outer = List.of(
            new Point2D(0, 0), new Point2D(20, 0), new Point2D(20, 20), new Point2D(0, 20)
        );
        final List<Point2D> outsideHole = List.of(
            new Point2D(50, 50), new Point2D(60, 50), new Point2D(60, 60), new Point2D(50, 60)
        );
        assertNotNull(PolygonTriangulator.triangulate(outer, List.of(outsideHole)));
    }

    @Test
    void externalTerrainRespectsLocalPriorityFiresMutationsAndPersistsAcrossSessions() {
        // Without session -> NO_SESSION.
        final ExternalTerrainChunk chunk = externalChunk("minecraft:overworld", 0, 0, (short) 72, 0xFF5D9B47);
        assertEquals(
            TerrainWriteResult.Status.NO_SESSION,
            api.terrain().writeChunk(chunk).join().status()
        );
        assertEquals(
            TerrainWriteResult.Status.INVALID,
            api.terrain().writeChunk(null).join().status()
        );

        // Start session and write external chunk (0, 0) + pre-existing REAL_LIVE chunk (1, 0).
        final SessionGuard.Session session1 = guard.begin(WORLD, OVERWORLD);
        mapWorlds.switchSession(session1);
        regionCaches.onSessionChanged(session1);

        final AtomicInteger mutationEvents = new AtomicInteger();
        mutations.subscribe(new WorldMutationListener() {
            @Override
            public void onChunksChanged(
                final long token,
                final DimensionId dimension,
                final MapLayer layer,
                final List<ChunkDelta> deltas
            ) {
                mutationEvents.addAndGet(deltas.size());
            }
        });

        // Capture a local REAL_LIVE chunk at (1, 0) with height 90.
        mapWorlds.current().put(
            MapLayer.SURFACE, realChunk(1, 0, session1.token(), (short) 90), SampleSource.REAL_LIVE
        );

        // Write external chunks at (0, 0) and (1, 0): (0, 0) must succeed, (1, 0) must be skipped!
        final ExternalTerrainChunk attemptOverwrite = externalChunk(
            "minecraft:overworld", 1, 0, (short) 50, 0xFFFF0000
        );
        final TerrainWriteResult result = api.terrain().writeChunks(List.of(chunk, attemptOverwrite)).join();
        assertEquals(TerrainWriteResult.Status.APPLIED, result.status());
        assertEquals(1, result.acceptedChunks());
        assertEquals(1, result.skippedChunks());
        assertEquals(1, mutationEvents.get());

        // Verify live queries: (0, 0) has external height 72, (1, 0) retains REAL_LIVE height 90.
        assertTrue(api.mapData().hasExploredChunk("minecraft:overworld", MapDataApi.ApiLayer.SURFACE, 0, 0));
        assertEquals(72, api.mapData().surfaceYAt("minecraft:overworld", MapDataApi.ApiLayer.SURFACE, 4, 4).getAsInt());
        assertEquals(90, api.mapData().surfaceYAt("minecraft:overworld", MapDataApi.ApiLayer.SURFACE, 20, 4).getAsInt());
        assertTrue(api.mapData().biomeAt("minecraft:overworld", MapDataApi.ApiLayer.SURFACE, 4, 4).isEmpty());

        // Verify tile composition renders non-black green terrain (identity tint 0xFFFFFFFF, not 0).
        final int[] tilePixels = api.mapData().snapshotTile(MapDataApi.ApiLayer.SURFACE, 0, 0, 0).join();
        final int pixel = tilePixels[4 * 256 + 4];
        final int red = (pixel >>> 16) & 0xFF;
        final int green = (pixel >>> 8) & 0xFF;
        final int blue = pixel & 0xFF;
        assertEquals(0xFF, (pixel >>> 24) & 0xFF);
        assertTrue(green > red && green > blue && green > 80,
            () -> "Expected shaded green pixel for 0xFF5D9B47, got 0x" + Integer.toHexString(pixel));

        // Non-persistent layer (CAVE) writes to memory without creating orphan disk files.
        final ExternalTerrainChunk caveChunk = new ExternalTerrainChunk(
            "minecraft:overworld", MapDataApi.ApiLayer.CAVE, 0, 0,
            filledInt(0xFF808080), filledShort((short) 20), null
        );
        assertEquals(TerrainWriteResult.Status.APPLIED, api.terrain().writeChunk(caveChunk).join().status());
        assertFalse(Files.exists(tempDir.resolve("cache")
            .resolve("server_maplink-test")
            .resolve("minecraft_overworld")
            .resolve("cave_auto")
            .resolve("r.0.0.cfr")));

        // Also write an off-dimension Nether chunk while Overworld is active -> persists directly to disk.
        final ExternalTerrainChunk netherChunk = externalChunk(
            "minecraft:the_nether", 0, 0, (short) 128, 0xFF7F3F3F
        );
        final TerrainWriteResult netherRes = api.terrain().writeChunk(netherChunk).join();
        assertEquals(TerrainWriteResult.Status.APPLIED, netherRes.status());
        assertEquals(1, netherRes.acceptedChunks());

        // End session and reopen a fresh session on the same world WITHOUT preloading region (0, 0):
        // verify the read-before-merge barrier loads REAL_CACHED chunk (1, 0) from disk BEFORE
        // applying an external write, so cached local data can never be overwritten!
        guard.end();
        regionCaches.onSessionChanged(guard.current());
        mapWorlds.switchSession(guard.current());

        final SessionGuard.Session session2 = guard.begin(WORLD, OVERWORLD);
        mapWorlds.switchSession(session2);
        regionCaches.onSessionChanged(session2);

        final ExternalTerrainChunk overwriteCached = externalChunk(
            "minecraft:overworld", 1, 0, (short) 33, 0xFF111111
        );
        final TerrainWriteResult barrierResult = api.terrain().writeChunk(overwriteCached).join();
        assertEquals(TerrainWriteResult.Status.APPLIED, barrierResult.status());
        assertEquals(0, barrierResult.acceptedChunks());
        assertEquals(1, barrierResult.skippedChunks());

        assertEquals(72, api.mapData().surfaceYAt("minecraft:overworld", MapDataApi.ApiLayer.SURFACE, 4, 4).getAsInt());
        assertEquals(90, api.mapData().surfaceYAt("minecraft:overworld", MapDataApi.ApiLayer.SURFACE, 20, 4).getAsInt());

        // A later REAL_LIVE capture always overrides previously persisted IMPORTED external terrain.
        assertTrue(mapWorlds.current().put(
            MapLayer.SURFACE, realChunk(0, 0, session2.token(), (short) 105), SampleSource.REAL_LIVE
        ));
        assertEquals(105, api.mapData().surfaceYAt("minecraft:overworld", MapDataApi.ApiLayer.SURFACE, 4, 4).getAsInt());

        // Switch to Nether and confirm the off-dimension external write persisted on disk too.
        final SessionGuard.Session netherSession = guard.begin(WORLD, NETHER);
        mapWorlds.switchSession(netherSession);
        regionCaches.onSessionChanged(netherSession);
        regionCaches.current().awaitRegionLoadedStrict(MapLayer.Type.NETHER_CEILING, 0, 0).join();
        assertEquals(
            128,
            api.mapData().surfaceYAt("minecraft:the_nether", MapDataApi.ApiLayer.NETHER_CEILING, 2, 2).getAsInt()
        );

        // Calling writeChunk after shutdown returns a completed future instead of throwing RejectedExecutionException.
        api.shutdown();
        assertEquals(
            TerrainWriteResult.Status.NO_SESSION,
            api.terrain().writeChunk(chunk).join().status()
        );
    }

    private static int[] filledInt(final int value) {
        final int[] arr = new int[TerrainApi.COLUMNS_PER_CHUNK];
        Arrays.fill(arr, value);
        return arr;
    }

    private static short[] filledShort(final short value) {
        final short[] arr = new short[TerrainApi.COLUMNS_PER_CHUNK];
        Arrays.fill(arr, value);
        return arr;
    }

    private static Set<String> publicMethodsOf(final Object facade) {
        return Arrays.stream(facade.getClass().getMethods())
            .filter(m -> m.getDeclaringClass() != Object.class)
            .map(Method::getName)
            .collect(Collectors.toSet());
    }

    private static double totalTriangleArea(final PolygonTriangulator.Triangulation tri) {
        final double[] v = tri.verticesXZ();
        final int[] idx = tri.triangleIndices();
        double total = 0.0;
        for (int t = 0; t + 2 < idx.length; t += 3) {
            final int i0 = idx[t] * 2;
            final int i1 = idx[t + 1] * 2;
            final int i2 = idx[t + 2] * 2;
            total += 0.5 * Math.abs(
                (v[i1] - v[i0]) * (v[i2 + 1] - v[i0 + 1]) - (v[i2] - v[i0]) * (v[i1 + 1] - v[i0 + 1])
            );
        }
        return total;
    }

    private static ExternalTerrainChunk externalChunk(
        final String dimensionId,
        final int chunkX,
        final int chunkZ,
        final short height,
        final int argb
    ) {
        final int[] colors = new int[TerrainApi.COLUMNS_PER_CHUNK];
        final short[] heights = new short[TerrainApi.COLUMNS_PER_CHUNK];
        Arrays.fill(colors, argb);
        Arrays.fill(heights, height);
        return new ExternalTerrainChunk(dimensionId, null, chunkX, chunkZ, colors, heights, null);
    }

    private static ChunkSnapshot realChunk(
        final int chunkX,
        final int chunkZ,
        final long token,
        final short height
    ) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        final String[] biomeId = new String[ChunkSnapshot.COLUMNS];
        final byte[] fluidDepth = new byte[ChunkSnapshot.COLUMNS];
        final int[] baseArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] tintArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] overlayArgb = new int[ChunkSnapshot.COLUMNS];
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        final byte[] light = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, height);
        Arrays.fill(biomeId, "minecraft:plains");
        Arrays.fill(baseArgb, 0xFF708090);
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        Arrays.fill(light, (byte) 15);
        return new ChunkSnapshot(
            chunkX, chunkZ, token, 1L, surfaceY, biomeId, fluidDepth,
            baseArgb, tintArgb, overlayArgb, kind, light
        );
    }
}
