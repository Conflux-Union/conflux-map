package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.ShellShapeGeometry;

/**
 * Single source of truth for 2.5D Lite Mode fixed-45-degree oblique projection, inverse
 * visibility bounds, and exact geometry-consistent {@link #pickBlock} ray picking (Section 5.2).
 *
 * <p>Projection:
 * <pre>
 *   u = rx
 *   v = (rz - y) * verticalScale
 *   depth = rz + y   (strictly increasing toward the camera along every pixel ray)
 * </pre>
 * Supports both exact {@link #SQRT2_OVER_2} ({@code sqrt(2)/2 ≈ 0.7071}) and
 * {@link #STEP3_SCALE} ({@code 0.75}, exact 3 px/block at LOD 0) for Step 1 visual comparison.
 */
public final class ObliqueProjection {
    public static final float SQRT2_OVER_2 = (float) (Math.sqrt(2.0) * 0.5);
    public static final float STEP3_SCALE = 0.75f;

    private final CardinalYaw yaw;
    private final float verticalScale;
    private final float invVerticalScale;

    public ObliqueProjection(final CardinalYaw yaw, final float verticalScale) {
        if (!Float.isFinite(verticalScale) || verticalScale <= 0.0f) {
            throw new IllegalArgumentException("verticalScale must be finite and > 0");
        }
        this.yaw = yaw;
        this.verticalScale = verticalScale;
        this.invVerticalScale = 1.0f / verticalScale;
    }

    public static ObliqueProjection exact45(final CardinalYaw yaw) {
        return new ObliqueProjection(yaw, SQRT2_OVER_2);
    }

    public static ObliqueProjection step3(final CardinalYaw yaw) {
        return new ObliqueProjection(yaw, STEP3_SCALE);
    }

    /** 0.2.0 Lite Mode locked default vertical scale (0.75 = exact 3 px/block at LOD 0). */
    public static ObliqueProjection liteDefault(final CardinalYaw yaw) {
        return step3(yaw);
    }

    public CardinalYaw yaw() { return yaw; }
    public float verticalScale() { return verticalScale; }
    public float invVerticalScale() { return invVerticalScale; }

    public float projectU(final float wx, final float wz) {
        return yaw.worldToRx(wx, wz);
    }

    public float projectV(final float wx, final float wy, final float wz) {
        return (yaw.worldToRz(wx, wz) - wy) * verticalScale;
    }

    public float depth(final float wx, final float wy, final float wz) {
        return yaw.worldToRz(wx, wz) + wy;
    }

    /** Result of {@link #pickBlock}: exact block coordinates, hit world point, and primitive type. */
    public record PickHit(
        int blockX,
        int blockY,
        int blockZ,
        int nodeIndex,
        ShellShape shape,
        double hitX,
        double hitY,
        double hitZ,
        boolean hitQuad
    ) {
    }

    /**
     * Exact ray-cast picking at oblique plane coordinates {@code (u, v)} consuming the same
     * {@link ShellShapeGeometry} ({@link ShellShapeGeometry.SubBox} + double-sided cutout
     * {@link ShellShapeGeometry.Quad}) as the rasterizer.
     */
    public PickHit pickBlock(
        final float u,
        final float v,
        final ObliqueColumnSource view
    ) {
        return pickBlock((double) u, (double) v, view);
    }

    /**
     * Double-precision ray-cast picking at oblique plane coordinates {@code (u, v)}, safe up to
     * the ±30M world border by evaluating ray-geometry intersections in local {@code [0..1]}
     * block coordinates.
     *
     * <p>The orthographic viewing ray at {@code (u, v)} satisfies {@code rx = u} and
     * {@code rz - y = v / verticalScale}. Starting from a high camera anchor {@code yStart},
     * the ray marches along {@code (drx = 0, dy = -1, drz = -1)}.
     */
    public PickHit pickBlock(
        final double u,
        final double v,
        final ObliqueColumnSource view
    ) {
        final double vOverS = v / (double) verticalScale;
        final int yMinGlobal = Math.max(-64, view.globalMinY());
        final int yMaxGlobal = Math.min(384, Math.max(yMinGlobal + 1, view.globalMaxY()));
        final double rzMin = vOverS + yMinGlobal - 1.0;
        final double rzMax = vOverS + yMaxGlobal + 1.0;

        // Ray origin far above scene in view-space, transformed into world-space in double precision
        final double rayStartY = yMaxGlobal + 32.0;
        final double rayStartRz = vOverS + rayStartY;
        final double ox = yaw.viewToWorldX(u, rayStartRz);
        final double oy = rayStartY;
        final double oz = yaw.viewToWorldZ(u, rayStartRz);
        // Ray direction toward scene: drx = 0, dy = -1, drz = -1
        final float dx = yaw.viewToWorldX(0.0f, -1.0f);
        final float dy = -1.0f;
        final float dz = yaw.viewToWorldZ(0.0f, -1.0f);

        final int minRzBlock = (int) Math.floor(rzMin);
        final int maxRzBlock = (int) Math.floor(rzMax);

        float bestT = Float.POSITIVE_INFINITY;
        PickHit bestHit = null;

        final int[] chunkBounds = new int[2];
        // Iterate from closest (highest rz) to farthest (lowest rz) for fast early exit
        int prevCx = Integer.MIN_VALUE;
        int prevCz = Integer.MIN_VALUE;
        boolean prevChunkValid = false;
        int prevChunkMinY = 0;
        int prevChunkMaxY = 0;
        ChunkShell prevShell = null;

        for (int rz = maxRzBlock; rz >= minRzBlock; rz--) {
            // World block corresponding to continuous point (u, rz + 0.5)
            final int wx = (int) Math.floor(yaw.viewToWorldX(u, rz + 0.5));
            final int wz = (int) Math.floor(yaw.viewToWorldZ(u, rz + 0.5));
            final int cx = wx >> 4;
            final int cz = wz >> 4;
            if (cx != prevCx || cz != prevCz) {
                prevCx = cx;
                prevCz = cz;
                prevChunkValid = view.chunkYBounds(cx, cz, chunkBounds);
                prevShell = prevChunkValid ? view.getShell(cx, cz) : null;
                prevChunkMinY = prevShell != null
                    ? chunkBounds[0]
                    : chunkBounds[0] - ObliqueTileRasterizer.MAX_K1_SKIRT_DEPTH;
                prevChunkMaxY = chunkBounds[1];
            }
            if (!prevChunkValid) continue;

            // At this rz column, ray Y spans [rz - vOverS, rz + 1 - vOverS] (subtract in double first)
            final float rayYLow = (float) (rz - vOverS);
            final float rayYHigh = (float) ((rz + 1.0) - vOverS);
            if (rayYHigh < prevChunkMinY || rayYLow > prevChunkMaxY + 1.0f) {
                continue;
            }
            // Early exit: if even the highest possible hit in this column is farther than bestT
            final float earliestT = (float) rayStartY - Math.min(rayYHigh, prevChunkMaxY + 1.0f);
            if (earliestT > bestT) {
                break;
            }

            // Local ray origin relative to block (wx, 0, wz) keeps float intersection exact at ±30M
            final float lox = (float) (ox - wx);
            final float loy = (float) oy;
            final float loz = (float) (oz - wz);

            final ChunkShell shell = prevShell;
            if (shell != null) {
                final int lx = wx & 15;
                final int lz = wz & 15;
                final int colIdx = (lz << 4) | lx;
                final int start = shell.columnStart(colIdx);
                final int end = shell.columnEnd(colIdx);
                for (int i = start; i < end; i++) {
                    final int nTop = shell.nodeYTop(i);
                    final int nBot = shell.nodeYBottom(i);
                    if (nTop + 1.0f < rayYLow - 0.1f || nBot > rayYHigh + 0.1f) {
                        continue;
                    }
                    final byte sId = shell.nodeShapeId(i);
                    final byte flags = shell.nodeFlags(i);
                    // Zero-allocation fast path for common FULL_CUBE (non-waterlogged)
                    if (sId == 0 && (flags & ChunkShell.FLAG_WATERLOGGED) == 0) {
                        final float t = rayAabb(lox, loy, loz, dx, dy, dz, 0.0f, nBot, 0.0f, 1.0f, nTop + 1.0f, 1.0f);
                        if (t < bestT) {
                            bestT = t;
                            final double hx = ox + (double) t * dx;
                            final double hy = oy + (double) t * dy;
                            final double hz = oz + (double) t * dz;
                            final int hitY = Math.max(nBot, Math.min(nTop, (int) Math.floor(hy - 1e-4)));
                            bestHit = new PickHit(wx, hitY, wz, i, ShellShape.FULL_CUBE, hx, hy, hz, false);
                        }
                        continue;
                    }
                    final ShellShape shape = ShellShape.byId(sId & 0xFF);
                    final ShellShapeGeometry.ShapeGeometry geom = ShellShapeGeometry.expand(
                        shape, shell.nodeMeta(i),
                        0, nBot, nTop, 0,
                        shell.nodeTopArgb(i), shell.nodeSideArgb(i),
                        flags, shell.chunkWaterArgb()
                    );
                    for (final ShellShapeGeometry.SubBox box : geom.boxes()) {
                        final float t = box.rayIntersect(lox, loy, loz, dx, dy, dz);
                        if (t < bestT) {
                            bestT = t;
                            final double hx = ox + (double) t * dx;
                            final double hy = oy + (double) t * dy;
                            final double hz = oz + (double) t * dz;
                            final int hitY = Math.max(nBot, Math.min(nTop, (int) Math.floor(hy - 1e-4)));
                            bestHit = new PickHit(wx, hitY, wz, i, shape, hx, hy, hz, false);
                        }
                    }
                    for (final ShellShapeGeometry.Quad quad : geom.quads()) {
                        final float t = quad.rayIntersect(lox, loy, loz, dx, dy, dz);
                        if (t < bestT) {
                            bestT = t;
                            final double hx = ox + (double) t * dx;
                            final double hy = oy + (double) t * dy;
                            final double hz = oz + (double) t * dz;
                            bestHit = new PickHit(wx, nTop, wz, i, shape, hx, hy, hz, true);
                        }
                    }
                }
            } else {
                // K=1 or predicted column
                final CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                if (!col.valid() || col.voidColumn()) continue;
                final int sy = col.surfaceY();
                final float boxTop = sy + (col.water() ? 14.0f / 16.0f : 1.0f);
                final float boxBot = sy - 32.0f;
                if (boxTop < rayYLow - 0.1f || boxBot > rayYHigh + 0.1f) {
                    continue;
                }
                final float t = rayAabb(lox, loy, loz, dx, dy, dz, 0.0f, boxBot, 0.0f, 1.0f, boxTop, 1.0f);
                if (t < bestT) {
                    bestT = t;
                    final double hx = ox + (double) t * dx;
                    final double hy = oy + (double) t * dy;
                    final double hz = oz + (double) t * dz;
                    bestHit = new PickHit(
                        wx, Math.min(sy, (int) Math.floor(hy)), wz, -1,
                        col.water() ? ShellShape.FLUID_SURFACE : ShellShape.FULL_CUBE,
                        hx, hy, hz, false
                    );
                }
            }
        }
        return bestHit;
    }

    /** Zero-allocation slab ray-AABB intersection matching {@link ShellShapeGeometry.SubBox#rayIntersect}. */
    private static float rayAabb(
        final float ox, final float oy, final float oz,
        final float dx, final float dy, final float dz,
        final float x0, final float y0, final float z0,
        final float x1, final float y1, final float z1
    ) {
        float tMin = 0.0f;
        float tMax = Float.POSITIVE_INFINITY;
        if (Math.abs(dx) < 1e-7f) {
            if (ox < x0 || ox > x1) return Float.POSITIVE_INFINITY;
        } else {
            final float inv = 1.0f / dx;
            float t1 = (x0 - ox) * inv;
            float t2 = (x1 - ox) * inv;
            if (t1 > t2) { final float tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Float.POSITIVE_INFINITY;
        }
        if (Math.abs(dy) < 1e-7f) {
            if (oy < y0 || oy > y1) return Float.POSITIVE_INFINITY;
        } else {
            final float inv = 1.0f / dy;
            float t1 = (y0 - oy) * inv;
            float t2 = (y1 - oy) * inv;
            if (t1 > t2) { final float tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Float.POSITIVE_INFINITY;
        }
        if (Math.abs(dz) < 1e-7f) {
            if (oz < z0 || oz > z1) return Float.POSITIVE_INFINITY;
        } else {
            final float inv = 1.0f / dz;
            float t1 = (z0 - oz) * inv;
            float t2 = (z1 - oz) * inv;
            if (t1 > t2) { final float tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Float.POSITIVE_INFINITY;
        }
        return tMin;
    }

    /** Computes world-space axis-aligned block bounds for a rotated view box {@code [u0,u1] x [rz0,rz1]}. */
    public void viewBoxToWorldBounds(
        final float u0, final float u1,
        final float rz0, final float rz1,
        final int[] outMinXMaxXMinZMaxZ
    ) {
        final float wx0 = yaw.viewToWorldX(u0, rz0);
        final float wz0 = yaw.viewToWorldZ(u0, rz0);
        final float wx1 = yaw.viewToWorldX(u1, rz0);
        final float wz1 = yaw.viewToWorldZ(u1, rz0);
        final float wx2 = yaw.viewToWorldX(u0, rz1);
        final float wz2 = yaw.viewToWorldZ(u0, rz1);
        final float wx3 = yaw.viewToWorldX(u1, rz1);
        final float wz3 = yaw.viewToWorldZ(u1, rz1);

        final float minX = Math.min(Math.min(wx0, wx1), Math.min(wx2, wx3));
        final float maxX = Math.max(Math.max(wx0, wx1), Math.max(wx2, wx3));
        final float minZ = Math.min(Math.min(wz0, wz1), Math.min(wz2, wz3));
        final float maxZ = Math.max(Math.max(wz0, wz1), Math.max(wz2, wz3));

        outMinXMaxXMinZMaxZ[0] = (int) Math.floor(minX);
        outMinXMaxXMinZMaxZ[1] = (int) Math.ceil(maxX) - 1;
        outMinXMaxXMinZMaxZ[2] = (int) Math.floor(minZ);
        outMinXMaxXMinZMaxZ[3] = (int) Math.ceil(maxZ) - 1;
    }
}
