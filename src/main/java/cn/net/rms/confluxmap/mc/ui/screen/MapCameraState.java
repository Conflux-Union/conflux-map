package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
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
    private boolean full3dMode;
    private double orbitYawDeg = CardinalYaw.NORTH.screenRotationDegrees();
    private double orbitPitchDeg = FreeOrbitCamera.DEFAULT_PITCH_DEG;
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

    boolean full3dMode() {
        return full3dMode;
    }

    /** Normalized free-orbit yaw in {@code [0, 360)} degrees. */
    double orbitYawDeg() {
        return orbitYawDeg;
    }

    /** Free-orbit pitch clamped to {@code [15, 89]} degrees. */
    double orbitPitchDeg() {
        return orbitPitchDeg;
    }

    /**
     * Switches between Lite 2.5D and Full 3D free-orbit. Enabling seeds the orbit from the
     * current Lite yaw at the default 45° pitch; disabling snaps the Lite cardinal yaw to the
     * nearest cardinal of the current orbit yaw so the view stays continuous.
     */
    void setFull3dMode(final boolean enabled) {
        if (full3dMode == enabled) {
            return;
        }
        full3dMode = enabled;
        if (enabled) {
            orbitYawDeg = FreeOrbitCamera.normalizeYawDeg(obliqueYaw.screenRotationDegrees());
            orbitPitchDeg = FreeOrbitCamera.DEFAULT_PITCH_DEG;
        } else {
            obliqueYaw = nearestCardinalYaw(orbitYawDeg);
        }
        invalidatePickCache();
    }

    /** Continuous 360° yaw and clamped {@code [15, 89]} pitch orbit drag. */
    void rotateOrbitByScreenDelta(final double deltaX, final double deltaY) {
        if (!Double.isFinite(deltaX) || !Double.isFinite(deltaY)) {
            throw new IllegalArgumentException("orbit deltas must be finite");
        }
        orbitYawDeg = FreeOrbitCamera.normalizeYawDeg(
            orbitYawDeg + deltaX * FreeOrbitCamera.DEFAULT_ORBIT_DEGREES_PER_PIXEL
        );
        orbitPitchDeg = FreeOrbitCamera.clampPitchDeg(
            orbitPitchDeg + deltaY * FreeOrbitCamera.DEFAULT_ORBIT_DEGREES_PER_PIXEL
        );
        invalidatePickCache();
    }

    /** Rotates the free-orbit yaw by a fixed clockwise-on-screen degree delta. */
    void rotateOrbitYawByDegrees(final double deltaDegrees) {
        if (!Double.isFinite(deltaDegrees)) {
            throw new IllegalArgumentException("orbit yaw delta must be finite");
        }
        orbitYawDeg = FreeOrbitCamera.normalizeYawDeg(orbitYawDeg + deltaDegrees);
        invalidatePickCache();
    }

    /** Snaps the free-orbit camera back to North-up (0 degrees). */
    void resetOrbitYawNorth() {
        if (orbitYawDeg == 0.0) {
            return;
        }
        orbitYawDeg = 0.0;
        invalidatePickCache();
    }

    /**
     * Full Mode free-orbit projection for this camera, or {@code null} unless both 2.5D and
     * Full 3D mode are enabled and the viewport is usable.
     */
    FreeOrbitProjection buildFreeOrbitProjection(final int viewportWidth, final int viewportHeight) {
        if (!obliqueMode || !full3dMode || viewportWidth <= 0 || viewportHeight <= 0) {
            return null;
        }
        return new FreeOrbitProjection(buildFreeOrbitCamera(viewportWidth, viewportHeight));
    }

    /**
     * Nearest Lite 2.5D projection for the current free-orbit camera, used as the CPU render
     * fallback so the fallback frame stays aligned with the Full 3D view. Falls back to the
     * regular projection when Full 3D is not active.
     */
    MapProjection buildCpuFallbackProjection(final int viewportWidth, final int viewportHeight) {
        if (obliqueMode && full3dMode && viewportWidth > 0 && viewportHeight > 0) {
            return buildFreeOrbitCamera(viewportWidth, viewportHeight).toLiteProjection();
        }
        return projection(viewportWidth, viewportHeight);
    }

    private FreeOrbitCamera buildFreeOrbitCamera(final int viewportWidth, final int viewportHeight) {
        return buildFreeOrbitCamera(centerX, centerZ, viewportWidth, viewportHeight);
    }

    private FreeOrbitCamera buildFreeOrbitCamera(
        final double renderCenterX,
        final double renderCenterZ,
        final int viewportWidth,
        final int viewportHeight
    ) {
        return FreeOrbitCamera.of(
            renderCenterX, obliqueCenterY, renderCenterZ,
            orbitYawDeg, orbitPitchDeg,
            viewportWidth, viewportHeight, scale
        );
    }

    /** Nearest cardinal yaw for a continuous yaw in degrees. */
    private static CardinalYaw nearestCardinalYaw(final double yawDeg) {
        final double normalized = FreeOrbitCamera.normalizeYawDeg(yawDeg);
        final int index = (int) Math.floor((normalized + 45.0) / 90.0) & 3;
        return CardinalYaw.values()[index];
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
            if (full3dMode && viewportWidth > 0 && viewportHeight > 0) {
                return MapProjection.freeOrbit3d(
                    buildFreeOrbitCamera(renderCenterX, renderCenterZ, viewportWidth, viewportHeight)
                );
            }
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
