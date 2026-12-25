package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import cn.net.rms.confluxmap.core.annotation.RectangleSizeUnit;
import org.junit.jupiter.api.Test;

final class AnnotationRectangleSizeScreenTest {
    @Test
    void acceptsWholeSizesUpToTheWorldWidthInTheGivenUnit() {
        assertEquals(1, AnnotationRectangleSizeScreen.parseSize("1", RectangleSizeUnit.CHUNKS));
        assertEquals(16, AnnotationRectangleSizeScreen.parseSize("16", RectangleSizeUnit.BLOCKS));
        assertEquals(
            AnnotationRectangleSizeScreen.maxSize(RectangleSizeUnit.CHUNKS),
            AnnotationRectangleSizeScreen.parseSize("3750000", RectangleSizeUnit.CHUNKS)
        );
        assertEquals(
            AnnotationRectangleSizeScreen.maxSize(RectangleSizeUnit.BLOCKS),
            AnnotationRectangleSizeScreen.parseSize("60000000", RectangleSizeUnit.BLOCKS)
        );
    }

    @Test
    void rejectsEmptyZeroFractionalSignedAndOversizedSizes() {
        for (final String text : new String[]{"", "0", "1.5", " 1", "1 ", "+1", "abc"}) {
            assertNull(AnnotationRectangleSizeScreen.parseSize(text, RectangleSizeUnit.BLOCKS), text);
        }
        assertNull(AnnotationRectangleSizeScreen.parseSize("3750001", RectangleSizeUnit.CHUNKS));
        assertNull(AnnotationRectangleSizeScreen.parseSize("60000001", RectangleSizeUnit.BLOCKS));
        assertNull(AnnotationRectangleSizeScreen.parseSize("123456789", RectangleSizeUnit.BLOCKS));
    }

    @Test
    void thePanelTakesTheHalfOfTheScreenTheClickIsNotIn() {
        // 270 rows is 1080p at GUI scale 4: either half holds the 133-row panel with one row to spare.
        assertEquals(1, AnnotationRectangleSizeScreen.panelTop(270, 200));
        assertEquals(136, AnnotationRectangleSizeScreen.panelTop(270, 70));
        assertEquals(68, AnnotationRectangleSizeScreen.panelTop(540, 539));
        assertEquals(338, AnnotationRectangleSizeScreen.panelTop(540, 0));
    }

    @Test
    void aScreenTooShortForThePanelInOneHalfCentersIt() {
        assertEquals(53, AnnotationRectangleSizeScreen.panelTop(240, 200));
        assertEquals(53, AnnotationRectangleSizeScreen.panelTop(240, 10));
    }
}
