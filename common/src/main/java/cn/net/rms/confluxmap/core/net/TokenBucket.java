package cn.net.rms.confluxmap.core.net;

/** Monotonic-time token bucket used for per-player bandwidth budgets. */
public final class TokenBucket {
    private long capacity;
    private double refillPerNanosecond;
    private long tokens;
    private long lastNanos;

    public TokenBucket(final long capacity, final long refillPerSecond) {
        this(capacity, refillPerSecond, System.nanoTime());
    }

    public TokenBucket(final long capacity, final long refillPerSecond, final long nowNanos) {
        if (capacity <= 0 || refillPerSecond <= 0) {
            throw new IllegalArgumentException("token bucket rates must be positive");
        }
        this.capacity = capacity;
        this.refillPerNanosecond = (double) refillPerSecond / 1_000_000_000d;
        this.tokens = capacity;
        this.lastNanos = nowNanos;
    }

    /** Keep existing credit, without granting another burst on each configuration change. */
    public synchronized void resize(final long capacity, final long rate, final long nowNanos) {
        if (capacity <= 0 || rate <= 0) throw new IllegalArgumentException("token bucket rates must be positive");
        refill(nowNanos);
        this.capacity = capacity;
        refillPerNanosecond = (double) rate / 1_000_000_000d;
        tokens = Math.min(capacity, tokens);
        lastNanos = Math.max(lastNanos, nowNanos);
    }

    public synchronized boolean tryConsume(final long amount) {
        return tryConsume(amount, System.nanoTime());
    }

    public synchronized boolean tryConsume(final long amount, final long nowNanos) {
        if (amount < 0 || amount > capacity) {
            return false;
        }
        refill(nowNanos);
        if (tokens < amount) {
            return false;
        }
        tokens -= amount;
        return true;
    }

    public synchronized long available(final long nowNanos) {
        refill(nowNanos);
        return tokens;
    }

    private void refill(final long nowNanos) {
        if (nowNanos <= lastNanos) {
            return;
        }
        final long elapsed = nowNanos - lastNanos;
        final long refill = (long) (elapsed * refillPerNanosecond);
        if (refill > 0) {
            tokens = Math.min(capacity, tokens + refill);
            lastNanos = nowNanos;
        }
    }
}
