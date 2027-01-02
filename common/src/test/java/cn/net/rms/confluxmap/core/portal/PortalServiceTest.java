package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortalServiceTest {
    private static final Logger LOGGER = LogManager.getLogger(PortalServiceTest.class);

    @TempDir
    Path tempDir;

    private static SessionGuard.Session session(
        final long token,
        final WorldIdentity world,
        final DimensionId dimension
    ) {
        return new SessionGuard.Session(token, world, dimension);
    }

    @Test
    void scansPersistAcrossSessionChangesAndReload() throws Exception {
        final WorldIdentity world = new WorldIdentity("local", "MyWorld");
        final MapExecutors executors = new MapExecutors();
        try {
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            service.applyChunkScan(DimensionId.NETHER, 6, 6, List.of(
                new PortalMarker(DimensionId.NETHER, 6, 6, PortalKind.NETHER_PORTAL, 100, 100)
            ));
            // Dimension change inside one world: same file, state survives.
            service.onSessionChanged(session(2L, world, DimensionId.NETHER));
            assertEquals(1, service.list(DimensionId.NETHER).size());

            // Leaving the world flushes; a fresh service for the same world reloads it.
            service.onSessionChanged(SessionGuard.Session.NONE);
            final PortalService reloaded = new PortalService(tempDir, executors, LOGGER);
            reloaded.onSessionChanged(session(3L, world, DimensionId.OVERWORLD));
            assertEquals(
                List.of(new PortalMarker(DimensionId.NETHER, 6, 6, PortalKind.NETHER_PORTAL, 100, 100)),
                reloaded.list(DimensionId.NETHER)
            );
        } finally {
            executors.shutdown(2000L);
        }
    }

    @Test
    void removingEveryMarkerClearsTheFile() throws Exception {
        final WorldIdentity world = new WorldIdentity("local", "Empty");
        final MapExecutors executors = new MapExecutors();
        try {
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            service.applyChunkScan(DimensionId.OVERWORLD, 0, 0, List.of(
                new PortalMarker(DimensionId.OVERWORLD, 0, 0, PortalKind.END_GATEWAY, 8, 8)
            ));
            service.applyChunkScan(DimensionId.OVERWORLD, 0, 0, List.of());
            service.onSessionChanged(SessionGuard.Session.NONE);
            final PortalService reloaded = new PortalService(tempDir, executors, LOGGER);
            reloaded.onSessionChanged(session(2L, world, DimensionId.OVERWORLD));
            assertTrue(reloaded.list(DimensionId.OVERWORLD).isEmpty());
        } finally {
            executors.shutdown(2000L);
        }
    }

    @Test
    void chunkQueriesDriveRescanDecisions() {
        final WorldIdentity world = new WorldIdentity("local", "Queries");
        final MapExecutors executors = new MapExecutors();
        try {
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            assertFalse(service.hasMarkersInChunk(DimensionId.OVERWORLD, 2, 3));
            service.applyChunkScan(DimensionId.OVERWORLD, 2, 3, List.of(
                new PortalMarker(DimensionId.OVERWORLD, 2, 3, PortalKind.END_PORTAL, 40, 55)
            ));
            assertTrue(service.hasMarkersInChunk(DimensionId.OVERWORLD, 2, 3));
        } finally {
            executors.shutdown(2000L);
        }
    }

    @Test
    void unchangedSessionEndDoesNotWaitOnBlockedIoQueue() throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "unchanged");
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            blockIo(executors, releaseIo);
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            assertFalse(service.hasUnsavedChanges());

            assertTimeoutPreemptively(
                Duration.ofMillis(200),
                () -> service.onSessionChanged(SessionGuard.Session.NONE)
            );
        } finally {
            releaseIo.countDown();
            executors.shutdown(2000L);
        }
    }

    @Test
    void savedSessionEndDoesNotWaitOnBlockedIoQueue() throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "saved");
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            service.applyChunkScan(DimensionId.OVERWORLD, 6, 6, List.of(
                new PortalMarker(DimensionId.OVERWORLD, 6, 6, PortalKind.NETHER_PORTAL, 100, 100)
            ));
            assertTrue(service.flushAsync().get(2L, TimeUnit.SECONDS));
            assertFalse(service.hasUnsavedChanges());

            blockIo(executors, releaseIo);
            assertTimeoutPreemptively(
                Duration.ofMillis(200),
                () -> service.onSessionChanged(SessionGuard.Session.NONE)
            );
            assertEquals(
                List.of(new PortalMarker(DimensionId.OVERWORLD, 6, 6, PortalKind.NETHER_PORTAL, 100, 100)),
                PortalIo.load(tempDir.resolve("server").resolve("saved.json"), LOGGER)
                    .get(DimensionId.OVERWORLD)
            );
        } finally {
            releaseIo.countDown();
            executors.shutdown(2000L);
        }
    }

    @Test
    void flushAsyncPersistsLatestMutationAndDoesNotBlockCaller() throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "flush");
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            blockIo(executors, releaseIo);
            service.applyChunkScan(DimensionId.OVERWORLD, 6, 6, List.of(
                new PortalMarker(DimensionId.OVERWORLD, 6, 6, PortalKind.NETHER_PORTAL, 100, 100)
            ));
            assertTrue(service.hasUnsavedChanges());

            final CompletableFuture<Boolean> flush = assertTimeoutPreemptively(
                Duration.ofMillis(200), service::flushAsync
            );
            assertFalse(flush.isDone());
            releaseIo.countDown();
            assertTrue(flush.get(2L, TimeUnit.SECONDS));
            assertFalse(service.hasUnsavedChanges());
            assertEquals(
                List.of(new PortalMarker(DimensionId.OVERWORLD, 6, 6, PortalKind.NETHER_PORTAL, 100, 100)),
                PortalIo.load(tempDir.resolve("server").resolve("flush.json"), LOGGER)
                    .get(DimensionId.OVERWORLD)
            );
        } finally {
            releaseIo.countDown();
            executors.shutdown(2000L);
        }
    }

    @Test
    void supersededSaveReportsSuccessOnlyOnceTheLatestSnapshotIsOnDisk() throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "coalesced");
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        final Path file = tempDir.resolve("server").resolve("coalesced.json");
        try {
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            blockIo(executors, releaseIo);
            final PortalMarker first = new PortalMarker(
                DimensionId.OVERWORLD, 6, 6, PortalKind.NETHER_PORTAL, 100, 100
            );
            final PortalMarker second = new PortalMarker(
                DimensionId.OVERWORLD, 1, 1, PortalKind.END_PORTAL, 40, 55
            );
            service.applyChunkScan(DimensionId.OVERWORLD, 6, 6, List.of(first));

            // Each flush returns the future of the save its own mutation queued.
            final CompletableFuture<Boolean> superseded = assertTimeoutPreemptively(
                Duration.ofMillis(200), service::flushAsync
            );
            service.applyChunkScan(DimensionId.OVERWORLD, 1, 1, List.of(second));
            final CompletableFuture<Boolean> latest = assertTimeoutPreemptively(
                Duration.ofMillis(200), service::flushAsync
            );
            assertFalse(superseded.isDone());
            assertFalse(latest.isDone());

            final AtomicReference<Set<PortalMarker>> onDiskWhenSupersededCompleted =
                new AtomicReference<>();
            final CompletableFuture<Boolean> observed = superseded.whenComplete(
                (ok, error) -> onDiskWhenSupersededCompleted.set(markersOnDisk(file))
            );

            releaseIo.countDown();
            assertTrue(observed.get(2L, TimeUnit.SECONDS));
            assertTrue(latest.get(2L, TimeUnit.SECONDS));
            assertEquals(
                Set.of(first, second),
                onDiskWhenSupersededCompleted.get(),
                "a superseded save must not report success before the latest snapshot is on disk"
            );
            assertEquals(Set.of(first, second), markersOnDisk(file));
            assertFalse(service.hasUnsavedChanges());
        } finally {
            releaseIo.countDown();
            executors.shutdown(2000L);
        }
    }

    @Test
    void flushAsyncReportsWriteFailure() throws Exception {
        final Path blocked = tempDir.resolve("blocked");
        Files.writeString(blocked, "preserve");
        final MapExecutors executors = new MapExecutors();
        try {
            final PortalService service = new PortalService(blocked, executors, LOGGER);
            service.onSessionChanged(session(
                1L, new WorldIdentity("server", "world"), DimensionId.OVERWORLD
            ));
            service.applyChunkScan(DimensionId.OVERWORLD, 6, 6, List.of(
                new PortalMarker(DimensionId.OVERWORLD, 6, 6, PortalKind.NETHER_PORTAL, 100, 100)
            ));

            assertFalse(service.flushAsync().get(2L, TimeUnit.SECONDS));
            assertTrue(service.hasUnsavedChanges());
            assertEquals("preserve", Files.readString(blocked));
        } finally {
            executors.shutdown(2000L);
        }
    }

    @Test
    void futureSchemaPortalFileStaysReadOnlyOnDisk() throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "future-schema");
        final Path file = tempDir.resolve(world.serverId()).resolve(world.worldId() + ".json");
        Files.createDirectories(file.getParent());
        final String futureJson = "{\"schemaVersion\": 99, \"dimensions\": {}}";
        Files.writeString(file, futureJson);

        final MapExecutors executors = new MapExecutors();
        try {
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            service.applyChunkScan(DimensionId.OVERWORLD, 1, 1, List.of(
                new PortalMarker(DimensionId.OVERWORLD, 1, 1, PortalKind.NETHER_PORTAL, 18, 22)
            ));
            assertFalse(service.hasUnsavedChanges());
            assertTrue(service.flushAsync().get(2L, TimeUnit.SECONDS));
            service.onSessionChanged(SessionGuard.Session.NONE);
            assertEquals(futureJson, Files.readString(file));
        } finally {
            executors.shutdown(2000L);
        }
    }

    @Test
    void invalidPortalSchemaVersionIsQuarantined() throws Exception {
        final Path fractional = tempDir.resolve("fractional.json");
        Files.writeString(fractional, "{\"schemaVersion\": 1.5, \"dimensions\": {}}");
        final PortalIo.LoadResult result = PortalIo.loadState(fractional, LOGGER);
        assertTrue(result.markers().isEmpty());
        assertTrue(result.persistenceWritable());
        assertTrue(Files.exists(tempDir.resolve("fractional.json.bad")));
    }

    @Test
    void crossChunkPortalPersistsAndDeduplicatesAcrossSessionReload() throws Exception {
        final WorldIdentity world = new WorldIdentity("local", "CrossChunk");
        final MapExecutors executors = new MapExecutors();
        try {
            final PortalService service = new PortalService(tempDir, executors, LOGGER);
            service.onSessionChanged(session(1L, world, DimensionId.OVERWORLD));
            service.applyChunkScan(DimensionId.OVERWORLD, 0, 0, List.of(
                new PortalMarker(
                    DimensionId.OVERWORLD, 0, 0, PortalKind.NETHER_PORTAL, 14, 5,
                    14, 15, 64, 66, 5, 5, PortalAxis.X
                )
            ));
            service.applyChunkScan(DimensionId.OVERWORLD, 1, 0, List.of(
                new PortalMarker(
                    DimensionId.OVERWORLD, 1, 0, PortalKind.NETHER_PORTAL, 16, 5,
                    16, 17, 64, 66, 5, 5, PortalAxis.X
                )
            ));
            assertEquals(2, service.list(DimensionId.OVERWORLD).size());
            assertEquals(1, service.icons(DimensionId.OVERWORLD).size());
            assertEquals(16.0, service.icons(DimensionId.OVERWORLD).get(0).centerX());

            service.onSessionChanged(SessionGuard.Session.NONE);

            final PortalService reloaded = new PortalService(tempDir, executors, LOGGER);
            reloaded.onSessionChanged(session(2L, world, DimensionId.OVERWORLD));
            assertEquals(2, reloaded.list(DimensionId.OVERWORLD).size());
            assertEquals(1, reloaded.icons(DimensionId.OVERWORLD).size());
            assertEquals(16.0, reloaded.icons(DimensionId.OVERWORLD).get(0).centerX());
            assertEquals(5.5, reloaded.icons(DimensionId.OVERWORLD).get(0).centerZ());
        } finally {
            executors.shutdown(2000L);
        }
    }

    /** The Overworld markers currently in the portal file. */
    private static Set<PortalMarker> markersOnDisk(final Path file) {
        final Map<DimensionId, List<PortalMarker>> byDimension = PortalIo.load(file, LOGGER);
        return new HashSet<>(byDimension.getOrDefault(DimensionId.OVERWORLD, List.of()));
    }

    private static void blockIo(final MapExecutors executors, final CountDownLatch releaseIo)
        throws InterruptedException {
        final CountDownLatch ioBlocked = new CountDownLatch(1);
        executors.io().execute(() -> {
            ioBlocked.countDown();
            try {
                releaseIo.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(ioBlocked.await(1L, TimeUnit.SECONDS));
    }
}
