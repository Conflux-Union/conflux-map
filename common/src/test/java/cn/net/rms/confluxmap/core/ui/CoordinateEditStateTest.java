package cn.net.rms.confluxmap.core.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.util.CoordinateInput;
import org.junit.jupiter.api.Test;

final class CoordinateEditStateTest {
    private static final long T0 = 1_000_000_000L;

    @Test
    void twoClicksInsideTheWindowAtTheSameSpotOpenEditing() {
        final CoordinateEditState state = new CoordinateEditState();

        assertFalse(state.click(100, 470, T0));
        assertFalse(state.isEditing());
        assertTrue(state.click(102, 471, T0 + 120_000_000L));
        state.beginEditing(0, 0);
        assertTrue(state.isEditing());
    }

    @Test
    void slowClicksAndMovedClicksDoNotOpenEditing() {
        final CoordinateEditState state = new CoordinateEditState();

        assertFalse(state.click(100, 470, T0));
        assertFalse(state.click(100, 470, T0 + CoordinateEditState.DOUBLE_CLICK_WINDOW_NANOS + 1));
        assertFalse(state.isEditing());

        assertFalse(state.click(100, 470, T0 + 1_000_000_000L));
        assertFalse(state.click(140, 470, T0 + 1_050_000_000L));
        assertFalse(state.isEditing());
    }

    @Test
    void resetClicksDropsAnUnmatchedFirstPress() {
        final CoordinateEditState state = new CoordinateEditState();

        assertFalse(state.click(100, 470, T0));
        state.resetClicks();

        assertFalse(state.click(100, 470, T0 + 10_000_000L));
        assertFalse(state.isEditing());
    }

    @Test
    void editingPrefillsTheViewCentreSoTheBottomEdgeIsNotJumpedTo() {
        final CoordinateEditState state = new CoordinateEditState();

        state.beginEditing(-3456, -789);

        assertTrue(state.isEditing());
        assertFalse(state.isInvalid());
        assertEquals("-3456, -789", state.text());
        final CoordinateInput.Target target = state.parsedTarget();
        assertNotNull(target);
        assertEquals(-3456, target.blockX());
        assertEquals(-789, target.blockZ());
        assertFalse(target.blockY().isPresent());
    }

    @Test
    void invalidTypingShowsValidationAndKeepsTheEditorOpenOnSubmit() {
        final CoordinateEditState state = new CoordinateEditState();
        state.beginEditing(0, 0);

        state.updateText("30000001 10");
        assertTrue(state.isInvalid());
        assertNull(state.submit());
        assertTrue(state.isEditing());
        assertTrue(state.isInvalid());

        state.updateText("10, 20");
        assertFalse(state.isInvalid());
        assertNotNull(state.parsedTarget());
    }

    @Test
    void submitAcceptsBothTwoAndThreeValueTargetsAndClosesEditing() {
        final CoordinateEditState state = new CoordinateEditState();
        state.beginEditing(0, 0);
        state.updateText("100 64 -200");

        final CoordinateInput.Target target = state.submit();

        assertNotNull(target);
        assertEquals(100, target.blockX());
        assertEquals(-200, target.blockZ());
        assertEquals(64, target.blockY().orElseThrow());
        assertFalse(state.isEditing());
        assertFalse(state.isInvalid());
        assertEquals("", state.text());

        state.beginEditing(0, 0);
        state.updateText("100, -200");
        final CoordinateInput.Target flat = state.submit();
        assertNotNull(flat);
        assertEquals(100, flat.blockX());
        assertEquals(-200, flat.blockZ());
        assertFalse(flat.blockY().isPresent());
    }

    @Test
    void cancelClearsEditingValidationAndBufferedText() {
        final CoordinateEditState state = new CoordinateEditState();
        state.beginEditing(12, 34);
        state.updateText("not coordinates");
        assertTrue(state.isInvalid());

        state.cancel();

        assertFalse(state.isEditing());
        assertFalse(state.isInvalid());
        assertEquals("", state.text());
        assertFalse(state.click(100, 470, T0));
        assertTrue(state.click(100, 470, T0 + 20_000_000L));
    }
}
