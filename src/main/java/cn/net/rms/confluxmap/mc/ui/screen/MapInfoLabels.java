package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.Ids;
import cn.net.rms.confluxmap.compat.Regs;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.net.MapSyncProgress;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import cn.net.rms.confluxmap.core.predict.PredictionDimensions;
import cn.net.rms.confluxmap.core.predict.WorldPreset;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.update.UpdateCheckService;
import cn.net.rms.confluxmap.core.util.Clamp;
import cn.net.rms.confluxmap.mc.oblique.CpuObliqueBackend;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.BiomeLabels;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.MapLayerText;
import cn.net.rms.confluxmap.mc.world.ClientChunkLookup;
import cn.net.rms.confluxmap.mc.world.FullscreenMapLayerPolicy;
import java.util.Optional;
import java.util.OptionalInt;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import static cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapScreen.*;

/** The informational text readouts around the map edge: dimension, layer, prediction, sync, scale, cursor, update. */
final class MapInfoLabels {
    private static final int SYNCING_TEXT_COLOR = 0xFFFFE066;
    private static final int SYNCED_TEXT_COLOR = 0xFF80E080;
    private static final int SYNC_FAILED_TEXT_COLOR = 0xFFFF7777;
    private static final int UPDATE_TEXT_COLOR = 0xFFFFE066;
    private static final int TICK_LOCK_BACKGROUND = 0xE6261E10;
    private static final int TICK_LOCK_BORDER = 0xFFE5A02B;
    private static final int TICK_LOCK_TEXT = 0xFFFFDF8A;

    private final FullscreenMapScreen screen;
    MapInfoLabels(final FullscreenMapScreen screen) {
        this.screen = screen;
    }

    void drawDimensionLabel(final GuiDraw draw) {
        final SessionGuard.Session session = screen.viewSession();
        final String text = !screen.viewingLiveWorld()
            ? shortWorldId(session.world().worldId()) + " · "
                + dimensionDisplayName(session.dimension())
            : dimensionDisplayName(session.dimension());
        draw.drawTextWithShadow(screen.font(), text, MARGIN, MARGIN, TEXT_COLOR);
    }

    static String shortWorldId(final String worldId) {
        return worldId.length() <= 16 ? worldId : worldId.substring(0, 8) + "…";
    }
    /** Deliverable D: the fullscreen map shows the active layer for the current dimension. */
    void drawLayerLabel(final GuiDraw draw) {
        final MapLayer layer = screen.viewLayer();
        final int currentY = screen.viewingLiveSession()
            ? screen.layerSelector.current().pivotY()
            : layer.param();
        final String text = MapLayerText.label(layer, currentY);
        draw.drawTextWithShadow(screen.font(), text, MARGIN, MARGIN + screen.font().fontHeight + 2, TEXT_COLOR);
    }

    void drawPredictionLabel(final GuiDraw draw) {
        if (!predictionLabelVisible()) {
            return;
        }
        final DimensionId dimension = screen.viewSession().dimension();
        final WorldPreset preset = screen.predictionState.preset(dimension);
        final String text;
        if (PredictionDimensions.supported(dimension) && !screen.predictionState.predictable(dimension)) {
            // Seed known but this dimension can't compose an underlay (debug/custom worldgen, or
            // superflat without surface info): say so instead of silently dropping the label.
            text = Texts.translatable(
                "confluxmap.map.prediction_unavailable", presetDisplayName(preset)
            ).getString();
        } else {
            final String mode = Texts.translatable(
                "confluxmap.config.prediction.mode." + screen.config.predictionViewMode.name().toLowerCase(java.util.Locale.ROOT)
            ).getString();
            final String modeLine = Texts.translatable("confluxmap.config.prediction.view_mode", mode).getString();
            text = preset.terrainApproximate()
                ? modeLine + Texts.translatable("confluxmap.map.prediction_approx_suffix", presetDisplayName(preset)).getString()
                : modeLine;
        }
        draw.drawTextWithShadow(
            screen.font(), text, MARGIN, MARGIN + screen.font().fontHeight * 2 + 4, TEXT_COLOR
        );
    }

    /** A seedless superflat session still predicts, so the label keys off either signal. */
    private boolean predictionLabelVisible() {
        return screen.config.predictionEnabled
            && screen.viewingLiveWorld()
            && (screen.predictionState.seedKnown() || screen.predictionState.predictable(screen.viewSession().dimension()));
    }

    private static String presetDisplayName(final WorldPreset preset) {
        return Texts.translatable(
            "confluxmap.world_preset." + preset.name().toLowerCase(java.util.Locale.ROOT)
        ).getString();
    }

    void drawServerSyncLabel(final GuiDraw draw) {
        if (!screen.viewingLiveWorld()) {
            return;
        }
        final MapSyncProgress.Snapshot status = ConfluxMapClient.get().mapSyncClient().status();
        if (status.state() == MapSyncProgress.State.IDLE) {
            return;
        }
        final String text;
        final int color;
        switch (status.state()) {
            case SYNCING -> {
                text = Texts.translatable(
                    "confluxmap.map.server_sync.syncing",
                    status.completedTiles(), status.totalTiles()
                ).getString();
                color = SYNCING_TEXT_COLOR;
            }
            case COMPLETED -> {
                text = Texts.translatable(
                    "confluxmap.map.server_sync.completed",
                    formatSyncDuration(status.durationNanos()), formatSyncTraffic(status.trafficBytes())
                ).getString();
                color = SYNCED_TEXT_COLOR;
            }
            case FAILED -> {
                text = Texts.translatable("confluxmap.map.server_sync.failed").getString();
                color = SYNC_FAILED_TEXT_COLOR;
            }
            default -> {
                return;
            }
        }
        final int row = predictionLabelVisible() ? 3 : 2;
        draw.drawTextWithShadow(screen.font(), text, MARGIN, MARGIN + row * (screen.font().fontHeight + 2), color);
    }

    private static String formatSyncDuration(final long durationNanos) {
        final long durationMillis = durationNanos / 1_000_000L;
        if (durationMillis < 1_000L) {
            return durationMillis + " ms";
        }
        return String.format(java.util.Locale.ROOT, "%.2f s", durationNanos / 1_000_000_000.0);
    }

    private static String formatSyncTraffic(final long trafficBytes) {
        if (trafficBytes < 1_024L) {
            return trafficBytes + " B";
        }
        if (trafficBytes < 1_048_576L) {
            return String.format(java.util.Locale.ROOT, "%.1f KiB", trafficBytes / 1_024.0);
        }
        return String.format(java.util.Locale.ROOT, "%.2f MiB", trafficBytes / 1_048_576.0);
    }

    void drawScaleLabel(final GuiDraw draw, final MapFrameContext frame) {
        final String text = Texts.translatable(
            "confluxmap.map.scale", FullscreenZoomLabel.format(frame.scale())
        ).getString();
        final int textWidth = screen.font().getWidth(text);
        final int x = frame.embeddedSplitPass()
            ? frame.splitLayout().mapRightAlignedX(textWidth, MARGIN)
            : frame.viewportWidth() - MARGIN - textWidth;
        draw.drawTextWithShadow(screen.font(), text, x, MARGIN, TEXT_COLOR);
    }
    /**
     * Bottom-center footer: the raw cursor position, or - while hovering a marker
     * (deliverable C) - that waypoint's own stored X/Y/Z instead. When not hovering a marker, the cursor's biome name
     * (see {@link #cursorBiomeName}) is appended if it can be resolved.
     */
    void drawCursorCoords(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        // Vanilla reports a minimized window's pointer at Integer.MAX_VALUE on every axis.
        if (!cursorOnScreen(mouseX, mouseY, frame.viewportWidth(), frame.viewportHeight())) {
            return;
        }
        final String text;
        if (screen.hoveredWaypoint != null) {
            text = (int) Math.floor(screen.hoveredWaypoint.x()) + ", "
                + (int) Math.floor(screen.hoveredWaypoint.y()) + ", "
                + (int) Math.floor(screen.hoveredWaypoint.z())
                + (screen.hoveredWaypoint.originWorldLabel().isEmpty()
                    ? ""
                    : " · " + Texts.translatable(
                        "confluxmap.screen.waypoints.cross_world_origin",
                        screen.hoveredWaypoint.originWorldLabel()
                    ).getString());
        } else if (screen.hoveredStructure != null) {
            text = Texts.translatable(screen.hoveredStructure.translationKey()).getString()
                + " · " + screen.hoveredStructure.blockX() + ", " + screen.hoveredStructure.blockZ();
        } else if (screen.loadStateOverlay.showLevels(frame, screen.config, screen.chunkLoadStates)) {
            text = screen.loadStateOverlay.chunkLoadStateCursorText(
                mouseX, mouseY, frame, screen.config, screen.chunkLoadStates
            );
        } else if (frame.projection().isOblique()) {
            final ObliqueProjection.PickHit hit = screen.cursorPickHit(mouseX, mouseY);
            if (hit != null) {
                final String biomeName = cursorBiomeName(hit.blockX(), hit.blockZ(), frame);
                text = hit.blockX() + ", " + hit.blockY() + ", " + hit.blockZ()
                    + (biomeName == null ? "" : " · " + biomeName);
            } else {
                final MapProjection.WorldPoint cursor =
                    frame.projection().screenToWorldAtReferenceY(mouseX, mouseY);
                final int blockX = (int) Math.floor(cursor.x());
                final int blockZ = (int) Math.floor(cursor.z());
                final String biomeName = cursorBiomeName(blockX, blockZ, frame);
                text = blockX + ", " + blockZ + (biomeName == null ? "" : " · " + biomeName);
            }
        } else {
            final var cursor = frame.cursorWorld(mouseX, mouseY);
            final int blockX = (int) Math.floor(cursor.x());
            final int blockZ = (int) Math.floor(cursor.z());
            final String biomeName = cursorBiomeName(blockX, blockZ, frame);
            text = blockX + ", " + blockZ + (biomeName == null ? "" : " · " + biomeName);
        }
        final int textWidth = screen.font().getWidth(text);
        draw.drawTextWithShadow(
            screen.font(),
            text,
            frame.viewportWidth() / 2f - textWidth / 2f,
            frame.viewportHeight() - MARGIN - 10,
            TEXT_COLOR
        );
    }

    static boolean cursorOnScreen(final int mouseX, final int mouseY, final int width, final int height) {
        return mouseX >= 0 && mouseX <= width && mouseY >= 0 && mouseY <= height;
    }

    /**
     * Best-effort biome name at the given column, for the footer readout. Loaded real chunks win;
     * explored/persisted columns (live capture, disk cache or a historical snapshot) come next,
     * and unexplored columns fall back to the same predicted biome sample and LOD as the rendered
     * underlay - the 2D prediction tiles in flat view or the 2.5D oblique prediction cache, which
     * is the only predicted source the oblique renderer populates. Returns null when the server
     * forbids the biome map or no source has a resolvable biome identifier.
     */
    private String cursorBiomeName(final int blockX, final int blockZ, final MapFrameContext frame) {
        if (!screen.companion.biomeMapAllowed()) {
            return null;
        }
        final SessionGuard.Session session = screen.viewSession();
        final MapLayer layer = screen.viewLayer();
        final ClientWorld world = screen.client().world;
        if (screen.viewingLiveSession() && world != null) {
            final int playerY = screen.gameBridge.player().map(p -> p.blockY()).orElse(world.getBottomY());
            final int biomeY = FullscreenMapLayerPolicy.biomeSampleY(
                layer, playerY, screen.layerSelector.current().pivotY()
            );
            final BlockPos pos = new BlockPos(
                blockX, Clamp.clamp(biomeY, world.getBottomY(), world.getTopY() - 1), blockZ
            );
            if (ClientChunkLookup.isLoaded(world, blockX, blockZ)) {
                final Identifier biomeId = Regs.biomeIdAt(world, pos);
                if (biomeId != null) {
                    return BiomeLabels.displayName(biomeId);
                }
            }
        }
        final MapWorld mapWorld = screen.viewMapWorlds().current();
        if (mapWorld != null) {
            final Optional<String> recorded = mapWorld.biomeAt(layer, blockX, blockZ);
            if (recorded.isPresent()) {
                final String name = recordedBiomeDisplayName(recorded.get());
                if (name != null) {
                    return name;
                }
            }
        }
        if (!screen.predictionActive(layer, session, screen.biomeMode())) {
            return null;
        }
        final OptionalInt predicted;
        if (frame.projection().isOblique()) {
            final ObliqueTileService oblique = ConfluxMapClient.get().obliqueTileService();
            if (oblique == null) {
                return null;
            }
            final int obliqueLod = CpuObliqueBackend.selectObliqueLod(
                frame.projection().blocksPerPixel(), screen.config.mapQuality
            );
            predicted = oblique.predictedBiomeAt(layer, obliqueLod, blockX, blockZ);
        } else {
            predicted = screen.predictionTiles.predictedBiomeAt(
                session.dimension(), layer, frame.lod(), blockX, blockZ
            );
        }
        if (predicted.isEmpty()) {
            return null;
        }
        final String name = BiomeLabels.predictedDisplayName(predicted.getAsInt());
        return name.isEmpty() ? null : name;
    }

    /** Parses a recorded biome resource id defensively; malformed imported data must not crash the footer. */
    private static String recordedBiomeDisplayName(final String biomeId) {
        try {
            return BiomeLabels.displayName(Ids.of(biomeId));
        } catch (final RuntimeException invalidId) {
            return null;
        }
    }

    /** Top-centre notice while tick acceleration pins the 2.5D daylight to 14:00; drops a row below another banner. */
    void drawObliqueTickLockNotice(final GuiDraw draw, final MapFrameContext frame, final boolean topCenterOccupied) {
        if (!frame.projection().isOblique()) {
            return;
        }
        final CpuObliqueBackend.FrameStats stats = screen.obliqueFrameStats();
        if (!stats.tickAccelLocked() || !screen.config.obliqueAutoDaylight) {
            return;
        }
        final TextRenderer font = screen.font();
        final String notice = Texts.translatable("confluxmap.map.oblique.tick_accel_locked").getString();
        final int textWidth = font.getWidth(notice);
        final int width = textWidth + 16;
        final int height = 16;
        final int x = (frame.viewportWidth() - width) / 2;
        final int y = (frame.displayMode() == FullscreenDisplayMode.TERRAIN ? MARGIN + 24 : MARGIN)
            + (topCenterOccupied ? 22 : 0);
        final MatrixStack matrices = draw.matrices();
        GuiShapes.fillRect(matrices, x, y, width, height, TICK_LOCK_BACKGROUND);
        GuiShapes.fillRect(matrices, x, y, width, 1, TICK_LOCK_BORDER);
        GuiShapes.fillRect(matrices, x, y + height - 1, width, 1, TICK_LOCK_BORDER);
        GuiShapes.fillRect(matrices, x, y, 1, height, TICK_LOCK_BORDER);
        GuiShapes.fillRect(matrices, x + width - 1, y, 1, height, TICK_LOCK_BORDER);
        draw.drawTextWithShadow(
            font, notice, x + (width - textWidth) / 2, y + (height - font.fontHeight) / 2 + 1, TICK_LOCK_TEXT
        );
    }

    /** Bottom-right corner: a passive notice while a newer release is known (the chat line carries the clickable link). */
    void drawUpdateBadge(final GuiDraw draw, final MapFrameContext frame) {
        final Optional<UpdateCheckService.UpdateInfo> info = screen.updateCheck.available();
        if (info.isEmpty()) {
            return;
        }
        final String text = Texts.translatable("confluxmap.map.update_badge", info.get().latestVersion()).getString();
        final int textWidth = screen.font().getWidth(text);
        draw.drawTextWithShadow(
            screen.font(),
            text,
            frame.viewportWidth() - MARGIN - textWidth,
            frame.viewportHeight() - MARGIN - 10,
            UPDATE_TEXT_COLOR
        );
    }
}
