package cn.net.rms.confluxmap.mc.ui;

import cn.net.rms.confluxmap.core.predict.StructureIndex;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.mc.render.GuiShapes;

/** Vanilla-texture structure icon with state-specific framing. */
public final class StructureMarkerRenderer {
    public static final float SIZE = 18f;
    static final int CANDIDATE_BORDER = 0xB34FA3FF;
    static final int VERIFIED_BORDER = 0xFF55D6A5;
    private static final int HOVER_TINT = 0x80FFFFFF;

    private StructureMarkerRenderer() {
    }

    public static void draw(
        final GuiDraw draw,
        final StructureIndex.Marker marker,
        final float x,
        final float y,
        final boolean hovered
    ) {
        draw(draw, marker, x, y, hovered, SIZE, true, 2, CANDIDATE_BORDER, VERIFIED_BORDER);
    }

    public static void draw(
        final GuiDraw draw,
        final StructureIndex.Marker marker,
        final float x,
        final float y,
        final boolean hovered,
        final float size,
        final boolean borderEnabled,
        final int borderThickness,
        final int candidateBorderArgb,
        final int verifiedBorderArgb
    ) {
        final float left = x - size * 0.5f;
        final float top = y - size * 0.5f;
        final float inset = iconInset(borderEnabled, borderThickness);
        if (borderEnabled) {
            final int border = borderColor(marker.state(), hovered, candidateBorderArgb, verifiedBorderArgb);
            GuiShapes.fillRect(draw.matrices(), left, top, size, size, 0xE0101010);
            GuiShapes.fillRect(draw.matrices(), left + 1f, top + 1f, size - 2f, size - 2f, border);
            final float innerSize = Math.max(4f, size - 2f * inset);
            GuiShapes.fillRect(draw.matrices(), left + inset, top + inset, innerSize, innerSize, 0xE0101010);
        }
        final float iconSize = borderEnabled ? Math.max(4f, size - 2f * inset) : size;
        StructureIconCatalog.draw(
            draw,
            marker.type(),
            marker.variant(),
            left + inset,
            top + inset,
            iconSize,
            (hovered || marker.state() == StructureIndex.State.VERIFIED) ? 0xFFFFFFFF : 0xD9FFFFFF
        );
    }

    static float iconInset(final boolean borderEnabled, final int borderThickness) {
        if (!borderEnabled) {
            return 0f;
        }
        final int clamped = Math.max(1, Math.min(3, borderThickness));
        return 1f + clamped;
    }

    static int borderColor(final StructureIndex.State state) {
        return state == StructureIndex.State.VERIFIED ? VERIFIED_BORDER : CANDIDATE_BORDER;
    }

    static int borderColor(final StructureIndex.State state, final boolean hovered) {
        return borderColor(state, hovered, CANDIDATE_BORDER, VERIFIED_BORDER);
    }

    static int borderColor(
        final StructureIndex.State state,
        final boolean hovered,
        final int candidateArgb,
        final int verifiedArgb
    ) {
        final int base = state == StructureIndex.State.VERIFIED ? verifiedArgb : candidateArgb;
        return hovered ? Argb.blendOver(0xFF000000 | base, HOVER_TINT) : base;
    }
}
