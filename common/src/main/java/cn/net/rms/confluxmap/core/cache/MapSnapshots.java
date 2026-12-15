package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.util.AtomicFiles;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.stream.Stream;
import org.apache.logging.log4j.Logger;

/** Complete, independently removable copies of persistent terrain. Called on the snapshot queue. */
final class MapSnapshots {
    private final Path source;
    private final Path directory;
    private final Logger logger;

    MapSnapshots(final Path cache, final WorldIdentity world) {
        this(cache, world, null);
    }

    MapSnapshots(final Path cache, final WorldIdentity world, final Logger logger) {
        final Path relative = Path.of(component(world.serverId()), component(world.worldId()));
        source = cache.resolve(relative);
        final Path snapshotsRoot = cache.resolveSibling("snapshots");
        directory = logger != null
            ? WorldStorageMigration.directory(snapshotsRoot, world, logger)
            : snapshotsRoot.resolve(relative);
        this.logger = logger;
    }

    private static String component(final String name) {
        if (name.isBlank() || name.equals(".") || name.equals("..")
            || name.contains("/") || name.contains("\\") || name.contains(":")) {
            throw new IllegalArgumentException("Invalid world directory");
        }
        return name;
    }

    Path at(final long timestamp) {
        return directory.resolve(Long.toString(timestamp));
    }

    List<Long> list() throws IOException {
        if (Files.notExists(directory)) return List.of();
        cleanupOrphans();
        return timestampDirectories();
    }

    private List<Long> timestampDirectories() throws IOException {
        try (Stream<Path> paths = Files.list(directory)) {
            return paths.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                .map(path -> parseTimestamp(path.getFileName().toString()))
                .filter(java.util.Objects::nonNull)
                .sorted().toList();
        }
    }

    long save(final long requestedTimestamp) throws IOException {
        Files.createDirectories(directory);
        cleanupOrphans();
        final Path staging = Files.createTempDirectory(directory, ".saving-");
        Throwable primary = null;
        try {
            if (Files.exists(source)) {
                copyRegionTree(source, staging);
            }
            final long timestamp = nextSnapshotTimestamp(requestedTimestamp);
            AtomicFiles.moveAtomicOrPlain(staging, at(timestamp));
            return timestamp;
        } catch (final Throwable failure) {
            primary = failure;
            throw failure;
        } finally {
            if (Files.exists(staging)) {
                try {
                    removeTree(staging);
                } catch (final IOException cleanupError) {
                    if (primary != null) {
                        primary.addSuppressed(cleanupError);
                    }
                }
            }
        }
    }


    private void copyRegionTree(final Path source, final Path staging) throws IOException {
        copyDirectory(source, source, staging);
    }

    private void copyDirectory(
        final Path root, final Path directory, final Path staging
    ) throws IOException {
        try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (final Path entry : entries) {
                final String name = entry.getFileName().toString();
                // RegionFileWriter publishes through unique sibling temp files. The directory
                // stream can observe one just before it is atomically moved away; skip those
                // known transient names without hiding missing real region files.
                if (isTransientRegionName(name)) {
                    continue;
                }
                final Path relative = root.relativize(entry);
                if (name.endsWith(".cfr") && relative.getNameCount() == 3) {
                    final Path target = staging.resolve(relative);
                    Files.createDirectories(target.getParent());
                    synchronized (RegionFileWriter.lockFor(entry)) {
                        if (Files.notExists(entry, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        final BasicFileAttributes attrs = Files.readAttributes(
                            entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
                        );
                        if (attrs.isRegularFile()) {
                            Files.copy(entry, target);
                        }
                    }
                    continue;
                }
                final BasicFileAttributes attrs = Files.readAttributes(
                    entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS
                );
                if (attrs.isDirectory()) {
                    copyDirectory(root, entry, staging);
                }
            }
        }
    }

    private static boolean isTransientRegionName(final String name) {
        return name.contains(".cfr.tmp") || name.endsWith(".tmp");
    }

    private long nextSnapshotTimestamp(final long requestedTimestamp) throws IOException {
        final List<Long> existing = timestampDirectories();
        long timestamp = Math.max(1L, requestedTimestamp);
        if (!existing.isEmpty()) {
            final long newest = existing.get(existing.size() - 1);
            if (newest >= timestamp) {
                if (newest == Long.MAX_VALUE) {
                    throw new IOException("snapshot timestamp space exhausted");
                }
                timestamp = newest + 1L;
            }
        }
        while (Files.exists(at(timestamp))) {
            if (timestamp == Long.MAX_VALUE) {
                throw new IOException("snapshot timestamp space exhausted");
            }
            timestamp++;
        }
        return timestamp;
    }

    /** A canonical positive long directory name; non-canonical or out-of-range names are ignored. */
    private static Long parseTimestamp(final String name) {
        if (name == null || name.isEmpty() || name.charAt(0) == '0') {
            return null;
        }
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) < '0' || name.charAt(i) > '9') {
                return null;
            }
        }
        try {
            return Long.parseLong(name);
        } catch (final NumberFormatException outOfRange) {
            return null;
        }
    }

    void delete(final long timestamp) throws IOException {
        final Path target = at(timestamp);
        if (Files.notExists(target)) {
            return;
        }
        // Move first so the snapshot stops being listed atomically; cleanup of the retired copy
        // is best-effort and must not turn a completed delete into a reported failure.
        final Path retired = Files.createTempDirectory(directory, ".deleting-");
        Files.delete(retired);
        AtomicFiles.moveAtomicOrPlain(target, retired);
        try {
            removeTree(retired);
        } catch (final IOException cleanupError) {
            if (logger != null) {
                logger.warn("Could not remove retired snapshot {} ({})", retired, cleanupError.toString());
            }
        }
    }

    private void cleanupOrphans() {
        if (Files.notExists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.list(directory)) {
            paths.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                .filter(path -> {
                    final String name = path.getFileName().toString();
                    return name.startsWith(".saving-") || name.startsWith(".deleting-");
                })
                .forEach(orphan -> {
                    try {
                        removeTree(orphan);
                    } catch (final IOException ignored) {
                        // Best-effort orphan cleanup; retry on next snapshot operation.
                    }
                });
        } catch (final IOException ignored) {
            // Best-effort listing; caller handles real IO failures.
        }
    }

    private static void removeTree(final Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(final Path dir, final IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
