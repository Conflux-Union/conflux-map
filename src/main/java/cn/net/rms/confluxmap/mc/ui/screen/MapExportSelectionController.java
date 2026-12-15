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
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import java.util.List;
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

/** The on-map two-corner export selection flow and the request the export screen consumes. */
final class MapExportSelectionController {
    private final FullscreenMapScreen screen;
    MapExportSelectionController(final FullscreenMapScreen screen) {
        this.screen = screen;
    }

    private MapExportScreen exportSelectionScreen;
    private boolean exportSelectionReturnsToForm;
    private final MapExportSelection exportSelection = new MapExportSelection();

    boolean selecting() {
        return exportSelectionScreen != null;
    }

    boolean selectingRelief() {
        return selecting() && exportSelectionScreen.angled();
    }

    boolean selectionComplete() {
        return exportSelection.bounds().isPresent();
    }

    void rebuildExportSelectionControls() {
        screen.clearMapWidgets();
        screen.addWidget(Widgets.button(
            screen.width - MARGIN - 80,
            screen.height - 32,
            80,
            20,
            Texts.translatable("confluxmap.screen.map_export.cancel_selection"),
            ignored -> cancelExportSelection()
        ));
        if (exportSelection.bounds().isPresent()) {
            screen.addWidget(Widgets.button(
                screen.width / 2 - 104,
                screen.height - 32,
                100,
                20,
                Texts.translatable("confluxmap.screen.map_export.use_selection"),
                ignored -> finishExportSelection()
            ));
            screen.addWidget(Widgets.button(
                screen.width / 2 + 4,
                screen.height - 32,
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
        final int minX = (int) Math.floor(screen.centerX - screen.width / 2.0 * screen.scale);
        final int minZ = (int) Math.floor(screen.centerZ - screen.height / 2.0 * screen.scale);
        final int maxX = (int) Math.ceil(screen.centerX + screen.width / 2.0 * screen.scale) - 1;
        final int maxZ = (int) Math.ceil(screen.centerZ + screen.height / 2.0 * screen.scale) - 1;
        final MapExportScreen form = new MapExportScreen(
            this.screen,
            MapExportBounds.between(minX, minZ, maxX, maxZ),
            MapExportResolution.forLod(screen.currentLod())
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
        if (!form.angled()) screen.rotation.setEnabled(false);
        exportSelectionScreen = form;
        exportSelectionReturnsToForm = returnsToForm;
        exportSelection.reset();
        this.screen.mapPointerPress = false;
        this.screen.annotations.cancelPointer();
        // Replacing the map with itself would call removed() and release the active view.
        if (returnsToForm) {
            MinecraftAccess.setScreen(MinecraftClient.getInstance(), screen);
        } else {
            rebuildExportSelectionControls();
        }
    }

    MapExportRequest createExportRequest(
        final MapExportBounds bounds,
        final MapExportResolution resolution
    ) {
        final SessionGuard.Session session = screen.viewSession();
        final MapLayer layer = screen.viewLayer();
        final FullscreenDisplayMode mode = screen.loadStateMode() && !screen.loadStateOverlay.showLevels()
            ? FullscreenDisplayMode.TERRAIN : screen.displayMode();
        final boolean biome = mode == FullscreenDisplayMode.BIOME;
        final boolean prediction = screen.predictionActive(layer, session, biome);
        final AnnotationStore annotations = screen.viewAnnotationStore();
        return new MapExportRequest(
            session,
            layer,
            bounds,
            resolution,
            mode,
            prediction,
            screen.predictionTiles.viewMode(),
            0xFFFFFFFF,
            BACKGROUND_COLOR,
            screen.config.dynamicLighting,
            screen.daylightModel.factor(),
            mode == FullscreenDisplayMode.CHUNK_LOAD_STATE
                ? new MapExportLoadState(screen.chunkLoadStates.snapshot().entries())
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
        screen.mapPointerPress = false;
        if (form != null && returnsToForm) {
            screen.openChildScreen(form);
        } else {
            screen.rebuildWaypointControls();
        }
    }

    void selectExportCorner(final double mouseX, final double mouseY) {
        var point = screen.selectionPoint(mouseX, mouseY);
        if (point == null) return;
        exportSelection.select(point.x(), point.z());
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
        screen.openChildScreen(form);
    }
    MapExportBounds preview(double mouseX, double mouseY) {
        if (exportSelection.bounds().isPresent()) return exportSelection.bounds().get();
        var first = exportSelection.first().orElse(null);
        if (first == null) return null;
        var cursor = screen.selectionPoint(mouseX, mouseY);
        return cursor == null ? null : MapExportBounds.between(first.x(), first.z(), cursor.x(), cursor.z());
    }

    void drawExportSelection(final GuiDraw draw, final int mouseX, final int mouseY) {
        if (exportSelectionScreen == null) {
            return;
        }
        final String instruction = Texts.translatable(
            exportSelection.bounds().isPresent()
                ? "confluxmap.screen.map_export.selection_ready"
                : exportSelection.first().isEmpty()
                    ? "confluxmap.screen.map_export.select_first"
                    : "confluxmap.screen.map_export.select_second"
        ).getString();
        draw.drawTextWithShadow(
            screen.font(),
            instruction,
            screen.width / 2f - screen.font().getWidth(instruction) / 2f,
            MARGIN,
            TEXT_COLOR
        );
        if (selectingRelief()) return; // Projected by the terrain renderer alongside its hit grid.
        final MapExportBounds preview = preview(mouseX, mouseY);
        if (preview == null) return;
        final int minX = preview.minX();
        final int minZ = preview.minZ();
        final int maxX = preview.maxX();
        final int maxZ = preview.maxZ();
        final float left = (float) (screen.width / 2.0 + (minX - screen.centerX) / screen.scale);
        final float top = (float) (screen.height / 2.0 + (minZ - screen.centerZ) / screen.scale);
        final float right = (float) (screen.width / 2.0 + ((long) maxX + 1L - screen.centerX) / screen.scale);
        final float bottom = (float) (screen.height / 2.0 + ((long) maxZ + 1L - screen.centerZ) / screen.scale);
        final MatrixStack matrices = draw.matrices();
        GuiShapes.fillRect(matrices, left, top, right - left, bottom - top, screen.config.regionFill());
        GuiShapes.fillRect(matrices, left, top, right - left, 1f, screen.config.regionBorder());
        GuiShapes.fillRect(matrices, left, bottom - 1f, right - left, 1f, screen.config.regionBorder());
        GuiShapes.fillRect(matrices, left, top, 1f, bottom - top, screen.config.regionBorder());
        GuiShapes.fillRect(matrices, right - 1f, top, 1f, bottom - top, screen.config.regionBorder());
    }
}
