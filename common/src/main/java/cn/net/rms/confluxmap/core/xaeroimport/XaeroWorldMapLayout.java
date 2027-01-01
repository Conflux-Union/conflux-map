package cn.net.rms.confluxmap.core.xaeroimport;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * On-disk layout of the external world-map data roots: data roots, container
 * folders (one per world/server), dimension folders, multiworld layer folders
 * and region file listing. Grammar per {@code docs/reference-specs/
 * xaero-world-map-region-format.md} section 2.
 */
public final class XaeroWorldMapLayout {
    /** Data root of World Map releases before 1.39.0. */
    public static final String ROOT_LEGACY = "XaeroWorldMap";
    /** Data root since World Map 1.39.0. */
    public static final String ROOT_CURRENT = "xaero/world-map";

    private static final Pattern LEGACY_MULTIWORLD = Pattern.compile("^mw(-?\\d+),(-?\\d+),(-?\\d+)$");
    private static final String MULTIWORLD_PREFIX = "mw$";
    private static final String CUSTOM_MULTIWORLD_PREFIX = "cm$";

    /** One world/server dataset below a data root. */
    public record Container(String folderName, Path dir) {}

    /** One dimension's data below a container. */
    public record DimensionFolder(DimensionId dimension, Path dir) {}

    /**
     * One non-empty surface layer inside a dimension folder. {@code layerId} is the on-disk
     * folder name (or the dimension folder name for singleplayer data stored directly in it),
     * and {@code displayName} is the best-effort label from Xaero's dimension config, falling
     * back to {@code layerId}.
     */
    public record SurfaceLayer(
        String layerId,
        String displayName,
        Path dir,
        int regionCount,
        long lastModifiedMillis
    ) {}

    private XaeroWorldMapLayout() {
    }

    /** Existing data roots under the game directory, current root first. */
    public static List<Path> roots(final Path gameDir) {
        final List<Path> roots = new ArrayList<>(2);
        final Path current = gameDir.resolve(ROOT_CURRENT);
        final Path legacy = gameDir.resolve(ROOT_LEGACY);
        if (Files.isDirectory(current)) {
            roots.add(current);
        }
        if (Files.isDirectory(legacy)) {
            roots.add(legacy);
        }
        return roots;
    }

    public static List<Container> containers(final Path gameDir) {
        final List<Container> containers = new ArrayList<>();
        for (final Path root : roots(gameDir)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
                for (final Path entry : entries) {
                    if (Files.isDirectory(entry)) {
                        containers.add(new Container(entry.getFileName().toString(), entry));
                    }
                }
            } catch (final IOException e) {
                // Unreadable root: skip it, the other root may still hold data.
            }
        }
        return containers;
    }

    public static List<DimensionFolder> dimensions(final Container container) {
        final List<DimensionFolder> dimensions = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(container.dir())) {
            for (final Path entry : entries) {
                if (!Files.isDirectory(entry)) {
                    continue;
                }
                final DimensionId dimension = dimensionFromFolderName(entry.getFileName().toString());
                if (dimension != null) {
                    dimensions.add(new DimensionFolder(dimension, entry));
                }
            }
        } catch (final IOException e) {
            // Unreadable container: nothing to import from it.
        }
        return dimensions;
    }

    /**
     * Maps a dimension folder name to a dimension id. The overworld folder is
     * literally {@code null}; custom dimensions escape {@code /} in the path
     * as {@code %}.
     */
    public static DimensionId dimensionFromFolderName(final String name) {
        return switch (name) {
            case "null" -> DimensionId.OVERWORLD;
            case "DIM-1" -> DimensionId.NETHER;
            case "DIM1" -> DimensionId.END;
            default -> {
                final int separator = name.indexOf('$');
                if (separator <= 0 || separator == name.length() - 1) {
                    yield null;
                }
                yield DimensionId.of(
                    name.substring(0, separator),
                    name.substring(separator + 1).replace('%', '/')
                );
            }
        };
    }

    /**
     * Lists every non-empty surface layer folder for a dimension. Both multiplayer
     * multiworld layers ({@code mw$*}, {@code cm$*}, legacy {@code mwX,Y,Z}) and
     * singleplayer data stored directly in the dimension folder are returned. Empty
     * layer directories are ignored; surviving candidates are never collapsed to one.
     */
    public static List<SurfaceLayer> surfaceLayerFolders(final Path dimensionDir) {
        final List<SurfaceLayer> layers = new ArrayList<>();
        if (!Files.isDirectory(dimensionDir)) {
            return layers;
        }
        final Map<String, String> displayNames = dimensionDisplayNames(dimensionDir);
        final List<Path> candidates = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dimensionDir)) {
            for (final Path entry : entries) {
                if (Files.isDirectory(entry) && isLayerFolderName(entry.getFileName().toString())) {
                    candidates.add(entry);
                }
            }
        } catch (final IOException e) {
            // Unreadable dimension folder: fall through to a direct-region check only.
        }
        candidates.sort(Comparator.comparing(path -> path.getFileName().toString()));
        for (final Path candidate : candidates) {
            final String layerId = candidate.getFileName().toString();
            try {
                final List<XaeroRegionFile> regions = surfaceRegions(candidate);
                if (!regions.isEmpty()) {
                    layers.add(layer(
                        layerId, displayNames.getOrDefault(layerId, layerId),
                        candidate, regions
                    ));
                }
            } catch (final IOException e) {
                // Unreadable layer: skip it, other layers may still be importable.
            }
        }
        try {
            final List<XaeroRegionFile> direct = surfaceRegions(dimensionDir);
            if (!direct.isEmpty()) {
                final Path fileName = dimensionDir.getFileName();
                final String rawName = fileName == null ? "surface" : fileName.toString();
                final String layerId = "null".equals(rawName) ? "surface" : rawName;
                final String displayName = displayNames.getOrDefault(
                    rawName, displayNames.getOrDefault(layerId, layerId)
                );
                final SurfaceLayer directLayer = layer(
                    layerId, displayName, dimensionDir, direct
                );
                if (layers.stream().noneMatch(layer -> layer.dir().equals(directLayer.dir()))) {
                    layers.add(directLayer);
                }
            }
        } catch (final IOException e) {
            // No direct-region data; keep whatever layer folders were found.
        }
        layers.sort(Comparator
            .comparing(SurfaceLayer::layerId)
            .thenComparing(layer -> layer.dir().toString()));
        return layers;
    }

    private static boolean isLayerFolderName(final String name) {
        return name.startsWith(MULTIWORLD_PREFIX)
            || name.startsWith(CUSTOM_MULTIWORLD_PREFIX)
            || LEGACY_MULTIWORLD.matcher(name).matches();
    }

    private static SurfaceLayer layer(
        final String layerId,
        final String displayName,
        final Path dir,
        final List<XaeroRegionFile> regions
    ) {
        long lastModified = 0L;
        for (final XaeroRegionFile region : regions) {
            try {
                lastModified = Math.max(
                    lastModified, Files.getLastModifiedTime(region.path()).toMillis()
                );
            } catch (final IOException e) {
                // A missing timestamp is metadata only; keep the layer importable.
            }
        }
        return new SurfaceLayer(layerId, displayName, dir, regions.size(), lastModified);
    }

    /**
     * Reads best-effort layer display names from Xaero's sibling {@code dimension_config.txt}.
     * Accepts Xaero's {@code multiworldName:<layerId>:<name>} lines as well as simple
     * {@code layerId=name} / {@code layerId: name} lines; unknown or malformed content simply
     * yields no override.
     */
    private static Map<String, String> dimensionDisplayNames(final Path dimensionDir) {
        final Path config = dimensionDir.resolve("dimension_config.txt");
        if (!Files.isRegularFile(config)) {
            return Map.of();
        }
        final Map<String, String> names = new LinkedHashMap<>();
        try {
            for (final String raw : Files.readAllLines(config, StandardCharsets.UTF_8)) {
                final String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("multiworldName:")) {
                    final String rest = line.substring("multiworldName:".length());
                    final int separator = rest.indexOf(':');
                    if (separator > 0 && separator < rest.length() - 1) {
                        final String key = stripQuotes(rest.substring(0, separator).trim());
                        final String value = stripQuotes(rest.substring(separator + 1).trim());
                        if (!key.isEmpty() && !value.isEmpty()) {
                            names.put(key, value);
                        }
                    }
                    continue;
                }
                int separator = -1;
                for (int i = 0; i < line.length(); i++) {
                    final char c = line.charAt(i);
                    if (c == '=' || c == ':' || c == '\t') {
                        separator = i;
                        break;
                    }
                }
                if (separator <= 0 || separator == line.length() - 1) {
                    continue;
                }
                final String key = stripQuotes(line.substring(0, separator).trim());
                final String value = stripQuotes(line.substring(separator + 1).trim());
                if (!key.isEmpty() && !value.isEmpty()) {
                    names.put(key, value);
                }
            }
        } catch (final IOException | SecurityException e) {
            return Map.of();
        }
        return names;
    }

    private static String stripQuotes(final String value) {
        if (value.length() >= 2
            && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /** Region files directly inside a layer folder, in name order. */
    public static List<XaeroRegionFile> surfaceRegions(final Path layerFolder) throws IOException {
        final List<XaeroRegionFile> regions = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(layerFolder)) {
            for (final Path entry : entries) {
                if (Files.isRegularFile(entry)) {
                    final XaeroRegionFile region = XaeroRegionFile.parse(entry);
                    if (region != null) {
                        regions.add(region);
                    }
                }
            }
        }
        regions.sort((a, b) -> a.path().getFileName().compareTo(b.path().getFileName()));
        return regions;
    }

    /**
     * Server address encoded in a multiplayer container folder name, already
     * port-stripped and escaped; null when the container carries no address
     * ({@code Multiplayer_Unknown}, {@code Multiplayer_Any Address}) or is not
     * a multiplayer container.
     */
    public static String multiplayerAddress(final String containerFolderName) {
        if (!containerFolderName.startsWith("Multiplayer_")) {
            return null;
        }
        final String rest = containerFolderName.substring("Multiplayer_".length());
        if (rest.isEmpty() || rest.equals("Unknown") || rest.equals("Any Address")) {
            return null;
        }
        return rest;
    }

    /**
     * Undoes the container-name escaping so an address-derived container can be
     * matched against a connection address. Handles both the {@code ^x^} and
     * the newer {@code %x%} escape spellings; unknown escapes are left alone.
     */
    public static String unescapeContainerName(final String folderName) {
        String name = folderName;
        if (name.startsWith("^e^")) {
            name = name.substring(3);
        }
        return name.replace("§", ":")
            .replace("^us^", "_").replace("%us%", "_")
            .replace("^fs^", "/").replace("%fs%", "/")
            .replace("^bs^", "\\").replace("%bs%", "\\");
    }

    /**
     * Comparison form of a connection address for matching address-derived
     * containers: brackets stripped, port cut at the first colon the same way
     * the container naming does, lowercased.
     */
    public static String addressKey(final String address) {
        String host = address.trim();
        final int bracketEnd = host.indexOf(']');
        if (bracketEnd >= 0) {
            host = host.startsWith("[") ? host.substring(1, bracketEnd) : host.substring(0, bracketEnd);
        } else {
            final int portSeparator = host.indexOf(':');
            if (portSeparator >= 0) {
                host = host.substring(0, portSeparator);
            }
        }
        return host.toLowerCase(Locale.ROOT);
    }

    /**
     * Comparison form of a multiplayer container's address part. Xaero strips
     * the port itself, so no port cut happens here; escapes are undone and the
     * result lowercased to meet {@link #addressKey}.
     */
    public static String containerAddressKey(final String containerFolderName) {
        final String address = multiplayerAddress(containerFolderName);
        if (address == null) {
            return null;
        }
        String host = unescapeContainerName(address).trim();
        final int bracketEnd = host.indexOf(']');
        if (bracketEnd >= 0) {
            host = host.startsWith("[") ? host.substring(1, bracketEnd) : host.substring(0, bracketEnd);
        }
        return host.toLowerCase(Locale.ROOT);
    }
}
