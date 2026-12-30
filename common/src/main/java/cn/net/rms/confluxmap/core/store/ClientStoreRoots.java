package cn.net.rms.confluxmap.core.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Single description of where every client-side store lives under the game directory.
 *
 * <p>Two distinct policies read these roots, and they deliberately cover different sets:
 * <ul>
 *   <li>{@link #adoptableStores()} lists every store whose contents are keyed by the world
 *       namespace, so a companion server that starts advertising an instance id carries all of
 *       them over to the new key in one move;</li>
 *   <li>{@link #hasExistingServerData(String)} answers whether a storage id already owns user
 *       data on disk, which decides whether an address alias may adopt that namespace. Only the
 *       three stores a player actually writes (region cache, waypoints, annotations) count as
 *       evidence; derived or auxiliary stores never block an alias merge.</li>
 * </ul>
 */
public record ClientStoreRoots(
    Path confluxRoot,
    Path cacheRoot,
    Path snapshotsRoot,
    Path predictionCacheRoot,
    Path waypointRoot,
    Path waypointLibraryRoot,
    Path travelRoot,
    Path portalRoot,
    Path annotationRoot
) {
    public ClientStoreRoots {
        Objects.requireNonNull(confluxRoot, "confluxRoot");
        Objects.requireNonNull(cacheRoot, "cacheRoot");
        Objects.requireNonNull(snapshotsRoot, "snapshotsRoot");
        Objects.requireNonNull(predictionCacheRoot, "predictionCacheRoot");
        Objects.requireNonNull(waypointRoot, "waypointRoot");
        Objects.requireNonNull(waypointLibraryRoot, "waypointLibraryRoot");
        Objects.requireNonNull(travelRoot, "travelRoot");
        Objects.requireNonNull(portalRoot, "portalRoot");
        Objects.requireNonNull(annotationRoot, "annotationRoot");
    }

    /** Resolves the standard directory layout below the conflux root and its cache root. */
    public static ClientStoreRoots under(final Path confluxRoot, final Path cacheRoot) {
        Objects.requireNonNull(confluxRoot, "confluxRoot");
        Objects.requireNonNull(cacheRoot, "cacheRoot");
        return new ClientStoreRoots(
            confluxRoot,
            cacheRoot,
            confluxRoot.resolve("snapshots"),
            cacheRoot.resolve("prediction"),
            confluxRoot.resolve("waypoints"),
            confluxRoot.resolve("waypoint-library"),
            confluxRoot.resolve("travel"),
            confluxRoot.resolve("portals"),
            confluxRoot.resolve("annotations")
        );
    }

    /**
     * Every store whose data is laid out as {@code <root>/<serverId>/<worldId><suffix>} and must
     * follow the session namespace when it rotates from the world UUID to an instance id.
     */
    public List<NamespaceAdoption.Store> adoptableStores() {
        return List.of(
            new NamespaceAdoption.Store(cacheRoot, ""),
            new NamespaceAdoption.Store(cacheRoot.resolve("structures"), ""),
            new NamespaceAdoption.Store(snapshotsRoot, ""),
            new NamespaceAdoption.Store(predictionCacheRoot, ""),
            new NamespaceAdoption.Store(waypointRoot, ".json"),
            new NamespaceAdoption.Store(waypointLibraryRoot, ".json"),
            new NamespaceAdoption.Store(travelRoot, ".json"),
            new NamespaceAdoption.Store(portalRoot, ".json"),
            new NamespaceAdoption.Store(annotationRoot, ".json")
        );
    }

    /**
     * Whether {@code storageId} already holds user-written data in any of the namespace folders
     * that count for alias resolution. Matches the historical probe of the cache, waypoint and
     * annotation directories exactly.
     */
    public boolean hasExistingServerData(final String storageId) {
        return Files.isDirectory(cacheRoot.resolve(storageId))
            || Files.isDirectory(waypointRoot.resolve(storageId))
            || Files.isDirectory(annotationRoot.resolve(storageId));
    }
}
