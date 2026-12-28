package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.core.oblique.Full3dAuto2dTransition;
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
    private boolean gpuFallbackActive;
    private double orbitYawDeg = CardinalYaw.NORTH.screenRotationDegrees();
    private double orbitPitchDeg = FreeOrbitCamera.DEFAULT_PITCH_DEG;
    private final Full3dAuto2dTransition auto2dTransition = new Full3dAuto2dTransition();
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
        if (!obliqueMode) {
            auto2dTransition.reset();
        }
        invalidatePickCache();
    }

    CardinalYaw obliqueYaw() {
        return obliqueYaw;
    }

    /** Cardinal yaw to persist on screen close, syncing from live Full-3D orbit yaw when active. */
    CardinalYaw persistedObliqueYaw() {
        return full3dMode ? nearestCardinalYaw(orbitYawDeg) : obliqueYaw;
    }

    void setObliqueYaw(final CardinalYaw obliqueYaw) {
        this.obliqueYaw = obliqueYaw == null ? CardinalYaw.NORTH : obliqueYaw;
        invalidatePickCache();
    }

    boolean full3dMode() {
        return full3dMode;
    }

    boolean gpuFallbackActive() {
        return gpuFallbackActive;
    }

    void setGpuFallbackActive(final boolean fallback) {
        if (this.gpuFallbackActive == fallback) {
            return;
        }
        this.gpuFallbackActive = fallback;
        if (fallback) {
            auto2dTransition.reset();
        }
        invalidatePickCache();
    }

    private boolean full3dAuto2dEnabled = true;
    private boolean full3dRememberOrbit = true;

    boolean full3dAuto2dEnabled() {
        return full3dAuto2dEnabled;
    }

    void setFull3dAuto2dEnabled(final boolean enabled) {
        if (this.full3dAuto2dEnabled == enabled) {
            return;
        }
        this.full3dAuto2dEnabled = enabled;
        if (!enabled) {
            auto2dTransition.reset();
            invalidatePickCache();
        }
    }

    double full3dAuto2dThreshold() {
        return auto2dTransition.enter2dBpp();
    }

    void setFull3dAuto2dThreshold(final double thresholdBpp) {
        final double clamped = Full3dAuto2dTransition.clampThresholdBpp(thresholdBpp);
        if (Math.abs(auto2dTransition.enter2dBpp() - clamped) <= 1e-6) {
            return;
        }
        auto2dTransition.setThresholdBpp(clamped);
        invalidatePickCache();
    }

    boolean full3dRememberOrbit() {
        return full3dRememberOrbit;
    }

    void setFull3dRememberOrbit(final boolean remember) {
        this.full3dRememberOrbit = remember;
        if (!remember && auto2dTransition.isFully2d()) {
            resetOrbitToDefault();
        }
    }

    /** Restores exact free-orbit yaw and pitch (used when reopening with orbit memory enabled). */
    void setOrbitAngles(final double yawDeg, final double pitchDeg) {
        orbitYawDeg = FreeOrbitCamera.normalizeYawDeg(yawDeg);
        orbitPitchDeg = FreeOrbitCamera.clampPitchDeg(pitchDeg);
        invalidatePickCache();
    }

    /** Resets user free-orbit yaw and pitch to the default viewing angle (North-up, 45° pitch). */
    void resetOrbitToDefault() {
        if (orbitYawDeg == 0.0 && orbitPitchDeg == FreeOrbitCamera.DEFAULT_PITCH_DEG) {
            return;
        }
        orbitYawDeg = 0.0;
        orbitPitchDeg = FreeOrbitCamera.DEFAULT_PITCH_DEG;
        invalidatePickCache();
    }

    /** Advances far-view automatic 3D <-> 2D continuous zoom ramp and smooth transition state. */
    void updateAuto2dTransition(final boolean full3dEligible, final long nowNanos) {
        final double prevBlend = auto2dTransition.blend();
        final boolean wasFully2d = auto2dTransition.isFully2d();
        auto2dTransition.update(
            full3dAuto2dEnabled && full3dEligible && !gpuFallbackActive, scale, nowNanos
        );
        if (!full3dRememberOrbit && !wasFully2d && auto2dTransition.isFully2d()) {
            // Reset silently once fully settled in 2D (3D opacity is 0) so zooming back in
            // smoothly returns to the default 3D viewing angle with zero pop.
            orbitYawDeg = 0.0;
            orbitPitchDeg = FreeOrbitCamera.DEFAULT_PITCH_DEG;
        }
        if (Math.abs(auto2dTransition.blend() - prevBlend) > 1e-6) {
            invalidatePickCache();
        }
    }

    void resetAuto2dTransition() {
        auto2dTransition.reset();
        invalidatePickCache();
    }

    /** True when manual right-drag orbiting is permitted (locked once 2D cross-fade begins). */
    boolean canOrbitDrag() {
        return obliqueMode && full3dMode && !gpuFallbackActive
            && auto2dTransition.blend() < Full3dAuto2dTransition.FADE_START_BLEND;
    }

    boolean isAuto2dSettled() {
        return obliqueMode && full3dMode && !gpuFallbackActive && auto2dTransition.isFully2d();
    }

    boolean isAuto2dTransitioning() {
        return obliqueMode && full3dMode && !gpuFallbackActive && auto2dTransition.isTransitioning();
    }

    boolean shouldDraw2dForAuto2d() {
        return obliqueMode && full3dMode && !gpuFallbackActive && auto2dTransition.shouldDraw2dTiles();
    }

    float full3dCompositeOpacity() {
        return auto2dTransition.threeDOpacity();
    }

    double auto2dBlend() {
        return auto2dTransition.blend();
    }

    /** Normalized user free-orbit yaw in {@code [0, 360)} degrees. */
    double orbitYawDeg() {
        return orbitYawDeg;
    }

    /** User free-orbit pitch clamped to {@code [15, 89]} degrees. */
    double orbitPitchDeg() {
        return orbitPitchDeg;
    }

    /** Effective yaw for the current frame (rotates smoothly to North during auto-2D transition). */
    double effectiveOrbitYawDeg() {
        return auto2dTransition.effectiveYawDeg(orbitYawDeg);
    }

    /** Effective pitch for the current frame (tilts smoothly to top-down during auto-2D transition). */
    double effectiveOrbitPitchDeg() {
        return auto2dTransition.effectivePitchDeg(orbitPitchDeg);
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
        auto2dTransition.reset();
        if (enabled) {
            orbitYawDeg = full3dRememberOrbit
                ? FreeOrbitCamera.normalizeYawDeg(obliqueYaw.screenRotationDegrees())
                : 0.0;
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
     * Full Mode free-orbit projection for this camera, or {@code null} when 2.5D/Full 3D is off,
     * GPU fallback pinned the session to CPU 2.5D, far-view auto-2D has settled in 2D, or the
     * viewport is unusable.
     */
    FreeOrbitProjection buildFreeOrbitProjection(final int viewportWidth, final int viewportHeight) {
        return buildFreeOrbitProjection(centerX, centerZ, viewportWidth, viewportHeight);
    }

    FreeOrbitProjection buildFreeOrbitProjection(
        final double renderCenterX,
        final double renderCenterZ,
        final int viewportWidth,
        final int viewportHeight
    ) {
        if (!obliqueMode || !full3dMode || gpuFallbackActive || auto2dTransition.isFully2d()
            || viewportWidth <= 0 || viewportHeight <= 0) {
            return null;
        }
        return new FreeOrbitProjection(
            buildFreeOrbitCamera(renderCenterX, renderCenterZ, viewportWidth, viewportHeight)
        );
    }

    /**
     * Nearest Lite 2.5D projection for the current free-orbit camera, used as the CPU render
     * fallback so the fallback frame stays aligned with the Full 3D view. Falls back to the
     * regular projection when Full 3D is not active.
     */
    MapProjection buildCpuFallbackProjection(final int viewportWidth, final int viewportHeight) {
        return buildCpuFallbackProjection(centerX, centerZ, viewportWidth, viewportHeight);
    }

    MapProjection buildCpuFallbackProjection(
        final double renderCenterX,
        final double renderCenterZ,
        final int viewportWidth,
        final int viewportHeight
    ) {
        if (obliqueMode && full3dMode && viewportWidth > 0 && viewportHeight > 0) {
            return buildFreeOrbitCamera(renderCenterX, renderCenterZ, viewportWidth, viewportHeight)
                .toLiteProjection();
        }
        return projection(obliqueMode, renderCenterX, renderCenterZ, viewportWidth, viewportHeight);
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
            effectiveOrbitYawDeg(), effectiveOrbitPitchDeg(),
            viewportWidth, viewportHeight, scale
        );
    }

    /** Nearest cardinal yaw for a continuous yaw in degrees. */
    static CardinalYaw nearestCardinalYaw(final double yawDeg) {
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
     * and the pass allows it. Embedded split-map panes, read-only browse/timeline snapshots,
     * biome mode, and settled far-view auto-2D stay 2D without clearing the user's preference.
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
                if (gpuFallbackActive) {
                    return buildCpuFallbackProjection(
                        renderCenterX, renderCenterZ, viewportWidth, viewportHeight
                    );
                }
                if (auto2dTransition.isFully2d()) {
                    return MapProjection.world2d(
                        renderCenterX, renderCenterZ, viewportWidth, viewportHeight, scale
                    );
                }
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
