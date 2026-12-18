package cn.net.rms.confluxmap.core.annotation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AnnotationServiceTest {
    private static final Logger LOGGER = LogManager.getLogger("AnnotationServiceTest");

    @Test
    void dimensionChangeKeepsTemporaryAnnotationsButReconnectLoadsOnlyPersistentOnes(
        @TempDir final Path tempDir
    ) {
        final WorldIdentity world = new WorldIdentity("server", "world");
        final MapExecutors executors = new MapExecutors();
        try {
            final AnnotationService service = new AnnotationService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            final Annotation persistent = annotation(DimensionId.OVERWORLD, AnnotationPersistence.PERSISTENT);
            final Annotation temporary = annotation(DimensionId.NETHER, AnnotationPersistence.TRANSIENT);
            assertTrue(service.current().add(persistent));
            assertTrue(service.current().add(temporary));

            service.onSessionChanged(new SessionGuard.Session(2L, world, DimensionId.NETHER));
            assertEquals(2, service.list().size());
            assertEquals(temporary, service.current().list(DimensionId.NETHER).get(0));

            service.onSessionChanged(SessionGuard.Session.NONE);
            service.onSessionChanged(new SessionGuard.Session(3L, world, DimensionId.OVERWORLD));

            assertEquals(java.util.List.of(persistent), service.list());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void worldIdentitiesUseSeparateFiles(@TempDir final Path tempDir) {
        final WorldIdentity first = new WorldIdentity("server", "first");
        final WorldIdentity second = new WorldIdentity("server", "second");
        final MapExecutors executors = new MapExecutors();
        try {
            final AnnotationService service = new AnnotationService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, first, DimensionId.OVERWORLD));
            service.current().add(annotation(DimensionId.OVERWORLD, AnnotationPersistence.PERSISTENT));

            service.onSessionChanged(new SessionGuard.Session(2L, second, DimensionId.OVERWORLD));
            assertTrue(service.list().isEmpty());

            service.onSessionChanged(new SessionGuard.Session(3L, first, DimensionId.OVERWORLD));
            assertEquals(1, service.list().size());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void unchangedSessionEndDoesNotWaitOnBlockedIoQueue(@TempDir final Path tempDir) throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "unchanged");
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            blockIo(executors, releaseIo);
            final AnnotationService service = new AnnotationService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            assertFalse(service.hasUnsavedChanges());

            assertTimeoutPreemptively(
                Duration.ofMillis(200),
                () -> service.onSessionChanged(SessionGuard.Session.NONE)
            );
        } finally {
            releaseIo.countDown();
            executors.shutdown(1000L);
        }
    }

    @Test
    void savedSessionEndDoesNotWaitOnBlockedIoQueue(@TempDir final Path tempDir) throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "saved");
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            final AnnotationService service = new AnnotationService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            assertTrue(service.current().add(
                annotation(DimensionId.OVERWORLD, AnnotationPersistence.PERSISTENT)
            ));
            assertTrue(service.flushAsync().get(2L, TimeUnit.SECONDS));
            assertFalse(service.hasUnsavedChanges());

            blockIo(executors, releaseIo);
            assertTimeoutPreemptively(
                Duration.ofMillis(200),
                () -> service.onSessionChanged(SessionGuard.Session.NONE)
            );
            assertEquals(
                1,
                AnnotationIo.load(tempDir.resolve("server").resolve("saved.json"), LOGGER)
                    .annotations().size()
            );
        } finally {
            releaseIo.countDown();
            executors.shutdown(1000L);
        }
    }

    @Test
    void readOnlySessionNeverTreatsTransientMutationsAsUnsaved(@TempDir final Path tempDir) throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "future");
        final Path file = tempDir.resolve("server").resolve("future.json");
        final String document = "{\"schemaVersion\":999,\"annotations\":{\"future\":true}}";
        Files.createDirectories(file.getParent());
        Files.writeString(file, document);
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            final AnnotationService service = new AnnotationService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            assertFalse(service.current().persistenceWritable());
            assertTrue(service.current().add(
                annotation(DimensionId.OVERWORLD, AnnotationPersistence.TRANSIENT)
            ));
            assertFalse(service.hasUnsavedChanges());
            assertTrue(service.flushAsync().get(2L, TimeUnit.SECONDS));

            blockIo(executors, releaseIo);
            assertTimeoutPreemptively(
                Duration.ofMillis(200),
                () -> service.onSessionChanged(SessionGuard.Session.NONE)
            );
            assertEquals(document, Files.readString(file));
        } finally {
            releaseIo.countDown();
            executors.shutdown(1000L);
        }
    }

    @Test
    void flushAsyncPersistsLatestMutationAndDoesNotBlockCaller(@TempDir final Path tempDir) throws Exception {
        final WorldIdentity world = new WorldIdentity("server", "flush");
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            final AnnotationService service = new AnnotationService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            blockIo(executors, releaseIo);
            assertTrue(service.current().add(
                annotation(DimensionId.OVERWORLD, AnnotationPersistence.PERSISTENT)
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
                List.of("Test"),
                AnnotationIo.load(tempDir.resolve("server").resolve("flush.json"), LOGGER)
                    .annotations().stream().map(Annotation::label).toList()
            );
        } finally {
            releaseIo.countDown();
            executors.shutdown(1000L);
        }
    }

    @Test
    void flushAsyncReportsWriteFailure(@TempDir final Path tempDir) throws Exception {
        final Path blocked = tempDir.resolve("blocked");
        Files.writeString(blocked, "preserve");
        final MapExecutors executors = new MapExecutors();
        try {
            final AnnotationService service = new AnnotationService(blocked, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(
                1L, new WorldIdentity("server", "world"), DimensionId.OVERWORLD
            ));
            assertTrue(service.current().add(
                annotation(DimensionId.OVERWORLD, AnnotationPersistence.PERSISTENT)
            ));

            assertFalse(service.flushAsync().get(2L, TimeUnit.SECONDS));
            assertTrue(service.hasUnsavedChanges());
            assertEquals("preserve", Files.readString(blocked));
        } finally {
            executors.shutdown(1000L);
        }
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

    private static Annotation annotation(
        final DimensionId dimension,
        final AnnotationPersistence persistence
    ) {
        return new Annotation(
            UUID.randomUUID(),
            dimension,
            new LineAnnotationGeometry(new AnnotationPoint(0, 0), new AnnotationPoint(10, 10)),
            new AnnotationStyle(0xFF3498DB),
            "Test",
            persistence,
            123L
        );
    }
}
