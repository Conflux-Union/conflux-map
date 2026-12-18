package cn.net.rms.confluxmap.core.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class MapExportServiceTest {
    @TempDir
    Path temp;

    @Test
    void completesPngAtomicallyAndReportsResult() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("server", "world"), DimensionId.OVERWORLD
        );
        try (MapExportService service = new MapExportService(temp, guard, request -> key -> {
            final int[] real = new int[256 * 256];
            real[0] = 0xFF123456;
            return CompletableFuture.completedFuture(new MapExportTile(real, null));
        })) {
            service.start(request(session));
            final MapExportStatus status = waitForTerminal(service);

            assertEquals(MapExportStatus.State.COMPLETED, status.state());
            assertNotNull(status.output());
            assertTrue(Files.isRegularFile(status.output()));
            assertFalse(Files.exists(status.output().resolveSibling(status.output().getFileName() + ".part")));
            final BufferedImage image = ImageIO.read(status.output().toFile());
            assertEquals(0xFF123456, image.getRGB(0, 0));
        }
    }

    @Test
    void stalledTileTimesOutWithHealthyTicksAndReleasesTheExportSlot() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(new WorldIdentity("server", "world"), DimensionId.OVERWORLD);
        final MapExportRequest request = request(session, MapExportBounds.between(-1, 0, -1, 0));
        final CompletableFuture<Void> requested = new CompletableFuture<>();
        final CompletableFuture<MapExportTile> stalled = new CompletableFuture<>();
        try (MapExportService service = new MapExportService(temp, guard, next -> key -> {
            if (next == request) {
                requested.complete(null);
                return stalled;
            }
            return CompletableFuture.completedFuture(solidTile());
        }, Duration.ofMillis(300))) {
            service.start(request);
            requested.get(5L, TimeUnit.SECONDS);
            final MapExportStatus timedOut = waitForTerminal(service);
            assertEquals(MapExportStatus.State.FAILED, timedOut.state());
            assertTrue(timedOut.error().contains("map tile (-1, 0), LOD 0 in minecraft:overworld"), timedOut.error());
            assertTrue(timedOut.error().contains("retry the export"), timedOut.error());
            assertNull(timedOut.output());
            assertTrue(stalled.isCancelled());
            try (var paths = Files.list(temp)) {
                assertEquals(0L, paths.count());
            }

            service.start(request(session));
            assertCompletedPng(waitForTerminal(service), 1);
        }
    }

    @Test
    void sourceTimeoutReportsTileAndRetryGuidance() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(new WorldIdentity("server", "world"), DimensionId.OVERWORLD);
        try (MapExportService service = new MapExportService(temp, guard, request -> key ->
            CompletableFuture.failedFuture(new TimeoutException("source deadline"))
        )) {
            service.start(request(session));
            final MapExportStatus failed = waitForTerminal(service);
            assertEquals(MapExportStatus.State.FAILED, failed.state());
            assertTrue(failed.error().contains("map tile (0, 0), LOD 0 in minecraft:overworld"), failed.error());
            assertTrue(failed.error().contains("retry the export"), failed.error());
            assertNull(failed.output());
            try (var paths = Files.list(temp)) {
                assertEquals(0L, paths.count());
            }
        }
    }

    @Test
    void slowTilesHaveSeparateDeadlines() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(new WorldIdentity("server", "world"), DimensionId.OVERWORLD);
        try (MapExportService service = new MapExportService(temp, guard, request -> key ->
            CompletableFuture.supplyAsync(MapExportServiceTest::solidTile,
                CompletableFuture.delayedExecutor(500L, TimeUnit.MILLISECONDS)), Duration.ofMillis(1200L)
        )) {
            service.start(request(session, MapExportBounds.between(0, 0, 512, 0)));
            assertCompletedPng(waitForTerminal(service), 513);
        }
    }

    private static MapExportTile solidTile() {
        final int[] pixels = new int[256 * 256];
        Arrays.fill(pixels, 0xFF123456);
        return new MapExportTile(pixels, null);
    }

    private static void assertCompletedPng(final MapExportStatus status, final int width) throws Exception {
        assertEquals(MapExportStatus.State.COMPLETED, status.state(), status.error());
        final BufferedImage image = ImageIO.read(status.output().toFile());
        assertEquals(width, image.getWidth());
        assertEquals(1, image.getHeight());
        assertEquals(0xFF123456, image.getRGB(width - 1, 0));
    }

    @Test
    void failureLeavesNoPngOrTemporaryFiles() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("server", "world"), DimensionId.OVERWORLD
        );
        try (MapExportService service = new MapExportService(temp, guard, request -> key ->
            CompletableFuture.failedFuture(new IllegalStateException("broken tile"))
        )) {
            service.start(request(session));
            final MapExportStatus status = waitForTerminal(service);

            assertEquals(MapExportStatus.State.FAILED, status.state());
            try (var paths = Files.list(temp)) {
                assertEquals(0L, paths.count());
            }
        }
    }

    @Test
    void cancelledTileIsReportedAsFailureWithItsReason() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("server", "world"), DimensionId.OVERWORLD
        );
        try (MapExportService service = new MapExportService(temp, guard, request -> key ->
            CompletableFuture.failedFuture(new CancellationException("Map tile snapshot was superseded"))
        )) {
            service.start(request(session));
            final MapExportStatus status = waitForTerminal(service);

            assertEquals(MapExportStatus.State.FAILED, status.state());
            assertEquals("Map tile snapshot was superseded", status.error());
        }
    }

    @Test
    void cancelledTileWithoutReasonIsReportedAsFailure() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("server", "world"), DimensionId.OVERWORLD
        );
        final CompletableFuture<MapExportTile> tile = new CompletableFuture<>();
        tile.cancel(false);
        try (MapExportService service = new MapExportService(temp, guard, request -> key -> tile)) {
            service.start(request(session));
            final MapExportStatus status = waitForTerminal(service);

            assertEquals(MapExportStatus.State.FAILED, status.state());
            assertEquals("CancellationException", status.error());
        }
    }

    @Test
    void explicitUserCancellationIsReportedAsCancelled() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("server", "world"), DimensionId.OVERWORLD
        );
        try (MapExportService service = new MapExportService(
            temp, guard, request -> key -> new CompletableFuture<>()
        )) {
            service.start(request(session));
            service.cancel();
            final MapExportStatus status = waitForTerminal(service);

            assertEquals(MapExportStatus.State.CANCELLED, status.state());
            assertNull(status.error());
        }
    }

    @Test
    void slowClientTicksAreReportedAsFailure() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("server", "world"), DimensionId.OVERWORLD
        );
        try (MapExportService service = new MapExportService(
            temp, guard, request -> key -> new CompletableFuture<>()
        )) {
            service.start(request(session));
            for (int tick = 0; tick < 6; tick++) {
                Thread.sleep(510L);
                service.tick();
            }
            final MapExportStatus status = waitForTerminal(service);

            assertEquals(MapExportStatus.State.FAILED, status.state());
            assertEquals(
                "Map export stopped after five consecutive client tick intervals exceeded 500 ms",
                status.error()
            );
        }
    }

    @Test
    void sessionChangeIsReportedAsFailure() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("server", "world"), DimensionId.OVERWORLD
        );
        try (MapExportService service = new MapExportService(
            temp, guard, request -> key -> new CompletableFuture<>()
        )) {
            service.start(request(session));
            guard.begin(new WorldIdentity("server", "other-world"), DimensionId.OVERWORLD);
            final MapExportStatus status = waitForTerminal(service);

            assertEquals(MapExportStatus.State.FAILED, status.state());
            assertEquals("Map session changed during export", status.error());
        }
    }

    @Test
    void serviceCloseIsReportedAsFailure() throws Exception {
        final SessionGuard guard = new SessionGuard();
        final SessionGuard.Session session = guard.begin(
            new WorldIdentity("server", "world"), DimensionId.OVERWORLD
        );
        final CompletableFuture<Void> snapshotStarted = new CompletableFuture<>();
        final MapExportService service = new MapExportService(temp, guard, request -> key -> {
            snapshotStarted.complete(null);
            return new CompletableFuture<>();
        });
        service.start(request(session));
        snapshotStarted.get(1L, TimeUnit.SECONDS);

        service.close();

        assertEquals(MapExportStatus.State.FAILED, service.status().state());
        assertEquals("Map export service closed", service.status().error());
    }

    private static MapExportRequest request(final SessionGuard.Session session) {
        return request(session, MapExportBounds.between(0, 0, 0, 0));
    }

    private static MapExportRequest request(final SessionGuard.Session session, final MapExportBounds bounds) {
        return new MapExportRequest(
            session,
            MapLayer.SURFACE,
            bounds,
            MapExportResolution.ONE_BLOCK,
            FullscreenDisplayMode.TERRAIN,
            false,
            PredictionViewMode.EVERYWHERE,
            0xFFFFFFFF,
            0xFF101018,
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
}
