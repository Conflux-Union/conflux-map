package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderEntry;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.util.math.MatrixStack;

/**
 * Keyboard-navigation chrome for the fullscreen map: a pixel-aligned center crosshair and a
 * sharp-bordered hint for the snapped waypoint. Reuses the location menu's panel styling so
 * the overlay stays native to the map's existing look.
 */
final class MapKeyboardSnapOverlay {
    private static final int CROSSHAIR_ARM_PX = 4;
    private static final int CROSSHAIR_GAP_PX = 2;
    private static final int CROSSHAIR_SHADOW_PX = 1;
    private static final int CROSSHAIR_COLOR = 0xFFFFFFFF;
    private static final int CROSSHAIR_SHADOW_COLOR = 0xCC101018;

    private static final int HINT_PADDING_X = 5;
    private static final int HINT_PADDING_Y = 4;
    private static final int HINT_GAP_ABOVE_FOOTER = 3;
    private static final int HINT_NAME_COLOR = 0xFFFFFFFF;
    private static final int HINT_COORD_COLOR = 0xFFDDDDDD;
    private static final int HINT_SEPARATOR_COLOR = 0xFF9A9AA8;
    private static final int HINT_TELEPORT_COLOR = 0xFF55FF55;
    private static final String HINT_SEPARATOR = " · ";
    private static final String TELEPORT_KEY_LABEL = "T";

    private MapKeyboardSnapOverlay() {
    }

    /** Minimal crosshair at the map center; a 1px dark shadow keeps it legible over bright terrain. */
    static void drawCrosshair(final GuiDraw draw, final MapFrameContext frame) {
        final int centerX = frame.viewportWidth() / 2;
        final int centerY = frame.viewportHeight() / 2;
        final MatrixStack matrices = draw.matrices();
        drawCrosshairPass(matrices, centerX + CROSSHAIR_SHADOW_PX, centerY + CROSSHAIR_SHADOW_PX,
            CROSSHAIR_SHADOW_COLOR);
        drawCrosshairPass(matrices, centerX, centerY, CROSSHAIR_COLOR);
    }

    private static void drawCrosshairPass(
        final MatrixStack matrices,
        final int centerX,
        final int centerY,
        final int color
    ) {
        final int inner = CROSSHAIR_GAP_PX;
        final int outer = inner + CROSSHAIR_ARM_PX;
        GuiShapes.fillRect(matrices, centerX - outer, centerY, outer - inner, 1, color);
        GuiShapes.fillRect(matrices, centerX + inner, centerY, outer - inner, 1, color);
        GuiShapes.fillRect(matrices, centerX, centerY - outer, 1, outer - inner, color);
        GuiShapes.fillRect(matrices, centerX, centerY + inner, 1, outer - inner, color);
    }

    /**
     * Bottom hint above the cursor footer: waypoint name, stored coordinates and the teleport
     * shortcut when the teleport command is usable for this target.
     */
    static void drawSnapHint(
        final GuiDraw draw,
        final TextRenderer font,
        final MapFrameContext frame,
        final WaypointRenderEntry waypoint,
        final boolean teleportAvailable
    ) {
        final String coords = ((int) Math.floor(waypoint.x())) + ", "
            + (int) Math.floor(waypoint.y()) + ", " + (int) Math.floor(waypoint.z());
        final String teleport = teleportAvailable
            ? Texts.translatable("confluxmap.map.keyboard_snap.teleport", TELEPORT_KEY_LABEL).getString()
            : "";
        final int separatorWidth = font.getWidth(HINT_SEPARATOR);
        final int coordsWidth = font.getWidth(coords);
        final int teleportWidth = teleport.isEmpty() ? 0 : font.getWidth(teleport);
        final int maxPanelWidth = Math.max(
            1, frame.viewportWidth() - 2 * FullscreenMapScreen.MARGIN
        );
        final int contentBudget = Math.max(0, maxPanelWidth - 2 * HINT_PADDING_X);
        final int teleportBlock = teleport.isEmpty() ? 0 : separatorWidth + teleportWidth;
        final int nameBudget = contentBudget - coordsWidth - teleportBlock - separatorWidth;
        final String name = nameBudget > 0 ? font.trimToWidth(waypoint.name(), nameBudget) : "";
        final int nameWidth = font.getWidth(name);

        int contentWidth = coordsWidth;
        if (nameWidth > 0) {
            contentWidth += nameWidth + separatorWidth;
        }
        if (!teleport.isEmpty()) {
            contentWidth += separatorWidth + teleportWidth;
        }
        final int panelWidth = Math.min(contentWidth + 2 * HINT_PADDING_X, maxPanelWidth);
        final int panelHeight = font.fontHeight + 2 * HINT_PADDING_Y;
        final int panelX = Math.max(FullscreenMapScreen.MARGIN, (frame.viewportWidth() - panelWidth) / 2);
        final int footerTop = frame.viewportHeight() - FullscreenMapScreen.MARGIN - 10;
        final int panelY = Math.max(
            FullscreenMapScreen.MARGIN,
            footerTop - HINT_GAP_ABOVE_FOOTER - panelHeight
        );
        FullscreenMapLocationMenu.drawPanel(
            draw, new FullscreenMapLocationMenu.Bounds(panelX, panelY, panelWidth, panelHeight)
        );

        int textX = panelX + HINT_PADDING_X;
        final int textY = panelY + HINT_PADDING_Y;
        if (nameWidth > 0) {
            draw.drawTextWithShadow(font, name, textX, textY, HINT_NAME_COLOR);
            textX += nameWidth;
            draw.drawTextWithShadow(font, HINT_SEPARATOR, textX, textY, HINT_SEPARATOR_COLOR);
            textX += separatorWidth;
        }
        draw.drawTextWithShadow(font, coords, textX, textY, HINT_COORD_COLOR);
        textX += coordsWidth;
        if (!teleport.isEmpty()) {
            draw.drawTextWithShadow(font, HINT_SEPARATOR, textX, textY, HINT_SEPARATOR_COLOR);
            textX += separatorWidth;
            draw.drawTextWithShadow(font, teleport, textX, textY, HINT_TELEPORT_COLOR);
        }
    }
}
