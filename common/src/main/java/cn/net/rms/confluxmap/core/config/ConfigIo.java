package cn.net.rms.confluxmap.core.config;

import cn.net.rms.confluxmap.core.util.AtomicFiles;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.apache.logging.log4j.Logger;

/**
 * Loads and saves {@link ConfluxConfig}. Writes are atomic (tmp + move);
 * a corrupt file is quarantined as {@code *.bad} and replaced with defaults
 * so a broken edit never wedges the mod. Loading also upgrades the on-disk
 * document in place: fields added since the file was written are persisted
 * with their defaults, while a file stamped by a newer schema is left intact.
 * A newer-schema file's unknown fields and schemaVersion are carried across
 * later saves so a temporary downgrade never strips them.
 */
public final class ConfigIo {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path file;
    private final Logger logger;
    /**
     * On-disk JSON tree of a newer-schema file, whose unknown fields are merged into
     * every save; null when the loaded file belongs to this schema or older.
     */
    private JsonObject preservedRoot;
    /** Schema version stamped by the newer-schema file, or 0 when none is preserved. */
    private int preservedSchemaVersion;

    public ConfigIo(final Path file, final Logger logger) {
        this.file = file;
        this.logger = logger;
    }

    public synchronized ConfluxConfig load() {
        if (!Files.exists(file)) {
            clearPreserved();
            final ConfluxConfig fresh = new ConfluxConfig();
            save(fresh);
            return fresh;
        }
        try {
            final String json = Files.readString(file, StandardCharsets.UTF_8);
            // MC 1.17.1 bundles Gson 2.8.0, which predates JsonParser.parseString (added in 2.8.6).
            final JsonElement parsed = new JsonParser().parse(json);
            if (!parsed.isJsonObject()) {
                throw new JsonParseException("config root is not a JSON object");
            }
            final JsonObject root = parsed.getAsJsonObject();
            final ConfluxConfig config = GSON.fromJson(root, ConfluxConfig.class);
            if (config == null) {
                throw new JsonParseException("empty config");
            }
            config.normalize();
            if (config.schemaVersion > ConfluxConfig.SCHEMA_VERSION) {
                preservedRoot = root.deepCopy();
                preservedSchemaVersion = config.schemaVersion;
            } else {
                clearPreserved();
            }
            upgradeOnDisk(json, config);
            return config;
        } catch (final IOException | JsonParseException e) {
            logger.warn("Config file {} unreadable ({}), quarantining and using defaults", file, e.toString());
            clearPreserved();
            AtomicFiles.quarantine(file, logger);
            final ConfluxConfig fresh = new ConfluxConfig();
            save(fresh);
            return fresh;
        }
    }

    public synchronized void save(final ConfluxConfig config) {
        final JsonObject currentObj = GSON.toJsonTree(config).getAsJsonObject();
        if (preservedRoot != null) {
            mergeUnknownFields(preservedRoot, currentObj);
        }
        final int version = preservedSchemaVersion > ConfluxConfig.SCHEMA_VERSION
            ? preservedSchemaVersion
            : Math.max(config.schemaVersion, ConfluxConfig.SCHEMA_VERSION);
        currentObj.addProperty("schemaVersion", version);
        if (preservedRoot != null) {
            preservedRoot = currentObj.deepCopy();
        }
        AtomicFiles.writeStringAtomic(file, GSON.toJson(currentObj), logger, "Failed to save config to {}");
    }

    private void clearPreserved() {
        preservedRoot = null;
        preservedSchemaVersion = 0;
    }

    /**
     * Copies every top-level key of {@code source} that {@code target} does not know into
     * {@code target}. Known keys are owned entirely by the current config, so entries deleted
     * from dynamic maps (such as {@code predictionManualSeeds}) are never resurrected from the
     * preserved snapshot; unknown future keys, nested objects included, are kept verbatim.
     */
    private static void mergeUnknownFields(final JsonObject source, final JsonObject target) {
        for (final Map.Entry<String, JsonElement> entry : source.entrySet()) {
            final String key = entry.getKey();
            if (!target.has(key)) {
                target.add(key, entry.getValue().deepCopy());
            }
        }
    }

    /**
     * Rewrites the file when its content no longer matches the current schema
     * (missing fields, normalized values). A newer schemaVersion means the file
     * belongs to a later mod version, so a temporary downgrade must not strip it.
     */
    private void upgradeOnDisk(final String onDisk, final ConfluxConfig config) {
        if (config.schemaVersion > ConfluxConfig.SCHEMA_VERSION) {
            logger.warn(
                "Config {} has schema {} newer than this build's {}; leaving the file untouched",
                file, config.schemaVersion, ConfluxConfig.SCHEMA_VERSION
            );
            return;
        }
        config.schemaVersion = ConfluxConfig.SCHEMA_VERSION;
        if (!GSON.toJson(config).equals(onDisk)) {
            logger.info("Updating config {} to the current schema (missing fields added)", file);
            save(config);
        }
    }
}
