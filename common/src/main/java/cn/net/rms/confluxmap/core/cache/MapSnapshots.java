package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.stream.Stream;

/** Complete, independently removable copies of persistent terrain. Called on the cache IO queue. */
final class MapSnapshots {
    private final Path source;
    private final Path directory;

    MapSnapshots(final Path cache, final WorldIdentity world) {
        final Path relative = Path.of(component(world.serverId()), component(world.worldId()));
        source = cache.resolve(relative);
        directory = cache.resolveSibling("snapshots").resolve(relative);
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
        try (Stream<Path> paths = Files.list(directory)) {
            return paths.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                .map(path -> path.getFileName().toString())
                .filter(name -> name.matches("[1-9][0-9]{0,17}"))
                .map(Long::valueOf).sorted().toList();
        }
    }

    void save(final long timestamp) throws IOException {
        Files.createDirectories(directory);
        final Path staging = Files.createTempDirectory(directory, ".saving-");
        try {
            Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                    final Path relative = source.relativize(file);
                    if (attrs.isRegularFile() && relative.getNameCount() == 3
                        && file.getFileName().toString().endsWith(".cfr")) {
                        final Path target = staging.resolve(relative);
                        Files.createDirectories(target.getParent());
                        Files.copy(file, target);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            Files.move(staging, at(timestamp));
        } finally {
            if (Files.exists(staging)) removeTree(staging);
        }
    }

    void delete(final long timestamp) throws IOException {
        final Path target = at(timestamp);
        // A failed cleanup must never expose a partially deleted map for playback.
        final Path retired = Files.move(target, directory.resolve(".deleting-" + timestamp));
        removeTree(retired);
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
