package cn.net.rms.confluxmap.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.MapInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapRegionInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapRegionSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapViewReqC2S;
import cn.net.rms.confluxmap.core.net.Message;
import cn.net.rms.confluxmap.core.net.SummaryCodec;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import cn.net.rms.confluxmap.server.MessageSender;
import cn.net.rms.confluxmap.server.ServerConfig;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class PaperCorrectionAckTest {
    @TempDir
    Path temporary;

    @Test
    void partiallyRejectedRegionRequestDoesNotAcknowledgeRejectedRegionInvalidation()
        throws Exception {
        final PaperWorldDirectory worlds = directory(temporary);
        final PaperWorldDirectory.Entry world = worlds.at(0);
        final UUID player = new UUID(41L, 41L);
        final List<Message> sent = new ArrayList<>();
        final MessageSender sender = sender(sent);
        try (PaperCorrectionService service = service(worlds)) {
            assertTrue(service.subscribeRegions(
                player,
                new MapRegionSyncSubscribeC2S(0, 0, true, 0, 31, 0, 0),
                sender
            ));
            service.putLive(world, 0, 0, SummaryCodec.Chunk.empty());
            service.putLive(world, 16, 0, SummaryCodec.Chunk.empty());

            service.requestRegions(
                player,
                new MapRegionViewReqC2S(
                    1, 0, 0, List.of(
                        new MapRegionViewReqC2S.RegionReq(
                            new ChunkRegionSlice(0, 0, 0, 0, 15, 15), Long.MIN_VALUE
                        ),
                        new MapRegionViewReqC2S.RegionReq(
                            new ChunkRegionSlice(1, 0, 0, 0, 15, 15), Long.MIN_VALUE
                        )
                    )
                ),
                64, true, sender
            );
            sent.clear();
            service.tick();

            final MapRegionInvalidateS2C invalidation = sent.stream()
                .filter(MapRegionInvalidateS2C.class::isInstance)
                .map(MapRegionInvalidateS2C.class::cast)
                .findFirst()
                .orElse(null);
            assertNotNull(
                invalidation,
                "a rejected region must keep its pending invalidation after the partial enqueue"
            );
            assertEquals(
                List.of(new MapRegionInvalidateS2C.Region(1, 0)),
                invalidation.regions()
            );
        }
    }

    @Test
    void partiallyRejectedTileRequestDoesNotAcknowledgeRejectedTileInvalidation()
        throws Exception {
        final PaperWorldDirectory worlds = directory(temporary);
        final PaperWorldDirectory.Entry world = worlds.at(0);
        final UUID player = new UUID(42L, 42L);
        final List<Message> sent = new ArrayList<>();
        final MessageSender sender = sender(sent);
        try (PaperCorrectionService service = service(worlds)) {
            assertTrue(service.subscribe(
                player,
                new MapSyncSubscribeC2S(0, 0, true, 0, 1, 0, 0),
                sender
            ));
            service.putLive(world, 0, 0, SummaryCodec.Chunk.empty());
            service.putLive(world, 16, 0, SummaryCodec.Chunk.empty());

            service.requestTiles(
                player,
                new MapViewReqC2S(
                    1, 0, 0, List.of(
                        new MapViewReqC2S.TileReq(0, 0, Long.MIN_VALUE),
                        new MapViewReqC2S.TileReq(1, 0, Long.MIN_VALUE)
                    )
                ),
                64, true, sender
            );
            sent.clear();
            service.tick();

            final MapInvalidateS2C invalidation = sent.stream()
                .filter(MapInvalidateS2C.class::isInstance)
                .map(MapInvalidateS2C.class::cast)
                .findFirst()
                .orElse(null);
            assertNotNull(
                invalidation,
                "a rejected tile must keep its pending invalidation after the partial enqueue"
            );
            assertTrue(invalidation.tiles().contains(new MapInvalidateS2C.Tile(1, 0)));
        }
    }

    private static PaperCorrectionService service(final PaperWorldDirectory worlds) {
        final ServerConfig config = new ServerConfig();
        config.minRequestIntervalMs = 0;
        config.maxBytesPerSecondPerPlayer = 100_000_000;
        config.maxPendingTilesPerPlayer = 1;
        return new PaperCorrectionService(
            config,
            worlds,
            "1.21.1",
            1L,
            ignored -> null,
            new PaperMapColors(Map.of()),
            LoggerFactory.getLogger(PaperCorrectionAckTest.class)
        );
    }

    private static MessageSender sender(final List<Message> sent) {
        return new MessageSender() {
            @Override
            public void send(final Message message) {
                sent.add(message);
            }

            @Override
            public void sendEncoded(final Message message, final byte[] payload) {
                sent.add(message);
            }
        };
    }

    private static PaperWorldDirectory directory(final Path root) throws Exception {
        Files.createDirectories(root.resolve("region"));
        final World world = (World) Proxy.newProxyInstance(
            World.class.getClassLoader(),
            new Class<?>[] {World.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getKey" -> NamespacedKey.minecraft("overworld");
                case "getWorldFolder" -> root.toFile();
                case "getEnvironment" -> World.Environment.NORMAL;
                case "getWorldType" -> WorldType.NORMAL;
                case "getGenerator" -> null;
                case "toString" -> "PaperCorrectionAckTestWorld";
                default -> defaultValue(method.getReturnType());
            }
        );
        final PaperWorldDirectory worlds = new PaperWorldDirectory();
        worlds.add(world);
        return worlds;
    }

    private static Object defaultValue(final Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0F;
        }
        if (type == double.class) {
            return 0D;
        }
        return null;
    }
}
