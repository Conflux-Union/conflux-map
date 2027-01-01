package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import org.junit.jupiter.api.Test;

final class FullscreenZoomLabelTest {
    @Test
    void displaysTheInverseBlocksPerPixelAsAZoomMultiplier() {
        assertEquals("1.00x", FullscreenZoomLabel.format(1.0));
        assertEquals("0.25x", FullscreenZoomLabel.format(4.0));
        assertEquals("0.0625x", FullscreenZoomLabel.format(16.0));
        assertEquals("0.03125x", FullscreenZoomLabel.format(32.0));
        assertEquals("0.015625x", FullscreenZoomLabel.format(64.0));
        assertEquals("0.0125x", FullscreenZoomLabel.format(80.0));
        assertEquals(0.125, FullscreenZoomLabel.multiplier(8.0));
        assertTrue(FullscreenZoomLabel.isAtOrBelow(8.0, 0.125));
        assertTrue(FullscreenZoomLabel.isAtOrBelow(16.0, 0.125));
        assertFalse(FullscreenZoomLabel.isAtOrBelow(4.0, 0.125));
        assertFalse(FullscreenZoomLabel.isAtOrBelow(16.0, 0.0));
    }

    @Test
    void defaultStructureHideZoomKeepsDefaultOpenZoomVisibleAndHidesQuarterZoom() {
        final double threshold = ConfluxConfig.DEFAULT_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM;

        assertFalse(FullscreenZoomLabel.isAtOrBelow(2.0, threshold));
        assertTrue(FullscreenZoomLabel.isAtOrBelow(4.0, threshold));
        assertTrue(FullscreenZoomLabel.isAtOrBelow(8.0, threshold));
    }
}
