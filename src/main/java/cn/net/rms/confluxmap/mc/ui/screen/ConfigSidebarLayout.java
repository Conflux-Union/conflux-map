package cn.net.rms.confluxmap.mc.ui.screen;

/**
 * Responsive geometry for the settings screen: a left sidebar holding the search box and
 * the category/section tree, beside the right-hand content column that starts at the top
 * with the active-view header and the scrollable setting rows. All values are screen
 * pixels derived from plain integers so every breakpoint stays unit-testable.
 *
 * <p>The tree mixes full-height category rows with more compact indented section rows, so
 * its scrolling helpers take the row heights in order rather than assuming a uniform pitch.
 */
record ConfigSidebarLayout(
    int sidebarX,
    int sidebarY,
    int sidebarWidth,
    int sidebarHeight,
    int contentX,
    int contentWidth,
    int searchY,
    int searchHeight,
    int headerY,
    int rowsTop,
    int rowsBottom
) {
    static final int MARGIN = 8;
    static final int BODY_TOP = 24;
    static final int BOTTOM_MARGIN = 30;
    static final int SIDEBAR_GAP = 8;
    static final int SIDEBAR_PADDING = 4;
    static final int SIDEBAR_ITEM_HEIGHT = 20;
    static final int SIDEBAR_SUB_ITEM_HEIGHT = 16;
    static final int SIDEBAR_ITEM_GAP = 2;
    static final int SIDEBAR_SUB_INDENT = 12;
    static final int SIDEBAR_SCROLLBAR_GAP = 2;
    static final int SIDEBAR_SCROLLBAR_WIDTH = 2;
    static final int SIDEBAR_LABEL_INSET = 10;
    static final int SIDEBAR_BADGE_RESERVE = 22;
    static final int MIN_SIDEBAR_WIDTH = 120;
    static final int MAX_SIDEBAR_WIDTH = 176;
    static final int SIDEBAR_WIDTH_PERCENT = 22;
    static final int MAX_CONTENT_WIDTH = 480;
    static final int MIN_CONTENT_WIDTH = 140;
    static final int SCROLLBAR_GAP = 4;
    static final int SCROLLBAR_WIDTH = 2;
    static final int SEARCH_HEIGHT = 20;
    static final int SEARCH_TEXT_PADDING = 8;
    static final int SIDEBAR_SEARCH_GAP = 6;
    static final int HEADER_HEIGHT = 14;
    static final int HEADER_GAP = 4;

    /** Category-only convenience overload: no section labels and no search placeholder demand. */
    static ConfigSidebarLayout fit(
        final int screenWidth,
        final int screenHeight,
        final int maxCategoryLabelWidth
    ) {
        return fit(screenWidth, screenHeight, maxCategoryLabelWidth, 0, 0);
    }

    static ConfigSidebarLayout fit(
        final int screenWidth,
        final int screenHeight,
        final int maxCategoryLabelWidth,
        final int maxSectionLabelWidth,
        final int searchPlaceholderWidth
    ) {
        final int width = Math.max(1, screenWidth);
        final int height = Math.max(1, screenHeight);
        final int available = Math.max(1, width - MARGIN * 2);
        final int scrollGutter = SIDEBAR_SCROLLBAR_GAP + SIDEBAR_SCROLLBAR_WIDTH;
        // Reserve panel padding, the scrollbar gutter, the label inset and the badge column
        // for both category rows and the indented section rows, plus the search placeholder
        // inside the sidebar's inner width, so nothing truncates at the default breakpoints.
        final int categoryNeed = Math.max(0, maxCategoryLabelWidth) + SIDEBAR_LABEL_INSET
            + SIDEBAR_BADGE_RESERVE + SIDEBAR_PADDING * 2 + scrollGutter;
        final int sectionNeed = Math.max(0, maxSectionLabelWidth) + SIDEBAR_SUB_INDENT
            + SIDEBAR_LABEL_INSET + SIDEBAR_BADGE_RESERVE + SIDEBAR_PADDING * 2 + scrollGutter;
        final int searchNeed = Math.max(0, searchPlaceholderWidth) + SEARCH_TEXT_PADDING
            + SIDEBAR_PADDING * 2;
        final int labelNeed = Math.max(categoryNeed, Math.max(sectionNeed, searchNeed));
        final int proportional = Math.max(
            MIN_SIDEBAR_WIDTH, width * SIDEBAR_WIDTH_PERCENT / 100
        );
        int sidebarWidth = Math.min(Math.max(proportional, labelNeed), MAX_SIDEBAR_WIDTH);
        final int minContent = Math.min(MIN_CONTENT_WIDTH, available / 2);
        final int maxSidebarForContent = Math.max(1, available - SIDEBAR_GAP - minContent);
        if (sidebarWidth > maxSidebarForContent) {
            sidebarWidth = maxSidebarForContent;
        }
        sidebarWidth = Math.max(
            1, Math.min(sidebarWidth, Math.max(1, available - SIDEBAR_GAP - 1))
        );

        final int sidebarX = MARGIN;
        final int sidebarY = BODY_TOP;
        final int bodyBottom = height - BOTTOM_MARGIN;
        final int sidebarHeight = Math.max(0, bodyBottom - BODY_TOP);

        final int paneX = sidebarX + sidebarWidth + SIDEBAR_GAP;
        final int paneWidth = Math.max(1, width - MARGIN - paneX);
        final int scrollbarArea = SCROLLBAR_GAP + SCROLLBAR_WIDTH;
        final int contentWidth = Math.min(
            MAX_CONTENT_WIDTH, Math.max(1, paneWidth - scrollbarArea)
        );
        final int contentGroupWidth = contentWidth + scrollbarArea;
        final int contentX = paneX + Math.max(0, (paneWidth - contentGroupWidth) / 2);

        // The search box sits at the top of the sidebar; the right pane starts cleanly with
        // its view header, giving the setting rows the vertical space the search box used.
        final int searchY = sidebarY + SIDEBAR_PADDING;
        final int headerY = BODY_TOP;
        final int rowsTop = headerY + HEADER_HEIGHT + HEADER_GAP;
        return new ConfigSidebarLayout(
            sidebarX,
            sidebarY,
            sidebarWidth,
            sidebarHeight,
            contentX,
            contentWidth,
            searchY,
            SEARCH_HEIGHT,
            headerY,
            rowsTop,
            Math.max(0, bodyBottom)
        );
    }

    /** X of the left sidebar's search box, inside the panel padding. */
    int searchX() {
        return sidebarInnerX();
    }

    /** The search box spans the sidebar's inner width. */
    int searchWidth() {
        return sidebarInnerWidth();
    }

    /** X of the 2px content scrollbar, just right of the rows in the shared gap. */
    int scrollbarX() {
        return contentX + contentWidth + SCROLLBAR_GAP;
    }

    int sidebarInnerX() {
        return sidebarX + SIDEBAR_PADDING;
    }

    int sidebarInnerY() {
        return sidebarY + SIDEBAR_PADDING;
    }

    int sidebarInnerWidth() {
        return Math.max(0, sidebarWidth - SIDEBAR_PADDING * 2);
    }

    int sidebarItemWidth() {
        return Math.max(0, sidebarInnerWidth() - SIDEBAR_SCROLLBAR_GAP - SIDEBAR_SCROLLBAR_WIDTH);
    }

    /** Indent of second-level rows, clamped so ultra-narrow sidebars keep positive widths. */
    int sidebarSubIndent() {
        return Math.min(SIDEBAR_SUB_INDENT, sidebarItemWidth() / 2);
    }

    int sidebarSubItemX() {
        return sidebarInnerX() + sidebarSubIndent();
    }

    int sidebarSubItemWidth() {
        return Math.max(0, sidebarItemWidth() - sidebarSubIndent());
    }

    int sidebarScrollbarX() {
        return sidebarX + sidebarWidth - SIDEBAR_PADDING - SIDEBAR_SCROLLBAR_WIDTH;
    }

    /** Top of the scrollable category/section tree, below the sidebar's search box. */
    int sidebarTreeTop() {
        return searchY + searchHeight + SIDEBAR_SEARCH_GAP;
    }

    int sidebarTreeBottom() {
        return sidebarY + sidebarHeight - SIDEBAR_PADDING;
    }

    int sidebarTreeHeight() {
        return Math.max(0, sidebarTreeBottom() - sidebarTreeTop());
    }

    /** Wheel-over-sidebar test: only the tree area below the search box scrolls the tree. */
    boolean sidebarTreeContains(final double x, final double y) {
        return x >= sidebarX && x <= sidebarX + sidebarWidth
            && y >= sidebarTreeTop() && y <= sidebarTreeBottom();
    }

    /**
     * Y of a tree row given every row height in order and the row index scrolled to the
     * top of the tree viewport.
     */
    int sidebarRowY(final int rowIndex, final int[] rowHeights, final int scrollOffset) {
        return sidebarTreeTop() + sidebarRowOffsetPixels(rowIndex, rowHeights)
            - sidebarRowOffsetPixels(scrollOffset, rowHeights);
    }

    /** Content height of the tree including the 2px gaps between adjacent rows. */
    int sidebarContentHeight(final int[] rowHeights) {
        if (rowHeights == null || rowHeights.length == 0) {
            return 0;
        }
        int height = 0;
        for (int index = 0; index < rowHeights.length; index++) {
            height += rowHeights[index];
            if (index + 1 < rowHeights.length) {
                height += SIDEBAR_ITEM_GAP;
            }
        }
        return height;
    }

    /** Pixel offset of {@code rowIndex} from the top of the tree content. */
    int sidebarRowOffsetPixels(final int rowIndex, final int[] rowHeights) {
        if (rowHeights == null || rowHeights.length == 0) {
            return 0;
        }
        final int clamped = Math.max(0, Math.min(rowHeights.length, rowIndex));
        int offset = 0;
        for (int index = 0; index < clamped; index++) {
            offset += rowHeights[index] + SIDEBAR_ITEM_GAP;
        }
        return offset;
    }

    /** Number of whole tree rows that fit starting at {@code scrollOffset}. */
    int sidebarVisibleRowCount(final int[] rowHeights, final int scrollOffset) {
        if (rowHeights == null || rowHeights.length == 0) {
            return 0;
        }
        final int available = sidebarTreeHeight();
        if (available <= 0) {
            return 0;
        }
        final int start = clampSidebarScroll(scrollOffset, rowHeights);
        int used = 0;
        int count = 0;
        for (int index = start; index < rowHeights.length; index++) {
            final int needed = rowHeights[index] + (count > 0 ? SIDEBAR_ITEM_GAP : 0);
            if (used + needed > available) {
                break;
            }
            used += needed;
            count++;
        }
        return count;
    }

    int maxSidebarScroll(final int[] rowHeights) {
        if (rowHeights == null || rowHeights.length == 0 || sidebarTreeHeight() <= 0) {
            return 0;
        }
        if (sidebarContentHeight(rowHeights) <= sidebarTreeHeight()) {
            return 0;
        }
        int used = 0;
        int start = rowHeights.length;
        for (int index = rowHeights.length - 1; index >= 0; index--) {
            final int needed = rowHeights[index] + (start < rowHeights.length ? SIDEBAR_ITEM_GAP : 0);
            if (used + needed > sidebarTreeHeight()) {
                break;
            }
            used += needed;
            start = index;
        }
        // Even the last row is taller than the tree viewport: keep the tree pinned at the top.
        return start == rowHeights.length ? 0 : start;
    }

    int clampSidebarScroll(final int offset, final int[] rowHeights) {
        return Math.max(0, Math.min(maxSidebarScroll(rowHeights), offset));
    }

    /**
     * The scroll offset that keeps {@code rowIndex} fully inside the visible tree window,
     * moving as little as possible from {@code offset}.
     */
    int sidebarScrollToReveal(final int offset, final int rowIndex, final int[] rowHeights) {
        if (rowHeights == null || rowHeights.length == 0 || sidebarTreeHeight() <= 0) {
            return 0;
        }
        final int max = maxSidebarScroll(rowHeights);
        final int start = Math.max(0, Math.min(max, offset));
        final int index = Math.max(0, Math.min(rowHeights.length - 1, rowIndex));
        if (index < start) {
            return Math.max(0, Math.min(max, index));
        }
        int candidate = start;
        while (candidate < index && rowExtent(candidate, index, rowHeights) > sidebarTreeHeight()) {
            candidate++;
        }
        return Math.max(0, Math.min(max, candidate));
    }

    /** Height from the top of {@code start} through the bottom of {@code end}, gaps included. */
    private static int rowExtent(final int start, final int end, final int[] rowHeights) {
        int extent = 0;
        for (int index = start; index <= end; index++) {
            if (index > start) {
                extent += SIDEBAR_ITEM_GAP;
            }
            extent += rowHeights[index];
        }
        return extent;
    }
}
