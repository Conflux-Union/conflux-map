package cn.net.rms.confluxmap.core.oblique;

import java.util.ArrayList;
import java.util.List;

/**
 * Single source of truth for world ↔ screen coordinate projection across both 2D top-down
 * and 2.5D Lite Mode fixed-45° oblique views (Section 5.2 & Section 6).
 *
 * <p>Every fullscreen overlay (waypoints, custom API markers, player/camera arrows, structures,
 * portals, player trail, chunk grid, region/export selection, measure lines, load state, loaded
 * range, annotations, radar) consumes this projection so 2D and 2.5D stay mathematically aligned
 * across all 4 cardinal rotations ({@link CardinalYaw}) and fractional zoom scales.
 */
public final class MapProjection {
    /** Default 2.5D oblique vertical foreshortening: 0.75 (mirrors {@code ObliqueProjection.STEP3_SCALE}). */
    public static final double DEFAULT_OBLIQUE_VERTICAL_SCALE = 0.75;

    public enum Mode {
        WORLD_2D,
        OBLIQUE_25D,
        /** Full Mode free-orbit 3D camera delegation (see {@link FreeOrbitCamera}). */
        FREE_ORBIT_3D
    }

    public record ScreenPoint(float x, float y) {
    }

    public record WorldPoint(double x, double z) {
    }

    public record WorldBlockBounds(int minX, int maxX, int minZ, int maxZ) {
    }

    @FunctionalInterface
    public interface GroundHeightSampler {
        double sampleY(double worldX, double worldZ);
    }

    private final Mode mode;
    private final double centerX;
    private final double centerY;
    private final double centerZ;
    private final CardinalYaw yaw;
    private final double verticalScale;
    private final double invVerticalScale;
    private final double screenCenterX;
    private final double screenCenterY;
    private final double viewportWidth;
    private final double viewportHeight;
    private final double blocksPerPixel;
    private final double pxPerUnit;
    private final double centerU;
    private final double centerV;
    private final FreeOrbitCamera freeOrbitCamera;
    private final FreeOrbitProjection freeOrbitProjection;

    private MapProjection(
        final Mode mode,
        final double centerX,
        final double centerY,
        final double centerZ,
        final CardinalYaw yaw,
        final double verticalScale,
        final double screenCenterX,
        final double screenCenterY,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        if (!Double.isFinite(viewportWidth) || viewportWidth < 0.0
            || !Double.isFinite(viewportHeight) || viewportHeight < 0.0) {
            throw new IllegalArgumentException("viewport dimensions must be finite and non-negative");
        }
        if (!Double.isFinite(blocksPerPixel) || blocksPerPixel <= 0.0) {
            throw new IllegalArgumentException("blocksPerPixel must be finite and positive");
        }
        if (!Double.isFinite(verticalScale) || verticalScale <= 0.0) {
            throw new IllegalArgumentException("verticalScale must be finite and positive");
        }
        this.mode = mode;
        this.centerX = centerX;
        this.centerY = centerY;
        this.centerZ = centerZ;
        this.yaw = yaw == null ? CardinalYaw.NORTH : yaw;
        this.verticalScale = verticalScale;
        this.invVerticalScale = 1.0 / verticalScale;
        this.screenCenterX = screenCenterX;
        this.screenCenterY = screenCenterY;
        this.viewportWidth = viewportWidth;
        this.viewportHeight = viewportHeight;
        this.blocksPerPixel = blocksPerPixel;
        this.pxPerUnit = 1.0 / blocksPerPixel;
        if (mode == Mode.OBLIQUE_25D) {
            this.centerU = this.yaw.worldToRx(centerX, centerZ);
            this.centerV = (this.yaw.worldToRz(centerX, centerZ) - centerY) * verticalScale;
        } else {
            this.centerU = centerX;
            this.centerV = centerZ;
        }
        this.freeOrbitCamera = null;
        this.freeOrbitProjection = null;
    }

    private MapProjection(final FreeOrbitCamera camera) {
        if (camera == null) {
            throw new IllegalArgumentException("camera must not be null");
        }
        this.mode = Mode.FREE_ORBIT_3D;
        this.freeOrbitCamera = camera;
        this.freeOrbitProjection = new FreeOrbitProjection(camera);
        this.centerX = camera.centerX();
        this.centerY = camera.centerY();
        this.centerZ = camera.centerZ();
        this.yaw = camera.toCardinalYaw();
        final double pitchRad = Math.toRadians(camera.pitchDeg());
        this.verticalScale = Math.cos(pitchRad);
        this.invVerticalScale = 1.0 / this.verticalScale;
        this.screenCenterX = camera.viewportWidth() * 0.5;
        this.screenCenterY = camera.viewportHeight() * 0.5;
        this.viewportWidth = camera.viewportWidth();
        this.viewportHeight = camera.viewportHeight();
        this.blocksPerPixel = camera.blocksPerPixel();
        this.pxPerUnit = 1.0 / this.blocksPerPixel;
        this.centerU = camera.centerX();
        this.centerV = camera.centerZ();
    }

    public static MapProjection world2d(
        final double centerX,
        final double centerZ,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        return new MapProjection(
            Mode.WORLD_2D, centerX, 64.0, centerZ, CardinalYaw.NORTH, 1.0,
            viewportWidth * 0.5, viewportHeight * 0.5, viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    public static MapProjection oblique25d(
        final double centerX,
        final double centerY,
        final double centerZ,
        final CardinalYaw yaw,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        return new MapProjection(
            Mode.OBLIQUE_25D, centerX, centerY, centerZ, yaw, DEFAULT_OBLIQUE_VERTICAL_SCALE,
            viewportWidth * 0.5, viewportHeight * 0.5, viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    /** Full Mode free-orbit 3D projection (continuous yaw, pitch in {@code [15, 89]}). */
    public static MapProjection freeOrbit3d(final FreeOrbitCamera camera) {
        return new MapProjection(camera);
    }

    /** Convenience factory building a {@link FreeOrbitCamera} from raw parameters. */
    public static MapProjection freeOrbit3d(
        final double centerX,
        final double centerY,
        final double centerZ,
        final double yawDeg,
        final double pitchDeg,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        return new MapProjection(FreeOrbitCamera.of(
            centerX, centerY, centerZ, yawDeg, pitchDeg,
            viewportWidth, viewportHeight, blocksPerPixel
        ));
    }

    public Mode mode() { return mode; }
    public boolean isOblique() { return mode == Mode.OBLIQUE_25D; }
    public boolean isFreeOrbit3d() { return mode == Mode.FREE_ORBIT_3D; }
    /** Underlying camera in {@code FREE_ORBIT_3D} mode, otherwise {@code null}. */
    public FreeOrbitCamera freeOrbitCamera() { return freeOrbitCamera; }
    /** Underlying math helper in {@code FREE_ORBIT_3D} mode, otherwise {@code null}. */
    public FreeOrbitProjection freeOrbitProjection() { return freeOrbitProjection; }
    /** Continuous yaw in degrees: free-orbit yaw, cardinal offset, or 0 in 2D. */
    public double yawDeg() {
        if (mode == Mode.FREE_ORBIT_3D) return freeOrbitCamera.yawDeg();
        return mode == Mode.OBLIQUE_25D ? yaw.screenRotationDegrees() : 0.0;
    }
    /** Camera pitch in degrees: free-orbit pitch, 45 in 2.5D, or 90 in 2D top-down. */
    public double pitchDeg() {
        if (mode == Mode.FREE_ORBIT_3D) return freeOrbitCamera.pitchDeg();
        return mode == Mode.OBLIQUE_25D ? 45.0 : 90.0;
    }
    public double centerX() { return centerX; }
    public double centerY() { return centerY; }
    public double centerZ() { return centerZ; }
    public CardinalYaw yaw() { return yaw; }
    public double verticalScale() { return verticalScale; }
    public double invVerticalScale() { return invVerticalScale; }
    public double screenCenterX() { return screenCenterX; }
    public double screenCenterY() { return screenCenterY; }
    public double viewportWidth() { return viewportWidth; }
    public double viewportHeight() { return viewportHeight; }
    public double blocksPerPixel() { return blocksPerPixel; }
    public double pxPerUnit() { return pxPerUnit; }
    public double centerU() { return centerU; }
    public double centerV() { return centerV; }

    /** Clockwise screen rotation offset in degrees (0 in 2D; cardinal in 2.5D; continuous in free orbit). */
    public float yawOffsetDegrees() {
        if (mode == Mode.FREE_ORBIT_3D) {
            return (float) freeOrbitCamera.yawDeg();
        }
        return mode == Mode.OBLIQUE_25D ? yaw.screenRotationDegrees() : 0.0f;
    }

    /** Projects 3D world point {@code (wx, wy, wz)} to screen pixels. */
    public ScreenPoint project(final double wx, final double wy, final double wz) {
        if (mode == Mode.FREE_ORBIT_3D) {
            final FreeOrbitProjection.ScreenPoint sp = freeOrbitProjection.project(wx, wy, wz);
            return new ScreenPoint((float) sp.x(), (float) sp.y());
        }
        if (mode == Mode.WORLD_2D) {
            return new ScreenPoint(
                (float) (screenCenterX + (wx - centerX) * pxPerUnit),
                (float) (screenCenterY + (wz - centerZ) * pxPerUnit)
            );
        }
        final double u = yaw.worldToRx(wx, wz);
        final double v = (yaw.worldToRz(wx, wz) - wy) * verticalScale;
        return new ScreenPoint(
            (float) (screenCenterX + (u - centerU) * pxPerUnit),
            (float) (screenCenterY + (v - centerV) * pxPerUnit)
        );
    }

    /** Projects 2D world point at the camera's reference height {@link #centerY()}. */
    public ScreenPoint projectAtReferenceY(final double wx, final double wz) {
        return project(wx, centerY, wz);
    }

    /** Projects oblique plane {@code u} coordinate to screen X (exact float). */
    public double obliqueUToScreenX(final double u) {
        return screenCenterX + (u - centerU) * pxPerUnit;
    }

    /** Projects oblique plane {@code v} coordinate to screen Y (exact float). */
    public double obliqueVToScreenY(final double v) {
        return screenCenterY + (v - centerV) * pxPerUnit;
    }

    /**
     * Snapped integer screen X for tile edge {@code u}: sharing this formula across adjacent
     * tiles guarantees {@code leftTile.x1 == rightTile.x0} with zero subpixel cracks at any zoom.
     */
    public float snappedTileEdgeX(final double u) {
        return (float) Math.round(obliqueUToScreenX(u));
    }

    /**
     * Snapped integer screen Y for tile edge {@code v}: sharing this formula across adjacent
     * tiles guarantees {@code topTile.y1 == bottomTile.y0} with zero subpixel cracks at any zoom.
     */
    public float snappedTileEdgeY(final double v) {
        return (float) Math.round(obliqueVToScreenY(v));
    }

    public double screenToObliqueU(final double screenX) {
        return centerU + (screenX - screenCenterX) * blocksPerPixel;
    }

    public double screenToObliqueV(final double screenY) {
        return centerV + (screenY - screenCenterY) * blocksPerPixel;
    }

    /** Unprojects screen pixel {@code (sx, sy)} onto the horizontal plane {@code y = refY}. */
    public WorldPoint screenToWorldAtY(final double screenX, final double screenY, final double refY) {
        if (mode == Mode.FREE_ORBIT_3D) {
            final FreeOrbitProjection.WorldXZ wp = freeOrbitProjection.screenToWorldAtY(screenX, screenY, refY);
            return new WorldPoint(wp.x(), wp.z());
        }
        if (mode == Mode.WORLD_2D) {
            return new WorldPoint(
                centerX + (screenX - screenCenterX) * blocksPerPixel,
                centerZ + (screenY - screenCenterY) * blocksPerPixel
            );
        }
        final double u = screenToObliqueU(screenX);
        final double v = screenToObliqueV(screenY);
        final double rz = v * invVerticalScale + refY;
        return new WorldPoint(yaw.viewToWorldX(u, rz), yaw.viewToWorldZ(u, rz));
    }

    /** Unprojects screen pixel onto the camera reference plane {@link #centerY()}. */
    public WorldPoint screenToWorldAtReferenceY(final double screenX, final double screenY) {
        return screenToWorldAtY(screenX, screenY, centerY);
    }

    /**
     * Converts a screen-space pan offset {@code (screenDeltaX, screenDeltaY)} (where positive
     * moves the viewport right/down in screen space) into world {@code (dCenterX, dCenterZ)}.
     */
    public WorldPoint screenPanToWorldDelta(final double screenDeltaX, final double screenDeltaY) {
        if (mode == Mode.FREE_ORBIT_3D) {
            final FreeOrbitCamera panned = freeOrbitCamera.panByScreenDelta(screenDeltaX, screenDeltaY);
            return new WorldPoint(panned.centerX() - centerX, panned.centerZ() - centerZ);
        }
        if (mode == Mode.WORLD_2D) {
            return new WorldPoint(screenDeltaX * blocksPerPixel, screenDeltaY * blocksPerPixel);
        }
        final double du = screenDeltaX * blocksPerPixel;
        final double drz = screenDeltaY * blocksPerPixel * invVerticalScale;
        return new WorldPoint(yaw.viewToWorldX(du, drz), yaw.viewToWorldZ(du, drz));
    }

    /**
     * Cursor-anchored zoom: computes the new {@code (centerX, centerZ)} keeping the oblique/world
     * point currently under {@code (mouseX, mouseY)} pinned on screen when scale changes from
     * {@code oldScale} to {@code newScale}.
     */
    public WorldPoint zoomAnchoredCenter(
        final double mouseX,
        final double mouseY,
        final double anchorCenterX,
        final double anchorCenterY,
        final double newScale
    ) {
        if (!Double.isFinite(newScale) || newScale <= 0.0) {
            throw new IllegalArgumentException("newScale must be finite and positive");
        }
        final double deltaScale = blocksPerPixel - newScale;
        if (mode == Mode.FREE_ORBIT_3D) {
            // Horizontal center shift preserving centerY: solve Δ·right = A and Δ·up = B for Δy = 0.
            final double a = (mouseX - anchorCenterX) * deltaScale;
            final double b = (anchorCenterY - mouseY) * deltaScale;
            final FreeOrbitCamera.Vec3 right = freeOrbitCamera.right();
            final double sinPitch = Math.sin(Math.toRadians(freeOrbitCamera.pitchDeg()));
            final double rhsAlongHorizontalForward = b / sinPitch;
            final double cosYaw = right.x();
            final double sinYaw = -right.z();
            final double dx = cosYaw * a - sinYaw * rhsAlongHorizontalForward;
            final double dz = -sinYaw * a - cosYaw * rhsAlongHorizontalForward;
            return new WorldPoint(centerX + dx, centerZ + dz);
        }
        final double shiftScreenU = (mouseX - anchorCenterX) * deltaScale;
        final double shiftScreenV = (mouseY - anchorCenterY) * deltaScale;
        if (mode == Mode.WORLD_2D) {
            return new WorldPoint(centerX + shiftScreenU, centerZ + shiftScreenV);
        }
        final double drz = shiftScreenV * invVerticalScale;
        return new WorldPoint(
            centerX + yaw.viewToWorldX(shiftScreenU, drz),
            centerZ + yaw.viewToWorldZ(shiftScreenU, drz)
        );
    }

    /**
     * Conservative world-space block bounds visible on screen for any terrain inside
     * {@code [minY, maxY]}. Used for overlay culling and 2.5D region eviction pinning.
     */
    public WorldBlockBounds visibleWorldBlockBounds(final double minY, final double maxY) {
        if (mode == Mode.FREE_ORBIT_3D) {
            final FreeOrbitProjection.VisibleBounds vb = freeOrbitProjection.visibleWorldBounds(minY, maxY);
            return new WorldBlockBounds(vb.minBlockX(), vb.maxBlockX(), vb.minBlockZ(), vb.maxBlockZ());
        }
        if (mode == Mode.WORLD_2D) {
            final int minX = (int) Math.floor(centerX - screenCenterX * blocksPerPixel);
            final int maxX = (int) Math.ceil(centerX + (viewportWidth - screenCenterX) * blocksPerPixel);
            final int minZ = (int) Math.floor(centerZ - screenCenterY * blocksPerPixel);
            final int maxZ = (int) Math.ceil(centerZ + (viewportHeight - screenCenterY) * blocksPerPixel);
            return new WorldBlockBounds(minX, maxX, minZ, maxZ);
        }
        final double uMin = screenToObliqueU(0.0);
        final double uMax = screenToObliqueU(viewportWidth);
        final double vMin = screenToObliqueV(0.0);
        final double vMax = screenToObliqueV(viewportHeight);
        final double rzMin = vMin * invVerticalScale + minY - 2.0;
        final double rzMax = vMax * invVerticalScale + maxY + 2.0;

        final double wx0 = yaw.viewToWorldX(uMin, rzMin);
        final double wz0 = yaw.viewToWorldZ(uMin, rzMin);
        final double wx1 = yaw.viewToWorldX(uMax, rzMin);
        final double wz1 = yaw.viewToWorldZ(uMax, rzMin);
        final double wx2 = yaw.viewToWorldX(uMin, rzMax);
        final double wz2 = yaw.viewToWorldZ(uMin, rzMax);
        final double wx3 = yaw.viewToWorldX(uMax, rzMax);
        final double wz3 = yaw.viewToWorldZ(uMax, rzMax);

        final int minX = (int) Math.floor(Math.min(Math.min(wx0, wx1), Math.min(wx2, wx3)));
        final int maxX = (int) Math.ceil(Math.max(Math.max(wx0, wx1), Math.max(wx2, wx3)));
        final int minZ = (int) Math.floor(Math.min(Math.min(wz0, wz1), Math.min(wz2, wz3)));
        final int maxZ = (int) Math.ceil(Math.max(Math.max(wz0, wz1), Math.max(wz2, wz3)));
        return new WorldBlockBounds(minX, maxX, minZ, maxZ);
    }

    /**
     * Subdivides a 2D world segment into ground-following projected screen points every
     * {@code stepBlocks} blocks (Section 6: 8-block terrain draping for 2.5D annotations).
     */
    public List<ScreenPoint> projectGroundSegment(
        final double x0,
        final double z0,
        final double x1,
        final double z1,
        final double stepBlocks,
        final GroundHeightSampler heightSampler
    ) {
        if (mode == Mode.WORLD_2D) {
            return List.of(project(x0, centerY, z0), project(x1, centerY, z1));
        }
        final double dist = Math.hypot(x1 - x0, z1 - z0);
        final double effStep = Math.max(2.0, stepBlocks);
        final int steps = Math.max(1, Math.min(256, (int) Math.ceil(dist / effStep)));
        final List<ScreenPoint> out = new ArrayList<>(steps + 1);
        for (int i = 0; i <= steps; i++) {
            final double t = i / (double) steps;
            final double wx = x0 + (x1 - x0) * t;
            final double wz = z0 + (z1 - z0) * t;
            final double wy = heightSampler != null ? heightSampler.sampleY(wx, wz) : centerY;
            out.add(project(wx, wy, wz));
        }
        return out;
    }

    /** Projected screen-space bounding box of an axis-aligned world rectangle at height {@code y}. */
    public float[] projectWorldRectAtY(
        final double minWx, final double minWz,
        final double maxWx, final double maxWz,
        final double y
    ) {
        final ScreenPoint p00 = project(minWx, y, minWz);
        final ScreenPoint p10 = project(maxWx, y, minWz);
        final ScreenPoint p11 = project(maxWx, y, maxWz);
        final ScreenPoint p01 = project(minWx, y, maxWz);
        final float minX = Math.min(Math.min(p00.x(), p10.x()), Math.min(p11.x(), p01.x()));
        final float minY = Math.min(Math.min(p00.y(), p10.y()), Math.min(p11.y(), p01.y()));
        final float maxX = Math.max(Math.max(p00.x(), p10.x()), Math.max(p11.x(), p01.x()));
        final float maxY = Math.max(Math.max(p00.y(), p10.y()), Math.max(p11.y(), p01.y()));
        return new float[] { minX, minY, maxX, maxY };
    }
}
