package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import javax.imageio.ImageIO;
import net.minecraft.client.util.math.MatrixStack;
//#if MC>=11904
//$$ import org.joml.Vector3f;
//#else
import net.minecraft.util.math.Vector4f;
//#endif
import org.junit.jupiter.api.Test;

final class MapCompassLayoutTest {
    /** Screen steps towards the top, right, bottom and left: the four places the map can put north. */
    private static final float[][] SCREEN_STEPS = {{0, -1}, {1, 0}, {0, 1}, {-1, 0}};
    /**
     * The N (5 wide, 7 tall) for each yaw, counted from the compass square's corner: its middle
     * line on the arrow's axis, two clear pixels past the arrow's tip.
     */
    private static final int[][] LETTER_AT = {{19, 5}, {31, 18}, {19, 31}, {7, 18}};
    private static final int N_WIDTH = 5;
    /** The first toolbar button's left edge, then where the expanded tools open, on a 480-wide screen. */
    private static final int TOOLBAR = 452;
    private static final int EXPANDED_TOOLS = 427;
    /** Text shadows fall one pixel right and down of their glyph. */
    private static final int SHADOW = 1;

    @Test
    void theArrowTipStaysOnTheCompassAxisAndPointsWhereTheMapPutsNorth() throws IOException {
        final BufferedImage arrow = MapCompassTextureTest.arrow();
        final int texelsPerPixel = arrow.getWidth() / MapCompassLayout.ARROW;
        final int[] rim = MapCompassTextureTest.firstInkRow(arrow);
        // The middle of the rim's top edge, in GUI pixels from the middle of the arrow's square.
        final float[] tip = {
            (rim[1] + rim[2] + 1) / 2f / texelsPerPixel - MapCompassLayout.ARROW / 2f,
            rim[0] / (float) texelsPerPixel - MapCompassLayout.ARROW / 2f
        };

        for (final CardinalYaw yaw : CardinalYaw.values()) {
            final MapProjection map = MapProjection.oblique25d(0, 64, 0, yaw, 480, 270, 1);
            final MapProjection.ScreenPoint centre = map.projectAtReferenceY(0, 0);
            // North is -Z.
            final MapProjection.ScreenPoint north = map.projectAtReferenceY(0, -100);
            final float[] step = north.x() > centre.x() ? SCREEN_STEPS[1]
                : north.x() < centre.x() ? SCREEN_STEPS[3]
                : north.y() > centre.y() ? SCREEN_STEPS[2] : SCREEN_STEPS[0];

            final MatrixStack matrices = new MatrixStack();
            MapCompass.turnArrow(matrices, new MapCompassLayout(yaw, N_WIDTH, 300, 40));
            final float[] onScreen = onScreen(matrices, tip);

            // 21.5 is the middle of the 43-pixel square; the rim reaches TIP from there.
            assertEquals(300 + 21.5f + MapCompassLayout.TIP * step[0], onScreen[0], 1e-3f, yaw + " tip x");
            assertEquals(40 + 21.5f + MapCompassLayout.TIP * step[1], onScreen[1], 1e-3f, yaw + " tip y");
        }
    }

    @Test
    void theLetterFollowsTheArrowTipOnItsAxis() {
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            final int[] at = LETTER_AT[yaw.index()];
            final MapCompassLayout layout = new MapCompassLayout(yaw, N_WIDTH, 300, 40);

            assertEquals(at[0], layout.letterLeft() - layout.x(), yaw + " letter left");
            assertEquals(at[1], layout.letterTop() - layout.y(), yaw + " letter top");
        }
    }

    /** The letter's ink is what the placement centres, and the default font is what supplies it. */
    @Test
    void theDefaultFontSCapitalHasTheInkTheLetterPlacementAssumes() throws IOException {
        try (InputStream sheet = MapCompassLayoutTest.class.getResourceAsStream(
            "/assets/minecraft/textures/font/ascii.png"
        )) {
            assumeTrue(sheet != null, "the vanilla font sheet is not on the test classpath");
            // Sixteen glyphs to a row from U+0000, each in a square cell.
            final BufferedImage font = ImageIO.read(sheet);
            final int cell = font.getWidth() / 16;
            final BufferedImage glyph = font.getSubimage('N' % 16 * cell, 'N' / 16 * cell, cell, cell);

            int left = cell;
            int top = cell;
            int right = -1;
            int bottom = -1;
            for (int y = 0; y < cell; y++) {
                for (int x = 0; x < cell; x++) {
                    if ((glyph.getRGB(x, y) >>> 24) != 0) {
                        left = Math.min(left, x);
                        top = Math.min(top, y);
                        right = Math.max(right, x);
                        bottom = Math.max(bottom, y);
                    }
                }
            }

            assertTrue(right >= left, "the sheet has no N");
            assertEquals(0, left, "text is drawn from the top-left of the glyph's cell");
            assertEquals(0, top, "text is drawn from the top-left of the glyph's cell");
            assertEquals(1, (right - left + 1) % 2, "an odd width lets the N's middle column sit on a pixel");
            assertEquals(MapCompassLayout.LETTER_HEIGHT, bottom + 1, "the N's ink height");
        }
    }

    @Test
    void theCompassInkEndsAGapShortOfTheToolbarHoweverTheMapIsTurned() throws IOException {
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            // Nothing expanded, so the call passes the screen's width: 480, with the toolbar starting at x = 452.
            final MapCompassLayout layout = FullscreenMapScreen.compassBeside(480, 480, 40, yaw, N_WIDTH);
            final float inkRight = drawn(layout)[2];

            assertEquals(40 + LETTER_AT[yaw.index()][1], layout.letterTop(), yaw + " letter top");
            assertTrue(inkRight <= TOOLBAR - FullscreenMapScreen.COMPASS_GAP, yaw + " reaches into the toolbar's gap");
            // Sideways, the rim's last row stops three quarters of a pixel short of the arrow's square.
            assertTrue(inkRight > TOOLBAR - FullscreenMapScreen.COMPASS_GAP - 1, yaw + " idles short of its gap");
        }
    }

    /** The scale label's line starts at the top margin; the toolbar's row starts five below that nine-pixel line. */
    @Test
    void theCompassKeepsFromTheToolbarTheGapTheScaleLabelLeavesAboveIt() {
        final int toolbarRow = FullscreenMapScreen.toolbarTop(9);
        // The label's tallest glyphs, its Chinese ones, reach eight pixels down the line.
        final int scaleBottom = FullscreenMapScreen.MARGIN + 8;
        final MapCompassLayout compass =
            FullscreenMapScreen.compassBeside(480, 480, toolbarRow, CardinalYaw.NORTH, N_WIDTH);

        assertEquals(compass.top() - scaleBottom, FullscreenMapScreen.COMPASS_GAP, "the compass's gap to the toolbar");
    }

    /** The first tool group fills the toolbar's top slot: removing the coordinate jump button left no blank row. */
    @Test
    void theViewGroupStartsAtTheToolbarTopWithNoVacantSlot() {
        final int top = FullscreenMapScreen.toolbarTop(9);
        final int step = FullscreenMapScreen.CONTROL_SIZE + FullscreenMapScreen.CONTROL_GAP;

        assertEquals(FullscreenMapScreen.MARGIN + 9 + 5, top);
        assertEquals(top, FullscreenMapScreen.toolGroupY(top, FullscreenMapToolPanel.Group.VIEW));
        assertEquals(top + step, FullscreenMapScreen.toolGroupY(top, FullscreenMapToolPanel.Group.WAYPOINTS));
        assertEquals(top + step * 2, FullscreenMapScreen.toolGroupY(top, FullscreenMapToolPanel.Group.DRAWING));
        assertEquals(top + step * 3, FullscreenMapScreen.toolGroupY(top, FullscreenMapToolPanel.Group.ACTIONS));
        // The compass rests on that same top row, beside the view button when collapsed.
        assertEquals(top, FullscreenMapScreen.compassBeside(480, 480, top, CardinalYaw.NORTH, N_WIDTH).y());
    }

    /** Map overlays are kept out of the compass's box, so the box holds what is drawn and no empty map. */
    @Test
    void theCompassBoxIsWhatItDraws() throws IOException {
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            final MapCompassLayout layout = FullscreenMapScreen.compassBeside(480, TOOLBAR, 40, yaw, N_WIDTH);
            final float[] drawn = drawn(layout);

            fits(yaw + " column", drawn[0], drawn[2], layout.left(), layout.right());
            fits(yaw + " row", drawn[1], drawn[3], layout.top(), layout.bottom());
        }
    }

    @Test
    void theCompassMovesClearOfExpandedToolButtons() {
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            // Fully expanded, the tools open at x = 427, over where the compass rests.
            assertEquals(EXPANDED_TOOLS - FullscreenMapScreen.COMPASS_GAP,
                FullscreenMapScreen.compassBeside(480, EXPANDED_TOOLS, 0, yaw, N_WIDTH).right(), yaw + " expanded");

            // Flying in from the toolbar, they push it out of the way only as far as they have come.
            // 480 is the screen's width, the call made while nothing is expanded.
            for (final int leftmost : new int[] {480, 452, 450, 440, 430}) {
                assertEquals(Math.min(TOOLBAR, leftmost) - FullscreenMapScreen.COMPASS_GAP,
                    FullscreenMapScreen.compassBeside(480, leftmost, 0, yaw, N_WIDTH).right(),
                    yaw + " with a tool button at x = " + leftmost);
            }
        }
    }

    /** The drawn span {@code [from, to]} lies within the box's {@code [near, far]} and comes within a pixel of both ends. */
    private static void fits(
        final String what, final float from, final float to, final int near, final int far
    ) {
        assertTrue(near <= from && to <= far, what + " is drawn outside its box");
        assertTrue(from - near < 1 && far - to < 1, what + " leaves an idle pixel in its box");
    }

    /**
     * What the compass draws for {@code layout}, as it lands on screen: the shipped arrow's ink turned the way the
     * map is, the letter and its shadow. {@code {left, top, right, bottom}}, the last two past the ink.
     */
    private static float[] drawn(final MapCompassLayout layout) throws IOException {
        final BufferedImage arrow = MapCompassTextureTest.arrow();
        final int texelsPerPixel = arrow.getWidth() / MapCompassLayout.ARROW;
        final int[] ink = MapCompassTextureTest.inkBounds(arrow);
        final MatrixStack matrices = new MatrixStack();
        MapCompass.turnArrow(matrices, layout);

        float left = layout.letterLeft();
        float top = layout.letterTop();
        float right = left + layout.letterWidth() + SHADOW;
        float bottom = top + MapCompassLayout.LETTER_HEIGHT + SHADOW;
        for (final int[] corner : new int[][] {{ink[0], ink[1]}, {ink[2], ink[1]}, {ink[0], ink[3]}, {ink[2], ink[3]}}) {
            final float[] onScreen = onScreen(matrices, new float[] {
                corner[0] / (float) texelsPerPixel - MapCompassLayout.ARROW / 2f,
                corner[1] / (float) texelsPerPixel - MapCompassLayout.ARROW / 2f
            });
            left = Math.min(left, onScreen[0]);
            top = Math.min(top, onScreen[1]);
            right = Math.max(right, onScreen[0]);
            bottom = Math.max(bottom, onScreen[1]);
        }
        return new float[] {left, top, right, bottom};
    }

    /** {@code point} in GUI pixels, as {@code matrices} places it on screen. */
    private static float[] onScreen(final MatrixStack matrices, final float[] point) {
        //#if MC>=11904
        //$$ final Vector3f onScreen = matrices.peek().getPositionMatrix()
        //$$     .transformPosition(new Vector3f(point[0], point[1], 0f));
        //$$ return new float[] {onScreen.x, onScreen.y};
        //#else
        final Vector4f onScreen = new Vector4f(point[0], point[1], 0f, 1f);
        onScreen.transform(matrices.peek().getModel());
        return new float[] {onScreen.getX(), onScreen.getY()};
        //#endif
    }
}
