package cn.net.rms.confluxmap.server.web;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Per-player and global 1-second packet rate limiter for the {@code confluxmap:webmap_v1}
 * channel. Owned at the companion level so rate limiting remains active even when the
 * HTTP web-map backend is disabled and only live server configuration packets are handled.
 */
public final class WebMapPacketRateLimiter {
    public static final int MAX_PACKETS_PER_PLAYER_PER_SECOND = 64;
    public static final int MAX_PACKETS_GLOBAL_PER_SECOND = 1024;
    private static final long STALE_WINDOW_SECONDS = 60L;

    private final LongSupplier clockSeconds;
    private final Map<UUID, long[]> playerWindows = new HashMap<>();
    private long currentWindow = Long.MIN_VALUE;
    private int globalCount;

    public WebMapPacketRateLimiter() {
        this(() -> System.nanoTime() / 1_000_000_000L);
    }

    WebMapPacketRateLimiter(final LongSupplier clockSeconds) {
        this.clockSeconds = Objects.requireNonNull(clockSeconds, "clockSeconds");
    }

    public synchronized boolean allow(final UUID playerId) {
        if (playerId == null) {
            return false;
        }
        final long now = clockSeconds.getAsLong();
        if (currentWindow != now) {
            currentWindow = now;
            globalCount = 0;
            playerWindows.entrySet().removeIf(entry -> now - entry.getValue()[0] > STALE_WINDOW_SECONDS);
        }
        if (globalCount >= MAX_PACKETS_GLOBAL_PER_SECOND) {
            return false;
        }
        final long[] window = playerWindows.computeIfAbsent(playerId, ignored -> new long[] {now, 0L});
        if (window[0] != now) {
            window[0] = now;
            window[1] = 0L;
        }
        if (window[1] >= MAX_PACKETS_PER_PLAYER_PER_SECOND) {
            return false;
        }
        window[1]++;
        globalCount++;
        return true;
    }

    public synchronized void disconnect(final UUID playerId) {
        if (playerId != null) {
            playerWindows.remove(playerId);
        }
    }

    public synchronized void clear() {
        playerWindows.clear();
        globalCount = 0;
        currentWindow = Long.MIN_VALUE;
    }
}
