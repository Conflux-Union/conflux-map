package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.MapPatchS2C;
import cn.net.rms.confluxmap.core.net.Message;
import cn.net.rms.confluxmap.core.net.Proto;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlayerCorrectionChannelTest {
    @Test
    void requestRateLimitIsPerPlayer() {
        final ServerConfig config = config(8, 1 << 20, 250);
        final PlayerCorrectionChannel<Integer> alice =
            new PlayerCorrectionChannel<>(config, Runnable::run);
        final PlayerCorrectionChannel<Integer> bob =
            new PlayerCorrectionChannel<>(config, Runnable::run);

        assertTrue(alice.budget.beginRequest(1_000_000_000L));
        assertFalse(alice.budget.beginRequest(1_000_000_000L + 249_000_000L));
        assertTrue(
            bob.budget.beginRequest(1_000_000_000L),
            "one player's throttling must not consume another player's request quota"
        );
        assertTrue(alice.budget.beginRequest(1_000_000_000L + 250_000_000L));
    }

    @Test
    void queueQuotaOverflowAndDeduplicationArePerPlayer() {
        final ServerConfig config = config(2, 1 << 20, 0);
        final PlayerCorrectionChannel<Integer> alice =
            new PlayerCorrectionChannel<>(config, Runnable::run);
        final PlayerCorrectionChannel<Integer> bob =
            new PlayerCorrectionChannel<>(config, Runnable::run);
        assertTrue(alice.tiles.enqueue(0, () -> response(0, 1L, 8)));
        assertTrue(alice.tiles.enqueue(1, () -> response(1, 1L, 8)));
        assertFalse(alice.tiles.enqueue(2, () -> response(2, 1L, 8)));
        assertTrue(
            bob.tiles.enqueue(3, () -> response(3, 1L, 8)),
            "another player still has their own queue quota"
        );
        assertTrue(
            alice.tiles.enqueue(0, () -> response(0, 2L, 8)),
            "a same-key resubmit replaces the slot in place even at capacity"
        );
        assertEquals(2, alice.tiles.size());

        final List<MapPatchS2C> sent = new ArrayList<>();
        alice.sender = collecting(sent);
        alice.drainTiles(System.nanoTime());
        assertEquals(List.of(0, 1), sent.stream().map(MapPatchS2C::tileX).toList());
        assertEquals(2L, sent.get(0).tileRevision(), "newest request generation wins");
        assertEquals(0, alice.tiles.size());
        assertEquals(1, bob.tiles.size(), "draining one player leaves other queues intact");
    }

    @Test
    void byteBudgetIsPerPlayer() {
        final int bodyBytes = 200_000;
        final int patchBytes = response(0, 1L, bodyBytes).payload().length;
        final ServerConfig config = config(8, 2 * patchBytes + 10, 0);
        final PlayerCorrectionChannel<Integer> alice =
            new PlayerCorrectionChannel<>(config, Runnable::run);
        final PlayerCorrectionChannel<Integer> bob =
            new PlayerCorrectionChannel<>(config, Runnable::run);
        final long t0 = System.nanoTime();
        for (int tile = 0; tile < 3; tile++) {
            final int tileX = tile;
            assertTrue(alice.tiles.enqueue(tile, () -> response(tileX, 1L, bodyBytes)));
            assertTrue(bob.tiles.enqueue(tile, () -> response(tileX, 1L, bodyBytes)));
        }
        final List<MapPatchS2C> aliceSent = new ArrayList<>();
        final List<MapPatchS2C> bobSent = new ArrayList<>();
        alice.sender = collecting(aliceSent);
        bob.sender = collecting(bobSent);

        alice.drainTiles(t0);
        bob.drainTiles(t0);
        assertEquals(2, aliceSent.size());
        assertEquals(2, bobSent.size(), "each player gets an independent token bucket");
        assertEquals(1, alice.tiles.size());
        assertEquals(1, bob.tiles.size());

        alice.drainTiles(t0 + 1_000_000_000L);
        assertEquals(3, aliceSent.size(), "alice's budget refills on her own timeline");
        assertEquals(2, bobSent.size());
        assertEquals(1, bob.tiles.size(), "bob's remaining tile still waits for his budget");

        bob.drainTiles(t0 + 1_000_000_000L);
        assertEquals(3, bobSent.size());
        assertEquals(0, bob.tiles.size());
    }

    @Test
    void clearingTilesCancelsDeliveredWorkAndMissingSenderIsANoOp() {
        final ServerConfig config = config(4, 1 << 20, 0);
        final PlayerCorrectionChannel<Integer> channel =
            new PlayerCorrectionChannel<>(config, Runnable::run);
        assertTrue(channel.tiles.enqueue(0, () -> response(0, 1L, 8)));
        assertTrue(channel.tiles.enqueue(1, () -> response(1, 1L, 8)));

        channel.tiles.clear();
        final List<MapPatchS2C> sent = new ArrayList<>();
        channel.sender = collecting(sent);
        channel.drainTiles(System.nanoTime());
        assertTrue(sent.isEmpty(), "cleared requests must not be delivered");

        channel.sender = null;
        assertTrue(channel.tiles.enqueue(2, () -> response(2, 1L, 8)));
        channel.drainTiles(System.nanoTime());
        assertEquals(1, channel.tiles.size(), "without a sender work stays queued");
        channel.drainTiles(System.nanoTime());
        assertEquals(1, channel.tiles.size());
    }

    @Test
    void deliveryPerformanceIsTrackedPerChannel() {
        final ServerConfig config = config(4, 1 << 20, 0);
        final PlayerCorrectionChannel<Integer> alice =
            new PlayerCorrectionChannel<>(config, Runnable::run);
        final PlayerCorrectionChannel<Integer> bob =
            new PlayerCorrectionChannel<>(config, Runnable::run);
        alice.sender = collecting(new ArrayList<>());
        bob.sender = collecting(new ArrayList<>());
        assertTrue(alice.tiles.enqueue(0, () -> response(0, 1L, 8)));
        assertTrue(bob.tiles.enqueue(1, () -> response(1, 1L, 8)));

        alice.drainTiles(System.nanoTime());

        assertEquals(1, alice.performanceSnapshots().size());
        assertTrue(bob.performanceSnapshots().isEmpty());
    }

    private static ServerConfig config(
        final int maxPendingTiles, final int bytesPerSecond, final int intervalMs
    ) {
        final ServerConfig config = new ServerConfig();
        config.maxPendingTilesPerPlayer = maxPendingTiles;
        config.maxBytesPerSecondPerPlayer = bytesPerSecond;
        config.minRequestIntervalMs = intervalMs;
        return config;
    }

    private static MessageSender collecting(final List<MapPatchS2C> sent) {
        return new MessageSender() {
            @Override
            public void send(final Message message) {
                record(message);
            }

            @Override
            public void sendEncoded(final Message message, final byte[] payload) {
                record(message);
            }

            private void record(final Message message) {
                if (message instanceof MapPatchS2C patch) {
                    sent.add(patch);
                }
            }
        };
    }

    private static EncodedResponse response(
        final int tileX, final long revision, final int bodyBytes
    ) {
        final MapPatchS2C patch = new MapPatchS2C(
            1, 0, 0, tileX, 0,
            Proto.PATCH_MODE_ABSOLUTE, revision, new byte[Proto.PATCH_PRESENCE_BYTES],
            new byte[bodyBytes]
        );
        return EncodedResponse.of(
            patch, 0, 0, tileX, 0, Proto.PATCH_MODE_ABSOLUTE, 1L, 0, 0L, 0L, 0L,
            SyncPerformanceMonitor.CumulativeWork.NONE
        );
    }
}
