package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.oblique.CardinalYaw;

/**
 * Geometry of the map compass: an arrow that points north and the letter at its tip, drawn
 * straight on the map with nothing behind them. The arrow is turned the way the map is, so it
 * points north wherever the map has put it. It takes no input: the view is turned from the
 * keyboard.
 */
record MapCompassLayout(CardinalYaw yaw, int letterWidth, int x, int y) {
    /** The square whose corner is ({@code x}, {@code y}); the arrow turns about its middle. */
    static final int SIZE = 43;
    /** The arrow's square. Odd, so the line it turns about is the middle of a pixel, as the N's is. */
    static final int ARROW = 17;
    /** How far the arrow's tip, rim included, reaches from the centre. */
    static final float TIP = 7.5f;
    /** The same for the arrow's base corners. */
    static final float BASE = 5.5f;
    /** Clear pixels between the arrow's tip and the letter. */
    static final int LETTER_GAP = 2;
    /** A capital of the default font; its 9-pixel line leaves two below for descenders. */
    static final int LETTER_HEIGHT = 7;
    /** The letter's shadow falls this far right and down of it. */
    private static final int SHADOW = 1;

    /** The middle of the compass's centre pixel, which the arrow turns about. */
    float centerX() {
        return x + SIZE / 2 + 0.5f;
    }

    float centerY() {
        return y + SIZE / 2 + 0.5f;
    }

    /** Where a letter {@code letterWidth} wide starts: past the arrow's tip, on its axis. */
    int letterLeft() {
        return switch (yaw) {
            case EAST -> Math.round(centerX() + TIP + LETTER_GAP);
            case WEST -> Math.round(centerX() - TIP - LETTER_GAP - letterWidth);
            default -> Math.round(centerX() - letterWidth / 2f);
        };
    }

    int letterTop() {
        return switch (yaw) {
            case NORTH -> Math.round(centerY() - TIP - LETTER_GAP - LETTER_HEIGHT);
            case SOUTH -> Math.round(centerY() + TIP + LETTER_GAP);
            default -> Math.round(centerY() - LETTER_HEIGHT / 2f);
        };
    }

    /**
     * What the compass draws on screen: the arrow's ink, the letter and its shadow. The edges
     * lie on the ink's left and top, and just past it on the right and bottom.
     */
    int left() {
        return Math.min(Math.round(centerX() - arrowHalfWidth()), letterLeft());
    }

    int top() {
        return Math.min(Math.round(centerY() - arrowHalfHeight()), letterTop());
    }

    int right() {
        return Math.max(Math.round(centerX() + arrowHalfWidth()), letterLeft() + letterWidth + SHADOW);
    }

    int bottom() {
        return Math.max(Math.round(centerY() + arrowHalfHeight()), letterTop() + LETTER_HEIGHT + SHADOW);
    }

    /** This compass along its row, moved so that nothing it draws comes within {@code gap} of column {@code edge}. */
    MapCompassLayout clearOf(final int edge, final int gap) {
        return new MapCompassLayout(yaw, letterWidth, x + (edge - gap - right()), y);
    }

    /** How far the arrow's ink reaches either side of the centre across the screen. */
    private float arrowHalfWidth() {
        return switch (yaw) {
            case EAST, WEST -> TIP;
            default -> BASE;
        };
    }

    /** How far the arrow's ink reaches above and below the centre; at its base a quarter pixel less. */
    private float arrowHalfHeight() {
        return switch (yaw) {
            case NORTH, SOUTH -> TIP;
            default -> BASE;
        };
    }
}
