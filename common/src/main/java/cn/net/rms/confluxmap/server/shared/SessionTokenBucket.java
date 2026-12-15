package cn.net.rms.confluxmap.server.shared;

/**
 * Fixed-capacity token bucket refilled at a constant per-minute rate. Time is passed in by the
 * owner, so its clock decides when tokens accrue.
 */
final class SessionTokenBucket {
    private final double capacity;
    private final double refillPerMillisecond;
    private double tokens;
    private long lastEpochMs;

    SessionTokenBucket(final int capacity, final int refillPerMinute, final long nowEpochMs) {
        this.capacity = capacity;
        refillPerMillisecond = (double) refillPerMinute / 60_000d;
        tokens = capacity;
        lastEpochMs = nowEpochMs;
    }

    boolean tryConsume(final long nowEpochMs) {
        if (nowEpochMs > lastEpochMs) {
            tokens = Math.min(capacity, tokens + (nowEpochMs - lastEpochMs) * refillPerMillisecond);
            lastEpochMs = nowEpochMs;
        }
        if (tokens < 1d) {
            return false;
        }
        tokens -= 1d;
        return true;
    }
}
