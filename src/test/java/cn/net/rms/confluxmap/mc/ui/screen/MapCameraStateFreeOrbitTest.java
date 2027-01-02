package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import org.junit.jupiter.api.Test;

final class MapCameraStateFreeOrbitTest {
    private static final int VIEWPORT_WIDTH = 1280;
    private static final int VIEWPORT_HEIGHT = 720;
    private static final double SENSITIVITY = FreeOrbitCamera.DEFAULT_ORBIT_DEGREES_PER_PIXEL;

    private static MapCameraState liteCamera(final CardinalYaw yaw) {
        final MapCameraState camera = new MapCameraState(256.0, -128.0, 0.5);
        camera.setObliqueCenterY(72.0);
        camera.setObliqueMode(true);
        camera.setObliqueYaw(yaw);
        return camera;
    }

    @Test
    void full3dDefaultsAreOffWithDefaultPitchAndNullProjection() {
        final MapCameraState camera = new MapCameraState(0.0, 0.0, 1.0);
        assertFalse(camera.full3dMode());
        assertEquals(0.0, camera.orbitYawDeg(), 0.0);
        assertEquals(FreeOrbitCamera.DEFAULT_PITCH_DEG, camera.orbitPitchDeg(), 0.0);
        assertNull(camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT));

        camera.setObliqueMode(true);
        assertNull(camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT));
    }

    @Test
    void enablingFull3dSeedsOrbitFromLiteYawAndDefaultPitch() {
        final MapCameraState camera = liteCamera(CardinalYaw.EAST);
        camera.setFull3dMode(true);

        assertTrue(camera.full3dMode());
        assertEquals(90.0, camera.orbitYawDeg(), 0.0);
        assertEquals(45.0, camera.orbitPitchDeg(), 0.0);

        final FreeOrbitProjection projection =
            camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT);
        assertNotNull(projection);
        final FreeOrbitCamera orbit = projection.camera();
        assertEquals(256.0, orbit.centerX(), 0.0);
        assertEquals(72.0, orbit.centerY(), 0.0);
        assertEquals(-128.0, orbit.centerZ(), 0.0);
        assertEquals(90.0, orbit.yawDeg(), 0.0);
        assertEquals(45.0, orbit.pitchDeg(), 0.0);
        assertEquals(0.5, orbit.blocksPerPixel(), 0.0);
        assertEquals(VIEWPORT_WIDTH, orbit.viewportWidth(), 0.0);
        assertEquals(VIEWPORT_HEIGHT, orbit.viewportHeight(), 0.0);
        // The camera center always lands on the viewport center.
        final FreeOrbitProjection.ScreenPoint center = projection.project(256.0, 72.0, -128.0);
        assertEquals(VIEWPORT_WIDTH * 0.5, center.x(), 1e-6);
        assertEquals(VIEWPORT_HEIGHT * 0.5, center.y(), 1e-6);
    }

    @Test
    void full3dProjectionRequiresObliqueModeAndUsableViewport() {
        final MapCameraState camera = new MapCameraState(10.0, 20.0, 1.0);
        camera.setFull3dMode(true);
        assertTrue(camera.full3dMode());
        assertNull(camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT));

        camera.setObliqueMode(true);
        assertNotNull(camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT));
        assertNull(camera.buildFreeOrbitProjection(0, VIEWPORT_HEIGHT));
        assertNull(camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, -1));
    }

    @Test
    void orbitDragRotatesYawContinuouslyAndClampsPitch() {
        final MapCameraState camera = liteCamera(CardinalYaw.NORTH);
        camera.setFull3dMode(true);

        camera.rotateOrbitByScreenDelta(10.0, 10.0);
        assertEquals(10.0 * SENSITIVITY, camera.orbitYawDeg(), 1e-9);
        assertEquals(45.0 + 10.0 * SENSITIVITY, camera.orbitPitchDeg(), 1e-9);

        // Positive yaw wraps past 360 into [0, 360).
        camera.rotateOrbitByScreenDelta(360.0 / SENSITIVITY, 0.0);
        assertEquals(10.0 * SENSITIVITY, camera.orbitYawDeg(), 1e-9);

        // Negative yaw wraps below 0 into [0, 360).
        final MapCameraState negative = liteCamera(CardinalYaw.NORTH);
        negative.setFull3dMode(true);
        negative.rotateOrbitByScreenDelta(-10.0 / SENSITIVITY, 0.0);
        assertEquals(350.0, negative.orbitYawDeg(), 1e-9);

        // Pitch clamps to [15, 89].
        camera.rotateOrbitByScreenDelta(0.0, 10_000.0);
        assertEquals(FreeOrbitCamera.MAX_PITCH_DEG, camera.orbitPitchDeg(), 0.0);
        assertEquals(89.0, camera.orbitPitchDeg(), 0.0);
        camera.rotateOrbitByScreenDelta(0.0, -20_000.0);
        assertEquals(FreeOrbitCamera.MIN_PITCH_DEG, camera.orbitPitchDeg(), 0.0);
        assertEquals(15.0, camera.orbitPitchDeg(), 0.0);

        assertThrows(IllegalArgumentException.class, () -> camera.rotateOrbitByScreenDelta(Double.NaN, 0.0));
        assertThrows(IllegalArgumentException.class, () -> camera.rotateOrbitByScreenDelta(0.0, Double.POSITIVE_INFINITY));
    }

    @Test
    void repeatedEnableDoesNotResetOrbitState() {
        final MapCameraState camera = liteCamera(CardinalYaw.SOUTH);
        camera.setFull3dMode(true);
        camera.rotateOrbitByScreenDelta(40.0, 40.0);
        final double yaw = camera.orbitYawDeg();
        final double pitch = camera.orbitPitchDeg();

        camera.setFull3dMode(true);
        assertEquals(yaw, camera.orbitYawDeg(), 0.0);
        assertEquals(pitch, camera.orbitPitchDeg(), 0.0);
    }

    @Test
    void disablingFull3dSnapsLiteYawToNearestCardinalAndPreservesContinuity() {
        final MapCameraState camera = liteCamera(CardinalYaw.EAST);
        camera.setFull3dMode(true);
        // 90 -> 120 degrees: nearest cardinal is still EAST.
        camera.rotateOrbitByScreenDelta(30.0 / SENSITIVITY, 5.0 / SENSITIVITY);
        assertEquals(120.0, camera.orbitYawDeg(), 1e-9);
        assertEquals(50.0, camera.orbitPitchDeg(), 1e-9);

        camera.setFull3dMode(false);
        assertFalse(camera.full3dMode());
        assertEquals(CardinalYaw.EAST, camera.obliqueYaw());
        assertNull(camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT));
        assertTrue(camera.projection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT).isOblique());
        assertEquals(CardinalYaw.EAST, camera.projection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT).yaw());

        // Re-enabling seeds the orbit from the snapped Lite yaw at the default pitch.
        camera.setFull3dMode(true);
        assertEquals(90.0, camera.orbitYawDeg(), 0.0);
        assertEquals(45.0, camera.orbitPitchDeg(), 0.0);
    }

    @Test
    void disablingFull3dRoundsEachQuadrantBoundaryToNearestCardinal() {
        final MapCameraState eastToSouth = liteCamera(CardinalYaw.EAST);
        eastToSouth.setFull3dMode(true);
        eastToSouth.rotateOrbitByScreenDelta(50.0 / SENSITIVITY, 0.0);
        assertEquals(140.0, eastToSouth.orbitYawDeg(), 1e-9);
        eastToSouth.setFull3dMode(false);
        assertEquals(CardinalYaw.SOUTH, eastToSouth.obliqueYaw());

        final MapCameraState westBoundary = liteCamera(CardinalYaw.NORTH);
        westBoundary.setFull3dMode(true);
        // 314 degrees is nearer WEST (44 away) than NORTH (46 away).
        westBoundary.rotateOrbitByScreenDelta(314.0 / SENSITIVITY, 0.0);
        assertEquals(314.0, westBoundary.orbitYawDeg(), 1e-9);
        westBoundary.setFull3dMode(false);
        assertEquals(CardinalYaw.WEST, westBoundary.obliqueYaw());

        final MapCameraState northWrap = liteCamera(CardinalYaw.NORTH);
        northWrap.setFull3dMode(true);
        // 316 degrees wraps to NORTH (44 away vs 46 from WEST).
        northWrap.rotateOrbitByScreenDelta(316.0 / SENSITIVITY, 0.0);
        assertEquals(316.0, northWrap.orbitYawDeg(), 1e-9);
        northWrap.setFull3dMode(false);
        assertEquals(CardinalYaw.NORTH, northWrap.obliqueYaw());
    }

    @Test
    void cpuFallbackProjectionMatchesNearestLite25dProjection() {
        final MapCameraState camera = liteCamera(CardinalYaw.NORTH);
        camera.setFull3dMode(true);
        // 120 degrees rounds to EAST; pitch 70 is not preserved by Lite 2.5D.
        camera.rotateOrbitByScreenDelta(120.0 / SENSITIVITY, 25.0 / SENSITIVITY);
        assertEquals(120.0, camera.orbitYawDeg(), 1e-9);
        assertEquals(70.0, camera.orbitPitchDeg(), 1e-9);

        final MapProjection fallback =
            camera.buildCpuFallbackProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT);
        final MapProjection expected = MapProjection.oblique25d(
            256.0, 72.0, -128.0, CardinalYaw.EAST,
            VIEWPORT_WIDTH, VIEWPORT_HEIGHT, 0.5
        );
        assertEquals(MapProjection.Mode.OBLIQUE_25D, fallback.mode());
        assertEquals(CardinalYaw.EAST, fallback.yaw());
        assertEquals(256.0, fallback.centerX(), 0.0);
        assertEquals(72.0, fallback.centerY(), 0.0);
        assertEquals(-128.0, fallback.centerZ(), 0.0);
        assertEquals(0.5, fallback.blocksPerPixel(), 0.0);
        assertEquals(expected.project(300.0, 80.0, -100.0), fallback.project(300.0, 80.0, -100.0));
        assertEquals(
            expected.screenToWorldAtReferenceY(700.0, 200.0),
            fallback.screenToWorldAtReferenceY(700.0, 200.0)
        );
    }

    @Test
    void cpuFallbackFallsBackToRegularProjectionWhenFull3dIsInactive() {
        final MapCameraState lite = liteCamera(CardinalYaw.WEST);
        final MapProjection liteProjection =
            lite.buildCpuFallbackProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT);
        assertEquals(MapProjection.Mode.OBLIQUE_25D, liteProjection.mode());
        assertEquals(CardinalYaw.WEST, liteProjection.yaw());

        final MapCameraState flat = new MapCameraState(12.0, -34.0, 2.0);
        flat.setFull3dMode(true);
        final MapProjection flatProjection =
            flat.buildCpuFallbackProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT);
        assertEquals(MapProjection.Mode.WORLD_2D, flatProjection.mode());
        assertFalse(flatProjection.isOblique());
        assertNull(flat.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT));
    }

    @Test
    void orbitYawHelpersGpuFallbackAndAuto2dToggleBehaveConsistently() {
        final MapCameraState camera = liteCamera(CardinalYaw.NORTH);
        camera.setFull3dMode(true);
        camera.rotateOrbitYawByDegrees(30.0);
        assertEquals(30.0, camera.orbitYawDeg(), 1e-9);
        assertEquals(CardinalYaw.NORTH, camera.persistedObliqueYaw());
        camera.rotateOrbitYawByDegrees(60.0);
        assertEquals(90.0, camera.orbitYawDeg(), 1e-9);
        assertEquals(CardinalYaw.EAST, camera.persistedObliqueYaw());
        camera.resetOrbitYawNorth();
        assertEquals(0.0, camera.orbitYawDeg(), 1e-9);

        // GPU fallback forces projection() to Lite 2.5D and disables buildFreeOrbitProjection().
        camera.rotateOrbitYawByDegrees(100.0);
        camera.setGpuFallbackActive(true);
        assertNull(camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT));
        final MapProjection fallbackProj = camera.projection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT);
        assertEquals(MapProjection.Mode.OBLIQUE_25D, fallbackProj.mode());
        assertEquals(CardinalYaw.EAST, fallbackProj.yaw());

        // Clear GPU fallback and verify Auto-2D toggle gates far-view 2D transition.
        camera.setGpuFallbackActive(false);
        camera.setScale(12.0);
        camera.setFull3dAuto2dEnabled(true);
        camera.updateAuto2dTransition(true, 1_000_000L);
        assertTrue(camera.isAuto2dSettled());
        assertEquals(MapProjection.Mode.WORLD_2D, camera.projection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT).mode());

        // Turning Auto-2D off immediately restores Full-3D free-orbit even at bpp=12.
        camera.setFull3dAuto2dEnabled(false);
        camera.updateAuto2dTransition(true, 2_000_000L);
        assertFalse(camera.isAuto2dSettled());
        assertNotNull(camera.buildFreeOrbitProjection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT));
        assertEquals(MapProjection.Mode.FREE_ORBIT_3D, camera.projection(VIEWPORT_WIDTH, VIEWPORT_HEIGHT).mode());
    }

    @Test
    void auto2dThresholdAndRememberOrbitPolicyControlZoomCycleAngles() {
        final MapCameraState camera = liteCamera(CardinalYaw.NORTH);
        camera.setFull3dMode(true);
        camera.setFull3dAuto2dEnabled(true);
        camera.setFull3dAuto2dThreshold(16.0);
        camera.setFull3dRememberOrbit(true);
        camera.setOrbitAngles(135.0, 28.0);

        long t = 1_000_000L;
        camera.setScale(1.0);
        camera.updateAuto2dTransition(true, t);
        assertEquals(0.0, camera.auto2dBlend(), 1e-6);

        // At bpp=8.0 with threshold=16.0 (ramp 4..16), map is halfway leveled, not yet settled in 2D.
        camera.setScale(8.0);
        for (int i = 0; i < 8; i++) {
            t += 40_000_000L;
            camera.updateAuto2dTransition(true, t);
        }
        assertFalse(camera.isAuto2dSettled());
        assertEquals(0.5, camera.auto2dBlend(), 1e-6);

        // Zoom out to >= 16.0 -> settles in 2D; with rememberOrbit=true, user orbit stays intact.
        camera.setScale(16.0);
        for (int i = 0; i < 8; i++) {
            t += 40_000_000L;
            camera.updateAuto2dTransition(true, t);
        }
        assertTrue(camera.isAuto2dSettled());
        assertEquals(135.0, camera.orbitYawDeg(), 1e-6);
        assertEquals(28.0, camera.orbitPitchDeg(), 1e-6);

        // Zoom back in -> exact manual orbit restored.
        camera.setScale(1.0);
        for (int i = 0; i < 8; i++) {
            t += 40_000_000L;
            camera.updateAuto2dTransition(true, t);
        }
        assertEquals(135.0, camera.effectiveOrbitYawDeg(), 1e-6);
        assertEquals(28.0, camera.effectiveOrbitPitchDeg(), 1e-6);

        // Disable rememberOrbit: zooming out into 2D resets user orbit back to default (0°, 45°).
        camera.setFull3dRememberOrbit(false);
        camera.setScale(16.0);
        for (int i = 0; i < 8; i++) {
            t += 40_000_000L;
            camera.updateAuto2dTransition(true, t);
        }
        assertTrue(camera.isAuto2dSettled());
        assertEquals(0.0, camera.orbitYawDeg(), 1e-6);
        assertEquals(FreeOrbitCamera.DEFAULT_PITCH_DEG, camera.orbitPitchDeg(), 1e-6);

        // Zooming back into 3D now opens at the default viewing angle.
        camera.setScale(1.0);
        for (int i = 0; i < 8; i++) {
            t += 40_000_000L;
            camera.updateAuto2dTransition(true, t);
        }
        assertEquals(0.0, camera.effectiveOrbitYawDeg(), 1e-6);
        assertEquals(FreeOrbitCamera.DEFAULT_PITCH_DEG, camera.effectiveOrbitPitchDeg(), 1e-6);
    }

    @Test
    void disablingRememberOrbitWhileSettledIn2dResetsImmediatelyAndGatesOrbitDrag() {
        final MapCameraState camera = liteCamera(CardinalYaw.NORTH);
        camera.setFull3dMode(true);
        camera.setFull3dAuto2dEnabled(true);
        camera.setFull3dAuto2dThreshold(8.0);
        camera.setFull3dRememberOrbit(true);
        camera.setOrbitAngles(120.0, 30.0);

        long t = 1_000_000L;
        camera.setScale(1.0);
        camera.updateAuto2dTransition(true, t);
        assertTrue(camera.canOrbitDrag(), "Orbit drag allowed in pure 3D");

        // Zoom out to settle in 2D while rememberOrbit=true.
        camera.setScale(12.0);
        for (int i = 0; i < 8; i++) {
            t += 40_000_000L;
            camera.updateAuto2dTransition(true, t);
        }
        assertTrue(camera.isAuto2dSettled());
        assertFalse(camera.canOrbitDrag(), "Orbit drag must be locked while settled in 2D");
        assertEquals(120.0, camera.orbitYawDeg(), 1e-6);

        // Toggling rememberOrbit=false while already settled must reset orbit immediately (P2-2).
        camera.setFull3dRememberOrbit(false);
        assertEquals(0.0, camera.orbitYawDeg(), 1e-6);
        assertEquals(FreeOrbitCamera.DEFAULT_PITCH_DEG, camera.orbitPitchDeg(), 1e-6);
    }
}
