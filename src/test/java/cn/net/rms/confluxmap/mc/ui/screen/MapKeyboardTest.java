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
        assertNull(input.advance(80_000_000));
        input.cancelShift(true);
        // Repeated Shift key events while Shift stays held for Shift+Tab must not re-arm zoom.
        assertFalse(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 100_000_000));
        assertNull(input.advance(300_000_000));
        // Releasing Shift clears suppression so a fresh Shift press zooms again.
        input.release(Keys.LEFT_SHIFT, action -> false);
        assertTrue(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 400_000_000));
        assertTrue(input.advance(600_000_000).zoomSteps() < 0);

        assertTrue(input.press(MAP_DIMENSION, Keys.R, 0));
        assertFalse(input.press(MAP_DIMENSION, Keys.R, 1));
        assertTrue(input.release(Keys.R, action -> false));
        assertTrue(input.press(MAP_DIMENSION, Keys.R, 2));
    }

    @Test
    void plainTabOrModifierWithoutShiftDoesNotSuppressNextShiftZoom() {
        final var input = new MapKeyboard();
        // Plain Tab / Enter / Ctrl without Shift held must not suppress a subsequent Shift zoom.
        input.cancelShift(false);
        assertTrue(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 0));
        final var motion = input.advance(300_000_000);
        assertNotNull(motion);
        assertTrue(motion.zoomSteps() < 0);

        // Shift+Tab where Shift was held before keyPressed still suppresses OS Shift repeats until release.
        input.reset();
        input.cancelShift(true);
        assertFalse(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 50_000_000));
        input.release(Keys.LEFT_SHIFT, action -> false);
        assertTrue(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 100_000_000));
        assertTrue(input.advance(350_000_000).zoomSteps() < 0);
    }

    @Test
    void dimensionHoldDoesNotSpinMotionOrCorruptLastFrame() {
        final var input = new MapKeyboard();
        assertTrue(input.press(MAP_DIMENSION, Keys.R, 0));
        assertNull(input.advance(100_000_000));
        assertTrue(input.press(MAP_RIGHT, Keys.D, 500_000_000));
        // First motion frame after pressing D should measure from D's press (20ms), not R's press.
        final var motion = input.advance(520_000_000);
        assertNotNull(motion);
        assertEquals(240.0 * 0.02, motion.x(), 1e-6);
    }

    @Test
    void nonMonotonicClockDoesNotMoveBackwardsAndShiftGraceAppliesOnlyToZoom() {
        final var input = new MapKeyboard();
        input.press(MAP_UP, Keys.LEFT_SHIFT, 100_000_000);
        // Rebinding pan to Shift must not incur the 150ms zoom grace delay or cancel on Tab.
        final var up = input.advance(120_000_000);
        assertNotNull(up);
        assertTrue(up.z() < 0);
        input.cancelShift(true);
        assertTrue(input.advance(140_000_000).z() < 0);
        // Backwards clock delta clamps to 0.
        assertEquals(0.0, input.advance(100_000_000).z(), 1e-9);
    }

    @Test
    void cancelMatchingStopsSubsumedPrefixActions() {
        final var input = new MapKeyboard();
        input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 0);
        input.press(MAP_UP, Keys.W, 0);
        input.cancelMatching(action -> action == MAP_ZOOM_IN);
        final var motion = input.advance(200_000_000);
        assertNotNull(motion);
        assertEquals(0.0, motion.zoomSteps(), 1e-9);
        assertTrue(motion.z() < 0);
        // Continued OS Shift repeats while holding Shift after Shift+<key> must stay suppressed until release.
        assertFalse(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 250_000_000));
        input.release(Keys.LEFT_SHIFT, action -> false);
        assertTrue(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 300_000_000));
    }

    @Test
    void clearMotionPreservesShiftSuppressionAndDimensionHandlesUnknownKeycode() {
        final var input = new MapKeyboard();
        input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 0);
        input.cancelShift(true);
        input.clearMotion();
        assertFalse(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 50_000_000));
        input.release(Keys.LEFT_SHIFT, action -> false);
        assertTrue(input.press(MAP_ZOOM_IN, Keys.LEFT_SHIFT, 100_000_000));

        // Scancode-only bindings report Keys.UNKNOWN; repeat suppression must still hold until release.
        assertTrue(input.press(MAP_DIMENSION, Keys.UNKNOWN, 0));
        assertFalse(input.press(MAP_DIMENSION, Keys.UNKNOWN, 1));
        assertTrue(input.release(Keys.UNKNOWN, action -> false));
        assertTrue(input.press(MAP_DIMENSION, Keys.UNKNOWN, 2));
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
        assertEquals(-1, MapKeyboard.nextIndex(0, 0, false));
    }

    @Test
    void panHeldTracksOnlyHeldDirectionalKeys() {
        final var input = new MapKeyboard();
        assertFalse(input.panHeld());
        input.press(MAP_ZOOM_OUT, Keys.SPACE, 0);
        input.press(MAP_DIMENSION, Keys.R, 0);
        assertFalse(input.panHeld());
        input.press(MAP_UP, Keys.W, 0);
        assertTrue(input.panHeld());
        input.release(Keys.W, action -> false);
        assertFalse(input.panHeld());
    }
}
