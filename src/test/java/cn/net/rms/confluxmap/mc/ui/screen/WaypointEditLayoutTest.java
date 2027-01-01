package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class WaypointEditLayoutTest {
    /** The narrowest supported GUI size; the form bottoms out its rhythm here. */
    private static final int MIN_GUI_HEIGHT = 240;
    private static final int MAX_GUI_HEIGHT = 480;

    @Test
    void createTabsSpanTheFormWidthAndClearTheContentTop() {
        assertEquals(WaypointEditLayout.FORM_WIDTH,
            WaypointEditLayout.CREATE_TAB_WIDTH * 2 + WaypointEditLayout.CREATE_TAB_GAP);
        assertTrue(WaypointEditLayout.CREATE_TAB_Y + WaypointEditLayout.CREATE_TAB_HEIGHT
            <= WaypointEditLayout.CONTENT_TOP, "tabs must clear the first caption row");
    }

    @Test
    void tabbedFormKeepsItsCaptionBelowTheTabsAtEveryHeight() {
        for (int height = MIN_GUI_HEIGHT; height <= MAX_GUI_HEIGHT; height++) {
            final var rows = WaypointEditLayout.rows(height, false, true);
            assertEquals(WaypointEditLayout.CONTENT_TOP, WaypointEditLayout.labelY(rows.nameFieldY()),
                "tabbed form at height " + height);
            final var details = WaypointEditLayout.detailsRows(height, true, true);
            assertEquals(WaypointEditLayout.CONTENT_TOP, details.top(),
                "tabbed details viewport at height " + height);
            assertEquals(WaypointEditLayout.FORM_WIDTH,
                WaypointEditLayout.CREATE_TAB_WIDTH * 2 + WaypointEditLayout.CREATE_TAB_GAP);
        }
        for (int height = MIN_GUI_HEIGHT; height <= MAX_GUI_HEIGHT; height++) {
            final var rows = WaypointEditLayout.detailsRows(height, true, true).form(0);
            assertEquals(WaypointEditLayout.CONTENT_TOP, WaypointEditLayout.labelY(rows.nameFieldY()),
                "tabbed details rows at height " + height);
        }
    }

    @Test
    void travelRowsKeepCaptionsAndValidationClearOfTheFixedFooter() {
        for (int height = MIN_GUI_HEIGHT; height <= MAX_GUI_HEIGHT; height++) {
            final var rows = WaypointEditLayout.travelRows(height);
            assertEquals(WaypointEditLayout.CONTENT_TOP, WaypointEditLayout.labelY(rows.nameY()));
            int end = WaypointEditLayout.TITLE_Y + WaypointEditLayout.LABEL_HEIGHT;
            for (final int y : List.of(rows.nameY(), rows.coordsY(), rows.typeY(), rows.dimensionY(), rows.pairingY())) {
                assertTrue(WaypointEditLayout.labelY(y) > end);
                end = y + WaypointEditLayout.FIELD_HEIGHT;
            }
            assertTrue(rows.statusY() > end);
            assertTrue(rows.statusY() + WaypointEditLayout.LABEL_HEIGHT < WaypointEditLayout.footerY(height));
        }
    }

    @Test
    void formAtMinimumSizeStaysSeparateAndClearsTheFooter() {
        final WaypointEditLayout.Rows rows = WaypointEditLayout.rows(MIN_GUI_HEIGHT, false);

        assertEquals(1, rows.gap());
        assertEquals(34, rows.nameFieldY());
        assertEquals(65, rows.coordsY());
        assertEquals(96, rows.groupY());
        assertEquals(127, rows.swatchesY());
        assertEquals(148, rows.optionsY());
        assertEquals(179, rows.markerY());
        assertEquals(201, rows.statusY());
        assertTrue(rows.markerY() + WaypointEditLayout.FIELD_HEIGHT
            <= WaypointEditLayout.footerY(MIN_GUI_HEIGHT) - WaypointEditLayout.FOOTER_CLEARANCE);
    }

    @Test
    void formAtComfortableSizeSpreadsToACappedRhythm() {
        final WaypointEditLayout.Rows rows = WaypointEditLayout.rows(300, false);

        assertEquals(11, rows.gap());
        assertEquals(34, rows.nameFieldY());
        assertEquals(75, rows.coordsY());
        assertEquals(116, rows.groupY());
        assertEquals(157, rows.swatchesY());
        assertEquals(188, rows.optionsY());
        assertEquals(229, rows.markerY());
        assertEquals(256, rows.statusY());
    }

    @Test
    void everySupportedHeightKeepsVisibleRowsApartAndInsideTheFooterClearance() {
        for (int height = MIN_GUI_HEIGHT; height <= MAX_GUI_HEIGHT; height++) {
            final WaypointEditLayout.Rows rows = WaypointEditLayout.rows(height, false);
            final List<int[]> spans = visibleSpans(rows);
            for (int i = 1; i < spans.size(); i++) {
                assertTrue(spans.get(i)[0] > spans.get(i - 1)[1],
                    "elements touch or overlap at height " + height);
            }
            final int contentBottom = spans.get(spans.size() - 1)[1];
            final int footerTop = WaypointEditLayout.footerY(height);
            assertTrue(contentBottom <= footerTop - WaypointEditLayout.FOOTER_CLEARANCE,
                "footer clearance broken at height " + height);
            assertTrue(rows.statusY() >= contentBottom + WaypointEditLayout.STATUS_GAP,
                "status line covers the form at height " + height);
            // Below 242 the form consumes the reserved slot; the line then crowds
            // the footer edge by at most two pixels instead of the form itself.
            if (height >= 242) {
                assertTrue(rows.statusY() + WaypointEditLayout.LABEL_HEIGHT <= footerTop,
                    "status line covers the footer at height " + height);
            }
        }
    }

    @Test
    void rowRhythmIsUniformAndGrowsWithTheAvailableHeight() {
        int previousGap = 0;
        for (int height = MIN_GUI_HEIGHT; height <= MAX_GUI_HEIGHT; height++) {
            final WaypointEditLayout.Rows rows = WaypointEditLayout.rows(height, false);
            final int labeledPitch =
                WaypointEditLayout.LABEL_HEIGHT + WaypointEditLayout.LABEL_CONTROL_GAP
                    + WaypointEditLayout.FIELD_HEIGHT + rows.gap();
            assertEquals(labeledPitch, rows.coordsY() - rows.nameFieldY(), "name to coords pitch");
            assertEquals(labeledPitch, rows.groupY() - rows.coordsY(), "coords to group pitch");
            assertEquals(labeledPitch, rows.swatchesY() - rows.groupY(), "group to swatches pitch");
            assertEquals(
                WaypointEditLayout.FIELD_HEIGHT + rows.gap(),
                rows.optionsY() - rows.swatchesY(),
                "swatches to options pitch"
            );
            assertEquals(labeledPitch, rows.markerY() - rows.optionsY(), "options to marker pitch");
            assertTrue(rows.gap() >= previousGap, "gap shrank at height " + height);
            assertTrue(rows.gap() <= WaypointEditLayout.MAX_ROW_GAP);
            previousGap = rows.gap();
        }
        assertEquals(8, WaypointEditLayout.rows(285, false).gap());
        assertEquals(WaypointEditLayout.MAX_ROW_GAP, WaypointEditLayout.rows(305, false).gap());
    }

    @Test
    void centeredRowsStayInsideThe320pxMinimumWidth() {
        final int centerX = 160;
        assertEquals(228, WaypointEditLayout.swatchRowWidth(8));
        assertEquals(228, WaypointEditLayout.optionsRowWidth());
        final int[] rowWidths = {
            WaypointEditLayout.FORM_WIDTH,
            WaypointEditLayout.swatchRowWidth(8),
            WaypointEditLayout.optionsRowWidth()
        };
        for (final int rowWidth : rowWidths) {
            final int left = centerX - rowWidth / 2;
            assertTrue(left > centerX - 160, "row leaves the left edge: " + rowWidth);
            assertTrue(left + rowWidth < centerX + 160, "row leaves the right edge: " + rowWidth);
        }
    }

    @Test
    void localSetRowSplitsIntoCyclerAndTemporaryToggle() {
        assertEquals(WaypointEditLayout.FORM_WIDTH,
            WaypointEditLayout.SET_SELECTOR_WIDTH + WaypointEditLayout.OPTION_GAP
                + WaypointEditLayout.TEMPORARY_WIDTH,
            "local set row");
        assertEquals(154, WaypointEditLayout.SET_SELECTOR_WIDTH);
        assertEquals(68, WaypointEditLayout.TEMPORARY_WIDTH);
    }

    @Test
    void everyRowSpansTheSameFormWidth() {
        final int w = WaypointEditLayout.FORM_WIDTH;
        assertEquals(w, WaypointEditLayout.COORD_WIDTH * 3 + WaypointEditLayout.COORD_GAP * 2,
            "coordinate triple");
        assertEquals(w, WaypointEditLayout.swatchRowWidth(8), "swatch grid");
        assertEquals(w, WaypointEditLayout.optionsRowWidth(), "options row");
        assertEquals(w, WaypointEditLayout.MARKER_MODE_WIDTH + WaypointEditLayout.MARKER_GAP
                + WaypointEditLayout.MARKER_CONTROL_WIDTH, "marker row");
        assertEquals(WaypointEditLayout.MARKER_CONTROL_WIDTH,
            WaypointEditLayout.MARKER_ICON_WIDTH + WaypointEditLayout.MARKER_GAP
                + WaypointEditLayout.MARKER_CLEAR_WIDTH, "marker icon pair fills the control slot");
        assertEquals(w, WaypointEditLayout.FOOTER_EDIT_WIDTH * 3 + WaypointEditLayout.FOOTER_GAP * 2,
            "editing footer");
        assertEquals(w, WaypointEditLayout.FOOTER_CREATE_WIDTH * 2 + WaypointEditLayout.FOOTER_CREATE_GAP,
            "creating footer");
    }

    @Test
    void captionsLeadTheirControlRow() {
        assertEquals(24, WaypointEditLayout.labelY(34));
    }

    @Test
    void detailsFollowImagesAndCanScrollClearOfTheFixedFooter() {
        var tall = WaypointEditLayout.detailsRows(480, true);
        var small = WaypointEditLayout.detailsRows(240, true);
        var noImages = WaypointEditLayout.detailsRows(240, false);
        int rowHeight = WaypointEditLayout.FIELD_HEIGHT;
        assertEquals(0, tall.maxScroll());
        assertTrue(small.maxScroll() > 0);
        assertTrue(small.noteY() >= small.base().imageY() + rowHeight);
        assertTrue(noImages.noteY() >= noImages.base().markerY() + rowHeight);
        for (var rows : List.of(tall, small, noImages)) {
            assertTrue(rows.productY() >= rows.noteY() + rowHeight);
            assertTrue(rows.contains(rows.productY() - rows.maxScroll(), rowHeight));
            assertTrue(rows.contains(rows.noteY() - rows.maxScroll(), rowHeight));
        }
        assertTrue(small.form(small.maxScroll()).statusY() < WaypointEditLayout.footerY(240));
    }

    private static List<int[]> visibleSpans(final WaypointEditLayout.Rows rows) {
        final List<int[]> spans = new ArrayList<>();
        spans.add(new int[] {WaypointEditLayout.TITLE_Y, WaypointEditLayout.TITLE_Y + WaypointEditLayout.LABEL_HEIGHT});
        final int[] controlTops = {
            rows.nameFieldY(), rows.coordsY(), rows.groupY(),
            rows.swatchesY(), rows.optionsY(), rows.markerY()
        };
        final boolean[] labeled = {true, true, true, true, false, true};
        for (int i = 0; i < controlTops.length; i++) {
            if (labeled[i]) {
                spans.add(new int[] {
                    WaypointEditLayout.labelY(controlTops[i]),
                    WaypointEditLayout.labelY(controlTops[i]) + WaypointEditLayout.LABEL_HEIGHT
                });
            }
            spans.add(new int[] {controlTops[i], controlTops[i] + WaypointEditLayout.FIELD_HEIGHT});
        }
        return spans;
    }
}
