package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.ShellShapeGeometry;
import java.util.Objects;

/**
 * Pure-math projection, unprojection, visibility bounds, and exact 3D ray-pick for
 * {@link FreeOrbitCamera} (ConfluxMap Full Mode M1).
 *
 * <p>Every screen-space convention matches {@link MapProjection}: pixel origin is the top-left
 * corner of the viewport, {@code screenX} grows right, {@code screenY} grows down, and
 * {@code blocksPerPixel} is the world-block size of one screen pixel. {@link #project} agrees
 * with the camera's column-major {@code float[16]} view-projection matrix used by GPU shaders.
 */
public final class FreeOrbitProjection {
    /** Projected screen point plus view depth (blocks in front of the camera target plane). */
    public record ScreenPoint(double x, double y, double depth) {
    }

    /**
     * Orthographic world-space ray. {@code dir} is the unit camera forward vector; the origin
     * lies on the camera near plane (depth {@code -camera.depthHalfExtent()}).
     */
    public record Ray(
        double originX,
        double originY,
        double originZ,
        double dirX,
        double dirY,
        double dirZ
    ) {
    }

    /** Horizontal world intersection {@code (x, z)} on a reference plane {@code y = planeY}. */
    public record WorldXZ(double x, double z) {
    }

    /**
     * Axis-aligned world-space bounds {@code [minX, maxX] x [minY, maxY] x [minZ, maxZ]} used to
     * fit an orthographic light-space shadow frustum tightly around the visible terrain slab.
     * Bounds are normalized on construction so {@code min <= max} on every axis.
     */
    public record WorldBounds(
        double minX,
        double maxX,
        double minY,
        double maxY,
        double minZ,
        double maxZ
    ) {
        public WorldBounds {
            if (!Double.isFinite(minX) || !Double.isFinite(maxX)
                || !Double.isFinite(minY) || !Double.isFinite(maxY)
                || !Double.isFinite(minZ) || !Double.isFinite(maxZ)) {
                throw new IllegalArgumentException("WorldBounds must be finite");
            }
            if (minX > maxX) {
                final double t = minX;
                minX = maxX;
                maxX = t;
            }
            if (minY > maxY) {
                final double t = minY;
                minY = maxY;
                maxY = t;
            }
            if (minZ > maxZ) {
                final double t = minZ;
                minZ = maxZ;
                maxZ = t;
            }
        }

        /**
         * Creates bounds from a flat {@code [minX, maxX, minY, maxY, minZ, maxZ]} array.
         */
        public static WorldBounds of(final double[] minMax) {
            if (minMax == null || minMax.length < 6) {
                throw new IllegalArgumentException(
                    "Expected [minX, maxX, minY, maxY, minZ, maxZ] array of length 6"
                );
            }
            return new WorldBounds(
                minMax[0], minMax[1], minMax[2], minMax[3], minMax[4], minMax[5]
            );
        }

        /** Flat {@code [minX, maxX, minY, maxY, minZ, maxZ]} representation. */
        public double[] toArray() {
            return new double[] { minX, maxX, minY, maxY, minZ, maxZ };
        }
    }

    /** Exact block hit produced by {@link #pickBlock}. */
    public record PickHit(
        int blockX,
        int blockY,
        int blockZ,
        int nodeIndex,
        ShellShape shape,
        float hitX,
        float hitY,
        float hitZ,
        boolean hitQuad
    ) {
    }

    /**
     * Conservative axis-aligned world-space visibility bounds for terrain within a Y slab,
     * together with inclusive block, chunk, and region index ranges derived from them.
     */
    public record VisibleBounds(
        double minX,
        double maxX,
        double minZ,
        double maxZ,
        int minBlockX,
        int maxBlockX,
        int minBlockZ,
        int maxBlockZ,
        int minChunkX,
        int maxChunkX,
        int minChunkZ,
        int maxChunkZ,
        int minRegionX,
        int maxRegionX,
        int minRegionZ,
        int maxRegionZ
    ) {
    }

    /**
     * Maximum horizontal distance from the camera center, in blocks, for enumerated visible world
     * bounds. Caps low-pitch / extreme zoom-out ground-plane projections so chunk enumeration
     * stays bounded. This is larger than the default depth window floor plus its viewport margin
     * so normal views remain fully conservative.
     */
    public static final double MAX_VISIBLE_HORIZON_BLOCKS = 7936.0;

    private final FreeOrbitCamera camera;

    public FreeOrbitProjection(final FreeOrbitCamera camera) {
        this.camera = Objects.requireNonNull(camera, "camera");
    }

    public FreeOrbitCamera camera() {
        return camera;
    }

    /**
     * Projects world point {@code (worldX, worldY, worldZ)} to screen pixels plus view depth.
     * Equivalent to applying the camera's view-projection matrix and converting clip-space to
     * pixels (depth equals {@code ndcZ * camera.depthHalfExtent()}).
     */
    public ScreenPoint project(final double worldX, final double worldY, final double worldZ) {
        final double dx = worldX - camera.centerX();
        final double dy = worldY - camera.centerY();
        final double dz = worldZ - camera.centerZ();
        final FreeOrbitCamera.Vec3 right = camera.right();
        final FreeOrbitCamera.Vec3 up = camera.up();
        final FreeOrbitCamera.Vec3 forward = camera.forward();
        final double rx = dx * right.x() + dy * right.y() + dz * right.z();
        final double ry = dx * up.x() + dy * up.y() + dz * up.z();
        final double depth = dx * forward.x() + dy * forward.y() + dz * forward.z();
        final double invBpp = camera.pixelsPerBlock();
        return new ScreenPoint(
            camera.viewportWidth() * 0.5 + rx * invBpp,
            camera.viewportHeight() * 0.5 - ry * invBpp,
            depth
        );
    }

    /**
     * Builds the orthographic world-space ray for screen pixel {@code (screenX, screenY)}.
     * The origin is on the camera near plane and the direction is the camera forward vector.
     */
    public Ray screenToRay(final double screenX, final double screenY) {
        final double invBpp = camera.blocksPerPixel();
        final double vx = (screenX - camera.viewportWidth() * 0.5) * invBpp;
        final double vy = (camera.viewportHeight() * 0.5 - screenY) * invBpp;
        final FreeOrbitCamera.Vec3 right = camera.right();
        final FreeOrbitCamera.Vec3 up = camera.up();
        final FreeOrbitCamera.Vec3 forward = camera.forward();
        final double nearDepth = -camera.depthHalfExtent();
        return new Ray(
            camera.centerX() + right.x() * vx + up.x() * vy + forward.x() * nearDepth,
            camera.centerY() + right.y() * vx + up.y() * vy + forward.y() * nearDepth,
            camera.centerZ() + right.z() * vx + up.z() * vy + forward.z() * nearDepth,
            forward.x(),
            forward.y(),
            forward.z()
        );
    }

    /**
     * Unprojects screen pixel {@code (screenX, screenY)} onto the horizontal plane
     * {@code y = planeY}. Because pitch is clamped to {@code [15, 89]} the ray is never
     * parallel to the ground plane.
     */
    public WorldXZ screenToWorldAtY(final double screenX, final double screenY, final double planeY) {
        final Ray ray = screenToRay(screenX, screenY);
        final double t = (planeY - ray.originY()) / ray.dirY();
        return new WorldXZ(
            ray.originX() + t * ray.dirX(),
            ray.originZ() + t * ray.dirZ()
        );
    }

    /**
     * Conservative world-space axis-aligned bounds of everything visible in the viewport for
     * terrain heights within {@code [minY, maxY]} and depths inside the orthographic depth
     * window. The returned block/chunk/region ranges are inclusive and derived from the world
     * bounds using {@code floor}/{@code ceil} (matching {@link MapProjection} conventions).
     */
    public VisibleBounds visibleWorldBounds(final double minY, final double maxY) {
        final double loY = Math.min(minY, maxY);
        final double hiY = Math.max(minY, maxY);
        final FreeOrbitCamera.Vec3 right = camera.right();
        final FreeOrbitCamera.Vec3 up = camera.up();
        final FreeOrbitCamera.Vec3 forward = camera.forward();
        final double cx = camera.centerX();
        final double cy = camera.centerY();
        final double cz = camera.centerZ();
        final double hw = camera.halfWidthBlocks();
        final double hh = camera.halfHeightBlocks();
        final double depthExtent = camera.depthHalfExtent();

        final BoundsAccumulator acc = new BoundsAccumulator();

        // Intersect the orthographic frustum [-hw, hw] x [-hh, hh] x [-depthExtent, depthExtent]
        // with the horizontal terrain slab y in [loY, hiY]. Because right.y == 0, y depends only
        // on (vy, d): y(vy, d) = cy + up.y * vy + forward.y * d. We collect only the vertices of
        // the 2D convex polygon in (vy, d) that actually lie inside both the frustum and the slab,
        // avoiding false inclusion of near/far depth planes miles above or below the terrain.
        final double eps = 1e-6;
        final double[] signs = { -1.0, 1.0 };
        final double[] targetYs = { loY, hiY };

        // 1. Frustum (vy, d) corners that fall inside the terrain slab [loY, hiY].
        for (final double sy : signs) {
            final double vy = sy * hh;
            for (final double sd : signs) {
                final double d = sd * depthExtent;
                final double y = cy + up.y() * vy + forward.y() * d;
                if (y >= loY - eps && y <= hiY + eps) {
                    addScreenSliceXZ(acc, cx, cz, right, up, forward, hw, vy, d);
                }
            }
        }

        // 2. Intersections of screen top/bottom edges (vy = +/-hh) with y = loY / hiY inside depth.
        for (final double sy : signs) {
            final double vy = sy * hh;
            for (final double ty : targetYs) {
                final double d = (ty - cy - up.y() * vy) / forward.y();
                if (d >= -depthExtent - eps && d <= depthExtent + eps) {
                    addScreenSliceXZ(acc, cx, cz, right, up, forward, hw, vy, clampDepth(d, depthExtent));
                }
            }
        }

        // 3. Intersections of near/far depth planes (d = +/-depthExtent) with y = loY / hiY inside vy.
        for (final double sd : signs) {
            final double d = sd * depthExtent;
            for (final double ty : targetYs) {
                final double vy = (ty - cy - forward.y() * d) / up.y();
                if (vy >= -hh - eps && vy <= hh + eps) {
                    addScreenSliceXZ(acc, cx, cz, right, up, forward, hw, clampScreenVertical(vy, hh), d);
                }
            }
        }

        // Fallback if the terrain slab lies completely outside the frustum depth window.
        if (acc.minX > acc.maxX || acc.minZ > acc.maxZ) {
            for (final double sy : signs) {
                final double vy = sy * hh;
                for (final double ty : targetYs) {
                    final double d = clampDepth((ty - cy - up.y() * vy) / forward.y(), depthExtent);
                    addScreenSliceXZ(acc, cx, cz, right, up, forward, hw, vy, d);
                }
            }
        }

        // Cap horizontal extent to MAX_VISIBLE_HORIZON_BLOCKS (7936 blocks: covers 1080p Full-3D
        // up to bpp=8 while bounding worst-case chunk enumeration under 1M chunks).
        final double horizon = MAX_VISIBLE_HORIZON_BLOCKS;
        final double minX = Math.max(acc.minX, cx - horizon);
        final double maxX = Math.min(acc.maxX, cx + horizon);
        final double minZ = Math.max(acc.minZ, cz - horizon);
        final double maxZ = Math.min(acc.maxZ, cz + horizon);

        final int minBx = (int) Math.floor(minX);
        final int maxBx = (int) Math.ceil(maxX);
        final int minBz = (int) Math.floor(minZ);
        final int maxBz = (int) Math.ceil(maxZ);
        final int minCx = Math.floorDiv(minBx, 16);
        final int maxCx = Math.floorDiv(maxBx, 16);
        final int minCz = Math.floorDiv(minBz, 16);
        final int maxCz = Math.floorDiv(maxBz, 16);
        return new VisibleBounds(
            minX, maxX, minZ, maxZ,
            minBx, maxBx, minBz, maxBz,
            minCx, maxCx, minCz, maxCz,
            Math.floorDiv(minCx, 16), Math.floorDiv(maxCx, 16),
            Math.floorDiv(minCz, 16), Math.floorDiv(maxCz, 16)
        );
    }

    private static double clampDepth(final double depth, final double depthExtent) {
        if (depth < -depthExtent) {
            return -depthExtent;
        }
        if (depth > depthExtent) {
            return depthExtent;
        }
        return depth;
    }

    private static void addScreenSliceXZ(
        final BoundsAccumulator acc,
        final double cx,
        final double cz,
        final FreeOrbitCamera.Vec3 right,
        final FreeOrbitCamera.Vec3 up,
        final FreeOrbitCamera.Vec3 forward,
        final double hw,
        final double vy,
        final double d
    ) {
        final double baseX = cx + up.x() * vy + forward.x() * d;
        final double baseZ = cz + up.z() * vy + forward.z() * d;
        acc.add(baseX - right.x() * hw, baseZ - right.z() * hw);
        acc.add(baseX + right.x() * hw, baseZ + right.z() * hw);
    }

    private static double clampScreenVertical(final double vy, final double halfHeightBlocks) {
        if (vy < -halfHeightBlocks) {
            return -halfHeightBlocks;
        }
        if (vy > halfHeightBlocks) {
            return halfHeightBlocks;
        }
        return vy;
    }

    // Mutable accumulator helper used by visibleWorldBounds without boxing.
    private static final class BoundsAccumulator {
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;

        void add(final double x, final double z) {
            if (x < minX) minX = x;
            if (x > maxX) maxX = x;
            if (z < minZ) minZ = z;
            if (z > maxZ) maxZ = z;
        }
    }

    /**
     * Exact 3D ray-cast pick for the world block/face under screen pixel
     * {@code (screenX, screenY)}. Traverses world blocks along the orthographic ray with a 3D
     * DDA (bounded by the vertical scan range {@code [minY, maxY]} and the camera depth window),
     * consuming the same {@link ChunkShell} nodes and {@link ShellShapeGeometry}
     * ({@link ShellShapeGeometry.SubBox} + double-sided cutout {@link ShellShapeGeometry.Quad})
     * as {@link ObliqueProjection#pickBlock}, and falling back to K=1
     * {@link CompositeColumnView.K1Column} boxes when a chunk has no multi-layer shell.
     *
     * @return the nearest hit along the ray, or {@code null} if nothing was hit
     */
    public PickHit pickBlock(
        final double screenX,
        final double screenY,
        final CompositeColumnView view,
        final int minY,
        final int maxY
    ) {
        return pickBlock(screenX, screenY, (ObliqueColumnSource) view, minY, maxY);
    }

    /**
     * Exact 3D ray-cast pick against any {@link ObliqueColumnSource} (including live
     * {@link WorldCompositeColumnView} without copying chunks into an intermediate
     * {@link CompositeColumnView}).
     */
    public PickHit pickBlock(
        final double screenX,
        final double screenY,
        final ObliqueColumnSource view,
        final int minY,
        final int maxY
    ) {
        Objects.requireNonNull(view, "view");
        if (minY > maxY) {
            return null;
        }
        final Ray ray = screenToRay(screenX, screenY);
        final double dx = ray.dirX();
        final double dy = ray.dirY();
        final double dz = ray.dirZ();
        // Pitch is clamped to [15, 89], so dy is strictly negative (looking downward).
        if (dy >= -1e-9) {
            return null;
        }

        double ox = ray.originX();
        double oy = ray.originY();
        double oz = ray.originZ();

        // Skip empty sky above the highest possible geometry top (block yTop = maxY => y = maxY + 1).
        final double topLimit = maxY + 1.0 + 1e-3;
        final double tStart = oy > topLimit ? (topLimit - oy) / dy : 0.0;
        // Stop once the ray drops below minY or exits the camera's far depth plane.
        double tEnd = (minY - oy) / dy;
        final double farPlaneT = 2.0 * camera.depthHalfExtent();
        if (farPlaneT < tEnd) {
            tEnd = farPlaneT;
        }
        if (tEnd <= tStart) {
            return null;
        }
        final double maxT = tEnd - tStart;

        // Shift the ray origin to the start of the scan band for float precision and short DDA.
        ox += dx * tStart;
        oy += dy * tStart;
        oz += dz * tStart;

        final float fdx = (float) dx;
        final float fdy = (float) dy;
        final float fdz = (float) dz;

        int bx = (int) Math.floor(ox);
        int by = (int) Math.floor(oy);
        int bz = (int) Math.floor(oz);

        final int stepX = dx > 0.0 ? 1 : -1;
        final int stepY = dy > 0.0 ? 1 : -1;
        final int stepZ = dz > 0.0 ? 1 : -1;

        final double tDeltaX = dx != 0.0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        final double tDeltaY = dy != 0.0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        final double tDeltaZ = dz != 0.0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
        double tMaxX;
        if (dx > 0.0) {
            tMaxX = (bx + 1.0 - ox) / dx;
        } else if (dx < 0.0) {
            tMaxX = (bx - ox) / dx;
        } else {
            tMaxX = Double.POSITIVE_INFINITY;
        }
        double tMaxY;
        if (dy > 0.0) {
            tMaxY = (by + 1.0 - oy) / dy;
        } else if (dy < 0.0) {
            tMaxY = (by - oy) / dy;
        } else {
            tMaxY = Double.POSITIVE_INFINITY;
        }
        double tMaxZ;
        if (dz > 0.0) {
            tMaxZ = (bz + 1.0 - oz) / dz;
        } else if (dz < 0.0) {
            tMaxZ = (bz - oz) / dz;
        } else {
            tMaxZ = Double.POSITIVE_INFINITY;
        }

        double bestT = Double.POSITIVE_INFINITY;
        PickHit bestHit = null;

        final int[] chunkBounds = new int[2];
        int prevCx = Integer.MIN_VALUE;
        int prevCz = Integer.MIN_VALUE;
        boolean prevChunkValid = false;
        ChunkShell prevShell = null;
        int lastK1X = Integer.MIN_VALUE;
        int lastK1Z = Integer.MIN_VALUE;
        CompositeColumnView.K1Column lastK1Col = null;

        double tEnter = 0.0;
        while (by >= minY && tEnter <= maxT && tEnter <= bestT) {
            if (by <= maxY) {
                final int cx = bx >> 4;
                final int cz = bz >> 4;
                if (cx != prevCx || cz != prevCz) {
                    prevCx = cx;
                    prevCz = cz;
                    prevChunkValid = view.chunkYBounds(cx, cz, chunkBounds);
                    prevShell = prevChunkValid ? view.getShell(cx, cz) : null;
                }
                if (prevChunkValid) {
                    final ChunkShell shell = prevShell;
                    if (shell != null) {
                        final int lx = bx & 15;
                        final int lz = bz & 15;
                        final int colIdx = (lz << 4) | lx;
                        final int start = shell.columnStart(colIdx);
                        final int end = shell.columnEnd(colIdx);
                        for (int i = start; i < end; i++) {
                            final int nTop = shell.nodeYTop(i);
                            final int nBot = shell.nodeYBottom(i);
                            if (by > nTop || by < nBot) {
                                continue;
                            }
                            final byte sId = shell.nodeShapeId(i);
                            final byte flags = shell.nodeFlags(i);
                            if (sId == 0 && (flags & ChunkShell.FLAG_WATERLOGGED) == 0) {
                                final double t = rayAabb(
                                    ox, oy, oz, dx, dy, dz,
                                    bx, nBot, bz, bx + 1.0, nTop + 1.0, bz + 1.0
                                );
                                if (t < bestT) {
                                    bestT = t;
                                    final double hx = ox + t * dx;
                                    final double hy = oy + t * dy;
                                    final double hz = oz + t * dz;
                                    final int hitY = Math.max(
                                        nBot, Math.min(nTop, (int) Math.floor(hy - 1e-4))
                                    );
                                    bestHit = new PickHit(
                                        bx, hitY, bz, i, ShellShape.FULL_CUBE,
                                        (float) hx, (float) hy, (float) hz, false
                                    );
                                }
                                continue;
                            }
                            // Expand sub-block geometry in block-local coordinates relative to (bx, by, bz)
                            // so single-precision SubBox/Quad intersection remains exact even at +/-30M.
                            final float localOx = (float) (ox - bx);
                            final float localOy = (float) (oy - by);
                            final float localOz = (float) (oz - bz);
                            final ShellShape shape = ShellShape.byId(sId & 0xFF);
                            final ShellShapeGeometry.ShapeGeometry geom = ShellShapeGeometry.expand(
                                shape, shell.nodeMeta(i),
                                0, nBot - by, nTop - by, 0,
                                shell.nodeTopArgb(i), shell.nodeSideArgb(i),
                                flags, shell.chunkWaterArgb()
                            );
                            for (final ShellShapeGeometry.SubBox box : geom.boxes()) {
                                final float t = box.rayIntersect(localOx, localOy, localOz, fdx, fdy, fdz);
                                if (t < bestT) {
                                    bestT = t;
                                    final double hx = ox + t * dx;
                                    final double hy = oy + t * dy;
                                    final double hz = oz + t * dz;
                                    final int hitY = Math.max(
                                        nBot, Math.min(nTop, (int) Math.floor(hy - 1e-4))
                                    );
                                    bestHit = new PickHit(
                                        bx, hitY, bz, i, shape,
                                        (float) hx, (float) hy, (float) hz, false
                                    );
                                }
                            }
                            for (final ShellShapeGeometry.Quad quad : geom.quads()) {
                                final float t = quad.rayIntersect(localOx, localOy, localOz, fdx, fdy, fdz);
                                if (t < bestT) {
                                    bestT = t;
                                    final double hx = ox + t * dx;
                                    final double hy = oy + t * dy;
                                    final double hz = oz + t * dz;
                                    bestHit = new PickHit(
                                        bx, nTop, bz, i, shape,
                                        (float) hx, (float) hy, (float) hz, true
                                    );
                                }
                            }
                        }
                    } else {
                        // K=1 or predicted column fallback.
                        if (bx != lastK1X || bz != lastK1Z) {
                            lastK1X = bx;
                            lastK1Z = bz;
                            lastK1Col = view.sampleK1(bx, bz);
                        }
                        final CompositeColumnView.K1Column col = lastK1Col;
                        if (col != null && col.valid() && !col.voidColumn()) {
                            final int sy = col.surfaceY();
                            final boolean predTree = isPredictedTreeColumn(col);
                            if (predTree) {
                                final int groundY = col.floorY();
                                final int treeHeight = sy - groundY;
                                final int canopyThickness = treeHeight >= 5 ? 3 : 2;
                                final int canopyBot = Math.min(
                                    sy, Math.max(groundY + 2, sy - canopyThickness + 1)
                                );
                                if (by >= canopyBot && by <= sy) {
                                    final double t = rayAabb(
                                        ox, oy, oz, dx, dy, dz,
                                        bx, canopyBot, bz, bx + 1.0, sy + 1.0, bz + 1.0
                                    );
                                    if (t < bestT) {
                                        bestT = t;
                                        final double hx = ox + t * dx;
                                        final double hy = oy + t * dy;
                                        final double hz = oz + t * dz;
                                        final int hitY = Math.max(
                                            canopyBot, Math.min(sy, (int) Math.floor(hy))
                                        );
                                        bestHit = new PickHit(
                                            bx, hitY, bz, -1, ShellShape.FULL_CUBE,
                                            (float) hx, (float) hy, (float) hz, false
                                        );
                                    }
                                }
                                // Match ChunkShellMesher's 1x1 wooden trunk beneath canopy centers / sparse anchors.
                                final int trunkBot = groundY + 1;
                                if (canopyBot > trunkBot && by >= trunkBot && by < canopyBot
                                    && isPredictedTrunkColumn(view, bx, bz, sy)) {
                                    final double t = rayAabb(
                                        ox, oy, oz, dx, dy, dz,
                                        bx, trunkBot, bz, bx + 1.0, canopyBot, bz + 1.0
                                    );
                                    if (t < bestT) {
                                        bestT = t;
                                        final double hx = ox + t * dx;
                                        final double hy = oy + t * dy;
                                        final double hz = oz + t * dz;
                                        final int hitY = Math.max(
                                            trunkBot, Math.min(canopyBot - 1, (int) Math.floor(hy))
                                        );
                                        bestHit = new PickHit(
                                            bx, hitY, bz, -1, ShellShape.FULL_CUBE,
                                            (float) hx, (float) hy, (float) hz, false
                                        );
                                    }
                                }
                                final double groundBot = groundY - 16.0;
                                if (by >= Math.floor(groundBot) && by <= groundY) {
                                    final double t = rayAabb(
                                        ox, oy, oz, dx, dy, dz,
                                        bx, groundBot, bz, bx + 1.0, groundY + 1.0, bz + 1.0
                                    );
                                    if (t < bestT) {
                                        bestT = t;
                                        final double hx = ox + t * dx;
                                        final double hy = oy + t * dy;
                                        final double hz = oz + t * dz;
                                        final int hitY = Math.min(
                                            groundY, (int) Math.floor(hy)
                                        );
                                        bestHit = new PickHit(
                                            bx, hitY, bz, -1, ShellShape.FULL_CUBE,
                                            (float) hx, (float) hy, (float) hz, false
                                        );
                                    }
                                }
                            } else {
                                final double boxTop = sy + (col.water() ? 14.0 / 16.0 : 1.0);
                                final double boxBot = sy - 16.0;
                                if (by >= Math.floor(boxBot) && by <= sy) {
                                    final double t = rayAabb(
                                        ox, oy, oz, dx, dy, dz,
                                        bx, boxBot, bz, bx + 1.0, boxTop, bz + 1.0
                                    );
                                    if (t < bestT) {
                                        bestT = t;
                                        final double hx = ox + t * dx;
                                        final double hy = oy + t * dy;
                                        final double hz = oz + t * dz;
                                        final int hitY = Math.min(sy, (int) Math.floor(hy));
                                        bestHit = new PickHit(
                                            bx, hitY, bz, -1,
                                            col.water()
                                                ? ShellShape.FLUID_SURFACE
                                                : ShellShape.FULL_CUBE,
                                            (float) hx, (float) hy, (float) hz, false
                                        );
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Advance to the next voxel along the ray.
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    bx += stepX;
                    tEnter = tMaxX;
                    tMaxX += tDeltaX;
                } else {
                    bz += stepZ;
                    tEnter = tMaxZ;
                    tMaxZ += tDeltaZ;
                }
            } else {
                if (tMaxY < tMaxZ) {
                    by += stepY;
                    tEnter = tMaxY;
                    tMaxY += tDeltaY;
                } else {
                    bz += stepZ;
                    tEnter = tMaxZ;
                    tMaxZ += tDeltaZ;
                }
            }
        }
        return bestHit;
    }

    private static boolean isPredictedTreeColumn(final CompositeColumnView.K1Column col) {
        return col != null
            && col.valid()
            && !col.voidColumn()
            && !col.water()
            && col.floorY() < col.surfaceY()
            && col.surfaceY() - col.floorY() >= 2;
    }

    private static boolean isPredictedTrunkColumn(
        final ObliqueColumnSource view,
        final int wx,
        final int wz,
        final int canopyTopY
    ) {
        boolean allNeighborsFoliage = true;
        boolean strictPeak = true;
        for (int d = 0; d < 4; d++) {
            final int ndx = d == 0 ? 1 : (d == 1 ? -1 : 0);
            final int ndz = d == 2 ? 1 : (d == 3 ? -1 : 0);
            final CompositeColumnView.K1Column nb = view.sampleK1(wx + ndx, wz + ndz);
            if (!isPredictedTreeColumn(nb)) {
                allNeighborsFoliage = false;
                continue;
            }
            if (nb.surfaceY() > canopyTopY) {
                return false;
            }
            if (nb.surfaceY() == canopyTopY) {
                strictPeak = false;
            }
        }
        if (strictPeak) {
            return true;
        }
        return allNeighborsFoliage
            && Math.floorMod(wx, 3) == 1
            && Math.floorMod(wz, 3) == 1;
    }

    /** Double-precision slab ray-AABB intersection (exact even near +/-30M world border). */
    private static double rayAabb(
        final double ox, final double oy, final double oz,
        final double dx, final double dy, final double dz,
        final double x0, final double y0, final double z0,
        final double x1, final double y1, final double z1
    ) {
        double tMin = 0.0;
        double tMax = Double.POSITIVE_INFINITY;
        if (Math.abs(dx) < 1e-9) {
            if (ox < x0 || ox > x1) return Double.POSITIVE_INFINITY;
        } else {
            final double inv = 1.0 / dx;
            double t1 = (x0 - ox) * inv;
            double t2 = (x1 - ox) * inv;
            if (t1 > t2) { final double tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Double.POSITIVE_INFINITY;
        }
        if (Math.abs(dy) < 1e-9) {
            if (oy < y0 || oy > y1) return Double.POSITIVE_INFINITY;
        } else {
            final double inv = 1.0 / dy;
            double t1 = (y0 - oy) * inv;
            double t2 = (y1 - oy) * inv;
            if (t1 > t2) { final double tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Double.POSITIVE_INFINITY;
        }
        if (Math.abs(dz) < 1e-9) {
            if (oz < z0 || oz > z1) return Double.POSITIVE_INFINITY;
        } else {
            final double inv = 1.0 / dz;
            double t1 = (z0 - oz) * inv;
            double t2 = (z1 - oz) * inv;
            if (t1 > t2) { final double tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Double.POSITIVE_INFINITY;
        }
        return tMin;
    }
}
