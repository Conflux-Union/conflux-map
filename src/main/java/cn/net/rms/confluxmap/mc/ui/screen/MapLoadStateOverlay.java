package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.annotation.AnnotationProjection;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadDetailMode;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadDisplay;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadOverlayStyle;
import cn.net.rms.confluxmap.core.loadstate.ChunkScreenRect;
import cn.net.rms.confluxmap.core.loadstate.RenderDistanceOutline;
import cn.net.rms.confluxmap.core.net.ChunkLoadBand;
import cn.net.rms.confluxmap.core.net.LoadStateDeltaS2C;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.mc.net.ChunkLoadStateClient;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.AnnotationRenderer;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.text.Text;
import static cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen.MARGIN;
import static cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen.TEXT_COLOR;

/**
 * The chunk load-state display mode: overlay cells, legend, and detail toggle.
 * Holds only its own button/outline state; every draw and control build receives the frame
 * and the config/service parameters it needs instead of a {@link FullscreenMapScreen}.
 */
final class MapLoadStateOverlay {
    private static final int LOAD_STATE_ENTITY_COLOR = 0x7048B85E;
    private static final int LOAD_STATE_BLOCK_COLOR = 0x70D8A83E;
    private static final int LOAD_STATE_BORDER_COLOR = 0x704E78C4;
    private static final int LOAD_STATE_UNLOADED_COLOR = 0x00000000;
    private static final int LOAD_STATE_OUTLINE_COLOR = 0xA0101018;
    private static final int LOAD_STATE_LEGEND_BACKGROUND = 0xD0181822;

    private ButtonWidget loadStateDetailButton;
    private RenderDistanceOutline outline;

    boolean hasDetailButton() {
        return loadStateDetailButton != null;
    }

    private static ChunkLoadDisplay display(
        final ConfluxConfig config,
        final ChunkLoadStateClient chunkLoadStates
    ) {
        return chunkLoadStates.available() ? config.chunkLoadDisplay : ChunkLoadDisplay.DISTANCE;
    }

    boolean showLevels(
        final MapFrameContext frame,
        final ConfluxConfig config,
        final ChunkLoadStateClient chunkLoadStates
    ) {
        return frame.loadStateMode() && display(config, chunkLoadStates) != ChunkLoadDisplay.DISTANCE;
    }

    private static Text displayLabel(
        final ConfluxConfig config,
        final ChunkLoadStateClient chunkLoadStates
    ) {
        final String value = display(config, chunkLoadStates).name().toLowerCase(java.util.Locale.ROOT);
        return Texts.translatable("confluxmap.map.load_state.display",
            Texts.translatable("confluxmap.map.load_state." + value).getString());
    }

    void addLoadStateDetailControl(final MapScreenHost host) {
        loadStateDetailButton = null;
        final MapFrameContext frame = host.currentFrameContext();
        if (!frame.loadStateMode()) {
            return;
        }
        final int viewportWidth = frame.viewportWidth();
        final int buttonWidth = Math.min(150, Math.max(76, (viewportWidth - 2 * (MARGIN + 48) - 4) / 2));
        final int x = viewportWidth / 2 - buttonWidth - 2;
        final ConfluxConfig config = host.config();
        final ChunkLoadStateClient chunkLoadStates = host.chunkLoadStates();
        loadStateDetailButton = host.addWidget(Widgets.button(
            x,
            MARGIN,
            buttonWidth,
            20,
            loadStateDetailLabel(config),
            ignored -> {
                config.chunkLoadDetailMode = config.chunkLoadDetailMode == ChunkLoadDetailMode.BANDS
                    ? ChunkLoadDetailMode.EXACT
                    : ChunkLoadDetailMode.BANDS;
                ConfluxMapClient.get().configIo().save(config);
                loadStateDetailButton.setMessage(loadStateDetailLabel(config));
            }
        ));
        loadStateDetailButton.active = showLevels(frame, config, chunkLoadStates);
        final ButtonWidget displayButton = host.addWidget(Widgets.button(
            x + buttonWidth + 4, MARGIN, buttonWidth, 20, displayLabel(config, chunkLoadStates), button -> {
                config.chunkLoadDisplay = display(config, chunkLoadStates).next();
                ConfluxMapClient.get().configIo().save(config);
                button.setMessage(displayLabel(config, chunkLoadStates));
                final boolean levels = showLevels(host.currentFrameContext(), config, chunkLoadStates);
                loadStateDetailButton.active = levels;
                if (!levels) chunkLoadStates.deactivate();
            }
        ));
        displayButton.active = chunkLoadStates.available();
    }

    private static Text loadStateDetailLabel(final ConfluxConfig config) {
        final String valueKey = config.chunkLoadDetailMode == ChunkLoadDetailMode.EXACT
            ? "confluxmap.map.load_state.detail.exact"
            : "confluxmap.map.load_state.detail.bands";
        return Texts.translatable(
            "confluxmap.map.load_state.detail",
            Texts.translatable(valueKey).getString()
        );
    }

    void drawChunkLoadStateOverlay(
        final GuiDraw draw,
        final MapFrameContext frame,
        final ConfluxConfig config,
        final ChunkLoadStateClient chunkLoadStates,
        final TextRenderer font,
        final int serverViewDistance,
        final SessionGuard.Session liveSession
    ) {
        if (showLevels(frame, config, chunkLoadStates)) {
            drawLevels(draw, frame, config, chunkLoadStates, font, liveSession);
        }
        if (display(config, chunkLoadStates) != ChunkLoadDisplay.LEVELS) {
            drawDistance(draw, frame, serverViewDistance);
        }
    }

    private void drawDistance(
        final GuiDraw draw,
        final MapFrameContext frame,
        final int serverViewDistance
    ) {
        final MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) return;
        final BlockPos pos = client.player.getBlockPos();
        final int radius = MinecraftAccess.effectiveRenderDistance(client, serverViewDistance);
        final ChunkScreenRect center = ChunkScreenRect.forChunk(pos.getX() >> 4, pos.getZ() >> 4,
            frame.centerX(), frame.centerZ(), frame.viewportWidth(), frame.viewportHeight(), frame.scale());
        final float size = (float) center.size();
        final int color = 0xFF4DE8FF;
        final int r = Math.max(1, Math.min(256, radius));
        if (outline == null || outline.radius() != r) {
            //#if MC>=11800
            //$$ outline = new RenderDistanceOutline(r, true);
            //#else
            outline = new RenderDistanceOutline(r, false);
            //#endif
        }
        final float x = (float) center.x();
        final float y = (float) center.y();
        final List<GuiShapes.ColoredRect> segments = new ArrayList<>();
        final MapProjection proj = frame.projection();
        if (FullscreenMapScreen.isDrapedProjection(proj)) {
            final int pcx = pos.getX() >> 4;
            final int pcz = pos.getZ() >> 4;
            final double refY = proj.centerY();
            final boolean freeOrbit = proj.isFreeOrbit3d();
            for (int start = -r; start <= r;) {
                final int extent = outline.extent(start);
                int end = start + 1;
                while (end <= r && outline.extent(end) == extent) end++;
                final double[][] edges = {
                    {(pcx + start) * 16.0, (pcz - extent) * 16.0,
                        (pcx + end) * 16.0, (pcz - extent) * 16.0},
                    {(pcx + start) * 16.0, (pcz + extent + 1) * 16.0,
                        (pcx + end) * 16.0, (pcz + extent + 1) * 16.0},
                    {(pcx - extent) * 16.0, (pcz + start) * 16.0,
                        (pcx - extent) * 16.0, (pcz + end) * 16.0},
                    {(pcx + extent + 1) * 16.0, (pcz + start) * 16.0,
                        (pcx + extent + 1) * 16.0, (pcz + end) * 16.0}
                };
                for (final double[] edge : edges) {
                    if (freeOrbit) {
                        strokeProjectedBorderSegment(
                            draw.matrices(), frame, proj,
                            edge[0], edge[1], edge[2], edge[3], refY, color
                        );
                    } else {
                        addObliqueBorderSegment(
                            segments, proj, edge[0], edge[1], edge[2], edge[3], refY, color
                        );
                    }
                }
                start = end;
            }
            if (!freeOrbit) {
                GuiShapes.fillRects(draw.matrices(), segments);
            }
            return;
        }
        // Merge consecutive straight segments, including all four sides on 1.17.
        for (int start = -r; start <= r;) {
            final int extent = outline.extent(start);
            int end = start + 1;
            while (end <= r && outline.extent(end) == extent) end++;
            final float length = (end - start) * size;
            segments.add(new GuiShapes.ColoredRect(x + start * size - 1, y - extent * size - 1, length + 2, 2, color));
            segments.add(new GuiShapes.ColoredRect(x + start * size - 1, y + (extent + 1) * size - 1, length + 2, 2, color));
            segments.add(new GuiShapes.ColoredRect(x - extent * size - 1, y + start * size - 1, 2, length + 2, color));
            segments.add(new GuiShapes.ColoredRect(x + (extent + 1) * size - 1, y + start * size - 1, 2, length + 2, color));
            start = end;
        }
        GuiShapes.fillRects(draw.matrices(), segments);
    }

    private static void strokeProjectedBorderSegment(
        final MatrixStack matrices,
        final MapFrameContext frame,
        final MapProjection proj,
        final double x0,
        final double z0,
        final double x1,
        final double z1,
        final double refY,
        final int color
    ) {
        final MapProjection.ScreenPoint a = proj.project(x0, refY, z0);
        final MapProjection.ScreenPoint b = proj.project(x1, refY, z1);
        final double[] clipped = MapNavigationOverlay.clipSegment(
            a.x(), a.y(), b.x(), b.y(),
            0.0, 0.0, frame.viewportWidth(), frame.viewportHeight()
        );
        if (clipped == null) {
            return;
        }
        AnnotationRenderer.stroke(
            matrices,
            new AnnotationProjection.ScreenPoint(clipped[0], clipped[1]),
            new AnnotationProjection.ScreenPoint(clipped[2], clipped[3]),
            2f, color
        );
    }

    private static void addObliqueBorderSegment(
        final List<GuiShapes.ColoredRect> segments,
        final MapProjection proj,
        final double x0,
        final double z0,
        final double x1,
        final double z1,
        final double refY,
        final int color
    ) {
        final MapProjection.ScreenPoint a = proj.project(x0, refY, z0);
        final MapProjection.ScreenPoint b = proj.project(x1, refY, z1);
        final float minX = Math.min(a.x(), b.x()) - 1f;
        final float minY = Math.min(a.y(), b.y()) - 1f;
        final float w = Math.max(2f, Math.abs(b.x() - a.x()) + 2f);
        final float h = Math.max(2f, Math.abs(b.y() - a.y()) + 2f);
        segments.add(new GuiShapes.ColoredRect(minX, minY, w, h, color));
    }

    private void drawLevels(
        final GuiDraw draw,
        final MapFrameContext frame,
        final ConfluxConfig config,
        final ChunkLoadStateClient chunkLoadStates,
        final TextRenderer font,
        final SessionGuard.Session liveSession
    ) {
        final MatrixStack matrices = draw.matrices();
        final MapProjection proj = frame.projection();
        final MapProjection.WorldBlockBounds wb = proj.visibleWorldBlockBounds(-64, 320);
        final int minChunkX = TileMath.blockToChunk(wb.minX());
        final int maxChunkX = TileMath.blockToChunk(wb.maxX());
        final int minChunkZ = TileMath.blockToChunk(wb.minZ());
        final int maxChunkZ = TileMath.blockToChunk(wb.maxZ());
        chunkLoadStates.reportViewport(
            liveSession.dimension(), minChunkX, maxChunkX, minChunkZ, maxChunkZ
        );

        final float chunkSize = (float) ChunkScreenRect.chunkSize(frame.scale());
        final ChunkLoadOverlayStyle style = ChunkLoadOverlayStyle.forChunkWidth(
            chunkSize, config.chunkLoadDetailMode
        );
        final double refY = proj.centerY();
        final List<GuiShapes.ColoredRect> batchedRects = new ArrayList<>();
        record LevelLabel(String text, float x, float y) {
        }
        final List<LevelLabel> labels = style.drawLevelLabel() ? new ArrayList<>() : null;
        final boolean freeOrbit = proj.isFreeOrbit3d();
        for (final LoadStateDeltaS2C.Entry entry : chunkLoadStates.snapshot().entries()) {
            if (entry.chunkX() < minChunkX || entry.chunkX() > maxChunkX
                || entry.chunkZ() < minChunkZ || entry.chunkZ() > maxChunkZ) {
                continue;
            }
            final float screenX;
            final float screenY;
            final float cellW;
            final float cellH;
            if (freeOrbit) {
                final double wx0 = entry.chunkX() * 16.0;
                final double wz0 = entry.chunkZ() * 16.0;
                final double wx1 = wx0 + 16.0;
                final double wz1 = wz0 + 16.0;
                final float[] r = FullscreenMapScreen.projectWorldRectBoundsAtY(
                    proj, wx0, wz0, wx1, wz1, refY
                );
                if (r[2] <= 0f || r[3] <= 0f || r[0] >= frame.viewportWidth() || r[1] >= frame.viewportHeight()) {
                    continue;
                }
                FullscreenMapScreen.drawProjectedWorldQuad(
                    matrices, proj, wx0, wz0, wx1, wz1, refY,
                    loadStateColor(entry.band()),
                    style.drawOutline() ? LOAD_STATE_OUTLINE_COLOR : 0,
                    1f
                );
                screenX = r[0];
                screenY = r[1];
                cellW = r[2] - r[0];
                cellH = r[3] - r[1];
            } else {
                if (FullscreenMapScreen.isDrapedProjection(proj)) {
                    final float[] r = FullscreenMapScreen.projectWorldRectBoundsAtY(
                        proj,
                        entry.chunkX() * 16.0, entry.chunkZ() * 16.0,
                        (entry.chunkX() + 1) * 16.0, (entry.chunkZ() + 1) * 16.0,
                        refY
                    );
                    screenX = r[0];
                    screenY = r[1];
                    cellW = r[2] - r[0];
                    cellH = r[3] - r[1];
                } else {
                    final ChunkScreenRect rect = ChunkScreenRect.forChunk(
                        entry.chunkX(), entry.chunkZ(), frame.centerX(), frame.centerZ(),
                        frame.viewportWidth(), frame.viewportHeight(), frame.scale()
                    );
                    screenX = (float) rect.x();
                    screenY = (float) rect.y();
                    cellW = chunkSize;
                    cellH = chunkSize;
                }
                batchedRects.add(new GuiShapes.ColoredRect(
                    screenX, screenY, cellW, cellH, loadStateColor(entry.band())
                ));
                if (style.drawOutline()) {
                    batchedRects.add(new GuiShapes.ColoredRect(screenX, screenY, cellW, 1f, LOAD_STATE_OUTLINE_COLOR));
                    batchedRects.add(new GuiShapes.ColoredRect(screenX, screenY + cellH - 1f, cellW, 1f, LOAD_STATE_OUTLINE_COLOR));
                    batchedRects.add(new GuiShapes.ColoredRect(screenX, screenY, 1f, cellH, LOAD_STATE_OUTLINE_COLOR));
                    batchedRects.add(new GuiShapes.ColoredRect(screenX + cellW - 1f, screenY, 1f, cellH, LOAD_STATE_OUTLINE_COLOR));
                }
            }
            if (labels != null) {
                final String level = "L" + entry.level();
                final int textWidth = font.getWidth(level);
                labels.add(new LevelLabel(
                    level,
                    screenX + (cellW - textWidth) / 2f,
                    screenY + (cellH - font.fontHeight) / 2f
                ));
            }
        }
        if (!batchedRects.isEmpty()) {
            GuiShapes.fillRects(matrices, batchedRects);
        }
        if (labels != null) {
            for (final LevelLabel lbl : labels) {
                draw.drawTextWithShadow(font, lbl.text(), lbl.x(), lbl.y(), TEXT_COLOR);
            }
        }
    }

    private static int loadStateColor(final ChunkLoadBand band) {
        return switch (band) {
            case ENTITY_TICKING -> LOAD_STATE_ENTITY_COLOR;
            case BLOCK_TICKING -> LOAD_STATE_BLOCK_COLOR;
            case BORDER -> LOAD_STATE_BORDER_COLOR;
            case UNLOADED -> LOAD_STATE_UNLOADED_COLOR;
        };
    }

    void drawChunkLoadStateLegend(
        final GuiDraw draw,
        final MapFrameContext frame,
        final ConfluxConfig config,
        final ChunkLoadStateClient chunkLoadStates,
        final TextRenderer font
    ) {
        final int rowHeight = font.fontHeight + 3;
        final int legendWidth = Math.min(180, Math.max(130, frame.viewportWidth() / 3));
        final int legendHeight = rowHeight * 5 + 8;
        final int x = MARGIN;
        final int y = frame.viewportHeight() - MARGIN - legendHeight;
        draw.fill(x, y, x + legendWidth, y + legendHeight, LOAD_STATE_LEGEND_BACKGROUND);
        final String status = Texts.translatable(
            chunkLoadStates.snapshot().complete()
                ? "confluxmap.map.load_state.ready"
                : "confluxmap.map.load_state.loading"
        ).getString();
        draw.drawTextWithShadow(font, status, x + 5, y + 4, TEXT_COLOR);
        drawLegendRow(draw, font, x, y + 4 + rowHeight, ChunkLoadBand.ENTITY_TICKING);
        drawLegendRow(draw, font, x, y + 4 + rowHeight * 2, ChunkLoadBand.BLOCK_TICKING);
        drawLegendRow(draw, font, x, y + 4 + rowHeight * 3, ChunkLoadBand.BORDER);
        drawLegendRow(draw, font, x, y + 4 + rowHeight * 4, ChunkLoadBand.UNLOADED);
    }

    private void drawLegendRow(
        final GuiDraw draw,
        final TextRenderer font,
        final int x,
        final int y,
        final ChunkLoadBand band
    ) {
        draw.fill(x + 5, y + 1, x + 13, y + 9, LOAD_STATE_OUTLINE_COLOR);
        draw.fill(x + 6, y + 2, x + 12, y + 8, loadStateColor(band));
        draw.drawTextWithShadow(
            font,
            loadStateBandName(band),
            x + 17,
            y,
            TEXT_COLOR
        );
    }

    private static String loadStateBandName(final ChunkLoadBand band) {
        return Texts.translatable(
            "confluxmap.map.load_state.band." + band.name().toLowerCase(java.util.Locale.ROOT)
        ).getString();
    }

    String chunkLoadStateCursorText(
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame,
        final ConfluxConfig config,
        final ChunkLoadStateClient chunkLoadStates
    ) {
        final MapProjection.WorldPoint cursor =
            frame.projection().screenToWorldAtReferenceY(mouseX, mouseY);
        final int blockX = (int) Math.floor(cursor.x());
        final int blockZ = (int) Math.floor(cursor.z());
        final int chunkX = TileMath.blockToChunk(blockX);
        final int chunkZ = TileMath.blockToChunk(blockZ);
        final Optional<LoadStateDeltaS2C.Entry> state = chunkLoadStates.snapshot().get(chunkX, chunkZ);
        final String stateText;
        if (state.isPresent()) {
            final LoadStateDeltaS2C.Entry entry = state.get();
            stateText = config.chunkLoadDetailMode == ChunkLoadDetailMode.EXACT
                ? loadStateBandName(entry.band()) + " · L" + entry.level()
                : loadStateBandName(entry.band());
        } else {
            stateText = Texts.translatable(
                chunkLoadStates.snapshot().complete()
                    ? "confluxmap.map.load_state.unloaded"
                    : "confluxmap.map.load_state.unknown"
            ).getString();
        }
        return blockX + ", " + blockZ + " · "
            + Texts.translatable("confluxmap.map.load_state.chunk", chunkX, chunkZ).getString()
            + " · " + stateText;
    }
}
