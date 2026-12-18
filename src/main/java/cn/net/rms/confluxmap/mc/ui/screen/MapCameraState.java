package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import java.util.function.DoubleUnaryOperator;

/**
 * Cross-frame persistent camera for the fullscreen and split map surfaces: the world point at
 * the viewport center, the blocks-per-pixel zoom, and the reserved 2.5D oblique parameters.
 *
 * <p>Holds no Minecraft screen or widget state, so the same camera can be rendered through any
 * number of immutable {@link MapFrameContext} snapshots (fullscreen, split-map pane, coordinate
 * jump backdrop) without ever rewriting the host screen's fields.
 */
final class MapCameraState {
    static final double DEFAULT_OBLIQUE_CENTER_Y = 64.0;

    private double centerX;
    private double centerZ;
    private double scale;
    private double obliqueCenterY = DEFAULT_OBLIQUE_CENTER_Y;
    private boolean obliqueMode;
    private CardinalYaw obliqueYaw = CardinalYaw.NORTH;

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
    }

    void setCenterX(final double centerX) {
        this.centerX = centerX;
    }

    void setCenterZ(final double centerZ) {
        this.centerZ = centerZ;
    }

    void setScale(final double scale) {
        this.scale = scale;
    }

    double obliqueCenterY() {
        return obliqueCenterY;
    }

    void setObliqueCenterY(final double obliqueCenterY) {
        this.obliqueCenterY = obliqueCenterY;
    }

    boolean obliqueMode() {
        return obliqueMode;
    }

    void setObliqueMode(final boolean obliqueMode) {
        this.obliqueMode = obliqueMode;
    }

    CardinalYaw obliqueYaw() {
        return obliqueYaw;
    }

    void setObliqueYaw(final CardinalYaw obliqueYaw) {
        this.obliqueYaw = obliqueYaw == null ? CardinalYaw.NORTH : obliqueYaw;
    }

    /** Projection for this camera centered on the viewport. */
    MapProjection projection(final int viewportWidth, final int viewportHeight) {
        return projection(centerX, centerZ, viewportWidth, viewportHeight);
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
        if (obliqueMode) {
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
        final MapProjection.WorldPoint delta = projection(viewportWidth, viewportHeight)
            .screenPanToWorldDelta(-deltaX, -deltaY);
        centerX += delta.x();
        centerZ += delta.z();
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
        final double oldScale = scale;
        final double newScale = scaleClamper.applyAsDouble(
            oldScale * (wheelAmount > 0 ? 1.0 / zoomStep : zoomStep)
        );
        if (newScale == oldScale) {
            return false;
        }
        final MapProjection.WorldPoint anchored = projection(viewportWidth, viewportHeight)
            .zoomAnchoredCenter(
                mouseX, mouseY, viewportWidth / 2.0, viewportHeight / 2.0, newScale
            );
        centerX = anchored.x();
        centerZ = anchored.z();
        scale = newScale;
        return true;
    }
}
