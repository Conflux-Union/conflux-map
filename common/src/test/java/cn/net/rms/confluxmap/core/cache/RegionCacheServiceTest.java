package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.NamespaceAdoption;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionCacheServiceTest {
    private static final Logger LOGGER = LogManager.getLogger("RegionCacheServiceTest");

    @Test
    void firstSessionMigratesLegacySingleplayerCacheDirectory(@TempDir final Path tempDir) throws IOException {
        final Path saveRoot = createSave(tempDir.resolve("saves").resolve("New World"));
        final WorldIdentity world = WorldIdentity.singleplayerSave(saveRoot);
        final Path legacyDir = tempDir.resolve("local").resolve(world.legacyStorageIds().get(0));
        final Path currentDir = tempDir.resolve("local").resolve(world.worldId());
        Files.createDirectories(legacyDir);
        Files.writeString(legacyDir.resolve("marker"), "legacy cache");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(tempDir, mapWorlds, executors, null, null, LOGGER);

            cache.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));

            assertTrue(Files.isRegularFile(currentDir.resolve("marker")));
            assertFalse(Files.exists(legacyDir));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void collidingLegacyCacheIsNotAssignedToEitherSave(@TempDir final Path tempDir) throws IOException {
        final Path saves = tempDir.resolve("saves");
        final Path firstSave = createSave(saves.resolve("A B"));
        createSave(saves.resolve("a_b"));
        final WorldIdentity world = WorldIdentity.singleplayerSave(firstSave);
        final Path legacyDir = tempDir.resolve("local").resolve("a_b");
        final Path currentDir = tempDir.resolve("local").resolve(world.worldId());
        Files.createDirectories(legacyDir);
        Files.writeString(legacyDir.resolve("marker"), "mixed legacy cache");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(tempDir, mapWorlds, executors, null, null, LOGGER);

            cache.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));

            assertFalse(Files.exists(currentDir.resolve("marker")));
            assertTrue(Files.isRegularFile(legacyDir.resolve("marker")));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void companionSessionLeavesTheLegacyNamespaceForExplicitMigration(@TempDir final Path tempDir)
        throws IOException {
        final WorldIdentity world = WorldIdentity.companionMultiplayer(
            "play.example.net:25565", "11111111-2222-3333-4444-555555555555"
        );
        final Path legacyDir = tempDir.resolve(world.serverId()).resolve("world");
        final Path currentDir = tempDir.resolve(world.serverId()).resolve(world.worldId());
        Files.createDirectories(legacyDir);
        Files.writeString(legacyDir.resolve("marker"), "legacy cache");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, null, null, LOGGER
            );

            cache.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));

            assertTrue(Files.isRegularFile(legacyDir.resolve("marker")));
            assertFalse(Files.exists(currentDir.resolve("marker")));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void readOnlyBrowserNeverMigratesLegacySingleplayerCacheDirectory(@TempDir final Path tempDir)
        throws IOException {
        final Path saveRoot = createSave(tempDir.resolve("saves").resolve("New World"));
        final WorldIdentity world = WorldIdentity.singleplayerSave(saveRoot);
        final Path legacyDir = tempDir.resolve("local").resolve(world.legacyStorageIds().get(0));
        final Path currentDir = tempDir.resolve("local").resolve(world.worldId());
        Files.createDirectories(legacyDir);
        Files.writeString(legacyDir.resolve("marker"), "legacy cache");

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, null, null, LOGGER, true
            );

            cache.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));

            assertTrue(Files.isRegularFile(legacyDir.resolve("marker")));
            assertFalse(Files.exists(currentDir));
        } finally {
            executors.shutdown(1000L);
        }
    }

    private static Path createSave(final Path root) throws IOException {
        Files.createDirectories(root);
        Files.writeString(root.resolve("level.dat"), "test save");
        return root;
    }

    @Test
    void namespaceAdoptionWaitsForQueuedIoAndDoesNotBlockCaller(@TempDir final Path tempDir)
        throws Exception {
        final WorldIdentity legacy = WorldIdentity.companionMultiplayer(
            "play.example.net:25565", "11111111-2222-3333-4444-555555555555", "old-world"
        );
        final WorldIdentity adopted = WorldIdentity.companionMultiplayer(
            "play.example.net:25565", "aaaaaaaa-0000-0000-0000-000000000000", "old-world"
        );
        final Path oldDir = tempDir.resolve(legacy.serverId()).resolve("old-world");
        Files.createDirectories(oldDir);
        Files.writeString(oldDir.resolve("marker"), "old");
        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, null, null, LOGGER
            );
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
            final CompletableFuture<Void> adoption = cache.adoptNamespace(
                adopted, "old-world",
                List.of(new NamespaceAdoption.Store(tempDir, "")), LOGGER
            );
            assertFalse(adoption.isDone(), "adoption must wait behind queued old-namespace IO");
            assertTrue(Files.exists(oldDir.resolve("marker")));
            release.countDown();
            adoption.join();
            assertTrue(Files.isRegularFile(
                tempDir.resolve(adopted.serverId()).resolve(adopted.worldId()).resolve("marker")
            ));
            assertFalse(Files.exists(oldDir));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void adoptNamespaceFollowedBySessionMigrationDoesNotDeadlock(@TempDir final Path tempDir)
        throws Exception {
        final Path saveRoot = createSave(tempDir.resolve("saves").resolve("DeadlockWorld"));
        final WorldIdentity modern = WorldIdentity.singleplayerSave(saveRoot);
        final WorldIdentity legacy = new WorldIdentity("local", modern.legacyStorageIds().get(0));
        final Path oldAdoptedDir = tempDir.resolve("play.example.net").resolve("old-world");
        Files.createDirectories(oldAdoptedDir);
        Files.writeString(oldAdoptedDir.resolve("marker"), "old");
        final WorldIdentity adopted = WorldIdentity.companionMultiplayer(
            "play.example.net", "aaaaaaaa-0000-0000-0000-000000000000", "old-world"
        );

        final MapExecutors executors = new MapExecutors();
        try {
            final MapWorldService mapWorlds = new MapWorldService();
            final RegionCacheService cache = new RegionCacheService(
                tempDir, mapWorlds, executors, null, null, LOGGER
            );
            cache.onSessionChanged(new SessionGuard.Session(1L, legacy, DimensionId.OVERWORLD));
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
            final CompletableFuture<Void> adoption = cache.adoptNamespace(
                adopted, "old-world",
                List.of(new NamespaceAdoption.Store(tempDir, "")), LOGGER
            );
            // Triggers waitForEndingFlush -> migration.join() on executors.io() while adoption
            // sits ahead of migration on snapshotTail.
            cache.onSessionChanged(new SessionGuard.Session(2L, modern, DimensionId.OVERWORLD));
            release.countDown();
            adoption.get(5, TimeUnit.SECONDS);
            final CompletableFuture<Void> ioDrained = new CompletableFuture<>();
            executors.io().execute(() -> ioDrained.complete(null));
            ioDrained.get(5, TimeUnit.SECONDS);
        } finally {
            executors.shutdown(2000L);
        }
    }
}
