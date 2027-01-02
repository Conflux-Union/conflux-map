package cn.net.rms.confluxmap.core.oblique;

/**
 * Immutable free-orbit orthographic camera for ConfluxMap Full Mode (M1).
 *
 * <p>Model: an orthographic camera whose orbit target {@code center} projects to the viewport
 * center {@code (viewportWidth / 2, viewportHeight / 2)}. {@code yawDeg} is the continuous
 * clockwise screen rotation offset of the map content, normalized to {@code [0, 360)}; it
 * matches {@link CardinalYaw#screenRotationDegrees()} at {@code 0/90/180/270} so {@code 0}
 * is the North-up orientation used by {@link ObliqueProjection} (camera on the +Z side looking
 * north) and increasing yaw corresponds to {@link CardinalYaw#rotateCW()}. {@code pitchDeg} is
 * the camera elevation angle above the horizon, clamped to {@link #MIN_PITCH_DEG}..{@link #MAX_PITCH_DEG}.
 *
 * <p>Basis vectors (all unit length, right-handed view basis):
 * <pre>
 *   right   = ( cos(yaw),               0,        -sin(yaw)              )
 *   up      = (-sin(yaw) * sin(pitch),  cos(pitch), -cos(yaw) * sin(pitch))
 *   forward = (-sin(yaw) * cos(pitch), -sin(pitch), -cos(yaw) * cos(pitch))
 * </pre>
 * with {@code forward} pointing from the viewer into the scene. A world point {@code p}
 * projects to:
 * <pre>
 *   screenX = viewportWidth  / 2 + (p - center) · right   / blocksPerPixel
 *   screenY = viewportHeight / 2 - (p - center) · up      / blocksPerPixel
 *   depth   = (p - center) · forward        (increases away from the viewer)
 * </pre>
 * At {@code pitch = 45} degrees and the exact-45 vertical scale
 * {@link ObliqueProjection#SQRT2_OVER_2} this matches {@link ObliqueProjection} exactly for all
 * four {@link CardinalYaw} orientations (vertical scale {@code sin(45) = cos(45) = sqrt(2)/2}).
 *
 * <p>The view-projection matrix is column-major OpenGL ({@code float[16]}) and maps world
 * coordinates to clip space with the depth window centered on the target plane:
 * <pre>
 *   ndcX = (p - center) · right   / halfWidthBlocks     in [-1, 1]
 *   ndcY = (p - center) · up      / halfHeightBlocks    in [-1, 1]
 *   ndcZ = (p - center) · forward / depthHalfExtent    in [-1, 1] at depth = +/-depthHalfExtent
 * </pre>
 * The near plane ({@code ndcZ = -1}) lies {@link #depthHalfExtent()} blocks behind the target
 * toward the viewer; {@link FreeOrbitProjection#screenToRay} emits rays from that plane.
 * {@code depthHalfExtent} is derived dynamically from the viewport height, zoom, pitch, and the
 * world vertical terrain slab so that the bottom of the screen is never clipped at low pitch or
 * zoomed-out scales, with a safe floor of {@link #MIN_DEPTH_HALF_EXTENT}.
 */
public final class FreeOrbitCamera {
    public static final double MIN_PITCH_DEG = 15.0;
    public static final double MAX_PITCH_DEG = 89.0;
    public static final double DEFAULT_PITCH_DEG = 45.0;
    /** Default orbit sensitivity for {@link #rotateByScreenDelta(double, double)}. */
    public static final double DEFAULT_ORBIT_DEGREES_PER_PIXEL = 0.35;
    /**
     * Safe minimum half extent of the orthographic depth window around the target plane, in
     * blocks. The near plane is at depth {@code -depthHalfExtent()} and the far plane at
     * {@code +depthHalfExtent()}.
     */
    public static final double MIN_DEPTH_HALF_EXTENT = 4096.0;
    /**
     * Legacy constant alias for {@link #MIN_DEPTH_HALF_EXTENT}. Cameras derive their actual
     * depth window dynamically via {@link #depthHalfExtent()}.
     */
    public static final double DEPTH_HALF_EXTENT = MIN_DEPTH_HALF_EXTENT;
    /** Default world vertical terrain slab minimum Y used to size the depth window. */
    public static final double DEFAULT_TERRAIN_MIN_Y = -64.0;
    /** Default world vertical terrain slab maximum Y used to size the depth window. */
    public static final double DEFAULT_TERRAIN_MAX_Y = 320.0;
    /** Safety margin applied to the dynamically derived depth window. */
    private static final double DEPTH_MARGIN_FACTOR = 1.1;

    /** Immutable 3D vector used for camera basis vectors and pan deltas. */
    public record Vec3(double x, double y, double z) {
        public double lengthSquared() {
            return x * x + y * y + z * z;
        }

        public double dot(final Vec3 other) {
            return x * other.x + y * other.y + z * other.z;
        }
    }

    private final double centerX;
    private final double centerY;
    private final double centerZ;
    private final double yawDeg;
    private final double pitchDeg;
    private final double blocksPerPixel;
    private final double pixelsPerBlock;
    private final double viewportWidth;
    private final double viewportHeight;

    private final Vec3 right;
    private final Vec3 up;
    private final Vec3 forward;

    private final double halfWidthBlocks;
    private final double halfHeightBlocks;
    private final double depthHalfExtent;
    private final float[] viewProjectionMatrix;
    private final float[] inverseViewProjectionMatrix;

    private FreeOrbitCamera(
        final double centerX,
        final double centerY,
        final double centerZ,
        final double yawDeg,
        final double pitchDeg,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        if (!Double.isFinite(centerX) || !Double.isFinite(centerY) || !Double.isFinite(centerZ)) {
            throw new IllegalArgumentException("camera center must be finite");
        }
        if (!Double.isFinite(yawDeg)) {
            throw new IllegalArgumentException("yawDeg must be finite");
        }
        if (!Double.isFinite(pitchDeg)) {
            throw new IllegalArgumentException("pitchDeg must be finite");
        }
        if (!Double.isFinite(viewportWidth) || viewportWidth <= 0.0
            || !Double.isFinite(viewportHeight) || viewportHeight <= 0.0) {
            throw new IllegalArgumentException("viewport dimensions must be finite and positive");
        }
        if (!Double.isFinite(blocksPerPixel) || blocksPerPixel <= 0.0) {
            throw new IllegalArgumentException("blocksPerPixel must be finite and positive");
        }

        this.centerX = centerX;
        this.centerY = centerY;
        this.centerZ = centerZ;
        this.yawDeg = normalizeYawDeg(yawDeg);
        this.pitchDeg = clampPitchDeg(pitchDeg);
        this.viewportWidth = viewportWidth;
        this.viewportHeight = viewportHeight;
        this.blocksPerPixel = blocksPerPixel;
        this.pixelsPerBlock = 1.0 / blocksPerPixel;

        final double yawRad = Math.toRadians(this.yawDeg);
        final double pitchRad = Math.toRadians(this.pitchDeg);
        final double sy = Math.sin(yawRad);
        final double cy = Math.cos(yawRad);
        final double sp = Math.sin(pitchRad);
        final double cp = Math.cos(pitchRad);

        this.right = new Vec3(cy, 0.0, -sy);
        this.up = new Vec3(-sy * sp, cp, -cy * sp);
        this.forward = new Vec3(-sy * cp, -sp, -cy * cp);

        this.halfWidthBlocks = viewportWidth * 0.5 * blocksPerPixel;
        this.halfHeightBlocks = viewportHeight * 0.5 * blocksPerPixel;
        // Depth needed to cover every visible point whose vertical coordinate lies in the terrain
        // slab: d = (centerY + cos(pitch) * vy - y) / sin(pitch), for vy in [-hh, hh].
        final double verticalReach = Math.max(
            Math.abs(centerY - DEFAULT_TERRAIN_MIN_Y),
            Math.abs(centerY - DEFAULT_TERRAIN_MAX_Y)
        );
        final double requiredDepth =
            (Math.abs(cp) * this.halfHeightBlocks + verticalReach) / sp * DEPTH_MARGIN_FACTOR;
        this.depthHalfExtent = Math.max(
            MIN_DEPTH_HALF_EXTENT,
            Math.ceil(requiredDepth)
        );
        this.viewProjectionMatrix = buildViewProjectionMatrix();
        this.inverseViewProjectionMatrix = buildInverseViewProjectionMatrix();
    }

    /** Creates a camera; {@code yawDeg} is normalized to {@code [0, 360)} and {@code pitchDeg} clamped. */
    public static FreeOrbitCamera of(
        final double centerX,
        final double centerY,
        final double centerZ,
        final double yawDeg,
        final double pitchDeg,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        return new FreeOrbitCamera(
            centerX, centerY, centerZ, yawDeg, pitchDeg,
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    /** Builds a free-orbit camera from a Lite Mode fixed-45-degree cardinal state. */
    public static FreeOrbitCamera fromLite(
        final double centerX,
        final double centerY,
        final double centerZ,
        final CardinalYaw yaw,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        final CardinalYaw safeYaw = yaw == null ? CardinalYaw.NORTH : yaw;
        return new FreeOrbitCamera(
            centerX, centerY, centerZ,
            safeYaw.screenRotationDegrees(), DEFAULT_PITCH_DEG,
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    /**
     * Converts an existing {@link MapProjection} to an equivalent {@link FreeOrbitCamera}:
     * {@code OBLIQUE_25D} keeps its cardinal yaw at {@code 45°} pitch; {@code WORLD_2D} maps to
     * North-up at {@code 45°} pitch; {@code FREE_ORBIT_3D} returns its own camera.
     */
    public static FreeOrbitCamera fromLite(final MapProjection projection) {
        if (projection == null) {
            throw new IllegalArgumentException("projection must not be null");
        }
        if (projection.mode() == MapProjection.Mode.FREE_ORBIT_3D) {
            return projection.freeOrbitCamera();
        }
        final double yaw = projection.mode() == MapProjection.Mode.OBLIQUE_25D
            ? projection.yaw().screenRotationDegrees()
            : 0.0;
        return new FreeOrbitCamera(
            projection.centerX(), projection.centerY(), projection.centerZ(),
            yaw, DEFAULT_PITCH_DEG,
            projection.viewportWidth(), projection.viewportHeight(), projection.blocksPerPixel()
        );
    }

    /** Normalizes any finite yaw into {@code [0, 360)} (with positive zero for 0). */
    public static double normalizeYawDeg(final double yawDeg) {
        if (!Double.isFinite(yawDeg)) {
            throw new IllegalArgumentException("yawDeg must be finite");
        }
        double y = yawDeg % 360.0;
        if (y < 0.0) {
            y += 360.0;
        }
        if (y >= 360.0 || y == 0.0) {
            y = 0.0;
        }
        return y;
    }

    /** Clamps pitch into {@link #MIN_PITCH_DEG}..{@link #MAX_PITCH_DEG}. */
    public static double clampPitchDeg(final double pitchDeg) {
        if (!Double.isFinite(pitchDeg)) {
            throw new IllegalArgumentException("pitchDeg must be finite");
        }
        return Math.max(MIN_PITCH_DEG, Math.min(MAX_PITCH_DEG, pitchDeg));
    }

    public double centerX() { return centerX; }
    public double centerY() { return centerY; }
    public double centerZ() { return centerZ; }
    /** Normalized clockwise screen rotation offset in {@code [0, 360)} degrees. */
    public double yawDeg() { return yawDeg; }
    /** Elevation angle in degrees, clamped to {@code [15, 89]}. */
    public double pitchDeg() { return pitchDeg; }
    /** World blocks per screen pixel (matches {@link MapProjection#blocksPerPixel()}). */
    public double blocksPerPixel() { return blocksPerPixel; }
    /** Screen pixels per world block ({@code 1 / blocksPerPixel}). */
    public double pixelsPerBlock() { return pixelsPerBlock; }
    /** Alias of {@link #pixelsPerBlock()} (MapProjection terminology). */
    public double pxPerUnit() { return pixelsPerBlock; }
    public double viewportWidth() { return viewportWidth; }
    public double viewportHeight() { return viewportHeight; }

    /** World-space unit vector pointing to screen right. */
    public Vec3 right() { return right; }
    /** World-space unit vector pointing to screen up. */
    public Vec3 up() { return up; }
    /** World-space unit view direction pointing from the viewer into the scene. */
    public Vec3 forward() { return forward; }

    /** Half viewport width in world blocks. */
    public double halfWidthBlocks() { return halfWidthBlocks; }
    /** Half viewport height in world blocks. */
    public double halfHeightBlocks() { return halfHeightBlocks; }

    /**
     * Half extent of this camera's dynamic orthographic depth window around the target plane,
     * in blocks. Always at least {@link #MIN_DEPTH_HALF_EXTENT}.
     */
    public double depthHalfExtent() { return depthHalfExtent; }

    /**
     * Column-major OpenGL view-projection matrix ({@code float[16]}), returning a copy.
     * See the class javadoc for the exact clip-space convention.
     */
    public float[] viewProjectionMatrix() {
        return viewProjectionMatrix.clone();
    }

    /** Copies the 16 column-major view-projection matrix entries into {@code out}. */
    public void viewProjectionMatrix(final float[] out) {
        System.arraycopy(viewProjectionMatrix, 0, out, 0, 16);
    }

    /** Column-major inverse of {@link #viewProjectionMatrix()}, returning a copy. */
    public float[] inverseViewProjectionMatrix() {
        return inverseViewProjectionMatrix.clone();
    }

    /** Copies the 16 column-major inverse matrix entries into {@code out}. */
    public void inverseViewProjectionMatrix(final float[] out) {
        System.arraycopy(inverseViewProjectionMatrix, 0, out, 0, 16);
    }

    private float[] buildViewProjectionMatrix() {
        final double[] m = new double[16];
        final double invHw = 1.0 / halfWidthBlocks;
        final double invHh = 1.0 / halfHeightBlocks;
        final double invD = 1.0 / depthHalfExtent;
        final double cDotRight = centerX * right.x() + centerY * right.y() + centerZ * right.z();
        final double cDotUp = centerX * up.x() + centerY * up.y() + centerZ * up.z();
        final double cDotForward = centerX * forward.x() + centerY * forward.y() + centerZ * forward.z();

        // Column 0
        m[0] = right.x() * invHw;
        m[1] = up.x() * invHh;
        m[2] = forward.x() * invD;
        m[3] = 0.0;
        // Column 1
        m[4] = right.y() * invHw;
        m[5] = up.y() * invHh;
        m[6] = forward.y() * invD;
        m[7] = 0.0;
        // Column 2
        m[8] = right.z() * invHw;
        m[9] = up.z() * invHh;
        m[10] = forward.z() * invD;
        m[11] = 0.0;
        // Column 3 (translation)
        m[12] = -cDotRight * invHw;
        m[13] = -cDotUp * invHh;
        m[14] = -cDotForward * invD;
        m[15] = 1.0;
        return toFloats(m);
    }

    private float[] buildInverseViewProjectionMatrix() {
        final double[] m = new double[16];
        // world = center + right * (X * hw) + up * (Y * hh) + forward * (Z * depthHalfExtent)
        m[0] = right.x() * halfWidthBlocks;
        m[1] = right.y() * halfWidthBlocks;
        m[2] = right.z() * halfWidthBlocks;
        m[3] = 0.0;

        m[4] = up.x() * halfHeightBlocks;
        m[5] = up.y() * halfHeightBlocks;
        m[6] = up.z() * halfHeightBlocks;
        m[7] = 0.0;

        m[8] = forward.x() * depthHalfExtent;
        m[9] = forward.y() * depthHalfExtent;
        m[10] = forward.z() * depthHalfExtent;
        m[11] = 0.0;

        m[12] = centerX;
        m[13] = centerY;
        m[14] = centerZ;
        m[15] = 1.0;
        return toFloats(m);
    }

    private static float[] toFloats(final double[] values) {
        final float[] out = new float[16];
        for (int i = 0; i < 16; i++) {
            out[i] = (float) values[i];
        }
        return out;
    }

    public FreeOrbitCamera withCenter(final double centerX, final double centerY, final double centerZ) {
        return new FreeOrbitCamera(
            centerX, centerY, centerZ, yawDeg, pitchDeg,
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    public FreeOrbitCamera withYawDeg(final double yawDeg) {
        return new FreeOrbitCamera(
            centerX, centerY, centerZ, yawDeg, pitchDeg,
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    public FreeOrbitCamera withPitchDeg(final double pitchDeg) {
        return new FreeOrbitCamera(
            centerX, centerY, centerZ, yawDeg, pitchDeg,
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    public FreeOrbitCamera withBlocksPerPixel(final double blocksPerPixel) {
        return new FreeOrbitCamera(
            centerX, centerY, centerZ, yawDeg, pitchDeg,
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    public FreeOrbitCamera withViewport(final double viewportWidth, final double viewportHeight) {
        return new FreeOrbitCamera(
            centerX, centerY, centerZ, yawDeg, pitchDeg,
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    /**
     * Smooth orbit drag using {@link #DEFAULT_ORBIT_DEGREES_PER_PIXEL}.
     * Positive {@code deltaScreenX} increases yaw (clockwise content rotation, matching
     * {@link CardinalYaw#rotateCW()}); positive {@code deltaScreenY} raises the camera
     * (increases pitch). Yaw wraps continuously and pitch clamps to {@code [15, 89]}.
     */
    public FreeOrbitCamera rotateByScreenDelta(final double deltaScreenX, final double deltaScreenY) {
        return rotateByScreenDelta(deltaScreenX, deltaScreenY, DEFAULT_ORBIT_DEGREES_PER_PIXEL);
    }

    /** {@link #rotateByScreenDelta(double, double)} with an explicit degrees-per-pixel sensitivity. */
    public FreeOrbitCamera rotateByScreenDelta(
        final double deltaScreenX,
        final double deltaScreenY,
        final double degreesPerPixel
    ) {
        if (!Double.isFinite(deltaScreenX) || !Double.isFinite(deltaScreenY)
            || !Double.isFinite(degreesPerPixel)) {
            throw new IllegalArgumentException("rotate deltas must be finite");
        }
        return new FreeOrbitCamera(
            centerX, centerY, centerZ,
            yawDeg + deltaScreenX * degreesPerPixel,
            pitchDeg + deltaScreenY * degreesPerPixel,
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    /**
     * Pans the orbit target along the horizontal ground plane for a screen-space viewport delta
     * (positive {@code deltaScreenX/Y} moves the viewport right/down, so content appears to move
     * left/up by the same pixel delta at the target height). Matches
     * {@link MapProjection#screenPanToWorldDelta(double, double)}. The center Y is preserved.
     */
    public FreeOrbitCamera panByScreenDelta(final double deltaScreenX, final double deltaScreenY) {
        if (!Double.isFinite(deltaScreenX) || !Double.isFinite(deltaScreenY)) {
            throw new IllegalArgumentException("pan deltas must be finite");
        }
        final Vec3 delta = panDeltaOnGround(deltaScreenX, deltaScreenY);
        return new FreeOrbitCamera(
            centerX + delta.x(), centerY, centerZ + delta.z(),
            yawDeg, pitchDeg, viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    /**
     * World-space horizontal delta applied to the camera center by
     * {@link #panByScreenDelta(double, double)} (Y component is always 0).
     */
    public Vec3 panDeltaOnGround(final double deltaScreenX, final double deltaScreenY) {
        if (!Double.isFinite(deltaScreenX) || !Double.isFinite(deltaScreenY)) {
            throw new IllegalArgumentException("pan deltas must be finite");
        }
        final double sinPitch = -forward.y();
        // right = (c, 0, -s); horizontal forward direction h = (-s, 0, -c)
        final double hx = right.z();
        final double hz = -right.x();
        final double rightAmount = deltaScreenX * blocksPerPixel;
        final double forwardAmount = -deltaScreenY * blocksPerPixel / sinPitch;
        return new Vec3(
            right.x() * rightAmount + hx * forwardAmount,
            0.0,
            right.z() * rightAmount + hz * forwardAmount
        );
    }

    /**
     * Cursor-anchored orthographic zoom: returns a camera at {@code newBlocksPerPixel} whose
     * center is shifted in the view plane so every world point on the cursor ray through
     * {@code (screenX, screenY)} remains under the same screen pixel. Yaw, pitch and viewport
     * are unchanged; the target stays at depth 0 relative to the new camera.
     */
    public FreeOrbitCamera zoomAtScreenPoint(
        final double screenX,
        final double screenY,
        final double newBlocksPerPixel
    ) {
        if (!Double.isFinite(screenX) || !Double.isFinite(screenY)) {
            throw new IllegalArgumentException("screen point must be finite");
        }
        if (!Double.isFinite(newBlocksPerPixel) || newBlocksPerPixel <= 0.0) {
            throw new IllegalArgumentException("newBlocksPerPixel must be finite and positive");
        }
        final double deltaBpp = blocksPerPixel - newBlocksPerPixel;
        final double vx = (screenX - viewportWidth * 0.5) * deltaBpp;
        final double vy = (viewportHeight * 0.5 - screenY) * deltaBpp;
        final double nx = centerX + right.x() * vx + up.x() * vy;
        final double ny = centerY + right.y() * vx + up.y() * vy;
        final double nz = centerZ + right.z() * vx + up.z() * vy;
        return new FreeOrbitCamera(
            nx, ny, nz, yawDeg, pitchDeg, viewportWidth, viewportHeight, newBlocksPerPixel
        );
    }

    /** Nearest {@link CardinalYaw} for Lite Mode switching. */
    public CardinalYaw toCardinalYaw() {
        final int index = (int) Math.floor((yawDeg + 45.0) / 90.0) & 3;
        return CardinalYaw.values()[index];
    }

    /**
     * Converts this state back to the equivalent Lite Mode {@link MapProjection}: nearest
     * cardinal yaw, {@code 45°} pitch, same center / viewport / zoom.
     */
    public MapProjection toLiteProjection() {
        return MapProjection.oblique25d(
            centerX, centerY, centerZ, toCardinalYaw(),
            viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    @Override
    public String toString() {
        return "FreeOrbitCamera[center=(" + centerX + ", " + centerY + ", " + centerZ
            + "), yawDeg=" + yawDeg + ", pitchDeg=" + pitchDeg
            + ", blocksPerPixel=" + blocksPerPixel
            + ", viewport=" + viewportWidth + "x" + viewportHeight + "]";
    }
}
