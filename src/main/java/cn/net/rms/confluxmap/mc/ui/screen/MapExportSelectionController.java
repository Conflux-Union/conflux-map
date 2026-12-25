package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.annotation.AnnotationStore;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.export.MapExportLoadState;
import cn.net.rms.confluxmap.core.export.MapExportRequest;
import cn.net.rms.confluxmap.core.export.MapExportResolution;
import cn.net.rms.confluxmap.core.export.MapExportSelection;
import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.util.math.MatrixStack;
import static cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen.*;

/**
 * The on-map two-corner export selection flow and the request the export screen consumes.
 * Talks to the map only through {@link MapScreenHost} and converts every cursor/world pair
 * through the frame's {@link MapProjection}.
 */
final class MapExportSelectionController {
    private final MapScreenHost host;

    MapExportSelectionController(final MapScreenHost host) {
        this.host = host;
    }

    private MapExportScreen exportSelectionScreen;
    private boolean exportSelectionReturnsToForm;
    private final MapExportSelection exportSelection = new MapExportSelection();

    boolean selecting() {
        return exportSelectionScreen != null;
    }

    boolean selectionComplete() {
        return exportSelection.bounds().isPresent();
    }

    void rebuildExportSelectionControls() {
        host.clearMapWidgets();
        final MapFrameContext frame = host.currentFrameContext();
        final int viewportWidth = frame.viewportWidth();
        final int viewportHeight = frame.viewportHeight();
        host.addWidget(Widgets.button(
            viewportWidth - MARGIN - 80,
            viewportHeight - 32,
            80,
            20,
            Texts.translatable("confluxmap.screen.map_export.cancel_selection"),
            ignored -> cancelExportSelection()
        ));
        if (exportSelection.bounds().isPresent()) {
            host.addWidget(Widgets.button(
                viewportWidth / 2 - 104,
                viewportHeight - 32,
                100,
                20,
                Texts.translatable("confluxmap.screen.map_export.use_selection"),
                ignored -> finishExportSelection()
            ));
            host.addWidget(Widgets.button(
                viewportWidth / 2 + 4,
                viewportHeight - 32,
                100,
                20,
                Texts.translatable("confluxmap.screen.map_export.reset_selection"),
                ignored -> {
                    exportSelection.reset();
                    rebuildExportSelectionControls();
                }
            ));
        }
    }

    void openMapExport() {
        final MapFrameContext frame = host.currentFrameContext();
        // visibleWorldBlockBounds' max edge is exclusive (ceil), matching the old "- 1" here.
        final MapProjection.WorldBlockBounds visible = frame.projection()
            .visibleWorldBlockBounds(-64.0, 320.0);
        final int minX = visible.minX();
        final int minZ = visible.minZ();
        final int maxX = visible.maxX() - 1;
        final int maxZ = visible.maxZ() - 1;
        final MapExportScreen form = new MapExportScreen(
            host.screen(),
            MapExportBounds.between(minX, minZ, maxX, maxZ),
            MapExportResolution.forLod(host.currentLod())
        );
        beginExportSelection(form, false);
    }

    void beginExportSelection(final MapExportScreen form) {
        beginExportSelection(form, true);
    }

    void beginExportSelection(
        final MapExportScreen form,
        final boolean returnsToForm
    ) {
        exportSelectionScreen = form;
        exportSelectionReturnsToForm = returnsToForm;
        exportSelection.reset();
        host.clearMapPointerPress();
        host.cancelAnnotationPointer();
        final MinecraftClient client = MinecraftClient.getInstance();
        if (MinecraftAccess.screen(client) == host.screen()) {
            rebuildExportSelectionControls();
        } else {
            MinecraftAccess.setScreen(client, host.screen());
        }
    }

    MapExportRequest createExportRequest(
        final MapExportBounds bounds,
        final MapExportResolution resolution
    ) {
        final MapFrameContext frame = host.currentFrameContext();
        final SessionGuard.Session session = frame.viewSession();
        final MapLayer layer = frame.viewLayer();
        final FullscreenDisplayMode mode = frame.loadStateMode() && !host.loadStateLevelsShown()
            ? FullscreenDisplayMode.TERRAIN : frame.displayMode();
        final boolean biome = mode == FullscreenDisplayMode.BIOME;
        final boolean prediction = frame.targetAccess().predictionActive(layer, session, biome);
        final AnnotationStore annotations = frame.targetAccess().annotationStore();
        return new MapExportRequest(
            session,
            layer,
            bounds,
            resolution,
            mode,
            prediction,
            host.predictionTiles().viewMode(),
            0xFFFFFFFF,
            BACKGROUND_COLOR,
            host.config().dynamicLighting,
            host.daylightModel().factor(),
            mode == FullscreenDisplayMode.CHUNK_LOAD_STATE
                ? new MapExportLoadState(host.chunkLoadStates().snapshot().entries())
                : MapExportLoadState.empty()
        ).withAnnotations(
            annotations == null ? List.of() : annotations.list(session.dimension())
        );
    }

    void cancelExportSelection() {
        final MapExportScreen form = exportSelectionScreen;
        exportSelectionScreen = null;
        final boolean returnsToForm = exportSelectionReturnsToForm;
        exportSelectionReturnsToForm = false;
        exportSelection.reset();
        host.clearMapPointerPress();
        if (form != null && returnsToForm) {
            host.openChildScreen(form);
        } else {
            host.rebuildToolbar();
        }
    }

    void selectExportCorner(final double mouseX, final double mouseY) {
        final MapProjection.WorldPoint cursor =
            host.currentFrameContext().cursorWorld(mouseX, mouseY);
        final int blockX = (int) Math.floor(cursor.x());
        final int blockZ = (int) Math.floor(cursor.z());
        final Optional<MapExportBounds> completed = exportSelection.select(blockX, blockZ);
        if (completed.isEmpty()) {
            rebuildExportSelectionControls();
            return;
        }
        rebuildExportSelectionControls();
    }

    void finishExportSelection() {
        final MapExportScreen form = exportSelectionScreen;
        final Optional<MapExportBounds> completed = exportSelection.bounds();
        if (form == null || completed.isEmpty()) {
            return;
        }
        exportSelectionScreen = null;
        exportSelectionReturnsToForm = false;
        exportSelection.reset();
        form.applySelection(completed.get());
        host.openChildScreen(form);
    }

    void drawExportSelection(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        if (exportSelectionScreen == null) {
            return;
        }
        final TextRenderer font = host.font();
        final String instruction = Texts.translatable(
            exportSelection.bounds().isPresent()
                ? "confluxmap.screen.map_export.selection_ready"
                : exportSelection.first().isEmpty()
                    ? "confluxmap.screen.map_export.select_first"
                    : "confluxmap.screen.map_export.select_second"
        ).getString();
        draw.drawTextWithShadow(
            font,
            instruction,
            frame.viewportWidth() / 2f - font.getWidth(instruction) / 2f,
            MARGIN,
            TEXT_COLOR
        );
        final Optional<MapExportSelection.Point> first = exportSelection.first();
        if (first.isEmpty()) {
            return;
        }
        final MapProjection.WorldPoint cursor = frame.cursorWorld(mouseX, mouseY);
        final int cursorX = (int) Math.floor(cursor.x());
        final int cursorZ = (int) Math.floor(cursor.z());
        final MapExportBounds preview = exportSelection.bounds().orElseGet(() -> MapExportBounds.between(
            first.get().x(), first.get().z(), cursorX, cursorZ
        ));
        final int minX = preview.minX();
        final int minZ = preview.minZ();
        final int maxX = preview.maxX();
        final int maxZ = preview.maxZ();
        final MapProjection projection = frame.projection();
        final MatrixStack matrices = draw.matrices();
        if (projection.isFreeOrbit3d()) {
            FullscreenMapScreen.drawProjectedWorldQuad(
                matrices, projection,
                minX, minZ, (long) maxX + 1L, (long) maxZ + 1L, projection.centerY(),
                0x303399FF, 0xFF66CCFF, 1.5f
            );
            return;
        }
        final float[] rect = FullscreenMapScreen.projectWorldRectBoundsAtY(
            projection, minX, minZ, (long) maxX + 1L, (long) maxZ + 1L, projection.centerY()
        );
        final float left = rect[0];
        final float top = rect[1];
        final float right = rect[2];
        final float bottom = rect[3];
        GuiShapes.fillRect(matrices, left, top, right - left, bottom - top, 0x303399FF);
        GuiShapes.fillRect(matrices, left, top, right - left, 1f, 0xFF66CCFF);
        GuiShapes.fillRect(matrices, left, bottom - 1f, right - left, 1f, 0xFF66CCFF);
        GuiShapes.fillRect(matrices, left, top, 1f, bottom - top, 0xFF66CCFF);
        GuiShapes.fillRect(matrices, right - 1f, top, 1f, bottom - top, 0xFF66CCFF);
    }
}
