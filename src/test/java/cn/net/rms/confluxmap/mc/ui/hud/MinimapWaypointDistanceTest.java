package cn.net.rms.confluxmap.mc.ui.hud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The waypoint visibility distance ({@code config.waypointRenderDistance})
 * is an in-world HUD cutoff only. The minimap must keep every waypoint in the
 * dimension addressable through its edge indicator, so the minimap renderer
 * must not consume that setting at all.
 */
final class MinimapWaypointDistanceTest {
    private static final float EPS = 1e-4f;

    @Test
    void farWaypointClampsToTheSquareFrameEdgeInsteadOfVanishing() {
        final MinimapMarkerPainter.WaypointMarkerOffset offset = MinimapMarkerPainter.waypointMarkerOffset(
            5000.0, 0.0, 0.5f, 1f, 0f, 60f, false, true
        );

        // Any distance the world cutoff could hide must still land on the frame.
        assertEquals(60f, offset.x(), EPS);
        assertEquals(0f, offset.y(), EPS);
    }

    @Test
    void farWaypointClampsToTheCircleFrameRadius() {
        final MinimapMarkerPainter.WaypointMarkerOffset offset = MinimapMarkerPainter.waypointMarkerOffset(
            5000.0, 5000.0, 0.5f, 1f, 0f, 60f, true, true
        );

        assertEquals(60f / (float) Math.sqrt(2), offset.x(), EPS);
        assertEquals(60f / (float) Math.sqrt(2), offset.y(), EPS);
    }

    @Test
    void offFrameWaypointIsSkippedWhenEdgeIndicatorsAreDisabled() {
        assertNull(MinimapMarkerPainter.waypointMarkerOffset(
            5000.0, 0.0, 0.5f, 1f, 0f, 60f, false, false
        ));
    }

    @Test
    void inFrameWaypointKeepsItsExactRotatedOffset() {
        final MinimapMarkerPainter.WaypointMarkerOffset offset = MinimapMarkerPainter.waypointMarkerOffset(
            40.0, -20.0, 0.5f, 1f, 0f, 60f, false, true
        );

        assertEquals(20f, offset.x(), EPS);
        assertEquals(-10f, offset.y(), EPS);
    }

    @Test
    void rotationMovesTheOffsetBeforeClamping() {
        final float cos = (float) Math.cos(Math.PI / 4);
        final float sin = (float) Math.sin(Math.PI / 4);
        final MinimapMarkerPainter.WaypointMarkerOffset inFrame = MinimapMarkerPainter.waypointMarkerOffset(
            80.0, 0.0, 0.5f, cos, sin, 60f, false, true
        );

        assertTrue(Math.hypot(inFrame.x(), inFrame.y()) < 60f + EPS);
    }
}
