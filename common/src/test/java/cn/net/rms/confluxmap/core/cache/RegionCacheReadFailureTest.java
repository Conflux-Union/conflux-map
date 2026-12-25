package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.export.MapExportLoadState;
import cn.net.rms.confluxmap.core.export.MapExportRequest;
import cn.net.rms.confluxmap.core.export.MapExportResolution;
import cn.net.rms.confluxmap.core.export.MapExportService;
import cn.net.rms.confluxmap.core.export.MapExportStatus;
import cn.net.rms.confluxmap.core.export.MapExportTile;
import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Issue #256: unreadable cache files must fail exports instead of baking blank terrain. */
class RegionCacheReadFailureTest {
    private static final Logger LOGGER = LogManager.getLogger("RegionCacheReadFailureTest");
    private static final int TERRAIN_COLOR = 0xFF223344;
    private static final int BACKGROUND = 0xFF101018;

    @TempDir
    Path tempDir;

    @Test
    void normalRegionLoadMergesDiskChunks() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = session();
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final Path worldDir = tempDir.resolve("normal");
            writeRegion(worldDir, session, 0, 0);
            final RegionDiskCache cache = new RegionDiskCache(
                session, worldDir, mapWorlds, executors.io(), new WorldMutationBus(),
                new ViewportPinRegistry(), LOGGER, true, false, Files::newInputStream
            );

            cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, 1).join();

            assertTrue(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));
            assertEquals(
                (short) 64,
                mapWorlds.current().store(MapLayer.SURFACE).region(0, 0).surfaceYAt(0, 0)
            );
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void missingRegionFileCompletesNormallyAsEmptyRegion() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = session();
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final AtomicInteger reads = new AtomicInteger();
            final RegionDiskCache cache = new RegionDiskCache(
                session, tempDir.resolve("missing"), mapWorlds, executors.io(),
                new WorldMutationBus(), new ViewportPinRegistry(), LOGGER, true, false,
                file -> {
                    reads.incrementAndGet();
                    return Files.newInputStream(file);
                }
            );

            cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 5, 5, 1).join();

            assertEquals(0, reads.get(), "a missing file is recognized before any open/decode");
            assertNull(mapWorlds.current().store(MapLayer.SURFACE).region(5, 5));
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void strictAwaitReportsReadFailureWithPathAndLeavesFileUntouched() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = session();
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final Path worldDir = tempDir.resolve("fail");
            final Path region = writeRegion(worldDir, session, 0, 0);
            final byte[] original = Files.readAllBytes(region);
            final AtomicBoolean failRead = new AtomicBoolean(true);
            final AtomicInteger reads = new AtomicInteger();
            final RegionDiskCache cache = new RegionDiskCache(
                session, worldDir, mapWorlds, executors.io(), new WorldMutationBus(),
                new ViewportPinRegistry(), LOGGER, true, false,
                file -> {
                    reads.incrementAndGet();
                    if (failRead.get()) {
                        throw new IOException("simulated locked region file");
                    }
                    return Files.newInputStream(file);
                }
            );

            final CompletionException error = assertThrows(
                CompletionException.class,
                () -> cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, 1).join()
            );
            final RegionDiskCache.RegionReadException readFailure =
                findCause(error, RegionDiskCache.RegionReadException.class);
            assertNotNull(readFailure, () -> "expected RegionReadException in " + error);
            assertTrue(readFailure.getMessage().contains(region.toString()), readFailure.getMessage());
            assertTrue(readFailure.getMessage().contains("r.0.0.cfr"), readFailure.getMessage());
            assertTrue(readFailure.getMessage().contains("surface"), readFailure.getMessage());
            assertEquals(region, readFailure.path());
            assertEquals(MapLayer.Type.SURFACE, readFailure.layer());
            assertEquals(0, readFailure.regionX());
            assertEquals(0, readFailure.regionZ());
            assertEquals(
                RegionDiskCache.SNAPSHOT_READ_MAX_ATTEMPTS, reads.get(),
                "strict snapshot waits must retry a bounded number of times before failing"
            );
            assertArrayEquals(original, Files.readAllBytes(region), "failed read must not alter the file");
            assertFalse(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void strictAwaitRecoversAfterReadFailureOnceFileBecomesReadable() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = session();
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final Path worldDir = tempDir.resolve("recover");
            writeRegion(worldDir, session, 0, 0);
            final AtomicBoolean failRead = new AtomicBoolean(true);
            final RegionDiskCache cache = new RegionDiskCache(
                session, worldDir, mapWorlds, executors.io(), new WorldMutationBus(),
                new ViewportPinRegistry(), LOGGER, true, false,
                file -> {
                    if (failRead.get()) {
                        throw new IOException("simulated locked region file");
                    }
                    return Files.newInputStream(file);
                }
            );

            assertThrows(
                CompletionException.class,
                () -> cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, 1).join()
            );
            assertFalse(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));

            failRead.set(false);
            cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, 1).join();
            assertTrue(
                mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0),
                "once the file is readable again a strict wait must retry and load it"
            );
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void interactiveLoadStillDegradesAndRecoversAfterSweep() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = session();
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final Path worldDir = tempDir.resolve("interactive");
            writeRegion(worldDir, session, 0, 0);
            final AtomicBoolean failRead = new AtomicBoolean(true);
            final RegionDiskCache cache = new RegionDiskCache(
                session, worldDir, mapWorlds, executors.io(), new WorldMutationBus(),
                new ViewportPinRegistry(), LOGGER, true, false,
                file -> {
                    if (failRead.get()) {
                        throw new IOException("simulated locked region file");
                    }
                    return Files.newInputStream(file);
                }
            );

            cache.ensureRegionLoaded(MapLayer.Type.SURFACE, 0, 0);
            cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 0, 0).join();
            assertFalse(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0),
                "interactive load failure must still degrade to an empty region");

            failRead.set(false);
            cache.sweepForTest(0, 0);
            cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 0, 0).join();
            assertTrue(
                mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0),
                "interactive retry after a sweep must recover in the same cache"
            );
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void strictWaitRecoversFromTransientReadFailureWithinOneCall() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = session();
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final Path worldDir = tempDir.resolve("strict-transient");
            writeRegion(worldDir, session, 0, 0);
            final AtomicInteger opens = new AtomicInteger();
            final RegionDiskCache cache = new RegionDiskCache(
                session, worldDir, mapWorlds, executors.io(), new WorldMutationBus(),
                new ViewportPinRegistry(), LOGGER, true, false,
                file -> {
                    if (opens.incrementAndGet() == 1) {
                        throw new IOException("simulated transient lock");
                    }
                    return Files.newInputStream(file);
                }
            );

            cache.awaitRegionLoadedStrict(MapLayer.Type.SURFACE, 0, 0).join();

            assertEquals(2, opens.get(), "strict wait must retry the failed read once");
            assertTrue(
                mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0),
                "strict wait must load the region after a transient failure clears"
            );
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void strictWaitFailsForCorruptRegionFileAndQuarantinesIt() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = session();
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final Path worldDir = tempDir.resolve("corrupt-strict");
            final Path region = writeRegion(worldDir, session, 0, 0);
            final byte[] corrupt = new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
            Files.write(region, corrupt);
            final RegionDiskCache cache = new RegionDiskCache(
                session, worldDir, mapWorlds, executors.io(), new WorldMutationBus(),
                new ViewportPinRegistry(), LOGGER, true, false, Files::newInputStream
            );

            final CompletionException error = assertThrows(
                CompletionException.class,
                () -> cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, 1).join()
            );
            final RegionDiskCache.RegionReadException readFailure =
                findCause(error, RegionDiskCache.RegionReadException.class);
            assertNotNull(readFailure, () -> "expected RegionReadException in " + error);
            assertFalse(readFailure.retryable(), "corrupt files must not be retried after quarantine");
            assertEquals(region, readFailure.path());
            assertTrue(readFailure.getMessage().contains("r.0.0.cfr"), readFailure.getMessage());
            assertFalse(Files.exists(region));
            final Path quarantined = region.resolveSibling("r.0.0.cfr.bad");
            assertTrue(Files.isRegularFile(quarantined), "corrupt region file must be quarantined");
            assertArrayEquals(corrupt, Files.readAllBytes(quarantined));
            assertFalse(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0));
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void interactiveLoadDegradesCorruptRegionFileToEmpty() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final SessionGuard.Session session = session();
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final Path worldDir = tempDir.resolve("corrupt-interactive");
            final Path region = writeRegion(worldDir, session, 0, 0);
            Files.write(region, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});

            final RegionDiskCache cache = new RegionDiskCache(
                session, worldDir, mapWorlds, executors.io(), new WorldMutationBus(),
                new ViewportPinRegistry(), LOGGER, true, false, Files::newInputStream
            );
            cache.ensureRegionLoaded(MapLayer.Type.SURFACE, 0, 0);
            cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 0, 0).join();

            assertFalse(mapWorlds.current().store(MapLayer.SURFACE).hasRealChunk(0, 0),
                "interactive load of a corrupt file must degrade to an empty region");
            assertTrue(Files.isRegularFile(region.resolveSibling("r.0.0.cfr.bad")));
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void exportFailsWithActionableErrorAndCleansTempFilesThenRecovers() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("local", "export-read-failure"), DimensionId.OVERWORLD
        );
        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            mapWorlds.switchSession(session);
            final Path worldDir = tempDir.resolve("export-world");
            final Path region = writeRegion(worldDir, session, 0, 0);
            final AtomicBoolean failRead = new AtomicBoolean(true);
            final RegionDiskCache cache = new RegionDiskCache(
                session, worldDir, mapWorlds, executors.io(), new WorldMutationBus(),
                new ViewportPinRegistry(), LOGGER, true, false,
                file -> {
                    if (failRead.get()) {
                        throw new IOException("simulated locked region file");
                    }
                    return Files.newInputStream(file);
                }
            );
            final TileService tiles = new TileService(
                mapWorlds, executors, new ConfluxConfig(), new DaylightModel(),
                new ViewportPinRegistry()
            );
            tiles.bindRegionLoadAccess(() -> cache);
            final Path exportDir = tempDir.resolve("exports");
            final MapExportRequest request = exportRequest(session);
            try (MapExportService service = new MapExportService(
                exportDir, guard,
                ignored -> key -> tiles.snapshotTile(
                    key, request.dynamicLighting(), request.daylightFactor()
                ).thenApply(pixels -> new MapExportTile(pixels, null))
            )) {
                service.start(request);
                final MapExportStatus failed = waitForTerminal(service);
                assertEquals(MapExportStatus.State.FAILED, failed.state());
                assertNotNull(failed.error());
                assertTrue(failed.error().contains(region.toString()), failed.error());
                assertTrue(failed.error().contains("r.0.0.cfr"), failed.error());
                assertNull(failed.output());
                try (var paths = Files.list(exportDir)) {
                    assertEquals(0L, paths.count(), "failed export must leave no png/tmp/part files");
                }

                failRead.set(false);
                service.start(request);
                final MapExportStatus completed = waitForTerminal(service);
                assertEquals(MapExportStatus.State.COMPLETED, completed.state(), completed.error());
                final BufferedImage image = ImageIO.read(completed.output().toFile());
                assertNotNull(image);
                assertEquals(1, image.getWidth());
                assertEquals(1, image.getHeight());
                final int pixel = image.getRGB(0, 0);
                assertTrue(pixel != BACKGROUND, "export must not bake blank background terrain");
                assertEquals(0xFF, (pixel >>> 24) & 0xFF);
                try (var paths = Files.list(exportDir)) {
                    final var files = paths.toList();
                    assertEquals(1, files.size());
                    assertEquals(completed.output(), files.get(0));
                }
            }
        } finally {
            executors.shutdown(2_000L);
        }
    }

    private static MapExportRequest exportRequest(final SessionGuard.Session session) {
        return new MapExportRequest(
            session,
            MapLayer.SURFACE,
            MapExportBounds.between(0, 0, 0, 0),
            MapExportResolution.ONE_BLOCK,
            FullscreenDisplayMode.TERRAIN,
            false,
            PredictionViewMode.EVERYWHERE,
            0xFFFFFFFF,
            BACKGROUND,
            false,
            1.0f,
            MapExportLoadState.empty()
        );
    }

    private static MapExportStatus waitForTerminal(final MapExportService service) throws Exception {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (!service.status().terminal() && System.nanoTime() < deadline) {
            service.tick();
            Thread.sleep(5L);
        }
        assertTrue(service.status().terminal(), "export did not finish before timeout");
        return service.status();
    }

    private static SessionGuard.Session session() {
        return new SessionGuard.Session(
            7L, new WorldIdentity("local", "read-failure-test"), DimensionId.OVERWORLD
        );
    }

    private static Path writeRegion(
        final Path worldDir, final SessionGuard.Session session, final int regionX, final int regionZ
    ) throws IOException {
        final byte[] source = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        source[0] = (byte) SampleSource.REAL_CACHED.ordinal();
        final short[] surfaceY = new short[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(surfaceY, (short) 64);
        final byte[] fluidDepth = new byte[RegionFileCodec.COLUMN_COUNT];
        final byte[] kind = new byte[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        final String[] biomeId = new String[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(biomeId, "minecraft:plains");
        final int[] baseArgb = new int[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(baseArgb, TERRAIN_COLOR);
        final int[] xaeroBaseArgb = new int[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(xaeroBaseArgb, TERRAIN_COLOR);
        final int[] tint = new int[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(tint, 0xFFFFFFFF);
        final int[] overlay = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] xaeroOverlay = new int[RegionFileCodec.COLUMN_COUNT];
        final byte[] light = new byte[RegionFileCodec.COLUMN_COUNT];
        Arrays.fill(light, (byte) 10);
        final RegionFileCodec.RegionData data = new RegionFileCodec.RegionData(
            regionX,
            regionZ,
            1L,
            source,
            new int[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            new long[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            surfaceY,
            fluidDepth,
            kind,
            biomeId,
            baseArgb,
            xaeroBaseArgb,
            tint,
            overlay,
            xaeroOverlay,
            light
        );
        final Path file = worldDir.resolve(session.dimension().fileName())
            .resolve(MapLayer.SURFACE.cacheId())
            .resolve("r." + regionX + "." + regionZ + ".cfr");
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file)) {
            RegionFileCodec.encode(out, MapLayer.Type.SURFACE.ordinal(), data);
        }
        return file;
    }

    private static <T extends Throwable> T findCause(final Throwable error, final Class<T> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }
}
