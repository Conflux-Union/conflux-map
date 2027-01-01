package cn.net.rms.confluxmap.core.ui;

/**
 * Geometry and hit-testing for the fullscreen map's bottom-centre coordinate readout.
 *
 * <p>The hit rectangle is centred on the viewport and keeps a minimum width so moving the pointer
 * down from the map (where the displayed cursor coordinate keeps changing) does not make the
 * target slip away from under the pointer.
 */
public final class CoordinateReadoutLayout {
    /** Horizontal breathing room inside the hover highlight. */
    public static final int HOVER_PADDING_X = 10;
    /** Vertical breathing room inside the hover highlight. */
    public static final int HOVER_PADDING_Y = 3;
    /** Minimum clickable width; wider than most readouts so the target is easy to hit. */
    public static final int MIN_HIT_WIDTH = 220;
    /** The existing map_coordinate_jump icon, drawn as the hover affordance. */
    public static final int ICON_SIZE = 10;
    /** Clear pixels between the hover icon and the coordinate text. */
    public static final int ICON_GAP = 4;
    /** Distance from the viewport's bottom edge to the readout text's top edge, above the margin. */
    public static final int TEXT_BOTTOM_OFFSET = 10;

    private CoordinateReadoutLayout() {
    }

    /** Inclusive rectangle in GUI pixels. */
    public record Bounds(int left, int top, int right, int bottom) {
        public Bounds {
            if (right < left || bottom < top) {
                throw new IllegalArgumentException("inverted bounds");
            }
        }

        public int width() {
            return right - left;
        }

        public int height() {
            return bottom - top;
        }

        public boolean contains(final double x, final double y) {
            return x >= left && x <= right && y >= top && y <= bottom;
        }
    }

    /** Top edge of the readout text, matching the map footer's placement. */
    public static int textY(final int viewportHeight, final int bottomMargin) {
        return viewportHeight - bottomMargin - TEXT_BOTTOM_OFFSET;
    }

    public static Bounds readoutBounds(
        final int viewportWidth,
        final int viewportHeight,
        final int textWidth,
        final int fontHeight,
        final int bottomMargin
    ) {
        final int safeWidth = Math.max(0, viewportWidth);
        final int safeHeight = Math.max(0, viewportHeight);
        final int safeTextWidth = Math.max(0, textWidth);
        // Reserve the icon slot in the plate width so the centred text stays put on hover.
        final int contentWidth = safeTextWidth + ICON_SIZE + ICON_GAP;
        final int width = Math.min(
            safeWidth, Math.max(MIN_HIT_WIDTH, contentWidth + 2 * HOVER_PADDING_X)
        );
        final int left = (safeWidth - width) / 2;
        final int y = textY(safeHeight, bottomMargin);
        final int top = Math.max(0, Math.min(safeHeight, y - HOVER_PADDING_Y));
        final int bottom = Math.max(top, Math.min(safeHeight, y + fontHeight + HOVER_PADDING_Y));
        return new Bounds(left, top, left + width, bottom);
    }
}
