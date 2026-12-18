package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.Objects;

/**
 * Immutable snapshot of everything one rendered map frame needs: viewport geometry, projection,
 * viewed target identity and data access.
 *
 * <p>Both the regular fullscreen pass and the split-map embedded pass (and the coordinate-jump
 * backdrop) render through their own frame instance. Renderers read geometry from this frame
 * only, so the host screen's size and camera fields are never rewritten for a pass.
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
    MapTargetAccess targetAccess,
    SplitMapLayout splitLayout
) {
    MapFrameContext {
        Objects.requireNonNull(projection, "projection");
        Objects.requireNonNull(viewSession, "viewSession");
        Objects.requireNonNull(viewLayer, "viewLayer");
        Objects.requireNonNull(displayMode, "displayMode");
        Objects.requireNonNull(targetAccess, "targetAccess");
        if (viewportWidth < 0 || viewportHeight < 0) {
            throw new IllegalArgumentException("viewport must be non-negative");
        }
        if (embeddedSplitPass && splitLayout == null) {
            throw new IllegalArgumentException("embedded split pass requires a split layout");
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

    /** World point under a screen cursor in this frame, and its floor block coordinates. */
    MapProjection.WorldPoint cursorWorld(final double mouseX, final double mouseY) {
        return projection.screenToWorldAtReferenceY(mouseX, mouseY);
    }
}
