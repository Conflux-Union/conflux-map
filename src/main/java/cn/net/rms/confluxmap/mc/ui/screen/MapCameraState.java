package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueProjection;
import java.util.function.DoubleUnaryOperator;

/**
 * Cross-frame persistent camera for the fullscreen and split map surfaces: the world point at
 * the viewport center, the blocks-per-pixel zoom, and the reserved 2.5D oblique parameters.
 *
 * <p>Holds no Minecraft screen or widget state, so the same camera can be rendered through any
 * number of immutable {@link MapFrameContext} snapshots (fullscreen, split-map pane, coordinate
 * jump backdrop) without ever rewriting the host screen's fields. Calls that render a pass
 * which must stay 2D (split-map embedded panes, timeline/browse snapshots, biome mode) pass an
 * explicit {@code obliqueActive = false} so the stored 2.5D preference is never rewritten.
 */
final class MapCameraState {
    static final double DEFAULT_OBLIQUE_CENTER_Y = 64.0;

    private double centerX;
    private double centerZ;
    private double scale;
    private double obliqueCenterY = DEFAULT_OBLIQUE_CENTER_Y;
    private boolean obliqueMode;
    private CardinalYaw obliqueYaw = CardinalYaw.NORTH;
    private boolean pickCacheValid;
    private int pickCacheMouseX = Integer.MIN_VALUE;
    private int pickCacheMouseY = Integer.MIN_VALUE;
    private ObliqueProjection.PickHit pickCacheHit;

    MapCameraState() {
        this(0.0, 0.0, 1.0);
    }

    MapCameraState(final double centerX, final double centerZ, final double scale) {
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.scale = scale;
    }

    double centerX() {
        return centerX;
    }

    double centerZ() {
        return centerZ;
    }

    double scale() {
        return scale;
    }

    void setCenter(final double centerX, final double centerZ) {
        this.centerX = centerX;
        this.centerZ = centerZ;
        invalidatePickCache();
    }

    void setCenterX(final double centerX) {
        this.centerX = centerX;
        invalidatePickCache();
    }

    void setCenterZ(final double centerZ) {
        this.centerZ = centerZ;
        invalidatePickCache();
    }

    void setScale(final double scale) {
        this.scale = scale;
        invalidatePickCache();
    }

    double obliqueCenterY() {
        return obliqueCenterY;
    }

    void setObliqueCenterY(final double obliqueCenterY) {
        this.obliqueCenterY = obliqueCenterY;
        invalidatePickCache();
    }

    boolean obliqueMode() {
        return obliqueMode;
    }

    void setObliqueMode(final boolean obliqueMode) {
        this.obliqueMode = obliqueMode;
        invalidatePickCache();
    }

    CardinalYaw obliqueYaw() {
        return obliqueYaw;
    }

    void setObliqueYaw(final CardinalYaw obliqueYaw) {
        this.obliqueYaw = obliqueYaw == null ? CardinalYaw.NORTH : obliqueYaw;
        invalidatePickCache();
    }

    boolean hasCachedPick(final int mouseX, final int mouseY) {
        return pickCacheValid && pickCacheMouseX == mouseX && pickCacheMouseY == mouseY;
    }

    ObliqueProjection.PickHit cachedPick() {
        return pickCacheHit;
    }

    void rememberPick(final int mouseX, final int mouseY, final ObliqueProjection.PickHit hit) {
        pickCacheMouseX = mouseX;
        pickCacheMouseY = mouseY;
        pickCacheHit = hit;
        pickCacheValid = true;
    }

    void invalidatePickCache() {
        pickCacheValid = false;
        pickCacheHit = null;
    }

    /** Projection for this camera centered on the viewport. */
    MapProjection projection(final int viewportWidth, final int viewportHeight) {
        return projection(obliqueMode, centerX, centerZ, viewportWidth, viewportHeight);
    }

    /**
     * Projection using an explicit render center. Split-map passes need a center shifted into the
     * map pane's render rect without mutating the persistent camera center.
     */
    MapProjection projection(
        final double renderCenterX,
        final double renderCenterZ,
        final int viewportWidth,
        final int viewportHeight
    ) {
        return projection(obliqueMode, renderCenterX, renderCenterZ, viewportWidth, viewportHeight);
    }

    /**
     * Projection for a render pass, choosing 2.5D only when the stored oblique preference is on
     * and the pass allows it. Embedded split-map panes, read-only browse/timeline snapshots and
     * biome mode stay 2D without clearing the user's 2.5D preference.
     */
    MapProjection projection(
        final boolean obliqueActive,
        final double renderCenterX,
        final double renderCenterZ,
        final int viewportWidth,
        final int viewportHeight
    ) {
        if (obliqueActive && obliqueMode) {
            return MapProjection.oblique25d(
                renderCenterX, obliqueCenterY, renderCenterZ, obliqueYaw,
                viewportWidth, viewportHeight, scale
            );
        }
        return MapProjection.world2d(
            renderCenterX, renderCenterZ, viewportWidth, viewportHeight, scale
        );
    }

    /**
     * Pans the camera by a screen-space pointer delta (positive moves the viewport right/down),
     * so the world follows the cursor 1:1 at the current zoom.
     */
    void panByScreenDelta(
        final double deltaX,
        final double deltaY,
        final int viewportWidth,
        final int viewportHeight
    ) {
        panByScreenDelta(deltaX, deltaY, viewportWidth, viewportHeight, obliqueMode);
    }

    void panByScreenDelta(
        final double deltaX,
        final double deltaY,
        final int viewportWidth,
        final int viewportHeight,
        final boolean obliqueActive
    ) {
        final MapProjection.WorldPoint delta = projection(
            obliqueActive, centerX, centerZ, viewportWidth, viewportHeight
        ).screenPanToWorldDelta(-deltaX, -deltaY);
        centerX += delta.x();
        centerZ += delta.z();
        invalidatePickCache();
    }

    /**
     * Cursor-anchored wheel zoom: keeps the world point currently under {@code (mouseX, mouseY)}
     * pinned on screen while the scale changes, clamped by {@code scaleClamper}.
     *
     * @return true when the scale actually changed
     */
    boolean zoomAtCursor(
        final double mouseX,
        final double mouseY,
        final int viewportWidth,
        final int viewportHeight,
        final double wheelAmount,
        final double zoomStep,
        final DoubleUnaryOperator scaleClamper
    ) {
        return zoomAtCursor(
            mouseX, mouseY, viewportWidth, viewportHeight, wheelAmount, zoomStep,
            scaleClamper, obliqueMode
        );
    }

    boolean zoomAtCursor(
        final double mouseX,
        final double mouseY,
        final int viewportWidth,
        final int viewportHeight,
        final double wheelAmount,
        final double zoomStep,
        final DoubleUnaryOperator scaleClamper,
        final boolean obliqueActive
    ) {
        final double oldScale = scale;
        final double newScale = scaleClamper.applyAsDouble(
            oldScale * (wheelAmount > 0 ? 1.0 / zoomStep : zoomStep)
        );
        if (newScale == oldScale) {
            return false;
        }
        final MapProjection.WorldPoint anchored = projection(
            obliqueActive, centerX, centerZ, viewportWidth, viewportHeight
        ).zoomAnchoredCenter(
            mouseX, mouseY, viewportWidth / 2.0, viewportHeight / 2.0, newScale
        );
        centerX = anchored.x();
        centerZ = anchored.z();
        scale = newScale;
        invalidatePickCache();
        return true;
    }
}
