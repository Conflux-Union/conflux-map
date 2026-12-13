package cn.net.rms.confluxmap.mc.ui.screen;

import static cn.net.rms.confluxmap.mc.input.KeybindAction.*;
import static org.junit.jupiter.api.Assertions.*;

import cn.net.rms.confluxmap.compat.Keys;
import org.junit.jupiter.api.Test;

final class MapKeyboardTest {
    @Test
    void diagonalsHaveTheSameSpeedAndOppositeKeysCancel() {
        final var input = new MapKeyboard();
        input.press(MAP_UP, Keys.W, 0);
        final var straight = input.advance(20_000_000);
        input.press(MAP_RIGHT, Keys.D, 20_000_000);
        final var diagonal = input.advance(40_000_000);
        assertTrue(diagonal.x() > 0 && diagonal.z() < 0);
        assertEquals(-straight.z(), Math.hypot(diagonal.x(), diagonal.z()), 1e-9);
        input.press(MAP_DOWN, Keys.S, 40_000_000);
        assertEquals(0, input.advance(60_000_000).z());
        input.release(Keys.S, action -> false);
        assertTrue(input.advance(80_000_000).z() < 0);
        input.reset();
        assertNull(input.advance(90_000_000));
    }

    @Test
    void shiftTabDoesNotZoomAndDimensionRepeatIsIgnored() {
        final var input = new MapKeyboard();
        input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 0);
        assertEquals(0, input.advance(80_000_000).zoomSteps());
        input.cancelShift();
        assertNull(input.advance(200_000_000));
        assertTrue(input.press(MAP_DIMENSION, Keys.R, 0));
        assertFalse(input.press(MAP_DIMENSION, Keys.R, 1));
        assertTrue(input.release(Keys.R, action -> false));
        assertTrue(input.press(MAP_DIMENSION, Keys.R, 2));
    }

    @Test
    void zoomFollowsFlightDirectionAndLimitsLongFrameJumps() {
        final var input = new MapKeyboard();
        input.press(MAP_ZOOM_OUT, Keys.SPACE, 0);
        final double out = input.advance(50_000_000).zoomSteps();
        assertTrue(out > 0);
        input.release(Keys.SPACE, action -> false);
        input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 50_000_000);
        assertEquals(-out, input.advance(900_000_000).zoomSteps(), 1e-9);
    }

    @Test
    void releasingAModifierStopsOnlyTheMatchingChord() {
        final var input = new MapKeyboard();
        input.press(MAP_LEFT, Keys.A, 0);
        input.press(MAP_UP, Keys.W, 0);
        input.release(Keys.LEFT_SHIFT, action -> action == MAP_UP);
        final var motion = input.advance(20_000_000);
        assertEquals(0, motion.z());
        assertTrue(motion.x() < 0);
    }

    @Test
    void tabWrapsBothWaysIncludingInitialAndSingleRowFocus() {
        assertEquals(0, MapKeyboard.nextIndex(-1, 3, false));
        assertEquals(2, MapKeyboard.nextIndex(-1, 3, true));
        assertEquals(0, MapKeyboard.nextIndex(2, 3, false));
        assertEquals(2, MapKeyboard.nextIndex(0, 3, true));
        assertEquals(0, MapKeyboard.nextIndex(0, 1, true));
    }
}
