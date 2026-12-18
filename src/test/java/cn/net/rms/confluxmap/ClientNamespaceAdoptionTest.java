package cn.net.rms.confluxmap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.annotation.Annotation;
import cn.net.rms.confluxmap.core.annotation.AnnotationIo;
import cn.net.rms.confluxmap.core.annotation.AnnotationPersistence;
import cn.net.rms.confluxmap.core.annotation.AnnotationPoint;
import cn.net.rms.confluxmap.core.annotation.AnnotationService;
import cn.net.rms.confluxmap.core.annotation.AnnotationStore;
import cn.net.rms.confluxmap.core.annotation.AnnotationStyle;
import cn.net.rms.confluxmap.core.annotation.LineAnnotationGeometry;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.NamespaceAdoption;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientNamespaceAdoptionTest {
    private static final Logger LOGGER = LogManager.getLogger("ClientNamespaceAdoptionTest");

    @TempDir
    Path tempDir;

    @Test
    void adoptableStoresIncludesPrivateAnnotationsAndAnnotationServiceLoadsAdoptedFile() throws Exception {
        final Path confluxRoot = tempDir.resolve("confluxmap");
        final Path cacheRoot = confluxRoot.resolve("cache");
        final Path annotationRoot = confluxRoot.resolve("annotations");
        final String address = "play.example.net:25565";
        final String worldUuid = "11111111-2222-3333-4444-555555555555";
        final String instanceId = "aaaaaaaa-0000-0000-0000-000000000000";
        final WorldIdentity oldWorld = WorldIdentity.companionMultiplayer(address, worldUuid);
        final WorldIdentity newWorld = WorldIdentity.companionMultiplayer(address, instanceId, worldUuid);

        final Annotation sample = new Annotation(
            UUID.randomUUID(),
            DimensionId.OVERWORLD,
            new LineAnnotationGeometry(new AnnotationPoint(10, 20), new AnnotationPoint(30, 40)),
            new AnnotationStyle(0xFF33AA55),
            "base",
            AnnotationPersistence.PERSISTENT,
            1_000L
        );
        final Path legacyFile = annotationRoot.resolve(oldWorld.serverId()).resolve(worldUuid + ".json");
        AnnotationIo.save(legacyFile, new AnnotationStore.State(List.of(sample)), LOGGER);
        assertTrue(Files.isRegularFile(legacyFile));

        final boolean moved = NamespaceAdoption.adopt(
            ConfluxMapClient.adoptableStores(confluxRoot, cacheRoot),
            newWorld,
            worldUuid,
            LOGGER
        );

        final Path adoptedFile = annotationRoot.resolve(newWorld.serverId()).resolve(instanceId + ".json");
        assertTrue(moved, "namespace adoption must move private annotations from world UUID to instance ID");
        assertTrue(Files.isRegularFile(adoptedFile), "adopted annotations file must exist under instance ID");
        assertFalse(Files.exists(legacyFile), "legacy annotations file must be moved away");

        final MapExecutors executors = new MapExecutors();
        try {
            final AnnotationService service = new AnnotationService(annotationRoot, executors, LOGGER);
            service.onSessionChanged(new SessionGuard.Session(1L, newWorld, DimensionId.OVERWORLD));
            assertEquals(1, service.list().size());
            assertEquals(sample.id(), service.list().get(0).id());
        } finally {
            executors.shutdown(1_000L);
        }
    }
}
