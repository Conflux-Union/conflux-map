package cn.net.rms.confluxmap.mc.ui.screen;

/** Responsive grid geometry for settings categories. */
record ConfigTabLayout(int columns, int rows, int tabWidth, int totalWidth, int contentTop) {
    private static final int MIN_TAB_WIDTH = 84;
    private static final int MAX_TAB_WIDTH = 110;

    static ConfigTabLayout fit(
        final int screenWidth,
        final int itemCount,
        final int margin,
        final int gap,
        final int tabY,
        final int tabHeight
    ) {
        return fit(screenWidth, itemCount, margin, gap, tabY, tabHeight, MIN_TAB_WIDTH);
    }

    static ConfigTabLayout fit(int screenWidth, int itemCount, int margin, int gap, int tabY,
                               int tabHeight, int labelWidth) {
        if (itemCount <= 0) {
            throw new IllegalArgumentException("itemCount must be positive");
        }
        final int available = Math.max(1, screenWidth - margin * 2);
        // Use the widest selected caption including its brackets, leaving room for button padding.
        final int minimum = Math.max(72, Math.min(MAX_TAB_WIDTH, labelWidth));
        final int fittingColumns = Math.max(1, (available + gap) / (minimum + gap));
        final int columns = Math.min(itemCount, fittingColumns);
        final int rows = (itemCount + columns - 1) / columns;
        final int tabWidth = Math.min(
            MAX_TAB_WIDTH,
            Math.max(1, (available - gap * (columns - 1)) / columns)
        );
        final int totalWidth = tabWidth * columns + gap * (columns - 1);
        final int contentTop = tabY + rows * tabHeight + (rows + 1) * gap;
        return new ConfigTabLayout(columns, rows, tabWidth, totalWidth, contentTop);
    }
}
