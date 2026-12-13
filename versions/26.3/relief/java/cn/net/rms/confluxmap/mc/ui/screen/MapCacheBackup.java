package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.model.MapLayer;
import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** A portable snapshot of persisted map layers, relative to a single world's cache directory. */
final class MapCacheBackup {
    private final Path root;

    MapCacheBackup(Path root) {
        this.root = root;
    }

    List<String> dimensions(String current) throws IOException {
        var names = new TreeSet<String>();
        names.add(current);
        if (Files.isDirectory(root, NOFOLLOW_LINKS)) {
            try (var dirs = Files.list(root)) {
                dirs.filter(p -> Files.isDirectory(p, NOFOLLOW_LINKS))
                    .filter(p -> Files.isDirectory(p.resolve("relief"), NOFOLLOW_LINKS)
                        || flatLayers().stream().anyMatch(layer -> Files.isDirectory(p.resolve(layer), NOFOLLOW_LINKS)))
                    .forEach(p -> names.add(p.getFileName().toString()));
            }
        }
        return List.copyOf(names);
    }

    private static List<String> flatLayers() {
        return java.util.Arrays.stream(MapLayer.Type.values()).filter(MapLayer.Type::persistent)
            .map(type -> new MapLayer(type, 0).cacheId()).toList();
    }

    private record Manifest(int version, Set<String> dimensions, boolean flat, boolean relief, int files) {}

    Path write(Path output, Set<String> dimensions, boolean flat, boolean relief,
               BooleanSupplier cancelled, BiConsumer<Integer, Integer> progress) throws IOException {
        var files = new ArrayList<Path>();
        for (var name : dimensions) {
            if (!name.matches("[a-z0-9._-]+") || name.equals(".") || name.equals("..")) {
                throw new IOException("Invalid cache dimension " + name);
            }
            Path dimension = root.resolve(name);
            if (!Files.isDirectory(dimension, NOFOLLOW_LINKS)) continue;
            if (flat) for (String layer : flatLayers()) {
                collect(dimension.resolve(layer), false, files, cancelled);
            }
            if (relief) collect(dimension.resolve("relief"), true, files, cancelled);
        }
        if (files.isEmpty()) return null;
        Files.createDirectories(output);
        var temp = Files.createTempFile(output, "map-cache-", ".part");
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(temp))) {
                var manifest = new Manifest(1, dimensions, flat, relief, files.size());
                zip.putNextEntry(new ZipEntry("manifest.json"));
                zip.write(new Gson().toJson(manifest).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.setLevel(java.util.zip.Deflater.BEST_SPEED);
                int done = 0;
                for (Path file : files) {
                    if (cancelled.getAsBoolean()) throw new CancellationException();
                    zip.putNextEntry(new ZipEntry(root.relativize(file).toString().replace('\\', '/')));
                    try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                        input.transferTo(zip);
                    }
                    zip.closeEntry();
                    progress.accept(++done, files.size());
                }
            }
            if (cancelled.getAsBoolean()) throw new CancellationException();
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            return Files.move(temp, output.resolve("map-cache-" + stamp + ".zip"));
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void collect(Path directory, boolean relief, List<Path> files, BooleanSupplier cancelled) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(directory, relief ? Integer.MAX_VALUE : 1)) {
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                Path file = iterator.next();
                String name = file.getFileName().toString();
                if (relief ? name.endsWith(".omt") || name.equals("seen.bin") || name.equals("saved-chunks.bin")
                           : name.matches("r\\.-?\\d+\\.-?\\d+\\.cfr")) {
                    if (Files.isRegularFile(file, NOFOLLOW_LINKS)) files.add(file);
                }
            }
        }
    }
}
