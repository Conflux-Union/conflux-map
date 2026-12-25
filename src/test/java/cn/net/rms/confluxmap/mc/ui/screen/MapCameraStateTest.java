package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import org.junit.jupiter.api.Test;

final class MapCameraStateTest {
    @Test
    void world2dProjectionMatchesTheSharedProjectionFormula() {
        final MapCameraState camera = new MapCameraState(100.0, -50.0, 2.0);
        final MapProjection actual = camera.projection(800, 600);
        final MapProjection expected = MapProjection.world2d(100.0, -50.0, 800, 600, 2.0);
        assertEquals(expected.mode(), actual.mode());
        assertEquals(expected.project(120.0, 80.0, -10.0), actual.project(120.0, 80.0, -10.0));
        assertEquals(expected.screenToWorldAtReferenceY(410.0, 320.0), actual.screenToWorldAtReferenceY(410.0, 320.0));
    }

    @Test
    void panByScreenDeltaMovesCenterOppositeTheDragAtCurrentScale() {
        final MapCameraState camera = new MapCameraState(100.0, -50.0, 2.0);
        camera.panByScreenDelta(15.0, -8.0, 800, 600);
        assertEquals(100.0 - 15.0 * 2.0, camera.centerX(), 1e-9);
        assertEquals(-50.0 + 8.0 * 2.0, camera.centerZ(), 1e-9);
        assertEquals(2.0, camera.scale(), 1e-12);
    }

    @Test
    void zoomAtCursorKeepsTheWorldPointUnderTheCursorPinned() {
        final MapCameraState camera = new MapCameraState(40.0, -25.0, 2.0);
        final int viewportWidth = 800;
        final int viewportHeight = 600;
        final double mouseX = 610.0;
        final double mouseY = 180.0;
        final MapProjection.WorldPoint before = camera.projection(viewportWidth, viewportHeight)
            .screenToWorldAtReferenceY(mouseX, mouseY);

        assertTrue(camera.zoomAtCursor(mouseX, mouseY, viewportWidth, viewportHeight, 1.0, 1.26, s -> s));
        assertEquals(2.0 / 1.26, camera.scale(), 1e-12);

        final MapProjection.ScreenPoint after = camera.projection(viewportWidth, viewportHeight)
            .projectAtReferenceY(before.x(), before.z());
        assertEquals(mouseX, after.x(), 0.01);
        assertEquals(mouseY, after.y(), 0.01);

        // Wheel down zooms back out, still anchored to the cursor.
        final MapProjection.WorldPoint underZoomed = camera.projection(viewportWidth, viewportHeight)
            .screenToWorldAtReferenceY(mouseX, mouseY);
        assertTrue(camera.zoomAtCursor(mouseX, mouseY, viewportWidth, viewportHeight, -1.0, 1.26, s -> s));
        assertEquals(2.0, camera.scale(), 1e-12);
        final MapProjection.ScreenPoint restored = camera.projection(viewportWidth, viewportHeight)
            .projectAtReferenceY(underZoomed.x(), underZoomed.z());
        assertEquals(mouseX, restored.x(), 0.01);
        assertEquals(mouseY, restored.y(), 0.01);
    }

    @Test
    void zoomAtCursorHonorsTheClampAndReportsNoChangeWhenPinnedAtLimit() {
        final MapCameraState camera = new MapCameraState(0.0, 0.0, 1.0);
        assertFalse(camera.zoomAtCursor(400.0, 300.0, 800, 600, 1.0, 1.26, s -> 1.0));
        assertEquals(1.0, camera.scale(), 1e-12);
        assertEquals(0.0, camera.centerX(), 1e-12);
        assertEquals(0.0, camera.centerZ(), 1e-12);
    }

    @Test
    void obliqueParametersAreReservedWithNorthDefaultAndDriveAnObliqueProjection() {
        final MapCameraState camera = new MapCameraState(256.0, -128.0, 0.5);
        assertFalse(camera.obliqueMode());
        assertEquals(64.0, camera.obliqueCenterY(), 0.0);
        assertEquals(CardinalYaw.NORTH, camera.obliqueYaw());
        assertFalse(camera.projection(1280, 720).isOblique());

        camera.setObliqueMode(true);
        camera.setObliqueYaw(CardinalYaw.EAST);
        final MapProjection oblique = camera.projection(1280, 720);
        assertTrue(oblique.isOblique());
        assertEquals(0.5, oblique.blocksPerPixel(), 0.0);
        assertEquals(CardinalYaw.EAST, oblique.yaw());
        assertEquals(64.0, oblique.centerY(), 0.0);
        // The camera center always lands on the viewport center in oblique mode too.
        final MapProjection.ScreenPoint center = oblique.project(256.0, 64.0, -128.0);
        assertEquals(640.0f, center.x(), 1e-3f);
        assertEquals(360.0f, center.y(), 1e-3f);

        camera.setObliqueYaw(null);
        assertEquals(CardinalYaw.NORTH, camera.obliqueYaw());
    }

    @Test
    void explicitObliqueFlagKeepsStoredPreferenceWhileForcing2dPasses() {
        final MapCameraState camera = new MapCameraState(256.0, -128.0, 0.5);
        camera.setObliqueMode(true);
        camera.setObliqueYaw(CardinalYaw.EAST);

        final MapProjection forced2d = camera.projection(false, 256.0, -128.0, 1280, 720);
        assertFalse(forced2d.isOblique());
        assertEquals(MapProjection.world2d(256.0, -128.0, 1280, 720, 0.5).mode(), forced2d.mode());

        // The stored 2.5D preference survives embedded/timeline/biome fallbacks untouched.
        assertTrue(camera.obliqueMode());
        assertEquals(CardinalYaw.EAST, camera.obliqueYaw());
        assertTrue(camera.projection(true, 256.0, -128.0, 1280, 720).isOblique());
        assertTrue(camera.projection(1280, 720).isOblique());
    }

    @Test
    void obliquePanAndZoomFollowTheRotatedProjection() {
        final MapCameraState camera = new MapCameraState(256.0, -128.0, 0.5);
        camera.setObliqueCenterY(72.0);
        camera.setObliqueMode(true);
        camera.setObliqueYaw(CardinalYaw.EAST);
        final MapProjection before = camera.projection(1280, 720);
        final MapProjection.WorldPoint expected = before.screenPanToWorldDelta(-20.0, -30.0);

        camera.panByScreenDelta(20.0, 30.0, 1280, 720, true);
        assertEquals(256.0 + expected.x(), camera.centerX(), 1e-9);
        assertEquals(-128.0 + expected.z(), camera.centerZ(), 1e-9);

        final double mouseX = 812.0;
        final double mouseY = 245.0;
        final MapProjection.WorldPoint underCursor =
            camera.projection(1280, 720).screenToWorldAtReferenceY(mouseX, mouseY);
        assertTrue(camera.zoomAtCursor(
            mouseX, mouseY, 1280, 720, 1.0, 1.26, s -> s * 0.8, true
        ));
        final MapProjection.ScreenPoint after = camera.projection(1280, 720)
            .projectAtReferenceY(underCursor.x(), underCursor.z());
        assertEquals(mouseX, after.x(), 0.05);
        assertEquals(mouseY, after.y(), 0.05);
    }

    @Test
    void pickCacheIsScopedToCursorAndInvalidatedByCameraChanges() {
        final MapCameraState camera = new MapCameraState(0.0, 0.0, 1.0);
        assertFalse(camera.hasCachedPick(10, 20));
        camera.rememberPick(10, 20, null);
        assertTrue(camera.hasCachedPick(10, 20));
        assertFalse(camera.hasCachedPick(11, 20));
        camera.setObliqueMode(true);
        assertFalse(camera.hasCachedPick(10, 20));
        camera.rememberPick(10, 20, null);
        camera.setCenter(5.0, 6.0);
        assertFalse(camera.hasCachedPick(10, 20));
    }
}
