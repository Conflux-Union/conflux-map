package cn.net.rms.confluxmap.core.oblique;

/**
 * Continuous 24-hour sun/moon lighting model for Full Mode 3D rendering (Wave A / W1).
 *
 * <p>Unlike the discrete 12-preset {@link DaylightAtmosphere} used by the 2.5D renderer, this
 * model evaluates lighting for any continuous Minecraft day time ({@code 0..24000} ticks, where
 * {@code 0} = 06:00 and {@code 18000} = 00:00) or fractional hour ({@code [0..24)}), producing a
 * smooth light direction, shadow strength, direct light color, ambient color, fog color, night
 * factor and warm block-light glow color with zero discontinuities across sunrise/sunset or the
 * midnight wrap.
 *
 * <p>Light direction convention matches {@link DaylightAtmosphere.SunDirection}: the normalized
 * {@code (x, y, z)} vector points <em>toward</em> the light source (sun during the day, moon at
 * night). The sun and moon both traverse an east-to-zenith-to-west arc with a constant
 * {@code +Z} tilt; near the horizon the active light is cross-faded along a quadratic Bezier
 * through the zenith so the direction stays unit length and continuous even though the moon is
 * antipodal to the sun.
 */
public final class ContinuousSun {
    public static final long TICKS_PER_DAY = 24000L;
    public static final double TICKS_PER_HOUR = 1000.0;
    public static final double HOURS_PER_DAY = 24.0;

    /** Minecraft day time {@code 0} ticks corresponds to 06:00 local time. */
    public static final double SUNRISE_HOUR = 6.0;
    /** Noon (06:00 + 6h), when the sun is highest. */
    public static final double NOON_HOUR = 12.0;
    /** Sunset (06:00 + 12h). */
    public static final double SUNSET_HOUR = 18.0;

    /** Shared +Z tilt so the arc creates sculptural side lighting across all cardinal views (PR #341). */
    private static final double AXIS_TILT_Z = 0.26;
    /** Half-width of the horizon cross-fade, measured as sine of solar elevation. */
    private static final double TWILIGHT_HALF_ELEVATION = 0.12;
    /** Peak shadow strength during full daylight. */
    private static final float SHADOW_DAY_MAX = 0.85f;
    /** Peak shadow strength from moonlight at night. */
    private static final float SHADOW_NIGHT_MAX = 0.42f;
    /** Elevation range over which a body's shadow strength ramps from 0 to max. */
    private static final double SHADOW_RAMP_ELEVATION = 0.25;

    private static final double TWO_PI = Math.PI * 2.0;

    // Direct light colors (RGB, 0..1)
    private static final float[] SUN_DAY = { 1.00f, 0.98f, 0.93f };
    private static final float[] SUN_SUNSET = { 1.00f, 0.62f, 0.28f };
    private static final float[] SUN_NIGHT = { 0.54f, 0.72f, 0.98f };

    // Ambient / sky horizon colors
    private static final float[] AMBIENT_DAY = { 0.56f, 0.72f, 0.96f };
    private static final float[] AMBIENT_SUNSET = { 0.88f, 0.64f, 0.54f };
    private static final float[] AMBIENT_NIGHT = { 0.13f, 0.21f, 0.36f };

    // Sky zenith colors for physical Rayleigh/Mie sky & 3-part hemisphere lighting
    private static final float[] ZENITH_DAY = { 0.24f, 0.50f, 0.94f };
    private static final float[] ZENITH_SUNSET = { 0.28f, 0.38f, 0.72f };
    private static final float[] ZENITH_NIGHT = { 0.05f, 0.10f, 0.24f };

    // Colored sky-scattered shadow tints (cool airy slate-blue shadows like high-altitude shaderpacks)
    private static final float[] SHADOW_TINT_DAY = { 0.50f, 0.66f, 0.96f };
    private static final float[] SHADOW_TINT_SUNSET = { 0.42f, 0.52f, 0.88f };
    private static final float[] SHADOW_TINT_NIGHT = { 0.32f, 0.46f, 0.76f };

    // Fog / horizon aerial perspective colors
    private static final float[] FOG_DAY = { 0.60f, 0.76f, 0.96f };
    private static final float[] FOG_SUNSET = { 0.94f, 0.64f, 0.40f };
    private static final float[] FOG_NIGHT = { 0.06f, 0.12f, 0.24f };

    // Warm block-light glow (torch / lantern / lava), matching ObliqueShadowCache's 255,186,92.
    private static final float[] GLOW_WARM = {
        1.0f, 186.0f / 255.0f, 92.0f / 255.0f
    };

    /**
     * Immutable lighting state at one continuous time of day. All colors are in {@code [0..1]};
     * {@code (dirX, dirY, dirZ)} is a unit vector pointing toward the light source (sun or moon);
     * {@code shadowStrength}, {@code nightFactor}, and {@code warmFactor} are in {@code [0..1]}.
     */
    public record State(
        float dirX,
        float dirY,
        float dirZ,
        float shadowStrength,
        float sunR,
        float sunG,
        float sunB,
        float ambientR,
        float ambientG,
        float ambientB,
        float fogR,
        float fogG,
        float fogB,
        float nightFactor,
        float glowR,
        float glowG,
        float glowB,
        float warmFactor,
        float zenithR,
        float zenithG,
        float zenithB,
        float exposure,
        float shadowTintR,
        float shadowTintG,
        float shadowTintB,
        float groundBounceScale
    ) {
        /** Copy of the normalized light direction as {@code {x, y, z}}. */
        public float[] direction() {
            return new float[] { dirX, dirY, dirZ };
        }

        /** Copy of the direct sun/moon light RGB as {@code {r, g, b}}. */
        public float[] sunColor() {
            return new float[] { sunR, sunG, sunB };
        }

        /** Copy of the ambient/sky RGB as {@code {r, g, b}}. */
        public float[] ambientColor() {
            return new float[] { ambientR, ambientG, ambientB };
        }

        /** Copy of the fog/horizon RGB as {@code {r, g, b}}. */
        public float[] fogColor() {
            return new float[] { fogR, fogG, fogB };
        }

        /** Copy of the warm block-light glow RGB as {@code {r, g, b}}. */
        public float[] blockLightGlowColor() {
            return new float[] { glowR, glowG, glowB };
        }

        /** Copy of the sky zenith RGB as {@code {r, g, b}}. */
        public float[] zenithColor() {
            return new float[] { zenithR, zenithG, zenithB };
        }

        /** Copy of the sky-scattered shadow tint RGB as {@code {r, g, b}}. */
        public float[] shadowTintColor() {
            return new float[] { shadowTintR, shadowTintG, shadowTintB };
        }
    }

    private ContinuousSun() {
    }

    /**
     * Evaluates the continuous lighting model for a Minecraft {@code dayTime} in ticks. Any
     * finite value is accepted and wrapped modulo {@link #TICKS_PER_DAY}; {@code 0} ticks is
     * 06:00 sunrise, {@code 6000} is noon and {@code 18000} is midnight.
     */
    public static State atTicks(final double dayTimeTicks) {
        if (!Double.isFinite(dayTimeTicks)) {
            throw new IllegalArgumentException("dayTimeTicks must be finite: " + dayTimeTicks);
        }
        final double ticks = wrap(dayTimeTicks % TICKS_PER_DAY, TICKS_PER_DAY);
        final double hour = wrap(ticks / TICKS_PER_HOUR + SUNRISE_HOUR, HOURS_PER_DAY);
        return atHour(hour);
    }

    /** Alias of {@link #atTicks(double)} emphasizing Minecraft day-time units. */
    public static State atDayTime(final double dayTimeTicks) {
        return atTicks(dayTimeTicks);
    }

    /**
     * Evaluates the continuous lighting model for a fractional local hour in {@code [0..24)}.
     * Any finite value is accepted and wrapped modulo 24; {@code 12.0} is noon, {@code 0.0}
     * midnight. Values such as {@code 6.0} sunrise and {@code 18.0} sunset sit mid-transition.
     */
    public static State atHour(final double hour24) {
        if (!Double.isFinite(hour24)) {
            throw new IllegalArgumentException("hour24 must be finite: " + hour24);
        }
        final double hour = wrap(hour24 % HOURS_PER_DAY, HOURS_PER_DAY);
        final double angle = ((hour - SUNRISE_HOUR) / HOURS_PER_DAY) * TWO_PI;
        final double sinElev = Math.sin(angle);
        final double cosElev = Math.cos(angle);

        // Unit direction toward the active light.
        final double[] dir = lightDirection(sinElev, cosElev);
        final float dirX = (float) dir[0];
        final float dirY = (float) dir[1];
        final float dirZ = (float) dir[2];

        // 1 in full daylight, 0 at night; smooth through the horizon cross-fade.
        final double dayFactor = smoothstep(-TWILIGHT_HALF_ELEVATION, TWILIGHT_HALF_ELEVATION, sinElev);
        final float nightFactor = (float) clamp01(1.0 - dayFactor);

        // Smooth day/night blend for sky ambient (wider transition for soft dawn/dusk).
        final double skyDayFactor = smoothstep(-0.15, 0.20, sinElev);
        // Warm sunrise/sunset tint peaking around golden hour & the horizon.
        final double rawWarm = 1.0 - smoothstep(0.0, 0.44, Math.abs(sinElev));
        final double warm = Math.pow(rawWarm, 0.80);

        final float[] sunColor = new float[3];
        final float[] ambient = new float[3];
        final float[] fog = new float[3];
        final float[] zenith = new float[3];
        final float[] shadowTint = new float[3];
        for (int i = 0; i < 3; i++) {
            // Direct light: moonlight -> daylight, warmed richly at sunrise/sunset.
            final double base = lerp(SUN_NIGHT[i], SUN_DAY[i], skyDayFactor);
            sunColor[i] = clamp01f((float) lerp(base, SUN_SUNSET[i], warm * 0.86));
            final double ambBase = lerp(AMBIENT_NIGHT[i], AMBIENT_DAY[i], skyDayFactor);
            ambient[i] = clamp01f((float) lerp(ambBase, AMBIENT_SUNSET[i], warm * 0.72));
            final double fogBase = lerp(FOG_NIGHT[i], FOG_DAY[i], skyDayFactor);
            fog[i] = clamp01f((float) lerp(fogBase, FOG_SUNSET[i], warm * 0.88));
            final double zenBase = lerp(ZENITH_NIGHT[i], ZENITH_DAY[i], skyDayFactor);
            zenith[i] = clamp01f((float) lerp(zenBase, ZENITH_SUNSET[i], warm * 0.76));
            final double stBase = lerp(SHADOW_TINT_NIGHT[i], SHADOW_TINT_DAY[i], skyDayFactor);
            shadowTint[i] = clamp01f((float) lerp(stBase, SHADOW_TINT_SUNSET[i], warm * 0.70));
        }

        // Shadow strength: sun shadows ramp with solar elevation; moonlight provides a weaker
        // night shadow that ramps with lunar elevation (= -solar elevation).
        final double sunShadow = SHADOW_DAY_MAX
            * smoothstep(0.0, SHADOW_RAMP_ELEVATION, sinElev);
        final double moonShadow = SHADOW_NIGHT_MAX
            * smoothstep(0.0, SHADOW_RAMP_ELEVATION, -sinElev);
        final float shadowStrength = clamp01f((float) Math.max(sunShadow, moonShadow));
        final float warmFactor = clamp01f((float) warm);
        final float exposure = (float) (lerp(1.10, 1.18, skyDayFactor) + warm * 0.04);
        final float groundBounce = (float) lerp(0.10, 0.22, skyDayFactor);

        return new State(
            dirX, dirY, dirZ,
            shadowStrength,
            sunColor[0], sunColor[1], sunColor[2],
            ambient[0], ambient[1], ambient[2],
            fog[0], fog[1], fog[2],
            nightFactor,
            GLOW_WARM[0], GLOW_WARM[1], GLOW_WARM[2],
            warmFactor,
            zenith[0], zenith[1], zenith[2],
            exposure,
            shadowTint[0], shadowTint[1], shadowTint[2],
            groundBounce
        );
    }

    /**
     * Computes the normalized vector pointing toward the sun during the day and toward the moon
     * at night, cross-fading along a quadratic Bezier through the zenith inside the narrow
     * horizon window so the direction never jumps.
     */
    private static double[] lightDirection(final double sinElev, final double cosElev) {
        // Sun arc: east (+X) horizon -> zenith (+Y) -> west (-X) horizon with a +Z tilt.
        final double sx = cosElev;
        final double sy = sinElev;
        final double sz = AXIS_TILT_Z;
        // Moon is antipodal in X/Y with the same +Z tilt (rises east at sunset).
        final double mx = -cosElev;
        final double my = -sinElev;
        final double mz = AXIS_TILT_Z;

        final double sunWeight = smoothstep(
            -TWILIGHT_HALF_ELEVATION, TWILIGHT_HALF_ELEVATION, sinElev
        );
        final double dx;
        final double dy;
        final double dz;
        if (sunWeight >= 1.0) {
            dx = sx;
            dy = sy;
            dz = sz;
        } else if (sunWeight <= 0.0) {
            dx = mx;
            dy = my;
            dz = mz;
        } else {
            // Quadratic Bezier from moon (w=0) -> zenith control -> sun (w=1). A linear blend
            // would degenerate to zero because the sun and moon directions are antipodal at
            // the horizon; the zenith control point keeps both magnitude and tangent well-behaved.
            final double w = sunWeight;
            final double c = 1.0 - w;
            final double ctrlX = 0.0;
            final double ctrlY = 1.0;
            final double ctrlZ = AXIS_TILT_Z;
            dx = c * c * mx + 2.0 * c * w * ctrlX + w * w * sx;
            dy = c * c * my + 2.0 * c * w * ctrlY + w * w * sy;
            dz = c * c * mz + 2.0 * c * w * ctrlZ + w * w * sz;
        }

        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (!(len > 1e-9)) {
            // Defensive fallback: point straight up (+Z tilt).
            return normalize(0.0, 1.0, AXIS_TILT_Z);
        }
        return new double[] { dx / len, dy / len, dz / len };
    }

    private static double[] normalize(final double x, final double y, final double z) {
        final double len = Math.sqrt(x * x + y * y + z * z);
        return new double[] { x / len, y / len, z / len };
    }

    /** Hermite smoothstep clamped to {@code [0, 1]}; matches GLSL {@code smoothstep}. */
    private static double smoothstep(final double edge0, final double edge1, final double x) {
        if (edge1 <= edge0) {
            return x >= edge1 ? 1.0 : 0.0;
        }
        final double t = clamp01((x - edge0) / (edge1 - edge0));
        return t * t * (3.0 - 2.0 * t);
    }

    private static double lerp(final double a, final double b, final double t) {
        return a + (b - a) * t;
    }

    /** Wraps {@code value} into {@code [0, period)} handling negative inputs. */
    private static double wrap(final double value, final double period) {
        double v = value % period;
        if (v < 0.0) {
            v += period;
        }
        if (v >= period || v == 0.0) {
            v = 0.0;
        }
        return v;
    }

    private static double clamp01(final double v) {
        return v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
    }

    private static float clamp01f(final float v) {
        return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
    }
}
