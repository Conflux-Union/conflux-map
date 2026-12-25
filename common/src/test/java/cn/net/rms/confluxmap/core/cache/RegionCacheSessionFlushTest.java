package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.NamespaceAdoption;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issue #248: session-end flush failures and rejections must propagate to callers without
 * stopping the namespace move that follows, which would strand everything the ended session
 * had already persisted.
 */
class RegionCacheSessionFlushTest {
    private static final Logger LOGGER = LogManager.getLogger("RegionCacheSessionFlushTest");

    @TempDir
    Path tempDir;

    @Test
    void sessionEndFlushSuccessSavesAllDirtyRegionsWithoutBlockingCaller() throws Exception {
        final SessionGuard.Session session = session(7L, "flush-success");
        final MapWorldService mapWorlds = new MapWorldService();
        mapWorlds.switchSession(session);
        final Path worldDir = tempDir.resolve("success");
        final List<Runnable> ioQueue = new ArrayList<>();
        final RegionDiskCache cache = new RegionDiskCache(
            session, worldDir, mapWorlds, (Executor) ioQueue::add, new WorldMutationBus(),
            new ViewportPinRegistry(), LOGGER, true, false, Files::newInputStream
        );
        putChunk(mapWorlds, session.token(), 0, 0, (short) 64);
        putChunk(mapWorlds, session.token(), 16, 0, (short) 80);

        final CompletableFuture<Void> flushed = cache.flushAllOnSessionEnd(mapWorlds.current());

        assertFalse(flushed.isDone(), "session-end flush must run asynchronously on the IO executor");
        assertEquals(1, ioQueue.size(), "the flush is queued, never executed on the caller thread");
        assertFalse(Files.exists(regionFile(worldDir, session, 0, 0)));
        ioQueue.remove(0).run();
        flushed.join();
        assertTrue(Files.isRegularFile(regionFile(worldDir, session, 0, 0)));
        assertTrue(Files.isRegularFile(regionFile(worldDir, session, 1, 0)));
    }

    @Test
    void sessionEndFlushWriteFailurePropagatesAndStillSavesOtherRegions() throws Exception {
        final SessionGuard.Session session = session(8L, "flush-write-failure");
        final MapWorldService mapWorlds = new MapWorldService();
        mapWorlds.switchSession(session);
        final Path worldDir = tempDir.resolve("write-failure");
        final RegionDiskCache cache = new RegionDiskCache(
            session, worldDir, mapWorlds, Runnable::run, new WorldMutationBus(),
            new ViewportPinRegistry(), LOGGER, true, false,
            file -> {
                if (file.getFileName().toString().equals("r.0.0.cfr")) {
                    throw new IOException("simulated region write failure");
                }
                return Files.newInputStream(file);
            }
        );
        putChunk(mapWorlds, session.token(), 0, 0, (short) 64);
        putChunk(mapWorlds, session.token(), 16, 0, (short) 80);

        final CompletableFuture<Void> flushed = cache.flushAllOnSessionEnd(mapWorlds.current());

        final CompletionException error = assertThrows(CompletionException.class, flushed::join);
        final RegionDiskCache.RegionFlushException flushError =
            findCause(error, RegionDiskCache.RegionFlushException.class);
        assertNotNull(flushError, () -> "expected RegionFlushException in " + error);
        assertEquals(1, flushError.failures().size());
        final RegionDiskCache.FlushFailure failure = flushError.failures().get(0);
        assertEquals(MapLayer.Type.SURFACE, failure.layer());
        assertEquals(0, failure.regionX());
        assertEquals(0, failure.regionZ());
        assertEquals(regionFile(worldDir, session, 0, 0), failure.path());
        assertTrue(flushError.getMessage().contains("r.0.0.cfr"), flushError.getMessage());
        assertTrue(flushError.getMessage().contains(worldDir.toString()), flushError.getMessage());
        assertFalse(Files.exists(regionFile(worldDir, session, 0, 0)));
        assertTrue(
            Files.isRegularFile(regionFile(worldDir, session, 1, 0)),
            "other dirty regions in the batch must still be saved best-effort"
        );
    }

    @Test
    void sessionEndFlushExecutionExceptionIsAggregatedAndOtherRegionsStillSaved() throws Exception {
        final SessionGuard.Session session = session(9L, "flush-execution-failure");
        final MapWorldService mapWorlds = new MapWorldService();
        mapWorlds.switchSession(session);
        final Path worldDir = tempDir.resolve("execution-failure");
        final RegionDiskCache cache = new RegionDiskCache(
            session, worldDir, mapWorlds, Runnable::run, new WorldMutationBus(),
            new ViewportPinRegistry(), LOGGER, true, false,
            file -> {
                if (file.getFileName().toString().equals("r.0.0.cfr")) {
                    throw new IllegalStateException("simulated unexpected flush failure");
                }
                return Files.newInputStream(file);
            }
        );
        putChunk(mapWorlds, session.token(), 0, 0, (short) 64);
        putChunk(mapWorlds, session.token(), 16, 0, (short) 80);

        final CompletableFuture<Void> flushed = cache.flushAllOnSessionEnd(mapWorlds.current());

        final CompletionException error = assertThrows(CompletionException.class, flushed::join);
        final RegionDiskCache.RegionFlushException flushError =
            findCause(error, RegionDiskCache.RegionFlushException.class);
        assertNotNull(flushError, () -> "expected RegionFlushException in " + error);
        assertEquals(1, flushError.failures().size());
        final Throwable cause = flushError.failures().get(0).cause();
        assertTrue(cause instanceof IllegalStateException, () -> "unexpected cause " + cause);
        assertEquals("simulated unexpected flush failure", cause.getMessage());
        assertTrue(flushError.getMessage().contains("r.0.0.cfr"), flushError.getMessage());
        assertTrue(Files.isRegularFile(regionFile(worldDir, session, 1, 0)));
    }

    @Test
    void sessionEndFlushRejectedByIoExecutorCompletesExceptionallyWithContext() throws Exception {
        final SessionGuard.Session session = session(10L, "flush-rejected");
        final MapWorldService mapWorlds = new MapWorldService();
        mapWorlds.switchSession(session);
        final Path worldDir = tempDir.resolve("rejected");
        final RejectedExecutionException rejection =
            new RejectedExecutionException("IO executor is shut down");
        final RegionDiskCache cache = new RegionDiskCache(
            session, worldDir, mapWorlds, command -> {
                throw rejection;
            }, new WorldMutationBus(), new ViewportPinRegistry(), LOGGER, true, false,
            Files::newInputStream
        );
        putChunk(mapWorlds, session.token(), 0, 0, (short) 64);

        final CompletableFuture<Void> flushed = cache.flushAllOnSessionEnd(mapWorlds.current());

        assertTrue(flushed.isCompletedExceptionally());
        final CompletionException error = assertThrows(CompletionException.class, flushed::join);
        final RegionDiskCache.RegionFlushException flushError =
            findCause(error, RegionDiskCache.RegionFlushException.class);
        assertNotNull(flushError, () -> "expected RegionFlushException in " + error);
        assertEquals(rejection, flushError.getCause());
        assertTrue(flushError.failures().isEmpty());
        assertTrue(flushError.getMessage().contains("rejected"), flushError.getMessage());
        assertTrue(flushError.getMessage().contains(worldDir.toString()), flushError.getMessage());
    }

    @Test
    void namespaceAdoptionProceedsWhenEndingSessionFlushFailsAndKeepsTheFailureVisible()
        throws Exception {
        final WorldIdentity oldWorld = new WorldIdentity("play.example.net", "old-world");
        final WorldIdentity newWorld = new WorldIdentity("play.example.net", "new-world");
        final SessionGuard.Session oldSession =
            new SessionGuard.Session(11L, oldWorld, DimensionId.OVERWORLD);
        final SessionGuard.Session newSession =
            new SessionGuard.Session(12L, newWorld, DimensionId.OVERWORLD);
        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, null, null, LOGGER
            );
            cache.onSessionChanged(oldSession);
            putChunk(mapWorlds, oldSession.token(), 0, 0, (short) 64);
            final Path oldDir = seedLegacyWorld(tempDir, oldWorld);
            final Path newDir = tempDir.resolve(newWorld.serverId()).resolve(newWorld.worldId());

            cache.onSessionChanged(newSession);
            final CompletableFuture<Void> adoption = cache.adoptNamespace(
                newWorld, oldWorld.worldId(),
                List.of(new NamespaceAdoption.Store(tempDir, "")), LOGGER
            );

            assertNull(adoption.get(5, TimeUnit.SECONDS),
                "a failed ending flush must not skip namespace adoption");
            assertTrue(Files.isRegularFile(newDir.resolve("marker")),
                "everything the ending session had already persisted must follow the namespace");
            assertFalse(Files.exists(oldDir), "the old namespace must not survive the move");
            assertSessionEndFlushFailed(cache);
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void namespaceAdoptionWaitsForAnEndingFlushStillInFlightEvenThoughItWillFail()
        throws Exception {
        final WorldIdentity oldWorld = new WorldIdentity("play.example.net", "old-in-flight");
        final WorldIdentity newWorld = new WorldIdentity("play.example.net", "new-in-flight");
        final SessionGuard.Session oldSession =
            new SessionGuard.Session(31L, oldWorld, DimensionId.OVERWORLD);
        final SessionGuard.Session newSession =
            new SessionGuard.Session(32L, newWorld, DimensionId.OVERWORLD);
        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, null, null, LOGGER
            );
            cache.onSessionChanged(oldSession);
            putChunk(mapWorlds, oldSession.token(), 0, 0, (short) 64);
            final Path oldDir = seedLegacyWorld(tempDir, oldWorld);
            final Path newDir = tempDir.resolve(newWorld.serverId()).resolve(newWorld.worldId());

            // Park the IO thread so the ending session's doomed flush stays queued behind it.
            final CountDownLatch blocked = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            executors.io().execute(() -> {
                blocked.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blocked.await(5, TimeUnit.SECONDS));

            cache.onSessionChanged(newSession);
            final CompletableFuture<Void> adoption = cache.adoptNamespace(
                newWorld, oldWorld.worldId(),
                List.of(new NamespaceAdoption.Store(tempDir, "")), LOGGER
            );

            assertFalse(cache.lastSessionEndFlush().isDone(), "the doomed flush is still queued");
            assertFalse(adoption.isDone(), "adoption must wait while the ending flush is queued");
            assertTrue(Files.isRegularFile(oldDir.resolve("marker")),
                "nothing may move while old-namespace IO is still queued");

            release.countDown();
            assertNull(adoption.get(5, TimeUnit.SECONDS));
            assertTrue(Files.isRegularFile(newDir.resolve("marker")),
                "adoption must run once the ending flush has failed");
            assertFalse(Files.exists(oldDir));
            assertSessionEndFlushFailed(cache);
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void singleplayerNamespaceMigrationProceedsWhenEndingSessionFlushFails() throws Exception {
        final Path saveRoot = tempDir.resolve("saves").resolve("Renamed World");
        Files.createDirectories(saveRoot);
        Files.writeString(saveRoot.resolve("level.dat"), "test save");
        final WorldIdentity modern = WorldIdentity.singleplayerSave(saveRoot);
        final WorldIdentity legacy = new WorldIdentity("local", modern.legacyStorageIds().get(0));
        final SessionGuard.Session legacySession =
            new SessionGuard.Session(41L, legacy, DimensionId.OVERWORLD);
        final SessionGuard.Session modernSession =
            new SessionGuard.Session(42L, modern, DimensionId.OVERWORLD);
        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, null, null, LOGGER
            );
            cache.onSessionChanged(legacySession);
            putChunk(mapWorlds, legacySession.token(), 0, 0, (short) 64);
            final Path legacyDir = seedLegacyWorld(tempDir, legacy);
            final Path modernDir = tempDir.resolve("local").resolve(modern.worldId());

            // The rotated identity lists the ending session's namespace as legacy storage, so the
            // move waits for that session's flush instead of running inline.
            cache.onSessionChanged(modernSession);
            // Draining IO waits for the move: the IO thread queues behind the migration's join().
            executors.io().submit(() -> { }).get(5, TimeUnit.SECONDS);

            assertTrue(Files.isRegularFile(modernDir.resolve("marker")),
                "a failed ending flush must not skip the legacy storage move");
            assertFalse(Files.exists(legacyDir), "the legacy namespace must not survive the move");
            assertSessionEndFlushFailed(cache);
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void rapidSessionSwitchKeepsEarlierFailedFlushVisibleWhileAdoptionProceeds() throws Exception {
        final WorldIdentity oldWorld = new WorldIdentity("play.example.net", "old-rapid");
        final WorldIdentity midWorld = new WorldIdentity("play.example.net", "mid-rapid");
        final WorldIdentity newWorld = new WorldIdentity("play.example.net", "new-rapid");
        final SessionGuard.Session oldSession =
            new SessionGuard.Session(21L, oldWorld, DimensionId.OVERWORLD);
        final SessionGuard.Session midSession =
            new SessionGuard.Session(22L, midWorld, DimensionId.OVERWORLD);
        final SessionGuard.Session newSession =
            new SessionGuard.Session(23L, newWorld, DimensionId.OVERWORLD);
        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, null, null, LOGGER
            );
            cache.onSessionChanged(oldSession);
            putChunk(mapWorlds, oldSession.token(), 0, 0, (short) 64);
            final Path oldDir = seedLegacyWorld(tempDir, oldWorld);
            final Path newDir = tempDir.resolve(newWorld.serverId()).resolve(newWorld.worldId());

            // Session A's flush fails, then session B switches quickly before adoption so its
            // own flush succeeds and would overwrite the last-flush slot without cumulative chaining.
            cache.onSessionChanged(midSession);
            cache.onSessionChanged(newSession);

            final CompletableFuture<Void> adoption = cache.adoptNamespace(
                newWorld, oldWorld.worldId(),
                List.of(new NamespaceAdoption.Store(tempDir, "")), LOGGER
            );

            assertNull(adoption.get(5, TimeUnit.SECONDS),
                "the earlier failed flush must not skip namespace adoption");
            assertTrue(Files.isRegularFile(newDir.resolve("marker")),
                "everything the ending session had already persisted must follow the namespace");
            assertFalse(Files.exists(oldDir), "the old namespace must not survive the move");
            assertSessionEndFlushFailed(cache);
        } finally {
            executors.shutdown(2_000L);
        }
    }

    /**
     * Seeds {@code <root>/<serverId>/<worldId>} with a marker and blocks the surface layer
     * directory so a dirty surface region cannot be written.
     */
    private static Path seedLegacyWorld(
        final Path root,
        final WorldIdentity world
    ) throws IOException {
        final Path worldDir = root.resolve(world.serverId()).resolve(world.worldId());
        Files.createDirectories(worldDir.resolve(DimensionId.OVERWORLD.fileName()));
        Files.writeString(worldDir.resolve("marker"), "legacy");
        Files.writeString(
            worldDir.resolve(DimensionId.OVERWORLD.fileName()).resolve(MapLayer.SURFACE.cacheId()),
            "not a directory"
        );
        return worldDir;
    }

    /** The failure stays observable after the namespace moved: #248's other half. */
    private static void assertSessionEndFlushFailed(final RegionCacheService cache) {
        final CompletionException error = assertThrows(
            CompletionException.class, () -> cache.lastSessionEndFlush().join()
        );
        final RegionDiskCache.RegionFlushException flushError =
            findCause(error, RegionDiskCache.RegionFlushException.class);
        assertNotNull(flushError, () -> "expected flush failure in " + error);
        assertTrue(flushError.getMessage().contains("r.0.0.cfr"), flushError.getMessage());
    }

    private static SessionGuard.Session session(final long token, final String worldId) {
        return new SessionGuard.Session(
            token, new WorldIdentity("local", worldId), DimensionId.OVERWORLD
        );
    }

    private static Path regionFile(
        final Path worldDir, final SessionGuard.Session session, final int regionX, final int regionZ
    ) {
        return worldDir.resolve(session.dimension().fileName())
            .resolve(MapLayer.SURFACE.cacheId())
            .resolve("r." + regionX + "." + regionZ + ".cfr");
    }

    private static void putChunk(
        final MapWorldService mapWorlds,
        final long token,
        final int chunkX,
        final int chunkZ,
        final short height
    ) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        Arrays.fill(surfaceY, height);
        final String[] biomeId = new String[ChunkSnapshot.COLUMNS];
        Arrays.fill(biomeId, "minecraft:plains");
        final int[] color = new int[ChunkSnapshot.COLUMNS];
        Arrays.fill(color, 0xFF223344);
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(kind, (byte) SurfaceKind.LAND.ordinal());
        mapWorlds.current().put(
            MapLayer.SURFACE,
            new ChunkSnapshot(
                chunkX, chunkZ, token, 5L,
                surfaceY, biomeId, new byte[ChunkSnapshot.COLUMNS],
                color, color, new int[ChunkSnapshot.COLUMNS], kind,
                new byte[ChunkSnapshot.COLUMNS]
            ),
            SampleSource.REAL_LIVE
        );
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
