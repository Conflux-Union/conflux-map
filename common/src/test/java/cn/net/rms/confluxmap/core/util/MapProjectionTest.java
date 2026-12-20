package cn.net.rms.confluxmap.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
