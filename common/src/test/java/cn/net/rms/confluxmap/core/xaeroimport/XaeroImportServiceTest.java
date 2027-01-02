package cn.net.rms.confluxmap.core.xaeroimport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.cache.RegionFileCodec;
import cn.net.rms.confluxmap.core.cache.RegionFileWriter;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** End-to-end coverage of {@link XaeroImportService}: scan, disk merge, priority. */
class XaeroImportServiceTest {
    private static final Logger LOGGER = LogManager.getLogger("XaeroImportServiceTest");

    private static final XaeroColumnBaker BAKER = (column, worldX, worldZ, waterDepth, biomeId, ceiling) -> {
        if (!column.isGrassSurface() && column.surface() != null
            && column.surface().id().equals("minecraft:air")) {
            return XaeroColumnBaker.Baked.voidColumn();
        }
        return new XaeroColumnBaker.Baked(
            0xFF112233, 0xFF445566, 0xFFFFFFFF, 0, 0, SurfaceKind.LAND, (short) column.height()
        );
    };

    private static XaeroColumn[] uniform(final int height) {
        final XaeroColumn[] columns = new XaeroColumn[256];
        for (int i = 0; i < columns.length; i++) {
            columns[i] = new XaeroColumn(
                XaeroBlockState.of("minecraft:stone"), height, XaeroColumn.NO_TOP_HEIGHT, 0,
                "minecraft:plains", List.of());
        }
        return columns;
    }

    /** Writes a Xaero region whose tile slot (tileX, tileZ) carries columns of the given height. */
    private static void writeXaeroRegion(
        final Path layerFolder, final int regionX, final int regionZ,
        final int tileX, final int tileZ, final int height
    ) throws IOException {
        final XaeroRegionWriter writer = new XaeroRegionWriter(new XaeroSaveFormat(5, 8));
        final XaeroRegionWriter.Tile tile = new XaeroRegionWriter.Tile(
            0, 0, tileX, tileZ, uniform(height));
        final String name = regionX + "_" + regionZ + ".zip";
        try (OutputStream out = Files.newOutputStream(layerFolder.resolve(name))) {
            writer.write(out, List.of(tile));
        }
    }

    private static void awaitTerminal(final XaeroImportService service) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            final XaeroImportService.Progress progress = service.progress();
            if (progress.state() != XaeroImportService.State.IDLE
                && progress.state() != XaeroImportService.State.RUNNING) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("import did not finish");
    }

    @TempDir
    Path tempDir;

    @Test
    void scanMatchesAddressContainerAndCountsRegions() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/null/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegion(layer, 0, 0, 1, 2, 70);
        writeXaeroRegion(layer, -1, 0, 0, 0, 71);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER);
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER);

            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            assertEquals("Multiplayer_127.0.0.1", result.container());
            assertEquals(1, result.dimensions().size());
            assertEquals(2, result.dimensions().get(0).regionCount());

            assertNull(service.scan(tempDir, "other.example.org:25565", false));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void scanListsEveryLayerAcrossMatchingContainersForSubworldServers() throws Exception {
        final Path current = tempDir.resolve("xaero/world-map/Multiplayer_play.example.org");
        final Path overworld = current.resolve("null");
        final Path defaultLayer = overworld.resolve("mw$default");
        final Path lobbyLayer = overworld.resolve("mw0,1,0");
        final Path resourceLayer = overworld.resolve("mw$5");
        final Path emptyLayer = overworld.resolve("mw$empty");
        Files.createDirectories(defaultLayer);
        Files.createDirectories(lobbyLayer);
        Files.createDirectories(resourceLayer);
        Files.createDirectories(emptyLayer);
        writeXaeroRegion(defaultLayer, 0, 0, 0, 0, 64);
        writeXaeroRegion(lobbyLayer, 0, 0, 0, 0, 65);
        writeXaeroRegion(lobbyLayer, 1, 0, 0, 0, 66);
        writeXaeroRegion(resourceLayer, 0, 0, 0, 0, 67);
        Files.writeString(overworld.resolve("dimension_config.txt"), "mw$5=Resource\n");

        final Path legacyNether = tempDir.resolve("XaeroWorldMap/Multiplayer_play.example.org/DIM-1");
        final Path netherLayer = legacyNether.resolve("mw$default");
        Files.createDirectories(netherLayer);
        writeXaeroRegion(netherLayer, 0, 0, 0, 0, 70);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER
            );

            final XaeroImportService.ScanResult result =
                service.scan(tempDir, "play.example.org:25565", false);
            assertNotNull(result);
            assertEquals(2, result.containers().size());
            final List<XaeroImportService.DimensionPlan> overworldPlans = result.dimensions().stream()
                .filter(plan -> plan.dimension().equals(DimensionId.OVERWORLD))
                .toList();
            assertEquals(3, overworldPlans.size());
            final Map<String, XaeroImportService.DimensionPlan> byLayer = overworldPlans.stream()
                .collect(java.util.stream.Collectors.toMap(
                    XaeroImportService.DimensionPlan::layerId, plan -> plan
                ));
            assertEquals(1, byLayer.get("mw$default").regionCount());
            assertEquals(2, byLayer.get("mw0,1,0").regionCount());
            assertEquals("Resource", byLayer.get("mw$5").layerDisplayName());
            assertTrue(overworldPlans.stream().allMatch(
                plan -> plan.container().equals("Multiplayer_play.example.org")
            ));
            assertEquals(1, result.dimensions().stream()
                .filter(plan -> plan.dimension().equals(DimensionId.NETHER))
                .count());

            // Deleting the stale combined map leaves the remaining layers discoverable.
            Files.delete(defaultLayer.resolve("0_0.zip"));
            final XaeroImportService.ScanResult rescanned =
                service.scan(tempDir, "play.example.org:25565", false);
            assertNotNull(rescanned);
            assertTrue(rescanned.dimensions().stream()
                .filter(plan -> plan.dimension().equals(DimensionId.OVERWORLD))
                .noneMatch(plan -> plan.layerId().equals("mw$default")));
            assertEquals(2, rescanned.dimensions().stream()
                .filter(plan -> plan.dimension().equals(DimensionId.OVERWORLD))
                .count());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void importsOffSessionDimensionStraightToDiskCache() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        // Tile slot (1, 2) of chunk (0,0) = cache chunk (1, 2) in cache region (0, 0).
        writeXaeroRegion(layer, 0, 0, 1, 2, 70);
        // A tile in a neighboring cache region bucket: chunk (17, 3) -> region (1, 0), local (1, 3).
        final XaeroRegionWriter writer = new XaeroRegionWriter(new XaeroSaveFormat(5, 8));
        final XaeroRegionWriter.Tile neighbor = new XaeroRegionWriter.Tile(1, 0, 1, 3, uniform(90));
        try (OutputStream out = Files.newOutputStream(layer.resolve("0_1.zip"))) {
            writer.write(out, List.of(neighbor));
        }

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER);
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER);
            final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
            // Live session is in the overworld; the nether plan must take the disk path.
            mapWorlds.switchSession(new SessionGuard.Session(1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD));

            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            final XaeroImportService.DimensionPlan nether = result.dimensions().stream()
                .filter(plan -> plan.dimension().path().equals("the_nether"))
                .findFirst().orElseThrow();
            service.start(nether);
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.DONE, progress.state());
            assertEquals(2, progress.processedRegions());
            assertEquals(2, progress.importedChunks());

            final Path worldDir = WorldStorageMigration.directory(tempDir, world, LOGGER);
            final Path regionFile = worldDir.resolve("minecraft_the_nether").resolve("nether_roof")
                .resolve("r.0.0.cfr");
            assertTrue(Files.isRegularFile(regionFile));
            final RegionFileCodec.RegionData data;
            try (InputStream in = Files.newInputStream(regionFile)) {
                data = RegionFileCodec.decode(in, 0, 0, MapLayer.Type.NETHER_CEILING.ordinal());
            }
            final int importedOrdinal = SampleSource.IMPORTED.ordinal();
            assertEquals(importedOrdinal, data.chunkSourceOrdinal()[2 * 16 + 1]);
            // Region-level z-major column index for chunk (1,2), column (x=5, z=2).
            assertEquals(70, data.surfaceY()[(2 * 16 + 2) * 256 + 1 * 16 + 5]);
            // Other chunk slots stay unknown.
            assertEquals(0, data.chunkSourceOrdinal()[0]);
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void importNeverDisplacesExploredChunksOnDisk() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM1/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegion(layer, 0, 0, 0, 0, 64);
        // A tile in the neighboring cache-region bucket: chunk (1, 16) -> region (0, 1), local (1, 0).
        final XaeroRegionWriter writer = new XaeroRegionWriter(new XaeroSaveFormat(5, 8));
        final XaeroRegionWriter.Tile neighbor = new XaeroRegionWriter.Tile(0, 1, 1, 0, uniform(65));
        try (OutputStream out = Files.newOutputStream(layer.resolve("0_1.zip"))) {
            writer.write(out, List.of(neighbor));
        }

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER);
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER);
            final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
            mapWorlds.switchSession(new SessionGuard.Session(1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD));

            final Path worldDir = WorldStorageMigration.directory(tempDir, world, LOGGER);
            final Path endFile = worldDir.resolve("minecraft_the_end").resolve("end").resolve("r.0.0.cfr");
            // Pre-seed cache region (0,0) with two REAL_CACHED chunks; they must survive.
            final byte[] chunkSource = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
            chunkSource[0] = (byte) SampleSource.REAL_CACHED.ordinal();
            chunkSource[1] = (byte) SampleSource.REAL_CACHED.ordinal();
            final int[] seconds = new int[RegionFileCodec.CHUNK_TABLE_ENTRIES];
            final long[] revisions = new long[RegionFileCodec.CHUNK_TABLE_ENTRIES];
            final int columns = RegionFileCodec.COLUMN_COUNT;
            final RegionFileCodec.RegionData existing = new RegionFileCodec.RegionData(
                0, 0, 1L, chunkSource, seconds, revisions,
                filled((short) 300), new byte[columns], kinds(), strings(columns, "minecraft:plains"),
                filledInt(0xFF999999), filledInt(0xFF999999), filledInt(0xFFAAAAAA),
                new int[columns], new int[columns], new byte[columns]
            );
            Files.createDirectories(endFile.getParent());
            assertTrue(RegionFileWriter.writeAtomic(endFile, existing, MapLayer.Type.END_SURFACE.ordinal(), LOGGER));

            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            final XaeroImportService.DimensionPlan end = result.dimensions().stream()
                .filter(plan -> plan.dimension().path().equals("the_end"))
                .findFirst().orElseThrow();
            service.start(end);
            awaitTerminal(service);
            assertEquals(XaeroImportService.State.DONE, service.progress().state());

            final RegionFileCodec.RegionData merged;
            try (InputStream in = Files.newInputStream(endFile)) {
                merged = RegionFileCodec.decode(in, 0, 0, MapLayer.Type.END_SURFACE.ordinal());
            }
            // Real cached chunks keep their source, color and height.
            assertEquals((byte) SampleSource.REAL_CACHED.ordinal(), merged.chunkSourceOrdinal()[0]);
            assertEquals(300, merged.surfaceY()[5]);
            assertEquals(0xFF999999, merged.baseArgb()[5]);
            // No other chunk of this region file was in the import, so it stays unknown.
            assertEquals(0, merged.chunkSourceOrdinal()[8]);

            // The neighbor tile became chunk (1, 36): cache region (0, 2), chunk table slot 65.
            final Path neighborFile = worldDir.resolve("minecraft_the_end").resolve("end").resolve("r.0.2.cfr");
            assertTrue(Files.isRegularFile(neighborFile));
            final RegionFileCodec.RegionData neighborRegion;
            try (InputStream in = Files.newInputStream(neighborFile)) {
                neighborRegion = RegionFileCodec.decode(in, 0, 2, MapLayer.Type.END_SURFACE.ordinal());
            }
            assertEquals((byte) SampleSource.IMPORTED.ordinal(), neighborRegion.chunkSourceOrdinal()[65]);
            assertEquals(65, neighborRegion.surfaceY()[(4 * 16 + 5) * 256 + 1 * 16 + 5]);
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void importedDataLosesToEveryCapturedSource() {
        final MapWorldService mapWorlds = new MapWorldService();
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        mapWorlds.switchSession(new SessionGuard.Session(1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD));
        final cn.net.rms.confluxmap.core.store.MapWorld worldStore = mapWorlds.current();
        final MapLayer surface = new MapLayer(MapLayer.Type.SURFACE, 0);
        final XaeroColumn[] columns = uniform(70);
        final XaeroTileData tile = new XaeroTileData(1, XaeroTileData.SURFACE_CAVE_START, 30, columns);
        final ChunkSnapshot imported = XaeroSnapshotConverter.toSnapshot(tile, 4, 4, 1L, surface, BAKER);

        // Imported data fills unknown chunks.
        assertTrue(worldStore.put(surface, imported, SampleSource.IMPORTED));
        assertEquals(SampleSource.IMPORTED, worldStore.store(surface).region(0, 0).chunkSource(4, 4));
        // A live capture displaces it.
        assertTrue(worldStore.put(surface, imported, SampleSource.REAL_LIVE));
        assertEquals(SampleSource.REAL_LIVE, worldStore.store(surface).region(0, 0).chunkSource(4, 4));
        // Imported data cannot come back over it.
        assertEquals(false, worldStore.put(surface, imported, SampleSource.IMPORTED));
        assertEquals(SampleSource.REAL_LIVE, worldStore.store(surface).region(0, 0).chunkSource(4, 4));
    }

    private static short[] filled(final short value) {        final short[] array = new short[RegionFileCodec.COLUMN_COUNT];
        java.util.Arrays.fill(array, value);
        return array;
    }

    private static int[] filledInt(final int value) {
        final int[] array = new int[RegionFileCodec.COLUMN_COUNT];
        java.util.Arrays.fill(array, value);
        return array;
    }

    private static byte[] kinds() {
        final byte[] array = new byte[RegionFileCodec.COLUMN_COUNT];
        java.util.Arrays.fill(array, (byte) SurfaceKind.LAND.ordinal());
        return array;
    }

    private static String[] strings(final int length, final String value) {
        final String[] array = new String[length];
        java.util.Arrays.fill(array, value);
        return array;
    }

    @Test
    void unreadableExistingRegionFileFailsImportAndPreservesOriginalBytes() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegion(layer, 0, 0, 0, 0, 64);
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        final Path regionFile = WorldStorageMigration.directory(tempDir, world, LOGGER)
            .resolve("minecraft_the_nether").resolve("nether_roof").resolve("r.0.0.cfr");
        Files.createDirectories(regionFile.getParent());
        final byte[] corrupt = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
        Files.write(regionFile, corrupt);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER);
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER);
            mapWorlds.switchSession(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD));

            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            final XaeroImportService.DimensionPlan nether = result.dimensions().stream()
                .filter(plan -> plan.dimension().path().equals("the_nether"))
                .findFirst().orElseThrow();
            service.start(nether);
            awaitTerminal(service);

            assertEquals(XaeroImportService.State.FAILED, service.progress().state());
            assertArrayEquals(corrupt, Files.readAllBytes(regionFile));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void switchingServersMidImportCancelsAndNeverWritesToNewServerLiveOrDisk() throws Exception {
        final Path overworldLayer = tempDir.resolve("xaero/world-map/Multiplayer_a.example.net/null/mw$default");
        final Path netherLayer = tempDir.resolve("xaero/world-map/Multiplayer_a.example.net/DIM-1/mw$default");
        Files.createDirectories(overworldLayer);
        Files.createDirectories(netherLayer);
        writeXaeroRegion(overworldLayer, 0, 0, 0, 0, 70);
        writeXaeroRegion(overworldLayer, 1, 0, 0, 0, 71);
        writeXaeroRegion(netherLayer, 0, 0, 0, 0, 80);
        writeXaeroRegion(netherLayer, 1, 0, 0, 0, 81);

        final WorldIdentity serverA = WorldIdentity.multiplayer("a.example.net:25565");
        final WorldIdentity serverB = WorldIdentity.multiplayer("b.example.net:25565");
        final Path cacheRoot = tempDir.resolve("cache-switch-server");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(cacheRoot, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER);

            // Case 1: Live-dimension (Overworld) import switches from Server A to Server B mid-bake.
            final AtomicBoolean switchedLive = new AtomicBoolean();
            final XaeroColumnBaker liveSwitchingBaker = (column, worldX, worldZ, waterDepth, biomeId, ceiling) -> {
                if (switchedLive.compareAndSet(false, true)) {
                    cache.onSessionChanged(new SessionGuard.Session(
                        2L, serverB, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
                    ));
                }
                return BAKER.bake(column, worldX, worldZ, waterDepth, biomeId, ceiling);
            };
            final XaeroImportService liveService = new XaeroImportService(
                mapWorlds, cache, mutations, cacheRoot, liveSwitchingBaker, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(
                1L, serverA, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult scan = liveService.scan(tempDir, "a.example.net:25565", false);
            assertNotNull(scan);
            final XaeroImportService.DimensionPlan overworldPlan = scan.dimensions().stream()
                .filter(p -> p.dimension().equals(cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD))
                .findFirst().orElseThrow();

            liveService.start(overworldPlan);
            awaitTerminal(liveService);
            executors.io().submit(() -> {}).get();

            assertEquals(XaeroImportService.State.CANCELLED, liveService.progress().state(),
                "live-dimension import must cancel when the player switches servers");
            assertEquals(0, mapWorlds.current().totalRegions(),
                "Server B live MapWorld must remain empty after Server A import cancels");
            final Path serverBDir = WorldStorageMigration.directory(cacheRoot, serverB, LOGGER);
            assertFalse(Files.exists(serverBDir.resolve("minecraft_overworld")),
                "Server B overworld disk cache must remain empty");

            // Case 2: Off-session (Nether) disk import switches from Server A to Server B mid-bake.
            final AtomicBoolean switchedDisk = new AtomicBoolean();
            final XaeroColumnBaker diskSwitchingBaker = (column, worldX, worldZ, waterDepth, biomeId, ceiling) -> {
                if (switchedDisk.compareAndSet(false, true)) {
                    cache.onSessionChanged(new SessionGuard.Session(
                        4L, serverB, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
                    ));
                }
                return BAKER.bake(column, worldX, worldZ, waterDepth, biomeId, ceiling);
            };
            final XaeroImportService diskService = new XaeroImportService(
                mapWorlds, cache, mutations, cacheRoot, diskSwitchingBaker, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(
                3L, serverA, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.DimensionPlan netherPlan = scan.dimensions().stream()
                .filter(p -> p.dimension().equals(cn.net.rms.confluxmap.core.model.DimensionId.NETHER))
                .findFirst().orElseThrow();

            diskService.start(netherPlan);
            awaitTerminal(diskService);
            executors.io().submit(() -> {}).get();

            assertEquals(XaeroImportService.State.CANCELLED, diskService.progress().state(),
                "off-session disk import must cancel when the player switches servers");
            assertFalse(Files.exists(serverBDir.resolve("minecraft_the_nether")),
                "Server B nether disk cache must remain empty");
            final Path serverADir = WorldStorageMigration.directory(cacheRoot, serverA, LOGGER);
            assertFalse(Files.exists(serverADir.resolve("minecraft_the_nether")),
                "aborted region must not write to Server A disk cache after session switch");
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void disconnectingMidImportCancelsInsteadOfReportingDone() throws Exception {
        final Path netherLayer = tempDir.resolve("xaero/world-map/Multiplayer_a.example.net/DIM-1/mw$default");
        Files.createDirectories(netherLayer);
        writeXaeroRegion(netherLayer, 0, 0, 0, 0, 80);
        writeXaeroRegion(netherLayer, 1, 0, 0, 0, 81);

        final WorldIdentity serverA = WorldIdentity.multiplayer("a.example.net:25565");
        final Path cacheRoot = tempDir.resolve("cache-disconnect");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(cacheRoot, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER);

            final AtomicBoolean disconnected = new AtomicBoolean();
            final XaeroColumnBaker disconnectingBaker = (column, worldX, worldZ, waterDepth, biomeId, ceiling) -> {
                if (disconnected.compareAndSet(false, true)) {
                    cache.onSessionChanged(SessionGuard.Session.NONE);
                }
                return BAKER.bake(column, worldX, worldZ, waterDepth, biomeId, ceiling);
            };
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, cacheRoot, disconnectingBaker, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(
                1L, serverA, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult scan = service.scan(tempDir, "a.example.net:25565", false);
            assertNotNull(scan);
            final XaeroImportService.DimensionPlan netherPlan = scan.dimensions().stream()
                .filter(p -> p.dimension().equals(cn.net.rms.confluxmap.core.model.DimensionId.NETHER))
                .findFirst().orElseThrow();

            service.start(netherPlan);
            awaitTerminal(service);

            assertEquals(XaeroImportService.State.CANCELLED, service.progress().state(),
                "disconnecting mid-import must report CANCELLED, never DONE");
            final Path serverADir = WorldStorageMigration.directory(cacheRoot, serverA, LOGGER);
            assertFalse(Files.exists(serverADir.resolve("minecraft_the_nether")),
                "aborted region must not be written to disk after disconnect");
        } finally {
            executors.shutdown(1000L);
        }
    }

    // ---- shared fixture helpers for the regression suites below ----

    private static XaeroRegionWriter.Tile tile(final int tileX, final int tileZ, final int height) {
        return new XaeroRegionWriter.Tile(0, 0, tileX, tileZ, uniform(height));
    }

    private static void writeXaeroRegionTiles(
        final Path layerFolder, final int regionX, final int regionZ,
        final List<XaeroRegionWriter.Tile> tiles
    ) throws IOException {
        final XaeroRegionWriter writer = new XaeroRegionWriter(new XaeroSaveFormat(5, 8));
        try (OutputStream out = Files.newOutputStream(layerFolder.resolve(regionX + "_" + regionZ + ".zip"))) {
            writer.write(out, tiles);
        }
    }

    private static void writeSeedRegion(
        final Path file, final MapLayer.Type type, final int regionX, final int regionZ,
        final short height, final byte[] chunkSource
    ) throws IOException {
        final int[] seconds = new int[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final long[] revisions = new long[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final int columns = RegionFileCodec.COLUMN_COUNT;
        final RegionFileCodec.RegionData data = new RegionFileCodec.RegionData(
            regionX, regionZ, 1L, chunkSource, seconds, revisions,
            filled(height), new byte[columns], kinds(), strings(columns, "minecraft:plains"),
            filledInt(0xFF999999), filledInt(0xFF999999), filledInt(0xFFAAAAAA),
            new int[columns], new int[columns], new byte[columns]
        );
        Files.createDirectories(file.getParent());
        assertTrue(RegionFileWriter.writeAtomic(file, data, type.ordinal(), LOGGER));
    }

    private static RegionFileCodec.RegionData decodeRegion(
        final Path file, final int regionX, final int regionZ, final MapLayer.Type type
    ) throws Exception {
        try (InputStream in = Files.newInputStream(file)) {
            return RegionFileCodec.decode(in, regionX, regionZ, type.ordinal());
        }
    }

    private static XaeroImportService.DimensionPlan planFor(
        final XaeroImportService.ScanResult scan, final String dimensionPath
    ) {
        return scan.dimensions().stream()
            .filter(plan -> plan.dimension().path().equals(dimensionPath))
            .findFirst().orElseThrow();
    }

    // ---- #247: failed writes must fail the import and keep partial counts ----

    @Test
    void dimensionDirectoryWriteFailureFailsImportInsteadOfReportingDone() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegion(layer, 0, 0, 0, 0, 64);
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        final Path worldDir = WorldStorageMigration.directory(tempDir, world, LOGGER);
        Files.createDirectories(worldDir);
        // A regular file where the target dimension directory must be created makes createDirectories fail.
        Files.write(worldDir.resolve("minecraft_the_nether"), new byte[] {1});

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER
            );
            mapWorlds.switchSession(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            service.start(planFor(result, "the_nether"));
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.FAILED, progress.state(),
                "a failed region write must never finish as DONE");
            assertNotNull(progress.message());
            assertTrue(progress.message().contains("r.0.0"),
                "failure message must identify the failing region: " + progress.message());
            assertEquals(0, progress.keptChunks());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void partialWriteFailureFailsImportAndKeepsCountsOfRegionsAlreadyWritten() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegionTiles(layer, 0, 0, List.of(tile(0, 0, 70)));
        writeXaeroRegionTiles(layer, 1, 0, List.of(tile(0, 0, 80)));
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER,
                (file, data, layerOrdinal, logger) -> {
                    if (file.getFileName().toString().equals("r.2.0.cfr")) {
                        return false;
                    }
                    return RegionFileWriter.writeAtomic(file, data, layerOrdinal, logger);
                }
            );
            mapWorlds.switchSession(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            service.start(planFor(result, "the_nether"));
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.FAILED, progress.state());
            assertEquals(2, progress.importedChunks());
            assertEquals(1, progress.keptChunks(), "the already-written region must stay counted");
            assertEquals(1, progress.processedRegions());
            assertTrue(progress.message() != null && progress.message().contains("r.2.0.cfr"),
                "failure message must identify the failing region: " + progress.message());
            final Path worldDir = WorldStorageMigration.directory(tempDir, world, LOGGER);
            assertTrue(Files.isRegularFile(
                worldDir.resolve("minecraft_the_nether").resolve("nether_roof").resolve("r.0.0.cfr")));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void mergeBranchWriteFailureFailsImportAndPreservesExistingRegionBytes() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        // Chunk (1, 0) does not collide with the seeded explored chunk 0, so the merge branch writes.
        writeXaeroRegion(layer, 0, 0, 1, 0, 65);
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        final Path regionFile = WorldStorageMigration.directory(tempDir, world, LOGGER)
            .resolve("minecraft_the_nether").resolve("nether_roof").resolve("r.0.0.cfr");
        final byte[] chunkSource = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        chunkSource[0] = (byte) SampleSource.REAL_CACHED.ordinal();
        writeSeedRegion(regionFile, MapLayer.Type.NETHER_CEILING, 0, 0, (short) 300, chunkSource);
        final byte[] originalBytes = Files.readAllBytes(regionFile);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER,
                (file, data, layerOrdinal, logger) -> false
            );
            mapWorlds.switchSession(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            service.start(planFor(result, "the_nether"));
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.FAILED, progress.state());
            assertEquals(1, progress.importedChunks());
            assertEquals(0, progress.keptChunks());
            assertTrue(progress.message() != null && progress.message().contains("r.0.0"),
                "failure message must identify the failing region: " + progress.message());
            assertArrayEquals(originalBytes, Files.readAllBytes(regionFile));
        } finally {
            executors.shutdown(1000L);
        }
    }

    // ---- #257: accurate merged vs scanned/skipped counts ----

    @Test
    void firstImportCountsEveryScannedChunkAsMerged() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegionTiles(layer, 0, 0, List.of(tile(0, 0, 70), tile(1, 0, 80)));

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER
            );
            final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
            mapWorlds.switchSession(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            service.start(planFor(result, "the_nether"));
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.DONE, progress.state());
            assertEquals(2, progress.importedChunks());
            assertEquals(2, progress.keptChunks());
            assertEquals(0, progress.skippedChunks());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void repeatImportReportsZeroMergedAndAllChunksSkipped() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegionTiles(layer, 0, 0, List.of(tile(0, 0, 70), tile(1, 0, 80)));

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER
            );
            final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
            mapWorlds.switchSession(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            final XaeroImportService.DimensionPlan nether = planFor(result, "the_nether");

            service.start(nether);
            awaitTerminal(service);
            assertEquals(2, service.progress().keptChunks());

            service.start(nether);
            awaitTerminal(service);
            final XaeroImportService.Progress repeat = service.progress();
            assertEquals(XaeroImportService.State.DONE, repeat.state());
            assertEquals(2, repeat.importedChunks());
            assertEquals(0, repeat.keptChunks(), "a repeated import must not claim merged chunks");
            assertEquals(2, repeat.skippedChunks());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void partialExistingImportReportsOnlyNewlyMergedChunks() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegionTiles(layer, 0, 0, List.of(tile(0, 0, 64), tile(1, 0, 65), tile(2, 0, 66)));
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        final Path regionFile = WorldStorageMigration.directory(tempDir, world, LOGGER)
            .resolve("minecraft_the_nether").resolve("nether_roof").resolve("r.0.0.cfr");
        final byte[] chunkSource = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        chunkSource[0] = (byte) SampleSource.REAL_CACHED.ordinal();
        chunkSource[1] = (byte) SampleSource.IMPORTED.ordinal();
        writeSeedRegion(regionFile, MapLayer.Type.NETHER_CEILING, 0, 0, (short) 300, chunkSource);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, BAKER, LOGGER
            );
            mapWorlds.switchSession(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            service.start(planFor(result, "the_nether"));
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.DONE, progress.state());
            assertEquals(3, progress.importedChunks());
            assertEquals(1, progress.keptChunks());
            assertEquals(2, progress.skippedChunks());

            final RegionFileCodec.RegionData merged = decodeRegion(
                regionFile, 0, 0, MapLayer.Type.NETHER_CEILING);
            assertEquals((byte) SampleSource.REAL_CACHED.ordinal(), merged.chunkSourceOrdinal()[0]);
            assertEquals((byte) SampleSource.IMPORTED.ordinal(), merged.chunkSourceOrdinal()[1]);
            assertEquals(300, merged.surfaceY()[2 * 256 + 5]);
            assertEquals(300, merged.surfaceY()[2 * 256 + 16 + 5]);
            assertEquals((byte) SampleSource.IMPORTED.ordinal(), merged.chunkSourceOrdinal()[2]);
            assertEquals(66, merged.surfaceY()[2 * 256 + 32 + 5]);
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void cancelledImportReportsOnlyChunksMergedBeforeStopping() throws Exception {
        final Path layer = tempDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/DIM-1/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegionTiles(layer, 0, 0, List.of(tile(0, 0, 70)));
        writeXaeroRegionTiles(layer, 1, 0, List.of(tile(0, 0, 80)));
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final AtomicReference<XaeroImportService> serviceRef = new AtomicReference<>();
            final AtomicInteger bakedColumns = new AtomicInteger();
            final XaeroColumnBaker cancellingBaker = (column, worldX, worldZ, waterDepth, biomeId, ceiling) -> {
                // 256 columns per tile: cancel as soon as the second region starts baking.
                if (bakedColumns.incrementAndGet() > 256) {
                    final XaeroImportService running = serviceRef.get();
                    if (running != null) {
                        running.cancel();
                    }
                }
                return BAKER.bake(column, worldX, worldZ, waterDepth, biomeId, ceiling);
            };
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, tempDir, cancellingBaker, LOGGER
            );
            serviceRef.set(service);
            mapWorlds.switchSession(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(tempDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            service.start(planFor(result, "the_nether"));
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.CANCELLED, progress.state());
            assertEquals(2, progress.importedChunks());
            assertEquals(1, progress.keptChunks());
            assertEquals(1, progress.skippedChunks());
            assertEquals(1, progress.processedRegions());
            final Path worldDir = WorldStorageMigration.directory(tempDir, world, LOGGER);
            assertTrue(Files.isRegularFile(
                worldDir.resolve("minecraft_the_nether").resolve("nether_roof").resolve("r.0.0.cfr")));
            assertFalse(Files.exists(
                worldDir.resolve("minecraft_the_nether").resolve("nether_roof").resolve("r.2.0.cfr")),
                "cancelled region must not be written");
        } finally {
            executors.shutdown(1000L);
        }
    }

    // ---- #260: live-dimension import waits for cache pre-read before merging ----

    private record LiveImportOutcome(
        XaeroImportService.Progress progress,
        short memoryY,
        SampleSource memorySource,
        short diskY,
        SampleSource diskSource
    ) {}

    private LiveImportOutcome runLiveImportOverExistingImported(final Path root, final boolean preloaded)
        throws Exception {
        final Path gameDir = root.resolve("game");
        final Path layer = gameDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/null/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegion(layer, 0, 0, 0, 0, 90);
        final Path cacheRoot = root.resolve("cache");
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        final Path regionFile = WorldStorageMigration.directory(cacheRoot, world, LOGGER)
            .resolve("minecraft_overworld").resolve("surface").resolve("r.0.0.cfr");
        final byte[] chunkSource = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        chunkSource[0] = (byte) SampleSource.IMPORTED.ordinal();
        writeSeedRegion(regionFile, MapLayer.Type.SURFACE, 0, 0, (short) 70, chunkSource);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                cacheRoot, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, cacheRoot, BAKER, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(gameDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            final XaeroImportService.DimensionPlan overworld = planFor(result, "overworld");

            if (preloaded) {
                for (int dx = 0; dx < 2; dx++) {
                    for (int dz = 0; dz < 2; dz++) {
                        cache.current().awaitRegionLoaded(MapLayer.Type.SURFACE, dx, dz).join();
                    }
                }
                executors.io().submit(() -> {}).get(10, TimeUnit.SECONDS);
                final cn.net.rms.confluxmap.core.store.RegionColumns loaded =
                    mapWorlds.current().store(overworld.layer()).region(0, 0);
                assertNotNull(loaded);
                assertEquals((short) 70, loaded.surfaceYAt(5, 2),
                    "preloaded baseline must be in memory before the import starts");
            } else {
                final CountDownLatch blocked = new CountDownLatch(1);
                final CountDownLatch release = new CountDownLatch(1);
                executors.io().execute(() -> {
                    blocked.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                assertTrue(blocked.await(10, TimeUnit.SECONDS));
                service.start(overworld);
                Thread.sleep(150L);
                final XaeroImportService.Progress waiting = service.progress();
                assertEquals(XaeroImportService.State.RUNNING, waiting.state(),
                    "import must still be waiting for the delayed disk pre-read");
                assertEquals(0, waiting.keptChunks(),
                    "no chunk may be merged before the disk pre-read completes");
                release.countDown();
            }
            if (preloaded) {
                service.start(overworld);
            }
            awaitTerminal(service);
            executors.io().submit(() -> {}).get(10, TimeUnit.SECONDS);
            final XaeroImportService.Progress progress = service.progress();
            final cn.net.rms.confluxmap.core.store.RegionColumns memory =
                mapWorlds.current().store(overworld.layer()).region(0, 0);
            assertNotNull(memory);
            // Re-check after another IO round-trip to prove nothing reverts after DONE.
            executors.io().submit(() -> {}).get(10, TimeUnit.SECONDS);
            assertEquals((short) 90, memory.surfaceYAt(5, 2));
            final RegionFileCodec.RegionData disk = decodeRegion(regionFile, 0, 0, MapLayer.Type.SURFACE);
            return new LiveImportOutcome(
                progress,
                memory.surfaceYAt(5, 2),
                memory.chunkSource(0, 0),
                disk.surfaceY()[(0 * 16 + 2) * 256 + 5],
                SampleSource.byOrdinal(disk.chunkSourceOrdinal()[0])
            );
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void liveImportPreloadedAndDelayedIoBothMergeY90WithoutReverting() throws Exception {
        final Path preloadedRoot = tempDir.resolve("preloaded");
        final Path delayedRoot = tempDir.resolve("delayed");
        final LiveImportOutcome preloaded = runLiveImportOverExistingImported(preloadedRoot, true);
        final LiveImportOutcome delayed = runLiveImportOverExistingImported(delayedRoot, false);

        for (final LiveImportOutcome outcome : List.of(preloaded, delayed)) {
            assertEquals(XaeroImportService.State.DONE, outcome.progress().state());
            assertEquals(1, outcome.progress().importedChunks());
            assertEquals(1, outcome.progress().keptChunks());
            assertEquals(0, outcome.progress().skippedChunks());
            assertEquals((short) 90, outcome.memoryY(), "in-memory terrain must be the new Y=90 copy");
            assertEquals(SampleSource.IMPORTED, outcome.memorySource());
            assertEquals((short) 90, outcome.diskY(), "on-disk terrain must be the new Y=90 copy");
            assertEquals(SampleSource.IMPORTED, outcome.diskSource());
        }
        assertEquals(preloaded.progress().importedChunks(), delayed.progress().importedChunks());
        assertEquals(preloaded.progress().keptChunks(), delayed.progress().keptChunks());
        assertEquals(preloaded.memoryY(), delayed.memoryY());
        assertEquals(preloaded.diskY(), delayed.diskY());
        assertEquals(preloaded.memorySource(), delayed.memorySource());
        assertEquals(preloaded.diskSource(), delayed.diskSource());
    }

    @Test
    void liveImportFailsWhenRegionFlushFailsInsteadOfReportingDone() throws Exception {
        final Path gameDir = tempDir.resolve("live-flush-game");
        final Path layer = gameDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/null/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegion(layer, 0, 0, 0, 0, 90);
        final Path cacheRoot = tempDir.resolve("live-flush-cache");
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        final Path regionPath = WorldStorageMigration.directory(cacheRoot, world, LOGGER)
            .resolve("minecraft_overworld").resolve("surface").resolve("r.0.0.cfr");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                cacheRoot, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final AtomicBoolean blocked = new AtomicBoolean();
            final XaeroColumnBaker blockingBaker = (column, worldX, worldZ, waterDepth, biomeId, ceiling) -> {
                if (blocked.compareAndSet(false, true)) {
                    try {
                        // Wait for the cache pre-read queued before this bake to drain, then make
                        // the target region file unwritable by placing a directory at its path.
                        executors.io().submit(() -> { }).get(10, TimeUnit.SECONDS);
                        Files.createDirectories(regionPath);
                    } catch (final Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return BAKER.bake(column, worldX, worldZ, waterDepth, biomeId, ceiling);
            };
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, cacheRoot, blockingBaker, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(gameDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            service.start(planFor(result, "overworld"));
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.FAILED, progress.state(),
                "a failed live-dimension flush must never report DONE: " + progress.message());
            assertNotNull(progress.message());
            assertTrue(progress.message().contains("r.0.0"),
                "failure message must identify the offending region: " + progress.message());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void liveImportFailsWhenCachePreReadFails() throws Exception {
        final Path gameDir = tempDir.resolve("game");
        final Path layer = gameDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/null/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegion(layer, 0, 0, 0, 0, 90);
        final Path cacheRoot = tempDir.resolve("cache");
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        // A directory at the region file path makes the disk pre-read fail with an ordinary IO error.
        final Path regionPath = WorldStorageMigration.directory(cacheRoot, world, LOGGER)
            .resolve("minecraft_overworld").resolve("surface").resolve("r.0.0.cfr");
        Files.createDirectories(regionPath);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                cacheRoot, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, cacheRoot, BAKER, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(gameDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            final XaeroImportService.DimensionPlan overworld = planFor(result, "overworld");
            service.start(overworld);
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.FAILED, progress.state(),
                "a failed pre-read must fail the import instead of merging over unknown disk state");
            assertTrue(progress.message() != null && progress.message().contains("could not pre-read cache region r.0.0"),
                "failure message must identify the unread region: " + progress.message());
            assertEquals(0, progress.keptChunks());
            final cn.net.rms.confluxmap.core.store.RegionColumns memory =
                mapWorlds.current().store(overworld.layer()).region(0, 0);
            assertNull(memory, "no import data may be merged after a failed pre-read");
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void liveImportSkipsUnrelatedUnreadableCacheRegion() throws Exception {
        final Path gameDir = tempDir.resolve("live-unrelated-game");
        final Path layer = gameDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/null/mw$default");
        Files.createDirectories(layer);
        // Only chunk (0, 0) is present, which belongs solely to cache region r.0.0.
        writeXaeroRegion(layer, 0, 0, 0, 0, 90);
        final Path cacheRoot = tempDir.resolve("live-unrelated-cache");
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        final Path surfaceDir = WorldStorageMigration.directory(cacheRoot, world, LOGGER)
            .resolve("minecraft_overworld").resolve("surface");
        final Path targetRegion = surfaceDir.resolve("r.0.0.cfr");
        final Path unrelatedRegion = surfaceDir.resolve("r.1.1.cfr");
        // Make an unrelated sibling region fail to read while target r.0.0 remains writable.
        Files.createDirectories(unrelatedRegion);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                cacheRoot, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, cacheRoot, BAKER, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(gameDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            service.start(planFor(result, "overworld"));
            awaitTerminal(service);

            final XaeroImportService.Progress progress = service.progress();
            assertEquals(XaeroImportService.State.DONE, progress.state(),
                "an unreadable unrelated sibling region must not abort the import: " + progress.message());
            assertEquals(1, progress.importedChunks());
            assertEquals(1, progress.keptChunks());
            assertEquals(0, progress.skippedChunks());
            final RegionFileCodec.RegionData disk =
                decodeRegion(targetRegion, 0, 0, MapLayer.Type.SURFACE);
            assertEquals((short) 90, disk.surfaceY()[(0 * 16 + 2) * 256 + 5]);
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void liveImportRetryAfterFlushFailureFailsWhileBlockedAndSucceedsWhenUnblocked() throws Exception {
        final Path gameDir = tempDir.resolve("live-retry-game");
        final Path layer = gameDir.resolve("xaero/world-map/Multiplayer_127.0.0.1/null/mw$default");
        Files.createDirectories(layer);
        writeXaeroRegion(layer, 0, 0, 0, 0, 90);
        final Path cacheRoot = tempDir.resolve("live-retry-cache");
        final WorldIdentity world = WorldIdentity.multiplayer("127.0.0.1:25565");
        final Path regionPath = WorldStorageMigration.directory(cacheRoot, world, LOGGER)
            .resolve("minecraft_overworld").resolve("surface").resolve("r.0.0.cfr");
        final Path savedRegionPath = regionPath.resolveSibling("r.0.0.cfr.saved");
        final byte[] chunkSource = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        chunkSource[0] = (byte) SampleSource.IMPORTED.ordinal();
        writeSeedRegion(regionPath, MapLayer.Type.SURFACE, 0, 0, (short) 70, chunkSource);

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final WorldMutationBus mutations = new WorldMutationBus();
            final RegionCacheService cache = new RegionCacheService(
                cacheRoot, mapWorlds, executors, mutations, new ViewportPinRegistry(), LOGGER
            );
            final AtomicBoolean blocked = new AtomicBoolean();
            final XaeroColumnBaker blockingBaker = (column, worldX, worldZ, waterDepth, biomeId, ceiling) -> {
                if (blocked.compareAndSet(false, true)) {
                    try {
                        // Wait for pre-read to load Y=70 into memory, then block atomic writes.
                        executors.io().submit(() -> { }).get(10, TimeUnit.SECONDS);
                        Files.move(regionPath, savedRegionPath);
                        Files.createDirectories(regionPath);
                    } catch (final Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return BAKER.bake(column, worldX, worldZ, waterDepth, biomeId, ceiling);
            };
            final XaeroImportService service = new XaeroImportService(
                mapWorlds, cache, mutations, cacheRoot, blockingBaker, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(
                1L, world, cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD
            ));
            final XaeroImportService.ScanResult result = service.scan(gameDir, "127.0.0.1:25565", false);
            assertNotNull(result);
            final XaeroImportService.DimensionPlan overworld = planFor(result, "overworld");

            // First attempt updates memory to Y=90 but fails to persist.
            service.start(overworld);
            awaitTerminal(service);
            assertEquals(XaeroImportService.State.FAILED, service.progress().state());
            assertTrue(service.progress().message() != null
                && service.progress().message().contains("r.0.0"));

            // Second attempt while disk write is still blocked must still report FAILED.
            service.start(overworld);
            awaitTerminal(service);
            final XaeroImportService.Progress stillBlocked = service.progress();
            assertEquals(XaeroImportService.State.FAILED, stillBlocked.state(),
                "retry while persistence is still blocked must not falsely report DONE: "
                    + stillBlocked.message());
            assertTrue(stillBlocked.message() != null && stillBlocked.message().contains("r.0.0"));

            // Restore writable target file (still Y=70) and retry: must persist Y=90 and report DONE.
            Files.delete(regionPath);
            Files.move(savedRegionPath, regionPath);
            service.start(overworld);
            awaitTerminal(service);
            final XaeroImportService.Progress recovered = service.progress();
            assertEquals(XaeroImportService.State.DONE, recovered.state(),
                "retry after unblocking persistence must succeed: " + recovered.message());
            assertEquals(1, recovered.importedChunks());
            assertEquals(0, recovered.keptChunks());
            assertEquals(1, recovered.skippedChunks());
            final RegionFileCodec.RegionData disk =
                decodeRegion(regionPath, 0, 0, MapLayer.Type.SURFACE);
            assertEquals((short) 90, disk.surfaceY()[(0 * 16 + 2) * 256 + 5],
                "recovered retry must flush the pending Y=90 terrain to disk");
        } finally {
            executors.shutdown(1000L);
        }
    }
}
