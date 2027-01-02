package cn.net.rms.confluxmap.core.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldDataCleanerTest {
    @TempDir
    Path tempDir;

    private Path confluxRoot;
    private Path cacheRoot;
    private ClientStoreRoots roots;

    @BeforeEach
    void setUp() {
        confluxRoot = tempDir.resolve("confluxmap");
        cacheRoot = confluxRoot.resolve("cache");
        roots = ClientStoreRoots.under(confluxRoot, cacheRoot);
    }

    private void populateWorld(final WorldIdentity world) throws IOException {
        for (final NamespaceAdoption.Store store : roots.adoptableStores()) {
            final Path serverDir = store.root().resolve(world.serverId());
            final Path target = serverDir.resolve(world.worldId() + store.suffix());
            if (store.suffix().isEmpty()) {
                Files.createDirectories(target.resolve("minecraft_overworld").resolve("surface"));
                Files.writeString(
                    target.resolve("minecraft_overworld").resolve("surface").resolve("r.0.0.cfr"),
                    "data"
                );
            } else {
                Files.createDirectories(serverDir);
                Files.writeString(target, "{}");
            }
        }
    }

    @Test
    void deleteWorldRemovesEveryStoreForOnlyTheSelectedWorld() throws IOException {
        final WorldIdentity removed = WorldIdentity.multiplayer("proxy.example.net:25565", "client-a");
        final WorldIdentity kept = WorldIdentity.multiplayer("proxy.example.net:25565", "client-b");
        populateWorld(removed);
        populateWorld(kept);

        assertTrue(WorldDataCleaner.deleteWorld(roots, removed));

        for (final NamespaceAdoption.Store store : roots.adoptableStores()) {
            final Path serverDir = store.root().resolve(removed.serverId());
            assertFalse(Files.exists(serverDir.resolve(removed.worldId() + store.suffix())));
            assertTrue(Files.exists(serverDir.resolve(kept.worldId() + store.suffix())));
        }
        assertTrue(
            Files.exists(cacheRoot.resolve("structures").resolve(kept.serverId()).resolve(kept.worldId()))
        );
    }

    @Test
    void clearDimensionRemovesOnlyThatDimensionsMapPredictionAndStructureData() throws IOException {
        final WorldIdentity world = WorldIdentity.multiplayer("proxy.example.net:25565", "client-a");
        final Path worldCache = cacheRoot.resolve(world.serverId()).resolve(world.worldId());
        Files.createDirectories(worldCache.resolve("minecraft_overworld").resolve("surface"));
        Files.writeString(
            worldCache.resolve("minecraft_overworld").resolve("surface").resolve("r.0.0.cfr"),
            "keep"
        );
        Files.createDirectories(worldCache.resolve("minecraft_the_nether").resolve("nether_roof"));
        Files.writeString(
            worldCache.resolve("minecraft_the_nether").resolve("nether_roof").resolve("r.0.0.cfr"),
            "drop"
        );
        final Path customCache = worldCache.resolve("custom_resource");
        Files.createDirectories(customCache.resolve("surface"));
        Files.writeString(customCache.resolve("surface").resolve("r.0.0.cfr"), "keep");

        final Path prediction = roots.predictionCacheRoot()
            .resolve(world.serverId()).resolve(world.worldId());
        Files.createDirectories(prediction.resolve("minecraft_the_nether").resolve("pred"));
        Files.createDirectories(prediction.resolve("minecraft_overworld").resolve("pred"));
        Files.writeString(prediction.resolve("minecraft_the_nether").resolve("pred").resolve("t.0.0.0.cfp"), "drop");
        Files.writeString(prediction.resolve("minecraft_overworld").resolve("pred").resolve("t.0.0.0.cfp"), "keep");

        final Path structures = cacheRoot.resolve("structures")
            .resolve(world.serverId()).resolve(world.worldId());
        Files.createDirectories(structures);
        Files.writeString(structures.resolve("structures_v4_mc21_minecraft_the_nether.json"), "drop");
        Files.writeString(structures.resolve("structures_v4_mc21_minecraft_overworld.json"), "keep");

        assertTrue(WorldDataCleaner.clearDimension(roots, world, DimensionId.NETHER));

        assertTrue(Files.exists(worldCache.resolve("minecraft_overworld").resolve("surface")));
        assertTrue(Files.exists(customCache.resolve("surface")));
        assertFalse(Files.exists(worldCache.resolve("minecraft_the_nether")));
        assertTrue(Files.exists(prediction.resolve("minecraft_overworld").resolve("pred")));
        assertFalse(Files.exists(prediction.resolve("minecraft_the_nether")));
        assertTrue(Files.exists(structures.resolve("structures_v4_mc21_minecraft_overworld.json")));
        assertFalse(Files.exists(structures.resolve("structures_v4_mc21_minecraft_the_nether.json")));
    }

    @Test
    void clearDimensionHandlesCustomDimensionIds() throws IOException {
        final WorldIdentity world = WorldIdentity.multiplayer("proxy.example.net:25565", "client-a");
        final DimensionId custom = DimensionId.of("mod", "resource");
        final Path worldCache = cacheRoot.resolve(world.serverId()).resolve(world.worldId());
        Files.createDirectories(worldCache.resolve(custom.fileName()).resolve("surface"));
        Files.createDirectories(roots.predictionCacheRoot()
            .resolve(world.serverId()).resolve(world.worldId()).resolve("mod_resource").resolve("pred"));
        Files.createDirectories(worldCache.resolve("minecraft_overworld").resolve("surface"));

        assertTrue(WorldDataCleaner.clearDimension(roots, world, custom));

        assertFalse(Files.exists(worldCache.resolve("mod_resource")));
        assertFalse(Files.exists(roots.predictionCacheRoot()
            .resolve(world.serverId()).resolve(world.worldId()).resolve("mod_resource")));
        assertTrue(Files.exists(worldCache.resolve("minecraft_overworld").resolve("surface")));
    }
}
