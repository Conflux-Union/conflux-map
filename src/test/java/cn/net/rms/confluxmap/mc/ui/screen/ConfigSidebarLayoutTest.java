package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class ConfigSidebarLayoutTest {
    private static final int CATEGORY_COUNT = 8;
    private static final int LABEL_WIDTH = 72;

    @Test
    void wideScreenCapsSidebarAndCentresTheContentColumn() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(854, 480, LABEL_WIDTH);

        assertEquals(8, layout.sidebarX());
        assertEquals(24, layout.sidebarY());
        assertEquals(176, layout.sidebarWidth());
        assertEquals(426, layout.sidebarHeight());
        assertEquals(480, layout.contentWidth());
        assertEquals(276, layout.contentX());
        assertEquals(760, layout.scrollbarX());
        // The capped content column keeps equal breathing room on both sides of the pane.
        final int leftGap = layout.contentX() - (layout.sidebarX() + layout.sidebarWidth() + 8);
        final int rightGap = 854 - 8 - (layout.scrollbarX() + 2);
        assertEquals(leftGap, rightGap);
        assertTrue(rightGap > 0);
        assertEquals(68, layout.rowsTop());
        assertEquals(450, layout.rowsBottom());
    }

    @Test
    void compactScreenKeepsEveryCategoryVisibleWithoutOverflow() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(427, 240, LABEL_WIDTH);

        assertEquals(128, layout.sidebarX() + layout.sidebarWidth());
        assertEquals(120, layout.sidebarWidth());
        assertEquals(136, layout.contentX());
        assertEquals(277, layout.contentWidth());
        assertEquals(186, layout.sidebarHeight());
        assertEquals(8, layout.sidebarVisibleItems());
        assertEquals(0, layout.maxSidebarScroll(CATEGORY_COUNT));
        assertTrue(layout.sidebarContains(20, 40));
    }

    @Test
    void shortWindowOverflowsSidebarAndScrollRevealsTheSelectedCategory() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(284, 160, LABEL_WIDTH);

        assertEquals(120, layout.sidebarWidth());
        assertEquals(4, layout.sidebarVisibleItems());
        assertEquals(4, layout.maxSidebarScroll(CATEGORY_COUNT));
        assertEquals(0, layout.clampSidebarScroll(-3, CATEGORY_COUNT));
        assertEquals(4, layout.clampSidebarScroll(99, CATEGORY_COUNT));
        // Scrolling down from the top lands the last visible row with the selection.
        assertEquals(2, layout.sidebarScrollToReveal(0, 5, CATEGORY_COUNT));
        assertEquals(2, layout.sidebarScrollToReveal(2, 2, CATEGORY_COUNT));
        assertEquals(2, layout.sidebarScrollToReveal(2, 5, CATEGORY_COUNT));
        // Scrolling back up keeps the item at the top edge.
        assertEquals(1, layout.sidebarScrollToReveal(4, 1, CATEGORY_COUNT));
        assertEquals(4, layout.sidebarScrollToReveal(0, 7, CATEGORY_COUNT));
        assertEquals(0, layout.sidebarScrollToReveal(3, 2, 3));
    }

    @Test
    void veryNarrowScreenStillKeepsPositivePaneGeometry() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(213, 120, LABEL_WIDTH);

        assertEquals(91, layout.sidebarWidth());
        assertEquals(2, layout.sidebarVisibleItems());
        assertEquals(107, layout.contentX());
        assertEquals(92, layout.contentWidth());
        assertEquals(66, layout.sidebarHeight());
        assertTrue(layout.sidebarWidth() > 0);
        assertTrue(layout.contentWidth() > 0);
        assertTrue(layout.scrollbarX() + 2 <= 213 - 8);
    }

    @Test
    void longLabelsWidenTheSidebarButNeverSqueezeTheContentColumn() {
        final ConfigSidebarLayout labelled = ConfigSidebarLayout.fit(640, 480, 100);

        assertEquals(100 + 44, labelled.sidebarWidth());

        final ConfigSidebarLayout squeezed = ConfigSidebarLayout.fit(320, 240, 200);
        final int paneWidth = 320 - 8 - (squeezed.sidebarX() + squeezed.sidebarWidth() + 8);
        assertTrue(paneWidth >= ConfigSidebarLayout.MIN_CONTENT_WIDTH);
        assertTrue(squeezed.sidebarWidth() < 200 + 44);
    }

    @Test
    void sidebarItemsStackInsideThePanelWithoutClipping() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(854, 480, LABEL_WIDTH);

        assertEquals(12, layout.sidebarInnerX());
        assertEquals(28, layout.sidebarInnerY());
        assertEquals(164, layout.sidebarItemWidth());
        assertEquals(22, layout.sidebarItemPitch());
        assertEquals(28, layout.sidebarItemY(0, 0));
        assertEquals(50, layout.sidebarItemY(1, 0));
        assertEquals(28, layout.sidebarItemY(2, 2));
        assertEquals(178, layout.sidebarScrollbarX());
        final int lastVisibleBottom = layout.sidebarItemY(CATEGORY_COUNT - 1, 0)
            + ConfigSidebarLayout.SIDEBAR_ITEM_HEIGHT;
        assertTrue(lastVisibleBottom <= layout.sidebarY() + layout.sidebarHeight()
            - ConfigSidebarLayout.SIDEBAR_PADDING);
    }

    @Test
    void searchBoxAndViewHeaderAlignWithTheRowColumn() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(854, 480, LABEL_WIDTH);

        assertEquals(layout.contentX(), layout.searchX());
        assertEquals(layout.contentWidth(), layout.searchWidth());
        assertEquals(24, layout.searchY());
        assertEquals(20, layout.searchHeight());
        assertTrue(layout.headerY() > layout.searchY() + layout.searchHeight());
        assertEquals(
            layout.headerY() + ConfigSidebarLayout.HEADER_HEIGHT + ConfigSidebarLayout.HEADER_GAP,
            layout.rowsTop()
        );
        assertEquals(480 - ConfigSidebarLayout.BOTTOM_MARGIN, layout.rowsBottom());
        assertTrue(layout.rowsTop() > layout.headerY());
        assertTrue(layout.rowsBottom() > layout.rowsTop());
    }

    @Test
    void largeScreenKeepsTheContentColumnCentredAndScrollbarAtItsEdge() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(1920, 1080, LABEL_WIDTH);

        assertEquals(176, layout.sidebarWidth());
        assertEquals(480, layout.contentWidth());
        final int paneLeft = layout.sidebarX() + layout.sidebarWidth() + 8;
        final int paneRight = 1920 - 8;
        final int leftGap = layout.contentX() - paneLeft;
        final int rightGap = paneRight - (layout.scrollbarX() + 2);
        assertEquals(leftGap, rightGap);
        assertEquals(1050, layout.rowsBottom());
    }

    @Test
    void everySupportedBreakpointKeepsPanelsInsideTheScreen() {
        final int[] widths = {213, 284, 320, 427, 640, 854, 1280, 1920, 3840};
        final int[] heights = {120, 160, 240, 480, 720, 1080, 2160};
        for (final int width : widths) {
            for (final int height : heights) {
                final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(width, height, LABEL_WIDTH);
                assertTrue(layout.sidebarWidth() > 0, width + "x" + height + " sidebar width");
                assertTrue(layout.contentWidth() > 0, width + "x" + height + " content width");
                assertTrue(
                    layout.contentX() >= layout.sidebarX() + layout.sidebarWidth()
                        + ConfigSidebarLayout.SIDEBAR_GAP,
                    width + "x" + height + " pane starts after sidebar"
                );
                assertTrue(
                    layout.scrollbarX() + ConfigSidebarLayout.SCROLLBAR_WIDTH
                        <= width - ConfigSidebarLayout.MARGIN,
                    width + "x" + height + " scrollbar stays inside"
                );
                assertEquals(
                    ConfigSidebarLayout.MARGIN, layout.sidebarX(), "sidebar left margin"
                );
                assertEquals(
                    height - ConfigSidebarLayout.BOTTOM_MARGIN, layout.rowsBottom(),
                    "rows bottom margin"
                );
                assertEquals(
                    layout.rowsBottom() - ConfigSidebarLayout.BODY_TOP,
                    layout.sidebarHeight(),
                    "sidebar spans the body"
                );
                final int visible = layout.sidebarVisibleItems();
                if (visible > 0) {
                    final int lastBottom = layout.sidebarItemY(visible - 1, 0)
                        + ConfigSidebarLayout.SIDEBAR_ITEM_HEIGHT;
                    assertTrue(
                        lastBottom <= layout.sidebarY() + layout.sidebarHeight()
                            - ConfigSidebarLayout.SIDEBAR_PADDING,
                        width + "x" + height + " visible rows fit"
                    );
                    for (int index = 0; index < CATEGORY_COUNT; index++) {
                        final int offset = layout.sidebarScrollToReveal(0, index, CATEGORY_COUNT);
                        assertTrue(
                            index >= offset && index < offset + visible,
                            width + "x" + height + " revealed category visible"
                        );
                        assertEquals(
                            offset,
                            layout.clampSidebarScroll(offset, CATEGORY_COUNT),
                            "revealed offset stays clamped"
                        );
                    }
                }
            }
        }
    }

    @Test
    void tinyScreenDegradesWithoutHiddenItemsOrNegativeSizes() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(60, 60, LABEL_WIDTH);

        assertTrue(layout.sidebarWidth() > 0);
        assertTrue(layout.contentWidth() > 0);
        assertTrue(layout.sidebarVisibleItems() == 0);
        assertEquals(0, layout.maxSidebarScroll(CATEGORY_COUNT));
        assertEquals(0, layout.clampSidebarScroll(3, CATEGORY_COUNT));
        assertEquals(0, layout.sidebarScrollToReveal(0, 2, CATEGORY_COUNT));
        assertFalse(layout.sidebarContains(100, 100));
    }
}
