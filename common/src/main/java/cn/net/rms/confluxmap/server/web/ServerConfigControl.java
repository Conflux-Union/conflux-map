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
import java.util.function.Predicate;

/** Game-channel settings which remain available when the HTTP map is disabled. */
public final class ServerConfigControl {
    private static final Gson JSON = new Gson();
    public static final List<String> WEB_SETTINGS = keys(true);
    public static final List<String> SERVER_SETTINGS = keys(false);

    private static List<String> keys(boolean web) {
        return ServerSetting.GROUPS.stream().filter(group -> group.web() == web)
            .flatMap(group -> group.settings().stream()).map(ServerSetting::key).toList();
    }

    private ServerConfigControl() {}

    public enum Actor {
        OWNER, OPERATOR, PLAYER;

        /** Both IDs come from the server session, never from the request. */
        public static Actor of(UUID integratedOwner, UUID sender, boolean operator) {
            if (integratedOwner != null && integratedOwner.equals(sender)) return OWNER;
            return operator ? OPERATOR : PLAYER;
        }

        private String denial(ServerConfig config, boolean live) {
            if (this == OWNER) return null;
            if (this != OPERATOR) return "not_operator";
            if (!config.enabled && !live) return "disabled";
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
        return handle(payload, config, actor, key -> save.getAsBoolean(), key -> settingsChanged.run(), reply);
    }

    public static boolean handle(
        byte[] payload, ServerConfig config, Actor actor, Predicate<String> save,
        Consumer<String> settingsChanged, Consumer<byte[]> reply
    ) {
        return dispatch(payload, config, actor, false, save, settingsChanged, reply);
    }

    /** Only platforms implementing the runtime transitions may expose the three master controls. */
    public static boolean handleLive(
        byte[] payload, ServerConfig config, Actor actor, Predicate<String> save,
        Consumer<String> settingsChanged, Consumer<byte[]> reply
    ) {
        return dispatch(payload, config, actor, true, save, settingsChanged, reply);
    }

    private static boolean dispatch(
        byte[] payload, ServerConfig config, Actor actor, boolean live, Predicate<String> save,
        Consumer<String> settingsChanged, Consumer<byte[]> reply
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
        final String denial = actor.denial(config, live);
        final boolean allowed = denial == null;
        if (type.equals("admin-set")) {
            String message = "Forbidden";
            if (allowed) {
                if (primitive(request, "key") && primitive(request, "value")) {
                    String key = request.get("key").getAsString();
                    if (actor == Actor.OWNER || config.enabled || key.equals("enabled")) {
                        message = update(config, key, request.get("value").getAsString(), live,
                            primitive(request, "confirmed") && request.getAsJsonPrimitive("confirmed").isBoolean()
                                && request.get("confirmed").getAsBoolean(), save, settingsChanged);
                    }
                } else {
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
            if (live) status.addProperty("liveSettings", true);
            // File-only options are absent from the wire schema in both directions.
            for (var group : ServerSetting.GROUPS) {
                for (var setting : group.settings()) {
                    if (!live && setting.requiresConfirmation()) continue;
                    if (actor != Actor.OWNER && !config.enabled && !setting.key().equals("enabled")) continue;
                    String value = setting.value(config);
                    status.addProperty(setting.key(), value.length() > 256 ? value.substring(0, 256) : value);
                }
            }
        } else {
            status.addProperty("reason", denial);
        }
        reply.accept(encode(status));
        return true;
    }

    private static boolean primitive(JsonObject request, String name) {
        final JsonElement element = request.get(name);
        return element != null && element.isJsonPrimitive();
    }

    private static String update(ServerConfig config, String key, String next,
                                 boolean live, boolean confirmed, Predicate<String> save,
                                 Consumer<String> settingsChanged) {
        final ServerSetting setting = ServerSetting.find(key);
        if (setting == null || (!live && setting.requiresConfirmation())) return "Unknown setting";
        if (setting.requiresConfirmation() && !confirmed) return "Confirmation required";
        if (setting.kind() == ServerSetting.Kind.TEXT) {
            next = next.strip();
            if (!setting.validText(next)) return "Invalid setting";
        }
        final String previous = setting.value(config);
        if (previous.equals(next)) return "Saved";
        try {
            setting.write().accept(config, next);
        } catch (IllegalArgumentException invalid) {
            return "Invalid setting";
        }
        if (!save.test(key)) {
            setting.write().accept(config, previous);
            return "Save failed";
        }
        settingsChanged.accept(key);
        return "Saved";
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
