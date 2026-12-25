package cn.net.rms.confluxmap.core.oblique;

/**
 * 12-step hourly day/night lighting atmosphere mapped onto 5 symmetric 1-bit geometric
 * shadow slots, plus tick-acceleration detection locking to 14:00 (Section 5.2).
 *
 * <p>Zero custom shaders: the 256x256 base terrain tile is tinted purely via native 2D
 * Vertex Color multiplication ({@link HourPreset#baseTintRgb()}), while the decoupled
 * 128x128 {@code RGBA8} shadow/glow overlay applies soft PCF shadow, AO, {@code blockLight}
 * deduction, and warm torch/lantern/lava glow via standard {@code SRC_ALPHA} blending.
 */
public final class DaylightAtmosphere {
    public static final int SHADOW_SLOT_COUNT = 5;
    public static final int HOUR_PRESET_COUNT = 12;
    /** Tick-acceleration fallback lock preset: 14:00 (West 48°), slot index 3. */
    public static final int LOCKED_HOUR_INDEX = 7; // hour = 14:00
    public static final int LOCKED_SHADOW_SLOT = 3;

    /** Normalized world-space sun/moon direction vectors toward light source for the 5 geometric slots. */
    public record SunDirection(int slot, String label, float dx, float dy, float dz) {
    }

    /** One of the 12 two-hour visual atmosphere presets (0:00, 2:00, ..., 22:00). */
    public record HourPreset(
        int index,
        int hour24,
        String label,
        int shadowSlot,
        int baseTintRgb,
        int shadowRgb,
        float maxShadowAlpha,
        float aoStrength,
        float nightGlowStrength,
        boolean night
    ) {
    }

    private static final SunDirection[] SUN_DIRECTIONS = {
        norm(0, "08:00 (E 30°)",  0.84f, 0.49f, 0.23f),
        norm(1, "10:00 (E 48°)",  0.62f, 0.74f, 0.26f),
        norm(2, "12:00 (Top 78°)", 0.00f, 0.98f, 0.20f),
        norm(3, "14:00 (W 48°)", -0.62f, 0.74f, 0.26f),
        norm(4, "16:00 (W 30°)", -0.84f, 0.49f, 0.23f)
    };

    private static final HourPreset[] HOUR_PRESETS = {
        // 00:00 Midnight (reuses slot 2)
        new HourPreset(0,  0, "00:00 Midnight", 2, 0xFF56689A, 0xFF070B18, 0.38f, 0.30f, 1.00f, true),
        // 02:00 Deep Night (reuses slot 3)
        new HourPreset(1,  2, "02:00 Deep Night", 3, 0xFF5A6CA0, 0xFF070B1A, 0.38f, 0.30f, 0.96f, true),
        // 04:00 Pre-dawn (reuses slot 4)
        new HourPreset(2,  4, "04:00 Pre-dawn", 4, 0xFF7D8BB8, 0xFF0D1326, 0.40f, 0.30f, 0.72f, true),
        // 06:00 Sunrise (reuses slot 0 E 30° + warm peach sunrise glow)
        new HourPreset(3,  6, "06:00 Sunrise", 0, 0xFFFFD4B8, 0xFF1C1230, 0.50f, 0.32f, 0.32f, false),
        // 08:00 Morning (slot 0)
        new HourPreset(4,  8, "08:00 Morning", 0, 0xFFFFF5E8, 0xFF0C152C, 0.50f, 0.32f, 0.05f, false),
        // 10:00 Late Morning (slot 1)
        new HourPreset(5, 10, "10:00 Late Morning", 1, 0xFFFFFFFF, 0xFF0A1328, 0.50f, 0.32f, 0.00f, false),
        // 12:00 Noon (slot 2)
        new HourPreset(6, 12, "12:00 Noon", 2, 0xFFFFFFFF, 0xFF0A1326, 0.46f, 0.34f, 0.00f, false),
        // 14:00 Afternoon (slot 3 - default & tick-acceleration lock)
        new HourPreset(7, 14, "14:00 Afternoon", 3, 0xFFFFFFFF, 0xFF0A1328, 0.52f, 0.32f, 0.00f, false),
        // 16:00 Late Afternoon (slot 4)
        new HourPreset(8, 16, "16:00 Late Afternoon", 4, 0xFFFFF0DC, 0xFF121632, 0.54f, 0.32f, 0.08f, false),
        // 18:00 Sunset (reuses slot 4 W 30° + warm golden-orange sunset glow)
        new HourPreset(9, 18, "18:00 Sunset", 4, 0xFFFFBC8E, 0xFF1E1132, 0.52f, 0.32f, 0.45f, false),
        // 20:00 Dusk (reuses slot 0)
        new HourPreset(10, 20, "20:00 Dusk", 0, 0xFF7B8AB8, 0xFF0D1326, 0.40f, 0.30f, 0.78f, true),
        // 22:00 Moonlit Night (reuses slot 1)
        new HourPreset(11, 22, "22:00 Moonlit Night", 1, 0xFF5C6FA4, 0xFF080C1C, 0.38f, 0.30f, 0.96f, true)
    };

    private DaylightAtmosphere() {
    }

    private static SunDirection norm(final int slot, final String label, final float x, final float y, final float z) {
        final float inv = 1.0f / (float) Math.sqrt(x * x + y * y + z * z);
        return new SunDirection(slot, label, x * inv, y * inv, z * inv);
    }

    public static SunDirection sunDirection(final int slot) {
        return SUN_DIRECTIONS[slot];
    }

    public static HourPreset preset(final int index) {
        return HOUR_PRESETS[Math.floorMod(index, HOUR_PRESET_COUNT)];
    }

    public static HourPreset presetForHour(final int hour24) {
        return HOUR_PRESETS[Math.floorMod(hour24 / 2, HOUR_PRESET_COUNT)];
    }

    /**
     * Maps Minecraft {@code dayTime} (0 = 06:00, 6000 = 12:00, 12000 = 18:00, 18000 = 00:00)
     * to one of the 12 hourly presets.
     */
    public static HourPreset presetForDayTime(final long dayTime) {
        final long mod = Math.floorMod(dayTime, 24000L);
        final int hour24 = (int) (((mod + 6000L) % 24000L) / 1000L);
        return presetForHour(hour24);
    }

    /**
     * Sliding-window tick-acceleration detector (Section 5.2):
     * locks shadows to {@code 14:00} when either {@code TickRateManager} reports {@code tickRate > 21}
     * / {@code sprinting}, or the client {@code dayTime} advances faster than {@code 25 ticks/s}
     * over a 1.5s window; unlocks once normal speed holds stable for 3 seconds.
     */
    public static final class TickAccelerationGuard {
        private static final double RATE_THRESHOLD_TICKS_PER_SEC = 25.0;
        private static final long UNLOCK_STABLE_MILLIS = 3000L;
        private static final long MAX_NON_JUMP_DELTA_TICKS = 2000L;

        private boolean hasLastSample;
        private long lastSampleMs;
        private long lastDayTime;
        private boolean locked;
        private boolean hasNormalSince;
        private long normalSinceMs;

        public boolean update(
            final long nowMs,
            final long dayTime,
            final float reportedTickRate,
            final boolean tickSprinting
        ) {
            boolean accelerated = tickSprinting || reportedTickRate > 21.0f;
            if (!hasLastSample) {
                hasLastSample = true;
                lastSampleMs = nowMs;
                lastDayTime = dayTime;
            } else {
                final long dtMs = nowMs - lastSampleMs;
                if (dtMs < 0L) {
                    // Clock rollback: reset sample baseline and unlock timer.
                    lastSampleMs = nowMs;
                    lastDayTime = dayTime;
                    locked = accelerated;
                    hasNormalSince = false;
                    normalSinceMs = 0L;
                    return locked;
                }
                if (dtMs >= 1000L) {
                    if (!accelerated) {
                        long dTicks = dayTime - lastDayTime;
                        if (dTicks < -12_000L && dTicks >= -24_000L) {
                            // Handle 24000-tick day-cycle wrap (23999 -> 0) cleanly.
                            dTicks += 24_000L;
                        }
                        // Ignore backwards steps and huge one-shot /time set jumps.
                        if (dTicks >= 0L && dTicks < MAX_NON_JUMP_DELTA_TICKS) {
                            final double rate = dTicks * 1000.0 / dtMs;
                            if (rate > RATE_THRESHOLD_TICKS_PER_SEC) {
                                accelerated = true;
                            }
                        }
                    }
                    lastSampleMs = nowMs;
                    lastDayTime = dayTime;
                }
            }

            if (accelerated) {
                locked = true;
                hasNormalSince = false;
            } else if (locked) {
                if (!hasNormalSince) {
                    hasNormalSince = true;
                    normalSinceMs = nowMs;
                } else if (nowMs - normalSinceMs >= UNLOCK_STABLE_MILLIS) {
                    locked = false;
                    hasNormalSince = false;
                }
            }
            return locked;
        }

        public boolean isLocked() {
            return locked;
        }

        public HourPreset resolvePreset(final long dayTime) {
            return locked ? preset(LOCKED_HOUR_INDEX) : presetForDayTime(dayTime);
        }
    }
}
