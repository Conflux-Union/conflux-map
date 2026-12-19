package cn.net.rms.confluxmap.core.oblique;

import java.util.ArrayList;
import java.util.List;

/**
 * Single source of geometric truth for all 11 {@link ShellShape} categories (Section 2.2).
 *
 * <p>Consumed identically by the CPU oblique rasterizer, {@link ObliqueProjection#pickBlock},
 * and future GPU mesh generation:
 * <ul>
 *   <li>{@link SubBox}: non-overlapping axis-aligned boxes in world coordinates.</li>
 *   <li>{@link Quad}: arbitrary planar quads (used for {@link ShellShape#CROSS_PLANT}),
 *       with double-sided cutout semantics and Möller–Trumbore ray intersection.</li>
 * </ul>
 */
public final class ShellShapeGeometry {
    private static final float INV16 = 1.0f / 16.0f;
    private static final float EPS = 1e-6f;

    private ShellShapeGeometry() {
    }

    /** Non-overlapping axis-aligned box in continuous world coordinates. */
    public record SubBox(
        float x0, float y0, float z0,
        float x1, float y1, float z1,
        int topArgb, int sideArgb,
        byte flags
    ) {
        public boolean isFluid() {
            return (flags & ChunkShell.FLAG_FLUID) != 0;
        }

        public boolean isTranslucent() {
            return (flags & ChunkShell.FLAG_TRANSLUCENT) != 0;
        }

        public boolean isEmissive() {
            return (flags & ChunkShell.FLAG_EMISSIVE) != 0;
        }

        /**
         * Ray-AABB slab intersection. Returns parametric hit distance {@code t >= 0},
         * or {@link Float#POSITIVE_INFINITY} on miss.
         */
        public float rayIntersect(
            final float ox, final float oy, final float oz,
            final float dx, final float dy, final float dz
        ) {
            float tMin = Float.NEGATIVE_INFINITY;
            float tMax = Float.POSITIVE_INFINITY;

            if (Math.abs(dx) < EPS) {
                if (ox < x0 || ox > x1) return Float.POSITIVE_INFINITY;
            } else {
                float inv = 1.0f / dx;
                float t1 = (x0 - ox) * inv;
                float t2 = (x1 - ox) * inv;
                if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
                tMin = Math.max(tMin, t1);
                tMax = Math.min(tMax, t2);
                if (tMin > tMax) return Float.POSITIVE_INFINITY;
            }

            if (Math.abs(dy) < EPS) {
                if (oy < y0 || oy > y1) return Float.POSITIVE_INFINITY;
            } else {
                float inv = 1.0f / dy;
                float t1 = (y0 - oy) * inv;
                float t2 = (y1 - oy) * inv;
                if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
                tMin = Math.max(tMin, t1);
                tMax = Math.min(tMax, t2);
                if (tMin > tMax) return Float.POSITIVE_INFINITY;
            }

            if (Math.abs(dz) < EPS) {
                if (oz < z0 || oz > z1) return Float.POSITIVE_INFINITY;
            } else {
                float inv = 1.0f / dz;
                float t1 = (z0 - oz) * inv;
                float t2 = (z1 - oz) * inv;
                if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
                tMin = Math.max(tMin, t1);
                tMax = Math.min(tMax, t2);
                if (tMin > tMax) return Float.POSITIVE_INFINITY;
            }

            if (tMax < 0.0f) {
                return Float.POSITIVE_INFINITY;
            }
            return tMin >= 0.0f ? tMin : tMax;
        }
    }

    /**
     * Arbitrary spatial quad for double-sided cutout vegetation ({@link ShellShape#CROSS_PLANT}).
     * Vertices are ordered counter-clockwise {@code (p0, p1, p2, p3)} where {@code p0..p1}
     * spans the bottom edge and {@code p3..p2} spans the top edge.
     */
    public record Quad(
        float x0, float y0, float z0,
        float x1, float y1, float z1,
        float x2, float y2, float z2,
        float x3, float y3, float z3,
        int argb,
        boolean doubleSided,
        boolean cutout,
        byte flags
    ) {
        /**
         * Stylized botanical silhouette test for {@link ShellShape#CROSS_PLANT} cutout quads
         * (alpha threshold >= 0.5). Deterministic from local UV {@code (u, v) in [0, 1]^2}
         * where {@code v=0} is bottom and {@code v=1} is top.
         */
        public static boolean plantCutoutOpaque(final float u, final float v) {
            if (u < 0.0f || u > 1.0f || v < 0.0f || v > 1.0f) {
                return false;
            }
            final float cx = Math.abs(u - 0.5f) * 2.0f; // 0 at center, 1 at side
            // Main stem + branching grass/leaf blades
            if (cx < 0.22f && v < 0.92f) {
                return true;
            }
            // Lower broad leaves
            if (v >= 0.08f && v <= 0.58f) {
                final float arch = 0.85f - Math.abs(v - 0.30f) * 2.1f;
                if (cx <= arch) {
                    return true;
                }
            }
            // Upper crown / petals
            if (v > 0.52f && v <= 0.96f) {
                final float crown = 0.62f - Math.abs(v - 0.74f) * 2.4f;
                if (cx <= crown) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Double-sided Möller–Trumbore ray intersection against the quad's two triangles
         * {@code (p0, p1, p2)} and {@code (p0, p2, p3)}, enforcing {@link #plantCutoutOpaque}
         * when {@code cutout == true}.
         */
        public float rayIntersect(
            final float ox, final float oy, final float oz,
            final float dx, final float dy, final float dz
        ) {
            final float t1 = intersectTriangle(
                ox, oy, oz, dx, dy, dz,
                x0, y0, z0, x1, y1, z1, x2, y2, z2,
                true
            );
            final float t2 = intersectTriangle(
                ox, oy, oz, dx, dy, dz,
                x0, y0, z0, x2, y2, z2, x3, y3, z3,
                false
            );
            return Math.min(t1, t2);
        }

        private float intersectTriangle(
            final float ox, final float oy, final float oz,
            final float dx, final float dy, final float dz,
            final float ax, final float ay, final float az,
            final float bx, final float by, final float bz,
            final float cx, final float cy, final float cz,
            final boolean firstTri
        ) {
            final float e1x = bx - ax, e1y = by - ay, e1z = bz - az;
            final float e2x = cx - ax, e2y = cy - ay, e2z = cz - az;
            final float px = dy * e2z - dz * e2y;
            final float py = dz * e2x - dx * e2z;
            final float pz = dx * e2y - dy * e2x;
            final float det = e1x * px + e1y * py + e1z * pz;
            if (doubleSided) {
                if (Math.abs(det) < EPS) return Float.POSITIVE_INFINITY;
            } else {
                if (det < EPS) return Float.POSITIVE_INFINITY;
            }
            final float invDet = 1.0f / det;
            final float tx = ox - ax, ty = oy - ay, tz = oz - az;
            final float baryU = (tx * px + ty * py + tz * pz) * invDet;
            if (baryU < 0.0f || baryU > 1.0f) return Float.POSITIVE_INFINITY;
            final float qx = ty * e1z - tz * e1y;
            final float qy = tz * e1x - tx * e1z;
            final float qz = tx * e1y - ty * e1x;
            final float baryV = (dx * qx + dy * qy + dz * qz) * invDet;
            if (baryV < 0.0f || baryU + baryV > 1.0f) return Float.POSITIVE_INFINITY;
            final float t = (e2x * qx + e2y * qy + e2z * qz) * invDet;
            if (t < 0.0f) return Float.POSITIVE_INFINITY;
            if (cutout) {
                // Map barycentric coords to quad UV: p0=(0,0), p1=(1,0), p2=(1,1), p3=(0,1)
                final float qU = firstTri ? (baryU + baryV) : baryU;
                final float qV = firstTri ? baryV : (baryU + baryV);
                if (!plantCutoutOpaque(qU, qV)) {
                    return Float.POSITIVE_INFINITY;
                }
            }
            return t;
        }
    }

    /** Unified dual-primitive expansion of one {@link ChunkShell} node. */
    public record ShapeGeometry(List<SubBox> boxes, List<Quad> quads) {
    }

    /**
     * Expands one {@link ChunkShell} node covering {@code [yBottom, yTop]} at {@code (blockX, blockZ)}
     * into non-overlapping {@link SubBox}es and double-sided {@link Quad}s.
     */
    public static ShapeGeometry expand(
        final ShellShape shape,
        final int meta,
        final int blockX,
        final int yBottom,
        final int yTop,
        final int blockZ,
        final int topArgb,
        final int sideArgb,
        final byte flags,
        final int chunkWaterArgb
    ) {
        final List<SubBox> boxes = new ArrayList<>(4);
        final List<Quad> quads = new ArrayList<>(2);
        final float bx = blockX;
        final float bz = blockZ;
        final float y0 = yBottom;
        final float y1 = yTop + 1.0f;

        switch (shape) {
            case FULL_CUBE:
                boxes.add(new SubBox(bx, y0, bz, bx + 1f, y1, bz + 1f, topArgb, sideArgb, flags));
                break;

            case SLAB_BOTTOM: {
                final float h = ((meta & 0xF) + 1) * INV16;
                boxes.add(new SubBox(bx, y0, bz, bx + 1f, yTop + h, bz + 1f, topArgb, sideArgb, flags));
                break;
            }

            case SLAB_TOP: {
                final float t = ((meta & 0xF) + 1) * INV16;
                boxes.add(new SubBox(bx, y1 - t, bz, bx + 1f, y1, bz + 1f, topArgb, sideArgb, flags));
                break;
            }

            case SNOW_LAYER: {
                final float h = ((meta & 0xF) + 1) * INV16;
                boxes.add(new SubBox(bx, y0, bz, bx + 1f, yTop + h, bz + 1f, topArgb, sideArgb, flags));
                break;
            }

            case STAIRS:
                expandStairs(boxes, meta, bx, yTop, bz, topArgb, sideArgb, flags);
                break;

            case FENCE_POST:
                expandFence(boxes, meta, bx, y0, y1, bz, topArgb, sideArgb, flags);
                break;

            case WALL:
                expandWall(boxes, meta, bx, y0, y1, bz, topArgb, sideArgb, flags);
                break;

            case CROSS_PLANT: {
                final float h = ((meta & 0xF) + 1) * INV16;
                final float qy0 = yTop;
                final float qy1 = yTop + h;
                final float a = 2f * INV16;
                final float b = 14f * INV16;
                quads.add(new Quad(
                    bx + a, qy0, bz + a,
                    bx + b, qy0, bz + b,
                    bx + b, qy1, bz + b,
                    bx + a, qy1, bz + a,
                    topArgb, true, true, flags
                ));
                quads.add(new Quad(
                    bx + b, qy0, bz + a,
                    bx + a, qy0, bz + b,
                    bx + a, qy1, bz + b,
                    bx + b, qy1, bz + a,
                    topArgb, true, true, flags
                ));
                break;
            }

            case DECOR_SMALL:
                expandDecorSmall(boxes, meta, bx, yTop, bz, topArgb, sideArgb, flags);
                break;

            case FLUID_SURFACE: {
                final float h = ((meta & 0xF) + 1) * INV16;
                final byte fluidFlags = (byte) (flags | ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT);
                boxes.add(new SubBox(bx, y0, bz, bx + 1f, yTop + h, bz + 1f, topArgb, sideArgb, fluidFlags));
                break;
            }

            case THIN_COVER:
                expandThinCover(boxes, meta, bx, yTop, bz, topArgb, sideArgb, flags);
                break;

            default:
                boxes.add(new SubBox(bx, y0, bz, bx + 1f, y1, bz + 1f, topArgb, sideArgb, flags));
                break;
        }

        // Waterlogged finite approximation (Section 2.2): synthesize a 14/16 fluid box
        // tinted by chunkWaterArgb alongside the non-full block geometry.
        if ((flags & ChunkShell.FLAG_WATERLOGGED) != 0 && shape != ShellShape.FLUID_SURFACE) {
            final byte wf = (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT);
            final int waterColor = chunkWaterArgb != 0 ? chunkWaterArgb : 0xA83F76E4;
            boxes.add(new SubBox(
                bx, yTop, bz,
                bx + 1f, yTop + 14f * INV16, bz + 1f,
                waterColor, waterColor, wf
            ));
        }

        return new ShapeGeometry(boxes, quads);
    }

    private static void expandStairs(
        final List<SubBox> boxes,
        final int meta,
        final float bx, final float by, final float bz,
        final int topArgb, final int sideArgb, final byte flags
    ) {
        final int facing = meta & 0x3;
        final boolean topHalf = (meta & 0x4) != 0;
        final int stairShape = (meta >>> 3) & 0x7;

        final float slabY0 = topHalf ? by + 0.5f : by;
        final float slabY1 = topHalf ? by + 1.0f : by + 0.5f;
        final float stepY0 = topHalf ? by : by + 0.5f;
        final float stepY1 = topHalf ? by + 0.5f : by + 1.0f;

        // Non-overlapping base slab
        boxes.add(new SubBox(bx, slabY0, bz, bx + 1f, slabY1, bz + 1f, topArgb, sideArgb, flags));

        // 4 quadrant occupation bits in the step half: NW(0), NE(1), SW(2), SE(3)
        // facing indicates the high side (N=north half z:[0..0.5], E=east x:[0.5..1], S=south z:[0.5..1], W=west x:[0..0.5])
        final boolean nw, ne, sw, se;
        switch (facing) {
            case ShellShape.FACE_NORTH: // high side = North (NW + NE)
                if (stairShape == ShellShape.STAIR_OUTER_LEFT) {
                    nw = true; ne = false; sw = false; se = false;
                } else if (stairShape == ShellShape.STAIR_OUTER_RIGHT) {
                    nw = false; ne = true; sw = false; se = false;
                } else if (stairShape == ShellShape.STAIR_INNER_LEFT) {
                    nw = true; ne = true; sw = true; se = false;
                } else if (stairShape == ShellShape.STAIR_INNER_RIGHT) {
                    nw = true; ne = true; sw = false; se = true;
                } else {
                    nw = true; ne = true; sw = false; se = false;
                }
                break;
            case ShellShape.FACE_EAST: // high side = East (NE + SE)
                if (stairShape == ShellShape.STAIR_OUTER_LEFT) {
                    nw = false; ne = true; sw = false; se = false;
                } else if (stairShape == ShellShape.STAIR_OUTER_RIGHT) {
                    nw = false; ne = false; sw = false; se = true;
                } else if (stairShape == ShellShape.STAIR_INNER_LEFT) {
                    nw = true; ne = true; sw = false; se = true;
                } else if (stairShape == ShellShape.STAIR_INNER_RIGHT) {
                    nw = false; ne = true; sw = true; se = true;
                } else {
                    nw = false; ne = true; sw = false; se = true;
                }
                break;
            case ShellShape.FACE_SOUTH: // high side = South (SW + SE)
                if (stairShape == ShellShape.STAIR_OUTER_LEFT) {
                    nw = false; ne = false; sw = false; se = true;
                } else if (stairShape == ShellShape.STAIR_OUTER_RIGHT) {
                    nw = false; ne = false; sw = true; se = false;
                } else if (stairShape == ShellShape.STAIR_INNER_LEFT) {
                    nw = false; ne = true; sw = true; se = true;
                } else if (stairShape == ShellShape.STAIR_INNER_RIGHT) {
                    nw = true; ne = false; sw = true; se = true;
                } else {
                    nw = false; ne = false; sw = true; se = true;
                }
                break;
            default: // WEST: high side = West (NW + SW)
                if (stairShape == ShellShape.STAIR_OUTER_LEFT) {
                    nw = false; ne = false; sw = true; se = false;
                } else if (stairShape == ShellShape.STAIR_OUTER_RIGHT) {
                    nw = true; ne = false; sw = false; se = false;
                } else if (stairShape == ShellShape.STAIR_INNER_LEFT) {
                    nw = true; ne = false; sw = true; se = true;
                } else if (stairShape == ShellShape.STAIR_INNER_RIGHT) {
                    nw = true; ne = true; sw = true; se = false;
                } else {
                    nw = true; ne = false; sw = true; se = false;
                }
                break;
        }

        // Merge into 1-2 non-overlapping boxes (north strip + south strip)
        if (nw && ne) {
            boxes.add(new SubBox(bx, stepY0, bz, bx + 1f, stepY1, bz + 0.5f, topArgb, sideArgb, flags));
        } else {
            if (nw) boxes.add(new SubBox(bx, stepY0, bz, bx + 0.5f, stepY1, bz + 0.5f, topArgb, sideArgb, flags));
            if (ne) boxes.add(new SubBox(bx + 0.5f, stepY0, bz, bx + 1f, stepY1, bz + 0.5f, topArgb, sideArgb, flags));
        }
        if (sw && se) {
            boxes.add(new SubBox(bx, stepY0, bz + 0.5f, bx + 1f, stepY1, bz + 1f, topArgb, sideArgb, flags));
        } else {
            if (sw) boxes.add(new SubBox(bx, stepY0, bz + 0.5f, bx + 0.5f, stepY1, bz + 1f, topArgb, sideArgb, flags));
            if (se) boxes.add(new SubBox(bx + 0.5f, stepY0, bz + 0.5f, bx + 1f, stepY1, bz + 1f, topArgb, sideArgb, flags));
        }
    }

    private static void expandFence(
        final List<SubBox> boxes,
        final int meta,
        final float bx, final float y0, final float y1, final float bz,
        final int topArgb, final int sideArgb, final byte flags
    ) {
        final int subtype = (meta >>> 4) & 0x7;
        final boolean north = (meta & 1) != 0;
        final boolean east = (meta & 2) != 0;
        final boolean south = (meta & 4) != 0;
        final boolean west = (meta & 8) != 0;

        final float halfPost;
        final float halfArm;
        final float armTop;
        final float armBot;
        if (subtype == ShellShape.FENCE_WOOD) {
            halfPost = 2f * INV16;
            halfArm = 1f * INV16;
            armBot = y0 + 6f * INV16;
            armTop = y1 - 1f * INV16;
        } else if (subtype == ShellShape.FENCE_CHAIN) {
            halfPost = 1.5f * INV16;
            halfArm = 1f * INV16;
            armBot = y0;
            armTop = y1;
        } else {
            // Iron bars & glass pane
            halfPost = 1f * INV16;
            halfArm = 1f * INV16;
            armBot = y0;
            armTop = y1;
        }

        final float cx0 = bx + 0.5f - halfPost;
        final float cx1 = bx + 0.5f + halfPost;
        final float cz0 = bz + 0.5f - halfPost;
        final float cz1 = bz + 0.5f + halfPost;
        boxes.add(new SubBox(cx0, y0, cz0, cx1, y1, cz1, topArgb, sideArgb, flags));

        if (subtype != ShellShape.FENCE_CHAIN) {
            if (north) {
                boxes.add(new SubBox(bx + 0.5f - halfArm, armBot, bz, bx + 0.5f + halfArm, armTop, cz0, topArgb, sideArgb, flags));
            }
            if (south) {
                boxes.add(new SubBox(bx + 0.5f - halfArm, armBot, cz1, bx + 0.5f + halfArm, armTop, bz + 1f, topArgb, sideArgb, flags));
            }
            if (west) {
                boxes.add(new SubBox(bx, armBot, bz + 0.5f - halfArm, cx0, armTop, bz + 0.5f + halfArm, topArgb, sideArgb, flags));
            }
            if (east) {
                boxes.add(new SubBox(cx1, armBot, bz + 0.5f - halfArm, bx + 1f, armTop, bz + 0.5f + halfArm, topArgb, sideArgb, flags));
            }
        }
    }

    private static void expandWall(
        final List<SubBox> boxes,
        final int meta,
        final float bx, final float y0, final float y1, final float bz,
        final int topArgb, final int sideArgb, final byte flags
    ) {
        final int n = meta & 0x3;
        final int e = (meta >>> 2) & 0x3;
        final int s = (meta >>> 4) & 0x3;
        final int w = (meta >>> 6) & 0x3;
        final boolean up = (meta & (1 << 8)) != 0;

        final float lowTop = y1 - 2f * INV16; // 14/16
        final float coreHalf = up ? 4f * INV16 : 3f * INV16;
        final float coreTop = up ? y1 : ((n == ShellShape.WALL_TALL || s == ShellShape.WALL_TALL
            || e == ShellShape.WALL_TALL || w == ShellShape.WALL_TALL) ? y1 : lowTop);

        final float cx0 = bx + 0.5f - coreHalf;
        final float cx1 = bx + 0.5f + coreHalf;
        final float cz0 = bz + 0.5f - coreHalf;
        final float cz1 = bz + 0.5f + coreHalf;
        boxes.add(new SubBox(cx0, y0, cz0, cx1, coreTop, cz1, topArgb, sideArgb, flags));

        final float armHalf = 3f * INV16;
        if (n != ShellShape.WALL_NONE) {
            final float h = n == ShellShape.WALL_TALL ? y1 : lowTop;
            boxes.add(new SubBox(bx + 0.5f - armHalf, y0, bz, bx + 0.5f + armHalf, h, cz0, topArgb, sideArgb, flags));
        }
        if (s != ShellShape.WALL_NONE) {
            final float h = s == ShellShape.WALL_TALL ? y1 : lowTop;
            boxes.add(new SubBox(bx + 0.5f - armHalf, y0, cz1, bx + 0.5f + armHalf, h, bz + 1f, topArgb, sideArgb, flags));
        }
        if (w != ShellShape.WALL_NONE) {
            final float h = w == ShellShape.WALL_TALL ? y1 : lowTop;
            boxes.add(new SubBox(bx, y0, bz + 0.5f - armHalf, cx0, h, bz + 0.5f + armHalf, topArgb, sideArgb, flags));
        }
        if (e != ShellShape.WALL_NONE) {
            final float h = e == ShellShape.WALL_TALL ? y1 : lowTop;
            boxes.add(new SubBox(cx1, y0, bz + 0.5f - armHalf, bx + 1f, h, bz + 0.5f + armHalf, topArgb, sideArgb, flags));
        }
    }

    private static void expandDecorSmall(
        final List<SubBox> boxes,
        final int meta,
        final float bx, final float by, final float bz,
        final int topArgb, final int sideArgb, final byte flags
    ) {
        final int subtype = meta & 0x7;
        final boolean wall = (meta & (1 << 3)) != 0;
        final int facing = (meta >>> 4) & 0x3;
        final float h = ((meta >>> 6) & 0xF) > 0 ? (((meta >>> 6) & 0xF) + 1) * INV16 : 10f * INV16;

        switch (subtype) {
            case ShellShape.DECOR_TORCH: {
                float cx = bx + 0.5f;
                float cz = bz + 0.5f;
                float yBase = by;
                if (wall) {
                    yBase = by + 3f * INV16;
                    switch (facing) {
                        case ShellShape.FACE_NORTH: cz = bz + 13f * INV16; break;
                        case ShellShape.FACE_SOUTH: cz = bz + 3f * INV16; break;
                        case ShellShape.FACE_EAST:  cx = bx + 3f * INV16; break;
                        default:                    cx = bx + 13f * INV16; break;
                    }
                }
                boxes.add(new SubBox(
                    cx - 1.5f * INV16, yBase, cz - 1.5f * INV16,
                    cx + 1.5f * INV16, Math.min(by + 1f, yBase + 10f * INV16), cz + 1.5f * INV16,
                    topArgb, sideArgb, (byte) (flags | ChunkShell.FLAG_EMISSIVE)
                ));
                break;
            }
            case ShellShape.DECOR_HANGING_LANTERN:
                boxes.add(new SubBox(
                    bx + 5f * INV16, by + 2f * INV16, bz + 5f * INV16,
                    bx + 11f * INV16, by + 11f * INV16, bz + 11f * INV16,
                    topArgb, sideArgb, (byte) (flags | ChunkShell.FLAG_EMISSIVE)
                ));
                break;
            case ShellShape.DECOR_STANDING_LANTERN:
                boxes.add(new SubBox(
                    bx + 5f * INV16, by, bz + 5f * INV16,
                    bx + 11f * INV16, by + 9f * INV16, bz + 11f * INV16,
                    topArgb, sideArgb, (byte) (flags | ChunkShell.FLAG_EMISSIVE)
                ));
                break;
            case ShellShape.DECOR_CHEST:
                boxes.add(new SubBox(
                    bx + 1f * INV16, by, bz + 1f * INV16,
                    bx + 15f * INV16, by + 14f * INV16, bz + 15f * INV16,
                    topArgb, sideArgb, flags
                ));
                break;
            default:
                boxes.add(new SubBox(
                    bx + 3f * INV16, by, bz + 3f * INV16,
                    bx + 13f * INV16, by + h, bz + 13f * INV16,
                    topArgb, sideArgb, flags
                ));
                break;
        }
    }

    private static void expandThinCover(
        final List<SubBox> boxes,
        final int meta,
        final float bx, final float by, final float bz,
        final int topArgb, final int sideArgb, final byte flags
    ) {
        final int mask = meta & 0x3F;
        final float t = INV16;
        if (mask == 0 || (mask & ShellShape.COVER_DOWN) != 0) {
            boxes.add(new SubBox(bx, by, bz, bx + 1f, by + t, bz + 1f, topArgb, sideArgb, flags));
        }
        if ((mask & ShellShape.COVER_UP) != 0) {
            boxes.add(new SubBox(bx, by + 1f - t, bz, bx + 1f, by + 1f, bz + 1f, topArgb, sideArgb, flags));
        }
        if ((mask & ShellShape.COVER_NORTH) != 0) {
            boxes.add(new SubBox(bx, by, bz, bx + 1f, by + 1f, bz + t, topArgb, sideArgb, flags));
        }
        if ((mask & ShellShape.COVER_SOUTH) != 0) {
            boxes.add(new SubBox(bx, by, bz + 1f - t, bx + 1f, by + 1f, bz + 1f, topArgb, sideArgb, flags));
        }
        if ((mask & ShellShape.COVER_WEST) != 0) {
            boxes.add(new SubBox(bx, by, bz, bx + t, by + 1f, bz + 1f, topArgb, sideArgb, flags));
        }
        if ((mask & ShellShape.COVER_EAST) != 0) {
            boxes.add(new SubBox(bx + 1f - t, by, bz, bx + 1f, by + 1f, bz + 1f, topArgb, sideArgb, flags));
        }
    }
}
