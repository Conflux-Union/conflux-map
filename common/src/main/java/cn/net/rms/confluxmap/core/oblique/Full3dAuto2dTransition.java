package cn.net.rms.confluxmap.core.oblique;

/**
 * Pure-Java continuous zoom-coupled controller for automatic far-view transitions between
 * Full-3D free-orbit rendering and the top-down 2D tile pyramid.
 *
 * <p>As the user zooms out across the logarithmic ramp {@code [startRampBpp, full2dBpp]}
 * (where {@code startRampBpp = full2dBpp * 0.25}, e.g. {@code 2.0 -> 8.0} blocks/px by default),
 * the camera continuously tilts {@code pitch -> 89°} and rotates {@code yaw -> 0°} (North) along
 * the shortest angular arc in direct lockstep with zoom scale, warming up the 2D tile layer once
 * {@link #WARMUP_2D_BLEND} is reached and cross-fading the 3D render out over
 * {@code [FADE_START_BLEND, 1.0]}. Zooming back in reverses the ramp smoothly so the map tilts
 * straight back into 3D without an abrupt end-of-zoom jump.
 */
public final class Full3dAuto2dTransition {
    /** Default zoom threshold (blocks/pixel) at or above which Full 3D settles into pure 2D. */
    public static final double DEFAULT_ENTER_2D_BPP = 8.0;
    /** Minimum allowed user-configured Auto-2D threshold (blocks/pixel). */
    public static final double MIN_THRESHOLD_BPP = 2.0;
    /** Maximum allowed user-configured Auto-2D threshold (blocks/pixel). */
    public static final double MAX_THRESHOLD_BPP = 32.0;
    /** Ratio of {@code startRampBpp / full2dBpp} (2 octaves of smooth continuous leveling). */
    public static final double RAMP_START_RATIO = 0.25;
    /** Legacy default lower threshold retained for source compatibility with callers/tests. */
    public static final double DEFAULT_EXIT_2D_BPP = 6.0;
    /** Smoothing duration (nanos) for chasing target blend so discrete wheel notches glide. */
    public static final long DEFAULT_DURATION_NANOS = 180_000_000L;
    /** Maximum single-frame time step so frame hitches never teleport the transition. */
    private static final long MAX_DT_NANOS = 100_000_000L;
    /** Top-down pitch reached before cross-fading completely into 2D. */
    public static final double TARGET_2D_PITCH_DEG = FreeOrbitCamera.MAX_PITCH_DEG;
    /** Blend progress where 2D tiles begin warming up underneath the 3D render. */
    public static final double WARMUP_2D_BLEND = 0.55;
    /** Blend progress where 3D alpha cross-fade begins (after tilt/yaw are nearly flush). */
    public static final double FADE_START_BLEND = 0.72;

    private double enter2dBpp;
    private double startRampBpp;
    private final long durationNanos;

    private boolean initialized;
    private double targetBlend;
    private double blend;
    private long lastUpdateNanos;
    private boolean yawArcLatched;
    private double lastUserYawDeg;
    private double continuousDeltaToNorthDeg;

    public Full3dAuto2dTransition() {
        this(DEFAULT_ENTER_2D_BPP, DEFAULT_ENTER_2D_BPP * RAMP_START_RATIO, DEFAULT_DURATION_NANOS);
    }

    public Full3dAuto2dTransition(
        final double enter2dBpp,
        final double startRampBpp,
        final long durationNanos
    ) {
        if (!Double.isFinite(enter2dBpp) || !Double.isFinite(startRampBpp)
            || startRampBpp <= 0.0 || enter2dBpp <= startRampBpp) {
            throw new IllegalArgumentException(
                "Thresholds must satisfy 0 < startRampBpp < enter2dBpp: "
                    + startRampBpp + ", " + enter2dBpp
            );
        }
        if (durationNanos <= 0L) {
            throw new IllegalArgumentException("durationNanos must be positive: " + durationNanos);
        }
        this.enter2dBpp = enter2dBpp;
        this.startRampBpp = startRampBpp;
        this.durationNanos = durationNanos;
    }

    /** Clamps a user-configured Auto-2D threshold into {@code [MIN_THRESHOLD_BPP, MAX_THRESHOLD_BPP]}. */
    public static double clampThresholdBpp(final double thresholdBpp) {
        if (!Double.isFinite(thresholdBpp)) {
            return DEFAULT_ENTER_2D_BPP;
        }
        return Math.max(MIN_THRESHOLD_BPP, Math.min(MAX_THRESHOLD_BPP, thresholdBpp));
    }

    /** Updates the full-2D threshold dynamically (start of ramp tracks {@code threshold * 0.25}). */
    public void setThresholdBpp(final double thresholdBpp) {
        final double clamped = clampThresholdBpp(thresholdBpp);
        this.enter2dBpp = clamped;
        this.startRampBpp = clamped * RAMP_START_RATIO;
    }

    public double enter2dBpp() {
        return enter2dBpp;
    }

    public double startRampBpp() {
        return startRampBpp;
    }

    /** Resets all state immediately (called when Full 3D or oblique mode is deactivated). */
    public void reset() {
        initialized = false;
        targetBlend = 0.0;
        blend = 0.0;
        lastUpdateNanos = 0L;
        yawArcLatched = false;
    }

    /**
     * Computes the exact zoom-coupled target blend in {@code [0, 1]} for {@code blocksPerPixel}
     * on the logarithmic ramp {@code [startRampBpp, enter2dBpp]}.
     */
    public double targetBlendForBpp(final double blocksPerPixel) {
        if (!Double.isFinite(blocksPerPixel) || blocksPerPixel <= startRampBpp) {
            return 0.0;
        }
        if (blocksPerPixel >= enter2dBpp) {
            return 1.0;
        }
        final double num = Math.log(blocksPerPixel / startRampBpp);
        final double den = Math.log(enter2dBpp / startRampBpp);
        return Math.max(0.0, Math.min(1.0, num / den));
    }

    /**
     * Advances the continuous zoom-coupled transition state for the current frame.
     *
     * @param full3dEligible true when Full 3D GPU mode is active and Auto-2D is enabled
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
        targetBlend = targetBlendForBpp(blocksPerPixel);
        if (!initialized) {
            initialized = true;
            lastUpdateNanos = nowNanos;
            blend = targetBlend;
            if (blend <= 1e-6 || blend >= 1.0 - 1e-6) {
                yawArcLatched = false;
            }
            return;
        }
        final long rawDt = Math.max(0L, nowNanos - lastUpdateNanos);
        lastUpdateNanos = nowNanos;
        final long dt = Math.min(rawDt, MAX_DT_NANOS);
        final double maxStep = dt / (double) durationNanos;
        final double diff = targetBlend - blend;
        if (Math.abs(diff) <= maxStep) {
            blend = targetBlend;
        } else {
            blend += Math.copySign(maxStep, diff);
        }
        if (blend <= 1e-6 || blend >= 1.0 - 1e-6) {
            yawArcLatched = false;
        }
    }

    /** Current smoothed blend progress in {@code [0, 1]} ({@code 0} = pure 3D, {@code 1} = pure 2D). */
    public double blend() {
        return blend;
    }

    /** Target zoom-coupled blend in {@code [0, 1]} for the current {@code blocksPerPixel}. */
    public double targetBlend() {
        return targetBlend;
    }

    /** True when the zoom target has reached or passed the full-2D threshold. */
    public boolean isAuto2dTarget() {
        return targetBlend >= 1.0 - 1e-6;
    }

    /** True when fully settled in 2D mode (3D rendering should be skipped and workers paused). */
    public boolean isFully2d() {
        return blend >= 1.0 - 1e-6;
    }

    /** True when a 3D <-> 2D continuous tilt/cross-fade is actively in progress. */
    public boolean isTransitioning() {
        return blend > 1e-6 && blend < 1.0 - 1e-6;
    }

    /** True when the 2D tile layer should be drawn (warming up before fade and settled in 2D). */
    public boolean shouldDraw2dTiles() {
        return blend > WARMUP_2D_BLEND;
    }

    /** True when the Full-3D GPU pass should run this frame (pure 3D, tilting, or cross-fading). */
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

    /** Effective camera pitch in degrees, smoothly interpolated toward top-down as zoom increases. */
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
     * ({@code 0°}) as zoom increases. While {@code 0 < blend < 1}, continuous user-yaw deltas are
     * tracked so dragging across the {@code 180°} branch cut never flips the camera instantaneously.
     */
    public double effectiveYawDeg(final double userYawDeg) {
        final double normalized = FreeOrbitCamera.normalizeYawDeg(userYawDeg);
        if (blend <= 1e-6) {
            yawArcLatched = false;
            return normalized;
        }
        if (blend >= 1.0 - 1e-6) {
            yawArcLatched = false;
            return 0.0;
        }
        if (!yawArcLatched) {
            yawArcLatched = true;
            lastUserYawDeg = normalized;
            continuousDeltaToNorthDeg = shortestAngleDeltaDeg(normalized, 0.0);
        } else if (Math.abs(normalized - lastUserYawDeg) > 1e-9) {
            final double userStep = shortestAngleDeltaDeg(lastUserYawDeg, normalized);
            lastUserYawDeg = normalized;
            continuousDeltaToNorthDeg -= userStep;
        }
        final double eased = smoothstep(blend);
        return FreeOrbitCamera.normalizeYawDeg(normalized + continuousDeltaToNorthDeg * eased);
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
