package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class ConfigSidebarLayoutTest {
    private static final int CATEGORY_COUNT = 8;
    private static final int LABEL_WIDTH = 72;
    private static final int SECTION_LABEL_WIDTH = 100;
    private static final int SEARCH_PLACEHOLDER_WIDTH = 86;

    private static ConfigSidebarLayout layout(final int width, final int height) {
        return ConfigSidebarLayout.fit(
            width, height, LABEL_WIDTH, SECTION_LABEL_WIDTH, SEARCH_PLACEHOLDER_WIDTH
        );
    }

    private static int[] categoryHeights() {
        final int[] heights = new int[CATEGORY_COUNT];
        Arrays.fill(heights, ConfigSidebarLayout.SIDEBAR_ITEM_HEIGHT);
        return heights;
    }

    /** Category rows with {@code sections} compact rows expanded under category {@code active}. */
    private static int[] heightsWithSections(final int active, final int sections) {
        final int[] heights = new int[CATEGORY_COUNT + sections];
        int index = 0;
        for (int category = 0; category < CATEGORY_COUNT; category++) {
            heights[index++] = ConfigSidebarLayout.SIDEBAR_ITEM_HEIGHT;
            if (category == active) {
                for (int section = 0; section < sections; section++) {
                    heights[index++] = ConfigSidebarLayout.SIDEBAR_SUB_ITEM_HEIGHT;
                }
            }
        }
        return heights;
    }

    @Test
    void wideScreenPutsSearchAtSidebarTopAndStartsRowsAtHeader() {
        final ConfigSidebarLayout layout = layout(854, 480);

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

        // Search box sits at the top of the sidebar, spanning its inner width.
        assertEquals(layout.sidebarInnerX(), layout.searchX());
        assertEquals(layout.sidebarInnerY(), layout.searchY());
        assertEquals(layout.sidebarInnerWidth(), layout.searchWidth());
        assertEquals(12, layout.searchX());
        assertEquals(28, layout.searchY());
        assertEquals(168, layout.searchWidth());
        assertEquals(20, layout.searchHeight());
        assertTrue(layout.searchX() >= layout.sidebarX());
        assertTrue(layout.searchX() + layout.searchWidth()
            <= layout.sidebarX() + layout.sidebarWidth());
        assertEquals(54, layout.sidebarTreeTop());
        assertTrue(layout.sidebarTreeTop() >= layout.searchY() + layout.searchHeight());
        assertEquals(446, layout.sidebarTreeBottom());
        assertEquals(392, layout.sidebarTreeHeight());

        // The right pane starts with the view header at the top; rows gain the search space.
        assertEquals(ConfigSidebarLayout.BODY_TOP, layout.headerY());
        assertEquals(
            layout.headerY() + ConfigSidebarLayout.HEADER_HEIGHT + ConfigSidebarLayout.HEADER_GAP,
            layout.rowsTop()
        );
        assertEquals(42, layout.rowsTop());
        assertEquals(480 - ConfigSidebarLayout.BOTTOM_MARGIN, layout.rowsBottom());
        assertTrue(layout.rowsTop() > layout.headerY());
        assertTrue(layout.rowsBottom() > layout.rowsTop());
    }

    @Test
    void compactScreenOverflowsSidebarTreeBelowTheSearchBox() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(427, 240, LABEL_WIDTH, 0, 0);

        assertEquals(128, layout.sidebarX() + layout.sidebarWidth());
        assertEquals(120, layout.sidebarWidth());
        assertEquals(136, layout.contentX());
        assertEquals(277, layout.contentWidth());
        assertEquals(186, layout.sidebarHeight());
        assertEquals(7, layout.sidebarVisibleRowCount(categoryHeights(), 0));
        assertEquals(1, layout.maxSidebarScroll(categoryHeights()));
        assertEquals(0, layout.clampSidebarScroll(-3, categoryHeights()));
        assertEquals(1, layout.clampSidebarScroll(99, categoryHeights()));
        // Scrolling to the last category lands the suffix of seven rows at the bottom.
        assertEquals(1, layout.sidebarScrollToReveal(0, 7, categoryHeights()));
        assertTrue(layout.sidebarTreeContains(20, 100));
        // The wheel only scrolls the tree, not the search box above it.
        assertFalse(layout.sidebarTreeContains(20, 30));
        assertFalse(layout.sidebarTreeContains(20, layout.searchY() + layout.searchHeight() - 1));
    }

    @Test
    void shortWindowOverflowsVariableHeightTreeAndRevealKeepsRowsVisible() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(284, 160, LABEL_WIDTH, 0, 0);
        final int[] heights = heightsWithSections(0, 2);

        assertEquals(120, layout.sidebarWidth());
        assertEquals(72, layout.sidebarTreeHeight());
        // Category + two compact sections + a category all fit at the top.
        assertEquals(
            Arrays.stream(heights).sum()
                + (heights.length - 1) * ConfigSidebarLayout.SIDEBAR_ITEM_GAP,
            layout.sidebarContentHeight(heights)
        );
        assertEquals(3, layout.sidebarVisibleRowCount(heights, 0));
        assertEquals(7, layout.maxSidebarScroll(heights));
        assertEquals(0, layout.clampSidebarScroll(-3, heights));
        assertEquals(7, layout.clampSidebarScroll(99, heights));
        assertEquals(0, layout.sidebarScrollToReveal(0, 2, heights));
        assertEquals(7, layout.sidebarScrollToReveal(0, 9, heights));
        assertEquals(7, layout.sidebarScrollToReveal(7, 7, heights));
        assertEquals(0, layout.sidebarScrollToReveal(3, 0, heights));
    }

    @Test
    void veryNarrowScreenStillKeepsPositivePaneGeometry() {
        final ConfigSidebarLayout layout = ConfigSidebarLayout.fit(213, 120, LABEL_WIDTH, 0, 0);

        assertEquals(91, layout.sidebarWidth());
        assertEquals(107, layout.contentX());
        assertEquals(92, layout.contentWidth());
        assertEquals(66, layout.sidebarHeight());
        assertEquals(1, layout.sidebarVisibleRowCount(categoryHeights(), 0));
        assertTrue(layout.sidebarWidth() > 0);
        assertTrue(layout.contentWidth() > 0);
        assertTrue(layout.scrollbarX() + 2 <= 213 - 8);
    }

    @Test
    void sectionLabelsAndSearchPlaceholderWidenTheSidebarButNeverSqueezeTheContentColumn() {
        // Section label + indent + label inset + badge reserve + padding + scrollbar gutter.
        final ConfigSidebarLayout sectionDemand = ConfigSidebarLayout.fit(
            640, 480, LABEL_WIDTH, 100, 0
        );
        assertEquals(100 + 12 + 10 + 22 + 8 + 4, sectionDemand.sidebarWidth());

        // Wide search placeholder reserves its text padding and the panel padding.
        final ConfigSidebarLayout searchDemand = ConfigSidebarLayout.fit(
            640, 480, LABEL_WIDTH, 0, 160
        );
        assertEquals(160 + 8 + 8, searchDemand.sidebarWidth());

        final ConfigSidebarLayout labelled = ConfigSidebarLayout.fit(640, 480, 100, 0, 0);
        assertEquals(100 + 44, labelled.sidebarWidth());

        final ConfigSidebarLayout squeezed = ConfigSidebarLayout.fit(320, 240, 200, 200, 160);
        final int paneWidth = 320 - 8 - (squeezed.sidebarX() + squeezed.sidebarWidth() + 8);
        assertTrue(paneWidth >= ConfigSidebarLayout.MIN_CONTENT_WIDTH);
        assertTrue(squeezed.sidebarWidth() < 200 + 12 + 10 + 22 + 8 + 4);
    }

    @Test
    void sidebarItemsStackInsideThePanelWithIndentedSectionGeometry() {
        final ConfigSidebarLayout layout = layout(854, 480);
        final int[] heights = heightsWithSections(0, 2);

        assertEquals(12, layout.sidebarInnerX());
        assertEquals(28, layout.sidebarInnerY());
        assertEquals(168, layout.sidebarInnerWidth());
        assertEquals(164, layout.sidebarItemWidth());
        assertEquals(12, layout.sidebarSubIndent());
        assertEquals(24, layout.sidebarSubItemX());
        assertEquals(152, layout.sidebarSubItemWidth());
        assertEquals(178, layout.sidebarScrollbarX());
        assertEquals(54, layout.sidebarRowY(0, heights, 0));
        assertEquals(76, layout.sidebarRowY(1, heights, 0));
        assertEquals(94, layout.sidebarRowY(2, heights, 0));
        assertEquals(112, layout.sidebarRowY(3, heights, 0));
        assertEquals(54, layout.sidebarRowY(1, heights, 1));
        assertEquals(72, layout.sidebarRowY(2, heights, 1));

        final int[] fullTree = heightsWithSections(1, 7);
        assertEquals(fullTree.length, layout.sidebarVisibleRowCount(fullTree, 0));
        assertEquals(0, layout.maxSidebarScroll(fullTree));
        final int lastBottom = layout.sidebarRowY(fullTree.length - 1, fullTree, 0)
            + ConfigSidebarLayout.SIDEBAR_ITEM_HEIGHT;
        assertTrue(lastBottom <= layout.sidebarTreeBottom());
    }

    @Test
    void largeScreenKeepsTheContentColumnCentredAndScrollbarAtItsEdge() {
        final ConfigSidebarLayout layout = layout(1920, 1080);

        assertEquals(176, layout.sidebarWidth());
        assertEquals(480, layout.contentWidth());
        final int paneLeft = layout.sidebarX() + layout.sidebarWidth() + 8;
        final int paneRight = 1920 - 8;
        final int leftGap = layout.contentX() - paneLeft;
        final int rightGap = paneRight - (layout.scrollbarX() + 2);
        assertEquals(leftGap, rightGap);
        assertEquals(1050, layout.rowsBottom());

        final ConfigSidebarLayout uhd = layout(3840, 2160);
        assertEquals(176, uhd.sidebarWidth());
        assertEquals(480, uhd.contentWidth());
        assertEquals(2160 - ConfigSidebarLayout.BOTTOM_MARGIN, uhd.rowsBottom());
        assertTrue(uhd.sidebarTreeHeight() > 0);
        assertEquals(12, uhd.sidebarSubIndent());
    }

    @Test
    void everySupportedBreakpointKeepsPanelsInsideTheScreen() {
        final int[] widths = {213, 284, 320, 427, 640, 854, 1280, 1920, 3840};
        final int[] heights = {120, 160, 240, 480, 720, 1080, 2160};
        final int[] treeHeights = heightsWithSections(2, 3);
        for (final int width : widths) {
            for (final int height : heights) {
                final ConfigSidebarLayout layout = layout(width, height);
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
                assertEquals(
                    layout.sidebarInnerX(), layout.searchX(), "search aligns to sidebar inner X"
                );
                assertEquals(
                    layout.sidebarInnerWidth(), layout.searchWidth(), "search spans inner width"
                );
                assertTrue(
                    layout.searchY() >= layout.sidebarY()
                        && layout.searchY() + layout.searchHeight()
                            <= layout.sidebarY() + layout.sidebarHeight(),
                    width + "x" + height + " search fits the sidebar"
                );
                assertTrue(
                    layout.sidebarTreeTop() >= layout.searchY() + layout.searchHeight(),
                    width + "x" + height + " tree starts below the search box"
                );
                assertTrue(
                    layout.sidebarTreeBottom()
                        <= layout.sidebarY() + layout.sidebarHeight()
                            - ConfigSidebarLayout.SIDEBAR_PADDING,
                    width + "x" + height + " tree stays inside the sidebar"
                );
                assertTrue(layout.sidebarSubItemWidth() >= 0, "section width stays positive");
                final int visible = layout.sidebarVisibleRowCount(treeHeights, 0);
                if (visible > 0) {
                    final int lastY = layout.sidebarRowY(visible - 1, treeHeights, 0);
                    final int lastBottom = lastY + treeHeights[visible - 1];
                    assertTrue(
                        lastBottom <= layout.sidebarTreeBottom(),
                        width + "x" + height + " visible rows fit"
                    );
                    for (int index = 0; index < treeHeights.length; index++) {
                        final int offset = layout.sidebarScrollToReveal(0, index, treeHeights);
                        final int shownAtOffset =
                            layout.sidebarVisibleRowCount(treeHeights, offset);
                        assertTrue(
                            index >= offset && index < offset + shownAtOffset,
                            width + "x" + height + " revealed row " + index + " visible"
                        );
                        assertEquals(
                            offset,
                            layout.clampSidebarScroll(offset, treeHeights),
                            "revealed offset stays clamped"
                        );
                    }
                }
            }
        }
    }

    @Test
    void tinyScreenDegradesWithoutHiddenItemsOrNegativeSizes() {
        final ConfigSidebarLayout layout = layout(60, 60);
        final int[] heights = heightsWithSections(0, 2);

        assertTrue(layout.sidebarWidth() > 0);
        assertTrue(layout.contentWidth() > 0);
        assertEquals(0, layout.sidebarTreeHeight());
        assertEquals(0, layout.sidebarVisibleRowCount(heights, 0));
        assertEquals(0, layout.maxSidebarScroll(heights));
        assertEquals(0, layout.clampSidebarScroll(3, heights));
        assertEquals(0, layout.sidebarScrollToReveal(0, 2, heights));
        assertTrue(layout.sidebarSubItemWidth() >= 0);
        assertFalse(layout.sidebarTreeContains(100, 100));
    }
}
