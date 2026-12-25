package cn.net.rms.confluxmap.core.oblique;

/**
 * Pure-Java orthographic light-space matrix math for Full Mode 3D shadow mapping (Wave A / W1).
 *
 * <p>Given world-space bounds (either a {@link FreeOrbitProjection.WorldBounds} or a flat
 * {@code [minX, maxX, minY, maxY, minZ, maxZ]} array), a normalized sun/moon direction vector
 * pointing toward the light, and the square shadow map resolution, computes a tight
 * column-major OpenGL {@code float[16]} light view-projection matrix mapping the bounds into
 * clip space {@code [-1, 1]^3}.
 *
 * <p>Texel snapping: the light-space X/Y orthographic center (and the depth center) are
 * rounded to whole shadow-map texels so sub-texel camera pans reuse the exact same projection
 * matrix instead of sliding the shadow texel grid across the world (preventing shadow
 * swimming). A small one-texel margin is included so snapped bounds always remain fully inside
 * {@code [-1, 1]^3}.
 *
 * <p>Depth convention matches OpenGL's default orthographic mapping: {@code ndcZ = -1} at the
 * near plane (closest to the light) and {@code +1} at the far plane. The matrix is stored
 * column-major ({@code m[col * 4 + row]}), matching {@link FreeOrbitCamera#viewProjectionMatrix()}.
 */
public final class ObliqueShadowMath {
    /** Minimum accepted shadow map edge length in texels. */
    public static final int MIN_SHADOW_MAP_SIZE = 2;
    /** Guard half extent (blocks) so degenerate flat bounds never produce a zero denominator. */
    private static final double MIN_HALF_EXTENT = 1e-3;

    private ObliqueShadowMath() {
    }

    // ------------------------------------------------------------------------------------
    // Matrix computation — WorldBounds overloads
    // ------------------------------------------------------------------------------------

    /**
     * Computes the column-major OpenGL light view-projection matrix for {@code bounds} lit by a
     * light in direction {@code (sunX, sunY, sunZ)} (pointing toward the light; need not be
     * pre-normalized) with a square shadow map of {@code shadowMapSize} texels per side.
     */
    public static float[] computeLightViewProj(
        final FreeOrbitProjection.WorldBounds bounds,
        final float sunX,
        final float sunY,
        final float sunZ,
        final int shadowMapSize
    ) {
        if (bounds == null) {
            throw new IllegalArgumentException("bounds must not be null");
        }
        return computeLightViewProj(
            bounds.minX(), bounds.maxX(),
            bounds.minY(), bounds.maxY(),
            bounds.minZ(), bounds.maxZ(),
            sunX, sunY, sunZ, shadowMapSize
        );
    }

    /** {@link #computeLightViewProj(FreeOrbitProjection.WorldBounds, float, float, float, int)} with a {@code double[3]} direction. */
    public static float[] computeLightViewProj(
        final FreeOrbitProjection.WorldBounds bounds,
        final double[] sunDir,
        final int shadowMapSize
    ) {
        if (sunDir == null || sunDir.length < 3) {
            throw new IllegalArgumentException("sunDir must have at least 3 elements");
        }
        if (bounds == null) {
            throw new IllegalArgumentException("bounds must not be null");
        }
        return computeLightViewProj(
            bounds.minX(), bounds.maxX(),
            bounds.minY(), bounds.maxY(),
            bounds.minZ(), bounds.maxZ(),
            (float) sunDir[0], (float) sunDir[1], (float) sunDir[2], shadowMapSize
        );
    }

    // ------------------------------------------------------------------------------------
    // Matrix computation — array / scalar overloads
    // ------------------------------------------------------------------------------------

    /**
     * Flat-array overload: {@code boundsMinMax} is
     * {@code [minX, maxX, minY, maxY, minZ, maxZ]} in world blocks.
     */
    public static float[] computeLightViewProj(
        final double[] boundsMinMax,
        final float sunX,
        final float sunY,
        final float sunZ,
        final int shadowMapSize
    ) {
        final FreeOrbitProjection.WorldBounds bounds = FreeOrbitProjection.WorldBounds.of(boundsMinMax);
        return computeLightViewProj(bounds, sunX, sunY, sunZ, shadowMapSize);
    }

    /** Flat-array bounds and {@code double[3]} light direction. */
    public static float[] computeLightViewProj(
        final double[] boundsMinMax,
        final double[] sunDir,
        final int shadowMapSize
    ) {
        final FreeOrbitProjection.WorldBounds bounds = FreeOrbitProjection.WorldBounds.of(boundsMinMax);
        return computeLightViewProj(bounds, sunDir, shadowMapSize);
    }

    /**
     * Scalar overload with explicit {@code minX, maxX, minY, maxY, minZ, maxZ} extents. Returns a
     * column-major {@code float[16]} matrix mapping every corner of the AABB to
     * {@code [-1, 1]^3} in light clip space.
     */
    public static float[] computeLightViewProj(
        final double minX,
        final double maxX,
        final double minY,
        final double maxY,
        final double minZ,
        final double maxZ,
        final float sunX,
        final float sunY,
        final float sunZ,
        final int shadowMapSize
    ) {
        if (shadowMapSize < MIN_SHADOW_MAP_SIZE) {
            throw new IllegalArgumentException(
                "shadowMapSize must be >= " + MIN_SHADOW_MAP_SIZE + ": " + shadowMapSize
            );
        }
        final FreeOrbitProjection.WorldBounds bounds =
            new FreeOrbitProjection.WorldBounds(minX, maxX, minY, maxY, minZ, maxZ);

        final double lx = sunX;
        final double ly = sunY;
        final double lz = sunZ;
        if (!Double.isFinite(lx) || !Double.isFinite(ly) || !Double.isFinite(lz)) {
            throw new IllegalArgumentException("sun direction must be finite");
        }
        final double sunLenSq = lx * lx + ly * ly + lz * lz;
        if (!(sunLenSq > 1e-12)) {
            throw new IllegalArgumentException("sun direction must be non-zero");
        }
        final double invSunLen = 1.0 / Math.sqrt(sunLenSq);
        // Unit vector pointing toward the light.
        final double ldx = lx * invSunLen;
        final double ldy = ly * invSunLen;
        final double ldz = lz * invSunLen;

        // Light "forward" travels from the light into the scene, i.e. opposite the sun dir.
        final double fx = -ldx;
        final double fy = -ldy;
        final double fz = -ldz;

        // Build a stable orthonormal basis (right, up, forward). Avoid the degenerate case where
        // the light points straight along the default world up axis.
        final double refX;
        final double refY;
        final double refZ;
        if (Math.abs(fy) > 0.999) {
            refX = 0.0;
            refY = 0.0;
            refZ = 1.0;
        } else {
            refX = 0.0;
            refY = 1.0;
            refZ = 0.0;
        }
        // right = normalize(forward x referenceUp)
        double rx = fy * refZ - fz * refY;
        double ry = fz * refX - fx * refZ;
        double rz = fx * refY - fy * refX;
        final double rLen = Math.sqrt(rx * rx + ry * ry + rz * rz);
        if (!(rLen > 1e-9)) {
            // Extremely defensive fallback (should be unreachable given the up selection above).
            rx = 1.0;
            ry = 0.0;
            rz = 0.0;
        } else {
            rx /= rLen;
            ry /= rLen;
            rz /= rLen;
        }
        // up = right x forward
        final double ux = ry * fz - rz * fy;
        final double uy = rz * fx - rx * fz;
        final double uz = rx * fy - ry * fx;
        // (r, u, f) is orthonormal; re-normalize u defensively to absorb floating-point drift.
        final double uLen = Math.sqrt(ux * ux + uy * uy + uz * uz);
        final double nux = uLen > 1e-9 ? ux / uLen : 0.0;
        final double nuy = uLen > 1e-9 ? uy / uLen : 1.0;
        final double nuz = uLen > 1e-9 ? uz / uLen : 0.0;

        // Project the 8 AABB corners into light space (x = right·p, y = up·p, z = forward·p).
        double minLx = Double.POSITIVE_INFINITY;
        double maxLx = Double.NEGATIVE_INFINITY;
        double minLy = Double.POSITIVE_INFINITY;
        double maxLy = Double.NEGATIVE_INFINITY;
        double minLz = Double.POSITIVE_INFINITY;
        double maxLz = Double.NEGATIVE_INFINITY;
        for (int ci = 0; ci < 8; ci++) {
            final double px = ((ci & 1) == 0) ? bounds.minX() : bounds.maxX();
            final double py = ((ci & 2) == 0) ? bounds.minY() : bounds.maxY();
            final double pz = ((ci & 4) == 0) ? bounds.minZ() : bounds.maxZ();
            final double lxs = rx * px + ry * py + rz * pz;
            final double lys = nux * px + nuy * py + nuz * pz;
            final double lzs = fx * px + fy * py + fz * pz;
            if (lxs < minLx) minLx = lxs;
            if (lxs > maxLx) maxLx = lxs;
            if (lys < minLy) minLy = lys;
            if (lys > maxLy) maxLy = lys;
            if (lzs < minLz) minLz = lzs;
            if (lzs > maxLz) maxLz = lzs;
        }

        final double centerX = (minLx + maxLx) * 0.5;
        final double centerY = (minLy + maxLy) * 0.5;
        final double centerZ = (minLz + maxLz) * 0.5;
        final double halfX = (maxLx - minLx) * 0.5;
        final double halfY = (maxLy - minLy) * 0.5;
        final double halfZ = (maxLz - minLz) * 0.5;

        // Square XY frustum sized from the larger axis, padded by one texel so snapping can
        // never push a corner outside [-1, 1]. For N texels: half = raw * (1 + 2/N) gives
        // texel = 2*half/N = (2*raw/N)*(1 + 2/N), whose half is < 2*raw/N for N >= 2.
        final double rawHalfXY = Math.max(Math.max(halfX, halfY), MIN_HALF_EXTENT);
        final double paddedHalfXY = rawHalfXY * (1.0 + 2.0 / shadowMapSize);
        final double texelXY = 2.0 * paddedHalfXY / shadowMapSize;
        final double snappedCenterX = Math.rint(centerX / texelXY) * texelXY;
        final double snappedCenterY = Math.rint(centerY / texelXY) * texelXY;

        // Depth range: also snap the center to a depth texel so small pans keep the full matrix
        // bit-stable. Expand by a tiny epsilon to absorb rounding at the padding boundary.
        final double rawHalfZ = Math.max(halfZ, MIN_HALF_EXTENT);
        final double paddedHalfZ = rawHalfZ * (1.0 + 2.0 / shadowMapSize) + 1e-6;
        final double texelZ = 2.0 * paddedHalfZ / shadowMapSize;
        final double snappedCenterZ = Math.rint(centerZ / texelZ) * texelZ;

        final double invHalfXY = 1.0 / paddedHalfXY;
        final double invHalfZ = 1.0 / paddedHalfZ;
        final double tx = -snappedCenterX * invHalfXY;
        final double ty = -snappedCenterY * invHalfXY;
        final double tz = -snappedCenterZ * invHalfZ;

        // Column-major matrix M = ortho * lightView.
        // ndcX = (r·p - snappedCenterX) / paddedHalfXY
        // ndcY = (u·p - snappedCenterY) / paddedHalfXY
        // ndcZ = (f·p - snappedCenterZ) / paddedHalfZ
        final float[] m = new float[16];
        // Column 0
        m[0] = (float) (rx * invHalfXY);
        m[1] = (float) (nux * invHalfXY);
        m[2] = (float) (fx * invHalfZ);
        m[3] = 0.0f;
        // Column 1
        m[4] = (float) (ry * invHalfXY);
        m[5] = (float) (nuy * invHalfXY);
        m[6] = (float) (fy * invHalfZ);
        m[7] = 0.0f;
        // Column 2
        m[8] = (float) (rz * invHalfXY);
        m[9] = (float) (nuz * invHalfXY);
        m[10] = (float) (fz * invHalfZ);
        m[11] = 0.0f;
        // Column 3 (translation)
        m[12] = (float) tx;
        m[13] = (float) ty;
        m[14] = (float) tz;
        m[15] = 1.0f;
        return m;
    }

    // ------------------------------------------------------------------------------------
    // Aliases matching the contract's lightViewProj naming
    // ------------------------------------------------------------------------------------

    /** Alias of {@link #computeLightViewProj(FreeOrbitProjection.WorldBounds, float, float, float, int)}. */
    public static float[] lightViewProj(
        final FreeOrbitProjection.WorldBounds bounds,
        final float sunX,
        final float sunY,
        final float sunZ,
        final int shadowMapSize
    ) {
        return computeLightViewProj(bounds, sunX, sunY, sunZ, shadowMapSize);
    }

    /** Alias of {@link #computeLightViewProj(double[], float, float, float, int)}. */
    public static float[] lightViewProj(
        final double[] boundsMinMax,
        final float sunX,
        final float sunY,
        final float sunZ,
        final int shadowMapSize
    ) {
        return computeLightViewProj(boundsMinMax, sunX, sunY, sunZ, shadowMapSize);
    }

    /** Alias of the scalar {@link #computeLightViewProj(double, double, double, double, double, double, float, float, float, int)}. */
    public static float[] lightViewProj(
        final double minX,
        final double maxX,
        final double minY,
        final double maxY,
        final double minZ,
        final double maxZ,
        final float sunX,
        final float sunY,
        final float sunZ,
        final int shadowMapSize
    ) {
        return computeLightViewProj(
            minX, maxX, minY, maxY, minZ, maxZ, sunX, sunY, sunZ, shadowMapSize
        );
    }

    /**
     * Computes a yaw- and pan-invariant orthographic light view-projection matrix centered on the
     * camera's visible screen focus using a quantized isotropic bounding sphere.
     *
     * <p>Unlike fitting an axis-aligned world frustum AABB (whose projected light-space width
     * stretches to 10,000+ blocks at low pitch and rescales continuously during yaw rotation,
     * causing severe shadow swimming and 5-block texels), an isotropic bounding sphere around the
     * visible ground focus with quantized radius keeps {@code paddedHalfXY} and {@code paddedHalfZ}
     * bit-constant across 360-degree yaw rotation and panning while preserving sub-block texel
     * sharpness. Writes the world-block light depth span ({@code 2 * paddedHalfZ}) into
     * {@code outDepthSpan[0]} when non-null so callers can derive a world-unit shadow bias free of
     * Peter-Panning.
     */
    public static float[] computeStableSceneShadowMatrix(
        final FreeOrbitCamera camera,
        final double terrainMinY,
        final double terrainMaxY,
        final float sunX,
        final float sunY,
        final float sunZ,
        final int shadowMapSize,
        final float[] outDepthSpan
    ) {
        if (camera == null) {
            throw new IllegalArgumentException("camera must not be null");
        }
        if (shadowMapSize < MIN_SHADOW_MAP_SIZE) {
            throw new IllegalArgumentException(
                "shadowMapSize must be >= " + MIN_SHADOW_MAP_SIZE + ": " + shadowMapSize
            );
        }
        final double loY = Math.min(terrainMinY, terrainMaxY);
        final double hiY = Math.max(terrainMinY, terrainMaxY);
        final double midY = (loY + hiY) * 0.5;
        final double halfVert = Math.max(16.0, (hiY - loY) * 0.5);

        // Screen-center ray already passes through (centerX, centerY, centerZ); shift horizontally
        // along the view ray onto y = clampedRefY so the shadow sphere tracks the visible ground.
        final double clampedRefY = Math.max(loY, Math.min(hiY, camera.centerY()));
        final FreeOrbitCamera.Vec3 fwd = camera.forward();
        final double tFocus = fwd.y() < -1e-4 ? (clampedRefY - camera.centerY()) / fwd.y() : 0.0;
        final double focusX = camera.centerX() + fwd.x() * tFocus;
        final double focusZ = camera.centerZ() + fwd.z() * tFocus;

        // Quantized horizontal shadow radius: covers all 4 screen corners even at low pitch (15-25°)
        // and stays constant across continuous yaw rotation and minor pitch adjustments.
        final double pitchRad = Math.toRadians(camera.pitchDeg());
        final double sinPitch = Math.max(0.25, Math.sin(pitchRad));
        final double cotPitch = Math.cos(pitchRad) / sinPitch;
        final double reliefDrift = Math.min(halfVert, Math.max(Math.abs(hiY - clampedRefY), Math.abs(clampedRefY - loY))) * cotPitch * 0.35;
        final double rawHoriz = (Math.hypot(
            camera.halfWidthBlocks(),
            camera.halfHeightBlocks() / sinPitch
        ) + reliefDrift) * 1.18;
        final double clampedHoriz = Math.max(48.0, Math.min(2048.0, rawHoriz));
        // Quantize to quarter-octave steps (2^(k/4)) so radius only steps on meaningful zoom jumps.
        final double quarterOctave = Math.ceil(Math.log(clampedHoriz) / Math.log(2.0) * 4.0) / 4.0;
        final double quantizedHoriz = Math.pow(2.0, quarterOctave);
        final double sphereRadius = Math.max(MIN_HALF_EXTENT, Math.hypot(quantizedHoriz, halfVert));

        final double lx = sunX;
        final double ly = sunY;
        final double lz = sunZ;
        if (!Double.isFinite(lx) || !Double.isFinite(ly) || !Double.isFinite(lz)) {
            throw new IllegalArgumentException("sun direction must be finite");
        }
        final double sunLenSq = lx * lx + ly * ly + lz * lz;
        if (!(sunLenSq > 1e-12)) {
            throw new IllegalArgumentException("sun direction must be non-zero");
        }
        final double invSunLen = 1.0 / Math.sqrt(sunLenSq);
        final double fx = -lx * invSunLen;
        final double fy = -ly * invSunLen;
        final double fz = -lz * invSunLen;

        final double refX = 0.0;
        final double refY = Math.abs(fy) > 0.999 ? 0.0 : 1.0;
        final double refZ = Math.abs(fy) > 0.999 ? 1.0 : 0.0;
        double rx = fy * refZ - fz * refY;
        double ry = fz * refX - fx * refZ;
        double rz = fx * refY - fy * refX;
        final double rLen = Math.sqrt(rx * rx + ry * ry + rz * rz);
        if (rLen > 1e-9) {
            rx /= rLen;
            ry /= rLen;
            rz /= rLen;
        } else {
            rx = 1.0;
            ry = 0.0;
            rz = 0.0;
        }
        final double ux = ry * fz - rz * fy;
        final double uy = rz * fx - rx * fz;
        final double uz = rx * fy - ry * fx;
        final double uLen = Math.sqrt(ux * ux + uy * uy + uz * uz);
        final double nux = uLen > 1e-9 ? ux / uLen : 0.0;
        final double nuy = uLen > 1e-9 ? uy / uLen : 1.0;
        final double nuz = uLen > 1e-9 ? uz / uLen : 0.0;

        // Center vertically on the visible ground focus (clampedRefY) rather than midY so ground
        // corners stay symmetrically inside the light frustum even when centerY != (loY+hiY)/2.
        final double centerLx = rx * focusX + ry * clampedRefY + rz * focusZ;
        final double centerLy = nux * focusX + nuy * clampedRefY + nuz * focusZ;
        final double centerLz = fx * focusX + fy * clampedRefY + fz * focusZ;

        final double paddedHalfXY = sphereRadius * (1.0 + 2.0 / shadowMapSize);
        final double texelXY = 2.0 * paddedHalfXY / shadowMapSize;
        final double snappedCenterX = Math.rint(centerLx / texelXY) * texelXY;
        final double snappedCenterY = Math.rint(centerLy / texelXY) * texelXY;

        // Extra upstream caster depth so tall mountains/towers just outside the view toward the sun
        // still cast shadows into the viewport without clipping at the light near plane.
        final double paddedHalfZ = (sphereRadius + halfVert) * (1.0 + 2.0 / shadowMapSize) + 1e-6;
        final double texelZ = 2.0 * paddedHalfZ / shadowMapSize;
        final double snappedCenterZ = Math.rint(centerLz / texelZ) * texelZ;

        if (outDepthSpan != null && outDepthSpan.length > 0) {
            outDepthSpan[0] = (float) (2.0 * paddedHalfZ);
        }

        final double invHalfXY = 1.0 / paddedHalfXY;
        final double invHalfZ = 1.0 / paddedHalfZ;
        final float[] m = new float[16];
        m[0] = (float) (rx * invHalfXY);
        m[1] = (float) (nux * invHalfXY);
        m[2] = (float) (fx * invHalfZ);
        m[3] = 0.0f;
        m[4] = (float) (ry * invHalfXY);
        m[5] = (float) (nuy * invHalfXY);
        m[6] = (float) (fy * invHalfZ);
        m[7] = 0.0f;
        m[8] = (float) (rz * invHalfXY);
        m[9] = (float) (nuz * invHalfXY);
        m[10] = (float) (fz * invHalfZ);
        m[11] = 0.0f;
        m[12] = (float) (-snappedCenterX * invHalfXY);
        m[13] = (float) (-snappedCenterY * invHalfXY);
        m[14] = (float) (-snappedCenterZ * invHalfZ);
        m[15] = 1.0f;
        return m;
    }

    /**
     * World-unit-scaled shadow depth bias in {@code [0..1]} light texture depth for a light depth
     * span of {@code lightDepthSpanBlocks}. Targets ~0.38 world blocks of bias so 1-block steps
     * and trees cast crisp contact shadows with neither acne nor multi-block Peter-Panning.
     */
    public static float shadowBiasForDepthSpan(final float lightDepthSpanBlocks) {
        if (!(lightDepthSpanBlocks > 1.0f)) {
            return 0.001f;
        }
        return Math.max(0.00008f, Math.min(0.0022f, 0.38f / lightDepthSpanBlocks));
    }

    /**
     * Transforms the 8 corners of {@code bounds} by {@code lightViewProj} and returns the
     * maximum absolute NDC coordinate found. Useful for verification that the matrix tightly
     * covers the bounds inside {@code [-1, 1]^3}.
     */
    public static double maxAbsNdc(
        final float[] lightViewProj,
        final FreeOrbitProjection.WorldBounds bounds
    ) {
        if (lightViewProj == null || lightViewProj.length < 16) {
            throw new IllegalArgumentException("lightViewProj must have 16 elements");
        }
        if (bounds == null) {
            throw new IllegalArgumentException("bounds must not be null");
        }
        double maxAbs = 0.0;
        for (int ci = 0; ci < 8; ci++) {
            final double px = ((ci & 1) == 0) ? bounds.minX() : bounds.maxX();
            final double py = ((ci & 2) == 0) ? bounds.minY() : bounds.maxY();
            final double pz = ((ci & 4) == 0) ? bounds.minZ() : bounds.maxZ();
            final double ndcX = lightViewProj[0] * px + lightViewProj[4] * py
                + lightViewProj[8] * pz + lightViewProj[12];
            final double ndcY = lightViewProj[1] * px + lightViewProj[5] * py
                + lightViewProj[9] * pz + lightViewProj[13];
            final double ndcZ = lightViewProj[2] * px + lightViewProj[6] * py
                + lightViewProj[10] * pz + lightViewProj[14];
            maxAbs = Math.max(maxAbs, Math.abs(ndcX));
            maxAbs = Math.max(maxAbs, Math.abs(ndcY));
            maxAbs = Math.max(maxAbs, Math.abs(ndcZ));
        }
        return maxAbs;
    }
}
