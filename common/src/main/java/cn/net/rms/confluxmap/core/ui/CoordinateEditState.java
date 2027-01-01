package cn.net.rms.confluxmap.core.ui;

import cn.net.rms.confluxmap.core.util.CoordinateInput;

/**
 * Pure state machine behind the bottom-coordinate readout: double-click recognition, inline
 * editing, validation, submit and cancel. Time is supplied by the caller so the behaviour stays
 * deterministic in tests.
 */
public final class CoordinateEditState {
    /** Maximum delay between the two presses of a readout double click. */
    public static final long DOUBLE_CLICK_WINDOW_NANOS = 250_000_000L;
    /** Maximum pointer travel between the two presses of a readout double click. */
    public static final double DOUBLE_CLICK_SLOP_PX = 5.0;

    private boolean editing;
    private boolean invalid;
    private String text = "";
    private boolean hasClick;
    private long clickNanos;
    private double clickX;
    private double clickY;

    public boolean isEditing() {
        return editing;
    }

    /** True while the editor is open and the current text cannot be parsed as a target. */
    public boolean isInvalid() {
        return editing && invalid;
    }

    public String text() {
        return text;
    }

    /** The parsed target for the current text, or null when it is not valid. */
    public CoordinateInput.Target parsedTarget() {
        return CoordinateInput.parseTarget(text);
    }

    /**
     * Records one left click on the readout. Returns true only when this press completes a
     * double click (second press inside the time and movement slop); the caller then opens the
     * inline editor.
     */
    public boolean click(final double x, final double y, final long nowNanos) {
        if (editing) {
            return false;
        }
        final boolean doubleClick = hasClick
            && nowNanos >= clickNanos
            && nowNanos - clickNanos <= DOUBLE_CLICK_WINDOW_NANOS
            && Math.hypot(x - clickX, y - clickY) <= DOUBLE_CLICK_SLOP_PX;
        if (doubleClick) {
            clearClick();
            return true;
        }
        hasClick = true;
        clickNanos = nowNanos;
        clickX = x;
        clickY = y;
        return false;
    }

    /** Forgets an unmatched first press (for example after a click elsewhere on the map). */
    public void resetClicks() {
        clearClick();
    }

    /**
     * Opens the inline editor prefilled with the current map-view centre rather than the cursor
     * position: by the time the pointer reaches the bottom readout it maps to the bottom edge of
     * the map, which would otherwise make the jump unexpectedly land there.
     */
    public void beginEditing(final int centerBlockX, final int centerBlockZ) {
        editing = true;
        invalid = false;
        text = CoordinateInput.formatTarget(centerBlockX, centerBlockZ);
        clearClick();
    }

    /** Updates the buffer as the user types and re-evaluates validation immediately. */
    public void updateText(final String value) {
        text = value == null ? "" : value;
        invalid = CoordinateInput.parseTarget(text) == null;
    }

    /**
     * Confirms the edit. Returns the jump target and closes the editor when valid; returns null
     * and keeps editing (marked invalid) when the text cannot be parsed.
     */
    public CoordinateInput.Target submit() {
        if (!editing) {
            return null;
        }
        final CoordinateInput.Target target = CoordinateInput.parseTarget(text);
        if (target == null) {
            invalid = true;
            return null;
        }
        editing = false;
        invalid = false;
        text = "";
        clearClick();
        return target;
    }

    /** Abandons the edit, clearing the buffer and validation state. */
    public void cancel() {
        editing = false;
        invalid = false;
        text = "";
        clearClick();
    }

    private void clearClick() {
        hasClick = false;
    }
}
