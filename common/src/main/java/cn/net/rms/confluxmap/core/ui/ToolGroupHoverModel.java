package cn.net.rms.confluxmap.core.ui;

import java.util.List;

/**
 * Pure hover-region and close-grace state machine for the fullscreen map's right-side
 * tool-group expansion lists. When enabled, hovering a primary group button (or the few
 * pixels next to it) opens that group immediately; hovering another primary group switches
 * to it; and moving the pointer off both the primary button and its expanded sub-button
 * area collapses the group only after a short grace delay.
 *
 * <p>The model is free of Minecraft and widget types: callers pass screen-space rectangles
 * for the primary group buttons (indexed by group id) and for the open group's settled
 * sub-button slots plus any owned sub-popup. The caller applies the returned {@link Decision}
 * and owns the panel itself; this model only tracks suppression, the open group change and
 * the pending close deadline.
 *
 * <p>Hover regions include a small padding so the pointer counts as hovering a button
 * just beside it, and the expanded area includes a corridor bridging the open group's
 * primary button to its sub-button strip, so diagonal travel between them does not drop
 * out of the region.
 */
public final class ToolGroupHoverModel {
    /** Delay before an unhovered open group collapses, long enough for diagonal cursor travel. */
    public static final long DEFAULT_CLOSE_GRACE_MILLIS = 200L;
    /** Forgiveness around primary buttons, sub-buttons and owned sub-popups, in pixels. */
    public static final int DEFAULT_HOVER_PADDING = 3;
    /** Extra thickness of the corridor bridging a primary button and its sub-button area. */
    public static final int DEFAULT_BRIDGE_PADDING = 4;

    public enum Action {
        NONE,
        OPEN,
        CLOSE
    }

    /** Screen-space rectangle; coordinates are GUI pixels and the right/bottom edges are exclusive. */
    public record Rect(int x, int y, int width, int height) {
        public Rect {
            if (width < 0 || height < 0) {
                throw new IllegalArgumentException("negative rect size");
            }
        }

        public int right() {
            return x + width;
        }

        public int bottom() {
            return y + height;
        }

        public boolean contains(final double px, final double py) {
            return px >= x && py >= y && px < right() && py < bottom();
        }

        public Rect inflate(final int padding) {
            if (padding == 0) {
                return this;
            }
            return new Rect(x - padding, y - padding, width + padding * 2, height + padding * 2);
        }
    }

    /** What the caller should do this frame; {@code groupId} is -1 unless opening or closing. */
    public record Decision(Action action, int groupId) {
        public static final Decision NONE = new Decision(Action.NONE, -1);

        public Decision {
            if (action == null) {
                throw new IllegalArgumentException("action");
            }
        }

        public static Decision open(final int groupId) {
            return new Decision(Action.OPEN, groupId);
        }

        public static Decision close(final int groupId) {
            return new Decision(Action.CLOSE, groupId);
        }
    }

    /**
     * Whether a change of the open tool group must exit an active drawing or measure
     * tool. Only an explicit change (clicking a group button or pressing Escape) exits
     * the tool; a hover-driven collapse or switch leaves the chosen tool active so the
     * user can keep drawing or measuring after the button strip folds away.
     */
    public static boolean exitsDrawingTool(
        final boolean leavingDrawing,
        final boolean explicitChange
    ) {
        return leavingDrawing && explicitChange;
    }

    private final long closeGraceMillis;
    private final int hoverPadding;
    private final int bridgePadding;
    /** Deadline at which the currently open group should close when {@link #closePending} is set. */
    private long closeDeadlineMillis;
    private boolean closePending;
    /** True once CLOSE was reported, so a caller that has not applied it yet is not spammed. */
    private boolean closeSignaled;
    /** Group the user explicitly closed, ignored by hover until the pointer leaves it. */
    private int suppressedGroup = -1;
    private int lastOpenGroup = -1;

    public ToolGroupHoverModel() {
        this(DEFAULT_CLOSE_GRACE_MILLIS, DEFAULT_HOVER_PADDING, DEFAULT_BRIDGE_PADDING);
    }

    ToolGroupHoverModel(
        final long closeGraceMillis,
        final int hoverPadding,
        final int bridgePadding
    ) {
        this.closeGraceMillis = Math.max(0L, closeGraceMillis);
        this.hoverPadding = Math.max(0, hoverPadding);
        this.bridgePadding = Math.max(0, bridgePadding);
    }

    /**
     * Marks a group the user just closed explicitly (a click on its primary button or
     * Escape). Hover will not reopen it until the pointer leaves the group's primary button,
     * so a cursor still resting there cannot immediately undo the close.
     */
    public void suppressUntilPointerLeaves(final int groupId) {
        if (groupId < 0) {
            return;
        }
        suppressedGroup = groupId;
        closePending = false;
        closeSignaled = false;
    }

    /** Drops all transient state (feature disabled, screen closing, or embedded map pass). */
    public void reset() {
        closePending = false;
        closeSignaled = false;
        suppressedGroup = -1;
        lastOpenGroup = -1;
    }

    /**
     * Advances the hover state machine for one frame.
     *
     * @param nowMillis      monotonic frame time in milliseconds
     * @param enabled        config flag; disabled resets and returns {@link Decision#NONE}
     * @param mouseX         pointer x in GUI pixels
     * @param mouseY         pointer y in GUI pixels
     * @param primaryRects   primary group-button rects indexed by group id; null entries are ignored
     * @param openGroupId    currently open group id, or -1 when none is open
     * @param expandedRects  settled sub-button slots (and owned sub-popups) of the open group
     * @param ownedFocus     an inline input or sub-popup owned by the open panel holds focus
     * @return the action the caller should apply this frame
     */
    public Decision update(
        final long nowMillis,
        final boolean enabled,
        final double mouseX,
        final double mouseY,
        final List<Rect> primaryRects,
        final int openGroupId,
        final List<Rect> expandedRects,
        final boolean ownedFocus
    ) {
        if (!enabled) {
            reset();
            return Decision.NONE;
        }

        final int hoveredPrimary = findHoveredPrimary(
            mouseX, mouseY, primaryRects, hoverPadding
        );
        final int hoveredExactPrimary = findHoveredPrimary(
            mouseX, mouseY, primaryRects, 0
        );
        if (suppressedGroup >= 0 && hoveredPrimary != suppressedGroup) {
            suppressedGroup = -1;
        }
        if (openGroupId != lastOpenGroup) {
            lastOpenGroup = openGroupId;
            closePending = false;
            closeSignaled = false;
        }
        final boolean insideExpanded = openGroupId >= 0
            && inExpandedArea(mouseX, mouseY, openGroupId, primaryRects, expandedRects);

        // Hovering a different primary group opens it or switches to it immediately, even
        // before any leave-grace timer on the current group would fire — unless an inline
        // input or owned sub-popup currently holds focus.
        if (!ownedFocus
            && hoveredPrimary >= 0
            && hoveredPrimary != suppressedGroup
            && hoveredPrimary != openGroupId) {
            // The sub-button column sits right beside the primary column. While the cursor
            // is still inside the open group's expanded area, only a direct hit on another
            // primary button switches groups; merely grazing its forgiving padding in the
            // 3px gap must not steal a diagonal trip to the open group's lower sub-buttons.
            final boolean onlyGrazingPadding = insideExpanded
                && hoveredExactPrimary != hoveredPrimary;
            if (!onlyGrazingPadding) {
                closePending = false;
                closeSignaled = false;
                return Decision.open(hoveredPrimary);
            }
        }

        if (openGroupId < 0) {
            closePending = false;
            closeSignaled = false;
            return Decision.NONE;
        }

        final boolean pointerInside = hoveredPrimary == openGroupId || insideExpanded;
        if (pointerInside || ownedFocus) {
            closePending = false;
            closeSignaled = false;
            return Decision.NONE;
        }

        if (closeSignaled) {
            return Decision.NONE;
        }
        if (!closePending) {
            closeDeadlineMillis = nowMillis + closeGraceMillis;
            closePending = true;
            return Decision.NONE;
        }
        if (nowMillis - closeDeadlineMillis < 0L) {
            return Decision.NONE;
        }
        closeSignaled = true;
        closePending = false;
        return Decision.close(openGroupId);
    }

    private int findHoveredPrimary(
        final double mouseX,
        final double mouseY,
        final List<Rect> primaryRects,
        final int padding
    ) {
        if (primaryRects == null) {
            return -1;
        }
        int best = -1;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int index = 0; index < primaryRects.size(); index++) {
            final Rect rect = primaryRects.get(index);
            if (rect == null || !rect.inflate(padding).contains(mouseX, mouseY)) {
                continue;
            }
            // Adjacent buttons' forgiving regions can touch; the nearest center wins.
            final double dx = mouseX - (rect.x() + rect.width() / 2.0);
            final double dy = mouseY - (rect.y() + rect.height() / 2.0);
            final double distance = dx * dx + dy * dy;
            if (distance < bestDistance) {
                bestDistance = distance;
                best = index;
            }
        }
        return best;
    }

    private boolean inExpandedArea(
        final double mouseX,
        final double mouseY,
        final int openGroupId,
        final List<Rect> primaryRects,
        final List<Rect> expandedRects
    ) {
        if (expandedRects == null || expandedRects.isEmpty()) {
            return false;
        }
        Rect bounds = null;
        for (final Rect rect : expandedRects) {
            if (rect == null) {
                continue;
            }
            if (rect.inflate(hoverPadding).contains(mouseX, mouseY)) {
                return true;
            }
            bounds = bounds == null ? rect : union(bounds, rect);
        }
        if (bounds == null || primaryRects == null
            || openGroupId < 0 || openGroupId >= primaryRects.size()) {
            return false;
        }
        final Rect primary = primaryRects.get(openGroupId);
        if (primary == null) {
            return false;
        }
        final Rect corridor = corridor(primary, bounds, bridgePadding);
        return corridor != null && corridor.contains(mouseX, mouseY);
    }

    /** Rectangle spanning the gap between a primary button and the sub-button block, or null. */
    private static Rect corridor(final Rect primary, final Rect area, final int padding) {
        final int overlapLeft = Math.max(primary.x(), area.x());
        final int overlapRight = Math.min(primary.right(), area.right());
        final int overlapTop = Math.max(primary.y(), area.y());
        final int overlapBottom = Math.min(primary.bottom(), area.bottom());
        if (overlapRight > overlapLeft) {
            // Stacked vertically: bridge the facing horizontal edges over the shared columns.
            if (area.bottom() <= primary.y() || primary.bottom() <= area.y()) {
                final boolean areaAbove = area.bottom() <= primary.y();
                final int top = areaAbove ? area.bottom() : primary.bottom();
                final int bottom = areaAbove ? primary.y() : area.y();
                if (bottom <= top) {
                    return null;
                }
                return new Rect(
                    overlapLeft - padding,
                    top - padding,
                    overlapRight - overlapLeft + padding * 2,
                    bottom - top + padding * 2
                );
            }
            return null;
        }
        if (overlapBottom > overlapTop) {
            // Side by side: bridge the facing vertical edges over the shared rows.
            final boolean areaLeft = area.right() <= primary.x();
            final int left = areaLeft ? area.right() : primary.right();
            final int right = areaLeft ? primary.x() : area.x();
            if (right <= left) {
                return null;
            }
            return new Rect(
                left - padding,
                overlapTop - padding,
                right - left + padding * 2,
                overlapBottom - overlapTop + padding * 2
            );
        }
        return null;
    }

    private static Rect union(final Rect a, final Rect b) {
        final int left = Math.min(a.x(), b.x());
        final int top = Math.min(a.y(), b.y());
        final int right = Math.max(a.right(), b.right());
        final int bottom = Math.max(a.bottom(), b.bottom());
        return new Rect(left, top, right - left, bottom - top);
    }
}
