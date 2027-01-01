package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Removes world-scoped client data across every store listed by {@link ClientStoreRoots} and clears
 * the cached terrain for one dimension of a sub-world. All mutations are best-effort and restore
 * no implicit state; callers are responsible for ending an active session before clearing data
 * that a live cache may still hold.
 */
public final class WorldDataCleaner {
    private static final Logger LOGGER = LogManager.getLogger("ConfluxMap/WorldDataCleaner");

    private WorldDataCleaner() {
    }

    /**
     * Deletes the map cache, snapshots, prediction cache, structure index and JSON stores for one
     * sub-world across the standard store layout.
     *
     * @return true when every existing target was removed
     */
    public static boolean deleteWorld(final ClientStoreRoots roots, final WorldIdentity world) {
        Objects.requireNonNull(roots, "roots");
        Objects.requireNonNull(world, "world");
        boolean clean = true;
        for (final NamespaceAdoption.Store store : roots.adoptableStores()) {
            final Path serverDir = store.root().resolve(world.serverId());
            final Path target = serverDir.resolve(world.worldId() + store.suffix());
            clean &= deletePath(target);
            removeIfEmpty(serverDir);
        }
        final Path mediaServerDir = roots.confluxRoot().resolve("waypoint-media").resolve(world.serverId());
        clean &= deletePath(mediaServerDir.resolve(world.worldId()));
        removeIfEmpty(mediaServerDir);
        return clean;
    }

    /**
     * Clears the cached terrain, prediction corrections and structure index for one dimension of
     * a sub-world while keeping every other dimension intact.
     */
    public static boolean clearDimension(
        final ClientStoreRoots roots,
        final WorldIdentity world,
        final DimensionId dimension
    ) {
        Objects.requireNonNull(roots, "roots");
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(dimension, "dimension");
        boolean clean = true;

        final Path mapWorld = roots.cacheRoot().resolve(world.serverId()).resolve(world.worldId());
        clean &= deletePath(mapWorld.resolve(dimension.fileName()));

        final Path predictionWorld = roots.predictionCacheRoot()
            .resolve(world.serverId()).resolve(world.worldId());
        final String correctionDirectory = correctionDimensionDirectory(dimension);
        clean &= deletePath(predictionWorld.resolve(correctionDirectory));
        if (!correctionDirectory.equals(dimension.fileName())) {
            clean &= deletePath(predictionWorld.resolve(dimension.fileName()));
        }

        final Path structuresWorld = roots.cacheRoot().resolve("structures")
            .resolve(world.serverId()).resolve(world.worldId());
        clean &= deleteFilesWithSuffix(
            structuresWorld,
            "_" + structureDimensionComponent(dimension.fileName()) + ".json"
        );

        removeIfEmpty(mapWorld);
        removeIfEmpty(predictionWorld);
        removeIfEmpty(structuresWorld);
        return clean;
    }

    private static String correctionDimensionDirectory(final DimensionId dimension) {
        final String raw = dimension.namespace() + ":" + dimension.path();
        final String cleaned = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.startsWith(".") ? "_" + cleaned.replaceFirst("^\\.+", "") : cleaned;
    }

    private static String structureDimensionComponent(final String fileName) {
        final String cleaned = fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.startsWith(".") ? "_" + cleaned.replaceFirst("^\\.+", "") : cleaned;
    }

    private static boolean deleteFilesWithSuffix(final Path directory, final String suffix) {
        if (!Files.isDirectory(directory)) {
            return true;
        }
        boolean clean = true;
        try (Stream<Path> children = Files.list(directory)) {
            for (final Path child : children.toList()) {
                if (Files.isRegularFile(child)
                    && child.getFileName().toString().endsWith(suffix)) {
                    clean &= deletePath(child);
                }
            }
        } catch (final IOException | SecurityException e) {
            LOGGER.warn("Could not inspect {} while clearing a dimension cache", directory, e);
            return false;
        }
        return clean;
    }

    /**
     * Moves or copies every timeline snapshot directory under
     * {@code <snapshotsRoot>/<source.serverId()>/<source.worldId()>} into the target world's
     * snapshot folder, disambiguating timestamp collisions so no snapshot is ever overwritten.
     */
    public static int mergeSnapshots(
        final Path snapshotsRoot,
        final WorldIdentity source,
        final WorldIdentity target
    ) throws IOException {
        Objects.requireNonNull(snapshotsRoot, "snapshotsRoot");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
        final Path sourceWorld = snapshotsRoot.resolve(source.serverId()).resolve(source.worldId());
        if (!Files.isDirectory(sourceWorld)) {
            return 0;
        }
        final Path targetWorld = snapshotsRoot.resolve(target.serverId()).resolve(target.worldId());
        final List<Path> entries;
        try (Stream<Path> stream = Files.list(sourceWorld)) {
            entries = stream.toList();
        }
        if (entries.isEmpty()) {
            return 0;
        }
        Files.createDirectories(targetWorld);
        int migrated = 0;
        for (final Path entry : entries) {
            final String baseName = entry.getFileName().toString();
            Path destination = targetWorld.resolve(baseName);
            int suffix = 1;
            while (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                destination = targetWorld.resolve(baseName + "-" + suffix++);
            }
            moveOrCopyRecursively(entry, destination);
            migrated++;
        }
        removeIfEmpty(sourceWorld);
        removeIfEmpty(sourceWorld.getParent());
        return migrated;
    }

    private static void moveOrCopyRecursively(final Path source, final Path destination)
        throws IOException {
        try {
            Files.move(source, destination);
            return;
        } catch (final IOException ignored) {
            // Cross-device or locked move fallback: copy cleanly then delete source.
        }
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> walk = Files.walk(source)) {
                for (final Path path : walk.toList()) {
                    final Path rel = source.relativize(path);
                    final Path dest = destination.resolve(rel);
                    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                        Files.createDirectories(dest);
                    } else {
                        if (dest.getParent() != null) {
                            Files.createDirectories(dest.getParent());
                        }
                        Files.copy(path, dest, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                }
            }
            if (!deletePath(source)) {
                throw new IOException("could not remove copied snapshot directory " + source);
            }
        } else {
            Files.copy(source, destination, StandardCopyOption.COPY_ATTRIBUTES);
            Files.deleteIfExists(source);
        }
    }

    private static boolean deletePath(final Path target) {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        try {
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                final List<Path> paths;
                try (Stream<Path> walk = Files.walk(target)) {
                    paths = walk.sorted(Comparator.reverseOrder()).toList();
                }
                for (final Path path : paths) {
                    Files.deleteIfExists(path);
                }
            } else {
                Files.deleteIfExists(target);
            }
            return true;
        } catch (final IOException | SecurityException e) {
            LOGGER.warn("Could not delete {}", target, e);
            return false;
        }
    }

    private static void removeIfEmpty(final Path directory) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> children = Files.list(directory)) {
            if (children.findAny().isEmpty()) {
                Files.deleteIfExists(directory);
            }
        } catch (final IOException | SecurityException ignored) {
            // Best-effort parent cleanup only.
        }
    }
}
