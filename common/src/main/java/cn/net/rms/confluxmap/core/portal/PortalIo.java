package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.util.AtomicFiles;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.Logger;

/**
 * Loads and saves one world's portal markers as JSON at
 * {@code <gameDir>/confluxmap/portals/<serverId>/<worldId>.json}, following
 * {@link cn.net.rms.confluxmap.core.waypoint.WaypointIo}: explicit on-disk DTO,
 * atomic writes, corrupt files quarantined as {@code *.bad}, and a future
 * schema loads as empty read-only rather than being clobbered.
 */
public final class PortalIo {
    public static final int SCHEMA_VERSION = 1;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MARKER_LIST_TYPE = new TypeToken<List<MarkerEntry>>() {
    }.getType();

    private PortalIo() {
    }

    /** On-disk shape of one marker; all Gson-trivial fields, no domain types. */
    private static final class MarkerEntry {
        String kind;
        int chunkX;
        int chunkZ;
        int x;
        int z;
        Integer minX;
        Integer maxX;
        Integer minY;
        Integer maxY;
        Integer minZ;
        Integer maxZ;
        String axis;
    }

    /** Result of loading a portal file, preserving whether disk writes are allowed. */
    public record LoadResult(
        Map<DimensionId, List<PortalMarker>> markers,
        boolean persistenceWritable
    ) {
    }

    /** Never throws; a missing or corrupt file yields an empty map. */
    public static Map<DimensionId, List<PortalMarker>> load(final Path file, final Logger logger) {
        return loadState(file, logger).markers();
    }

    /** Never throws; future-schema files load empty with {@code persistenceWritable == false}. */
    public static LoadResult loadState(final Path file, final Logger logger) {
        if (!Files.exists(file)) {
            return new LoadResult(new LinkedHashMap<>(), true);
        }
        try {
            return parseState(file, logger);
        } catch (final IOException | RuntimeException e) {
            logger.warn("Portal file {} unreadable ({}), quarantining and starting empty", file, e.toString());
            AtomicFiles.quarantine(file, logger);
            return new LoadResult(new LinkedHashMap<>(), true);
        }
    }

    /** Strict read for merge/migration paths: never quarantines and throws on unreadable files. */
    public static LoadResult loadStateStrict(final Path file, final Logger logger)
        throws IOException {
        if (!Files.exists(file)) {
            return new LoadResult(new LinkedHashMap<>(), true);
        }
        try {
            return parseState(file, logger);
        } catch (final RuntimeException e) {
            throw new IOException("Portal file is unreadable: " + file, e);
        }
    }

    private static LoadResult parseState(final Path file, final Logger logger)
        throws IOException {
        final String json = Files.readString(file, StandardCharsets.UTF_8);
        final JsonElement parsed = new JsonParser().parse(json);
        if (!parsed.isJsonObject()) {
            throw new JsonParseException("portal file root must be an object");
        }
        final JsonObject root = parsed.getAsJsonObject();
        if (futureSchema(root)) {
            logger.warn("Portal file {} uses a future schema; portal markers are read-only", file);
            return new LoadResult(new LinkedHashMap<>(), false);
        }
        final Map<DimensionId, List<PortalMarker>> result = new LinkedHashMap<>();
        for (final Map.Entry<String, JsonElement> dimension : root.getAsJsonObject(
            "dimensions"
        ).entrySet()) {
            final DimensionId dimensionId = DimensionId.parse(dimension.getKey());
            final List<MarkerEntry> entries = GSON.fromJson(
                dimension.getValue(), MARKER_LIST_TYPE
            );
            if (entries == null) {
                continue;
            }
            for (final MarkerEntry entry : entries) {
                if (entry == null) {
                    continue;
                }
                final PortalMarker marker = toMarker(dimensionId, entry);
                if (marker != null) {
                    result.computeIfAbsent(dimensionId, ignored -> new ArrayList<>()).add(marker);
                }
            }
        }
        return new LoadResult(result, true);
    }

    /** Returns true only after the snapshot was atomically written; failures are logged and reported false. */
    public static boolean save(
        final Path file,
        final Map<DimensionId, List<PortalMarker>> markers,
        final Logger logger
    ) {
        try {
            saveChecked(file, markers);
            return true;
        } catch (final IOException | RuntimeException e) {
            logger.error("Failed to save portal markers to {}", file, e);
            return false;
        }
    }

    static void saveChecked(
        final Path file,
        final Map<DimensionId, List<PortalMarker>> markers
    ) throws IOException {
        Files.createDirectories(file.getParent());
        final JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        final JsonObject dimensions = new JsonObject();
        for (final Map.Entry<DimensionId, List<PortalMarker>> entry : markers.entrySet()) {
            final List<MarkerEntry> entries = new ArrayList<>(entry.getValue().size());
            for (final PortalMarker marker : entry.getValue()) {
                final MarkerEntry shape = new MarkerEntry();
                shape.kind = marker.kind().blockId();
                shape.chunkX = marker.chunkX();
                shape.chunkZ = marker.chunkZ();
                shape.x = marker.anchorX();
                shape.z = marker.anchorZ();
                if (marker.minX() != marker.anchorX() || marker.maxX() != marker.anchorX()) {
                    shape.minX = marker.minX();
                    shape.maxX = marker.maxX();
                }
                if (marker.hasVerticalBounds()) {
                    shape.minY = marker.minY();
                    shape.maxY = marker.maxY();
                }
                if (marker.minZ() != marker.anchorZ() || marker.maxZ() != marker.anchorZ()) {
                    shape.minZ = marker.minZ();
                    shape.maxZ = marker.maxZ();
                }
                if (marker.axis() != PortalAxis.ANY) {
                    shape.axis = marker.axis().id();
                }
                entries.add(shape);
            }
            dimensions.add(entry.getKey().toString(), GSON.toJsonTree(entries, MARKER_LIST_TYPE));
        }
        root.add("dimensions", dimensions);
        AtomicFiles.writeStringAtomicOrThrow(file, GSON.toJson(root));
    }

    private static PortalMarker toMarker(final DimensionId dimension, final MarkerEntry entry) {
        final PortalKind kind = PortalKind.parse(entry.kind);
        if (kind == null) {
            return null;
        }
        final int minX;
        final int maxX;
        if (entry.minX != null && entry.maxX != null && entry.minX <= entry.maxX) {
            minX = entry.minX;
            maxX = entry.maxX;
        } else {
            minX = entry.x;
            maxX = entry.x;
        }
        final int minY;
        final int maxY;
        if (entry.minY != null && entry.maxY != null && entry.minY <= entry.maxY) {
            minY = entry.minY;
            maxY = entry.maxY;
        } else {
            minY = PortalMarker.UNKNOWN_MIN_Y;
            maxY = PortalMarker.UNKNOWN_MAX_Y;
        }
        final int minZ;
        final int maxZ;
        if (entry.minZ != null && entry.maxZ != null && entry.minZ <= entry.maxZ) {
            minZ = entry.minZ;
            maxZ = entry.maxZ;
        } else {
            minZ = entry.z;
            maxZ = entry.z;
        }
        final PortalAxis axis = PortalAxis.parse(entry.axis);
        return new PortalMarker(
            dimension, entry.chunkX, entry.chunkZ, kind, entry.x, entry.z,
            minX, maxX, minY, maxY, minZ, maxZ, axis
        );
    }

    private static boolean futureSchema(final JsonObject root) {
        final JsonElement schema = root.get("schemaVersion");
        if (schema == null
            || !schema.isJsonPrimitive()
            || !schema.getAsJsonPrimitive().isNumber()) {
            throw new JsonParseException("portal file has no numeric schemaVersion");
        }
        final BigDecimal version;
        try {
            version = schema.getAsBigDecimal().stripTrailingZeros();
        } catch (final NumberFormatException e) {
            throw new JsonParseException("portal file has non-integer schemaVersion", e);
        }
        if (version.scale() > 0 || version.compareTo(BigDecimal.ONE) < 0) {
            throw new JsonParseException("portal file has invalid schemaVersion: " + version);
        }
        return version.compareTo(BigDecimal.valueOf(SCHEMA_VERSION)) > 0;
    }
}
