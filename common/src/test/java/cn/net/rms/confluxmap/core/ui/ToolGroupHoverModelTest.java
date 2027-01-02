package cn.net.rms.confluxmap.core.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.ui.ToolGroupHoverModel.Action;
import cn.net.rms.confluxmap.core.ui.ToolGroupHoverModel.Decision;
import cn.net.rms.confluxmap.core.ui.ToolGroupHoverModel.Rect;
import java.util.List;
import org.junit.jupiter.api.Test;

final class ToolGroupHoverModelTest {
    private static final List<Rect> PRIMARIES = List.of(
        new Rect(100, 0, 22, 22),
        new Rect(100, 25, 22, 22),
        new Rect(100, 50, 22, 22),
        new Rect(100, 75, 22, 22)
    );
    /** WAYPOINTS (group 1) expanded slots: a column to the left of its primary button. */
    private static final List<Rect> WAYPOINT_SLOTS = List.of(
        new Rect(75, 25, 22, 22),
        new Rect(75, 50, 22, 22),
        new Rect(75, 75, 22, 22)
    );

    private static Decision update(
        final ToolGroupHoverModel model,
        final long now,
        final double x,
        final double y,
        final int openGroup,
        final boolean ownedFocus
    ) {
        return update(model, now, x, y, openGroup, WAYPOINT_SLOTS, ownedFocus);
    }

    private static Decision update(
        final ToolGroupHoverModel model,
        final long now,
        final double x,
        final double y,
        final int openGroup,
        final List<Rect> expanded,
        final boolean ownedFocus
    ) {
        return model.update(now, true, x, y, PRIMARIES, openGroup, expanded, ownedFocus);
    }

    @Test
    void disabledReturnsNoneAndDoesNotClose() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        assertEquals(
            Decision.NONE,
            model.update(0L, false, 111, 36, PRIMARIES, 1, WAYPOINT_SLOTS, false)
        );
        // Re-enabling re-evaluates from scratch instead of carrying a stale grace timer.
        assertEquals(
            Decision.open(1),
            model.update(5000L, true, 111, 36, PRIMARIES, -1, List.of(), false)
        );
    }

    @Test
    void hoveringPrimaryOpensImmediately() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        assertEquals(
            Decision.open(1),
            update(model, 0L, 111, 36, -1, false)
        );
    }

    @Test
    void hoveringJustBesidePrimaryAlsoOpens() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        // 2px outside the button is within the 3px forgiving padding.
        assertEquals(
            Decision.open(0),
            update(model, 0L, 98, 11, -1, false)
        );
        // 5px outside is past the padding.
        assertEquals(
            Decision.NONE,
            update(model, 0L, 95, 11, -1, false)
        );
    }

    @Test
    void nearestPrimaryWinsWhenForgivingRegionsOverlap() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        // Between buttons 0 (y 0..22) and 1 (y 25..47), closer to button 1.
        assertEquals(Decision.open(1), update(model, 0L, 111, 24.5, -1, false));
        final ToolGroupHoverModel other = new ToolGroupHoverModel();
        // Closer to button 0.
        assertEquals(Decision.open(0), update(other, 0L, 111, 22.5, -1, false));
    }

    @Test
    void nullPrimarySlotsAreIgnored() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        final List<Rect> primaries = java.util.Arrays.asList(
            null, new Rect(100, 25, 22, 22), null, null
        );
        assertEquals(
            Decision.NONE,
            model.update(0L, true, 111, 11, primaries, -1, List.of(), false)
        );
        assertEquals(
            Decision.open(1),
            model.update(1L, true, 111, 36, primaries, -1, List.of(), false)
        );
    }

    @Test
    void leavingStartsGraceThenClosesOnce() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        assertEquals(Decision.NONE, update(model, 0L, 111, 36, 1, false));
        // Pointer leaves the primary and its sub-buttons onto the map.
        assertEquals(Decision.NONE, update(model, 10L, 400, 300, 1, false));
        assertEquals(Decision.NONE, update(model, 209L, 400, 300, 1, false));
        assertEquals(Decision.close(1), update(model, 210L, 400, 300, 1, false));
        // The caller already applied the close; before its next sync, no duplicate CLOSE.
        assertEquals(Decision.NONE, update(model, 211L, 400, 300, 1, false));
        assertEquals(Decision.NONE, update(model, 212L, 400, 300, -1, false));
    }

    @Test
    void returningDuringGraceCancelsClose() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, 0L, 111, 36, 1, false);
        // Leave: deadline 10 + 200 = 210.
        assertEquals(Decision.NONE, update(model, 10L, 400, 300, 1, false));
        assertEquals(Decision.NONE, update(model, 100L, 400, 300, 1, false));
        // Back over the primary cancels the pending collapse.
        assertEquals(Decision.NONE, update(model, 150L, 111, 36, 1, false));
        assertEquals(Decision.NONE, update(model, 500L, 111, 36, 1, false));
        // Leaving again starts a fresh grace window.
        assertEquals(Decision.NONE, update(model, 510L, 400, 300, 1, false));
        assertEquals(Decision.NONE, update(model, 709L, 400, 300, 1, false));
        assertEquals(Decision.close(1), update(model, 710L, 400, 300, 1, false));
    }

    @Test
    void movingIntoSubButtonStripKeepsGroupOpen() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, 0L, 111, 36, 1, false);
        assertEquals(Decision.NONE, update(model, 10L, 86, 36, 1, false));
        assertEquals(Decision.NONE, update(model, 5000L, 86, 66, 1, false));
    }

    @Test
    void diagonalTravelAcrossGapStaysInsideExpandedArea() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, 0L, 111, 36, 1, false);
        // Diagonal from the primary into the lowest expanded slot, crossing the 3px gap.
        assertEquals(Decision.NONE, update(model, 10L, 99, 45, 1, false));
        assertEquals(Decision.NONE, update(model, 20L, 99, 58, 1, false));
        assertEquals(Decision.NONE, update(model, 30L, 86, 86, 1, false));
        assertEquals(Decision.NONE, update(model, 5000L, 86, 86, 1, false));
    }

    @Test
    void corridorBridgesWideGapBetweenPrimaryAndSubButtons() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        final List<Rect> primaries = List.of(new Rect(200, 40, 22, 22));
        final List<Rect> expanded = List.of(new Rect(100, 40, 22, 22));
        assertEquals(
            Decision.NONE,
            model.update(0L, true, 211, 51, primaries, 0, expanded, false)
        );
        // Inside the horizontal corridor between the two buttons, far from either rect.
        assertEquals(
            Decision.NONE,
            model.update(10L, true, 150, 51, primaries, 0, expanded, false)
        );
        assertEquals(
            Decision.NONE,
            model.update(5000L, true, 150, 51, primaries, 0, expanded, false)
        );
        // Outside the corridor (below its shared-row band) starts the grace timer.
        assertEquals(
            Decision.NONE,
            model.update(5010L, true, 150, 120, primaries, 0, expanded, false)
        );
        assertEquals(
            Decision.close(0),
            model.update(5210L, true, 150, 120, primaries, 0, expanded, false)
        );
    }

    @Test
    void hoveringDifferentPrimarySwitchesImmediatelyDuringGrace() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, 0L, 111, 36, 1, false);
        // Leaving starts group 1's grace deadline at 210.
        assertEquals(Decision.NONE, update(model, 10L, 400, 300, 1, false));
        // Hovering group 2 switches right away instead of waiting for the deadline.
        assertEquals(Decision.open(2), update(model, 50L, 111, 61, 1, false));
    }

    @Test
    void grazingAnotherPrimaryPaddingInsideExpandedAreaKeepsCurrentGroup() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, 0L, 111, 36, 1, false);
        // In the 3px gap beside group 2's button, next to group 1's second sub-button row:
        // the forgiving primary padding is not a deliberate switch.
        assertEquals(Decision.NONE, update(model, 10L, 99, 58, 1, false));
        assertEquals(Decision.NONE, update(model, 5000L, 99, 58, 1, false));
        // A direct hit on group 2's actual button still switches immediately.
        assertEquals(Decision.open(2), update(model, 5010L, 101, 58, 1, false));
    }

    @Test
    void ownedFocusPreventsCloseUntilReleased() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, 0L, 111, 36, 1, false);
        // Pointer is off the panel but an inline input or sub-popup holds focus.
        assertEquals(Decision.NONE, update(model, 10L, 400, 300, 1, true));
        assertEquals(Decision.NONE, update(model, 10_000L, 400, 300, 1, true));
        // Once focus drops, the full grace window runs before collapsing.
        assertEquals(Decision.NONE, update(model, 10_010L, 400, 300, 1, false));
        assertEquals(Decision.NONE, update(model, 10_209L, 400, 300, 1, false));
        assertEquals(Decision.close(1), update(model, 10_210L, 400, 300, 1, false));
    }

    @Test
    void ownedFocusBlocksHoveringAnotherPrimary() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, 0L, 111, 36, 1, false);
        assertEquals(Decision.NONE, update(model, 10L, 111, 61, 1, true));
        assertEquals(Decision.open(2), update(model, 20L, 111, 61, 1, false));
    }

    @Test
    void negativeTimestampsStillHonorCloseGrace() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, -1000L, 111, 36, 1, false);
        assertEquals(Decision.NONE, update(model, -900L, 400, 300, 1, false));
        assertEquals(Decision.NONE, update(model, -701L, 400, 300, 1, false));
        assertEquals(Decision.close(1), update(model, -700L, 400, 300, 1, false));
    }

    @Test
    void explicitCloseSuppressesReopenUntilPointerLeaves() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        model.suppressUntilPointerLeaves(1);
        // Cursor still resting on the button just closed must not reopen it.
        assertEquals(Decision.NONE, update(model, 0L, 111, 36, -1, false));
        assertEquals(Decision.NONE, update(model, 500L, 111, 36, -1, false));
        // Moving off the button clears the suppression...
        assertEquals(Decision.NONE, update(model, 600L, 400, 300, -1, false));
        // ...so hovering it again opens it.
        assertEquals(Decision.open(1), update(model, 700L, 111, 36, -1, false));
    }

    @Test
    void suppressionDoesNotBlockAnotherGroup() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        model.suppressUntilPointerLeaves(1);
        assertEquals(Decision.open(2), update(model, 0L, 111, 61, -1, false));
    }

    @Test
    void expandedRectsAreIgnoredWhileNoGroupIsOpen() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        assertEquals(Decision.NONE, update(model, 0L, 86, 36, -1, false));
    }

    @Test
    void resetDropsPendingCloseAndSuppression() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        update(model, 0L, 111, 36, 1, false);
        model.suppressUntilPointerLeaves(1);
        update(model, 10L, 400, 300, 1, false);
        model.reset();
        // The pending grace from before the reset is gone; a fresh window starts.
        assertEquals(Decision.NONE, update(model, 300L, 400, 300, 1, false));
        assertEquals(Decision.NONE, update(model, 499L, 400, 300, 1, false));
        assertEquals(Decision.close(1), update(model, 500L, 400, 300, 1, false));
    }

    @Test
    void customGraceAndZeroPaddingAreHonored() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel(150L, 0, 0);
        final List<Rect> primaries = List.of(new Rect(100, 0, 22, 22));
        // Exactly on the button opens; one pixel outside does not.
        assertEquals(
            Decision.open(0),
            model.update(0L, true, 100, 0, primaries, -1, List.of(), false)
        );
        assertEquals(
            Decision.NONE,
            model.update(0L, true, 99, 11, primaries, -1, List.of(), false)
        );
        // Custom 150ms grace instead of the 200ms default.
        assertEquals(
            Decision.NONE,
            model.update(10L, true, 400, 300, primaries, 0, List.of(), false)
        );
        assertEquals(
            Decision.close(0),
            model.update(160L, true, 400, 300, primaries, 0, List.of(), false)
        );
    }

    @Test
    void hoverCollapseOrSwitchNeverExitsActiveDrawingTool() {
        assertFalse(ToolGroupHoverModel.exitsDrawingTool(true, false));
    }

    @Test
    void explicitCloseOrSwitchFromDrawingExitsActiveTool() {
        assertTrue(ToolGroupHoverModel.exitsDrawingTool(true, true));
    }

    @Test
    void leavingOtherGroupsNeverExitsDrawingTool() {
        assertFalse(ToolGroupHoverModel.exitsDrawingTool(false, true));
        assertFalse(ToolGroupHoverModel.exitsDrawingTool(false, false));
    }

    @Test
    void hoverCloseDecisionForDrawingGroupIsNotExplicit() {
        final ToolGroupHoverModel model = new ToolGroupHoverModel();
        // DRAWING is group id 2; open it, leave, and let the grace window expire.
        update(model, 0L, 111, 61, 2, false);
        assertEquals(Decision.NONE, update(model, 10L, 400, 300, 2, false));
        final Decision decision = update(model, 210L, 400, 300, 2, false);
        assertEquals(Decision.close(2), decision);
        assertFalse(ToolGroupHoverModel.exitsDrawingTool(true, false));
    }

    @Test
    void actionValuesAreStableForCallers() {
        assertEquals(Action.NONE, Decision.NONE.action());
        assertEquals(-1, Decision.NONE.groupId());
        assertEquals(Action.OPEN, Decision.open(2).action());
        assertEquals(2, Decision.open(2).groupId());
        assertEquals(Action.CLOSE, Decision.close(3).action());
        assertEquals(3, Decision.close(3).groupId());
    }
}
