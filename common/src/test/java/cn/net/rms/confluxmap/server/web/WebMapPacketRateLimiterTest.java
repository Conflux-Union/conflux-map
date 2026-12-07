package cn.net.rms.confluxmap.server.web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

final class WebMapPacketRateLimiterTest {
    @Test
    void enforcesPerPlayerLimitAndResetsEachSecond() {
        final AtomicLong clockSeconds = new AtomicLong(100L);
        final WebMapPacketRateLimiter limiter = new WebMapPacketRateLimiter(clockSeconds::get);
        final UUID player = UUID.randomUUID();
        final UUID other = UUID.randomUUID();

        for (int i = 0; i < WebMapPacketRateLimiter.MAX_PACKETS_PER_PLAYER_PER_SECOND; i++) {
            assertTrue(limiter.allow(player));
        }
        assertFalse(limiter.allow(player));
        // Another player is still allowed within the same second.
        assertTrue(limiter.allow(other));

        clockSeconds.incrementAndGet();
        assertTrue(limiter.allow(player));
    }

    @Test
    void enforcesGlobalLimitAcrossPlayersAndClearsOnDisconnect() {
        final AtomicLong clockSeconds = new AtomicLong(500L);
        final WebMapPacketRateLimiter limiter = new WebMapPacketRateLimiter(clockSeconds::get);
        final int players = WebMapPacketRateLimiter.MAX_PACKETS_GLOBAL_PER_SECOND
            / WebMapPacketRateLimiter.MAX_PACKETS_PER_PLAYER_PER_SECOND;

        for (int p = 0; p < players; p++) {
            final UUID player = UUID.randomUUID();
            for (int i = 0; i < WebMapPacketRateLimiter.MAX_PACKETS_PER_PLAYER_PER_SECOND; i++) {
                assertTrue(limiter.allow(player));
            }
        }
        assertFalse(limiter.allow(UUID.randomUUID()));

        limiter.clear();
        final UUID fresh = UUID.randomUUID();
        assertTrue(limiter.allow(fresh));
        limiter.disconnect(fresh);
        assertTrue(limiter.allow(fresh));
    }
}
