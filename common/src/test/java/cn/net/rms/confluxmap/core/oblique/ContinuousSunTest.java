package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Verifies the continuous 24-hour sun/moon lighting model: full-day continuity with no jumps
 * across sunrise/sunset or midnight wrap, unit-length light direction, monotonic day/night
 * transitions, and distinct day vs night color/shadow/ambient parameters.
 */
class ContinuousSunTest {
    private static float luminance(final float r, final float g, final float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private static double dirDelta(final ContinuousSun.State a, final ContinuousSun.State b) {
        final double dx = a.dirX() - b.dirX();
        final double dy = a.dirY() - b.dirY();
        final double dz = a.dirZ() - b.dirZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static void assertStateInRange(final ContinuousSun.State s, final String msg) {
        for (final float v : new float[] {
            s.dirX(), s.dirY(), s.dirZ(), s.shadowStrength(),
            s.sunR(), s.sunG(), s.sunB(),
            s.ambientR(), s.ambientG(), s.ambientB(),
            s.fogR(), s.fogG(), s.fogB(),
            s.nightFactor(),
            s.glowR(), s.glowG(), s.glowB()
        }) {
            assertTrue(Float.isFinite(v), msg + ": non-finite field");
        }
        final double len = Math.sqrt(
            s.dirX() * s.dirX() + s.dirY() * s.dirY() + s.dirZ() * s.dirZ()
        );
        assertEquals(1.0, len, 1e-5, msg + ": light direction must be unit length");
        assertTrue(s.shadowStrength() >= 0.0f && s.shadowStrength() <= 1.0f,
            msg + ": shadowStrength in [0,1]");
        assertTrue(s.nightFactor() >= 0.0f && s.nightFactor() <= 1.0f,
            msg + ": nightFactor in [0,1]");
        for (final float c : new float[] {
            s.sunR(), s.sunG(), s.sunB(),
            s.ambientR(), s.ambientG(), s.ambientB(),
            s.fogR(), s.fogG(), s.fogB(),
            s.glowR(), s.glowG(), s.glowB()
        }) {
            assertTrue(c >= 0.0f && c <= 1.0f, msg + ": color channel out of [0,1]: " + c);
        }
    }

    @Test
    void fullDayIsContinuousAndUnitLength() {
        // 15-second resolution across the entire 24-hour cycle: 480 samples/hour = 11,520 samples.
        final int samplesPerHour = 480;
        final int total = 24 * samplesPerHour;
        ContinuousSun.State prev = ContinuousSun.atHour(0.0);
        assertStateInRange(prev, "hour=0");
        for (int i = 1; i <= total; i++) {
            final double hour = i / (double) samplesPerHour;
            final ContinuousSun.State cur = ContinuousSun.atHour(hour);
            assertStateInRange(cur, "hour=" + hour);

            final String msg = "step to hour=" + hour;
            assertTrue(dirDelta(prev, cur) < 0.03, msg + " direction jump=" + dirDelta(prev, cur));
            assertEquals(prev.shadowStrength(), cur.shadowStrength(), 0.02f, msg + " shadow jump");
            assertEquals(prev.nightFactor(), cur.nightFactor(), 0.02f, msg + " night jump");
            assertEquals(prev.sunR(), cur.sunR(), 0.02f, msg + " sunR jump");
            assertEquals(prev.sunG(), cur.sunG(), 0.02f, msg + " sunG jump");
            assertEquals(prev.sunB(), cur.sunB(), 0.02f, msg + " sunB jump");
            assertEquals(prev.ambientR(), cur.ambientR(), 0.02f, msg + " ambientR jump");
            assertEquals(prev.ambientG(), cur.ambientG(), 0.02f, msg + " ambientG jump");
            assertEquals(prev.ambientB(), cur.ambientB(), 0.02f, msg + " ambientB jump");
            assertEquals(prev.fogR(), cur.fogR(), 0.02f, msg + " fogR jump");
            assertEquals(prev.fogG(), cur.fogG(), 0.02f, msg + " fogG jump");
            assertEquals(prev.fogB(), cur.fogB(), 0.02f, msg + " fogB jump");
            prev = cur;
        }
        // Wrap across midnight (23.999 -> 0.001 and tick 23999 -> tick 0) is continuous.
        final ContinuousSun.State beforeMidnight = ContinuousSun.atHour(23.999);
        final ContinuousSun.State afterMidnight = ContinuousSun.atHour(0.001);
        assertStateInRange(beforeMidnight, "hour=23.999");
        assertStateInRange(afterMidnight, "hour=0.001");
        assertTrue(dirDelta(beforeMidnight, afterMidnight) < 0.01, "midnight wrap direction jump");
        assertEquals(beforeMidnight.shadowStrength(), afterMidnight.shadowStrength(), 0.01f);
        assertEquals(beforeMidnight.nightFactor(), afterMidnight.nightFactor(), 0.01f);
        assertTrue(
            dirDelta(ContinuousSun.atTicks(23999L), ContinuousSun.atTicks(0L)) < 0.01,
            "tick wrap across 24000"
        );

        // Explicit twilight boundaries (sunrise 06:00, sunset 18:00) have no visible jump.
        for (final double boundary : new double[] { 6.0, 18.0 }) {
            final ContinuousSun.State before = ContinuousSun.atHour(boundary - 1.0 / 600.0);
            final ContinuousSun.State at = ContinuousSun.atHour(boundary);
            final ContinuousSun.State after = ContinuousSun.atHour(boundary + 1.0 / 600.0);
            assertTrue(dirDelta(before, at) < 0.01, "before->at " + boundary);
            assertTrue(dirDelta(at, after) < 0.01, "at->after " + boundary);
            assertTrue(at.shadowStrength() < 0.02f, "shadow near zero at horizon " + boundary);
        }
    }

    @Test
    void daylightAndNighttimeProduceDistinctLighting() {
        final ContinuousSun.State noon = ContinuousSun.atHour(12.0);
        final ContinuousSun.State midnight = ContinuousSun.atHour(0.0);

        // Sun and moon are both high overhead at their respective peaks.
        assertTrue(noon.dirY() > 0.9f, "sun high at noon: " + noon.dirY());
        assertTrue(midnight.dirY() > 0.9f, "moon high at midnight: " + midnight.dirY());
        assertEquals(0.0f, noon.dirX(), 1e-6f, "sun directly overhead in X at noon");
        assertEquals(0.0f, midnight.dirX(), 1e-6f, "moon directly overhead in X at midnight");
        // The sun has set at midnight, so the light direction is the moon (opposite the sun).
        final ContinuousSun.State justAfterSunset = ContinuousSun.atHour(18.75);
        assertTrue(justAfterSunset.dirX() > 0.0f, "moon rises in the east (+X) after sunset");

        assertTrue(noon.nightFactor() < 0.02f, "noon nightFactor must be ~0");
        assertTrue(midnight.nightFactor() > 0.98f, "midnight nightFactor must be ~1");

        // Day shadows are stronger than moonlight shadows, both nonzero at peak.
        assertTrue(noon.shadowStrength() > 0.6f, "noon shadowStrength=" + noon.shadowStrength());
        assertTrue(midnight.shadowStrength() > 0.2f, "moon shadowStrength=" + midnight.shadowStrength());
        assertTrue(noon.shadowStrength() > midnight.shadowStrength(),
            "day shadow must exceed night shadow");
        // Near the horizon shadows fade out.
        assertTrue(ContinuousSun.atHour(6.0).shadowStrength() < 0.02f);
        assertTrue(ContinuousSun.atHour(18.0).shadowStrength() < 0.02f);

        // Midnight light is cold blue moonlight: blue channel dominates red.
        assertTrue(midnight.sunB() > midnight.sunR(),
            "moonlight should be cold blue: " + midnight.sunR() + "," + midnight.sunB());
        assertTrue(noon.sunR() > 0.9f && noon.sunR() >= noon.sunB(),
            "daylight should be bright warm-white");
        assertTrue(luminance(noon.sunR(), noon.sunG(), noon.sunB())
            > luminance(midnight.sunR(), midnight.sunG(), midnight.sunB()));

        // Daytime ambient and fog are much brighter than night.
        assertTrue(luminance(noon.ambientR(), noon.ambientG(), noon.ambientB())
            > luminance(midnight.ambientR(), midnight.ambientG(), midnight.ambientB()) * 2.0f);
        assertTrue(luminance(noon.fogR(), noon.fogG(), noon.fogB())
            > luminance(midnight.fogR(), midnight.fogG(), midnight.fogB()) * 2.0f);
        assertTrue(midnight.ambientB() > midnight.ambientR(), "night ambient is cool blue");
        assertTrue(midnight.fogB() > midnight.fogR(), "night fog is cool blue");

        // Warm glow stays constant warm across the day.
        assertTrue(noon.glowR() > noon.glowG() && noon.glowG() > noon.glowB());
        assertEquals(noon.glowR(), midnight.glowR(), 0.0f);
        assertEquals(noon.glowG(), midnight.glowG(), 0.0f);
        assertEquals(noon.glowB(), midnight.glowB(), 0.0f);
    }

    @Test
    void sunsetAndSunriseAreWarmTransitions() {
        final ContinuousSun.State sunset = ContinuousSun.atHour(18.0);
        final ContinuousSun.State sunrise = ContinuousSun.atHour(6.0);
        // At the horizon the cross-fade routes the light direction up through the zenith so the
        // direction stays continuous (no jump from the setting sun to the rising moon).
        assertTrue(sunset.dirY() > 0.5f, "twilight light sweeps over the horizon, dirY=" + sunset.dirY());
        assertTrue(sunrise.dirY() > 0.5f, "twilight light sweeps over the horizon, dirY=" + sunrise.dirY());
        // Warm tint: red dominates blue.
        assertTrue(sunset.sunR() > sunset.sunB(), "sunset should be warm");
        assertTrue(sunrise.sunR() > sunrise.sunB(), "sunrise should be warm");
        assertTrue(sunset.sunR() > 0.8f && sunset.sunG() > 0.4f);
    }

    @Test
    void tickAndHourMappingsAgreeAndWrapCorrectly() {
        // Minecraft dayTime 0 = 06:00, 6000 = 12:00, 12000 = 18:00, 18000 = 00:00.
        assertStateEquals(ContinuousSun.atHour(6.0), ContinuousSun.atTicks(0.0));
        assertStateEquals(ContinuousSun.atHour(12.0), ContinuousSun.atTicks(6000.0));
        assertStateEquals(ContinuousSun.atHour(18.0), ContinuousSun.atTicks(12000.0));
        assertStateEquals(ContinuousSun.atHour(0.0), ContinuousSun.atTicks(18000.0));
        assertStateEquals(ContinuousSun.atHour(14.0), ContinuousSun.atTicks(8000.0));
        // Wrapping works for negative and multi-day times.
        assertStateEquals(ContinuousSun.atTicks(6000.0), ContinuousSun.atTicks(6000.0 + 24000.0));
        assertStateEquals(ContinuousSun.atTicks(6000.0), ContinuousSun.atTicks(6000.0 - 48000.0));
        assertStateEquals(ContinuousSun.atHour(12.0), ContinuousSun.atHour(36.0));
        assertStateEquals(ContinuousSun.atHour(18.0), ContinuousSun.atHour(-6.0));
        assertStateEquals(ContinuousSun.atDayTime(6000.0), ContinuousSun.atTicks(6000.0));
        // Non-integer tick times are accepted continuously.
        final ContinuousSun.State a = ContinuousSun.atTicks(6000.5);
        final ContinuousSun.State b = ContinuousSun.atHour(12.0005);
        assertTrue(dirDelta(a, b) < 1e-4);
    }

    @Test
    void invalidInputsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ContinuousSun.atHour(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> ContinuousSun.atHour(Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> ContinuousSun.atTicks(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> ContinuousSun.atTicks(Double.NEGATIVE_INFINITY));
    }

    private static void assertStateEquals(final ContinuousSun.State a, final ContinuousSun.State b) {
        assertEquals(a.dirX(), b.dirX(), 1e-5f);
        assertEquals(a.dirY(), b.dirY(), 1e-5f);
        assertEquals(a.dirZ(), b.dirZ(), 1e-5f);
        assertEquals(a.shadowStrength(), b.shadowStrength(), 1e-5f);
        assertEquals(a.sunR(), b.sunR(), 1e-5f);
        assertEquals(a.sunG(), b.sunG(), 1e-5f);
        assertEquals(a.sunB(), b.sunB(), 1e-5f);
        assertEquals(a.ambientR(), b.ambientR(), 1e-5f);
        assertEquals(a.ambientG(), b.ambientG(), 1e-5f);
        assertEquals(a.ambientB(), b.ambientB(), 1e-5f);
        assertEquals(a.fogR(), b.fogR(), 1e-5f);
        assertEquals(a.fogG(), b.fogG(), 1e-5f);
        assertEquals(a.fogB(), b.fogB(), 1e-5f);
        assertEquals(a.nightFactor(), b.nightFactor(), 1e-5f);
        assertEquals(a.glowR(), b.glowR(), 0.0f);
        assertEquals(a.glowG(), b.glowG(), 0.0f);
        assertEquals(a.glowB(), b.glowB(), 0.0f);
    }
}
