package cn.net.rms.confluxmap.core.waypoint;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.util.AtomicFiles;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import org.apache.logging.log4j.Logger;

/**
 * Loads and saves one world/server's waypoint collection as JSON at
 * {@code <gameDir>/confluxmap/waypoints/<serverId>/<worldId>.json}. Mirrors
 * {@link cn.net.rms.confluxmap.core.config.ConfigIo}'s pattern: atomic
 * writes (tmp + move) and a corrupt file is quarantined as {@code *.bad}
 * rather than wedging the mod.
 *
 * <p>Deliberately does not serialize {@link Waypoint} with Gson's default
 * reflective adapter - the on-disk shape is an explicit, independent DTO
 * ({@link Entry}) so the file format doesn't silently drift if the domain
 * class's internal shape changes, and so {@link DimensionId}'s private
 * constructor and {@link UUID}/enum fields never need any Gson magic.
 */
public final class WaypointIo {
    public static final int SCHEMA_VERSION = 2;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private WaypointIo() {
    }

    /** On-disk document shape. */
    private static final class FileShape {
        int schemaVersion = SCHEMA_VERSION;
        List<SetEntry> sets = new ArrayList<>();
        List<Entry> waypoints = new ArrayList<>();
    }

    private static final class SetEntry {
        String name;
        boolean collapsed;
    }

    /** On-disk shape of one waypoint. Field types are all Gson-trivial (String/primitive). */
    private static final class Entry {
        String id;
        String name;
        String dimensionId;
        double x;
        double y;
        double z;
        int colorArgb;
        String group;
        boolean visible;
        boolean crossDimensionVisible;
        Double crossDimensionY;
        String type;
        String iconItemId;
        String markerLabel;
        long createdAtEpochMs;
    }

    /** Never throws; a missing or corrupt file yields an empty list (corrupt ones are quarantined first). */
    public static List<Waypoint> load(final Path file, final Logger logger) {
        return loadState(file, logger).waypoints();
    }

    /** Loads collection metadata and waypoints; schema v1 files are upgraded in memory. */
    public static WaypointStore.State loadState(final Path file, final Logger logger) {
        if (!Files.exists(file)) {
            return new WaypointStore.State(List.of(), List.of());
        }
        try {
            final String json = Files.readString(file, StandardCharsets.UTF_8);
            final JsonElement parsed = new JsonParser().parse(json);
            if (!parsed.isJsonObject()) {
                throw new JsonParseException("waypoint file root must be an object");
            }
            final JsonObject root = parsed.getAsJsonObject();
            if (usesFutureSchema(root)) {
                logger.warn("Waypoint file {} uses a future schema; local waypoints are read-only", file);
                return new WaypointStore.State(List.of(), List.of(), false);
            }
            final JsonArray waypoints = records(root, "waypoints", false);
            final JsonArray collections = records(root, "sets", true);
            final List<Waypoint> result = new ArrayList<>(waypoints.size());
            final List<WaypointSet> sets = new ArrayList<>(collections.size());
            for (final JsonElement record : waypoints) {
                try {
                    final Waypoint waypoint = readWaypoint(record.getAsJsonObject(), logger);
                    if (waypoint != null) {
                        result.add(waypoint);
                    }
                } catch (final JsonParseException | IllegalStateException | IllegalArgumentException e) {
                    logger.debug("Skipping an unreadable waypoint in {}", file, e);
                }
            }
            for (final JsonElement record : collections) {
                try {
                    final JsonObject object = record.getAsJsonObject();
                    checkTypes(object, JsonPrimitive::isString, "name");
                    checkTypes(object, JsonPrimitive::isBoolean, "collapsed");
                    final SetEntry entry = GSON.fromJson(object, SetEntry.class);
                    // An empty name represents the default collection.
                    if (entry.name != null) {
                        sets.add(new WaypointSet(entry.name, entry.collapsed));
                    }
                } catch (final JsonParseException | IllegalStateException | IllegalArgumentException e) {
                    logger.debug("Skipping an unreadable collection in {}", file, e);
                }
            }
            final int skippedWaypoints = waypoints.size() - result.size();
            final int skippedCollections = collections.size() - sets.size();
            final int skippedRecords = skippedWaypoints + skippedCollections;
            if (skippedRecords > 0) {
                logger.warn(
                    "Waypoint file {}: skipped {} waypoint and {} collection records; keeping the original read-only",
                    file, skippedWaypoints, skippedCollections
                );
                return new WaypointStore.State(sets, result, skippedRecords);
            }
            return new WaypointStore.State(sets, result);
        } catch (final IOException | RuntimeException e) {
            logger.warn("Waypoint file {} unreadable ({}), quarantining and starting empty", file, e.toString());
            AtomicFiles.quarantine(file, logger);
            return new WaypointStore.State(List.of(), List.of());
        }
    }

    public static void save(final Path file, final List<Waypoint> waypoints, final Logger logger) {
        save(file, new WaypointStore.State(List.of(), waypoints), logger);
    }

    public static void save(final Path file, final WaypointStore.State state, final Logger logger) {
        if (!state.persistenceWritable()) {
            logger.warn("Refusing to overwrite read-only waypoint file {}", file);
            return;
        }
        try {
            saveChecked(file, state);
        } catch (final IOException e) {
            logger.error("Failed to save waypoints to {}", file, e);
        }
    }

    /** Package seam for multi-file migrations that must observe a failed atomic save. */
    static void saveChecked(final Path file, final WaypointStore.State state) throws IOException {
        if (!state.persistenceWritable()) {
            throw new IOException("waypoint state is read-only");
        }
        Files.createDirectories(file.getParent());
        final FileShape shape = new FileShape();
        for (final WaypointSet set : state.sets()) {
            // Custom collections always persist (empty ones included, so they survive
            // reloads); the default collection persists only while folded, keeping the
            // pre-collapse on-disk shape identical for everyone who never folds it.
            if (!set.isDefault() || set.collapsed()) {
                final SetEntry entry = new SetEntry();
                entry.name = set.name();
                entry.collapsed = set.collapsed();
                shape.sets.add(entry);
            }
        }
        for (final Waypoint waypoint : state.waypoints()) {
            shape.waypoints.add(toEntry(waypoint));
        }
        final Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, GSON.toJson(shape), StandardCharsets.UTF_8);
        AtomicFiles.moveReplacing(tmp, file);
    }

    private static JsonArray records(final JsonObject root, final String name, final boolean allowNull) {
        final JsonElement value = root.get(name);
        if (value == null || (allowNull && value.isJsonNull())) {
            return new JsonArray();
        }
        if (!value.isJsonArray()) {
            throw new JsonParseException("waypoint file " + name + " must be an array");
        }
        return value.getAsJsonArray();
    }

    private static Waypoint readWaypoint(final JsonObject object, final Logger logger) {
        checkTypes(object, JsonPrimitive::isString,
            "id", "name", "dimensionId", "group", "type", "iconItemId", "markerLabel");
        checkTypes(object, JsonPrimitive::isBoolean, "visible", "crossDimensionVisible");
        checkTypes(object, JsonPrimitive::isNumber, "x", "y", "z", "colorArgb", "createdAtEpochMs");
        // Preserve the fallback for legacy files with a non-finite dimension override.
        checkTypes(object, value -> value.isNumber() || (value.isString() && (
            "NaN".equals(value.getAsString()) || "Infinity".equals(value.getAsString())
                || "-Infinity".equals(value.getAsString())
        )), "crossDimensionY");
        return toWaypoint(GSON.fromJson(object, Entry.class), logger);
    }

    private static void checkTypes(
        final JsonObject object,
        final Predicate<JsonPrimitive> expected,
        final String... fields
    ) {
        for (final String field : fields) {
            final JsonElement value = object.get(field);
            if (value != null && !value.isJsonNull()
                && (!value.isJsonPrimitive() || !expected.test(value.getAsJsonPrimitive()))) {
                throw new JsonParseException("unexpected type for waypoint field " + field);
            }
        }
    }

    private static Waypoint toWaypoint(final Entry entry, final Logger logger) {
        if (entry.id == null || entry.name == null || entry.dimensionId == null) {
            return null;
        }
        // Gson's lenient parsing accepts NaN/Infinity literals; non-finite coordinates
        // would crash coordinate formatting in the edit screens, so drop them here.
        if (!Double.isFinite(entry.x) || !Double.isFinite(entry.y) || !Double.isFinite(entry.z)) {
            logger.warn("Dropping waypoint entry {} with non-finite coordinates", entry.id);
            return null;
        }
        final UUID id;
        try {
            id = UUID.fromString(entry.id);
        } catch (final IllegalArgumentException e) {
            logger.warn("Dropping waypoint entry with invalid uuid {}", entry.id);
            return null;
        }
        Waypoint.Type type;
        try {
            type = entry.type == null ? Waypoint.Type.NORMAL : Waypoint.Type.valueOf(entry.type);
        } catch (final IllegalArgumentException e) {
            type = Waypoint.Type.NORMAL;
        }
        final Waypoint waypoint = new Waypoint(
            id, entry.name, DimensionId.parse(entry.dimensionId),
            entry.x, entry.y, entry.z, entry.colorArgb,
            entry.group == null ? "" : entry.group, entry.visible, entry.crossDimensionVisible,
            type, entry.createdAtEpochMs
        );
        waypoint.crossDimensionY =
            entry.crossDimensionY != null && Double.isFinite(entry.crossDimensionY)
                ? entry.crossDimensionY
                : null;
        try {
            waypoint.iconItemId = WaypointMarkerStyle.iconItemId(entry.iconItemId);
        } catch (final IllegalArgumentException e) {
            logger.warn("Clearing invalid icon item id on waypoint {}", entry.id);
        }
        try {
            waypoint.markerLabel = WaypointMarkerStyle.markerLabel(entry.markerLabel);
        } catch (final IllegalArgumentException e) {
            logger.warn("Clearing invalid marker label on waypoint {}", entry.id);
        }
        return waypoint;
    }

    private static boolean usesFutureSchema(final JsonObject root) {
        final JsonElement schema = root.get("schemaVersion");
        if (schema == null
            || !schema.isJsonPrimitive()
            || !schema.getAsJsonPrimitive().isNumber()) {
            throw new JsonParseException("waypoint file has no numeric schemaVersion");
        }
        final BigDecimal version;
        try {
            version = schema.getAsBigDecimal().stripTrailingZeros();
        } catch (final NumberFormatException e) {
            throw new JsonParseException("waypoint file has an invalid schemaVersion", e);
        }
        if (version.scale() > 0) {
            throw new JsonParseException("waypoint schemaVersion must be an integer");
        }
        if (version.compareTo(BigDecimal.valueOf(SCHEMA_VERSION)) > 0) {
            return true;
        }
        if (version.compareTo(BigDecimal.ONE) < 0) {
            throw new JsonParseException("unsupported waypoint schemaVersion " + version);
        }
        return false;
    }

    private static Entry toEntry(final Waypoint waypoint) {
        final Entry entry = new Entry();
        entry.id = waypoint.id.toString();
        entry.name = waypoint.name;
        entry.dimensionId = waypoint.dimensionId.toString();
        entry.x = waypoint.x;
        entry.y = waypoint.y;
        entry.z = waypoint.z;
        entry.colorArgb = waypoint.colorArgb;
        entry.group = waypoint.group;
        entry.visible = waypoint.visible;
        entry.crossDimensionVisible = waypoint.crossDimensionVisible;
        entry.crossDimensionY = waypoint.crossDimensionY != null
            && Double.isFinite(waypoint.crossDimensionY)
            ? waypoint.crossDimensionY
            : null;
        entry.type = waypoint.type.name();
        entry.iconItemId = waypoint.iconItemId;
        entry.markerLabel = waypoint.markerLabel;
        entry.createdAtEpochMs = waypoint.createdAtEpochMs;
        return entry;
    }
}
