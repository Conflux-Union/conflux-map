package cn.net.rms.confluxmap.server.web;

import static org.junit.jupiter.api.Assertions.*;

import cn.net.rms.confluxmap.server.ServerConfig;
import cn.net.rms.confluxmap.server.ServerConfigIo;
import cn.net.rms.confluxmap.server.web.ServerConfigControl.Actor;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ServerConfigControlTest {
    private static final String STATUS = "{\"type\":\"admin-status\"}";
    private static final String SET_WEB = """
        {"type":"admin-set","key":"sharePlayers","value":true}
        """;
    private final UUID owner = UUID.randomUUID();
    private final UUID guest = UUID.randomUUID();
    private int applied;

    @TempDir Path directory;

    private ServerConfigIo io() {
        return new ServerConfigIo(directory.resolve("server.json"), LogManager.getLogger());
    }

    private List<JsonObject> request(ServerConfig config, Actor actor, String payload) {
        List<JsonObject> replies = new ArrayList<>();
        assertTrue(ServerConfigControl.handle(payload.getBytes(StandardCharsets.UTF_8), config, actor,
            () -> io().saveAtomically(config), () -> applied++,
            bytes -> replies.add(JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject())));
        return replies;
    }

    @Test
    void singleplayerWithoutCheatsCanReadAndPersistBothGroupsWithoutHttp() {
        ServerConfig config = io().load();
        config.webMap.enabled = false;
        config.webMap.allowOperatorClientConfig = false;
        Actor host = Actor.of(owner, owner, false);
        JsonObject status = request(config, host, STATUS).get(0);
        assertTrue(status.get("allowed").getAsBoolean());
        ServerConfigControl.SERVER_SETTINGS.forEach(key -> assertTrue(status.has(key), key));
        ServerConfigControl.WEB_SETTINGS.forEach(key -> assertTrue(status.has(key), key));
        assertFalse(status.has("gatewayToken"));

        assertEquals("Saved", request(config, host, SET_WEB).get(0).get("message").getAsString());
        var replies = request(config, host, """
            {"type":"admin-set","key":"shareChunkLoadState","value":"true"}
            """);
        assertTrue(replies.get(1).get("shareChunkLoadState").getAsBoolean());
        assertEquals(2, applied);
        ServerConfig reloaded = io().load();
        assertTrue(reloaded.shareChunkLoadState);
        assertTrue(reloaded.webMap.sharePlayers);
        assertFalse(reloaded.webMap.enabled);
        assertFalse(reloaded.webMap.allowOperatorClientConfig);
    }

    @Test
    void lanGuestCannotClaimHostAndDoesNotReceiveSettings() {
        ServerConfig config = io().load(true);
        Actor visitor = Actor.of(owner, guest, false);
        var replies = request(config, visitor, """
            {"type":"admin-set","key":"sharePlayers","value":true,"owner":true,"operator":true}
            """);
        assertEquals("Forbidden", replies.get(0).get("message").getAsString());
        JsonObject denied = replies.get(1);
        assertEquals("not_operator", denied.get("reason").getAsString());
        assertFalse(denied.has("sharePlayers"));
        assertFalse(denied.has("shareChunkLoadState"));
        assertFalse(config.webMap.sharePlayers);
        assertEquals(0, applied);
        assertEquals(Actor.PLAYER, Actor.of(null, null, false));
    }

    @Test
    void freshDedicatedServerAcceptsOperatorsButRechecksAccessOnWrite() {
        ServerConfig config = io().load(true);
        Actor op = Actor.of(null, guest, true);
        assertTrue(request(config, op, STATUS).get(0).get("allowed").getAsBoolean());
        assertEquals("Forbidden", request(config, Actor.of(null, guest, false), SET_WEB)
            .get(0).get("message").getAsString());
        assertFalse(config.webMap.sharePlayers);
        assertEquals("Saved", request(config, op, SET_WEB).get(0).get("message").getAsString());
        assertTrue(io().load(true).webMap.sharePlayers);
        assertEquals(1, applied);
    }

    @Test
    void fileOnlySettingsNeverReachTheClientAndCannotBeWritten() {
        ServerConfig config = io().load(true);
        Actor host = Actor.of(owner, owner, false);
        config.webMap.bindAddress = "private-host";
        var status = request(config, host, STATUS).get(0);
        assertFalse(status.toString().contains("private-host"));
        for (String key : List.of("enabled", "shareSeed", "fullSyncEnabled", "bindAddress", "port",
                "allowOperatorClientConfig", "sharedGateway", "allowInsecureRemote", "favicon", "gatewayToken")) {
            assertFalse(status.has(key), key);
            for (String path : List.of(key, "webMap." + key)) {
                if (path.equals("webMap.enabled")) continue;
                assertNull(ServerSetting.find(path), path);
                assertEquals("Unknown setting", change(config, host, path, "true"));
            }
        }
        assertEquals(0, applied);
    }

    private String change(ServerConfig config, Actor actor, String key, String value) {
        JsonObject data = new JsonObject();
        data.addProperty("type", "admin-set");
        data.addProperty("key", key);
        data.addProperty("value", value);
        return request(config, actor, data.toString()).get(0).get("message").getAsString();
    }

    @Test
    void reliefIsOptInAndGameAndWebLimitsPersistIndependently() {
        ServerConfig config = io().load(true);
        Actor op = Actor.of(null, guest, true);
        assertFalse(config.webMap.allowRelief);
        assertEquals("Forbidden", change(config, Actor.PLAYER, "allowRelief", "true"));
        assertEquals("Saved", change(config, op, "allowRelief", "true"));
        assertEquals("Saved", change(config, op, "minRequestIntervalMs", "123"));
        assertEquals("Saved", change(config, op, "webMap.minRequestIntervalMs", "456"));
        assertEquals("Saved", change(config, op, "webMap.enabled", "false"));
        assertEquals("Saved", change(config, op, "serverDisplayName", " 测试地图 "));
        assertEquals("Saved", change(config, op, "restrictionMessage", "地图维护中"));
        assertEquals("Invalid setting", change(config, op, "restrictionMessage", "测".repeat(86)));
        assertEquals("Invalid setting", change(config, op, "maxSharedWaypointsPerWorld", "1"));
        assertEquals("Invalid setting", change(config, op, "title", "   "));
        assertEquals("Invalid setting", change(config, op, "webMap.minRequestIntervalMs", "-1"));
        assertEquals("Invalid setting", change(config, op, "predictionBackend", "invalid"));
        assertEquals("Invalid setting", change(config, op, "allowRelief", "yes"));
        ServerConfig saved = io().load(true);
        assertTrue(saved.enabled);
        assertFalse(saved.webMap.enabled);
        assertTrue(saved.webMap.allowRelief);
        assertEquals(123, saved.minRequestIntervalMs);
        assertEquals(456, saved.webMap.minRequestIntervalMs);
        assertEquals("测试地图", saved.webMap.serverDisplayName);
        assertEquals("地图维护中", saved.restrictionMessage);
        assertEquals("Saved", change(saved, op, "restrictionMessage", ""));
        assertEquals("", io().load(true).restrictionMessage);
    }

    @Test
    void everyEditableFieldCanBeReadWrittenAndReloaded() {
        ServerConfig config = io().load();
        Actor host = Actor.of(owner, owner, false);
        var visited = new java.util.HashSet<String>();
        for (var group : ServerSetting.GROUPS) {
            for (var setting : group.settings()) {
                String key = setting.key();
                assertTrue(visited.add(key), key);
                String before = request(config, host, STATUS).get(0).get(key).getAsString();
                String next = switch (setting.kind()) {
                    case BOOLEAN -> Boolean.toString(!Boolean.parseBoolean(before));
                    case TEXT -> "测试";
                    case CHOICE -> setting.choices().stream().filter(v -> !v.equals(before)).findFirst().orElseThrow();
                    case INT -> Integer.toString(Integer.parseInt(before) == setting.min()
                        ? setting.min() + 1 : Integer.parseInt(before) - 1);
                };
                assertEquals("Saved", change(config, host, key, next), key);
                config = io().load();
                assertEquals(next, request(config, host, STATUS).get(0).get(key).getAsString(), key);
            }
        }
        assertEquals(38, visited.size());
        assertEquals(38, applied);
    }

    @Test
    void existingOptOutAndDisabledServerAreRespectedForRemoteOperators() {
        ServerConfig config = io().load(true);
        config.webMap.allowOperatorClientConfig = false;
        assertTrue(io().saveAtomically(config));
        ServerConfig reloaded = io().load(true);
        Actor op = Actor.of(null, guest, true);
        assertEquals("operator_disabled", request(reloaded, op, SET_WEB).get(1).get("reason").getAsString());
        reloaded.enabled = false;
        reloaded.webMap.allowOperatorClientConfig = true;
        assertEquals("disabled", request(reloaded, op, SET_WEB).get(1).get("reason").getAsString());
        assertFalse(reloaded.webMap.sharePlayers);
        assertEquals(0, applied);
        assertEquals("Saved", request(reloaded, Actor.of(owner, owner, false), SET_WEB)
            .get(0).get("message").getAsString());
        assertFalse(io().load().enabled);
    }
}
