package cn.net.rms.confluxmap.core.loadstate;

import cn.net.rms.confluxmap.core.net.ChunkLoadBand;
import cn.net.rms.confluxmap.core.util.Argb;

/** Zoom-dependent decoration policy kept independent of Minecraft rendering APIs. */
public record ChunkLoadOverlayStyle(boolean drawOutline, boolean drawLevelLabel) {
    private static final double MIN_OUTLINE_WIDTH = 4.0;
    private static final double MIN_LABEL_WIDTH = 24.0;

    // Neighbours each draw half the shared line. Keep it at one GUI pixel until
    // chunks exceed 16 pixels, then grow to the original two-pixel maximum.
    private static final float GRID_SPACING = 16f;

    public static float rangeWidth(final float chunkWidth) {
        return Math.max(1f, Math.min(2f, chunkWidth / GRID_SPACING));
    }

    public static int gridColor(final int color, final float chunkWidth) {
        return Argb.scaleAlpha(color, Math.min(1f, Math.max(0f, chunkWidth / GRID_SPACING)));
    }

    /** Shared by the live overlay and PNG export. Higher transparency exposes more terrain. */
    public record Palette(int entity, int block, int border, int outline) {
        public static Palette forTransparency(final int percent) {
            final int opacity = 100 - Math.max(0, Math.min(100, percent));
            if (opacity == 0) return new Palette(0, 0, 0, 0);
            // Give the outline twice the fill opacity, while letting a fully hidden layer disappear.
            final int outlineOpacity = Math.min(100, opacity * 2);
            return new Palette(
                Argb.withAlphaPercent(0x48B85E, opacity),
                Argb.withAlphaPercent(0xD8A83E, opacity),
                Argb.withAlphaPercent(0x4E78C4, opacity),
                Argb.withAlphaPercent(0x101018, outlineOpacity)
            );
        }

        public int fill(final ChunkLoadBand band) {
            return switch (band) {
                case ENTITY_TICKING -> entity;
                case BLOCK_TICKING -> block;
                case BORDER -> border;
                case UNLOADED -> Argb.TRANSPARENT;
            };
        }
    }

    public static ChunkLoadOverlayStyle forChunkWidth(
        final double chunkWidth,
        final ChunkLoadDetailMode detailMode
    ) {
        return new ChunkLoadOverlayStyle(
            chunkWidth >= MIN_OUTLINE_WIDTH,
            detailMode == ChunkLoadDetailMode.EXACT && chunkWidth >= MIN_LABEL_WIDTH
        );
    }
}
