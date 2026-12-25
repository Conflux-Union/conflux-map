package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Ids;
import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.render.TextureBinds;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;

/**
 * The map compass: a north-pointing arrow with an {@code N} at its tip, drawn straight on the map
 * with no plate under them and turned the way the map is (see {@link MapCompassLayout}).
 */
final class MapCompass {
    /** The arrow, pointing up. */
    static final Identifier ARROW_TEXTURE = Ids.of(
        "confluxmap", "textures/gui/compass/compass_north.png"
    );
    private static final int NORTH = 0xFFE05252;

    private MapCompass() {
    }

    /** Draws the compass the way its layout is turned: the arrow points north. */
    static void draw(
        final MapCompassLayout layout,
        final MinecraftClient client,
        final GuiDraw draw,
        final TextRenderer font
    ) {
        final String letter = CardinalYaw.NORTH.shortLabel();
        final MatrixStack matrices = draw.matrices();
        final float half = MapCompassLayout.ARROW / 2f;
        // The arrow is drawn at once: on 1.20-1.21.7, fills still held back would land over it.
        draw.flushGui();
        matrices.push();
        try {
            turnArrow(matrices, layout);
            TextureBinds.beginTexturedQuads();
            TextureBinds.bindTexture(client, ARROW_TEXTURE);
            GuiShapes.drawQuad(
                matrices, -half, -half, MapCompassLayout.ARROW, MapCompassLayout.ARROW, 0f, 0f, 1f, 1f
            );
        } finally {
            matrices.pop();
        }
        draw.drawTextWithShadow(font, letter, layout.letterLeft(), layout.letterTop(), NORTH);
    }

    /**
     * Draws the compass rotated to an arbitrary continuous screen angle (clockwise degrees from
     * straight up), used in Free-Orbit 3D mode so the arrow reflects actual yaw + pitch projection.
     */
    static void draw(
        final MapCompassLayout layout,
        final float northAngleDegrees,
        final MinecraftClient client,
        final GuiDraw draw,
        final TextRenderer font
    ) {
        final String letter = CardinalYaw.NORTH.shortLabel();
        final MatrixStack matrices = draw.matrices();
        final float half = MapCompassLayout.ARROW / 2f;
        draw.flushGui();
        matrices.push();
        try {
            matrices.translate(layout.centerX(), layout.centerY(), 0f);
            GuiShapes.rotateZ(matrices, northAngleDegrees);
            TextureBinds.beginTexturedQuads();
            TextureBinds.bindTexture(client, ARROW_TEXTURE);
            GuiShapes.drawQuad(
                matrices, -half, -half, MapCompassLayout.ARROW, MapCompassLayout.ARROW, 0f, 0f, 1f, 1f
            );
        } finally {
            matrices.pop();
        }
        final double rad = Math.toRadians(northAngleDegrees);
        final float radial = MapCompassLayout.TIP + MapCompassLayout.LETTER_GAP + MapCompassLayout.LETTER_HEIGHT * 0.5f;
        final float lx = layout.centerX() + (float) Math.sin(rad) * radial - layout.letterWidth() * 0.5f;
        final float ly = layout.centerY() - (float) Math.cos(rad) * radial - MapCompassLayout.LETTER_HEIGHT * 0.5f;
        draw.drawTextWithShadow(font, letter, Math.round(lx), Math.round(ly), NORTH);
    }

    /**
     * Moves the origin to the compass's centre and turns it a quarter round clockwise per yaw step,
     * the way the map is turned, so that what is drawn pointing up points north.
     */
    static void turnArrow(final MatrixStack matrices, final MapCompassLayout layout) {
        matrices.translate(layout.centerX(), layout.centerY(), 0f);
        GuiShapes.rotateZ(matrices, layout.yaw().screenRotationDegrees());
    }

    /** How wide the letter's ink is in {@code font}; a layout is placed clear of the toolbar by it. */
    static int letterWidth(final TextRenderer font) {
        return font.getWidth(CardinalYaw.NORTH.shortLabel()) - 1;
    }
}
