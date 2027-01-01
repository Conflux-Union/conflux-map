package cn.net.rms.confluxmap.core.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class CoordinateReadoutLayoutTest {
    private static final int WIDTH = 854;
    private static final int HEIGHT = 480;
    private static final int MARGIN = 6;
    private static final int FONT_HEIGHT = 9;

    @Test
    void hitBoxCoversTheBottomCentreReadoutAndItsPadding() {
        final CoordinateReadoutLayout.Bounds bounds =
            CoordinateReadoutLayout.readoutBounds(WIDTH, HEIGHT, 80, FONT_HEIGHT, MARGIN);
        final int textY = CoordinateReadoutLayout.textY(HEIGHT, MARGIN);

        assertEquals(WIDTH / 2, (bounds.left() + bounds.right()) / 2);
        assertEquals(CoordinateReadoutLayout.MIN_HIT_WIDTH, bounds.width());
        assertTrue(bounds.contains(WIDTH / 2.0, textY + FONT_HEIGHT / 2.0));
        assertTrue(bounds.contains(bounds.left(), bounds.top()));
        assertTrue(bounds.contains(bounds.right(), bounds.bottom()));
        assertEquals(textY - CoordinateReadoutLayout.HOVER_PADDING_Y, bounds.top());
        assertEquals(textY + FONT_HEIGHT + CoordinateReadoutLayout.HOVER_PADDING_Y, bounds.bottom());
    }

    @Test
    void shortReadoutStillHasAWideStableClickTarget() {
        final CoordinateReadoutLayout.Bounds narrow =
            CoordinateReadoutLayout.readoutBounds(WIDTH, HEIGHT, 12, FONT_HEIGHT, MARGIN);
        final CoordinateReadoutLayout.Bounds wide =
            CoordinateReadoutLayout.readoutBounds(WIDTH, HEIGHT, 120, FONT_HEIGHT, MARGIN);

        assertEquals(CoordinateReadoutLayout.MIN_HIT_WIDTH, narrow.width());
        assertEquals(CoordinateReadoutLayout.MIN_HIT_WIDTH, wide.width());
        assertEquals(narrow.left(), wide.left());
        assertEquals(narrow.right(), wide.right());
    }

    @Test
    void longReadoutExpandsThePlateForTextAndIcon() {
        final int textWidth = 300;
        final CoordinateReadoutLayout.Bounds bounds =
            CoordinateReadoutLayout.readoutBounds(WIDTH, HEIGHT, textWidth, FONT_HEIGHT, MARGIN);

        final int expectedWidth =
            textWidth + CoordinateReadoutLayout.ICON_SIZE + CoordinateReadoutLayout.ICON_GAP
                + 2 * CoordinateReadoutLayout.HOVER_PADDING_X;
        assertEquals(expectedWidth, bounds.width());
        assertEquals(WIDTH / 2, (bounds.left() + bounds.right()) / 2);
    }

    @Test
    void clicksOutsideTheReadoutDoNotHitIt() {
        final CoordinateReadoutLayout.Bounds bounds =
            CoordinateReadoutLayout.readoutBounds(WIDTH, HEIGHT, 80, FONT_HEIGHT, MARGIN);

        assertFalse(bounds.contains(bounds.left() - 1, bounds.top() + 1));
        assertFalse(bounds.contains(bounds.right() + 1, bounds.top() + 1));
        assertFalse(bounds.contains(WIDTH / 2.0, bounds.top() - 1));
        assertFalse(bounds.contains(WIDTH / 2.0, bounds.bottom() + 1));
        assertFalse(bounds.contains(WIDTH / 2.0, 0));
    }

    @Test
    void boundsStayInsideASmallViewport() {
        final CoordinateReadoutLayout.Bounds bounds =
            CoordinateReadoutLayout.readoutBounds(120, 40, 200, FONT_HEIGHT, MARGIN);

        assertTrue(bounds.left() >= 0);
        assertTrue(bounds.right() <= 120);
        assertTrue(bounds.top() >= 0);
        assertTrue(bounds.bottom() <= 40);
        assertTrue(bounds.width() <= 120);
    }
}
