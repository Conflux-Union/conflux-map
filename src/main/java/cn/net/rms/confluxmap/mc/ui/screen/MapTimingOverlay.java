package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.loadstate.ChunkScreenRect;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.mc.net.ChunkTimingClient;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.ArrayList;
import java.util.List;

/** Temporary profiling session. Closing the live map always stops collection. */
final class MapTimingOverlay {
    private final FullscreenMapScreen screen;
    private final ChunkTimingClient client;
    private boolean enabled;
    private TimingSnapshotS2C displayed;
    private final List<GuiShapes.ColoredRect> cells = new ArrayList<>();
    private final List<Label> labels = new ArrayList<>();
    private double centerX, centerZ, scale, refY;
    private int width, height;
    private boolean oblique;
    private double obliqueYawDeg;
    private double obliquePitchDeg;

    private record Label(String text, float x, float y) {
    }

    MapTimingOverlay(final FullscreenMapScreen screen, final ChunkTimingClient client) {
        this.screen = screen;
        this.client = client;
    }

    boolean available() {
        return screen.viewingLiveSession() && client.available();
    }

    boolean enabled() {
        return enabled;
    }

    void toggle() {
        if (enabled) close();
        else enabled = available();
    }

    void close() {
        if (enabled) client.deactivate();
        enabled = false;
        displayed = null;
        cells.clear();
        labels.clear();
    }

    void tick() {
        if (!enabled) return;
        if (!available() || screen.loadStateMode()) {
            close();
            return;
        }
        client.update(screen.viewSession().dimension(), TileMath.blockToChunk((int) Math.floor(screen.centerX())),
            TileMath.blockToChunk((int) Math.floor(screen.centerZ())));
    }

    void drawCells(final GuiDraw draw, final MapFrameContext frame) {
        final TimingSnapshotS2C snapshot = client.snapshot();
        if (snapshot != null) {
            final MapProjection proj = frame.projection();
            if (displayed != snapshot || centerX != frame.centerX() || centerZ != frame.centerZ()
                || scale != frame.scale() || width != frame.viewportWidth()
                || height != frame.viewportHeight()
                || oblique != FullscreenMapScreen.isDrapedProjection(proj)
                || (FullscreenMapScreen.isDrapedProjection(proj)
                    && (obliqueYawDeg != proj.yawOffsetDegrees()
                        || obliquePitchDeg != proj.pitchDeg()
                        || refY != proj.centerY()))) {
                layout(snapshot, frame);
            }
            GuiShapes.fillRects(draw.matrices(), cells);
            for (final Label label : labels) {
                draw.drawTextWithShadow(screen.font(), label.text(), label.x(), label.y(), FullscreenMapScreen.TEXT_COLOR);
            }
        }
    }

    /** Drawn after map markers so waypoints never cover the status banner, and below top target selectors. */
    void drawBanner(final GuiDraw draw, final MapFrameContext frame) {
        final TimingSnapshotS2C snapshot = client.snapshot();
        final String title = Texts.translatable(snapshot == null
            ? "confluxmap.map.timings.wait" : "confluxmap.map.timings.unit").getString();
        final int titleWidth = screen.font().getWidth(title);
        final int x = (frame.viewportWidth() - titleWidth) / 2;
        final int top = frame.displayMode() == FullscreenDisplayMode.TERRAIN
            ? FullscreenMapScreen.MARGIN + 24
            : FullscreenMapScreen.MARGIN;
        draw.fill(x - 4, top, x + titleWidth + 4, top + screen.font().fontHeight + 6, 0xD0181822);
        draw.drawTextWithShadow(screen.font(), title, x, top + 3, FullscreenMapScreen.TEXT_COLOR);
    }

    private void layout(final TimingSnapshotS2C snapshot, final MapFrameContext frame) {
        displayed = snapshot;
        centerX = frame.centerX();
        centerZ = frame.centerZ();
        scale = frame.scale();
        width = frame.viewportWidth();
        height = frame.viewportHeight();
        final MapProjection proj = frame.projection();
        oblique = FullscreenMapScreen.isDrapedProjection(proj);
        obliqueYawDeg = proj.yawOffsetDegrees();
        obliquePitchDeg = proj.pitchDeg();
        refY = proj.centerY();
        cells.clear();
        labels.clear();
        for (final var entry : snapshot.entries()) {
            final float x;
            final float y;
            final float w;
            final float h;
            if (oblique) {
                final float[] r = FullscreenMapScreen.projectWorldRectBoundsAtY(
                    proj,
                    entry.chunkX() * 16.0, entry.chunkZ() * 16.0,
                    (entry.chunkX() + 1) * 16.0, (entry.chunkZ() + 1) * 16.0,
                    refY
                );
                if (r[2] <= 0 || r[3] <= 0 || r[0] >= width || r[1] >= height) continue;
                x = r[0];
                y = r[1];
                w = r[2] - r[0];
                h = r[3] - r[1];
            } else {
                final ChunkScreenRect rect = ChunkScreenRect.forChunk(entry.chunkX(), entry.chunkZ(),
                    centerX, centerZ, width, height, scale);
                if (rect.right() <= 0 || rect.bottom() <= 0 || rect.x() >= width || rect.y() >= height) continue;
                x = (float) rect.x();
                y = (float) rect.y();
                w = (float) rect.size();
                h = w;
            }
            cells.add(new GuiShapes.ColoredRect(x, y, w, h, color(entry.nanosPerTick())));
            if (w < 24 || h < 12) continue;
            final String text = milliseconds(entry.nanosPerTick());
            final int textWidth = screen.font().getWidth(text);
            if (textWidth + 2 <= w) {
                labels.add(new Label(
                    text,
                    x + (w - textWidth) / 2,
                    y + (h - screen.font().fontHeight) / 2
                ));
            }
        }
    }

    static String milliseconds(final int nanos) {
        if (nanos < 10000) return "<0.01";
        final long hundredths = (nanos + 5000L) / 10000;
        return hundredths / 100 + "." + (hundredths % 100 < 10 ? "0" : "") + hundredths % 100;
    }

    private static int color(final int nanos) {
        if (nanos >= 1_000_000) return 0x80ED4444;
        if (nanos >= 500_000) return 0x80F68434;
        if (nanos >= 100_000) return 0x80F0CF47;
        return 0x7048B85E;
    }
}
