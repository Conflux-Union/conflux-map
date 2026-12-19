package cn.net.rms.confluxmap.core.oblique;

/**
 * Detects Minecraft tick acceleration (Section 5.2) to prevent daylight/shadow strobing and
 * queue head-of-line starvation when running tick-sprint / carpet tick-warp.
 *
 * <p>Combines:
 * <ol>
 *   <li>Direct {@code TickRateManager} inspection on MC {@code 1.20.3+}
 *       ({@code tickRate > 21.0f || sprinting}).</li>
 *   <li>Universal 1.5-second sliding window measuring effective client {@code dayTime} speed
 *       across all 15 MC versions ({@code > 25.0 ticks/s}, ignoring isolated one-shot
 *       {@code /time set} jumps unless acceleration sustains).</li>
 * </ol>
 * When triggered, temporarily locks lighting & shadow selection to {@code 14:00} (west 60°) and
 * automatically unlocks once normal speed holds continuously for {@value #UNLOCK_STABLE_MS} ms.
 */
public final class TickAccelerationLock {
    public static final float TICK_RATE_THRESHOLD = 21.0f;
    public static final double DAY_TIME_RATE_THRESHOLD = 25.0;
    public static final long WINDOW_MS = 1_500L;
    public static final long UNLOCK_STABLE_MS = 3_000L;
    public static final DaylightAtmosphere.HourPreset LOCKED_PRESET =
        DaylightAtmosphere.presetForHour(14);

    private static final int RING_SIZE = 16;
    private final long[] sampleTimeMs = new long[RING_SIZE];
    private final long[] sampleDayTime = new long[RING_SIZE];
    private int sampleCount;
    private int sampleHead;

    private boolean locked;
    private long normalSinceMs = -1L;
    private long lastSampleMs = -1L;

    public synchronized void reset() {
        sampleCount = 0;
        sampleHead = 0;
        locked = false;
        normalSinceMs = -1L;
        lastSampleMs = -1L;
    }

    /**
     * Records one client tick/frame observation and returns whether the 14:00 lock is active.
     *
     * @param nowMs      monotonic wall clock in milliseconds (e.g. {@code System.nanoTime() / 1_000_000L})
     * @param dayTime    client world day time in ticks
     * @param tickRate   reported server/client tick rate ({@code 20.0f} when unavailable)
     * @param sprinting  true when {@code TickRateManager} is actively sprinting ({@code 1.20.3+})
     */
    public synchronized boolean update(
        final long nowMs,
        final long dayTime,
        final float tickRate,
        final boolean sprinting
    ) {
        final boolean directAccel = sprinting || tickRate > TICK_RATE_THRESHOLD;

        // Record sliding window sample at ~100ms cadence so 16 entries span >= 1.5s cleanly
        if (lastSampleMs < 0L || nowMs - lastSampleMs >= 100L) {
            if (lastSampleMs >= 0L && nowMs < lastSampleMs) {
                reset();
            }
            sampleTimeMs[sampleHead] = nowMs;
            sampleDayTime[sampleHead] = dayTime;
            sampleHead = (sampleHead + 1) % RING_SIZE;
            if (sampleCount < RING_SIZE) {
                sampleCount++;
            }
            lastSampleMs = nowMs;
        }

        final boolean windowAccel = measureWindowAccelerated(nowMs);
        if (directAccel || windowAccel) {
            locked = true;
            normalSinceMs = -1L;
        } else if (locked) {
            if (normalSinceMs < 0L) {
                normalSinceMs = nowMs;
            } else if (nowMs - normalSinceMs >= UNLOCK_STABLE_MS) {
                locked = false;
                normalSinceMs = -1L;
            }
        }
        return locked;
    }

    public synchronized boolean isLocked() {
        return locked;
    }

    private boolean measureWindowAccelerated(final long nowMs) {
        if (sampleCount < 4) {
            return false;
        }
        // Walk from oldest to newest inside the sliding window and require sustained high speed
        // across >= 3 consecutive intervals so a single `/time set` command never false-triggers.
        final int oldestIdx = sampleCount < RING_SIZE ? 0 : sampleHead;
        int fastIntervals = 0;
        long windowStartMs = -1L;
        long windowStartDay = 0L;
        long prevMs = -1L;
        long prevDay = 0L;
        for (int i = 0; i < sampleCount; i++) {
            final int idx = (oldestIdx + i) % RING_SIZE;
            final long t = sampleTimeMs[idx];
            if (nowMs - t > WINDOW_MS) {
                continue;
            }
            final long d = sampleDayTime[idx];
            if (windowStartMs < 0L) {
                windowStartMs = t;
                windowStartDay = d;
            }
            if (prevMs >= 0L) {
                final long dtMs = t - prevMs;
                final long dd = d - prevDay;
                // Ignore huge one-shot /time set jumps (> 2000 ticks in one 100ms step) and backwards steps
                if (dtMs > 0L && dd > 0L && dd < 2000L) {
                    final double ticksPerSec = (dd * 1000.0) / dtMs;
                    if (ticksPerSec > DAY_TIME_RATE_THRESHOLD) {
                        fastIntervals++;
                    }
                }
            }
            prevMs = t;
            prevDay = d;
        }
        if (fastIntervals < 3 || windowStartMs < 0L || prevMs <= windowStartMs) {
            return false;
        }
        final long totalDt = prevMs - windowStartMs;
        final long totalDd = prevDay - windowStartDay;
        if (totalDt < 400L || totalDd <= 0L) {
            return false;
        }
        final double avgRate = (totalDd * 1000.0) / totalDt;
        return avgRate > DAY_TIME_RATE_THRESHOLD;
    }
}
