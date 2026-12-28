package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class Full3dAuto2dTransitionTest {
    private static long advanceFrames(
        final Full3dAuto2dTransition tr,
        final boolean eligible,
        final double bpp,
        long t,
        final int frames,
        final long stepNanos
    ) {
        for (int i = 0; i < frames; i++) {
            t += stepNanos;
            tr.update(eligible, bpp, t);
        }
        return t;
    }

    @Test
    void continuousZoomRampLevelsMapProgressivelyAsUserZoomsOutAndBackIn() {
        final Full3dAuto2dTransition tr = new Full3dAuto2dTransition();
        long t = 1_000_000L;

        // Default threshold 8.0 -> continuous ramp spans [2.0, 8.0].
        assertEquals(8.0, tr.enter2dBpp(), 1e-6);
        assertEquals(2.0, tr.startRampBpp(), 1e-6);

        // Below ramp start (2.0): pure user 3D orbit.
        tr.update(true, 1.5, t);
        assertEquals(0.0, tr.blend(), 1e-6);
        assertEquals(35.0, tr.effectivePitchDeg(35.0), 1e-6);
        assertEquals(40.0, tr.effectiveYawDeg(40.0), 1e-6);
        assertTrue(tr.shouldDraw3d());
        assertFalse(tr.shouldDraw2dTiles());

        // Midpoint in log space: sqrt(2.0 * 8.0) = 4.0 -> targetBlend = 0.50!
        assertEquals(0.5, tr.targetBlendForBpp(4.0), 1e-6);
        t = advanceFrames(tr, true, 4.0, t, 8, 40_000_000L);
        assertEquals(0.5, tr.blend(), 1e-6);
        assertTrue(tr.isTransitioning());
        assertFalse(tr.isFully2d());
        assertEquals(1.0f, tr.threeDOpacity(), 1e-6f, "Still opaque 3D while halfway tilted");
        assertEquals(62.0, tr.effectivePitchDeg(35.0), 1e-3);
        assertEquals(20.0, tr.effectiveYawDeg(40.0), 1e-3);

        // Near full 2D (6.8 bpp -> blend ~0.88 > FADE_START_BLEND): 2D warms up & 3D cross-fades.
        t = advanceFrames(tr, true, 6.8, t, 8, 40_000_000L);
        assertTrue(tr.shouldDraw2dTiles());
        assertTrue(tr.shouldDraw3d());
        assertTrue(tr.threeDOpacity() > 0.0f && tr.threeDOpacity() < 1.0f);

        // At/above 8.0 bpp: fully settled in 2D, exact top-down North-up.
        t = advanceFrames(tr, true, 8.0, t, 8, 40_000_000L);
        assertTrue(tr.isFully2d());
        assertEquals(1.0, tr.blend(), 1e-6);
        assertEquals(0.0f, tr.threeDOpacity(), 1e-6f);
        assertEquals(89.0, tr.effectivePitchDeg(35.0), 1e-6);
        assertEquals(0.0, tr.effectiveYawDeg(350.0), 1e-6);

        // Zooming back in to 4.0 immediately tilts halfway back to 3D.
        t = advanceFrames(tr, true, 4.0, t, 8, 40_000_000L);
        assertEquals(0.5, tr.blend(), 1e-6);
        assertFalse(tr.isFully2d());

        // Zooming back to <= 2.0 restores exact user orbit.
        advanceFrames(tr, true, 1.8, t, 8, 40_000_000L);
        assertEquals(0.0, tr.blend(), 1e-6);
        assertEquals(1.0f, tr.threeDOpacity(), 1e-6f);
    }

    @Test
    void configurableThresholdShiftsRampAndClampsBounds() {
        final Full3dAuto2dTransition tr = new Full3dAuto2dTransition();
        tr.setThresholdBpp(16.0);
        assertEquals(16.0, tr.enter2dBpp(), 1e-6);
        assertEquals(4.0, tr.startRampBpp(), 1e-6);
        assertEquals(0.0, tr.targetBlendForBpp(4.0), 1e-6);
        assertEquals(0.5, tr.targetBlendForBpp(8.0), 1e-6);
        assertEquals(1.0, tr.targetBlendForBpp(16.0), 1e-6);

        tr.setThresholdBpp(0.5);
        assertEquals(Full3dAuto2dTransition.MIN_THRESHOLD_BPP, tr.enter2dBpp(), 1e-6);
        tr.setThresholdBpp(99.0);
        assertEquals(Full3dAuto2dTransition.MAX_THRESHOLD_BPP, tr.enter2dBpp(), 1e-6);
    }

    @Test
    void yawTakesShortestArcAcrossNorthWrap() {
        final Full3dAuto2dTransition tr = new Full3dAuto2dTransition();
        long t = 1_000_000L;
        tr.update(true, 1.0, t);
        // Settle at log-midpoint 4.0 bpp (blend = 0.5, smoothstep = 0.5).
        advanceFrames(tr, true, 4.0, t, 8, 40_000_000L);

        assertEquals(355.0, tr.effectiveYawDeg(350.0), 1e-3);
        assertEquals(15.0, tr.effectiveYawDeg(30.0), 1e-3);
    }

    @Test
    void openingAlreadyZoomedOutSnapsImmediatelyTo2dAndDisablingResets() {
        final Full3dAuto2dTransition tr = new Full3dAuto2dTransition();
        tr.update(true, 16.0, 10_000_000L);
        assertTrue(tr.isFully2d(), "Initial zoomed-out open should snap without tilt flash");
        assertEquals(1.0, tr.blend(), 1e-6);

        tr.update(false, 16.0, 20_000_000L);
        assertFalse(tr.isFully2d());
        assertTrue(tr.shouldDraw3d());
        assertEquals(0.0, tr.blend(), 1e-6);
    }

    @Test
    void draggingYawAcross180DegreesMidRampStaysContinuousWithoutBranchFlip() {
        final Full3dAuto2dTransition tr = new Full3dAuto2dTransition();
        long t = 1_000_000L;
        tr.update(true, 1.0, t);
        // Settle halfway into the ramp (bpp=4 -> blend=0.5).
        t = advanceFrames(tr, true, 4.0, t, 8, 40_000_000L);
        assertEquals(0.5, tr.blend(), 1e-6);

        // Drag user yaw smoothly from 170° across 180° to 190° in 2° steps.
        double prevEff = tr.effectiveYawDeg(170.0);
        for (int deg = 172; deg <= 190; deg += 2) {
            final double curEff = tr.effectiveYawDeg(deg);
            double diff = Math.abs(curEff - prevEff);
            if (diff > 180.0) {
                diff = 360.0 - diff;
            }
            assertTrue(
                diff < 5.0,
                "Effective yaw jumped by " + diff + "° at userYaw=" + deg
                    + " (prev=" + prevEff + ", cur=" + curEff + ")"
            );
            prevEff = curEff;
        }
    }
}
