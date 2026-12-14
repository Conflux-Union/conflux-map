package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadDisplay;
import cn.net.rms.confluxmap.core.loadstate.RenderDistanceOutline;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadDetailMode;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadOverlayStyle;
import cn.net.rms.confluxmap.core.loadstate.ChunkScreenRect;
import cn.net.rms.confluxmap.core.net.ChunkLoadBand;
import cn.net.rms.confluxmap.core.net.LoadStateDeltaS2C;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.Optional;
import net.minecraft.client.MinecraftClient;
//#if MC>=12000
//$$ import net.minecraft.client.gui.DrawContext;
//#endif
//#if MC>=12109
//$$ import net.minecraft.client.gui.Click;
//$$ import net.minecraft.client.input.KeyInput;
//#endif
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import static cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen.*;

/** The chunk load-state display mode: overlay cells, legend, and detail toggle. */
final class MapLoadStateOverlay {
    private static final int LOAD_STATE_ENTITY_COLOR = 0x7048B85E;
    private static final int LOAD_STATE_BLOCK_COLOR = 0x70D8A83E;
    private static final int LOAD_STATE_BORDER_COLOR = 0x704E78C4;
    private static final int LOAD_STATE_UNLOADED_COLOR = 0x00000000;
    private static final int LOAD_STATE_OUTLINE_COLOR = 0xA0101018;
    private static final int LOAD_STATE_LEGEND_BACKGROUND = 0xD0181822;

    private final FullscreenMapScreen screen;
    MapLoadStateOverlay(final FullscreenMapScreen screen) {
        this.screen = screen;
    }

    private ButtonWidget loadStateDetailButton;
    private RenderDistanceOutline outline;

    boolean hasDetailButton() {
        return loadStateDetailButton != null;
    }

    private ChunkLoadDisplay display() {
        return screen.chunkLoadStates.available() ? screen.config.chunkLoadDisplay : ChunkLoadDisplay.DISTANCE;
    }

    boolean showLevels() {
        return screen.loadStateMode() && display() != ChunkLoadDisplay.DISTANCE;
    }

    private Text displayLabel() {
        final String value = display().name().toLowerCase(java.util.Locale.ROOT);
        return Texts.translatable("confluxmap.map.load_state.display",
            Texts.translatable("confluxmap.map.load_state." + value).getString());
    }

    void addLoadStateDetailControl() {
        loadStateDetailButton = null;
        if (!screen.loadStateMode()) {
            return;
        }
        final int buttonWidth = Math.min(150, Math.max(76, (screen.width - 2 * (MARGIN + 48) - 4) / 2));
        final int x = screen.width / 2 - buttonWidth - 2;
        loadStateDetailButton = screen.addWidget(Widgets.button(
            x,
            MARGIN,
            buttonWidth,
            20,
            loadStateDetailLabel(),
            ignored -> {
                screen.config.chunkLoadDetailMode = screen.config.chunkLoadDetailMode == ChunkLoadDetailMode.BANDS
                    ? ChunkLoadDetailMode.EXACT
                    : ChunkLoadDetailMode.BANDS;
                ConfluxMapClient.get().configIo().save(screen.config);
                loadStateDetailButton.setMessage(loadStateDetailLabel());
            }
        ));
        loadStateDetailButton.active = showLevels();
        final ButtonWidget displayButton = screen.addWidget(Widgets.button(
            x + buttonWidth + 4, MARGIN, buttonWidth, 20, displayLabel(), button -> {
                screen.config.chunkLoadDisplay = display().next();
                ConfluxMapClient.get().configIo().save(screen.config);
                button.setMessage(displayLabel());
                loadStateDetailButton.active = showLevels();
                if (!showLevels()) screen.chunkLoadStates.deactivate();
            }
        ));
        displayButton.active = screen.chunkLoadStates.available();
    }

    private Text loadStateDetailLabel() {
        final String valueKey = screen.config.chunkLoadDetailMode == ChunkLoadDetailMode.EXACT
            ? "confluxmap.map.load_state.detail.exact"
            : "confluxmap.map.load_state.detail.bands";
        return Texts.translatable(
            "confluxmap.map.load_state.detail",
            Texts.translatable(valueKey).getString()
        );
    }

    void drawChunkLoadStateOverlay(final GuiDraw draw) {
        if (showLevels()) drawLevels(draw);
        if (display() != ChunkLoadDisplay.LEVELS) drawDistance(draw);
    }

    private void drawDistance(final GuiDraw draw) {
        final MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) return;
        final BlockPos pos = client.player.getBlockPos();
        //#if MC>=260100
        //$$ final int radius = client.options.getEffectiveRenderDistance();
        //#elseif MC>=12000
        //$$ final int radius = client.options.getClampedViewDistance();
        //#elseif MC>=11800
        //$$ final int radius = client.options.getViewDistance();
        //#else
        final int server = screen.companion.serverViewDistance();
        final int radius = Math.min(MinecraftAccess.viewDistance(client), server > 0 ? server : Integer.MAX_VALUE);
        //#endif
        final ChunkScreenRect center = ChunkScreenRect.forChunk(pos.getX() >> 4, pos.getZ() >> 4,
            screen.centerX, screen.centerZ, screen.width, screen.height, screen.scale);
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
        // Merge consecutive straight segments, including all four sides on 1.17.
        for (int start = -r; start <= r;) {
            final int extent = outline.extent(start);
            int end = start + 1;
            while (end <= r && outline.extent(end) == extent) end++;
            final float length = (end - start) * size;
            GuiShapes.fillRect(draw.matrices(), x + start * size - 1, y - extent * size - 1, length + 2, 2, color);
            GuiShapes.fillRect(draw.matrices(), x + start * size - 1, y + (extent + 1) * size - 1, length + 2, 2, color);
            GuiShapes.fillRect(draw.matrices(), x - extent * size - 1, y + start * size - 1, 2, length + 2, color);
            GuiShapes.fillRect(draw.matrices(), x + (extent + 1) * size - 1, y + start * size - 1, 2, length + 2, color);
            start = end;
        }
    }

    private void drawLevels(final GuiDraw draw) {
        final MatrixStack matrices = draw.matrices();
        final int minChunkX = TileMath.blockToChunk(
            (int) Math.floor(screen.centerX - screen.width / 2.0 * screen.scale)
        );
        final int maxChunkX = TileMath.blockToChunk(
            (int) Math.ceil(screen.centerX + screen.width / 2.0 * screen.scale)
        );
        final int minChunkZ = TileMath.blockToChunk(
            (int) Math.floor(screen.centerZ - screen.height / 2.0 * screen.scale)
        );
        final int maxChunkZ = TileMath.blockToChunk(
            (int) Math.ceil(screen.centerZ + screen.height / 2.0 * screen.scale)
        );
        screen.chunkLoadStates.reportViewport(
            screen.gameBridge.session().dimension(), minChunkX, maxChunkX, minChunkZ, maxChunkZ
        );

        final float chunkSize = (float) ChunkScreenRect.chunkSize(screen.scale);
        final ChunkLoadOverlayStyle style = ChunkLoadOverlayStyle.forChunkWidth(
            chunkSize, screen.config.chunkLoadDetailMode
        );
        for (final LoadStateDeltaS2C.Entry entry : screen.chunkLoadStates.snapshot().entries()) {
            if (entry.chunkX() < minChunkX || entry.chunkX() > maxChunkX
                || entry.chunkZ() < minChunkZ || entry.chunkZ() > maxChunkZ) {
                continue;
            }
            final ChunkScreenRect rect = ChunkScreenRect.forChunk(
                entry.chunkX(), entry.chunkZ(), screen.centerX, screen.centerZ, screen.width, screen.height, screen.scale
            );
            final float screenX = (float) rect.x();
            final float screenY = (float) rect.y();
            GuiShapes.fillRect(
                matrices, screenX, screenY, chunkSize, chunkSize, loadStateColor(entry.band())
            );
            if (style.drawOutline()) {
                drawChunkLoadOutline(matrices, screenX, screenY, chunkSize);
            }
            if (style.drawLevelLabel()) {
                final String level = "L" + entry.level();
                final int textWidth = screen.font().getWidth(level);
                draw.drawTextWithShadow(
                    screen.font(),
                    level,
                    screenX + (chunkSize - textWidth) / 2f,
                    screenY + (chunkSize - screen.font().fontHeight) / 2f,
                    TEXT_COLOR
                );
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

    private static void drawChunkLoadOutline(
        final MatrixStack matrices,
        final float x,
        final float y,
        final float size
    ) {
        GuiShapes.fillRect(matrices, x, y, size, 1f, LOAD_STATE_OUTLINE_COLOR);
        GuiShapes.fillRect(matrices, x, y + size - 1f, size, 1f, LOAD_STATE_OUTLINE_COLOR);
        GuiShapes.fillRect(matrices, x, y, 1f, size, LOAD_STATE_OUTLINE_COLOR);
        GuiShapes.fillRect(matrices, x + size - 1f, y, 1f, size, LOAD_STATE_OUTLINE_COLOR);
    }

    void drawChunkLoadStateLegend(final GuiDraw draw) {
        final int rowHeight = screen.font().fontHeight + 3;
        final int legendWidth = Math.min(180, Math.max(130, screen.width / 3));
        final int legendHeight = rowHeight * 5 + 8;
        final int x = MARGIN;
        final int y = screen.height - MARGIN - legendHeight;
        draw.fill(x, y, x + legendWidth, y + legendHeight, LOAD_STATE_LEGEND_BACKGROUND);
        final String status = Texts.translatable(
            screen.chunkLoadStates.snapshot().complete()
                ? "confluxmap.map.load_state.ready"
                : "confluxmap.map.load_state.loading"
        ).getString();
        draw.drawTextWithShadow(screen.font(), status, x + 5, y + 4, TEXT_COLOR);
        drawLegendRow(draw, x, y + 4 + rowHeight, ChunkLoadBand.ENTITY_TICKING);
        drawLegendRow(draw, x, y + 4 + rowHeight * 2, ChunkLoadBand.BLOCK_TICKING);
        drawLegendRow(draw, x, y + 4 + rowHeight * 3, ChunkLoadBand.BORDER);
        drawLegendRow(draw, x, y + 4 + rowHeight * 4, ChunkLoadBand.UNLOADED);
    }

    private void drawLegendRow(
        final GuiDraw draw,
        final int x,
        final int y,
        final ChunkLoadBand band
    ) {
        draw.fill(x + 5, y + 1, x + 13, y + 9, LOAD_STATE_OUTLINE_COLOR);
        draw.fill(x + 6, y + 2, x + 12, y + 8, loadStateColor(band));
        draw.drawTextWithShadow(
            screen.font(),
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
    String chunkLoadStateCursorText(final int mouseX, final int mouseY) {
        final int blockX = (int) Math.floor(screen.centerX + (mouseX - screen.width / 2.0) * screen.scale);
        final int blockZ = (int) Math.floor(screen.centerZ + (mouseY - screen.height / 2.0) * screen.scale);
        final int chunkX = TileMath.blockToChunk(blockX);
        final int chunkZ = TileMath.blockToChunk(blockZ);
        final Optional<LoadStateDeltaS2C.Entry> state = screen.chunkLoadStates.snapshot().get(chunkX, chunkZ);
        final String stateText;
        if (state.isPresent()) {
            final LoadStateDeltaS2C.Entry entry = state.get();
            stateText = screen.config.chunkLoadDetailMode == ChunkLoadDetailMode.EXACT
                ? loadStateBandName(entry.band()) + " · L" + entry.level()
                : loadStateBandName(entry.band());
        } else {
            stateText = Texts.translatable(
                screen.chunkLoadStates.snapshot().complete()
                    ? "confluxmap.map.load_state.unloaded"
                    : "confluxmap.map.load_state.unknown"
            ).getString();
        }
        return blockX + ", " + blockZ + " · "
            + Texts.translatable("confluxmap.map.load_state.chunk", chunkX, chunkZ).getString()
            + " · " + stateText;
    }
}
