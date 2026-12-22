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
import org.apache.logging.log4j.Logger;

/**
 * Loads and saves {@link ConfluxConfig}. Writes are atomic (tmp + move);
 * a corrupt file is quarantined as {@code *.bad} and replaced with defaults
 * so a broken edit never wedges the mod. Loading also upgrades the on-disk
 * document in place: fields added since the file was written are persisted
 * with their defaults. A file stamped by a newer schema is never parsed or
 * rewritten: it loads as defaults with every save refused, the same way
 * {@link cn.net.rms.confluxmap.core.waypoint.WaypointIo} keeps a future-schema
 * file read-only, so a temporary downgrade cannot strip it.
 */
public final class ConfigIo {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** The one field read before the document is trusted to this build's field types. */
    private static final class SchemaHeader {
        int schemaVersion = ConfluxConfig.SCHEMA_VERSION;
    }

    private final Path file;
    private final Logger logger;
    /** The loaded file was stamped by a newer schema; every save is refused until the next load. */
    private boolean readOnly;

    public ConfigIo(final Path file, final Logger logger) {
        this.file = file;
        this.logger = logger;
    }

    public synchronized ConfluxConfig load() {
        if (!Files.exists(file)) {
            readOnly = false;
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
            final int schemaVersion = GSON.fromJson(root, SchemaHeader.class).schemaVersion;
            if (schemaVersion > ConfluxConfig.SCHEMA_VERSION) {
                // A typed parse would report a later build's changed field type as corruption.
                readOnly = true;
                logger.warn(
                    "Config {} has schema {} newer than this build's {}; using defaults, and"
                        + " settings are read-only for this session",
                    file, schemaVersion, ConfluxConfig.SCHEMA_VERSION
                );
                return new ConfluxConfig();
            }
            final ConfluxConfig config = GSON.fromJson(root, ConfluxConfig.class);
            if (config == null) {
                throw new JsonParseException("empty config");
            }
            config.normalize();
            readOnly = false;
            upgradeOnDisk(json, config);
            return config;
        } catch (final IOException | JsonParseException e) {
            logger.warn("Config file {} unreadable ({}), quarantining and using defaults", file, e.toString());
            AtomicFiles.quarantine(file, logger);
            readOnly = false;
            final ConfluxConfig fresh = new ConfluxConfig();
            save(fresh);
            return fresh;
        }
    }

    public synchronized void save(final ConfluxConfig config) {
        if (readOnly) {
            logger.warn("Refusing to overwrite config file {} stamped by a newer schema", file);
            return;
        }
        AtomicFiles.writeStringAtomic(file, GSON.toJson(config), logger, "Failed to save config to {}");
    }

    /**
     * Rewrites the file when its content no longer matches the current schema
     * (missing fields, normalized values).
     */
    private void upgradeOnDisk(final String onDisk, final ConfluxConfig config) {
        config.schemaVersion = ConfluxConfig.SCHEMA_VERSION;
        if (!GSON.toJson(config).equals(onDisk)) {
            logger.info("Updating config {} to the current schema (missing fields added)", file);
            save(config);
        }
    }
}
