package cn.net.rms.confluxmap.core.multiworld;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientWorldProfileIoTest {
    @TempDir
    Path tempDir;

    @Test
    void savesAndLoadsProfilesWithTheirRecognitionBindings() {
        final Path file = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileIo io = new ClientWorldProfileIo(
            file, LogManager.getLogger("ClientWorldProfileIoTest")
        );
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            registry,
            () -> UUID.fromString("00000000-0000-0000-0000-000000000001")
        );
        final ClientWorldProfile original = resolver.resolveVelocityServer(
            "example.net_25565",
            "Survival",
            new ClientWorldObservation(OptionalLong.of(42L), Map.of("brand", "hashed-brand")),
            null,
            false
        ).profile();
        resolver.rename("example.net_25565", original.id(), "Survival");

        io.save(registry);
        final ClientWorldProfileRegistry loaded = io.load();

        final ClientWorldProfile restored = loaded.profiles("example.net_25565").get(0);
        assertEquals("world", restored.storageId());
        assertEquals("Survival", restored.displayName());
        assertEquals(1, restored.bindingCount());
        assertTrue(restored.dimensionSignatureCount() > 0);
        assertEquals("survival", restored.velocityServerName().orElseThrow());
    }

    @Test
    void readsLegacyBindingsWithoutDimensionSignatures() throws Exception {
        final Path file = tempDir.resolve("client_worlds.json");
        Files.writeString(file, """
            {
              "schemaVersion": 1,
              "servers": {
                "example.net_25565": [
                  {
                    "id": "legacy",
                    "storageId": "world",
                    "displayName": "Legacy",
                    "bindings": [
                      {"hasSeed": true, "seedHash": 42, "signals": {"brand": "hashed"}}
                    ]
                  }
                ]
              }
            }
            """);
        final ClientWorldProfileIo io = new ClientWorldProfileIo(
            file, LogManager.getLogger("ClientWorldProfileIoTest")
        );
        final ClientWorldProfileRegistry registry = io.load();
        final ClientWorldProfile profile = registry.profiles("example.net_25565").get(0);
        assertEquals(1, profile.bindingCount());
        assertEquals(0, profile.dimensionSignatureCount());

        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        );
        final ClientWorldObservation observation = new ClientWorldObservation(
            OptionalLong.of(42L), Map.of("brand", "hashed-brand")
        );
        final ClientWorldResolution resolution = resolver.resolve("example.net_25565", observation);
        assertTrue(resolution.state() == ClientWorldResolution.State.RESOLVED);
        assertEquals("legacy", resolution.profile().id());
        assertTrue(resolution.profile().dimensionSignatureCount() > 0);
    }

    @Test
    void persistsPerDimensionSpawnAndSeedSignaturesAcrossReload() {
        final Path file = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileIo io = new ClientWorldProfileIo(
            file, LogManager.getLogger("ClientWorldProfileIoTest")
        );
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        );
        final SpawnPos overworldSpawn = new SpawnPos(10, 64, 20);
        final SpawnPos netherSpawn = new SpawnPos(30, 80, 40);
        final ClientWorldProfile profile = resolver.resolve(
            "example.net_25565",
            new ClientWorldObservation(
                OptionalLong.empty(), Map.of("brand", "same"), overworldSpawn, DimensionId.OVERWORLD
            )
        ).profile();
        resolver.learnDimension(
            "example.net_25565", profile.id(),
            new ClientWorldObservation(
                OptionalLong.of(77L), Map.of(), netherSpawn, DimensionId.NETHER
            )
        );
        io.save(registry);

        final ClientWorldProfile restored = io.load().profiles("example.net_25565").get(0);
        assertEquals(2, restored.dimensionSignatureCount());
        assertEquals(
            ClientWorldProfile.DimensionSignatureMatch.MATCH,
            restored.matchDimension(new ClientWorldObservation(
                OptionalLong.empty(), Map.of(), overworldSpawn, DimensionId.OVERWORLD
            ))
        );
        assertEquals(
            ClientWorldProfile.DimensionSignatureMatch.MATCH,
            restored.matchDimension(new ClientWorldObservation(
                OptionalLong.of(77L), Map.of(), netherSpawn, DimensionId.NETHER
            ))
        );
        assertEquals(
            ClientWorldProfile.DimensionSignatureMatch.CONFLICT,
            restored.matchDimension(new ClientWorldObservation(
                OptionalLong.empty(), Map.of(),
                new SpawnPos(999, 64, 999), DimensionId.OVERWORLD
            ))
        );
    }

    @Test
    void namesGivenToCompanionOwnedWorldsSurviveARestart() {
        final Path file = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileIo io = new ClientWorldProfileIo(
            file, LogManager.getLogger("ClientWorldProfileIoTest")
        );
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        );
        resolver.nameServerWorld("example.net", "world-uuid-1", "  Survival  ");
        resolver.nameServerWorld("example.net", "world-uuid-2", "Creative");

        io.save(registry);
        final ClientWorldProfileRegistry loaded = io.load();

        assertEquals("Survival", loaded.serverWorldName("example.net", "world-uuid-1").orElseThrow());
        assertEquals("Creative", loaded.serverWorldName("example.net", "world-uuid-2").orElseThrow());
        assertTrue(loaded.serverWorldName("other.net", "world-uuid-1").isEmpty());
    }

    @Test
    void clearingACompanionWorldNameLeavesNothingBehind() {
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        );
        resolver.nameServerWorld("example.net", "world-uuid-1", "Survival");

        resolver.nameServerWorld("example.net", "world-uuid-1", "   ");
        registry.normalize();

        assertTrue(registry.serverWorldName("example.net", "world-uuid-1").isEmpty());
    }

    @Test
    void quarantinesCorruptJsonAndReturnsAnEmptyRegistry() throws Exception {
        final Path file = tempDir.resolve("client_worlds.json");
        Files.writeString(file, "{not json");
        final ClientWorldProfileIo io = new ClientWorldProfileIo(
            file, LogManager.getLogger("ClientWorldProfileIoTest")
        );

        final ClientWorldProfileRegistry loaded = io.load();

        assertTrue(loaded.profiles("example.net_25565").isEmpty());
        assertTrue(Files.exists(file.resolveSibling("client_worlds.json.bad")));
    }

    @Test
    void deletingAProfilePersistsTheRemovalWithoutTouchingOtherServers() {
        final Path file = tempDir.resolve("client_worlds.json");
        final ClientWorldProfileIo io = new ClientWorldProfileIo(
            file, LogManager.getLogger("ClientWorldProfileIoTest")
        );
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(registry, UUID::randomUUID);
        final ClientWorldObservation observation = new ClientWorldObservation(
            OptionalLong.of(42L), Map.of("brand", "hashed-brand")
        );
        final ClientWorldProfile removed = resolver.resolve("example.net_25565", observation).profile();
        final ClientWorldProfile kept = resolver.resolve(
            "other.example.net_25565", observation
        ).profile();
        resolver.delete("example.net_25565", removed.id());
        io.save(registry);

        final ClientWorldProfileRegistry loaded = io.load();

        assertTrue(loaded.profiles("example.net_25565").isEmpty());
        assertEquals(1, loaded.profiles("other.example.net_25565").size());
        assertEquals(kept.id(), loaded.profiles("other.example.net_25565").get(0).id());
    }

    @Test
    void unboundProfileDoesNotBlockRecognitionOfNewSeeds() {
        final ClientWorldProfileIo io = new ClientWorldProfileIo(
            tempDir.resolve("client_worlds.json"), LogManager.getLogger("ClientWorldProfileIoTest")
        );
        final ClientWorldProfileRegistry registry = new ClientWorldProfileRegistry();
        final ClientWorldProfileResolver resolver = new ClientWorldProfileResolver(
            registry, UUID::randomUUID
        );
        final ClientWorldObservation observation = new ClientWorldObservation(
            OptionalLong.of(42L), Map.of("brand", "hashed-brand")
        );
        final ClientWorldProfile profile = resolver.resolve("example.net_25565", observation).profile();
        resolver.clearBindings("example.net_25565", profile.id());
        io.save(registry);

        final ClientWorldProfileResolver restored = new ClientWorldProfileResolver(
            io.load(), UUID::randomUUID
        );

        final ClientWorldResolution resolution =
            restored.resolve("example.net_25565", observation);
        assertTrue(resolution.state() == ClientWorldResolution.State.RESOLVED);
        assertTrue(!resolution.profile().id().equals(profile.id()));
    }
}
