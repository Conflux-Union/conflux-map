package cn.net.rms.confluxmap.server.web;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.MapRegionInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapRegionSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapPatchS2C;
import cn.net.rms.confluxmap.core.net.MapViewReqC2S;
import cn.net.rms.confluxmap.core.net.MsgCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.predict.WorldPreset;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class WebMapServerTest {
    @TempDir
    Path configDirectory;

    @Test
    void customTitleIsEscapedAndChangesTheHomepageEtag() throws Exception {
        final WebMapConfig config = WebMapConfig.loopbackEphemeral();
        config.title = "Conflux Map Test <script>&\"'";
        final String customEtag;
        try (WebMapServer server = WebMapServer.start(config, new FakeBackend(), configDirectory)) {
            final HttpResponse<String> response = client().send(
                HttpRequest.newBuilder(server.uri("/")).GET().build(), HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("<title>Conflux Map Test &lt;script&gt;&amp;&quot;&#39;</title>"));
            assertFalse(response.body().contains("<script>&"));
            customEtag = response.headers().firstValue("etag").orElseThrow();
            final HttpResponse<String> index = client().send(
                HttpRequest.newBuilder(server.uri("/index.html")).GET().build(), HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(response.body(), index.body());
            config.title = "Updated <title>";
            server.applySettings(config);
            final HttpResponse<String> live = client().send(
                HttpRequest.newBuilder(server.uri("/")).header("If-None-Match", customEtag).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, live.statusCode());
            assertTrue(live.body().contains("<title>Updated &lt;title&gt;</title>"));
            assertFalse(customEtag.equals(live.headers().firstValue("etag").orElseThrow()));
        }
        try (WebMapServer server = WebMapServer.start(WebMapConfig.loopbackEphemeral(), new FakeBackend())) {
            final HttpResponse<String> response = client().send(
                HttpRequest.newBuilder(server.uri("/")).GET().build(), HttpResponse.BodyHandlers.ofString()
            );
            assertTrue(response.body().contains("<title>Conflux Map</title>"));
            assertFalse(customEtag.equals(response.headers().firstValue("etag").orElseThrow()));
        }
    }

    @Test
    void resizingWhileConnectedDoesNotReclaimExistingSlots() {
        var slots = new WebMapServer.ConnectionLimit(2);
        assertTrue(slots.tryAcquire(2));
        slots.resize(1);
        assertFalse(slots.tryAcquire());
        slots.release();
        assertFalse(slots.tryAcquire());
        slots.release();
        assertTrue(slots.tryAcquire());
        slots.resize(3);
        assertTrue(slots.tryAcquire(2));
        assertFalse(slots.tryAcquire());
    }

    @Test
    void servesPngBesideConfigWithShortCachingAndConditionalRequests() throws Exception {
        final byte[] png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aWQ0AAAAASUVORK5CYII="
        );
        Files.write(configDirectory.resolve("favicon.png"), png);
        final WebMapConfig config = WebMapConfig.loopbackEphemeral();
        config.favicon = "favicon.png";
        try (WebMapServer server = WebMapServer.start(config, new FakeBackend(), configDirectory)) {
            final HttpResponse<byte[]> icon = client().send(
                HttpRequest.newBuilder(server.uri("/favicon.ico")).GET().build(), HttpResponse.BodyHandlers.ofByteArray()
            );
            assertEquals(200, icon.statusCode());
            assertEquals("image/png", icon.headers().firstValue("content-type").orElseThrow());
            assertEquals("public, max-age=300", icon.headers().firstValue("cache-control").orElseThrow());
            assertArrayEquals(png, icon.body());
            final HttpResponse<String> page = client().send(
                HttpRequest.newBuilder(server.uri("/")).GET().build(), HttpResponse.BodyHandlers.ofString()
            );
            assertTrue(page.body().contains("<link rel=\"icon\" href=\"/favicon.ico\" type=\"image/png\">"));
            final HttpResponse<byte[]> unchanged = client().send(
                HttpRequest.newBuilder(server.uri("/favicon.ico"))
                    .header("If-None-Match", icon.headers().firstValue("etag").orElseThrow()).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            assertEquals(304, unchanged.statusCode());
        }
    }

    @Test
    void missingIconDoesNotPreventServingTheMap() throws Exception {
        final WebMapConfig config = WebMapConfig.loopbackEphemeral();
        config.favicon = "missing.png";
        try (WebMapServer server = WebMapServer.start(config, new FakeBackend(), configDirectory)) {
            final HttpResponse<String> page = client().send(
                HttpRequest.newBuilder(server.uri("/")).GET().build(), HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, page.statusCode());
            assertFalse(page.body().contains("rel=\"icon\""));
        }
    }

    @Test
    void predictionManifestExposesTheExplicitlySharedSeedAsAString() throws Exception {
        final FakeBackend backend = new FakeBackend();
        try (WebMapServer server = WebMapServer.start(WebMapConfig.loopbackEphemeral(), backend)) {
            final HttpResponse<String> response = client().send(
                HttpRequest.newBuilder(server.uri("/api/v1/manifest")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );

            assertEquals(200, response.statusCode());
            assertEquals("application/json; charset=utf-8", response.headers().firstValue("content-type").orElseThrow());
            assertTrue(response.body().contains("\"worldId\":\"world-7\""));
            assertTrue(response.body().contains("\"predictionAvailable\":true"));
            assertTrue(response.body().contains("\"seed\":\"123456789\""));
            assertTrue(response.body().contains("\"predictionBiomes\":["));
            assertTrue(response.body().contains("\"id\":1,\"kind\":\"LAND\""));
        }
    }

    @Test
    void defaultPlayerAvatarsAreServedAsSvgImages() throws Exception {
        try (WebMapServer server = WebMapServer.start(
            WebMapConfig.loopbackEphemeral(), new FakeBackend()
        )) {
            for (final String name : List.of("steve", "alex")) {
                final HttpResponse<String> response = client().send(
                    HttpRequest.newBuilder(server.uri("/default-" + name + ".svg"))
                        .GET().build(),
                    HttpResponse.BodyHandlers.ofString()
                );

                assertEquals(200, response.statusCode());
                assertEquals(
                    "image/svg+xml",
                    response.headers().firstValue("content-type").orElseThrow()
                );
                assertTrue(response.body().contains("<svg"));
            }
        }
    }

    @Test
    void servesBundledCubiomesPredictorAsWebAssembly() throws Exception {
        try (WebMapServer server = WebMapServer.start(
            WebMapConfig.loopbackEphemeral(), new FakeBackend()
        )) {
            final HttpResponse<byte[]> response = client().send(
                HttpRequest.newBuilder(server.uri("/predictor.wasm")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );

            assertEquals(200, response.statusCode());
            assertEquals("application/wasm", response.headers().firstValue("content-type").orElseThrow());
            assertTrue(response.body().length > 8);
            assertEquals(0x00, response.body()[0]);
            assertEquals(0x61, response.body()[1]);
            assertEquals(0x73, response.body()[2]);
            assertEquals(0x6d, response.body()[3]);
        }
    }

    @Test
    void compressesTheBundledPredictorForBrowsers() throws Exception {
        try (WebMapServer server = WebMapServer.start(
            WebMapConfig.loopbackEphemeral(), new FakeBackend()
        )) {
            final HttpResponse<byte[]> response = client().send(
                HttpRequest.newBuilder(server.uri("/predictor.wasm"))
                    .header("Accept-Encoding", "gzip, deflate").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );

            assertEquals(200, response.statusCode());
            assertEquals("gzip", response.headers().firstValue("content-encoding").orElseThrow());
            assertEquals("Accept-Encoding", response.headers().firstValue("vary").orElseThrow());
            assertEquals(0x1f, response.body()[0] & 0xff);
            assertEquals(0x8b, response.body()[1] & 0xff);
        }
    }

    @Test
    void servesTheBundledMapApplication() throws Exception {
        try (WebMapServer server = WebMapServer.start(
            WebMapConfig.loopbackEphemeral(), new FakeBackend()
        )) {
            final HttpResponse<String> response = client().send(
                HttpRequest.newBuilder(server.uri("/")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );

            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("<main id=\"map\""));
            assertTrue(response.body().contains("<option value=\"all\""));
            assertTrue(response.body().contains("<option value=\"generated\""));
            assertFalse(response.body().contains("value=\"authoritative\""));
            final String contentSecurityPolicy = response.headers()
                .firstValue("content-security-policy").orElseThrow();
            assertTrue(contentSecurityPolicy.contains("'wasm-unsafe-eval'"));
            assertFalse(contentSecurityPolicy.contains("'unsafe-eval'"));
            final String etag = response.headers().firstValue("etag").orElseThrow();
            final HttpResponse<String> unchanged = client().send(
                HttpRequest.newBuilder(server.uri("/"))
                    .header("If-None-Match", etag).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(304, unchanged.statusCode());
        }
    }

    @Test
    void legacyHttpRegionEndpointRequiresWebSocket() throws Exception {
        final FakeBackend backend = new FakeBackend();
        final MapRegionViewReqC2S request = new MapRegionViewReqC2S(
            91,
            0,
            2,
            List.of(new MapRegionViewReqC2S.RegionReq(
                new ChunkRegionSlice(-3, 4, 1, 2, 5, 7),
                Long.MIN_VALUE
            ))
        );
        final byte[] encodedRequest = MsgCodec.encode(request);

        try (WebMapServer server = WebMapServer.start(WebMapConfig.loopbackEphemeral(), backend)) {
            final HttpResponse<byte[]> response = client().send(
                HttpRequest.newBuilder(server.uri("/api/v1/regions"))
                    .header("content-type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(encodedRequest))
                    .build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );

            assertEquals(410, response.statusCode());
            assertTrue(new String(response.body(), java.nio.charset.StandardCharsets.UTF_8)
                .contains("websocket"));
            assertEquals(null, backend.tileRequest.get());
        }
    }

    @Test
    void webSocketReusesTileMapSyncCodecAndReturnsBinaryPatchFrames() throws Exception {
        final FakeBackend backend = new FakeBackend();
        final MapViewReqC2S request = new MapViewReqC2S(
            92,
            0,
            2,
            List.of(new MapViewReqC2S.TileReq(-3, 4, Long.MIN_VALUE))
        );
        final CompletableFuture<byte[]> responseFrame = new CompletableFuture<>();

        try (WebMapServer server = WebMapServer.start(WebMapConfig.loopbackEphemeral(), backend)) {
            final URI webSocketUri = URI.create(server.uri("/api/v1/map").toString().replaceFirst("^http", "ws"));
            final WebSocket socket = client().newWebSocketBuilder()
                .header("Origin", server.uri("").toString())
                .connectTimeout(Duration.ofSeconds(2))
                .buildAsync(webSocketUri, new BinaryListener(responseFrame))
                .get(2, TimeUnit.SECONDS);
            socket.sendBinary(ByteBuffer.wrap(MsgCodec.encode(request)), true)
                .get(2, TimeUnit.SECONDS);

            final MapPatchS2C patch = (MapPatchS2C) MsgCodec.decode(
                responseFrame.get(2, TimeUnit.SECONDS)
            );
            assertEquals(request, backend.tileRequest.get());
            assertEquals(92, patch.reqId());
            assertEquals(-3, patch.tileX());
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void webSocketSubscriptionStreamsRegionInvalidations() throws Exception {
        final FakeBackend backend = new FakeBackend();
        final MapRegionSyncSubscribeC2S subscription = new MapRegionSyncSubscribeC2S(
            0, 1, true, -32, 31, -16, 47
        );
        final CompletableFuture<byte[]> responseFrame = new CompletableFuture<>();

        try (WebMapServer server = WebMapServer.start(WebMapConfig.loopbackEphemeral(), backend)) {
            final URI webSocketUri = URI.create(server.uri("/api/v1/map").toString().replaceFirst("^http", "ws"));
            final WebSocket socket = client().newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .buildAsync(webSocketUri, new BinaryListener(responseFrame))
                .get(2, TimeUnit.SECONDS);
            socket.sendBinary(ByteBuffer.wrap(MsgCodec.encode(subscription)), true)
                .get(2, TimeUnit.SECONDS);

            final MapRegionInvalidateS2C invalidation = (MapRegionInvalidateS2C) MsgCodec.decode(
                responseFrame.get(2, TimeUnit.SECONDS)
            );
            assertEquals(subscription, backend.subscription.get());
            assertEquals(List.of(new MapRegionInvalidateS2C.Region(-2, 1)), invalidation.regions());
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void webSocketRejectsBrowserConnectionsFromAnotherOrigin() throws Exception {
        try (WebMapServer server = WebMapServer.start(
            WebMapConfig.loopbackEphemeral(), new FakeBackend()
        )) {
            final URI webSocketUri = URI.create(
                server.uri("/api/v1/map").toString().replaceFirst("^http", "ws")
            );

            final ExecutionException failure = assertThrows(ExecutionException.class, () ->
                client().newWebSocketBuilder()
                    .header("Origin", "https://attacker.invalid")
                    .buildAsync(webSocketUri, new WebSocket.Listener() { })
                    .get(2, TimeUnit.SECONDS)
            );
            final WebSocketHandshakeException handshake = assertInstanceOf(
                WebSocketHandshakeException.class, failure.getCause()
            );
            assertEquals(403, handshake.getResponse().statusCode());
        }
    }

    @Test
    void openMapSocketDoesNotStarveNormalRequests() throws Exception {
        try (WebMapServer server = WebMapServer.start(
            WebMapConfig.loopbackEphemeral(), new FakeBackend()
        )) {
            final URI webSocketUri = URI.create(server.uri("/api/v1/map").toString().replaceFirst("^http", "ws"));
            final WebSocket socket = client().newWebSocketBuilder()
                .buildAsync(webSocketUri, new WebSocket.Listener() { })
                .get(2, TimeUnit.SECONDS);
            final HttpResponse<String> manifest = client().send(
                HttpRequest.newBuilder(server.uri("/api/v1/manifest"))
                    .timeout(Duration.ofSeconds(1)).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, manifest.statusCode());
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void adminSettingsReachTheOpenWebSocketWithoutReconnect() throws Exception {
        final var config = new cn.net.rms.confluxmap.server.ServerConfig();
        config.webMap = WebMapConfig.loopbackEphemeral();
        config.webMap.sharePlayers = true;
        final var backend = new FakeBackend();
        backend.features = new WebMapFeatures(config.webMap, configDirectory, id -> false,
            () -> true, Runnable::run, message -> {});
        backend.features.setPresentation(backend.manifest());
        final var initial = new CompletableFuture<String>();
        final var updated = new CompletableFuture<String>();
        try (var server = WebMapServer.start(config.webMap, backend)) {
            final URI ws = URI.create(server.uri("/api/v1/map").toString().replaceFirst("^http", "ws"));
            final WebSocket socket = client().newWebSocketBuilder()
                .header("Origin", "http://" + ws.getRawAuthority())
                .buildAsync(ws, new WebSocket.Listener() {
                    private final StringBuilder text = new StringBuilder();

                    @Override
                    public CompletionStage<?> onText(WebSocket socket, CharSequence part, boolean last) {
                        text.append(part);
                        if (last) {
                            String frame = text.toString();
                            text.setLength(0);
                            if (frame.contains("\"type\":\"web-policy\"")) {
                                initial.complete(frame);
                                if (frame.contains("\"title\":\"New title\"") &&
                                    frame.contains("\"allowPlayerSearch\":true")) updated.complete(frame);
                            }
                        }
                        socket.request(1);
                        return null;
                    }
                }).get(5, TimeUnit.SECONDS);
            try {
                assertTrue(initial.get(5, TimeUnit.SECONDS).contains("\"allowPlayerSearch\":false"));
                for (String field : List.of("\"key\":\"title\",\"value\":\"New title\"",
                        "\"key\":\"allowPlayerSearch\",\"value\":true")) {
                    byte[] command = ("{\"type\":\"admin-set\"," + field + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    assertTrue(ServerConfigControl.handleLive(command, config, ServerConfigControl.Actor.OWNER,
                        key -> true, key -> {
                            server.applySettings(config.webMap);
                            backend.features.settingsChanged();
                        }, ignored -> {}));
                }
                assertFalse(updated.get(5, TimeUnit.SECONDS).contains("123456789"));
                assertFalse(socket.isInputClosed());
            } finally {
                socket.abort();
            }
        }
    }

    @Test
    void sharedGatewayRoutesHttpAndRealWebSocketsToTheSelectedInstance() throws Exception {
        final WebMapConfig config = WebMapConfig.loopbackEphemeral();
        try (ServerSocket available = new ServerSocket(0)) {
            config.port = available.getLocalPort();
        }
        final FakeBackend first = new FakeBackend();
        final FakeBackend second = new FakeBackend();
        second.gameMode = "CREATIVE";
        final String query = "?serverId=" + second.instanceId;
        final MapViewReqC2S request = new MapViewReqC2S(
            93, 0, 2, List.of(new MapViewReqC2S.TileReq(-3, 4, Long.MIN_VALUE))
        );
        final CompletableFuture<byte[]> response = new CompletableFuture<>();
        final HttpClient client = client();

        try (
            WebMapServer gateway = WebMapServer.startShared(config, first, configDirectory);
            WebMapServer follower = WebMapServer.startShared(config, second, configDirectory)
        ) {
            final HttpResponse<String> servers = client.send(
                HttpRequest.newBuilder(gateway.uri("/api/v1/servers")).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, servers.statusCode());
            assertTrue(servers.body().contains(first.instanceId.toString()));
            assertTrue(servers.body().contains("\"id\":\"" + second.instanceId
                + "\",\"name\":\"Test server\",\"gameMode\":\"CREATIVE\""));
            assertTrue(servers.body().contains("\"id\":\"" + first.instanceId + "\",\"name\":\"Test server\"}"));
            final HttpResponse<String> manifest = client.send(
                HttpRequest.newBuilder(gateway.uri("/api/v1/manifest" + query)).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, manifest.statusCode());
            assertTrue(manifest.body().contains(second.instanceId.toString()));
            assertFalse(manifest.body().contains(first.instanceId.toString()));

            config.title = "Gateway <live>";
            follower.applySettings(config);
            var homepage = client.send(HttpRequest.newBuilder(gateway.uri("/" + query)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertTrue(homepage.body().contains("<title>Gateway &lt;live&gt;</title>"));

            final URI ws = URI.create(gateway.uri("/api/v1/map" + query).toString().replaceFirst("^http", "ws"));
            final WebSocket socket = client.newWebSocketBuilder()
                .header("Origin", "http://" + ws.getRawAuthority())
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(ws, new BinaryListener(response))
                .get(5, TimeUnit.SECONDS);
            try {
                socket.sendBinary(ByteBuffer.wrap(MsgCodec.encode(request)), true).get(5, TimeUnit.SECONDS);
                final MapPatchS2C patch = assertInstanceOf(
                    MapPatchS2C.class, MsgCodec.decode(response.get(5, TimeUnit.SECONDS))
                );
                assertEquals(request.reqId(), patch.reqId());
                assertEquals(request, second.tileRequest.get());
                assertEquals(null, first.tileRequest.get());
            } finally {
                socket.abort();
            }
        }
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    private static final class BinaryListener implements WebSocket.Listener {
        private final CompletableFuture<byte[]> response;

        BinaryListener(final CompletableFuture<byte[]> response) {
            this.response = response;
        }

        @Override
        public void onOpen(final WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(
            final WebSocket webSocket,
            final ByteBuffer data,
            final boolean last
        ) {
            final byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            response.complete(bytes);
            webSocket.request(1);
            return null;
        }
    }

    private static final class FakeBackend implements WebMapBackend {
        private String gameMode;
        private WebMapFeatures features;

        @Override
        public WebMapFeatures features() {
            return features;
        }

        @Override
        public String defaultGameMode() {
            return gameMode;
        }

        final UUID instanceId = UUID.randomUUID();
        final AtomicReference<MapViewReqC2S> tileRequest = new AtomicReference<>();
        final AtomicReference<MapRegionSyncSubscribeC2S> subscription = new AtomicReference<>();

        @Override
        public WebMapManifest manifest() {
            return new WebMapManifest(
                "world-7",
                "1.21.8",
                123456789L,
                29,
                List.of(new WebMapManifest.Dimension(
                    0,
                    "minecraft:overworld",
                    "overworld",
                    true,
                    WorldPreset.DEFAULT
                )),
                WebMapManifest.Limits.DEFAULT,
                new WebMapManifest.Presentation(
                    instanceId.toString(), "Test server", WebMapConfig.DefaultMode.AUTO, false, true
                )
            );
        }

        @Override
        public void requestTiles(
            final UUID clientId,
            final MapViewReqC2S requested,
            final int requestBytes,
            final Consumer<byte[]> response
        ) {
            tileRequest.set(requested);
            final MapViewReqC2S.TileReq tile = requested.tiles().get(0);
            final MapPatchS2C patch = new MapPatchS2C(
                requested.reqId(), requested.dimIndex(), requested.lod(),
                tile.tileX(), tile.tileZ(), Proto.PATCH_MODE_UNAVAILABLE, 0L,
                new byte[Proto.PATCH_PRESENCE_BYTES], new byte[0]
            );
            try {
                response.accept(MsgCodec.encode(patch));
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void subscribeRegions(
            final UUID clientId,
            final MapRegionSyncSubscribeC2S request,
            final Consumer<byte[]> response
        ) {
            subscription.set(request);
            try {
                response.accept(MsgCodec.encode(new MapRegionInvalidateS2C(
                    request.dimIndex(), request.lod(),
                    List.of(new MapRegionInvalidateS2C.Region(-2, 1))
                )));
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
