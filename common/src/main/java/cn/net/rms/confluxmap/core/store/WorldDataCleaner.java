package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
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

    private static boolean deletePath(final Path target) {
        if (!Files.exists(target)) {
            return true;
        }
        try {
            if (Files.isDirectory(target) && !Files.isSymbolicLink(target)) {
                final var paths = Files.walk(target)
                    .sorted(Comparator.reverseOrder())
                    .toList();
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
