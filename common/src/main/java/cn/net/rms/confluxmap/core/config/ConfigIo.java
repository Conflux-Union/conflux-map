package cn.net.rms.confluxmap.core.config;

import cn.net.rms.confluxmap.core.util.AtomicFiles;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.JsonObject;
import cn.net.rms.confluxmap.core.config.ConfluxConfig.ReliefQuality;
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
 * with their defaults, while a file stamped by a newer schema is left intact.
 */
public final class ConfigIo {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Path file;
    private final Logger logger;

    public ConfigIo(final Path file, final Logger logger) {
        this.file = file;
        this.logger = logger;
    }

    public ConfluxConfig load() {
        if (!Files.exists(file)) {
            final ConfluxConfig fresh = new ConfluxConfig();
            save(fresh);
            return fresh;
        }
        try {
            final String json = Files.readString(file, StandardCharsets.UTF_8);
            final JsonObject document = GSON.fromJson(json, JsonObject.class);
            final ConfluxConfig config = GSON.fromJson(document, ConfluxConfig.class);
            if (config == null) {
                throw new JsonParseException("empty config");
            }
            migrateReliefQuality(document, config);
            config.normalize();
            upgradeOnDisk(json, config);
            return config;
        } catch (final IOException | JsonParseException e) {
            logger.warn("Config file {} unreadable ({}), quarantining and using defaults", file, e.toString());
            AtomicFiles.quarantine(file, logger);
            final ConfluxConfig fresh = new ConfluxConfig();
            save(fresh);
            return fresh;
        }
    }

    private static void migrateReliefQuality(JsonObject document, ConfluxConfig config) {
        // Legacy "detailed" minimaps inherited the world map's block shading.
        var detailed = document.has("reliefFancy") && !flag(document, "reliefFancy")
            ? ReliefQuality.MEDIUM : ReliefQuality.HIGH;
        if (!document.has("reliefQuality") && document.has("reliefFancy")
            && !flag(document, "reliefLightweight") && !flag(document, "reliefBalanced")) {
            config.reliefQuality = detailed;
        }
        if (!document.has("minimapReliefQuality") && document.has("minimapLightRotation")
            && !flag(document, "minimapLightRotation") && !flag(document, "minimapBalanced")) {
            config.minimapReliefQuality = detailed;
        }
    }

    private static boolean flag(JsonObject document, String key) {
        return document.has(key) && document.get(key).isJsonPrimitive() && document.get(key).getAsBoolean();
    }

    public void save(final ConfluxConfig config) {
        AtomicFiles.writeStringAtomic(file, GSON.toJson(config), logger, "Failed to save config to {}");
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
