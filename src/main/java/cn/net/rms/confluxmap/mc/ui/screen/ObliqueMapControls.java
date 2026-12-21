package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import cn.net.rms.confluxmap.mc.oblique.ObliqueBackends;
import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderBackend;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.world.MapAppearanceController;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.Text;

/**
 * Formal ConfluxMap-native bottom-left 2.5D control dock, upward options popover, and top-center
 * tick-acceleration notice banner (replaces the throwaway feasibility demo bar).
 *
 * <p>Visual language mirrors {@link MapIconButtonVisualState}: matte charcoal plates
 * ({@code 0xE0181818}), crisp 1px borders ({@code 0xFF8A8A8A} / {@code 0xFFFFFFFF}),
 * monochrome inverted active segments ({@code 0xFFFFFFFF} / {@code 0xFF101010}), and clean
 * vector glyphs so 2D mode stays minimal (only a compact {@code 2D | 2.5D} pill) while 2.5D
 * exposes rotation, 12-hour daylight atmosphere, shadows, detail tier, cubiomes continuation,
 * and terrain diff without cluttering the map canvas.
 *
 * <p>All settings flow through {@link MapAppearanceController} (which owns config persistence,
 * the oblique plane and shell recapture) and camera/viewport changes flow through the narrow
 * {@link ObliqueControlsHost}; this controller never reaches into the composition root, the
 * screen's mutable fields or the chunks-capture service.
 */
final class ObliqueMapControls {
    /** Narrow host seam for the 2.5D state owned by the map screen's camera. */
    interface ObliqueControlsHost {
        boolean isObliqueMode();

        void setObliqueMode(boolean enabled);

        CardinalYaw obliqueYaw();

        void rotateObliqueYaw(boolean clockwise);

        void setObliqueYaw(CardinalYaw yaw);

        int viewportHeight();

        int margin();

        boolean isFull3dMode();

        void setFull3dMode(boolean enabled);

        double orbitYawDeg();

        void rotateOrbitYaw(boolean clockwise);

        void resetOrbitYawNorth();

        double orbitPitchDeg();
    }

    private static final int BAR_HEIGHT = 20;
    private static final int CAPSULE_GAP = 4;
    private static final int BG_NORMAL = 0xE0181818;
    private static final int BG_HOVER = 0xEA282A30;
    private static final int BG_SELECTED = 0xFFFFFFFF;
    private static final int BG_POPOVER = 0xEC16181E;
    private static final int BORDER_NORMAL = 0xFF8A8A8A;
    private static final int BORDER_ACTIVE = 0xFFFFFFFF;
    private static final int BORDER_SUBTLE = 0xFF444854;
    private static final int TEXT_NORMAL = 0xFFE8E8E8;
    private static final int TEXT_SELECTED = 0xFF101010;
    private static final int TEXT_MUTED = 0xFF9EA4B2;
    private static final int ACCENT_DAY = 0xFFFFD066;
    private static final int ACCENT_NIGHT = 0xFF8AB4F8;
    private static final int ACCENT_NORTH = 0xFFE05252;
    private static final int ACCENT_WARN_BG = 0xE6261E10;
    private static final int ACCENT_WARN_BORDER = 0xFFE5A02B;
    private static final int ACCENT_WARN_TEXT = 0xFFFFDF8A;

    private record Rect(int x, int y, int w, int h) {
        boolean contains(final double mx, final double my) {
            return mx >= x && mx < x + w && my >= y && my < y + h;
        }

        boolean intersects(final float left, final float top, final float right, final float bottom) {
            return right > x && left < x + w && bottom > y && top < y + h;
        }
    }

    private enum Action {
        MODE_2D,
        MODE_25D,
        ROTATE_CCW,
        RESET_NORTH,
        ROTATE_CW,
        HOUR_PREV,
        TOGGLE_AUTO_DAYLIGHT,
        HOUR_NEXT,
        TOGGLE_SHADOWS,
        TOGGLE_POPOVER,
        TIER_COMPACT,
        TIER_STANDARD,
        TIER_DEEP,
        TOGGLE_PREDICTION,
        TOGGLE_TERRAIN_DIFF,
        TOGGLE_FULL3D
    }

    private record HitZone(Rect rect, Action action, String tooltipKey) {
    }

    private final ConfluxConfig config;
    private final MapAppearanceController appearance;
    private final ObliqueTileService obliqueTiles;
    private final ObliqueRenderBackend backend;
    private final ObliqueControlsHost host;
    private final List<HitZone> hitZones = new ArrayList<>();
    private Rect dockBounds;
    private Rect popoverBounds;
    private Rect bannerBounds;
    private boolean popoverOpen;

    ObliqueMapControls(
        final ConfluxConfig config,
        final MapAppearanceController appearance,
        final ObliqueTileService obliqueTiles,
        final ObliqueRenderBackend backend,
        final ObliqueControlsHost host
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.appearance = Objects.requireNonNull(appearance, "appearance");
        this.obliqueTiles = obliqueTiles;
        this.backend = Objects.requireNonNull(backend, "backend");
        this.host = Objects.requireNonNull(host, "host");
    }

    boolean isPopoverOpen() {
        return popoverOpen;
    }

    void closePopover() {
        popoverOpen = false;
    }

    int dockTopY() {
        return host.viewportHeight() - host.margin() - BAR_HEIGHT;
    }

    int dockReservedHeight() {
        return BAR_HEIGHT + host.margin() + 4;
    }

    boolean contains(final double mouseX, final double mouseY) {
        if (dockBounds != null && dockBounds.contains(mouseX, mouseY)) {
            return true;
        }
        return popoverOpen && popoverBounds != null && popoverBounds.contains(mouseX, mouseY);
    }

    boolean intersects(final float left, final float top, final float right, final float bottom) {
        if (dockBounds != null && dockBounds.intersects(left, top, right, bottom)) {
            return true;
        }
        if (popoverOpen && popoverBounds != null && popoverBounds.intersects(left, top, right, bottom)) {
            return true;
        }
        return bannerBounds != null && bannerBounds.intersects(left, top, right, bottom);
    }

    Text hoverTooltip(final double mouseX, final double mouseY) {
        for (int i = hitZones.size() - 1; i >= 0; i--) {
            final HitZone zone = hitZones.get(i);
            if (zone.rect.contains(mouseX, mouseY) && zone.tooltipKey != null) {
                return Texts.translatable(zone.tooltipKey);
            }
        }
        return null;
    }

    boolean handleClick(final double mouseX, final double mouseY) {
        for (int i = hitZones.size() - 1; i >= 0; i--) {
            final HitZone zone = hitZones.get(i);
            if (zone.rect.contains(mouseX, mouseY)) {
                dispatch(zone.action);
                return true;
            }
        }
        if (popoverOpen) {
            if (popoverBounds != null && popoverBounds.contains(mouseX, mouseY)) {
                return true;
            }
            popoverOpen = false;
            return true;
        }
        return false;
    }

    void draw(
        final GuiDraw draw,
        final TextRenderer font,
        final int viewportWidth,
        final FullscreenDisplayMode displayMode,
        final boolean topCenterOccupied,
        final int mouseX,
        final int mouseY
    ) {
        hitZones.clear();
        bannerBounds = null;
        popoverBounds = null;
        final ObliqueRenderBackend.FrameStats stats = backend.lastStats();

        final boolean oblique = host.isObliqueMode();
        if (!oblique) {
            popoverOpen = false;
        }
        final MatrixStack matrices = draw.matrices();
        final int startX = host.margin();
        final int y = dockTopY();
        int x = startX;

        // 1. Segmented [ 2D | 2.5D ] mode capsule (always visible, super compact in 2D mode)
        final int w2d = 26;
        final int w25d = 34;
        final int modeW = w2d + w25d;
        drawPanel(matrices, x, y, modeW, BAR_HEIGHT, BG_NORMAL, BORDER_NORMAL);

        final Rect r2d = new Rect(x + 1, y + 1, w2d - 1, BAR_HEIGHT - 2);
        final Rect r25d = new Rect(x + w2d, y + 1, w25d - 1, BAR_HEIGHT - 2);
        drawSegment(draw, font, r2d, "2D", !oblique, r2d.contains(mouseX, mouseY));
        drawSegment(draw, font, r25d, "2.5D", oblique, r25d.contains(mouseX, mouseY));
        hitZones.add(new HitZone(r2d, Action.MODE_2D, "confluxmap.map.oblique.mode_2d.tooltip"));
        hitZones.add(new HitZone(r25d, Action.MODE_25D, "confluxmap.map.oblique.mode_25d.tooltip"));
        x += modeW;

        if (!oblique) {
            dockBounds = new Rect(startX, y, x - startX, BAR_HEIGHT);
            return;
        }

        // 1b. Compact Lite 2.5D / Full 3D mode toggle
        x += CAPSULE_GAP;
        final boolean full3d = host.isFull3dMode();
        final String full3dText = Texts.translatable(
            full3d ? "confluxmap.oblique.mode.full3d" : "confluxmap.oblique.mode.lite"
        ).getString();
        final int full3dW = Math.max(42, font.getWidth(full3dText) + 14);
        final Rect rFull3d = new Rect(x, y, full3dW, BAR_HEIGHT);
        final boolean full3dHover = rFull3d.contains(mouseX, mouseY);
        drawPanel(
            matrices, rFull3d.x, rFull3d.y, rFull3d.w, rFull3d.h,
            full3d ? BG_SELECTED : (full3dHover ? BG_HOVER : BG_NORMAL),
            (full3d || full3dHover) ? BORDER_ACTIVE : BORDER_NORMAL
        );
        drawCenteredText(draw, font, rFull3d, full3dText, full3d ? TEXT_SELECTED : TEXT_NORMAL);
        hitZones.add(new HitZone(
            rFull3d, Action.TOGGLE_FULL3D,
            full3d ? "confluxmap.oblique.mode.lite" : "confluxmap.oblique.mode.full3d"
        ));
        x += full3dW;

        // 1c. Current free-orbit pitch while Full 3D is active
        if (full3d) {
            x += CAPSULE_GAP;
            final String pitchText = Texts.translatable(
                "confluxmap.oblique.pitch_label",
                String.format(java.util.Locale.ROOT, "%.0f", host.orbitPitchDeg())
            ).getString();
            final int pitchW = Math.max(38, font.getWidth(pitchText) + 12);
            final Rect rPitch = new Rect(x, y, pitchW, BAR_HEIGHT);
            drawPanel(matrices, rPitch.x, rPitch.y, rPitch.w, rPitch.h, BG_NORMAL, BORDER_SUBTLE);
            drawCenteredText(draw, font, rPitch, pitchText, TEXT_MUTED);
            hitZones.add(new HitZone(rPitch, null, "confluxmap.oblique.orbit_hint"));
            x += pitchW;
        }

        // 2. Cardinal Compass & Rotation Capsule [ < | N | > ]
        x += CAPSULE_GAP;
        final int btnSq = 18;
        final double compassYawDeg;
        final String compassLabel;
        if (full3d) {
            compassYawDeg = FreeOrbitCamera.normalizeYawDeg(host.orbitYawDeg());
            compassLabel = nearestCardinalLabel(compassYawDeg)
                + " " + (Math.round(compassYawDeg) % 360) + "°";
        } else {
            compassYawDeg = host.obliqueYaw().screenRotationDegrees();
            compassLabel = host.obliqueYaw().shortLabel();
        }
        final int compassMidW = Math.max(28, 16 + font.getWidth(compassLabel) + 2);
        final int compassW = btnSq + compassMidW + btnSq;
        drawPanel(matrices, x, y, compassW, BAR_HEIGHT, BG_NORMAL, BORDER_NORMAL);

        final Rect rCcw = new Rect(x + 1, y + 1, btnSq - 1, BAR_HEIGHT - 2);
        final Rect rMid = new Rect(x + btnSq, y + 1, compassMidW, BAR_HEIGHT - 2);
        final Rect rCw = new Rect(x + btnSq + compassMidW, y + 1, btnSq - 1, BAR_HEIGHT - 2);
        drawMiniButton(draw, font, rCcw, "⟲", false, rCcw.contains(mouseX, mouseY), TEXT_NORMAL);
        drawCompassCenter(
            draw, font, rMid, compassYawDeg, compassLabel, rMid.contains(mouseX, mouseY)
        );
        drawMiniButton(draw, font, rCw, "⟳", false, rCw.contains(mouseX, mouseY), TEXT_NORMAL);
        hitZones.add(new HitZone(rCcw, Action.ROTATE_CCW, "confluxmap.map.oblique.rotate_ccw.tooltip"));
        hitZones.add(new HitZone(rMid, Action.RESET_NORTH, "confluxmap.map.oblique.compass.tooltip"));
        hitZones.add(new HitZone(rCw, Action.ROTATE_CW, "confluxmap.map.oblique.rotate_cw.tooltip"));
        x += compassW;

        // 3. Daylight Atmosphere Capsule [ ◀ | ☀ Auto 14:00 | ▶ ]
        x += CAPSULE_GAP;
        final DaylightAtmosphere.HourPreset preset = stats != null
            ? stats.activePreset()
            : DaylightAtmosphere.presetForHour(config.obliqueManualHour);
        final String hourText = String.format(java.util.Locale.ROOT, "%02d:00", preset.hour24());
        final String modePrefix = config.obliqueAutoDaylight
            ? Texts.translatable("confluxmap.map.oblique.daylight.auto_short").getString() + " "
            : "";
        final String dayLabel = modePrefix + hourText;
        final int dayMidW = Math.max(46, font.getWidth(dayLabel) + 18);
        final int arrowW = 14;
        final int dayCapsuleW = arrowW + dayMidW + arrowW;
        drawPanel(matrices, x, y, dayCapsuleW, BAR_HEIGHT, BG_NORMAL, BORDER_NORMAL);

        final Rect rPrevH = new Rect(x + 1, y + 1, arrowW - 1, BAR_HEIGHT - 2);
        final Rect rDayMid = new Rect(x + arrowW, y + 1, dayMidW, BAR_HEIGHT - 2);
        final Rect rNextH = new Rect(x + arrowW + dayMidW, y + 1, arrowW - 1, BAR_HEIGHT - 2);
        drawMiniButton(draw, font, rPrevH, "◀", false, rPrevH.contains(mouseX, mouseY), TEXT_MUTED);
        drawDaylightCenter(draw, font, rDayMid, dayLabel, preset.night(), rDayMid.contains(mouseX, mouseY));
        drawMiniButton(draw, font, rNextH, "▶", false, rNextH.contains(mouseX, mouseY), TEXT_MUTED);
        hitZones.add(new HitZone(rPrevH, Action.HOUR_PREV, "confluxmap.map.oblique.hour_prev.tooltip"));
        hitZones.add(new HitZone(rDayMid, Action.TOGGLE_AUTO_DAYLIGHT, "confluxmap.map.oblique.daylight_toggle.tooltip"));
        hitZones.add(new HitZone(rNextH, Action.HOUR_NEXT, "confluxmap.map.oblique.hour_next.tooltip"));
        x += dayCapsuleW;

        // 4. Shadow Toggle Pill
        x += CAPSULE_GAP;
        final String shadowText = Texts.translatable("confluxmap.map.oblique.shadows_short").getString();
        final int shadowW = Math.max(36, font.getWidth(shadowText) + 12);
        final Rect rShadow = new Rect(x, y, shadowW, BAR_HEIGHT);
        final boolean shadowsOn = obliqueTiles != null
            ? obliqueTiles.isShadowsEnabled()
            : config.obliqueShowShadows;
        final boolean shadowHover = rShadow.contains(mouseX, mouseY);
        drawPanel(
            matrices, rShadow.x, rShadow.y, rShadow.w, rShadow.h,
            shadowsOn ? BG_SELECTED : (shadowHover ? BG_HOVER : BG_NORMAL),
            (shadowsOn || shadowHover) ? BORDER_ACTIVE : BORDER_NORMAL
        );
        drawCenteredText(draw, font, rShadow, shadowText, shadowsOn ? TEXT_SELECTED : TEXT_NORMAL);
        hitZones.add(new HitZone(rShadow, Action.TOGGLE_SHADOWS, "confluxmap.map.oblique.shadows.tooltip"));
        x += shadowW;

        // 4b. Subtle CPU fallback badge when the GPU backend failed or is unavailable
        if (backend instanceof ObliqueBackends router && router.isGpuDisabled()) {
            x += CAPSULE_GAP;
            final String fallbackText = "CPU";
            final int fallbackW = font.getWidth(fallbackText) + 10;
            final Rect rFallback = new Rect(x, y, fallbackW, BAR_HEIGHT);
            drawPanel(
                matrices, rFallback.x, rFallback.y, rFallback.w, rFallback.h,
                ACCENT_WARN_BG, ACCENT_WARN_BORDER
            );
            drawCenteredText(draw, font, rFallback, fallbackText, ACCENT_WARN_TEXT);
            hitZones.add(new HitZone(
                rFallback, null, "confluxmap.oblique.mode.fallback_cpu"
            ));
            x += fallbackW;
        }

        // 5. Compact Options Popover Trigger [ ⋯ ]
        x += CAPSULE_GAP;
        final Rect rOpts = new Rect(x, y, BAR_HEIGHT, BAR_HEIGHT);
        final boolean optsHover = rOpts.contains(mouseX, mouseY);
        drawPanel(
            matrices, rOpts.x, rOpts.y, rOpts.w, rOpts.h,
            popoverOpen ? BG_SELECTED : (optsHover ? BG_HOVER : BG_NORMAL),
            (popoverOpen || optsHover) ? BORDER_ACTIVE : BORDER_NORMAL
        );
        drawCenteredText(draw, font, rOpts, "⋯", popoverOpen ? TEXT_SELECTED : TEXT_NORMAL);
        hitZones.add(new HitZone(rOpts, Action.TOGGLE_POPOVER, "confluxmap.map.oblique.options.tooltip"));
        x += BAR_HEIGHT;

        dockBounds = new Rect(startX, y, x - startX, BAR_HEIGHT);

        // 6. Optional Upward-Anchored Options Popover (Quality Tier + Cubiomes 2.5D + Terrain Diff)
        if (popoverOpen) {
            drawOptionsPopover(draw, font, startX, y - 4, mouseX, mouseY);
        }

        // 7. Unobtrusive Top-Center Tick-Acceleration Lock Banner (Section 5.2)
        if (stats != null && stats.tickAccelLocked() && config.obliqueAutoDaylight) {
            final String notice = Texts.translatable("confluxmap.map.oblique.tick_accel_locked").getString();
            final int nw = font.getWidth(notice) + 16;
            final int nh = 16;
            final int nx = (viewportWidth - nw) / 2;
            final int ny = (displayMode == FullscreenDisplayMode.TERRAIN
                ? host.margin() + 24
                : host.margin()) + (topCenterOccupied ? 22 : 0);
            bannerBounds = new Rect(nx, ny, nw, nh);
            drawPanel(matrices, nx, ny, nw, nh, ACCENT_WARN_BG, ACCENT_WARN_BORDER);
            drawCenteredText(draw, font, bannerBounds, notice, ACCENT_WARN_TEXT);
        }
    }

    private void drawOptionsPopover(
        final GuiDraw draw,
        final TextRenderer font,
        final int anchorX,
        final int bottomY,
        final int mouseX,
        final int mouseY
    ) {
        final int pad = 6;
        final int rowH = 18;
        final int rowGap = 4;
        final int popW = 216;
        final int popH = pad * 2 + rowH * 3 + rowGap * 2 + 12;
        final int px = anchorX;
        final int py = bottomY - popH;
        popoverBounds = new Rect(px, py, popW, popH);

        final MatrixStack matrices = draw.matrices();
        drawPanel(matrices, px, py, popW, popH, BG_POPOVER, BORDER_NORMAL);

        int cy = py + pad;
        // Row 1: Quality Tier selector (COMPACT / STANDARD / DEEP)
        final String tierTitle = Texts.translatable("confluxmap.map.oblique.quality_tier").getString();
        draw.drawTextWithShadow(font, tierTitle, px + pad, cy, TEXT_MUTED);
        cy += 11;
        final int segW = (popW - pad * 2 - 4) / 3;
        final ChunkShell.QualityTier curTier = config.obliqueQualityTier != null
            ? config.obliqueQualityTier
            : ChunkShell.QualityTier.STANDARD;
        drawTierChip(draw, font, new Rect(px + pad, cy, segW, rowH),
            Texts.translatable("confluxmap.map.oblique.tier.compact").getString(),
            curTier == ChunkShell.QualityTier.COMPACT, Action.TIER_COMPACT, mouseX, mouseY);
        drawTierChip(draw, font, new Rect(px + pad + segW + 2, cy, segW, rowH),
            Texts.translatable("confluxmap.map.oblique.tier.standard").getString(),
            curTier == ChunkShell.QualityTier.STANDARD, Action.TIER_STANDARD, mouseX, mouseY);
        drawTierChip(draw, font, new Rect(px + pad + (segW + 2) * 2, cy, popW - pad * 2 - (segW + 2) * 2, rowH),
            Texts.translatable("confluxmap.map.oblique.tier.deep").getString(),
            curTier == ChunkShell.QualityTier.DEEP, Action.TIER_DEEP, mouseX, mouseY);
        cy += rowH + rowGap;

        // Row 2: Unexplored Cubiomes 2.5D continuation toggle
        final Rect rPred = new Rect(px + pad, cy, popW - pad * 2, rowH);
        drawToggleRow(draw, font, rPred,
            Texts.translatable("confluxmap.map.oblique.prediction").getString(),
            config.obliqueShowPrediction, rPred.contains(mouseX, mouseY));
        hitZones.add(new HitZone(rPred, Action.TOGGLE_PREDICTION, "confluxmap.map.oblique.prediction.tooltip"));
        cy += rowH + rowGap;

        // Row 3: Terrain Modification Diff Overlay (Section 6)
        final Rect rDiff = new Rect(px + pad, cy, popW - pad * 2, rowH);
        drawToggleRow(draw, font, rDiff,
            Texts.translatable("confluxmap.map.oblique.terrain_diff").getString(),
            config.obliqueTerrainDiff, rDiff.contains(mouseX, mouseY));
        hitZones.add(new HitZone(rDiff, Action.TOGGLE_TERRAIN_DIFF, "confluxmap.map.oblique.terrain_diff.tooltip"));
    }

    private void drawTierChip(
        final GuiDraw draw,
        final TextRenderer font,
        final Rect r,
        final String label,
        final boolean selected,
        final Action action,
        final int mouseX,
        final int mouseY
    ) {
        final boolean hover = r.contains(mouseX, mouseY);
        drawPanel(
            draw.matrices(), r.x, r.y, r.w, r.h,
            selected ? BG_SELECTED : (hover ? BG_HOVER : BG_NORMAL),
            (selected || hover) ? BORDER_ACTIVE : BORDER_SUBTLE
        );
        drawCenteredText(draw, font, r, label, selected ? TEXT_SELECTED : TEXT_NORMAL);
        hitZones.add(new HitZone(r, action, null));
    }

    private void drawToggleRow(
        final GuiDraw draw,
        final TextRenderer font,
        final Rect r,
        final String label,
        final boolean on,
        final boolean hover
    ) {
        final MatrixStack matrices = draw.matrices();
        drawPanel(matrices, r.x, r.y, r.w, r.h, hover ? BG_HOVER : BG_NORMAL, hover ? BORDER_ACTIVE : BORDER_SUBTLE);
        final int textY = r.y + (r.h - font.fontHeight) / 2 + 1;
        draw.drawTextWithShadow(font, label, r.x + 6, textY, TEXT_NORMAL);
        final String stateText = Texts.translatable(on ? "confluxmap.value.on" : "confluxmap.value.off").getString();
        final int sw = font.getWidth(stateText);
        final int pillW = sw + 8;
        final int pillX = r.x + r.w - pillW - 3;
        final int pillY = r.y + 3;
        final int pillH = r.h - 6;
        GuiShapes.fillRect(matrices, pillX, pillY, pillW, pillH, on ? BG_SELECTED : 0xFF2C303A);
        draw.drawText(font, stateText, pillX + 4, r.y + (r.h - font.fontHeight) / 2 + 1, on ? TEXT_SELECTED : TEXT_MUTED);
    }

    /** Nearest cardinal direction label for a continuous clockwise yaw in degrees. */
    private static String nearestCardinalLabel(final double yawDeg) {
        final double normalized = FreeOrbitCamera.normalizeYawDeg(yawDeg);
        final int index = (int) Math.floor((normalized + 45.0) / 90.0) & 3;
        return CardinalYaw.values()[index].shortLabel();
    }

    private void drawCompassCenter(
        final GuiDraw draw,
        final TextRenderer font,
        final Rect r,
        final double yawDeg,
        final String label,
        final boolean hover
    ) {
        final MatrixStack matrices = draw.matrices();
        if (hover) {
            GuiShapes.fillRect(matrices, r.x, r.y, r.w, r.h, BG_HOVER);
        }
        // Subtle vertical dividers
        GuiShapes.fillRect(matrices, r.x, r.y + 3, 1, r.h - 6, BORDER_SUBTLE);
        GuiShapes.fillRect(matrices, r.x + r.w - 1, r.y + 3, 1, r.h - 6, BORDER_SUBTLE);

        // Mini vector North pointer triangle rotated by the continuous yaw offset
        final float cx = r.x + 8.5f;
        final float cy = r.y + r.h * 0.5f;
        final double rad = Math.toRadians(yawDeg);
        final float sin = (float) Math.sin(rad);
        final float cos = (float) Math.cos(rad);
        // Up vector rotated clockwise by rad: (sin, -cos)
        final float tipX = cx + sin * 4.5f;
        final float tipY = cy - cos * 4.5f;
        final float baseLeftX = cx - cos * 2.6f - sin * 2.5f;
        final float baseLeftY = cy - sin * 2.6f + cos * 2.5f;
        final float baseRightX = cx + cos * 2.6f - sin * 2.5f;
        final float baseRightY = cy + sin * 2.6f + cos * 2.5f;
        GuiShapes.fillTriangle(matrices, tipX, tipY, baseLeftX, baseLeftY, baseRightX, baseRightY, ACCENT_NORTH);

        final int ty = r.y + (r.h - font.fontHeight) / 2 + 1;
        draw.drawTextWithShadow(font, label, r.x + 16, ty, TEXT_NORMAL);
    }

    private void drawDaylightCenter(
        final GuiDraw draw,
        final TextRenderer font,
        final Rect r,
        final String label,
        final boolean night,
        final boolean hover
    ) {
        final MatrixStack matrices = draw.matrices();
        if (hover) {
            GuiShapes.fillRect(matrices, r.x, r.y, r.w, r.h, BG_HOVER);
        }
        GuiShapes.fillRect(matrices, r.x, r.y + 3, 1, r.h - 6, BORDER_SUBTLE);
        GuiShapes.fillRect(matrices, r.x + r.w - 1, r.y + 3, 1, r.h - 6, BORDER_SUBTLE);

        // Minimal sun / moon indicator dot
        final int dotX = r.x + 5;
        final int dotY = r.y + (r.h - 5) / 2;
        GuiShapes.fillRect(matrices, dotX, dotY, 5, 5, night ? ACCENT_NIGHT : ACCENT_DAY);
        final int ty = r.y + (r.h - font.fontHeight) / 2 + 1;
        draw.drawTextWithShadow(font, label, r.x + 13, ty, TEXT_NORMAL);
    }

    private static void drawSegment(
        final GuiDraw draw,
        final TextRenderer font,
        final Rect r,
        final String label,
        final boolean selected,
        final boolean hover
    ) {
        if (selected) {
            GuiShapes.fillRect(draw.matrices(), r.x, r.y, r.w, r.h, BG_SELECTED);
        } else if (hover) {
            GuiShapes.fillRect(draw.matrices(), r.x, r.y, r.w, r.h, BG_HOVER);
        }
        drawCenteredText(draw, font, r, label, selected ? TEXT_SELECTED : TEXT_NORMAL);
    }

    private static void drawMiniButton(
        final GuiDraw draw,
        final TextRenderer font,
        final Rect r,
        final String label,
        final boolean selected,
        final boolean hover,
        final int textColor
    ) {
        if (selected) {
            GuiShapes.fillRect(draw.matrices(), r.x, r.y, r.w, r.h, BG_SELECTED);
        } else if (hover) {
            GuiShapes.fillRect(draw.matrices(), r.x, r.y, r.w, r.h, BG_HOVER);
        }
        drawCenteredText(draw, font, r, label, selected ? TEXT_SELECTED : textColor);
    }

    private static void drawPanel(
        final MatrixStack matrices,
        final int x, final int y, final int w, final int h,
        final int bg, final int border
    ) {
        GuiShapes.fillRect(matrices, x, y, w, h, bg);
        GuiShapes.fillRect(matrices, x, y, w, 1, border);
        GuiShapes.fillRect(matrices, x, y + h - 1, w, 1, border);
        GuiShapes.fillRect(matrices, x, y, 1, h, border);
        GuiShapes.fillRect(matrices, x + w - 1, y, 1, h, border);
    }

    private static void drawCenteredText(
        final GuiDraw draw,
        final TextRenderer font,
        final Rect r,
        final String text,
        final int color
    ) {
        final int tw = font.getWidth(text);
        final int tx = r.x + (r.w - tw) / 2;
        final int ty = r.y + (r.h - font.fontHeight) / 2 + 1;
        if (color == TEXT_SELECTED) {
            draw.drawText(font, text, tx, ty, color);
        } else {
            draw.drawTextWithShadow(font, text, tx, ty, color);
        }
    }

    private void dispatch(final Action action) {
        if (action == null) {
            return;
        }
        switch (action) {
            case MODE_2D -> {
                host.setObliqueMode(false);
                popoverOpen = false;
            }
            case MODE_25D -> host.setObliqueMode(true);
            case ROTATE_CCW -> {
                if (host.isFull3dMode()) {
                    host.rotateOrbitYaw(false);
                } else {
                    host.rotateObliqueYaw(false);
                }
            }
            case RESET_NORTH -> {
                if (host.isFull3dMode()) {
                    host.resetOrbitYawNorth();
                } else {
                    host.setObliqueYaw(CardinalYaw.NORTH);
                }
            }
            case ROTATE_CW -> {
                if (host.isFull3dMode()) {
                    host.rotateOrbitYaw(true);
                } else {
                    host.rotateObliqueYaw(true);
                }
            }
            case HOUR_PREV -> appearance.setObliqueDaylight(
                false, Math.floorMod(displayedHour() - 2, 24) & ~1, true
            );
            case TOGGLE_AUTO_DAYLIGHT -> appearance.setObliqueDaylight(
                !config.obliqueAutoDaylight, config.obliqueManualHour, true
            );
            case HOUR_NEXT -> appearance.setObliqueDaylight(
                false, Math.floorMod(displayedHour() + 2, 24) & ~1, true
            );
            case TOGGLE_SHADOWS -> appearance.setObliqueShadows(
                !config.obliqueShowShadows, true
            );
            case TOGGLE_POPOVER -> popoverOpen = !popoverOpen;
            case TIER_COMPACT -> appearance.setObliqueQualityTier(
                ChunkShell.QualityTier.COMPACT, true
            );
            case TIER_STANDARD -> appearance.setObliqueQualityTier(
                ChunkShell.QualityTier.STANDARD, true
            );
            case TIER_DEEP -> appearance.setObliqueQualityTier(
                ChunkShell.QualityTier.DEEP, true
            );
            case TOGGLE_PREDICTION -> appearance.setObliqueShowPrediction(
                !config.obliqueShowPrediction, true
            );
            case TOGGLE_TERRAIN_DIFF -> appearance.setObliqueTerrainDiff(
                !config.obliqueTerrainDiff, true
            );
            case TOGGLE_FULL3D -> host.setFull3dMode(!host.isFull3dMode());
            default -> {
            }
        }
    }

    private int displayedHour() {
        if (config.obliqueAutoDaylight) {
            final ObliqueRenderBackend.FrameStats stats = backend.lastStats();
            if (stats != null && stats.activePreset() != null) {
                return stats.activePreset().hour24();
            }
        }
        return config.obliqueManualHour;
    }
}
