package cn.net.rms.confluxmap.core.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientStoreRootsTest {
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

    @Test
    void resolvesEveryStoreDirectoryBelowTheStandardLayout() {
        assertEquals(confluxRoot, roots.confluxRoot());
        assertEquals(cacheRoot, roots.cacheRoot());
        assertEquals(confluxRoot.resolve("snapshots"), roots.snapshotsRoot());
        assertEquals(cacheRoot.resolve("prediction"), roots.predictionCacheRoot());
        assertEquals(confluxRoot.resolve("waypoints"), roots.waypointRoot());
        assertEquals(confluxRoot.resolve("waypoint-library"), roots.waypointLibraryRoot());
        assertEquals(confluxRoot.resolve("travel"), roots.travelRoot());
        assertEquals(confluxRoot.resolve("portals"), roots.portalRoot());
        assertEquals(confluxRoot.resolve("annotations"), roots.annotationRoot());
    }

    @Test
    void adoptableStoresCoversAllNamespaceBearingStores() {
        assertEquals(
            List.of(
                new NamespaceAdoption.Store(cacheRoot, ""),
                new NamespaceAdoption.Store(cacheRoot.resolve("structures"), ""),
                new NamespaceAdoption.Store(confluxRoot.resolve("snapshots"), ""),
                new NamespaceAdoption.Store(cacheRoot.resolve("prediction"), ""),
                new NamespaceAdoption.Store(confluxRoot.resolve("waypoints"), ".json"),
                new NamespaceAdoption.Store(confluxRoot.resolve("waypoint-library"), ".json"),
                new NamespaceAdoption.Store(confluxRoot.resolve("travel"), ".json"),
                new NamespaceAdoption.Store(confluxRoot.resolve("portals"), ".json"),
                new NamespaceAdoption.Store(confluxRoot.resolve("annotations"), ".json")
            ),
            roots.adoptableStores()
        );
    }

    @Test
    void hasExistingServerDataRequiresNoDirectoryOnDisk() {
        assertFalse(roots.hasExistingServerData("play.example.net"));
    }

    @Test
    void hasExistingServerDataSeesCacheWaypointAndAnnotationDirectories() throws IOException {
        Files.createDirectories(cacheRoot.resolve("cache-only"));
        assertTrue(roots.hasExistingServerData("cache-only"));

        Files.createDirectories(roots.waypointRoot().resolve("waypoint-only"));
        assertTrue(roots.hasExistingServerData("waypoint-only"));

        Files.createDirectories(roots.annotationRoot().resolve("annotation-only"));
        assertTrue(roots.hasExistingServerData("annotation-only"));
    }

    @Test
    void hasExistingServerDataIgnoresFilesAndAuxiliaryStores() throws IOException {
        Files.createDirectories(cacheRoot);
        Files.writeString(cacheRoot.resolve("plain-file"), "data");
        Files.createDirectories(roots.portalRoot().resolve("portal-only"));
        Files.createDirectories(roots.travelRoot().resolve("travel-only"));
        Files.createDirectories(roots.waypointLibraryRoot().resolve("library-only"));
        Files.createDirectories(roots.snapshotsRoot().resolve("snapshot-only"));
        Files.createDirectories(roots.predictionCacheRoot().resolve("prediction-only"));

        assertFalse(roots.hasExistingServerData("plain-file"));
        assertFalse(roots.hasExistingServerData("portal-only"));
        assertFalse(roots.hasExistingServerData("travel-only"));
        assertFalse(roots.hasExistingServerData("library-only"));
        assertFalse(roots.hasExistingServerData("snapshot-only"));
        assertFalse(roots.hasExistingServerData("prediction-only"));
    }
}
