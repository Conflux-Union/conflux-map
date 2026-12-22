package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.testsupport.BytecodeMethods;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A minimized window makes vanilla report the pointer at Integer.MAX_VALUE on every axis. The
 * footer readout resolved that to the corner tile of the int range and asked the predicted plane
 * for it on every frame, where the sample overflowed.
 */
final class MapInfoLabelsTest {
    private static final int WIDTH = 854;
    private static final int HEIGHT = 480;

    @Test
    void pointerAnywhereOnTheScreenIncludingItsEdgesIsOnScreen() {
        assertTrue(MapInfoLabels.cursorOnScreen(0, 0, WIDTH, HEIGHT));
        assertTrue(MapInfoLabels.cursorOnScreen(WIDTH, HEIGHT, WIDTH, HEIGHT));
        assertTrue(MapInfoLabels.cursorOnScreen(WIDTH, 100, WIDTH, HEIGHT));
        assertTrue(MapInfoLabels.cursorOnScreen(100, HEIGHT, WIDTH, HEIGHT));
    }

    @Test
    void pointerPastAnEdgeIsOffScreen() {
        assertFalse(MapInfoLabels.cursorOnScreen(-1, 100, WIDTH, HEIGHT));
        assertFalse(MapInfoLabels.cursorOnScreen(WIDTH + 1, 100, WIDTH, HEIGHT));
        assertFalse(MapInfoLabels.cursorOnScreen(100, -1, WIDTH, HEIGHT));
        assertFalse(MapInfoLabels.cursorOnScreen(100, HEIGHT + 1, WIDTH, HEIGHT));
        assertFalse(MapInfoLabels.cursorOnScreen(Integer.MAX_VALUE, Integer.MAX_VALUE, WIDTH, HEIGHT));
    }

    @Test
    void cursorReadoutDropsAnOffScreenPointerBeforeResolvingABiomeFromIt() throws IOException {
        final List<String> body = BytecodeMethods.trace(MapInfoLabels.class, "drawCursorCoords");
        final int guardAt = body.indexOf("cursorOnScreen");
        assertTrue(
            guardAt >= 0 && guardAt < body.indexOf("cursorBiomeName"),
            "the cursor readout must drop an off-screen pointer before it resolves a biome from it"
        );
    }
}
