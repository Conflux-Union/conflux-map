package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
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
    private static final ChunkLoadOverlayStyle.Palette LEGEND = ChunkLoadOverlayStyle.Palette.forTransparency(0);
    private static final int LEGEND_FRAME = 0xF008090E;
    private static final int LEGEND_SWATCH_RIM = 0xB0B5BDCA;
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
        final float stroke = ChunkLoadOverlayStyle.rangeWidth(size);
        final float inset = stroke / 2f;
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
        if (proj.isOblique()) {
            final int pcx = pos.getX() >> 4;
            final int pcz = pos.getZ() >> 4;
            final double refY = proj.centerY();
            for (int start = -r; start <= r;) {
                final int extent = outline.extent(start);
                int end = start + 1;
                while (end <= r && outline.extent(end) == extent) end++;
                addObliqueBorderSegment(segments, proj,
                    (pcx + start) * 16.0, (pcz - extent) * 16.0,
                    (pcx + end) * 16.0, (pcz - extent) * 16.0, refY, stroke, color);
                addObliqueBorderSegment(segments, proj,
                    (pcx + start) * 16.0, (pcz + extent + 1) * 16.0,
                    (pcx + end) * 16.0, (pcz + extent + 1) * 16.0, refY, stroke, color);
                addObliqueBorderSegment(segments, proj,
                    (pcx - extent) * 16.0, (pcz + start) * 16.0,
                    (pcx - extent) * 16.0, (pcz + end) * 16.0, refY, stroke, color);
                addObliqueBorderSegment(segments, proj,
                    (pcx + extent + 1) * 16.0, (pcz + start) * 16.0,
                    (pcx + extent + 1) * 16.0, (pcz + end) * 16.0, refY, stroke, color);
                start = end;
            }
            GuiShapes.fillRects(draw.matrices(), segments);
            return;
        }
        // Merge consecutive straight segments, including all four sides on 1.17.
        for (int start = -r; start <= r;) {
            final int extent = outline.extent(start);
            int end = start + 1;
            while (end <= r && outline.extent(end) == extent) end++;
            final float length = (end - start) * size;
            segments.add(new GuiShapes.ColoredRect(x + start * size - inset, y - extent * size - inset, length + stroke, stroke, color));
            segments.add(new GuiShapes.ColoredRect(x + start * size - inset, y + (extent + 1) * size - inset, length + stroke, stroke, color));
            segments.add(new GuiShapes.ColoredRect(x - extent * size - inset, y + start * size - inset, stroke, length + stroke, color));
            segments.add(new GuiShapes.ColoredRect(x + (extent + 1) * size - inset, y + start * size - inset, stroke, length + stroke, color));
            start = end;
        }
        GuiShapes.fillRects(draw.matrices(), segments);
    }

    private static void addObliqueBorderSegment(
        final List<GuiShapes.ColoredRect> segments,
        final MapProjection proj,
        final double x0,
        final double z0,
        final double x1,
        final double z1,
        final double refY,
        final float stroke,
        final int color
    ) {
        final MapProjection.ScreenPoint a = proj.project(x0, refY, z0);
        final MapProjection.ScreenPoint b = proj.project(x1, refY, z1);
        final float minX = Math.min(a.x(), b.x()) - stroke / 2f;
        final float minY = Math.min(a.y(), b.y()) - stroke / 2f;
        final float w = Math.abs(b.x() - a.x()) + stroke;
        final float h = Math.abs(b.y() - a.y()) + stroke;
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
        final float edge = ChunkLoadOverlayStyle.rangeWidth(chunkSize) / 2f;
        final ChunkLoadOverlayStyle.Palette palette =
            ChunkLoadOverlayStyle.Palette.forTransparency(config.chunkLoadTransparency);
        final int outlineColor = ChunkLoadOverlayStyle.gridColor(palette.outline(), chunkSize);
        final List<GuiShapes.ColoredRect> batchedRects = new ArrayList<>();
        record LevelLabel(String text, float x, float y) {
        }
        final List<LevelLabel> labels = style.drawLevelLabel() ? new ArrayList<>() : null;
        for (final LoadStateDeltaS2C.Entry entry : chunkLoadStates.snapshot().entries()) {
            if (entry.chunkX() < minChunkX || entry.chunkX() > maxChunkX
                || entry.chunkZ() < minChunkZ || entry.chunkZ() > maxChunkZ) {
                continue;
            }
            final float screenX;
            final float screenY;
            final float cellW;
            final float cellH;
            if (proj.isOblique()) {
                final float[] r = proj.projectWorldRectAtY(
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
                screenX, screenY, cellW, cellH, palette.fill(entry.band())
            ));
            if (style.drawOutline()) {
                batchedRects.add(new GuiShapes.ColoredRect(screenX, screenY, cellW, edge, outlineColor));
                batchedRects.add(new GuiShapes.ColoredRect(screenX, screenY + cellH - edge, cellW, edge, outlineColor));
                batchedRects.add(new GuiShapes.ColoredRect(screenX, screenY + edge, edge, cellH - 2 * edge, outlineColor));
                batchedRects.add(new GuiShapes.ColoredRect(screenX + cellW - edge, screenY + edge, edge, cellH - 2 * edge, outlineColor));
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
        final int right = x + legendWidth;
        final int bottom = y + legendHeight;
        draw.fill(x, y, right, bottom, LOAD_STATE_LEGEND_BACKGROUND);
        draw.fill(x, y, right, y + 1, LEGEND_FRAME);
        draw.fill(x, bottom - 1, right, bottom, LEGEND_FRAME);
        draw.fill(x, y + 1, x + 1, bottom - 1, LEGEND_FRAME);
        draw.fill(right - 1, y + 1, right, bottom - 1, LEGEND_FRAME);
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
        draw.fill(x + 4, y, x + 14, y + 10, LEGEND_SWATCH_RIM);
        draw.fill(x + 5, y + 1, x + 13, y + 9, LEGEND.outline());
        draw.fill(x + 6, y + 2, x + 12, y + 8, LEGEND.fill(band));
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
