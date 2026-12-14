package cn.net.rms.confluxmap.server.web;

import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointProto;
import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
import cn.net.rms.confluxmap.server.ServerConfig;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** The game settings page and the server's write allowlist share these definitions.
 * The original wire keys stay stable. Collisions use the qualified webMap key. */
public record ServerSetting(String key, Kind kind, int min, int max, List<String> choices,
                            Function<ServerConfig, ?> read, BiConsumer<ServerConfig, String> write) {
    public enum Kind { BOOLEAN, INT, CHOICE, TEXT }
    public record Group(String label, boolean web, List<ServerSetting> settings) {}

    public static final List<Group> GROUPS = List.of(
        new Group("server_controls", false, List.of(
            toggle("enabled", c -> c.enabled, (c, v) -> c.enabled = v),
            toggle("fullSyncEnabled", c -> c.fullSyncEnabled, (c, v) -> c.fullSyncEnabled = v),
            toggle("shareSeed", c -> c.shareSeed, (c, v) -> c.shareSeed = v)
        )),
        new Group("server_map", false, List.of(
            toggle("allowMinimap", c -> c.allowMinimap, (c, v) -> c.allowMinimap = v),
            toggle("allowWorldMap", c -> c.allowWorldMap, (c, v) -> c.allowWorldMap = v),
            toggle("allowWaypoints", c -> c.allowWaypoints, (c, v) -> c.allowWaypoints = v),
            toggle("allowPrediction", c -> c.allowPrediction, (c, v) -> c.allowPrediction = v),
            toggle("allowBiomeMap", c -> c.allowBiomeMap, (c, v) -> c.allowBiomeMap = v),
            toggle("allowStructureSearch", c -> c.allowStructureSearch, (c, v) -> c.allowStructureSearch = v),
            toggle("allowEntityRadar", c -> c.allowEntityRadar, (c, v) -> c.allowEntityRadar = v),
            toggle("shareChunkLoadState", c -> c.shareChunkLoadState, (c, v) -> c.shareChunkLoadState = v),
            text("restrictionMessage", Proto.MAX_UTF8_BYTES, c -> c.restrictionMessage, (c, v) -> c.restrictionMessage = v)
        )),
        new Group("server_web", true, List.of(
            toggle("allowRelief", c -> c.webMap.allowRelief, (c, v) -> c.webMap.allowRelief = v),
            choice("defaultMode", WebMapConfig.DefaultMode.class,
                c -> c.webMap.defaultMode, (c, v) -> c.webMap.defaultMode = v),
            toggle("sharePlayers", c -> c.webMap.sharePlayers, (c, v) -> c.webMap.sharePlayers = v),
            toggle("allowPlayerSearch", c -> c.webMap.allowPlayerSearch, (c, v) -> c.webMap.allowPlayerSearch = v),
            toggle("allowWaypointSearch", c -> c.webMap.allowWaypointSearch, (c, v) -> c.webMap.allowWaypointSearch = v),
            toggle("showWaypointImages", c -> c.webMap.showWaypointImages, (c, v) -> c.webMap.showWaypointImages = v),
            choice("waypointImageMode", WebMapConfig.ImageMode.class,
                c -> c.webMap.waypointImageMode, (c, v) -> c.webMap.waypointImageMode = v),
            toggle("enableChat", c -> c.webMap.enableChat, (c, v) -> c.webMap.enableChat = v),
            toggle("showGameChat", c -> c.webMap.showGameChat, (c, v) -> c.webMap.showGameChat = v),
            toggle("allowWebChat", c -> c.webMap.allowWebChat, (c, v) -> c.webMap.allowWebChat = v)
        )),
        new Group("server_sync", false, List.of(
            number("maxTilesPerRequest", 1, 255,
                c -> c.maxTilesPerRequest, (c, v) -> c.maxTilesPerRequest = v),
            number("minRequestIntervalMs", 0, 60_000,
                c -> c.minRequestIntervalMs, (c, v) -> c.minRequestIntervalMs = v),
            number("maxPendingTilesPerPlayer", 1, 1024,
                c -> c.maxPendingTilesPerPlayer, (c, v) -> c.maxPendingTilesPerPlayer = v),
            number("maxBytesPerSecondPerPlayer", 1024, 1 << 20,
                c -> c.maxBytesPerSecondPerPlayer, (c, v) -> c.maxBytesPerSecondPerPlayer = v),
            number("maxChunkSummariesPerSecond", 1, 60_000,
                c -> c.maxChunkSummariesPerSecond, (c, v) -> c.maxChunkSummariesPerSecond = v)
        )),
        new Group("server_waypoints", false, List.of(
            toggle("allowNonOperatorSharedWaypointManagement", c -> c.allowNonOperatorSharedWaypointManagement, (c, v) -> c.allowNonOperatorSharedWaypointManagement = v),
            number("maxSharedWaypointsPerPlayer", 1, SharedWaypointProto.MAX_SNAPSHOT_WAYPOINTS,
                c -> c.maxSharedWaypointsPerPlayer, (c, v) -> c.maxSharedWaypointsPerPlayer = v)
        )),
        new Group("server_restart", false, List.of(
            toggle("shareCorrections", c -> c.shareCorrections, (c, v) -> c.shareCorrections = v),
            toggle("shareWaypoints", c -> c.shareWaypoints, (c, v) -> c.shareWaypoints = v),
            number("maxSharedWaypointsPerWorld", 1, SharedWaypointProto.MAX_SNAPSHOT_WAYPOINTS,
                c -> c.maxSharedWaypointsPerWorld, (c, v) -> c.maxSharedWaypointsPerWorld = v),
            number("sharedWaypointMutationsPerMinute", 1, 6_000,
                c -> c.sharedWaypointMutationsPerMinute, (c, v) -> c.sharedWaypointMutationsPerMinute = v),
            choice("predictionBackend", PredictionBackend.class,
                c -> c.predictionBackend, (c, v) -> c.predictionBackend = v),
            toggle("checkForUpdates", c -> c.checkForUpdates, (c, v) -> c.checkForUpdates = v)
        )),
        new Group("server_web_restart", true, List.of(
            toggle("webMap.enabled", c -> c.webMap.enabled, (c, v) -> c.webMap.enabled = v),
            text("serverDisplayName", 80, c -> c.webMap.serverDisplayName, (c, v) -> c.webMap.serverDisplayName = v),
            text("title", 128, c -> c.webMap.title, (c, v) -> c.webMap.title = v),
            number("maxConnections", 1, 256,
                c -> c.webMap.maxConnections, (c, v) -> c.webMap.maxConnections = v),
            number("maxBytesPerSecondPerAddress", 1024, 1 << 20,
                c -> c.webMap.maxBytesPerSecondPerAddress, (c, v) -> c.webMap.maxBytesPerSecondPerAddress = v),
            number("webMap.minRequestIntervalMs", 0, 60_000,
                c -> c.webMap.minRequestIntervalMs, (c, v) -> c.webMap.minRequestIntervalMs = v)
        ))
    );

    public boolean requiresConfirmation() {
        return key.equals("enabled") || key.equals("fullSyncEnabled") || key.equals("shareSeed");
    }

    public static ServerSetting find(String key) {
        for (Group group : GROUPS) {
            for (ServerSetting setting : group.settings()) {
                if (setting.key.equals(key)) return setting;
            }
        }
        return null;
    }

    String value(ServerConfig config) {
        return read.apply(config).toString();
    }

    private static ServerSetting toggle(String key, Function<ServerConfig, Boolean> get,
                                        BiConsumer<ServerConfig, Boolean> set) {
        return new ServerSetting(key, Kind.BOOLEAN, 0, 0, List.of(), get, (config, value) -> {
            if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException(key);
            set.accept(config, Boolean.parseBoolean(value));
        });
    }

    private static ServerSetting number(String key, int min, int max, Function<ServerConfig, Integer> get,
                                        BiConsumer<ServerConfig, Integer> set) {
        return new ServerSetting(key, Kind.INT, min, max, List.of(), get, (config, value) -> {
            int n = Integer.parseInt(value);
            if (n < min || n > max
                || (key.equals("maxSharedWaypointsPerPlayer") && n > config.maxSharedWaypointsPerWorld)
                || (key.equals("maxSharedWaypointsPerWorld") && n < config.maxSharedWaypointsPerPlayer)) {
                throw new IllegalArgumentException(key);
            }
            set.accept(config, n);
        });
    }

    private static <T extends Enum<T>> ServerSetting choice(String key, Class<T> type,
            Function<ServerConfig, T> get, BiConsumer<ServerConfig, T> set) {
        return new ServerSetting(key, Kind.CHOICE, 0, 0,
            Arrays.stream(type.getEnumConstants()).map(Enum::name).toList(),
            get, (config, value) -> set.accept(config, Enum.valueOf(type, value)));
    }

    private static ServerSetting text(String key, int max, Function<ServerConfig, String> get,
                                      BiConsumer<ServerConfig, String> set) {
        return new ServerSetting(key, Kind.TEXT, 0, max, List.of(), get, set);
    }

    public boolean validText(String value) {
        if (value.codePoints().anyMatch(Character::isISOControl)) return false;
        if (key.equals("restrictionMessage")) return value.getBytes(StandardCharsets.UTF_8).length <= max;
        return value.codePointCount(0, value.length()) <= max && (!key.equals("title") || !value.isBlank());
    }
}
