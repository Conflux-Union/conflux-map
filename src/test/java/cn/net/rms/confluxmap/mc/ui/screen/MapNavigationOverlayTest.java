package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.*;

import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner;
import org.junit.jupiter.api.Test;

final class MapNavigationOverlayTest {
    @Test
    void clipSegmentCropsLongRoutesToViewportAndRejectsDisjointSegments() {
        final double[] clipped = MapNavigationOverlay.clipSegment(-5000, 50, 5000, 50, 0, 0, 200, 100);
        assertNotNull(clipped);
        assertEquals(0.0, clipped[0], 1e-6);
        assertEquals(50.0, clipped[1], 1e-6);
        assertEquals(200.0, clipped[2], 1e-6);
        assertEquals(50.0, clipped[3], 1e-6);

        final double[] diagonal = MapNavigationOverlay.clipSegment(-100, -100, 300, 300, 0, 0, 100, 100);
        assertNotNull(diagonal);
        assertEquals(0.0, diagonal[0], 1e-6);
        assertEquals(0.0, diagonal[1], 1e-6);
        assertEquals(100.0, diagonal[2], 1e-6);
        assertEquals(100.0, diagonal[3], 1e-6);

        assertNull(MapNavigationOverlay.clipSegment(-200, -50, -10, -50, 0, 0, 100, 100));
        assertNull(MapNavigationOverlay.clipSegment(0, 200, 200, 200, 0, 0, 100, 100));
    }

    @Test
    void layerMatchesViewDistinguishesNetherRoofFromLowerFloors() {
        assertTrue(MapNavigationOverlay.layerMatchesView(RoutePlanner.Layer.OVERWORLD, MapLayer.SURFACE));
        assertTrue(MapNavigationOverlay.layerMatchesView(RoutePlanner.Layer.ROOF, MapLayer.NETHER_CEILING));
        assertFalse(MapNavigationOverlay.layerMatchesView(RoutePlanner.Layer.LOWER, MapLayer.NETHER_CEILING));
        assertTrue(MapNavigationOverlay.layerMatchesView(RoutePlanner.Layer.LOWER, MapLayer.NETHER_CURRENT));
        assertFalse(MapNavigationOverlay.layerMatchesView(RoutePlanner.Layer.ROOF, MapLayer.NETHER_CURRENT));
        assertTrue(MapNavigationOverlay.layerMatchesView(RoutePlanner.Layer.LOWER, MapLayer.netherSlice(64)));
        assertFalse(MapNavigationOverlay.layerMatchesView(RoutePlanner.Layer.ROOF, MapLayer.netherSlice(64)));
    }
}
