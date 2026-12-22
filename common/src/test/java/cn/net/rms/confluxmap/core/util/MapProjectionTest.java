package cn.net.rms.confluxmap.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class MapProjectionTest {

    @Test
    void world2dMatchesClassicOrthographicFormula() {
        final MapProjection proj = MapProjection.world2d(100.0, -50.0, 800.0, 600.0, 2.0);
        final MapProjection.ScreenPoint p = proj.project(120.0, -10.0);
        assertEquals(410.0f, p.x(), 1e-4f);
        assertEquals(320.0f, p.y(), 1e-4f);

        final MapProjection.WorldPoint back = proj.screenToWorld(p.x(), p.y());
        assertEquals(120.0, back.x(), 1e-6);
        assertEquals(-10.0, back.z(), 1e-6);
    }

    @Test
    void panZoomAndVisibleBoundsWorkAcrossNegativeCoordinates() {
        final MapProjection proj = MapProjection.world2d(-100.0, 50.0, 800.0, 600.0, 2.0);
        final MapProjection.WorldPoint delta = proj.screenPanToWorldDelta(-15.0, 20.0);
        assertEquals(-30.0, delta.x(), 1e-9);
        assertEquals(40.0, delta.z(), 1e-9);

        final MapProjection.WorldPoint before = proj.screenToWorld(520.0, 210.0);
        final MapProjection.WorldPoint newCenter =
            proj.zoomAnchoredCenter(520.0, 210.0, 400.0, 300.0, 0.5);
        final MapProjection zoomed = MapProjection.world2d(
            newCenter.x(), newCenter.z(), 800.0, 600.0, 0.5
        );
        final MapProjection.ScreenPoint after = zoomed.project(before.x(), before.z());
        assertEquals(520.0f, after.x(), 1e-4f);
        assertEquals(210.0f, after.y(), 1e-4f);

        final MapProjection.WorldBlockBounds bounds = proj.visibleWorldBlockBounds();
        assertEquals(-900, bounds.minX());
        assertEquals(700, bounds.maxX());
        assertEquals(-550, bounds.minZ());
        assertEquals(650, bounds.maxZ());
    }

    @Test
    void rejectsInvalidScaleAndViewportDimensions() {
        assertThrows(IllegalArgumentException.class, () -> MapProjection.world2d(0, 0, 100, 100, 0));
        assertThrows(IllegalArgumentException.class, () -> MapProjection.world2d(0, 0, 100, 100, -1));
        assertThrows(
            IllegalArgumentException.class,
            () -> MapProjection.world2d(0, 0, 100, 100, Double.NaN)
        );
        assertThrows(IllegalArgumentException.class, () -> MapProjection.world2d(0, 0, -1, 100, 1));
        final MapProjection valid = MapProjection.world2d(0, 0, 100, 100, 1);
        assertThrows(
            IllegalArgumentException.class,
            () -> valid.zoomAnchoredCenter(50, 50, 50, 50, 0)
        );
    }
}
