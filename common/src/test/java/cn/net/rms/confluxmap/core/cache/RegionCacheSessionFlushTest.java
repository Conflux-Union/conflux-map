package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Issue #248: session-end flush failures and rejections must propagate to callers. */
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
    void namespaceAdoptionFailsWhenEndingSessionFlushFailsAndLeavesLegacyNamespace()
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

            final Path oldDir = tempDir.resolve(oldWorld.serverId()).resolve(oldWorld.worldId());
            Files.createDirectories(oldDir.resolve(DimensionId.OVERWORLD.fileName()));
            Files.writeString(oldDir.resolve("marker"), "legacy");
            // Block the surface layer directory so the dirty region cannot be written.
            Files.writeString(
                oldDir.resolve(DimensionId.OVERWORLD.fileName()).resolve(MapLayer.SURFACE.cacheId()),
                "not a directory"
            );

            cache.onSessionChanged(newSession);
            final CompletableFuture<Void> adoption = cache.adoptNamespace(
                newWorld, oldWorld.worldId(),
                List.of(new NamespaceAdoption.Store(tempDir, "")), LOGGER
            );

            final ExecutionException error = assertThrows(
                ExecutionException.class, () -> adoption.get(5, TimeUnit.SECONDS)
            );
            final RegionDiskCache.RegionFlushException flushError =
                findCause(error, RegionDiskCache.RegionFlushException.class);
            assertNotNull(flushError, () -> "expected flush failure in " + error);
            assertTrue(flushError.getMessage().contains("r.0.0.cfr"), flushError.getMessage());

            assertTrue(Files.isRegularFile(oldDir.resolve("marker")),
                "a failed ending flush must not let namespace adoption proceed");
            assertFalse(Files.exists(tempDir.resolve(newWorld.serverId()).resolve(newWorld.worldId())
                .resolve("marker")));
            final CompletionException sessionFlushError = assertThrows(
                CompletionException.class, () -> cache.lastSessionEndFlush().join()
            );
            assertNotNull(findCause(sessionFlushError, RegionDiskCache.RegionFlushException.class));
        } finally {
            executors.shutdown(2_000L);
        }
    }

    @Test
    void rapidSessionSwitchKeepsEarlierFailedFlushVisibleToNamespaceAdoption() throws Exception {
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

            final Path oldDir = tempDir.resolve(oldWorld.serverId()).resolve(oldWorld.worldId());
            Files.createDirectories(oldDir.resolve(DimensionId.OVERWORLD.fileName()));
            Files.writeString(oldDir.resolve("marker"), "legacy");
            Files.writeString(
                oldDir.resolve(DimensionId.OVERWORLD.fileName()).resolve(MapLayer.SURFACE.cacheId()),
                "not a directory"
            );

            // Session A's flush fails, then session B switches quickly before adoption so its
            // own flush succeeds and would overwrite the last-flush slot without cumulative chaining.
            cache.onSessionChanged(midSession);
            cache.onSessionChanged(newSession);

            final CompletableFuture<Void> adoption = cache.adoptNamespace(
                newWorld, oldWorld.worldId(),
                List.of(new NamespaceAdoption.Store(tempDir, "")), LOGGER
            );

            final ExecutionException error = assertThrows(
                ExecutionException.class, () -> adoption.get(5, TimeUnit.SECONDS)
            );
            final RegionDiskCache.RegionFlushException flushError =
                findCause(error, RegionDiskCache.RegionFlushException.class);
            assertNotNull(flushError, () -> "expected earlier flush failure in " + error);
            assertTrue(flushError.getMessage().contains("r.0.0.cfr"), flushError.getMessage());

            assertTrue(Files.isRegularFile(oldDir.resolve("marker")),
                "a failed ending flush must still block namespace adoption after rapid switching");
            assertFalse(Files.exists(tempDir.resolve(newWorld.serverId()).resolve(newWorld.worldId())
                .resolve("marker")));
            final CompletionException sessionFlushError = assertThrows(
                CompletionException.class, () -> cache.lastSessionEndFlush().join()
            );
            assertNotNull(findCause(sessionFlushError, RegionDiskCache.RegionFlushException.class));
        } finally {
            executors.shutdown(2_000L);
        }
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
