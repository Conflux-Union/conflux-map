package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class MapEdgeScrollTest {
    private static final int W_SCALE2 = 960;
    private static final int H_SCALE2 = 540;

    @Test
    void cardinalEdgesPanInMatchingDirectionsAndInteriorStaysStill() {
        final var scroll = new MapEdgeScroll();
        final List<MapEdgeScroll.ExclusionRect> none = List.of();

        // Center of viewport: no motion.
        assertNull(scroll.advance(480, 270, W_SCALE2, H_SCALE2, none, 0));
        assertNull(scroll.advance(480, 270, W_SCALE2, H_SCALE2, none, 20_000_000L));

        // Left edge: arm on first frame, pan negative X on second.
        assertNull(scroll.advance(0, 270, W_SCALE2, H_SCALE2, none, 40_000_000L));
        final var left = scroll.advance(0, 270, W_SCALE2, H_SCALE2, none, 60_000_000L);
        assertNotNull(left);
        assertTrue(left.x() < 0 && left.z() == 0);

        // Right edge: symmetric magnitude, positive X.
        scroll.reset();
        assertNull(scroll.advance(W_SCALE2 - 1, 270, W_SCALE2, H_SCALE2, none, 100_000_000L));
        final var right = scroll.advance(W_SCALE2 - 1, 270, W_SCALE2, H_SCALE2, none, 120_000_000L);
        assertNotNull(right);
        assertEquals(-left.x(), right.x(), 1e-9);
        assertEquals(0.0, right.z(), 1e-9);

        // Top edge: negative Z.
        scroll.reset();
        assertNull(scroll.advance(480, 0, W_SCALE2, H_SCALE2, none, 200_000_000L));
        final var top = scroll.advance(480, 0, W_SCALE2, H_SCALE2, none, 220_000_000L);
        assertNotNull(top);
        assertEquals(0.0, top.x(), 1e-9);
        assertTrue(top.z() < 0);

        // Bottom edge: symmetric magnitude, positive Z.
        scroll.reset();
        assertNull(scroll.advance(480, H_SCALE2 - 1, W_SCALE2, H_SCALE2, none, 300_000_000L));
        final var bottom = scroll.advance(480, H_SCALE2 - 1, W_SCALE2, H_SCALE2, none, 320_000_000L);
        assertNotNull(bottom);
        assertEquals(0.0, bottom.x(), 1e-9);
        assertEquals(-top.z(), bottom.z(), 1e-9);
    }

    @Test
    void speedRampsUpTowardBorderAndCornerDiagonalIsNormalized() {
        final var scroll = new MapEdgeScroll();
        final List<MapEdgeScroll.ExclusionRect> none = List.of();
        final double band = MapEdgeScroll.edgeBand(W_SCALE2, H_SCALE2);

        // Near inner boundary of left band: slower than at x = 0.
        final double innerX = band - 1.0;
        assertNull(scroll.advance(innerX, 270, W_SCALE2, H_SCALE2, none, 0));
        final var slow = scroll.advance(innerX, 270, W_SCALE2, H_SCALE2, none, 20_000_000L);
        assertNotNull(slow);

        scroll.reset();
        assertNull(scroll.advance(0, 270, W_SCALE2, H_SCALE2, none, 40_000_000L));
        final var fast = scroll.advance(0, 270, W_SCALE2, H_SCALE2, none, 60_000_000L);
        assertNotNull(fast);
        assertTrue(Math.abs(slow.x()) < Math.abs(fast.x()));

        // Top-left corner (0, 0): diagonal speed equals straight max speed, not sqrt(2) times.
        scroll.reset();
        assertNull(scroll.advance(0, 0, W_SCALE2, H_SCALE2, none, 100_000_000L));
        final var corner = scroll.advance(0, 0, W_SCALE2, H_SCALE2, none, 120_000_000L);
        assertNotNull(corner);
        assertTrue(corner.x() < 0 && corner.z() < 0);
        assertEquals(Math.abs(fast.x()), Math.hypot(corner.x(), corner.z()), 1e-9);
    }

    @Test
    void buttonSafeZoneBlocksEdgeScrollAtEveryGuiScale() {
        // 1920x1080 across GUI scales 1x, 2x, 3x, 4x plus a small 854x480@3x window.
        final int[][] viewports = {
            {1920, 1080},
            {960, 540},
            {640, 360},
            {480, 270},
            {285, 160}
        };
        for (final int[] vp : viewports) {
            final int w = vp[0];
            final int h = vp[1];
            final double pad = MapEdgeScroll.safeZonePadding(w, h);
            assertTrue(pad >= 6.0, "Safe-zone padding must bridge MARGIN=6 at " + w + "x" + h);

            // Simulate a right-edge toolbar button at x = [w - 6 - 22, w - 6], y = [20, 42].
            final var button = new MapEdgeScroll.ExclusionRect(w - 28, 20, w - 6, 42);
            final List<MapEdgeScroll.ExclusionRect> exclusions = List.of(button);
            final var scroll = new MapEdgeScroll();

            // Hovering at the extreme right border (w - 1) beside the button must be suppressed.
            assertNull(scroll.advance(w - 1, 30, w, h, exclusions, 0));
            assertNull(scroll.advance(w - 1, 30, w, h, exclusions, 20_000_000L));

            // Hovering just below the button within safe-zone padding must also be suppressed.
            assertNull(scroll.advance(w - 1, 42 + pad - 0.5, w, h, exclusions, 40_000_000L));
            assertNull(scroll.advance(w - 1, 42 + pad - 0.5, w, h, exclusions, 60_000_000L));

            // Hovering on the right edge well below the safe zone must trigger right panning.
            final double clearY = Math.min(h - 1, 42 + pad + 10);
            if (clearY < h) {
                assertNull(scroll.advance(w - 1, clearY, w, h, exclusions, 80_000_000L));
                final var motion = scroll.advance(w - 1, clearY, w, h, exclusions, 100_000_000L);
                assertNotNull(motion, "Expected right edge scroll clear of button at " + w + "x" + h);
                assertTrue(motion.x() > 0);
            }
        }
    }

    @Test
    void physicalBandAndSafeZoneStayConsistentAcross1080pGuiScales() {
        // On 1920x1080, GUI scale s gives viewport (1920/s, 1080/s).
        // Physical size = guiPx * s should remain nearly constant across scales 1..4.
        final double physBand1 = MapEdgeScroll.edgeBand(1920, 1080) * 1.0;
        final double physBand2 = MapEdgeScroll.edgeBand(960, 540) * 2.0;
        final double physBand3 = MapEdgeScroll.edgeBand(640, 360) * 3.0;
        final double physBand4 = MapEdgeScroll.edgeBand(480, 270) * 4.0;
        assertEquals(physBand2, physBand3, 1e-6);
        assertEquals(physBand3, physBand4, 1e-6);
        assertTrue(Math.abs(physBand1 - physBand2) <= 1.0);

        final double physPad2 = MapEdgeScroll.safeZonePadding(960, 540) * 2.0;
        final double physPad3 = MapEdgeScroll.safeZonePadding(640, 360) * 3.0;
        final double physPad4 = MapEdgeScroll.safeZonePadding(480, 270) * 4.0;
        assertEquals(physPad2, physPad3, 1e-6);
        assertEquals(physPad3, physPad4, 1e-6);
    }

    @Test
    void futureEdgeUiProviderAndCustomExtraPaddingAreRespected() {
        // Simulate a future starred-waypoint marker docked on the left edge with extra safe-zone padding.
        final MapEdgeScroll.ExclusionZoneProvider starredWaypoints = sink ->
            sink.accept(new MapEdgeScroll.ExclusionRect(6, 200, 28, 222, 20.0));

        final List<MapEdgeScroll.ExclusionRect> exclusions = new ArrayList<>();
        starredWaypoints.collectExclusions(exclusions::add);

        final var scroll = new MapEdgeScroll();
        // Default padding at 960x540 is 13.5, but custom extraPadding is 20.0:
        // y = 222 + 18 = 240 is outside default padding yet inside custom padding -> suppressed.
        assertNull(scroll.advance(0, 240, W_SCALE2, H_SCALE2, exclusions, 0));
        assertNull(scroll.advance(0, 240, W_SCALE2, H_SCALE2, exclusions, 20_000_000L));

        // Moving outside the 20px custom safe zone (y = 250) allows left edge scrolling.
        assertNull(scroll.advance(0, 250, W_SCALE2, H_SCALE2, exclusions, 40_000_000L));
        final var motion = scroll.advance(0, 250, W_SCALE2, H_SCALE2, exclusions, 60_000_000L);
        assertNotNull(motion);
        assertTrue(motion.x() < 0);
    }

    @Test
    void outOfViewportClampsLongFramesAndHandlesBackwardsClock() {
        final var scroll = new MapEdgeScroll();
        final List<MapEdgeScroll.ExclusionRect> none = List.of();

        // Out of viewport coordinates (e.g. renderMapBackdrop passing -1, -1 or cursor leaving window).
        assertNull(scroll.advance(-1, -1, W_SCALE2, H_SCALE2, none, 0));
        assertNull(scroll.advance(W_SCALE2, 100, W_SCALE2, H_SCALE2, none, 20_000_000L));

        // Arm then simulate a huge 1-second frame stall -> clamped to 50ms.
        assertNull(scroll.advance(0, 270, W_SCALE2, H_SCALE2, none, 100_000_000L));
        final var stalled = scroll.advance(0, 270, W_SCALE2, H_SCALE2, none, 1_100_000_000L);
        assertNotNull(stalled);
        final double expectedMax = MapEdgeScroll.maxPixelsPerSecond(W_SCALE2, H_SCALE2) * 0.05;
        assertEquals(-expectedMax, stalled.x(), 1e-9);

        // Non-monotonic clock delta does not move backwards.
        assertNull(scroll.advance(0, 270, W_SCALE2, H_SCALE2, none, 900_000_000L));
    }
}
