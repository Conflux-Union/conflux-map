package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueProjection;
import cn.net.rms.confluxmap.core.task.SessionGuard;

import java.util.Objects;

/**
 * Immutable snapshot of everything one rendered map frame needs: viewport geometry, projection,
 * viewed target identity and data access.
 *
 * <p>Both the regular fullscreen pass and the split-map embedded pass (and the coordinate-jump
 * backdrop) render through their own frame instance. Renderers read geometry from this frame
 * only, so the host screen's size and camera fields are never rewritten for a pass. The frame
 * also carries the ground-height sampler and surface picker the 2.5D projection drapes overlays
 * and cursor reads with, so decoupled overlays stay aligned without holding the screen.
 */
record MapFrameContext(
    MapProjection projection,
    int viewportWidth,
    int viewportHeight,
    double centerX,
    double centerZ,
    double scale,
    int lod,
    boolean embeddedSplitPass,
    boolean readOnlyBrowse,
    boolean timelineActive,
    SessionGuard.Session viewSession,
    MapLayer viewLayer,
    FullscreenDisplayMode displayMode,
    MapProjection.GroundHeightSampler groundSampler,
    ObliquePicker obliquePicker,
    MapTargetAccess targetAccess,
    SplitMapLayout splitLayout,
    FreeOrbitProjection freeOrbit
) {
    /** Lite 2.5D / 2D frame without a Full 3D free-orbit projection. */
    MapFrameContext(
        final MapProjection projection,
        final int viewportWidth,
        final int viewportHeight,
        final double centerX,
        final double centerZ,
        final double scale,
        final int lod,
        final boolean embeddedSplitPass,
        final boolean readOnlyBrowse,
        final boolean timelineActive,
        final SessionGuard.Session viewSession,
        final MapLayer viewLayer,
        final FullscreenDisplayMode displayMode,
        final MapProjection.GroundHeightSampler groundSampler,
        final ObliquePicker obliquePicker,
        final MapTargetAccess targetAccess,
        final SplitMapLayout splitLayout
    ) {
        this(
            projection, viewportWidth, viewportHeight, centerX, centerZ, scale, lod,
            embeddedSplitPass, readOnlyBrowse, timelineActive, viewSession, viewLayer,
            displayMode, groundSampler, obliquePicker, targetAccess, splitLayout, null
        );
    }

    /** Exact 2.5D surface pick at the frame's screen cursor, or null when nothing is hit. */
    @FunctionalInterface
    interface ObliquePicker {
        ObliqueProjection.PickHit pick(int mouseX, int mouseY);
    }

    MapFrameContext {
        Objects.requireNonNull(projection, "projection");
        if (viewportWidth < 0 || viewportHeight < 0) {
            throw new IllegalArgumentException("viewport must be non-negative");
        }
        if (!Double.isFinite(scale) || scale <= 0.0) {
            throw new IllegalArgumentException("scale must be finite and positive");
        }
        if (embeddedSplitPass && splitLayout == null) {
            throw new IllegalArgumentException("embedded split pass requires a split layout");
        }
        if (groundSampler == null) {
            final double referenceY = projection.centerY();
            groundSampler = (worldX, worldZ) -> referenceY;
        }
        if (obliquePicker == null) {
            obliquePicker = (mouseX, mouseY) -> null;
        }
    }

    double pxPerBlock() {
        return 1.0 / scale;
    }

    boolean loadStateMode() {
        return displayMode == FullscreenDisplayMode.CHUNK_LOAD_STATE;
    }

    boolean biomeMode() {
        return displayMode == FullscreenDisplayMode.BIOME;
    }

    /**
     * Terrain surface Y for overlay draping in 2.5D / Full 3D, or the projection's reference
     * height in 2D where the projection ignores Y.
     */
    double groundYOrRef(final double worldX, final double worldZ) {
        return projection.isOblique() || projection.isFreeOrbit3d()
            ? groundSampler.sampleY(worldX, worldZ)
            : projection.centerY();
    }

    /** Projects a world column at its terrain surface (2.5D) or reference plane (2D). */
    MapProjection.ScreenPoint projectGround(final double worldX, final double worldZ) {
        return projection.project(worldX, groundYOrRef(worldX, worldZ), worldZ);
    }

    /** World point under a screen cursor in this frame, or the picked 2.5D/3D surface point. */
    MapProjection.WorldPoint cursorWorld(final double mouseX, final double mouseY) {
        if (projection.isOblique() || projection.isFreeOrbit3d()) {
            final ObliqueProjection.PickHit hit = obliquePicker.pick(
                (int) Math.floor(mouseX), (int) Math.floor(mouseY)
            );
            if (hit != null) {
                return new MapProjection.WorldPoint(hit.hitX(), hit.hitZ());
            }
        }
        return projection.screenToWorldAtReferenceY(mouseX, mouseY);
    }
}
