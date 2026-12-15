package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

final class ConfigTabLayoutTest {
    @Test
    void wrapsCategoryTabsBeforeLabelsBecomeTooNarrow() {
        final ConfigTabLayout narrow = ConfigTabLayout.fit(320, 6, 8, 4, 24, 20);

        assertEquals(3, narrow.columns());
        assertEquals(2, narrow.rows());
        assertEquals(76, narrow.contentTop());
    }

    @Test
    void nineTabsFitTwoRowsWhenTheLocalizedCaptionsFitFiveAcross() {
        assertEquals(2, ConfigTabLayout.fit(427, 9, 8, 4, 24, 20, 78).rows());
        assertEquals(3, ConfigTabLayout.fit(427, 9, 8, 4, 24, 20, 88).rows());
        // Four tabs of width 72, three gaps of 4 and two margins of 8 need exactly 316 pixels.
        assertEquals(4, ConfigTabLayout.fit(316, 9, 8, 4, 24, 20, 72).columns());
        assertEquals(3, ConfigTabLayout.fit(315, 9, 8, 4, 24, 20, 72).columns());
    }

    @Test
    void keepsOneRowWhenTheScreenIsWideEnough() {
        final ConfigTabLayout wide = ConfigTabLayout.fit(854, 6, 8, 4, 24, 20);

        assertEquals(6, wide.columns());
        assertEquals(1, wide.rows());
        assertEquals(52, wide.contentTop());
    }
}
