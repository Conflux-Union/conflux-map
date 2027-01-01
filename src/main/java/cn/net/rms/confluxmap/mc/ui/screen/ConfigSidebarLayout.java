package cn.net.rms.confluxmap.mc.ui.screen;

/**
 * Responsive geometry for the settings screen: a left category sidebar beside the
 * right-hand content column that holds the search field, the active-view header and
 * the scrollable setting rows. All values are screen pixels derived from plain
 * integers so every breakpoint stays unit-testable.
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
    static final int SIDEBAR_ITEM_GAP = 2;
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
    static final int SEARCH_GAP = 6;
    static final int HEADER_HEIGHT = 14;
    static final int HEADER_GAP = 4;

    static ConfigSidebarLayout fit(
        final int screenWidth,
        final int screenHeight,
        final int maxLabelWidth
    ) {
        final int width = Math.max(1, screenWidth);
        final int height = Math.max(1, screenHeight);
        final int available = Math.max(1, width - MARGIN * 2);
        // The sidebar reserves panel padding, the scrollbar gutter, the label inset and
        // the search badge column so the widest category label never truncates at the
        // default breakpoints.
        final int labelNeed = Math.max(0, maxLabelWidth) + SIDEBAR_LABEL_INSET
            + SIDEBAR_BADGE_RESERVE + SIDEBAR_PADDING * 2
            + SIDEBAR_SCROLLBAR_GAP + SIDEBAR_SCROLLBAR_WIDTH;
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

        final int searchY = BODY_TOP;
        final int headerY = searchY + SEARCH_HEIGHT + SEARCH_GAP;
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

    int searchX() {
        return contentX;
    }

    int searchWidth() {
        return contentWidth;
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

    int sidebarItemWidth() {
        return Math.max(
            0, sidebarWidth - SIDEBAR_PADDING * 2 - SIDEBAR_SCROLLBAR_GAP
                - SIDEBAR_SCROLLBAR_WIDTH
        );
    }

    int sidebarItemPitch() {
        return SIDEBAR_ITEM_HEIGHT + SIDEBAR_ITEM_GAP;
    }

    int sidebarScrollbarX() {
        return sidebarX + sidebarWidth - SIDEBAR_PADDING - SIDEBAR_SCROLLBAR_WIDTH;
    }

    /** Number of category rows that fit cleanly inside the panel without clipping. */
    int sidebarVisibleItems() {
        final int innerHeight = sidebarHeight - SIDEBAR_PADDING * 2;
        if (innerHeight < SIDEBAR_ITEM_HEIGHT) {
            return 0;
        }
        return 1 + (innerHeight - SIDEBAR_ITEM_HEIGHT) / sidebarItemPitch();
    }

    int sidebarItemY(final int index, final int scrollOffset) {
        return sidebarInnerY() + (index - scrollOffset) * sidebarItemPitch();
    }

    int maxSidebarScroll(final int itemCount) {
        final int visible = sidebarVisibleItems();
        return visible <= 0 ? 0 : Math.max(0, itemCount - visible);
    }

    int clampSidebarScroll(final int offset, final int itemCount) {
        return Math.max(0, Math.min(maxSidebarScroll(itemCount), offset));
    }

    /**
     * The scroll offset that keeps {@code index} fully inside the visible sidebar
     * window, moving as little as possible from {@code offset}.
     */
    int sidebarScrollToReveal(final int offset, final int index, final int itemCount) {
        final int visible = sidebarVisibleItems();
        if (visible <= 0 || itemCount <= 0) {
            return 0;
        }
        final int start = clampSidebarScroll(offset, itemCount);
        final int clampedIndex = Math.max(0, Math.min(itemCount - 1, index));
        if (clampedIndex < start) {
            return clampedIndex;
        }
        if (clampedIndex >= start + visible) {
            return clampSidebarScroll(clampedIndex - visible + 1, itemCount);
        }
        return start;
    }

    boolean sidebarContains(final double x, final double y) {
        return x >= sidebarX && x <= sidebarX + sidebarWidth
            && y >= sidebarY && y <= sidebarY + sidebarHeight;
    }
}
