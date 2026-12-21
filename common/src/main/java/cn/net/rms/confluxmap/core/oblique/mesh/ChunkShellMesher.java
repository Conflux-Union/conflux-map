package cn.net.rms.confluxmap.core.oblique.mesh;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.ShellShapeGeometry;
import cn.net.rms.confluxmap.core.oblique.CompositeColumnView;
import cn.net.rms.confluxmap.core.oblique.ObliqueColumnSource;
import java.util.Arrays;

/**
 * Pure-Java static 3D mesh builder for Full Mode (Section 5.2/5.3) producing compact
 * {@link ChunkMeshData} buffers from {@link ChunkShell}s, K=1 columns, and predicted terrain.
 *
 * <ul>
 *   <li><b>Detail mode (LOD 0)</b>: expands real {@link ChunkShell} geometry through
 *       {@link ShellShapeGeometry} with neighbor-aware vertical interval culling between adjacent
 *       opaque full-cube layers, Minecraft-style 4-level corner ambient occlusion, and packed
 *       block light. Chunks without a real shell fall back to a K=1 heightfield mesh (including a
 *       2-layer translucent water surface over an opaque riverbed/seafloor).</li>
 *   <li><b>Coarse mode (LOD 1-4)</b>: downsamples K=1/predicted columns at stride {@code 2^lod}
 *       into a simplified heightfield mesh and never queries {@link ObliqueColumnSource#getShell}
 *       (never touching Frame 2 shells), matching Lite Mode's memory discipline.</li>
 * </ul>
 *
 * <p>All entry points are stateless and thread-safe: reusable scratch storage is held per thread
 * in a {@link ThreadLocal} and cleared/released after every mesh build.
 */
public final class ChunkShellMesher {
    public static final int MIN_LOD = 0;
    public static final int MAX_LOD = 4;

    private static final int K1_BORDER = 1;
    private static final int K1_GRID = 16 + K1_BORDER * 2; // 18 (chunk plus +/-1 block border)
    private static final float K1_SKIRT_DEPTH = 8.0f;
    private static final int PREDICTED_TRUNK_TOP_ARGB = 0xFF7A5D3A;
    private static final int PREDICTED_TRUNK_SIDE_ARGB = 0xFF6B5132;
    private static final float EPS = 1e-4f;

    private static final ThreadLocal<Scratch> THREAD_SCRATCH =
        ThreadLocal.withInitial(Scratch::new);

    private ChunkShellMesher() {
    }

    /** Builds the detail (LOD 0) mesh for one 16x16 chunk. */
    public static ChunkMeshData meshDetail(
        final ObliqueColumnSource view,
        final int chunkX,
        final int chunkZ
    ) {
        return meshChunk(view, chunkX, chunkZ, 0);
    }

    /** Builds the coarse heightfield mesh for LOD 1-4 (stride {@code 2^lod} blocks). */
    public static ChunkMeshData meshCoarse(
        final ObliqueColumnSource view,
        final int chunkX,
        final int chunkZ,
        final int lod
    ) {
        if (lod < 1 || lod > MAX_LOD) {
            throw new IllegalArgumentException("Coarse LOD must be 1.." + MAX_LOD + ": " + lod);
        }
        return meshChunk(view, chunkX, chunkZ, lod);
    }

    /**
     * Builds the mesh for one chunk at {@code lod}. LOD 0 uses detail mode; LOD 1-4 use the
     * coarse heightfield path.
     */
    public static ChunkMeshData meshChunk(
        final ObliqueColumnSource view,
        final int chunkX,
        final int chunkZ,
        final int lod
    ) {
        if (view == null) {
            throw new NullPointerException("view");
        }
        if (lod < MIN_LOD || lod > MAX_LOD) {
            throw new IllegalArgumentException("LOD out of range: " + lod);
        }
        final Scratch scratch = THREAD_SCRATCH.get();
        try {
            if (lod == 0) {
                final ChunkShell shell = view.getShell(chunkX, chunkZ);
                if (shell != null) {
                    if (shell.isEmpty()) {
                        return ChunkMeshData.empty(chunkX * 16, 0, chunkZ * 16, 0);
                    }
                    meshShellDetail(scratch, view, shell, chunkX, chunkZ);
                } else {
                    meshK1Detail(scratch, view, chunkX, chunkZ);
                }
            } else {
                meshCoarse(scratch, view, chunkX, chunkZ, lod);
            }
            return scratch.finish(lod);
        } finally {
            scratch.release();
        }
    }

    // ------------------------------------------------------------------------------------
    // Detail shell meshing
    // ------------------------------------------------------------------------------------

    private static void meshShellDetail(
        final Scratch s,
        final ObliqueColumnSource view,
        final ChunkShell shell,
        final int chunkX,
        final int chunkZ
    ) {
        s.resetFor(view, Scratch.MODE_SHELL, chunkX, chunkZ);
        s.centerShell = shell;
        final int baseWx = chunkX * 16;
        final int baseWz = chunkZ * 16;
        final int chunkWater = shell.chunkWaterArgb();

        for (int lz = 0; lz < 16; lz++) {
            final int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                final int colIdx = (lz << 4) | lx;
                final int start = shell.columnStart(colIdx);
                final int end = shell.columnEnd(colIdx);
                if (start == end) {
                    continue;
                }
                final int wx = baseWx + lx;
                for (int i = start; i < end; i++) {
                    final ShellShape shape = shell.nodeShape(i);
                    final int meta = shell.nodeMeta(i);
                    final byte flags = shell.nodeFlags(i);
                    final int topArgb = shell.nodeTopArgb(i);
                    final int sideArgb = shell.nodeSideArgb(i);
                    int blockLight = shell.nodeBlockLight(i);
                    if ((flags & ChunkShell.FLAG_EMISSIVE) != 0) {
                        blockLight = Math.max(14, blockLight);
                    }
                    if (shape == ShellShape.FULL_CUBE
                        && (flags & ChunkShell.FLAG_WATERLOGGED) == 0) {
                        s.emitShellFullCube(
                            shell, colIdx, start, end, i, wx, wz,
                            topArgb, sideArgb, flags, blockLight
                        );
                    } else {
                        final ShellShapeGeometry.ShapeGeometry geom = ShellShapeGeometry.expand(
                            shape, meta, wx, shell.nodeYBottom(i), shell.nodeYTop(i), wz,
                            topArgb, sideArgb, flags, chunkWater
                        );
                        for (final ShellShapeGeometry.SubBox box : geom.boxes()) {
                            s.emitSubBox(box, blockLight);
                        }
                        for (final ShellShapeGeometry.Quad quad : geom.quads()) {
                            s.emitShellQuad(quad, blockLight);
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // K=1 / predicted detail fallback
    // ------------------------------------------------------------------------------------

    private static void meshK1Detail(
        final Scratch s,
        final ObliqueColumnSource view,
        final int chunkX,
        final int chunkZ
    ) {
        s.resetFor(view, Scratch.MODE_K1, chunkX, chunkZ);
        final int baseWx = chunkX * 16;
        final int baseWz = chunkZ * 16;
        for (int dz = -K1_BORDER; dz < 16 + K1_BORDER; dz++) {
            final int wz = baseWz + dz;
            for (int dx = -K1_BORDER; dx < 16 + K1_BORDER; dx++) {
                CompositeColumnView.K1Column col = view.sampleK1(baseWx + dx, wz);
                if (col == null) {
                    col = CompositeColumnView.K1Column.UNKNOWN;
                }
                s.k1Grid[(dz + K1_BORDER) * K1_GRID + (dx + K1_BORDER)] = col;
            }
        }
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                final CompositeColumnView.K1Column col = s.k1GridCell(lx, lz);
                if (col == null || !col.valid() || col.voidColumn()) {
                    continue;
                }
                final int wx = baseWx + lx;
                final int wz = baseWz + lz;
                if (col.water()) {
                    s.emitK1SolidColumn(
                        lx, lz, wx, wz, col.floorY(),
                        col.floorArgb(), CompositeColumnView.darkenSide(col.floorArgb()), 0
                    );
                    s.emitK1WaterColumn(
                        lx, lz, wx, wz, col.surfaceY(), col.floorY(),
                        col.topArgb(), col.sideArgb(), col.blockLight()
                    );
                } else if (col.floorY() < col.surfaceY() && col.surfaceY() - col.floorY() >= 2) {
                    s.emitK1PredictedTreeColumn(lx, lz, wx, wz, col);
                } else {
                    s.emitK1SolidColumn(
                        lx, lz, wx, wz, col.surfaceY(),
                        col.topArgb(), col.sideArgb(), col.blockLight()
                    );
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // Coarse heightfield meshing (LOD 1-4)
    // ------------------------------------------------------------------------------------

    private static void meshCoarse(
        final Scratch s,
        final ObliqueColumnSource view,
        final int chunkX,
        final int chunkZ,
        final int lod
    ) {
        s.resetFor(view, Scratch.MODE_COARSE, chunkX, chunkZ);
        final int stride = 1 << lod;
        final int cells = 16 / stride;
        final int gridSize = cells + 2;
        s.coarseStride = stride;
        s.coarseCells = cells;
        s.coarseGridSize = gridSize;
        s.coarseOriginX = chunkX * 16;
        s.coarseOriginZ = chunkZ * 16;

        for (int ez = 0; ez < gridSize; ez++) {
            final int cellJ = ez - 1;
            final int sampleWz = s.coarseOriginZ + cellJ * stride + (stride >> 1);
            for (int ex = 0; ex < gridSize; ex++) {
                final int cellI = ex - 1;
                final int sampleWx = s.coarseOriginX + cellI * stride + (stride >> 1);
                CompositeColumnView.K1Column col = view.sampleK1(sampleWx, sampleWz);
                if (col == null) {
                    col = CompositeColumnView.K1Column.UNKNOWN;
                }
                s.coarseGrid[ez * gridSize + ex] = col;
            }
        }

        for (int j = 0; j < cells; j++) {
            for (int i = 0; i < cells; i++) {
                final CompositeColumnView.K1Column col = s.coarseGridCell(i, j);
                if (col == null || !col.valid() || col.voidColumn()) {
                    continue;
                }
                s.emitCoarseCell(i, j, col);
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // Per-thread scratch
    // ------------------------------------------------------------------------------------

    /**
     * Reusable per-thread scratch storage for geometry emission, AO queries, and index assembly.
     * Public only so callers can size/inspect pool behavior; not intended for direct mutation.
     */
    public static final class Scratch {
        static final int MODE_SHELL = 0;
        static final int MODE_K1 = 1;
        static final int MODE_COARSE = 2;

        private static final int COARSE_MAX_GRID = 10 * 10; // LOD 1: (8 + 2)^2

        int[] vertexInts = new int[256 * MeshVertexFormat.VERTEX_INTS];
        int vertexCount;
        int[] opaqueIndices = new int[512];
        int opaqueIndexCount;
        int[] translucentIndices = new int[256];
        int translucentIndexCount;

        ObliqueColumnSource view;
        int mode;
        int chunkX;
        int chunkZ;
        int originX;
        int originY;
        int originZ;

        ChunkShell centerShell;
        final ChunkShell[] aoShells = new ChunkShell[9];
        final boolean[] aoShellLoaded = new boolean[9];

        final CompositeColumnView.K1Column[] k1Grid =
            new CompositeColumnView.K1Column[K1_GRID * K1_GRID];

        int coarseStride;
        int coarseCells;
        int coarseGridSize;
        int coarseOriginX;
        int coarseOriginZ;
        final CompositeColumnView.K1Column[] coarseGrid =
            new CompositeColumnView.K1Column[COARSE_MAX_GRID];

        final int[] coverA = new int[ChunkShell.MAX_LAYERS_PER_COL_WIRE];
        final int[] coverB = new int[ChunkShell.MAX_LAYERS_PER_COL_WIRE];

        void resetFor(
            final ObliqueColumnSource view,
            final int mode,
            final int chunkX,
            final int chunkZ
        ) {
            this.view = view;
            this.mode = mode;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.originX = chunkX * 16;
            this.originY = 0;
            this.originZ = chunkZ * 16;
            this.vertexCount = 0;
            this.opaqueIndexCount = 0;
            this.translucentIndexCount = 0;
            this.centerShell = null;
            Arrays.fill(aoShellLoaded, false);
            Arrays.fill(aoShells, null);
        }

        void release() {
            this.view = null;
            this.centerShell = null;
            Arrays.fill(aoShellLoaded, false);
            Arrays.fill(aoShells, null);
            Arrays.fill(k1Grid, null);
            Arrays.fill(coarseGrid, null);
        }

        ChunkMeshData finish(final int lod) {
            return ChunkMeshData.build(
                originX, originY, originZ, lod,
                vertexInts, vertexCount,
                opaqueIndices, opaqueIndexCount,
                translucentIndices, translucentIndexCount
            );
        }

        // ---- Vertex / index emission ---------------------------------------------------

        private int appendVertex(
            final float worldX,
            final float worldY,
            final float worldZ,
            final int attributes,
            final int argb
        ) {
            final int index = vertexCount++;
            final int base = index * MeshVertexFormat.VERTEX_INTS;
            if (base + MeshVertexFormat.VERTEX_INTS > vertexInts.length) {
                vertexInts = Arrays.copyOf(
                    vertexInts,
                    Math.max(vertexInts.length * 2, base + MeshVertexFormat.VERTEX_INTS)
                );
            }
            vertexInts[base] = Float.floatToRawIntBits(worldX - originX);
            vertexInts[base + 1] = Float.floatToRawIntBits(worldY - originY);
            vertexInts[base + 2] = Float.floatToRawIntBits(worldZ - originZ);
            vertexInts[base + 3] = attributes;
            vertexInts[base + 4] = argb;
            return index;
        }

        private void appendQuadIndices(
            final boolean translucent,
            final int v0,
            final int v1,
            final int v2,
            final int v3
        ) {
            if (translucent) {
                if (translucentIndexCount + 6 > translucentIndices.length) {
                    translucentIndices = Arrays.copyOf(
                        translucentIndices, Math.max(translucentIndices.length * 2, translucentIndexCount + 6)
                    );
                }
                final int c = translucentIndexCount;
                translucentIndices[c] = v0;
                translucentIndices[c + 1] = v1;
                translucentIndices[c + 2] = v2;
                translucentIndices[c + 3] = v0;
                translucentIndices[c + 4] = v2;
                translucentIndices[c + 5] = v3;
                translucentIndexCount = c + 6;
            } else {
                if (opaqueIndexCount + 6 > opaqueIndices.length) {
                    opaqueIndices = Arrays.copyOf(
                        opaqueIndices, Math.max(opaqueIndices.length * 2, opaqueIndexCount + 6)
                    );
                }
                final int c = opaqueIndexCount;
                opaqueIndices[c] = v0;
                opaqueIndices[c + 1] = v1;
                opaqueIndices[c + 2] = v2;
                opaqueIndices[c + 3] = v0;
                opaqueIndices[c + 4] = v2;
                opaqueIndices[c + 5] = v3;
                opaqueIndexCount = c + 6;
            }
        }

        /**
         * Emits one axis-aligned face of the box {@code [x0..x1] x [y0..y1] x [z0..z1]} with
         * per-vertex ambient occlusion and deterministic face shading. Top faces use
         * {@code topArgb}; all other faces use {@code sideArgb}.
         */
        void emitFace(
            final int faceDir,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final int topArgb,
            final int sideArgb,
            final int blockLight,
            final int attrFlags
        ) {
            final int baseColor = faceDir == MeshVertexFormat.FACE_POS_Y ? topArgb : sideArgb;
            final int shaded = MeshVertexFormat.shadeArgbForFace(baseColor, faceDir);
            final int light = Math.max(0, Math.min(15, blockLight));
            final boolean translucent = (attrFlags & MeshVertexFormat.ATTR_TRANSLUCENT) != 0;

            final int v0;
            final int v1;
            final int v2;
            final int v3;
            switch (faceDir) {
                case MeshVertexFormat.FACE_POS_X:
                    v0 = addFaceVertex(faceDir, x1, y0, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v1 = addFaceVertex(faceDir, x1, y0, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v2 = addFaceVertex(faceDir, x1, y1, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v3 = addFaceVertex(faceDir, x1, y1, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    break;
                case MeshVertexFormat.FACE_NEG_X:
                    v0 = addFaceVertex(faceDir, x0, y0, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v1 = addFaceVertex(faceDir, x0, y0, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v2 = addFaceVertex(faceDir, x0, y1, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v3 = addFaceVertex(faceDir, x0, y1, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    break;
                case MeshVertexFormat.FACE_POS_Y:
                    v0 = addFaceVertex(faceDir, x0, y1, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v1 = addFaceVertex(faceDir, x0, y1, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v2 = addFaceVertex(faceDir, x1, y1, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v3 = addFaceVertex(faceDir, x1, y1, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    break;
                case MeshVertexFormat.FACE_NEG_Y:
                    v0 = addFaceVertex(faceDir, x0, y0, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v1 = addFaceVertex(faceDir, x1, y0, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v2 = addFaceVertex(faceDir, x1, y0, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v3 = addFaceVertex(faceDir, x0, y0, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    break;
                case MeshVertexFormat.FACE_POS_Z:
                    v0 = addFaceVertex(faceDir, x0, y0, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v1 = addFaceVertex(faceDir, x1, y0, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v2 = addFaceVertex(faceDir, x1, y1, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v3 = addFaceVertex(faceDir, x0, y1, z1, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    break;
                case MeshVertexFormat.FACE_NEG_Z:
                    v0 = addFaceVertex(faceDir, x1, y0, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v1 = addFaceVertex(faceDir, x0, y0, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v2 = addFaceVertex(faceDir, x0, y1, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    v3 = addFaceVertex(faceDir, x1, y1, z0, x0, y0, z0, x1, y1, z1, shaded, light, attrFlags);
                    break;
                default:
                    throw new IllegalArgumentException("Invalid box faceDir: " + faceDir);
            }
            appendQuadIndices(translucent, v0, v1, v2, v3);
        }

        private int addFaceVertex(
            final int faceDir,
            final float vx, final float vy, final float vz,
            final float boxX0, final float boxY0, final float boxZ0,
            final float boxX1, final float boxY1, final float boxZ1,
            final int shaded,
            final int light,
            final int attrFlags
        ) {
            final int ao = computeAo(faceDir, vx, vy, vz, boxX0, boxY0, boxZ0, boxX1, boxY1, boxZ1);
            final int attrs = MeshVertexFormat.packAttributes(faceDir, ao, light, attrFlags);
            return appendVertex(vx, vy, vz, attrs, shaded);
        }

        private int computeAo(
            final int faceDir,
            final float vx, final float vy, final float vz,
            final float minX, final float minY, final float minZ,
            final float maxX, final float maxY, final float maxZ
        ) {
            if (faceDir > MeshVertexFormat.FACE_NEG_Z) {
                return 3; // diagonal cutout quads: un-occluded
            }
            final int nAxis;
            final int nSign;
            final float plane;
            switch (faceDir) {
                case MeshVertexFormat.FACE_POS_X: nAxis = 0; nSign = 1; plane = maxX; break;
                case MeshVertexFormat.FACE_NEG_X: nAxis = 0; nSign = -1; plane = minX; break;
                case MeshVertexFormat.FACE_POS_Y: nAxis = 1; nSign = 1; plane = maxY; break;
                case MeshVertexFormat.FACE_NEG_Y: nAxis = 1; nSign = -1; plane = minY; break;
                case MeshVertexFormat.FACE_POS_Z: nAxis = 2; nSign = 1; plane = maxZ; break;
                default: nAxis = 2; nSign = -1; plane = minZ; break;
            }
            final int baseN;
            if (nSign > 0) {
                baseN = isIntegerBoundary(plane) ? Math.round(plane) - 1 : (int) Math.floor(plane);
            } else {
                baseN = isIntegerBoundary(plane) ? Math.round(plane) : (int) Math.floor(plane);
            }
            final int outN = baseN + nSign;

            final float v1;
            final float v2;
            final float max1;
            final float max2;
            if (nAxis == 0) {
                v1 = vy; v2 = vz; max1 = maxY; max2 = maxZ;
            } else if (nAxis == 1) {
                v1 = vx; v2 = vz; max1 = maxX; max2 = maxZ;
            } else {
                v1 = vx; v2 = vy; max1 = maxX; max2 = maxY;
            }

            final int b1;
            final int o1;
            if (isIntegerBoundary(v1)) {
                if (Math.abs(v1 - max1) < EPS) {
                    b1 = Math.round(v1) - 1;
                    o1 = 1;
                } else {
                    b1 = Math.round(v1);
                    o1 = -1;
                }
            } else {
                b1 = (int) Math.floor(v1);
                o1 = (v1 - b1) >= 0.5f ? 1 : -1;
            }
            final int b2;
            final int o2;
            if (isIntegerBoundary(v2)) {
                if (Math.abs(v2 - max2) < EPS) {
                    b2 = Math.round(v2) - 1;
                    o2 = 1;
                } else {
                    b2 = Math.round(v2);
                    o2 = -1;
                }
            } else {
                b2 = (int) Math.floor(v2);
                o2 = (v2 - b2) >= 0.5f ? 1 : -1;
            }

            final boolean s1;
            final boolean s2;
            final boolean corner;
            if (nAxis == 0) {
                s1 = isSolid(outN, b1 + o1, b2);
                s2 = isSolid(outN, b1, b2 + o2);
                corner = isSolid(outN, b1 + o1, b2 + o2);
            } else if (nAxis == 1) {
                s1 = isSolid(b1 + o1, outN, b2);
                s2 = isSolid(b1, outN, b2 + o2);
                corner = isSolid(b1 + o1, outN, b2 + o2);
            } else {
                s1 = isSolid(b1 + o1, b2, outN);
                s2 = isSolid(b1, b2 + o2, outN);
                corner = isSolid(b1 + o1, b2 + o2, outN);
            }
            if (s1 && s2) {
                return 0;
            }
            final int level = 3 - ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (corner ? 1 : 0));
            return Math.max(0, level);
        }

        private static boolean isIntegerBoundary(final float v) {
            return Math.abs(v - Math.rint(v)) < EPS;
        }

        // ---- Solid/occlusion queries ---------------------------------------------------

        boolean isSolid(final int wx, final int wy, final int wz) {
            if (mode == MODE_SHELL) {
                return isSolidShell(wx, wy, wz);
            }
            if (mode == MODE_K1) {
                return isSolidK1(wx, wy, wz);
            }
            return isSolidCoarse(wx, wy, wz);
        }

        private boolean isSolidShell(final int wx, final int wy, final int wz) {
            final int cx = Math.floorDiv(wx, 16);
            final int cz = Math.floorDiv(wz, 16);
            final ChunkShell shell = shellFor(cx, cz);
            if (shell == null) {
                if (cx == chunkX && cz == chunkZ) {
                    return false;
                }
                final CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                return col != null && col.valid() && !col.voidColumn()
                    && wy <= (col.water() ? col.floorY() : col.surfaceY());
            }
            if (shell.isEmpty()) {
                return false;
            }
            final int lx = Math.floorMod(wx, 16);
            final int lz = Math.floorMod(wz, 16);
            final int colIdx = (lz << 4) | lx;
            final int start = shell.columnStart(colIdx);
            final int end = shell.columnEnd(colIdx);
            for (int i = start; i < end; i++) {
                if (wy >= shell.nodeYBottom(i) && wy <= shell.nodeYTop(i)) {
                    return isOccluderNode(shell, i);
                }
            }
            return false;
        }

        private boolean isSolidK1(final int wx, final int wy, final int wz) {
            final int relX = wx - (chunkX * 16);
            final int relZ = wz - (chunkZ * 16);
            final CompositeColumnView.K1Column col;
            if (relX >= -K1_BORDER && relX < 16 + K1_BORDER
                && relZ >= -K1_BORDER && relZ < 16 + K1_BORDER) {
                col = k1Grid[(relZ + K1_BORDER) * K1_GRID + (relX + K1_BORDER)];
            } else {
                col = view.sampleK1(wx, wz);
            }
            return col != null && col.valid() && !col.voidColumn()
                && wy <= (col.water() ? col.floorY() : col.surfaceY());
        }

        private boolean isSolidCoarse(final int wx, final int wy, final int wz) {
            final int ex = Math.floorDiv(wx - coarseOriginX, coarseStride) + 1;
            final int ez = Math.floorDiv(wz - coarseOriginZ, coarseStride) + 1;
            if (ex < 0 || ex >= coarseGridSize || ez < 0 || ez >= coarseGridSize) {
                return false;
            }
            final CompositeColumnView.K1Column col = coarseGrid[ez * coarseGridSize + ex];
            return col != null && col.valid() && !col.voidColumn()
                && wy <= (col.water() ? col.floorY() : col.surfaceY());
        }

        private ChunkShell shellFor(final int cx, final int cz) {
            final int dx = cx - chunkX;
            final int dz = cz - chunkZ;
            if (dx < -1 || dx > 1 || dz < -1 || dz > 1) {
                return view.getShell(cx, cz);
            }
            final int slot = (dz + 1) * 3 + (dx + 1);
            if (!aoShellLoaded[slot]) {
                aoShells[slot] = (dx == 0 && dz == 0) ? centerShell : view.getShell(cx, cz);
                aoShellLoaded[slot] = true;
            }
            return aoShells[slot];
        }

        private CompositeColumnView.K1Column k1GridCell(final int lx, final int lz) {
            return k1Grid[(lz + K1_BORDER) * K1_GRID + (lx + K1_BORDER)];
        }

        private CompositeColumnView.K1Column coarseGridCell(final int i, final int j) {
            return coarseGrid[(j + 1) * coarseGridSize + (i + 1)];
        }

        private static boolean isOccluderNode(final ChunkShell shell, final int i) {
            final byte flags = shell.nodeFlags(i);
            if ((flags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT)) != 0) {
                return false;
            }
            switch (shell.nodeShape(i)) {
                case FULL_CUBE:
                case SLAB_BOTTOM:
                case SLAB_TOP:
                case SNOW_LAYER:
                case STAIRS:
                case WALL:
                    return true;
                default:
                    return false;
            }
        }

        private static boolean isOpaqueFullCubeNode(final ChunkShell shell, final int i) {
            if (shell.nodeShape(i) != ShellShape.FULL_CUBE) {
                return false;
            }
            final byte flags = shell.nodeFlags(i);
            return (flags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT)) == 0;
        }

        // ---- Shell emission ------------------------------------------------------------

        private static int attrFlagsForShellFlags(final byte flags) {
            int attrFlags = 0;
            if ((flags & ChunkShell.FLAG_TRANSLUCENT) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_TRANSLUCENT;
            }
            if ((flags & ChunkShell.FLAG_FLUID) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_FLUID;
            }
            if ((flags & ChunkShell.FLAG_EMISSIVE) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_EMISSIVE;
            }
            return attrFlags;
        }

        void emitShellFullCube(
            final ChunkShell shell,
            final int colIdx,
            final int colStart,
            final int colEnd,
            final int nodeIndex,
            final int wx,
            final int wz,
            final int topArgb,
            final int sideArgb,
            final byte nodeFlags,
            final int blockLight
        ) {
            final float x0 = wx;
            final float x1 = wx + 1.0f;
            final float z0 = wz;
            final float z1 = wz + 1.0f;
            final int y0 = shell.nodeYBottom(nodeIndex);
            final int y1 = shell.nodeYTop(nodeIndex) + 1;
            final int attrFlags = attrFlagsForShellFlags(nodeFlags);
            final boolean opaque = (nodeFlags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT)) == 0;

            boolean cullTop = false;
            boolean cullBottom = false;
            if (opaque) {
                if (nodeIndex > colStart) {
                    final int above = nodeIndex - 1;
                    if (shell.nodeYBottom(above) == shell.nodeYTop(nodeIndex) + 1
                        && isOpaqueFullCubeNode(shell, above)) {
                        cullTop = true;
                    }
                }
                if (nodeIndex + 1 < colEnd) {
                    final int below = nodeIndex + 1;
                    if (shell.nodeYTop(below) == shell.nodeYBottom(nodeIndex) - 1
                        && isOpaqueFullCubeNode(shell, below)) {
                        cullBottom = true;
                    }
                }
            }
            if (!cullTop) {
                emitFace(MeshVertexFormat.FACE_POS_Y, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags);
            }
            if (!cullBottom) {
                emitFace(MeshVertexFormat.FACE_NEG_Y, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags);
            }

            for (int d = 0; d < 4; d++) {
                final int dx;
                final int dz;
                final int faceDir;
                switch (d) {
                    case 0: dx = 1; dz = 0; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: dx = -1; dz = 0; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: dx = 0; dz = 1; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: dx = 0; dz = -1; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                if (!opaque) {
                    emitFace(faceDir, x0, y0, z0, x1, y1, z1, topArgb, sideArgb, blockLight, attrFlags);
                    continue;
                }
                final int nwx = wx + dx;
                final int nwz = wz + dz;
                final ChunkShell nShell = shellFor(Math.floorDiv(nwx, 16), Math.floorDiv(nwz, 16));
                int coverCount = 0;
                if (nShell != null && !nShell.isEmpty()) {
                    final int nlx = Math.floorMod(nwx, 16);
                    final int nlz = Math.floorMod(nwz, 16);
                    final int nCol = (nlz << 4) | nlx;
                    final int ns = nShell.columnStart(nCol);
                    final int ne = nShell.columnEnd(nCol);
                    for (int j = ns; j < ne && coverCount < coverA.length; j++) {
                        if (!isOpaqueFullCubeNode(nShell, j)) {
                            continue;
                        }
                        final int a = Math.max(y0, nShell.nodeYBottom(j));
                        final int b = Math.min(y1, nShell.nodeYTop(j) + 1);
                        if (b > a) {
                            coverA[coverCount] = a;
                            coverB[coverCount] = b;
                            coverCount++;
                        }
                    }
                }
                for (int p = 1; p < coverCount; p++) {
                    final int ka = coverA[p];
                    final int kb = coverB[p];
                    int q = p - 1;
                    while (q >= 0 && coverA[q] > ka) {
                        coverA[q + 1] = coverA[q];
                        coverB[q + 1] = coverB[q];
                        q--;
                    }
                    coverA[q + 1] = ka;
                    coverB[q + 1] = kb;
                }
                int cursor = y0;
                for (int p = 0; p < coverCount; p++) {
                    final int a = coverA[p];
                    final int b = coverB[p];
                    if (a > cursor) {
                        emitFace(faceDir, x0, cursor, z0, x1, a, z1,
                            topArgb, sideArgb, blockLight, attrFlags);
                    }
                    if (b > cursor) {
                        cursor = b;
                    }
                }
                if (cursor < y1) {
                    emitFace(faceDir, x0, cursor, z0, x1, y1, z1,
                        topArgb, sideArgb, blockLight, attrFlags);
                }
            }
        }

        void emitSubBox(final ShellShapeGeometry.SubBox box, final int blockLight) {
            int attrFlags = 0;
            final byte flags = box.flags();
            if ((flags & ChunkShell.FLAG_TRANSLUCENT) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_TRANSLUCENT;
            }
            if ((flags & ChunkShell.FLAG_FLUID) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_FLUID;
            }
            if ((flags & ChunkShell.FLAG_EMISSIVE) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_EMISSIVE;
            }
            final int top = box.topArgb();
            final int side = box.sideArgb();
            for (int faceDir = 0; faceDir < 6; faceDir++) {
                emitFace(faceDir, box.x0(), box.y0(), box.z0(), box.x1(), box.y1(), box.z1(),
                    top, side, blockLight, attrFlags);
            }
        }

        void emitShellQuad(final ShellShapeGeometry.Quad quad, final int blockLight) {
            final float ax = quad.x1() - quad.x0();
            final float ay = quad.y1() - quad.y0();
            final float az = quad.z1() - quad.z0();
            final float bx = quad.x3() - quad.x0();
            final float by = quad.y3() - quad.y0();
            final float bz = quad.z3() - quad.z0();
            final float nx = ay * bz - az * by;
            final float ny = az * bx - ax * bz;
            final float nz = ax * by - ay * bx;
            int dir = MeshVertexFormat.faceDirForNormal(nx, ny, nz);
            if (dir < 0) {
                dir = MeshVertexFormat.FACE_DIAG_NEG_X_POS_Z;
            }
            int attrFlags = 0;
            final byte qFlags = quad.flags();
            if (quad.doubleSided()) {
                attrFlags |= MeshVertexFormat.ATTR_DOUBLE_SIDED;
            }
            if (quad.cutout()) {
                attrFlags |= MeshVertexFormat.ATTR_CUTOUT;
            }
            if ((qFlags & ChunkShell.FLAG_TRANSLUCENT) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_TRANSLUCENT;
            }
            if ((qFlags & ChunkShell.FLAG_FLUID) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_FLUID;
            }
            if ((qFlags & ChunkShell.FLAG_EMISSIVE) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_EMISSIVE;
            }
            final boolean translucent = (attrFlags & MeshVertexFormat.ATTR_TRANSLUCENT) != 0;
            final int light = Math.max(0, Math.min(15, blockLight));

            final int frontDir = dir;
            final int frontAttrs = MeshVertexFormat.packAttributes(frontDir, 3, light, attrFlags);
            final int frontColor = MeshVertexFormat.shadeArgbForFace(quad.argb(), frontDir);
            final int f0 = appendVertex(quad.x0(), quad.y0(), quad.z0(), frontAttrs, frontColor);
            final int f1 = appendVertex(quad.x1(), quad.y1(), quad.z1(), frontAttrs, frontColor);
            final int f2 = appendVertex(quad.x2(), quad.y2(), quad.z2(), frontAttrs, frontColor);
            final int f3 = appendVertex(quad.x3(), quad.y3(), quad.z3(), frontAttrs, frontColor);
            appendQuadIndices(translucent, f0, f1, f2, f3);

            if (quad.doubleSided()) {
                final int backDir = MeshVertexFormat.oppositeFaceDir(frontDir);
                final int backAttrs = MeshVertexFormat.packAttributes(backDir, 3, light, attrFlags);
                final int backColor = MeshVertexFormat.shadeArgbForFace(quad.argb(), backDir);
                final int b0 = appendVertex(quad.x0(), quad.y0(), quad.z0(), backAttrs, backColor);
                final int b1 = appendVertex(quad.x3(), quad.y3(), quad.z3(), backAttrs, backColor);
                final int b2 = appendVertex(quad.x2(), quad.y2(), quad.z2(), backAttrs, backColor);
                final int b3 = appendVertex(quad.x1(), quad.y1(), quad.z1(), backAttrs, backColor);
                appendQuadIndices(translucent, b0, b1, b2, b3);
            }
        }

        // ---- K=1 fallback emission -----------------------------------------------------

        void emitK1PredictedTreeColumn(
            final int lx,
            final int lz,
            final int wx,
            final int wz,
            final CompositeColumnView.K1Column col
        ) {
            final int groundY = col.floorY();
            final int canopyTopY = col.surfaceY();
            final int treeHeight = canopyTopY - groundY;
            final int groundArgb = col.floorArgb();
            // 1. Underlying terrain ground column so air/trunks are visible under canopies.
            emitK1SolidColumn(
                lx, lz, wx, wz, groundY,
                groundArgb, CompositeColumnView.darkenSide(groundArgb), 0
            );

            // 2. Floating leafy canopy crown (top 2-3 blocks of the stylized tree).
            final int canopyThickness = treeHeight >= 5 ? 3 : 2;
            final int canopyBottomY = Math.max(groundY + 2, canopyTopY - canopyThickness + 1);
            final float x0 = wx;
            final float x1 = wx + 1.0f;
            final float z0 = wz;
            final float z1 = wz + 1.0f;
            final float y0 = Math.min(canopyBottomY, canopyTopY);
            final float y1 = canopyTopY + 1.0f;
            final int topArgb = col.topArgb();
            final int sideArgb = col.sideArgb();
            final int light = col.blockLight();
            emitFace(MeshVertexFormat.FACE_POS_Y, x0, y0, z0, x1, y1, z1, topArgb, sideArgb, light, 0);
            emitFace(MeshVertexFormat.FACE_NEG_Y, x0, y0, z0, x1, y1, z1, sideArgb, sideArgb, light, 0);
            for (int d = 0; d < 4; d++) {
                final int dx;
                final int dz;
                final int faceDir;
                switch (d) {
                    case 0: dx = 1; dz = 0; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: dx = -1; dz = 0; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: dx = 0; dz = 1; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: dx = 0; dz = -1; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                final CompositeColumnView.K1Column nb = k1GridCell(lx + dx, lz + dz);
                if (nb != null && nb.valid() && !nb.voidColumn() && !nb.water()
                    && nb.floorY() < nb.surfaceY() && nb.surfaceY() - nb.floorY() >= 2) {
                    final int nbHeight = nb.surfaceY() - nb.floorY();
                    final int nbThickness = nbHeight >= 5 ? 3 : 2;
                    final float nbY0 = Math.min(
                        Math.max(nb.floorY() + 2, nb.surfaceY() - nbThickness + 1), nb.surfaceY()
                    );
                    final float nbY1 = nb.surfaceY() + 1.0f;
                    if (nbY0 <= y0 && nbY1 >= y1) {
                        continue;
                    }
                }
                emitFace(faceDir, x0, y0, z0, x1, y1, z1, topArgb, sideArgb, light, 0);
            }

            // 3. Visible 1x1 wooden trunk beneath canopy centers / sparse grid anchors.
            if (y0 > groundY + 1.0f && isPredictedTrunkColumn(lx, lz, wx, wz, canopyTopY)) {
                final float trunkY0 = groundY + 1.0f;
                final float trunkY1 = y0;
                emitFace(MeshVertexFormat.FACE_POS_X, x0, trunkY0, z0, x1, trunkY1, z1,
                    PREDICTED_TRUNK_TOP_ARGB, PREDICTED_TRUNK_SIDE_ARGB, 0, 0);
                emitFace(MeshVertexFormat.FACE_NEG_X, x0, trunkY0, z0, x1, trunkY1, z1,
                    PREDICTED_TRUNK_TOP_ARGB, PREDICTED_TRUNK_SIDE_ARGB, 0, 0);
                emitFace(MeshVertexFormat.FACE_POS_Z, x0, trunkY0, z0, x1, trunkY1, z1,
                    PREDICTED_TRUNK_TOP_ARGB, PREDICTED_TRUNK_SIDE_ARGB, 0, 0);
                emitFace(MeshVertexFormat.FACE_NEG_Z, x0, trunkY0, z0, x1, trunkY1, z1,
                    PREDICTED_TRUNK_TOP_ARGB, PREDICTED_TRUNK_SIDE_ARGB, 0, 0);
            }
        }

        private boolean isPredictedTrunkColumn(
            final int lx,
            final int lz,
            final int wx,
            final int wz,
            final int canopyTopY
        ) {
            boolean allNeighborsFoliage = true;
            boolean strictPeak = true;
            for (int d = 0; d < 4; d++) {
                final int dx = d == 0 ? 1 : (d == 1 ? -1 : 0);
                final int dz = d == 2 ? 1 : (d == 3 ? -1 : 0);
                final CompositeColumnView.K1Column nb = k1GridCell(lx + dx, lz + dz);
                if (nb == null || !nb.valid() || nb.voidColumn() || nb.water()
                    || nb.floorY() >= nb.surfaceY() || nb.surfaceY() - nb.floorY() < 2) {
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

        void emitK1SolidColumn(
            final int lx,
            final int lz,
            final int wx,
            final int wz,
            final int topBlockY,
            final int topArgb,
            final int sideArgb,
            final int blockLight
        ) {
            final float x0 = wx;
            final float x1 = wx + 1.0f;
            final float z0 = wz;
            final float z1 = wz + 1.0f;
            final float topY = topBlockY + 1.0f;
            emitFace(MeshVertexFormat.FACE_POS_Y, x0, topBlockY, z0, x1, topY, z1,
                topArgb, sideArgb, blockLight, 0);
            for (int d = 0; d < 4; d++) {
                final int dx;
                final int dz;
                final int faceDir;
                switch (d) {
                    case 0: dx = 1; dz = 0; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: dx = -1; dz = 0; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: dx = 0; dz = 1; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: dx = 0; dz = -1; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                final CompositeColumnView.K1Column ncol = k1GridCell(lx + dx, lz + dz);
                final float base;
                if (ncol != null && ncol.valid() && !ncol.voidColumn()) {
                    final float nTop = ncol.water() ? ncol.floorY() + 1.0f : ncol.surfaceY() + 1.0f;
                    if (topY <= nTop + EPS) {
                        continue;
                    }
                    base = nTop;
                } else {
                    base = topY - K1_SKIRT_DEPTH;
                }
                emitFace(faceDir, x0, base, z0, x1, topY, z1,
                    topArgb, sideArgb, blockLight, 0);
            }
        }

        void emitK1WaterColumn(
            final int lx,
            final int lz,
            final int wx,
            final int wz,
            final int surfaceY,
            final int floorY,
            final int topArgb,
            final int sideArgb,
            final int blockLight
        ) {
            final float x0 = wx;
            final float x1 = wx + 1.0f;
            final float z0 = wz;
            final float z1 = wz + 1.0f;
            float waterTop = surfaceY + 14.0f / 16.0f;
            final float waterBottom = floorY + 1.0f;
            if (waterTop <= waterBottom) {
                waterTop = waterBottom + 0.0625f;
            }
            final int attrFlags =
                MeshVertexFormat.ATTR_TRANSLUCENT | MeshVertexFormat.ATTR_FLUID;
            emitFace(MeshVertexFormat.FACE_POS_Y, x0, waterBottom, z0, x1, waterTop, z1,
                topArgb, sideArgb, blockLight, attrFlags);
            for (int d = 0; d < 4; d++) {
                final int dx;
                final int dz;
                final int faceDir;
                switch (d) {
                    case 0: dx = 1; dz = 0; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: dx = -1; dz = 0; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: dx = 0; dz = 1; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: dx = 0; dz = -1; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                final CompositeColumnView.K1Column ncol = k1GridCell(lx + dx, lz + dz);
                final float base;
                if (ncol != null && ncol.valid() && !ncol.voidColumn()) {
                    final float nTop = ncol.water()
                        ? ncol.surfaceY() + 14.0f / 16.0f
                        : ncol.surfaceY() + 1.0f;
                    if (waterTop <= nTop + EPS) {
                        continue;
                    }
                    base = Math.max(waterBottom, nTop);
                } else {
                    base = Math.max(waterBottom, waterTop - K1_SKIRT_DEPTH);
                }
                if (base < waterTop - EPS) {
                    emitFace(faceDir, x0, base, z0, x1, waterTop, z1,
                        topArgb, sideArgb, blockLight, attrFlags);
                }
            }
        }

        // ---- Coarse emission -----------------------------------------------------------

        void emitCoarseCell(
            final int i,
            final int j,
            final CompositeColumnView.K1Column col
        ) {
            final int stride = coarseStride;
            final float x0 = coarseOriginX + i * stride;
            final float x1 = x0 + stride;
            final float z0 = coarseOriginZ + j * stride;
            final float z1 = z0 + stride;
            final boolean water = col.water();
            final float topY = water ? col.surfaceY() + 14.0f / 16.0f : col.surfaceY() + 1.0f;
            final int attrFlags = water
                ? (MeshVertexFormat.ATTR_TRANSLUCENT | MeshVertexFormat.ATTR_FLUID)
                : 0;
            final int light = col.blockLight();
            final int topArgb = col.topArgb();
            final int sideArgb = col.sideArgb();
            emitFace(MeshVertexFormat.FACE_POS_Y, x0, topY - 1.0f, z0, x1, topY, z1,
                topArgb, sideArgb, light, attrFlags);
            for (int d = 0; d < 4; d++) {
                final int di;
                final int dj;
                final int faceDir;
                switch (d) {
                    case 0: di = 1; dj = 0; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: di = -1; dj = 0; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: di = 0; dj = 1; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: di = 0; dj = -1; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                final CompositeColumnView.K1Column ncol = coarseGridCell(i + di, j + dj);
                final float base;
                if (ncol != null && ncol.valid() && !ncol.voidColumn()) {
                    final float nTop = ncol.water()
                        ? ncol.surfaceY() + 14.0f / 16.0f
                        : ncol.surfaceY() + 1.0f;
                    if (topY <= nTop + EPS) {
                        continue;
                    }
                    base = nTop;
                } else {
                    base = topY - Math.max(6.0f, stride * 2.0f);
                }
                emitFace(faceDir, x0, base, z0, x1, topY, z1,
                    topArgb, sideArgb, light, attrFlags);
            }
        }
    }
}
