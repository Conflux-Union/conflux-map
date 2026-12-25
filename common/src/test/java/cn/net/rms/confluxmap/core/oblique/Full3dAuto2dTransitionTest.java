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
    void hysteresisThresholdsAvoidJitterAtBoundary() {
        final Full3dAuto2dTransition tr = new Full3dAuto2dTransition();
        long t = 1_000_000L;

        // Start in normal near/mid 3D zoom.
        tr.update(true, 4.0, t);
        assertFalse(tr.isAuto2dTarget());
        assertEquals(0.0, tr.blend(), 1e-6);
        assertTrue(tr.shouldDraw3d());
        assertFalse(tr.shouldDraw2dTiles());

        // Below enter threshold (8.0) stays 3D.
        t += 50_000_000L;
        tr.update(true, 7.9, t);
        assertFalse(tr.isAuto2dTarget());
        assertEquals(0.0, tr.blend(), 1e-6);

        // Crossing >= 8.0 enters Auto-2D transition.
        t += 16_000_000L;
        tr.update(true, 8.0, t);
        assertTrue(tr.isAuto2dTarget());

        // Dropping back to 6.5 (between exit 6.0 and enter 8.0) stays targeting 2D (hysteresis).
        t = advanceFrames(tr, true, 6.5, t, 8, 50_000_000L);
        assertTrue(tr.isAuto2dTarget());
        assertTrue(tr.isFully2d());
        assertEquals(1.0, tr.blend(), 1e-6);
        assertEquals(0.0f, tr.threeDOpacity(), 1e-6f);

        // Zooming back in to <= 6.0 exits Auto-2D and smoothly restores 3D.
        t += 16_000_000L;
        tr.update(true, 6.0, t);
        assertFalse(tr.isAuto2dTarget());
        t = advanceFrames(tr, true, 5.5, t, 8, 50_000_000L);
        assertFalse(tr.isFully2d());
        assertEquals(0.0, tr.blend(), 1e-6);
        assertEquals(1.0f, tr.threeDOpacity(), 1e-6f);
    }

    @Test
    void pitchTiltsToTopDownAndYawTakesShortestArcToNorth() {
        final Full3dAuto2dTransition tr = new Full3dAuto2dTransition();
        long t = 1_000_000L;
        tr.update(true, 2.0, t);

        // Trigger transition and advance halfway through 320ms duration (4 x 40ms = 160ms).
        t = advanceFrames(tr, true, 9.0, t, 4, 40_000_000L);

        assertTrue(tr.isTransitioning());
        assertTrue(tr.shouldDraw2dTiles());
        assertTrue(tr.shouldDraw3d());
        final double midPitch = tr.effectivePitchDeg(35.0);
        assertTrue(midPitch > 55.0 && midPitch < 70.0, "Mid pitch=" + midPitch);

        // Shortest arc from 350° to 0° goes clockwise through 355° (not backward through 175°).
        final double midYaw350 = tr.effectiveYawDeg(350.0);
        assertTrue(midYaw350 > 352.0 && midYaw350 < 358.0, "Shortest arc from 350°=" + midYaw350);

        // Shortest arc from 30° to 0° goes counter-clockwise through 15°.
        final double midYaw30 = tr.effectiveYawDeg(30.0);
        assertTrue(midYaw30 > 12.0 && midYaw30 < 18.0, "Shortest arc from 30°=" + midYaw30);

        // Cross-fade opacity is between 0 and 1 once blend > 0.35.
        final float opacity = tr.threeDOpacity();
        assertTrue(opacity > 0.0f && opacity < 1.0f, "Cross-fade opacity=" + opacity);

        // Finish transition: exact top-down North-up.
        advanceFrames(tr, true, 9.0, t, 6, 40_000_000L);
        assertTrue(tr.isFully2d());
        assertEquals(89.0, tr.effectivePitchDeg(35.0), 1e-6);
        assertEquals(0.0, tr.effectiveYawDeg(350.0), 1e-6);
        assertEquals(0.0f, tr.threeDOpacity(), 1e-6f);
    }

    @Test
    void openingAlreadyZoomedOutSnapsImmediatelyTo2dAndDisablingResets() {
        final Full3dAuto2dTransition tr = new Full3dAuto2dTransition();
        tr.update(true, 16.0, 10_000_000L);
        assertTrue(tr.isFully2d(), "Initial zoomed-out open should snap without tilt flash");
        assertEquals(1.0, tr.blend(), 1e-6);

        // Disabling Auto-2D (e.g. config toggle off) immediately restores pure 3D.
        tr.update(false, 16.0, 20_000_000L);
        assertFalse(tr.isFully2d());
        assertTrue(tr.shouldDraw3d());
        assertEquals(0.0, tr.blend(), 1e-6);
    }
}
