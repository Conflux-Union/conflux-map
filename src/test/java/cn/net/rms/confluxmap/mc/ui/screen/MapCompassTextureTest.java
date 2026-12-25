package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/** The shipped north arrow, which {@link MapCompass} blits as it is. */
final class MapCompassTextureTest {
    /** GUI scale 4 draws one texel per physical pixel; Minecraft builds no mipmaps for it. */
    private static final int TEXELS_PER_PIXEL = 4;
    private static final int RED = 0xE05252;
    private static final int RIM = 0x101010;

    @Test
    void theArrowIsDrawnOneTexelPerPhysicalPixelAtGuiScaleFour() throws IOException {
        final BufferedImage arrow = arrow();

        assertEquals(MapCompassLayout.ARROW * TEXELS_PER_PIXEL, arrow.getWidth(), "width");
        assertEquals(MapCompassLayout.ARROW * TEXELS_PER_PIXEL, arrow.getHeight(), "height");
    }

    @Test
    void theArrowIsItsOwnMirrorImage() throws IOException {
        // It turns about the texture's middle column, and the N is centred on the same line.
        final BufferedImage arrow = arrow();

        for (int y = 0; y < arrow.getHeight(); y++) {
            for (int x = 0; x < arrow.getWidth() / 2; x++) {
                assertEquals(
                    arrow.getRGB(arrow.getWidth() - 1 - x, y), arrow.getRGB(x, y), "texel " + x + "," + y
                );
            }
        }
    }

    @Test
    void theArrowIsRedWithADarkRimAndPointsUp() throws IOException {
        final BufferedImage arrow = arrow();
        final int[] top = firstInkRow(arrow);
        int[] bottom = null;
        for (int y = arrow.getHeight() - 1; bottom == null; y--) {
            bottom = inkSpan(arrow, y);
        }

        assertTrue(count(arrow, 0xFFFFFF, RED, 255, 255) > 0, "red fill");
        assertTrue(count(arrow, 0xFFFFFF, RIM, 255, 255) > 0, "dark rim");
        assertTrue(count(arrow, 0, 0, 1, 254) > 0, "antialiased edge");
        assertTrue(top[2] - top[1] < bottom[1] - bottom[0], "the narrow end must be at the top");
    }

    @Test
    void theArrowRequestsBlurredSampling() throws IOException {
        try (InputStream metadata = resource(MapCompass.ARROW_TEXTURE.getPath() + ".mcmeta")) {
            assertTrue(metadata != null, "the arrow is missing its .mcmeta");
            final String contents = new String(metadata.readAllBytes(), StandardCharsets.UTF_8)
                .replaceAll("\\s+", "");
            assertTrue(contents.contains("\"blur\":true"), "the arrow must request blur");
            assertTrue(contents.contains("\"clamp\":true"), "the arrow must request clamp");
        }
    }

    /** The shipped arrow, read through the identifier the compass binds. */
    static BufferedImage arrow() throws IOException {
        try (InputStream stream = resource(MapCompass.ARROW_TEXTURE.getPath())) {
            assertTrue(stream != null, "missing " + MapCompass.ARROW_TEXTURE);
            return ImageIO.read(stream);
        }
    }

    /** {@code {row, leftColumn, rightColumn}} of the first row with any ink. */
    static int[] firstInkRow(final BufferedImage image) {
        for (int y = 0; y < image.getHeight(); y++) {
            final int[] span = inkSpan(image, y);
            if (span != null) {
                return new int[] {y, span[0], span[1]};
            }
        }
        throw new AssertionError("the arrow draws nothing");
    }

    /** {@code {leftColumn, topRow, rightColumn, bottomRow}} around all the ink; the last two lie just past it. */
    static int[] inkBounds(final BufferedImage image) {
        int left = image.getWidth();
        int top = -1;
        int right = -1;
        int bottom = -1;
        for (int y = 0; y < image.getHeight(); y++) {
            final int[] span = inkSpan(image, y);
            if (span != null) {
                left = Math.min(left, span[0]);
                top = top < 0 ? y : top;
                right = Math.max(right, span[1] + 1);
                bottom = y + 1;
            }
        }
        if (top < 0) {
            throw new AssertionError("the arrow draws nothing");
        }
        return new int[] {left, top, right, bottom};
    }

    /** {@code {leftColumn, rightColumn}} of the ink in row {@code y}, or null when the row is clear. */
    private static int[] inkSpan(final BufferedImage image, final int y) {
        int left = -1;
        int right = -1;
        for (int x = 0; x < image.getWidth(); x++) {
            if ((image.getRGB(x, y) >>> 24) != 0) {
                left = left < 0 ? x : left;
                right = x;
            }
        }
        return left < 0 ? null : new int[] {left, right};
    }

    private static InputStream resource(final String path) {
        return MapCompassTextureTest.class.getResourceAsStream(
            "/assets/" + MapCompass.ARROW_TEXTURE.getNamespace() + "/" + path
        );
    }

    private static long count(
        final BufferedImage image,
        final int rgbMask,
        final int expectedRgb,
        final int minAlpha,
        final int maxAlpha
    ) {
        long count = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                final int argb = image.getRGB(x, y);
                final int alpha = argb >>> 24;
                if ((argb & rgbMask) == expectedRgb && alpha >= minAlpha && alpha <= maxAlpha) {
                    count++;
                }
            }
        }
        return count;
    }
}
