package cn.net.rms.confluxmap.core.waypoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.IOException;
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

class WaypointServiceTest {
    private static final Logger LOGGER = LogManager.getLogger("WaypointServiceTest");

    @Test
    void playerCanAssignLegacyMultiplayerWaypointsToAnExistingWorld(
        @TempDir final Path tempDir
    ) {
        final String serverId = "play.example.net";
        final WorldIdentity targetWorld = new WorldIdentity(serverId, "client-target");
        final Path legacyFile = tempDir.resolve(serverId).resolve("world.json");
        final Path targetFile = tempDir.resolve(serverId).resolve("client-target.json");
        final UUID sharedId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        final Waypoint targetCopy = waypoint(sharedId, "Target copy", "Target set");
        final Waypoint legacyCopy = waypoint(sharedId, "Legacy copy", "Legacy set");
        final Waypoint legacyOnly = waypoint(
            UUID.fromString("00000000-0000-0000-0000-000000000002"),
            "Legacy only",
            "Legacy set"
        );
        WaypointIo.save(legacyFile, new WaypointStore.State(
            List.of(new WaypointSet("Legacy set")), List.of(legacyCopy, legacyOnly)
        ), LOGGER);
        WaypointIo.save(targetFile, new WaypointStore.State(
            List.of(new WaypointSet("Target set")), List.of(targetCopy)
        ), LOGGER);

        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(
                1L, targetWorld, DimensionId.OVERWORLD
            ));

            assertTrue(service.hasLegacyMultiplayerWaypoints(serverId));
            assertEquals(
                new WaypointService.LegacyMigrationResult(
                    WaypointService.LegacyMigrationStatus.APPLIED, 1, 1
                ),
                service.migrateLegacyMultiplayerWaypoints(targetWorld)
            );

            assertEquals(List.of("Target copy", "Legacy only"), service.list().stream()
                .map(waypoint -> waypoint.name)
                .toList());
            assertEquals(
                List.of(
                    WaypointSet.DEFAULT,
                    new WaypointSet("Target set"),
                    new WaypointSet("Legacy set")
                ),
                service.current().sets()
            );
            assertEquals(
                List.of("Target copy", "Legacy only"),
                WaypointIo.load(targetFile, LOGGER).stream().map(waypoint -> waypoint.name).toList()
            );
            assertFalse(Files.exists(legacyFile));
            assertTrue(Files.isRegularFile(legacyFile.resolveSibling("world.json.migrated")));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void migratingTheActiveLegacyWorldCannotResaveItsOldWaypoints(
        @TempDir final Path tempDir
    ) {
        final String serverId = "play.example.net";
        final WorldIdentity legacyWorld = new WorldIdentity(serverId, "world");
        final WorldIdentity targetWorld = new WorldIdentity(serverId, "client-target");
        final Path legacyFile = tempDir.resolve(serverId).resolve("world.json");
        final Path targetFile = tempDir.resolve(serverId).resolve("client-target.json");
        WaypointIo.save(legacyFile, List.of(waypoint(
            UUID.fromString("00000000-0000-0000-0000-000000000001"),
            "Old home",
            ""
        )), LOGGER);

        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(
                1L, legacyWorld, DimensionId.OVERWORLD
            ));

            assertEquals(
                WaypointService.LegacyMigrationStatus.APPLIED,
                service.migrateLegacyMultiplayerWaypoints(targetWorld).status()
            );
            assertTrue(service.list().isEmpty());

            service.current().add(waypoint(
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                "New point",
                ""
            ));
            service.onSessionChanged(SessionGuard.Session.NONE);

            assertEquals(List.of("Old home"), WaypointIo.load(targetFile, LOGGER).stream()
                .map(waypoint -> waypoint.name)
                .toList());
            assertEquals(List.of("New point"), WaypointIo.load(legacyFile, LOGGER).stream()
                .map(waypoint -> waypoint.name)
                .toList());
            assertFalse(service.hasLegacyMultiplayerWaypoints(serverId));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void playerCanAssignLegacyWaypointsToAnInactiveWorld(@TempDir final Path tempDir) {
        final String serverId = "play.example.net";
        final WorldIdentity activeWorld = new WorldIdentity(serverId, "client-active");
        final WorldIdentity targetWorld = new WorldIdentity(serverId, "client-inactive");
        final Path legacyFile = tempDir.resolve(serverId).resolve("world.json");
        final Path targetFile = tempDir.resolve(serverId).resolve("client-inactive.json");
        WaypointIo.save(legacyFile, List.of(waypoint(
            UUID.fromString("00000000-0000-0000-0000-000000000001"),
            "Old home",
            ""
        )), LOGGER);

        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(
                1L, activeWorld, DimensionId.OVERWORLD
            ));

            assertEquals(
                WaypointService.LegacyMigrationStatus.APPLIED,
                service.migrateLegacyMultiplayerWaypoints(targetWorld).status()
            );

            assertEquals(activeWorld, service.current().world());
            assertEquals(List.of("Old home"), WaypointIo.load(targetFile, LOGGER).stream()
                .map(waypoint -> waypoint.name)
                .toList());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void failedTargetSaveRestoresWorldJson(@TempDir final Path tempDir) throws IOException {
        final String serverId = "play.example.net";
        final WorldIdentity targetWorld = new WorldIdentity(serverId, "client-target");
        final Path legacyFile = tempDir.resolve(serverId).resolve("world.json");
        final Path targetFile = tempDir.resolve(serverId).resolve("client-target.json");
        WaypointIo.save(legacyFile, List.of(waypoint(
            UUID.fromString("00000000-0000-0000-0000-000000000001"),
            "Old home",
            ""
        )), LOGGER);
        WaypointIo.save(targetFile, List.of(), LOGGER);
        final Path blockedTemporaryFile = targetFile.resolveSibling("client-target.json.tmp");
        Files.createDirectories(blockedTemporaryFile);
        Files.writeString(blockedTemporaryFile.resolve("blocker"), "cannot replace this directory");

        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);

            assertEquals(
                WaypointService.LegacyMigrationStatus.FAILED,
                service.migrateLegacyMultiplayerWaypoints(targetWorld).status()
            );

            assertEquals(List.of("Old home"), WaypointIo.load(legacyFile, LOGGER).stream()
                .map(waypoint -> waypoint.name)
                .toList());
            assertFalse(Files.exists(legacyFile.resolveSibling("world.json.migrated")));
            assertTrue(service.hasLegacyMultiplayerWaypoints(serverId));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void firstSessionMigratesAndLoadsLegacySingleplayerWaypoints(@TempDir final Path tempDir) throws IOException {
        final Path saveRoot = createSave(tempDir.resolve("saves").resolve("New World"));
        final WorldIdentity world = WorldIdentity.singleplayerSave(saveRoot);
        final String oldestLegacyId = world.legacyStorageIds().get(world.legacyStorageIds().size() - 1);
        final Path legacyFile = tempDir.resolve("local").resolve(oldestLegacyId + ".json");
        final Path currentFile = tempDir.resolve("local").resolve(world.worldId() + ".json");
        final Waypoint waypoint = Waypoint.create(
            "Home", DimensionId.OVERWORLD, 12.0, 64.0, -8.0, 0xFFFF0000, "", Waypoint.Type.NORMAL
        );
        WaypointIo.save(legacyFile, List.of(waypoint), LOGGER);

        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));

            assertEquals(1, service.list().size());
            assertEquals("Home", service.list().get(0).name);
            assertTrue(Files.isRegularFile(currentFile));
            assertFalse(Files.exists(legacyFile));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void collidingLegacyWaypointsAreNotAssignedToEitherSave(@TempDir final Path tempDir) throws IOException {
        final Path saves = tempDir.resolve("saves");
        final Path firstSave = createSave(saves.resolve("A B"));
        createSave(saves.resolve("a_b"));
        final WorldIdentity world = WorldIdentity.singleplayerSave(firstSave);
        final Path legacyFile = tempDir.resolve("local").resolve("a_b.json");
        WaypointIo.save(legacyFile, List.of(Waypoint.create(
            "Mixed", DimensionId.OVERWORLD, 0.0, 64.0, 0.0, 0xFFFFFFFF, "", Waypoint.Type.NORMAL
        )), LOGGER);

        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));

            assertTrue(service.list().isEmpty());
            assertTrue(Files.isRegularFile(legacyFile));
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void outgoingSaveDoesNotWaitBehindBlockedIoQueue(@TempDir final Path tempDir) throws Exception {
        final Path saveRoot = createSave(tempDir.resolve("saves").resolve("New World"));
        final WorldIdentity world = WorldIdentity.singleplayerSave(saveRoot);
        final SessionGuard.Session session = new SessionGuard.Session(1L, world, DimensionId.OVERWORLD);
        final CountDownLatch ioBlocked = new CountDownLatch(1);
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            executors.io().execute(() -> {
                ioBlocked.countDown();
                try {
                    releaseIo.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(ioBlocked.await(1L, TimeUnit.SECONDS));

            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(session);
            service.current().add(Waypoint.create(
                "Old", DimensionId.OVERWORLD, 0.0, 64.0, 0.0, 0xFFFF0000, "", Waypoint.Type.NORMAL
            ));
            service.current().add(Waypoint.create(
                "Latest", DimensionId.OVERWORLD, 1.0, 64.0, 2.0, 0xFFFFFFFF, "", Waypoint.Type.NORMAL
            ));
            final CountDownLatch saved = new CountDownLatch(1);
            final Throwable[] failure = new Throwable[1];
            final Thread closer = new Thread(() -> {
                try {
                    service.onSessionChanged(SessionGuard.Session.NONE);
                } catch (final Throwable error) {
                    failure[0] = error;
                } finally {
                    saved.countDown();
                }
            });
            closer.start();
            assertTrue(saved.await(1L, TimeUnit.SECONDS), "outgoing save must not block on the IO queue");
            closer.join(1_000L);
            if (failure[0] != null) {
                throw new AssertionError(failure[0]);
            }
            assertEquals(
                List.of("Old", "Latest"),
                WaypointIo.load(tempDir.resolve("local").resolve(world.worldId() + ".json"), LOGGER)
                    .stream().map(waypoint -> waypoint.name).toList()
            );
            releaseIo.countDown();
            executors.io().submit(() -> { }).get();
            assertEquals(
                List.of("Old", "Latest"),
                WaypointIo.load(tempDir.resolve("local").resolve(world.worldId() + ".json"), LOGGER)
                    .stream().map(waypoint -> waypoint.name).toList(),
                "a superseded queued save must not overwrite the newer outgoing snapshot"
            );
        } finally {
            releaseIo.countDown();
            executors.shutdown(1000L);
        }
    }

    @Test
    void recreatedSaveWithTheSameDirectoryNameDoesNotInheritWaypoints(@TempDir final Path tempDir) throws IOException {
        final Path saveRoot = createSave(tempDir.resolve("saves").resolve("New World"));
        final WorldIdentity deletedWorld = WorldIdentity.singleplayerSave(saveRoot);
        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir.resolve("waypoints"), executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, deletedWorld, DimensionId.OVERWORLD));
            service.current().add(Waypoint.create(
                "Old home", DimensionId.OVERWORLD, 12.0, 64.0, -8.0, 0xFFFF0000, "", Waypoint.Type.NORMAL
            ));
            service.onSessionChanged(SessionGuard.Session.NONE);

            deleteSave(saveRoot);
            final WorldIdentity recreatedWorld = WorldIdentity.singleplayerSave(createSave(saveRoot));
            service.onSessionChanged(new SessionGuard.Session(2L, recreatedWorld, DimensionId.OVERWORLD));

            assertTrue(service.list().isEmpty());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void sameWorldResumeWaitsForTheOutgoingSnapshot(@TempDir final Path tempDir) throws Exception {
        final Path saveRoot = createSave(tempDir.resolve("saves").resolve("New World"));
        final WorldIdentity world = WorldIdentity.singleplayerSave(saveRoot);
        final SessionGuard.Session session = new SessionGuard.Session(1L, world, DimensionId.OVERWORLD);
        final CountDownLatch ioBlocked = new CountDownLatch(1);
        final CountDownLatch releaseIo = new CountDownLatch(1);
        final MapExecutors executors = new MapExecutors();
        try {
            executors.io().execute(() -> {
                ioBlocked.countDown();
                try {
                    releaseIo.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(ioBlocked.await(1L, TimeUnit.SECONDS));

            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(session);
            service.current().add(Waypoint.create(
                "Latest", DimensionId.OVERWORLD, 1.0, 64.0, 2.0, 0xFFFFFFFF, "", Waypoint.Type.NORMAL
            ));

            final Thread releaser = new Thread(() -> {
                try {
                    Thread.sleep(200L);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    releaseIo.countDown();
                }
            });
            releaser.start();
            service.onSessionChanged(SessionGuard.Session.NONE);
            service.onSessionChanged(new SessionGuard.Session(2L, world, DimensionId.OVERWORLD));
            releaser.join();

            assertEquals(1, service.list().size());
            assertEquals("Latest", service.list().get(0).name);
        } finally {
            releaseIo.countDown();
            executors.shutdown(1000L);
        }
    }

    @Test
    void emptyCustomSetPersistsAndIsAvailableThroughReadOnlyView(@TempDir final Path tempDir) {
        final WorldIdentity world = new WorldIdentity("server", "world");
        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            assertEquals(WorldIdentity.NONE, service.snapshot().world());

            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            assertEquals(WaypointStore.MutationResult.APPLIED, service.current().createSet("Empty"));
            assertEquals(
                List.of(WaypointSet.DEFAULT, new WaypointSet("Empty")),
                service.snapshot().sets()
            );

            service.onSessionChanged(SessionGuard.Session.NONE);
            service.onSessionChanged(new SessionGuard.Session(2L, world, DimensionId.OVERWORLD));

            assertEquals(
                List.of(WaypointSet.DEFAULT, new WaypointSet("Empty")),
                service.current().sets()
            );
            assertTrue(service.list().isEmpty());
        } finally {
            executors.shutdown(1000L);
        }
    }

    @Test
    void partiallyRecoveredWorldSurvivesLeavingAndReentering(@TempDir final Path tempDir) throws IOException {
        final String document = "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"sets\": [{\"name\": \"Trips\", \"collapsed\": true}],\n"
            + "  \"waypoints\": [{\n"
            + "    \"id\": \"00000000-0000-0000-0000-000000000001\",\n"
            + "    \"name\": \"A\",\n"
            + "    \"dimensionId\": \"minecraft:overworld\",\n"
            + "    \"x\": 1.0, \"y\": 60.0, \"z\": 1.0\n"
            + "  }, null]\n"
            + "}\n";
        assertReadOnlyWorldSurvivesWorldSwitch(
            tempDir, "partial", document, 1, List.of("A"),
            List.of(WaypointSet.DEFAULT, new WaypointSet("Trips", true))
        );
    }

    @Test
    void futureSchemaWorldStaysReadOnlyAcrossWorldSwitches(@TempDir final Path tempDir) throws IOException {
        final String document = "{\n"
            + "  \"schemaVersion\": 999,\n"
            + "  \"sets\": {\"futureShape\": true},\n"
            + "  \"waypoints\": \"futureShape\"\n"
            + "}\n";
        assertReadOnlyWorldSurvivesWorldSwitch(
            tempDir, "future", document, 0, List.of(), List.of(WaypointSet.DEFAULT)
        );
    }

    private static void assertReadOnlyWorldSurvivesWorldSwitch(
        final Path tempDir,
        final String worldId,
        final String document,
        final int skippedRecords,
        final List<String> names,
        final List<WaypointSet> sets
    ) throws IOException {
        final WorldIdentity readOnly = new WorldIdentity("server", worldId);
        final WorldIdentity other = new WorldIdentity("server", "other");
        final Path file = tempDir.resolve("server").resolve(worldId + ".json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, document);
        final MapExecutors executors = new MapExecutors();
        try {
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);

            service.onSessionChanged(new SessionGuard.Session(1L, readOnly, DimensionId.OVERWORLD));
            assertEquals(names, service.list().stream().map(waypoint -> waypoint.name).toList());
            assertEquals(sets, service.current().sets());
            assertFalse(service.current().persistenceWritable());
            assertEquals(
                WaypointStore.MutationResult.READ_ONLY,
                service.current().createSet("Denied")
            );

            service.onSessionChanged(new SessionGuard.Session(2L, other, DimensionId.OVERWORLD));
            service.onSessionChanged(SessionGuard.Session.NONE);
            service.onSessionChanged(new SessionGuard.Session(3L, readOnly, DimensionId.OVERWORLD));

            assertEquals(names, service.list().stream().map(waypoint -> waypoint.name).toList());
            assertEquals(sets, service.current().sets());
            assertFalse(service.current().persistenceWritable(), "reloading must not make the file writable");
            assertEquals(skippedRecords, service.current().skippedRecordCount());
            assertEquals(document, Files.readString(file), "leaving the world must not rewrite the file");
            assertTrue(Files.notExists(file.resolveSibling(worldId + ".json.bad")));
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
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            assertFalse(service.hasUnsavedChanges());

            assertTimeoutPreemptively(
                Duration.ofMillis(200),
                () -> service.onSessionChanged(SessionGuard.Session.NONE)
            );
            assertFalse(service.hasUnsavedChanges());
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
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            service.current().add(Waypoint.create(
                "Saved", DimensionId.OVERWORLD, 1.0, 64.0, 2.0, 0xFFFFFFFF, "", Waypoint.Type.NORMAL
            ));
            assertTrue(service.flushAsync().get(2L, TimeUnit.SECONDS));
            assertFalse(service.hasUnsavedChanges());

            blockIo(executors, releaseIo);
            assertTimeoutPreemptively(
                Duration.ofMillis(200),
                () -> service.onSessionChanged(SessionGuard.Session.NONE)
            );
            assertEquals(
                List.of("Saved"),
                WaypointIo.load(tempDir.resolve("server").resolve("saved.json"), LOGGER).stream()
                    .map(waypoint -> waypoint.name).toList()
            );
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
            final WaypointService service = new WaypointService(tempDir, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, world, DimensionId.OVERWORLD));
            blockIo(executors, releaseIo);
            service.current().add(Waypoint.create(
                "Latest", DimensionId.OVERWORLD, 1.0, 64.0, 2.0, 0xFFFFFFFF, "", Waypoint.Type.NORMAL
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
                List.of("Latest"),
                WaypointIo.load(tempDir.resolve("server").resolve("flush.json"), LOGGER).stream()
                    .map(waypoint -> waypoint.name).toList()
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
            final WaypointService service = new WaypointService(blocked, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(
                1L, new WorldIdentity("server", "world"), DimensionId.OVERWORLD
            ));
            service.current().add(Waypoint.create(
                "Home", DimensionId.OVERWORLD, 1.0, 64.0, 2.0, 0xFFFFFFFF, "", Waypoint.Type.NORMAL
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

    private static Path createSave(final Path root) throws IOException {
        Files.createDirectories(root);
        Files.writeString(root.resolve("level.dat"), "test save");
        return root;
    }

    private static Waypoint waypoint(final UUID id, final String name, final String group) {
        return new Waypoint(
            id,
            name,
            DimensionId.OVERWORLD,
            12.0,
            64.0,
            -8.0,
            0xFFFFFFFF,
            group,
            true,
            Waypoint.Type.NORMAL,
            1L
        );
    }

    private static void deleteSave(final Path root) throws IOException {
        Files.delete(root.resolve("confluxmap").resolve("world_uuid.json"));
        Files.delete(root.resolve("confluxmap"));
        Files.delete(root.resolve("level.dat"));
        Files.delete(root);
    }
}
