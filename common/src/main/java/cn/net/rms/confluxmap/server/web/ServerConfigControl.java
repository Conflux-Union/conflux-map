package cn.net.rms.confluxmap.server.web;

import cn.net.rms.confluxmap.server.ServerConfig;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Game-channel settings which remain available when the HTTP map is disabled. */
public final class ServerConfigControl {
    private static final Gson JSON = new Gson();
    public static final List<String> WEB_SETTINGS = List.of(
        "sharePlayers", "allowPlayerSearch", "allowWaypointSearch", "showWaypointImages",
        "waypointImageMode", "enableChat", "showGameChat", "allowWebChat", "defaultMode"
    );

    public static final List<String> SERVER_SETTINGS = List.of(
        "shareChunkLoadState", "allowBiomeMap", "allowStructureSearch", "allowEntityRadar",
        "allowNonOperatorSharedWaypointManagement", "maxTilesPerRequest", "minRequestIntervalMs",
        "maxSharedWaypointsPerPlayer"
    );

    private ServerConfigControl() {}

    public enum Actor {
        OWNER, OPERATOR, PLAYER;

        /** Both IDs come from the server session, never from the request. */
        public static Actor of(UUID integratedOwner, UUID sender, boolean operator) {
            if (integratedOwner != null && integratedOwner.equals(sender)) return OWNER;
            return operator ? OPERATOR : PLAYER;
        }

        private String denial(ServerConfig config) {
            if (this == OWNER) return null;
            if (this != OPERATOR) return "not_operator";
            if (!config.enabled) return "disabled";
            return config.webMap.allowOperatorClientConfig ? null : "operator_disabled";
        }
    }

    public static boolean handle(
        byte[] payload, ServerConfig config, boolean operator, BooleanSupplier save,
        Runnable settingsChanged, Consumer<byte[]> reply
    ) {
        return handle(payload, config, operator ? Actor.OPERATOR : Actor.PLAYER, save, settingsChanged, reply);
    }

    public static boolean handle(
        byte[] payload, ServerConfig config, Actor actor, BooleanSupplier save,
        Runnable settingsChanged, Consumer<byte[]> reply
    ) {
        final JsonObject request;
        final String type;
        try {
            request = JSON.fromJson(new String(payload, StandardCharsets.UTF_8), JsonObject.class);
            type = request.get("type").getAsString();
        } catch (RuntimeException malformed) {
            return false;
        }
        if (!type.equals("admin-status") && !type.equals("admin-set")) return false;
        final String denial = actor.denial(config);
        final boolean allowed = denial == null;
        if (type.equals("admin-set")) {
            String message = "Forbidden";
            if (allowed) {
                try {
                    message = update(config, field(request, "key").getAsString(),
                        field(request, "value").getAsString(), save, settingsChanged);
                } catch (IllegalArgumentException | IllegalStateException invalid) {
                    message = "Invalid setting";
                }
            }
            final JsonObject result = new JsonObject();
            result.addProperty("type", "admin-result");
            result.addProperty("message", message);
            reply.accept(encode(result));
        }
        final JsonObject status = new JsonObject();
        status.addProperty("type", "admin-status");
        status.addProperty("allowed", allowed);
        if (allowed) {
            for (String key : WEB_SETTINGS) status.addProperty(key, value(config.webMap, key));
            for (String key : SERVER_SETTINGS) status.addProperty(key, value(config, key));
            status.addProperty("maxSharedWaypointsPerWorld", config.maxSharedWaypointsPerWorld);
        } else {
            status.addProperty("reason", denial);
        }
        reply.accept(encode(status));
        return true;
    }

    private static JsonElement field(JsonObject request, String name) {
        final JsonElement element = request.get(name);
        if (element == null) throw new IllegalArgumentException("Missing field " + name);
        return element;
    }

    private static String update(ServerConfig config, String key, String next,
                                 BooleanSupplier save, Runnable settingsChanged) {
        final String previous = value(config, key);
        if (previous == null) return "Unknown setting";
        if (previous.equals(next)) return "Saved";
        set(config, key, next);
        if (!save.getAsBoolean()) {
            set(config, key, previous);
            return "Save failed";
        }
        settingsChanged.run();
        return "Saved";
    }

    private static String value(final ServerConfig config, final String key) {
        return switch (key) {
            case "shareChunkLoadState" -> Boolean.toString(config.shareChunkLoadState);
            case "allowBiomeMap" -> Boolean.toString(config.allowBiomeMap);
            case "allowStructureSearch" -> Boolean.toString(config.allowStructureSearch);
            case "allowEntityRadar" -> Boolean.toString(config.allowEntityRadar);
            case "allowNonOperatorSharedWaypointManagement" ->
                Boolean.toString(config.allowNonOperatorSharedWaypointManagement);
            case "maxTilesPerRequest" -> Integer.toString(config.maxTilesPerRequest);
            case "minRequestIntervalMs" -> Integer.toString(config.minRequestIntervalMs);
            case "maxSharedWaypointsPerPlayer" -> Integer.toString(config.maxSharedWaypointsPerPlayer);
            default -> value(config.webMap, key);
        };
    }

    private static void set(final ServerConfig config, final String key, final String value) {
        switch (key) {
            case "shareChunkLoadState" -> config.shareChunkLoadState = booleanValue(value);
            case "allowBiomeMap" -> config.allowBiomeMap = booleanValue(value);
            case "allowStructureSearch" -> config.allowStructureSearch = booleanValue(value);
            case "allowEntityRadar" -> config.allowEntityRadar = booleanValue(value);
            case "allowNonOperatorSharedWaypointManagement" ->
                config.allowNonOperatorSharedWaypointManagement = booleanValue(value);
            case "maxTilesPerRequest" -> config.maxTilesPerRequest = boundedInt(value, 1, 255);
            case "minRequestIntervalMs" -> config.minRequestIntervalMs = boundedInt(value, 0, 60_000);
            case "maxSharedWaypointsPerPlayer" -> config.maxSharedWaypointsPerPlayer =
                boundedInt(value, 1, config.maxSharedWaypointsPerWorld);
            default -> set(config.webMap, key, value);
        }
    }

    private static int boundedInt(final String value, final int min, final int max) {
        final int number = Integer.parseInt(value);
        if (number < min || number > max) throw new IllegalArgumentException();
        return number;
    }

    private static boolean booleanValue(final String value) {
        if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException();
        return Boolean.parseBoolean(value);
    }

    private static byte[] encode(JsonObject object) {
        return JSON.toJson(object).getBytes(StandardCharsets.UTF_8);
    }

    static String value(WebMapConfig cfg, String key) {
        return switch (key) {
            case "defaultMode" -> cfg.defaultMode.name();
            case "sharePlayers" -> Boolean.toString(cfg.sharePlayers);
            case "allowPlayerSearch" -> Boolean.toString(cfg.allowPlayerSearch);
            case "allowWaypointSearch" -> Boolean.toString(cfg.allowWaypointSearch);
            case "showWaypointImages" -> Boolean.toString(cfg.showWaypointImages);
            case "waypointImageMode" -> cfg.waypointImageMode.name();
            case "enableChat" -> Boolean.toString(cfg.enableChat);
            case "showGameChat" -> Boolean.toString(cfg.showGameChat);
            case "allowWebChat" -> Boolean.toString(cfg.allowWebChat);
            default -> null;
        };
    }

    static void set(WebMapConfig cfg, String key, String value) {
        if (key.equals("defaultMode")) {
            cfg.defaultMode = WebMapConfig.DefaultMode.valueOf(value);
            return;
        }
        if (key.equals("waypointImageMode")) {
            cfg.waypointImageMode = WebMapConfig.ImageMode.valueOf(value);
            return;
        }
        final boolean b = booleanValue(value);
        switch (key) {
            case "sharePlayers" -> cfg.sharePlayers = b;
            case "allowPlayerSearch" -> cfg.allowPlayerSearch = b;
            case "allowWaypointSearch" -> cfg.allowWaypointSearch = b;
            case "showWaypointImages" -> cfg.showWaypointImages = b;
            case "enableChat" -> cfg.enableChat = b;
            case "showGameChat" -> cfg.showGameChat = b;
            case "allowWebChat" -> cfg.allowWebChat = b;
            default -> throw new IllegalArgumentException();
        }
    }

}
