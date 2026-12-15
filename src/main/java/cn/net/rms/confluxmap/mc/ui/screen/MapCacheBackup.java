package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.cache.RegionDiskCache;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.waypoint.WaypointIo;
import cn.net.rms.confluxmap.core.waypoint.WaypointStore;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** One world's portable cache. Counting and writing share the same entry list and selection rules. */
final class MapCacheBackup {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final List<String> LAYERS = Arrays.stream(MapLayer.Type.values())
        .filter(MapLayer.Type::persistent).map(type -> new MapLayer(type, 0).cacheId()).toList();
    private final Path root;
    private final Clock clock;

    MapCacheBackup(Path root) { this(root, Clock.systemDefaultZone()); }

    MapCacheBackup(Path root, Clock clock) {
        this.root = root;
        this.clock = clock;
    }

    enum Kind { FLAT, FLAT_CAVE, RENDER, CAVE, EXPLORATION, PROGRESS, WAYPOINTS, SETTINGS }

    record Selection(Set<String> dimensions, boolean flat, boolean render, boolean exploration,
                     boolean surface, boolean caves, boolean waypoints, boolean settings) {
        Selection { dimensions = Set.copyOf(dimensions); }

        boolean needsCaveSnapshot(String current) {
            return includes(Kind.CAVE) && dimensions.contains(current);
        }

        boolean needsFlatCaveSnapshot(String current) {
            return includes(Kind.FLAT_CAVE) && dimensions.contains(current);
        }

        boolean includes(Kind kind) {
            return switch (kind) {
                case FLAT -> flat && surface;
                case FLAT_CAVE -> flat && caves;
                case RENDER -> render && surface;
                case CAVE -> render && caves;
                case EXPLORATION -> exploration && (surface || caves);
                // SavedChunkImport must never skip terrain whose pictures were left out.
                case PROGRESS -> exploration && render && surface;
                case WAYPOINTS -> waypoints;
                case SETTINGS -> settings;
            };
        }
    }

    private record Item(String dimension, Kind kind, String name, Path path, byte[] content, long size) {
        boolean selected(Selection choice) {
            return choice.includes(kind) && (kind == Kind.SETTINGS || choice.dimensions.contains(dimension));
        }
    }

    static final class Catalog {
        final List<String> dimensions;
        private final List<Item> items;
        private final Map<String, EnumMap<Kind, Long>> sizes = new HashMap<>();
        private final long total;
        private final boolean hasRelief;

        private Catalog(Collection<String> dimensions, List<Item> items) {
            this.dimensions = List.copyOf(dimensions);
            this.items = items;
            long bytes = 0;
            boolean relief = false;
            for (Item item : items) {
                sizes.computeIfAbsent(item.dimension, key -> new EnumMap<>(Kind.class))
                    .merge(item.kind, item.size, Long::sum);
                bytes += item.size;
                relief |= item.kind == Kind.RENDER || item.kind == Kind.CAVE
                    || item.kind == Kind.EXPLORATION || item.kind == Kind.PROGRESS;
            }
            total = bytes;
            hasRelief = relief;
        }

        long total() { return total; }

        /** Saved 2.5D data can be backed up even by clients without a live renderer. */
        boolean hasRelief() { return hasRelief; }

        /** Transient layers never enter the disk cache. Encode on demand and count the exact ZIP inputs. */
        Catalog withFlatCaves(MapWorld world, Selection choice, BooleanSupplier cancelled,
                              BiConsumer<Integer, Integer> progress) throws IOException {
            String current = world.session().dimension().fileName();
            if (!choice.needsFlatCaveSnapshot(current)) return this;
            if (!dimensions.contains(current) || !valid(current)) throw new IOException("Invalid cave dimension");
            record Slice(MapLayer layer, RegionColumns region) {}
            var slices = new ArrayList<Slice>();
            for (var layer : world.loadedCaveLayers()) {
                for (var region : world.store(layer).allRegions()) {
                    if (cancelled.getAsBoolean()) throw new CancellationException();
                    slices.add(new Slice(layer, region));
                }
            }
            var merged = new ArrayList<Item>(items.size() + slices.size());
            for (var item : items)
                if (item.kind != Kind.FLAT_CAVE || !item.dimension.equals(current)) merged.add(item);
            int done = 0;
            for (var slice : slices) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                var region = slice.region();
                String path = current + "/" + slice.layer().cacheId()
                    + "/r." + region.regionX + "." + region.regionZ + ".cfr";
                byte[] data = RegionDiskCache.encodeSnapshot(region, slice.layer().type());
                merged.add(new Item(current, Kind.FLAT_CAVE, path, null, data, data.length));
                progress.accept(++done, slices.size());
            }
            return new Catalog(dimensions, merged);
        }

        /** A restored backup may already contain the same tile. Keep only its fresh snapshot. */
        Catalog withCaves(String current, Map<String, byte[]> caves) throws IOException {
            if (caves.isEmpty()) return this;
            if (!dimensions.contains(current) || !valid(current)) throw new IOException("Invalid cave dimension");
            String prefix = current + "/relief/";
            var merged = new ArrayList<Item>(items.size() + caves.size());
            for (var item : items) {
                if (item.kind != Kind.CAVE || !item.name.startsWith(prefix)
                        || !caves.containsKey(item.name.substring(prefix.length()))) merged.add(item);
            }
            for (var entry : caves.entrySet()) {
                String path = entry.getKey();
                if (!path.matches("cave-(north|south|east|west)/-?[0-9]+/-?[0-9]+_-?[0-9]+[.]omt"))
                    throw new IOException("Invalid cave snapshot");
                var data = entry.getValue();
                merged.add(new Item(current, Kind.CAVE, prefix + path, null, data, data.length));
            }
            return new Catalog(dimensions, merged);
        }

        long size(String dimension, Kind kind) {
            var group = sizes.get(dimension);
            return group == null ? 0 : group.getOrDefault(kind, 0L);
        }

        long available(Selection choice, Kind kind) {
            if (kind == Kind.SETTINGS) return size("", kind);
            return choice.dimensions.stream().mapToLong(d -> size(d, kind)).sum();
        }

        long dimensionSize(Selection choice, String dimension) {
            long result = 0;
            for (Kind k : Kind.values()) if (choice.includes(k)) result += size(dimension, k);
            return result;
        }

        long selected(Selection choice) {
            return choice.dimensions.stream().mapToLong(d -> dimensionSize(choice, d)).sum()
                + (choice.settings ? size("", Kind.SETTINGS) : 0);
        }
    }

    Catalog scan(String current, WaypointStore.State points, ConfluxConfig config,
                 BooleanSupplier cancelled) throws IOException {
        var names = new TreeSet<String>();
        names.add(current);
        var items = new ArrayList<Item>();
        if (Files.isDirectory(root, NOFOLLOW_LINKS)) {
            try (var dirs = Files.list(root)) {
                var it = dirs.iterator();
                while (it.hasNext()) {
                    if (cancelled.getAsBoolean()) throw new CancellationException();
                    var dir = it.next();
                    String name = dir.getFileName().toString();
                    if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !valid(name)) continue;
                    int before = items.size();
                    for (String layer : LAYERS) collect(dir.resolve(layer), name, false, items, cancelled);
                    collect(dir.resolve("relief"), name, true, items, cancelled);
                    if (items.size() > before) names.add(name);
                }
            }
        }
        if (points != null && points.persistenceWritable()) {
            var groups = points.waypoints().stream().collect(Collectors.groupingBy(w -> w.dimensionId.fileName()));
            for (var group : groups.entrySet()) {
                String dimension = group.getKey();
                if (!valid(dimension)) throw new IOException("Invalid waypoint dimension");
                names.add(dimension);
                var used = group.getValue().stream().map(w -> w.group).collect(Collectors.toSet());
                var sets = points.sets().stream().filter(set -> used.contains(set.name())).toList();
                var state = new WaypointStore.State(sets, group.getValue());
                var data = WaypointIo.toJson(state).getBytes(StandardCharsets.UTF_8);
                items.add(new Item(dimension, Kind.WAYPOINTS, "waypoints/" + dimension + ".json", null, data, data.length));
            }
        }
        // Personal world records live in the same config as portable UI preferences.
        var prefs = JSON.toJsonTree(config).getAsJsonObject();
        for (String key : List.of("predictionManualSeeds", "crossWorldSeedObservations",
            "sharedWaypointCrossDimensionVisibleIds", "sharedWaypointCrossDimensionYById",
            "hiddenSharedWaypointIds", "collapsedSharedWaypointGroupIds")) prefs.remove(key);
        byte[] data = JSON.toJson(prefs).getBytes(StandardCharsets.UTF_8);
        items.add(new Item("", Kind.SETTINGS, "config/confluxmap/config.json", null, data, data.length));
        return new Catalog(names, items);
    }

    private static boolean valid(String name) {
        return name.matches("[a-z0-9._-]+") && !name.equals(".") && !name.equals("..");
    }

    private record Manifest(int version, Set<String> dimensions, boolean flat, boolean relief,
                            boolean render, boolean exploration, boolean surface, boolean caves,
                            boolean waypoints, boolean settings, int files) {}
    record Result(Path path, long bytes) {}

    Result write(Path output, Catalog catalog, Selection choice, BooleanSupplier cancelled,
                 BiConsumer<Integer, Integer> progress) throws IOException {
        var files = catalog.items.stream().filter(item -> item.selected(choice)).toList();
        if (files.isEmpty()) return null;
        Files.createDirectories(output);
        var temp = Files.createTempFile(output, "map-cache-", ".part");
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(temp))) {
                var manifest = new Manifest(2, choice.dimensions, choice.flat, choice.render || choice.exploration,
                    choice.render, choice.exploration, choice.surface, choice.caves, choice.waypoints, choice.settings, files.size());
                zip.putNextEntry(new ZipEntry("manifest.json"));
                zip.write(JSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.setLevel(java.util.zip.Deflater.BEST_SPEED);
                int done = 0;
                for (var file : files) {
                    if (cancelled.getAsBoolean()) throw new CancellationException();
                    zip.putNextEntry(new ZipEntry(file.name));
                    if (file.content != null) zip.write(file.content);
                    else try (var input = Files.newInputStream(file.path, NOFOLLOW_LINKS)) {
                        input.transferTo(zip);
                    }
                    zip.closeEntry();
                    progress.accept(++done, files.size());
                }
            }
            if (cancelled.getAsBoolean()) throw new CancellationException();
            String stamp = LocalDateTime.now(clock).format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            long bytes = Files.size(temp);
            return new Result(publish(temp, "map-cache-" + stamp), bytes);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    // Serialize only the final rename. A timestamp can be shared by multiple completed exports.
    private static synchronized Path publish(Path temp, String name) throws IOException {
        Path target = temp.resolveSibling(name + ".zip");
        for (long suffix = 1; ; suffix++) {
            try {
                return Files.move(temp, target);
            } catch (FileAlreadyExistsException collision) {
                target = temp.resolveSibling(name + "-" + suffix + ".zip");
            }
        }
    }

    private void collect(Path directory, String dimension, boolean relief, List<Item> files,
                         BooleanSupplier cancelled) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(directory, relief ? Integer.MAX_VALUE : 1)) {
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                Path file = iterator.next();
                String name = file.getFileName().toString();
                Kind kind;
                if (!relief && name.matches("r\\.-?\\d+\\.-?\\d+\\.cfr")) kind = Kind.FLAT;
                else if (relief && name.endsWith(".omt")) {
                    String view = directory.relativize(file).getName(0).toString();
                    kind = view.equals("cave") || view.startsWith("cave-") || view.startsWith("on-roof-")
                        || file.getParent().getFileName().toString().matches("-?[0-9]+") ? Kind.CAVE : Kind.RENDER;
                }
                else if (relief && name.equals("seen.bin")) kind = Kind.EXPLORATION;
                else if (relief && name.equals("saved-chunks.bin")) kind = Kind.PROGRESS;
                else continue;
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) continue;
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (relative.contains("/../") || relative.contains(":")) throw new IOException("Invalid cache path");
                files.add(new Item(dimension, kind, relative, file, null, Files.size(file)));
            }
        }
    }
}
