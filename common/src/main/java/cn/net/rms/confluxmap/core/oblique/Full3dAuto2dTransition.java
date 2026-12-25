package cn.net.rms.confluxmap.core.oblique;

/**
 * Pure-Java hysteresis and smooth animation controller for automatic far-view transitions between
 * Full-3D free-orbit rendering and the top-down 2D tile pyramid.
 *
 * <p>When zoomed out past {@link #DEFAULT_ENTER_2D_BPP} ({@code 8.0} blocks/pixel), the controller
 * smoothly tilts the free-orbit pitch up toward top-down ({@code 89°}), rotates yaw along the
 * shortest angular path back to North ({@code 0°}), warms up the 2D tile layer underneath, and
 * cross-fades the 3D offscreen render out so the crisp 2D tile pyramid takes over with zero pop.
 * Zooming back in to {@link #DEFAULT_EXIT_2D_BPP} ({@code 6.0} blocks/pixel) reverses the animation
 * and restores the user's exact saved 3D pitch and yaw.
 */
public final class Full3dAuto2dTransition {
    /** Zoom threshold (blocks/pixel) at or above which Full 3D transitions into 2D. */
    public static final double DEFAULT_ENTER_2D_BPP = 8.0;
    /** Lower hysteresis threshold (blocks/pixel) at or below which 2D transitions back to Full 3D. */
    public static final double DEFAULT_EXIT_2D_BPP = 6.0;
    /** Total duration of one full 3D <-> 2D tilt and cross-fade animation, in nanoseconds. */
    public static final long DEFAULT_DURATION_NANOS = 320_000_000L;
    /** Maximum single-frame time step so frame hitches never teleport the transition. */
    private static final long MAX_DT_NANOS = 100_000_000L;
    /** Top-down pitch reached before cross-fading completely into 2D. */
    public static final double TARGET_2D_PITCH_DEG = FreeOrbitCamera.MAX_PITCH_DEG;
    /** Blend progress where 3D alpha cross-fade begins (after tilt/yaw mostly align). */
    private static final double FADE_START_BLEND = 0.35;

    private final double enter2dBpp;
    private final double exit2dBpp;
    private final long durationNanos;

    private boolean initialized;
    private boolean auto2dTarget;
    private double blend;
    private long lastUpdateNanos;

    public Full3dAuto2dTransition() {
        this(DEFAULT_ENTER_2D_BPP, DEFAULT_EXIT_2D_BPP, DEFAULT_DURATION_NANOS);
    }

    public Full3dAuto2dTransition(
        final double enter2dBpp,
        final double exit2dBpp,
        final long durationNanos
    ) {
        if (!Double.isFinite(enter2dBpp) || !Double.isFinite(exit2dBpp)
            || exit2dBpp <= 0.0 || enter2dBpp <= exit2dBpp) {
            throw new IllegalArgumentException(
                "Thresholds must satisfy 0 < exit2dBpp < enter2dBpp: "
                    + exit2dBpp + ", " + enter2dBpp
            );
        }
        if (durationNanos <= 0L) {
            throw new IllegalArgumentException("durationNanos must be positive: " + durationNanos);
        }
        this.enter2dBpp = enter2dBpp;
        this.exit2dBpp = exit2dBpp;
        this.durationNanos = durationNanos;
    }

    public double enter2dBpp() {
        return enter2dBpp;
    }

    public double exit2dBpp() {
        return exit2dBpp;
    }

    /** Resets all state immediately (called when Full 3D or oblique mode is deactivated). */
    public void reset() {
        initialized = false;
        auto2dTarget = false;
        blend = 0.0;
        lastUpdateNanos = 0L;
    }

    /**
     * Advances the hysteresis and animation state for the current frame.
     *
     * @param full3dEligible true when Full 3D GPU mode is active and not disabled/overridden
     * @param blocksPerPixel current map zoom scale in blocks per GUI pixel
     * @param nowNanos       monotonic clock timestamp (e.g. {@link System#nanoTime()})
     */
    public void update(
        final boolean full3dEligible,
        final double blocksPerPixel,
        final long nowNanos
    ) {
        if (!full3dEligible || !Double.isFinite(blocksPerPixel) || blocksPerPixel <= 0.0) {
            reset();
            return;
        }
        if (!initialized) {
            initialized = true;
            lastUpdateNanos = nowNanos;
            auto2dTarget = blocksPerPixel >= enter2dBpp;
            blend = auto2dTarget ? 1.0 : 0.0;
            return;
        }
        if (!auto2dTarget && blocksPerPixel >= enter2dBpp) {
            auto2dTarget = true;
        } else if (auto2dTarget && blocksPerPixel <= exit2dBpp) {
            auto2dTarget = false;
        }
        final long rawDt = Math.max(0L, nowNanos - lastUpdateNanos);
        lastUpdateNanos = nowNanos;
        final long dt = Math.min(rawDt, MAX_DT_NANOS);
        final double step = dt / (double) durationNanos;
        if (auto2dTarget) {
            blend = Math.min(1.0, blend + step);
        } else {
            blend = Math.max(0.0, blend - step);
        }
    }

    /** Current raw blend progress in {@code [0, 1]} ({@code 0} = Full 3D, {@code 1} = pure Auto-2D). */
    public double blend() {
        return blend;
    }

    /** True when hysteresis target is currently the 2D plane. */
    public boolean isAuto2dTarget() {
        return auto2dTarget;
    }

    /** True when fully settled in 2D mode (3D rendering should be skipped and workers paused). */
    public boolean isFully2d() {
        return blend >= 1.0 - 1e-6;
    }

    /** True when a 3D <-> 2D tilt/cross-fade animation is actively in progress. */
    public boolean isTransitioning() {
        return blend > 1e-6 && blend < 1.0 - 1e-6;
    }

    /** True when the 2D tile layer should be drawn (warming up during transition and settled in 2D). */
    public boolean shouldDraw2dTiles() {
        return blend > 1e-6;
    }

    /** True when the Full-3D GPU pass should run this frame (pure 3D or cross-fading). */
    public boolean shouldDraw3d() {
        return blend < 1.0 - 1e-6;
    }

    /** Opacity in {@code [0, 1]} used to composite the 3D offscreen render over the 2D tile layer. */
    public float threeDOpacity() {
        if (blend <= FADE_START_BLEND) {
            return 1.0f;
        }
        if (blend >= 1.0) {
            return 0.0f;
        }
        final double t = (blend - FADE_START_BLEND) / (1.0 - FADE_START_BLEND);
        return (float) (1.0 - smoothstep(t));
    }

    /** Effective camera pitch in degrees, smoothly interpolated toward top-down during transition. */
    public double effectivePitchDeg(final double userPitchDeg) {
        if (blend <= 0.0) {
            return userPitchDeg;
        }
        final double eased = smoothstep(blend);
        return FreeOrbitCamera.clampPitchDeg(
            userPitchDeg + (TARGET_2D_PITCH_DEG - userPitchDeg) * eased
        );
    }

    /**
     * Effective camera yaw in degrees, smoothly rotating along the shortest angular arc to North
     * ({@code 0°}) during transition so the 3D render aligns seamlessly with North-up 2D tiles.
     */
    public double effectiveYawDeg(final double userYawDeg) {
        final double normalized = FreeOrbitCamera.normalizeYawDeg(userYawDeg);
        if (blend <= 0.0) {
            return normalized;
        }
        final double deltaToNorth = shortestAngleDeltaDeg(normalized, 0.0);
        final double eased = smoothstep(blend);
        return FreeOrbitCamera.normalizeYawDeg(normalized + deltaToNorth * eased);
    }

    /** Signed shortest angular difference {@code to - from} in {@code (-180, 180]} degrees. */
    public static double shortestAngleDeltaDeg(final double fromDeg, final double toDeg) {
        double diff = (toDeg - fromDeg) % 360.0;
        if (diff > 180.0) {
            diff -= 360.0;
        } else if (diff <= -180.0) {
            diff += 360.0;
        }
        return diff;
    }

    private static double smoothstep(final double x) {
        final double t = Math.max(0.0, Math.min(1.0, x));
        return t * t * (3.0 - 2.0 * t);
    }
}
