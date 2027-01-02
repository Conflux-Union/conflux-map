package cn.net.rms.confluxmap.core.oblique.mesh;

import cn.net.rms.confluxmap.core.model.BlockTextureRegistry;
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
 *       {@link ShellShapeGeometry} and zero-allocation fast paths with neighbor-aware vertical
 *       interval culling across opaque full cubes, fluid columns, waterlogged blocks, slabs/snow,
 *       and shell-to-K=1 chunk borders; Minecraft-style 4-level corner ambient occlusion;
 *       botanical cutout quad UVs; and packed block light. Chunks without a real shell fall back
 *       to a K=1 heightfield mesh (including a 2-layer translucent water surface over an opaque
 *       riverbed/seafloor and stylized predicted trees).</li>
 *   <li><b>Coarse mode (LOD 1-4)</b>: downsamples K=1/predicted columns at stride {@code 2^lod}
 *       into a 2-layer (opaque terrain/seafloor + translucent water) heightfield mesh and never
 *       queries {@link ObliqueColumnSource#getShell} (never touching Frame 2 shells), matching
 *       Lite Mode's memory discipline.</li>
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
    private static final float K1_SKIRT_DEPTH = 16.0f;
    /** Maximum vertical drop closed by a bottom-most opaque shell node against a lower solid neighbor. */
    private static final int MAX_SHELL_BASE_CLOSURE_DEPTH = 48;
    private static final float INV16 = 1.0f / 16.0f;
    private static final int PREDICTED_TRUNK_TOP_ARGB = 0xFF7A5D3A;
    private static final int PREDICTED_TRUNK_SIDE_ARGB = 0xFF6B5132;
    private static final float EPS = 1e-4f;

    private static final ThreadLocal<Scratch> THREAD_SCRATCH =
        ThreadLocal.withInitial(Scratch::new);

    private ChunkShellMesher() {
    }

    /**
     * Returns the number of chunks along each axis grouped into one mesh at {@code lod}:
     * {@code 1} for detail LOD 0 (16x16 blocks) and {@code 2^lod} for coarse LODs 1-4
     * (32..256 blocks, always a uniform 16x16 heightfield grid per macro-tile).
     */
    public static int coarseMacroChunks(final int lod) {
        final int clamped = Math.max(MIN_LOD, Math.min(MAX_LOD, lod));
        return clamped == 0 ? 1 : (1 << clamped);
    }

    /** Builds the detail (LOD 0) mesh for one 16x16 chunk. */
    public static ChunkMeshData meshDetail(
        final ObliqueColumnSource view,
        final int chunkX,
        final int chunkZ
    ) {
        return meshChunk(view, chunkX, chunkZ, 0);
    }

    /** Builds the coarse heightfield mesh for one 16x16 chunk at LOD 1-4 (stride {@code 2^lod} blocks). */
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
     * Builds a coarse macro-tile mesh covering {@code (2^lod) x (2^lod)} chunks ({@code 16 << lod}
     * blocks per side, uniformly 16x16 coarse heightfield cells at stride {@code 2^lod}) for
     * {@code lod} in {@code 1..4}. Never touches Frame 2 {@link ChunkShell}s and reduces mesh,
     * VBO, and draw-call counts by {@code 4x..256x} compared to per-chunk coarse meshing.
     */
    public static ChunkMeshData meshCoarseMacro(
        final ObliqueColumnSource view,
        final int macroX,
        final int macroZ,
        final int lod
    ) {
        if (view == null) {
            throw new NullPointerException("view");
        }
        if (lod < 1 || lod > MAX_LOD) {
            throw new IllegalArgumentException("Coarse macro LOD must be 1.." + MAX_LOD + ": " + lod);
        }
        final Scratch scratch = THREAD_SCRATCH.get();
        try {
            final int stride = 1 << lod;
            final int spanBlocks = 16 << lod;
            meshCoarseGrid(scratch, view, macroX * spanBlocks, macroZ * spanBlocks, lod, stride, 16, spanBlocks);
            return scratch.finish(lod, spanBlocks);
        } finally {
            scratch.release();
        }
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
                final int stride = 1 << lod;
                meshCoarseGrid(scratch, view, chunkX * 16, chunkZ * 16, lod, stride, 16 / stride, 16);
            }
            return scratch.finish(lod, 16);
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
        s.aoShells[4] = shell;
        s.aoShellLoaded[4] = true;
        s.populateCenterShellOccCache(shell);
        final int baseWx = chunkX * 16;
        final int baseWz = chunkZ * 16;
        final int chunkWater = shell.chunkWaterArgb() != 0 ? shell.chunkWaterArgb() : 0xA83F76E4;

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
                    final boolean untexturedShape = (flags & ChunkShell.FLAG_FLUID) != 0
                        || shape == ShellShape.FLUID_SURFACE
                        || shape == ShellShape.DECOR_SMALL
                        || (shape == ShellShape.FENCE_POST
                            && ((meta >>> 4) & 0x7) == ShellShape.FENCE_CHAIN);
                    if (untexturedShape) {
                        s.clearNodeTexture();
                    } else {
                        s.setNodeTexture(
                            shell.nodeTopTexSlot(i),
                            shell.nodeSideTexSlot(i),
                            shell.nodeTopTintArgb(i),
                            shell.nodeSideTintArgb(i)
                        );
                    }
                    int blockLight = shell.nodeBlockLight(i);
                    if ((flags & ChunkShell.FLAG_EMISSIVE) != 0) {
                        blockLight = Math.max(14, blockLight);
                    }
                    final boolean waterlogged = (flags & ChunkShell.FLAG_WATERLOGGED) != 0;
                    if (shape == ShellShape.FULL_CUBE && !waterlogged) {
                        s.emitShellFullCube(
                            shell, start, end, i, wx, wz,
                            topArgb, sideArgb, flags, blockLight
                        );
                    } else if (shape == ShellShape.FLUID_SURFACE) {
                        final float y0 = fluidNodeBottomY(shell, start, end, i);
                        final float h = ((meta & 0xF) + 1) * INV16;
                        final float y1 = shell.nodeYTop(i) + h;
                        final byte fluidFlags = (byte) (flags
                            | ChunkShell.FLAG_FLUID
                            | ChunkShell.FLAG_TRANSLUCENT);
                        s.emitShellFluidVolume(
                            shell, start, end, i, wx, wz,
                            y0, y1, topArgb, sideArgb, fluidFlags, blockLight
                        );
                    } else if ((shape == ShellShape.SLAB_BOTTOM
                        || shape == ShellShape.SNOW_LAYER
                        || shape == ShellShape.SLAB_TOP) && !waterlogged) {
                        final float h = ((meta & 0xF) + 1) * INV16;
                        final float boxY0 = shape == ShellShape.SLAB_TOP
                            ? (shell.nodeYTop(i) + 1.0f - h)
                            : shell.nodeYBottom(i);
                        final float boxY1 = shape == ShellShape.SLAB_TOP
                            ? (shell.nodeYTop(i) + 1.0f)
                            : (shell.nodeYTop(i) + h);
                        final int slabMat = shape == ShellShape.SNOW_LAYER
                            ? MeshVertexFormat.MAT_SNOW_ICE
                            : MeshVertexFormat.MAT_DEFAULT;
                        s.emitShellHorizontalSlab(
                            shell, start, end, i, wx, wz,
                            boxY0, boxY1, topArgb, sideArgb, flags, blockLight, slabMat
                        );
                    } else if (shape == ShellShape.CROSS_PLANT && !waterlogged) {
                        s.emitShellCrossPlant(
                            wx, shell.nodeYTop(i), wz, meta, topArgb, flags, blockLight
                        );
                    } else {
                        final int yBot = shell.nodeYBottom(i);
                        final int yTop = shell.nodeYTop(i);
                        final ShellShapeGeometry.ShapeGeometry geom = ShellShapeGeometry.expand(
                            shape, meta, wx, yBot, yTop, wz,
                            topArgb, sideArgb, flags, chunkWater
                        );
                        for (final ShellShapeGeometry.SubBox box : geom.boxes()) {
                            if ((box.flags() & ChunkShell.FLAG_FLUID) != 0 && waterlogged) {
                                s.emitWaterloggedFluidVolume(
                                    shell, start, end, i, shape, meta, wx, wz,
                                    box, blockLight
                                );
                            } else {
                                s.emitSubBoxCulled(shell, start, end, i, wx, wz, box, blockLight);
                            }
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
        view.sampleK1Grid(baseWx - K1_BORDER, baseWz - K1_BORDER, 1, K1_GRID, K1_GRID, 0, s.k1Buf);
        final byte[] flags = s.k1Buf.flags;
        final short[] surfaceY = s.k1Buf.surfaceY;
        final short[] floorY = s.k1Buf.floorY;
        final int[] topArgb = s.k1Buf.topArgb;
        final int[] sideArgb = s.k1Buf.sideArgb;
        final int[] floorArgb = s.k1Buf.floorArgb;
        final byte[] blockLight = s.k1Buf.blockLight;
        for (int lz = 0; lz < 16; lz++) {
            final int row = (lz + K1_BORDER) * K1_GRID + K1_BORDER;
            final int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                final int slot = row + lx;
                final byte f = flags[slot];
                if ((f & ObliqueColumnSource.K1GridBuffer.FLAG_VALID) == 0
                    || (f & ObliqueColumnSource.K1GridBuffer.FLAG_VOID) != 0) {
                    continue;
                }
                final int wx = baseWx + lx;
                if ((f & ObliqueColumnSource.K1GridBuffer.FLAG_WATER) != 0) {
                    final int fArgb = floorArgb[slot];
                    s.emitK1SolidColumnFast(
                        lx, lz, wx, wz, floorY[slot],
                        fArgb, CompositeColumnView.darkenSide(fArgb), 0
                    );
                    s.emitK1WaterColumnFast(
                        lx, lz, wx, wz, surfaceY[slot], floorY[slot],
                        topArgb[slot], sideArgb[slot], blockLight[slot] & 0xF
                    );
                } else if ((f & ObliqueColumnSource.K1GridBuffer.FLAG_TREE) != 0) {
                    s.emitK1PredictedTreeColumnFast(lx, lz, wx, wz, slot);
                } else {
                    s.emitK1SolidColumnFast(
                        lx, lz, wx, wz, surfaceY[slot],
                        topArgb[slot], sideArgb[slot], blockLight[slot] & 0xF
                    );
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // Coarse heightfield meshing (LOD 1-4, both single-chunk and macro-tile)
    // ------------------------------------------------------------------------------------

    private static void meshCoarseGrid(
        final Scratch s,
        final ObliqueColumnSource view,
        final int originX,
        final int originZ,
        final int lod,
        final int stride,
        final int cells,
        final int spanBlocks
    ) {
        s.resetForOrigin(view, Scratch.MODE_COARSE, originX, originZ);
        final int gridSize = cells + 2;
        final int sampleLod = Math.max(0, lod - 1);
        s.coarseLod = lod;
        s.coarseStride = stride;
        s.coarseCells = cells;
        s.coarseGridSize = gridSize;
        s.coarseOriginX = originX;
        s.coarseOriginZ = originZ;

        final int halfStride = stride >> 1;
        view.sampleK1Grid(
            originX - stride + halfStride,
            originZ - stride + halfStride,
            stride,
            gridSize,
            gridSize,
            sampleLod,
            s.k1Buf
        );

        final byte[] flags = s.k1Buf.flags;
        for (int j = 0; j < cells; j++) {
            final int row = (j + 1) * gridSize + 1;
            for (int i = 0; i < cells; i++) {
                final int slot = row + i;
                final byte f = flags[slot];
                if ((f & ObliqueColumnSource.K1GridBuffer.FLAG_VALID) == 0
                    || (f & ObliqueColumnSource.K1GridBuffer.FLAG_VOID) != 0) {
                    continue;
                }
                s.emitCoarseCellFast(i, j, slot);
            }
        }
    }

    static boolean isPredictedTreeColumn(final CompositeColumnView.K1Column col) {
        return col != null
            && col.valid()
            && !col.voidColumn()
            && !col.water()
            && col.floorY() < col.surfaceY()
            && col.surfaceY() - col.floorY() >= 2;
    }

    /** Solid ground top height of a K=1 column (riverbed for water, ground under canopy for trees). */
    static float k1SolidTopY(final CompositeColumnView.K1Column col) {
        return (col.water() || isPredictedTreeColumn(col))
            ? col.floorY() + 1.0f
            : col.surfaceY() + 1.0f;
    }

    /**
     * Derives the true bottom Y of a {@link ShellShape#FLUID_SURFACE} node. Production shell
     * extractors compress an entire water column into a {@code thickness = 1} surface node and
     * encode the depth in {@link ShellShape#fluidDepthBucket(int)} while placing the seafloor as
     * the next node {@code nodeIndex + 1} in the column. Extending {@code y0} down to the seafloor
     * (bounded by the bucket when {@code bucket < 15} so floating puddles above deep caves never
     * stretch through air) keeps LOD0 rivers/oceans solid all the way to the riverbed.
     */
    static float fluidNodeBottomY(
        final ChunkShell shell,
        final int colStart,
        final int colEnd,
        final int nodeIndex
    ) {
        final int nodeTop = shell.nodeYTop(nodeIndex);
        final int nodeBot = shell.nodeYBottom(nodeIndex);
        final int bucket = ShellShape.fluidDepthBucket(shell.nodeMeta(nodeIndex));
        int bottom = nodeBot;
        if (nodeIndex + 1 < colEnd) {
            final int belowFloor = shell.nodeYTop(nodeIndex + 1) + 1;
            if (belowFloor < bottom) {
                if (bucket >= 15) {
                    bottom = belowFloor;
                } else {
                    final int maxDepth = bucket <= 0 ? 1 : (bucket * 2 + 1);
                    final int minBucketBot = nodeTop + 1 - maxDepth;
                    if (belowFloor >= minBucketBot) {
                        bottom = belowFloor;
                    } else if (bucket > 0) {
                        bottom = Math.min(bottom, minBucketBot);
                    }
                }
            }
        } else if (bucket > 0) {
            final int estBot = nodeTop + 1 - Math.max(1, bucket * 2);
            bottom = Math.min(bottom, estBot);
        }
        return bottom;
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

        static final int BUCKET_SOLID = 0;
        static final int BUCKET_CUTOUT = 1;
        static final int BUCKET_TRANSLUCENT = 2;
        /** Non-fluid translucent (ice, stained glass): emitted after fluids so depth-writing translucent passes never cull water underneath. */
        static final int BUCKET_TRANSLUCENT_OVERLAY = 3;

        private static final byte OCC_UNKNOWN = 0;
        private static final byte OCC_EMPTY = 1;
        private static final byte OCC_SINGLE_OCCLUDER = 2;
        private static final byte OCC_SINGLE_OPAQUE_CUBE = 3;
        private static final byte OCC_SINGLE_NON_OCCLUDER = 4;
        private static final byte OCC_COMPLEX = 5;

        int[] vertexInts = new int[512 * MeshVertexFormat.VERTEX_INTS];
        int vertexCount;
        int[] opaqueIndices = new int[1024];
        int opaqueIndexCount;
        int[] cutoutIndices = new int[128];
        int cutoutIndexCount;
        int[] translucentIndices = new int[512];
        int translucentIndexCount;
        int[] translucentOverlayIndices = new int[128];
        int translucentOverlayIndexCount;
        short[] shortIndexScratch = new short[2048];
        float minRelY = Float.POSITIVE_INFINITY;
        float maxRelY = Float.NEGATIVE_INFINITY;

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

        final byte[] shellOccKind = new byte[K1_GRID * K1_GRID];
        final int[] shellOccBot = new int[K1_GRID * K1_GRID];
        final int[] shellOccTop = new int[K1_GRID * K1_GRID];

        final ObliqueColumnSource.K1GridBuffer k1Buf =
            new ObliqueColumnSource.K1GridBuffer(K1_GRID * K1_GRID);

        final CompositeColumnView.K1Column[] k1Grid =
            new CompositeColumnView.K1Column[K1_GRID * K1_GRID];
        final boolean[] k1GridLoaded = new boolean[K1_GRID * K1_GRID];

        int coarseLod;
        int coarseStride;
        int coarseCells;
        int coarseGridSize;
        int coarseOriginX;
        int coarseOriginZ;

        final int[] coverA = new int[ChunkShell.MAX_LAYERS_PER_COL_WIRE + 2];
        final int[] coverB = new int[ChunkShell.MAX_LAYERS_PER_COL_WIRE + 2];
        final float[] fCoverA = new float[ChunkShell.MAX_LAYERS_PER_COL_WIRE * 2 + 4];
        final float[] fCoverB = new float[ChunkShell.MAX_LAYERS_PER_COL_WIRE * 2 + 4];

        // ---- 2D Greedy Meshing scratch (zero-allocation SoA + stamped open-addressed table) ----
        private static final int INITIAL_QUAD_CAP = 512;
        private static final int INITIAL_HT_CAP = 1024;

        private float[] qPlane = new float[INITIAL_QUAD_CAP];
        private float[] qU0 = new float[INITIAL_QUAD_CAP];
        private float[] qU1 = new float[INITIAL_QUAD_CAP];
        private float[] qV0 = new float[INITIAL_QUAD_CAP];
        private float[] qV1 = new float[INITIAL_QUAD_CAP];
        private int[] qBaseAttrs = new int[INITIAL_QUAD_CAP];
        private int[] qColor = new int[INITIAL_QUAD_CAP];
        private int[] qTexSlot = new int[INITIAL_QUAD_CAP];
        /** Bucket ID (0..3), or {@code -1} once absorbed by Pass 2 coalescing. */
        private byte[] qBucket = new byte[INITIAL_QUAD_CAP];
        /** Row-major 4-corner AO: {@code ao00 | (ao10 << 2) | (ao01 << 4) | (ao11 << 6)}. */
        private byte[] qAo = new byte[INITIAL_QUAD_CAP];
        private int qCount;

        private int[] htStamp = new int[INITIAL_HT_CAP];
        private int[] htQuadIdx = new int[INITIAL_HT_CAP];
        private int htMask = INITIAL_HT_CAP - 1;
        private int htCurStamp = 1;
        private int htUsed;
        /** Reusable scratch order indices for deterministic bottom-to-top translucent emission. */
        private int[] translucentOrderScratch = new int[128];

        private int resolvedQuadArgb;
        private int resolvedQuadTexSlot;

        void resetFor(
            final ObliqueColumnSource view,
            final int mode,
            final int chunkX,
            final int chunkZ
        ) {
            resetForOrigin(view, mode, chunkX * 16, chunkZ * 16);
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }

        void resetForOrigin(
            final ObliqueColumnSource view,
            final int mode,
            final int originX,
            final int originZ
        ) {
            this.view = view;
            this.mode = mode;
            this.chunkX = originX >> 4;
            this.chunkZ = originZ >> 4;
            this.originX = originX;
            this.originY = 0;
            this.originZ = originZ;
            this.vertexCount = 0;
            this.opaqueIndexCount = 0;
            this.cutoutIndexCount = 0;
            this.translucentIndexCount = 0;
            this.translucentOverlayIndexCount = 0;
            this.qCount = 0;
            resetHashTable();
            this.minRelY = Float.POSITIVE_INFINITY;
            this.maxRelY = Float.NEGATIVE_INFINITY;
            this.centerShell = null;
            this.currentTopTexSlot = 0;
            this.currentSideTexSlot = 0;
            this.currentTopTintArgb = 0xFFFFFFFF;
            this.currentSideTintArgb = 0xFFFFFFFF;
            if (mode == MODE_SHELL) {
                Arrays.fill(aoShellLoaded, false);
                Arrays.fill(aoShells, null);
                Arrays.fill(k1GridLoaded, false);
                Arrays.fill(shellOccKind, OCC_UNKNOWN);
            }
        }

        void populateCenterShellOccCache(final ChunkShell shell) {
            for (int lz = 0; lz < 16; lz++) {
                final int outRow = (lz + K1_BORDER) * K1_GRID + K1_BORDER;
                final int colRow = lz << 4;
                for (int lx = 0; lx < 16; lx++) {
                    final int colIdx = colRow | lx;
                    final int start = shell.columnStart(colIdx);
                    final int end = shell.columnEnd(colIdx);
                    final int slot = outRow + lx;
                    if (start == end) {
                        shellOccKind[slot] = OCC_EMPTY;
                    } else if (end - start == 1) {
                        if (isOpaqueFullCubeNode(shell, start)) {
                            shellOccKind[slot] = OCC_SINGLE_OPAQUE_CUBE;
                            shellOccBot[slot] = shell.nodeYBottom(start);
                            shellOccTop[slot] = shell.nodeYTop(start);
                        } else if (isOccluderNode(shell, start)) {
                            shellOccKind[slot] = OCC_SINGLE_OCCLUDER;
                            shellOccBot[slot] = shell.nodeYBottom(start);
                            shellOccTop[slot] = shell.nodeYTop(start);
                        } else {
                            shellOccKind[slot] = OCC_SINGLE_NON_OCCLUDER;
                        }
                    } else {
                        shellOccKind[slot] = OCC_COMPLEX;
                    }
                }
            }
        }

        private byte loadShellOccSlot(final int slot, final int wx, final int wz) {
            final ChunkShell shell = shellFor(wx >> 4, wz >> 4);
            if (shell == null) {
                shellOccKind[slot] = OCC_COMPLEX;
                return OCC_COMPLEX;
            }
            if (shell.isEmpty()) {
                shellOccKind[slot] = OCC_EMPTY;
                return OCC_EMPTY;
            }
            final int colIdx = ((wz & 15) << 4) | (wx & 15);
            final int start = shell.columnStart(colIdx);
            final int end = shell.columnEnd(colIdx);
            final byte kind;
            if (start == end) {
                kind = OCC_EMPTY;
            } else if (end - start == 1) {
                if (isOpaqueFullCubeNode(shell, start)) {
                    kind = OCC_SINGLE_OPAQUE_CUBE;
                    shellOccBot[slot] = shell.nodeYBottom(start);
                    shellOccTop[slot] = shell.nodeYTop(start);
                } else if (isOccluderNode(shell, start)) {
                    kind = OCC_SINGLE_OCCLUDER;
                    shellOccBot[slot] = shell.nodeYBottom(start);
                    shellOccTop[slot] = shell.nodeYTop(start);
                } else {
                    kind = OCC_SINGLE_NON_OCCLUDER;
                }
            } else {
                kind = OCC_COMPLEX;
            }
            shellOccKind[slot] = kind;
            return kind;
        }

        private int currentTopTexSlot;
        private int currentSideTexSlot;
        private int currentTopTintArgb = 0xFFFFFFFF;
        private int currentSideTintArgb = 0xFFFFFFFF;

        void setNodeTexture(
            final int topTexSlot,
            final int sideTexSlot,
            final int topTintArgb,
            final int sideTintArgb
        ) {
            this.currentTopTexSlot = topTexSlot;
            this.currentSideTexSlot = sideTexSlot;
            this.currentTopTintArgb = topTintArgb;
            this.currentSideTintArgb = sideTintArgb;
        }

        void clearNodeTexture() {
            this.currentTopTexSlot = 0;
            this.currentSideTexSlot = 0;
            this.currentTopTintArgb = 0xFFFFFFFF;
            this.currentSideTintArgb = 0xFFFFFFFF;
        }

        void release() {
            this.view = null;
            this.centerShell = null;
            this.currentTopTexSlot = 0;
            this.currentSideTexSlot = 0;
            this.currentTopTintArgb = 0xFFFFFFFF;
            this.currentSideTintArgb = 0xFFFFFFFF;
            if (mode == MODE_SHELL) {
                Arrays.fill(aoShellLoaded, false);
                Arrays.fill(aoShells, null);
                Arrays.fill(k1GridLoaded, false);
                Arrays.fill(k1Grid, null);
            }
        }

        ChunkMeshData finish(final int lod, final int spanBlocks) {
            flushAxisQuads();
            if (translucentOverlayIndexCount > 0) {
                final int combinedTranslucent = translucentIndexCount + translucentOverlayIndexCount;
                if (combinedTranslucent > translucentIndices.length) {
                    translucentIndices = Arrays.copyOf(
                        translucentIndices,
                        Math.max(translucentIndices.length << 1, combinedTranslucent)
                    );
                }
                System.arraycopy(
                    translucentOverlayIndices, 0,
                    translucentIndices, translucentIndexCount,
                    translucentOverlayIndexCount
                );
                translucentIndexCount = combinedTranslucent;
            }
            final int totalIndices = opaqueIndexCount + cutoutIndexCount + translucentIndexCount;
            if (vertexCount <= 65_535 && totalIndices > shortIndexScratch.length) {
                int cap = shortIndexScratch.length;
                while (cap < totalIndices) {
                    cap <<= 1;
                }
                shortIndexScratch = new short[cap];
            }
            return ChunkMeshData.build(
                originX, originY, originZ, lod, spanBlocks,
                vertexInts, vertexCount,
                opaqueIndices, opaqueIndexCount,
                cutoutIndices, cutoutIndexCount,
                translucentIndices, translucentIndexCount,
                minRelY, maxRelY,
                shortIndexScratch
            );
        }

        private void resolveQuadColorAndTex(
            final int faceDir,
            final int baseArgb,
            final int attrFlags
        ) {
            if ((attrFlags & MeshVertexFormat.ATTR_FLUID) == 0
                && (currentTopTexSlot != 0 || currentSideTexSlot != 0)) {
                final boolean useTop = faceDir == MeshVertexFormat.FACE_POS_Y
                    || faceDir >= MeshVertexFormat.FACE_DIAG_NEG_X_POS_Z;
                final int rawSlot = useTop ? currentTopTexSlot : currentSideTexSlot;
                final int baseId = BlockTextureRegistry.baseTexId(rawSlot);
                if (baseId != BlockTextureRegistry.UNTEXTURED && BlockTextureRegistry.isSlotAvailable(baseId)) {
                    final int rawOverId = BlockTextureRegistry.overlayTexId(rawSlot);
                    final boolean hadOverlay = rawOverId != BlockTextureRegistry.UNTEXTURED;
                    final boolean overAvail = hadOverlay && BlockTextureRegistry.isSlotAvailable(rawOverId);
                    final int effectiveOverId = overAvail ? rawOverId : BlockTextureRegistry.UNTEXTURED;
                    resolvedQuadTexSlot = BlockTextureRegistry.packTexSlot(baseId, effectiveOverId);
                    final int tint = (hadOverlay && !overAvail)
                        ? 0xFFFFFFFF
                        : (useTop ? currentTopTintArgb : currentSideTintArgb);
                    final int tintedWithAlpha = (baseArgb & 0xFF000000) | (tint & 0x00FFFFFF);
                    resolvedQuadArgb = MeshVertexFormat.shadeArgbForFace(tintedWithAlpha, faceDir);
                    return;
                }
            }
            resolvedQuadTexSlot = 0;
            resolvedQuadArgb = MeshVertexFormat.shadeArgbForFace(baseArgb, faceDir);
        }

        private static int packAo(
            final int ao00,
            final int ao10,
            final int ao01,
            final int ao11
        ) {
            return (ao00 & 3) | ((ao10 & 3) << 2) | ((ao01 & 3) << 4) | ((ao11 & 3) << 6);
        }

        private static int floatKeyBits(final float f) {
            return f == 0.0f ? 0 : Float.floatToRawIntBits(f);
        }

        private static int hashQuadKey(
            final int bucket,
            final int baseAttrs,
            final int color,
            final int texSlot,
            final int aoPacked,
            final float plane,
            final float k0,
            final float k1
        ) {
            int h = baseAttrs * 31 + color;
            h = h * 31 + texSlot;
            h = h * 31 + (floatKeyBits(plane) ^ (bucket << 29) ^ (aoPacked << 21));
            h = h * 31 + floatKeyBits(k0);
            h = h * 31 + floatKeyBits(k1);
            h ^= (h >>> 16);
            h *= 0x85EBCA6B;
            h ^= (h >>> 13);
            h *= 0xC2B2AE35;
            return h ^ (h >>> 16);
        }

        private void resetHashTable() {
            htCurStamp++;
            if (htCurStamp == Integer.MAX_VALUE) {
                Arrays.fill(htStamp, 0);
                htCurStamp = 1;
            }
            htUsed = 0;
        }

        private void ensureQuadCapacity(final int needed) {
            if (needed <= qPlane.length) {
                return;
            }
            final int newCap = Math.max(qPlane.length << 1, needed);
            qPlane = Arrays.copyOf(qPlane, newCap);
            qU0 = Arrays.copyOf(qU0, newCap);
            qU1 = Arrays.copyOf(qU1, newCap);
            qV0 = Arrays.copyOf(qV0, newCap);
            qV1 = Arrays.copyOf(qV1, newCap);
            qBaseAttrs = Arrays.copyOf(qBaseAttrs, newCap);
            qColor = Arrays.copyOf(qColor, newCap);
            qTexSlot = Arrays.copyOf(qTexSlot, newCap);
            qBucket = Arrays.copyOf(qBucket, newCap);
            qAo = Arrays.copyOf(qAo, newCap);
        }

        private void growHashTable(final boolean pass1) {
            final int[] oldStamp = htStamp;
            final int[] oldIdx = htQuadIdx;
            final int curStamp = htCurStamp;
            final int newCap = oldStamp.length << 1;
            final int newMask = newCap - 1;
            final int[] newStamp = new int[newCap];
            final int[] newIdx = new int[newCap];
            for (int i = 0; i < oldStamp.length; i++) {
                if (oldStamp[i] != curStamp) {
                    continue;
                }
                final int qi = oldIdx[i];
                final int hash = pass1
                    ? hashQuadKey(qBucket[qi] & 0xFF, qBaseAttrs[qi], qColor[qi], qTexSlot[qi], qAo[qi] & 0xFF,
                        qPlane[qi], qV0[qi], qV1[qi])
                    : hashQuadKey(qBucket[qi] & 0xFF, qBaseAttrs[qi], qColor[qi], qTexSlot[qi], qAo[qi] & 0xFF,
                        qPlane[qi], qU0[qi], qU1[qi]);
                int slot = hash & newMask;
                while (newStamp[slot] == curStamp) {
                    slot = (slot + 1) & newMask;
                }
                newStamp[slot] = curStamp;
                newIdx[slot] = qi;
            }
            htStamp = newStamp;
            htQuadIdx = newIdx;
            htMask = newMask;
        }

        private int appendBufferedQuad(
            final int bucket,
            final float plane,
            final float u0,
            final float u1,
            final float v0,
            final float v1,
            final int aoPacked,
            final int baseAttrs,
            final int outArgb,
            final int texSlot
        ) {
            final int qi = qCount++;
            ensureQuadCapacity(qi + 1);
            qPlane[qi] = plane;
            qU0[qi] = u0;
            qU1[qi] = u1;
            qV0[qi] = v0;
            qV1[qi] = v1;
            qBaseAttrs[qi] = baseAttrs;
            qColor[qi] = outArgb;
            qTexSlot[qi] = texSlot;
            qBucket[qi] = (byte) bucket;
            qAo[qi] = (byte) aoPacked;
            return qi;
        }

        /**
         * Buffers an axis-aligned quad in chunk-relative 2D plane coordinates and immediately
         * coalesces adjacent U-constant-AO strips in O(1) amortized time (Pass 1).
         */
        private void bufferAxisQuad(
            final int bucket,
            final float relPlane,
            final float relU0,
            final float relU1,
            final float relV0,
            final float relV1,
            final int aoPacked,
            final int baseAttrs,
            final int outArgb,
            final int texSlot
        ) {
            final float plane = relPlane == 0.0f ? 0.0f : relPlane;
            final float u0 = relU0 == 0.0f ? 0.0f : relU0;
            final float u1 = relU1 == 0.0f ? 0.0f : relU1;
            final float v0 = relV0 == 0.0f ? 0.0f : relV0;
            final float v1 = relV1 == 0.0f ? 0.0f : relV1;

            // U-constant AO iff ao00 == ao10 && ao01 == ao11 (row-major bits).
            if (((aoPacked ^ (aoPacked >>> 2)) & 0x33) == 0) {
                if (((htUsed + 1) << 1) >= htStamp.length) {
                    growHashTable(true);
                }
                final int curStamp = htCurStamp;
                final int mask = htMask;
                int slot = hashQuadKey(bucket, baseAttrs, outArgb, texSlot, aoPacked, plane, v0, v1) & mask;
                while (htStamp[slot] == curStamp) {
                    final int qi = htQuadIdx[slot];
                    if (qBucket[qi] == bucket
                        && qBaseAttrs[qi] == baseAttrs
                        && qColor[qi] == outArgb
                        && qTexSlot[qi] == texSlot
                        && (qAo[qi] & 0xFF) == aoPacked
                        && qPlane[qi] == plane
                        && qV0[qi] == v0
                        && qV1[qi] == v1) {
                        if (qU1[qi] == u0) {
                            qU1[qi] = u1;
                            return;
                        }
                        if (qU0[qi] == u1) {
                            qU0[qi] = u0;
                            return;
                        }
                        final int ni = appendBufferedQuad(
                            bucket, plane, u0, u1, v0, v1, aoPacked, baseAttrs, outArgb, texSlot
                        );
                        if (u1 >= qU1[qi]) {
                            htQuadIdx[slot] = ni;
                        }
                        return;
                    }
                    slot = (slot + 1) & mask;
                }
                final int ni = appendBufferedQuad(
                    bucket, plane, u0, u1, v0, v1, aoPacked, baseAttrs, outArgb, texSlot
                );
                htStamp[slot] = curStamp;
                htQuadIdx[slot] = ni;
                htUsed++;
                return;
            }
            appendBufferedQuad(bucket, plane, u0, u1, v0, v1, aoPacked, baseAttrs, outArgb, texSlot);
        }

        /**
         * Pass 2: merges surviving U-strips along V when AO is V-constant and material/plane/U-span
         * match, then emits all merged quads into the vertex and bucket index arrays.
         */
        private void flushAxisQuads() {
            final int n = qCount;
            if (n == 0) {
                return;
            }
            resetHashTable();
            for (int i = 0; i < n; i++) {
                final int bucket = qBucket[i];
                if (bucket < 0) {
                    continue;
                }
                final int aoPacked = qAo[i] & 0xFF;
                // V-constant AO iff ao00 == ao01 && ao10 == ao11 (row-major bits).
                if (((aoPacked ^ (aoPacked >>> 4)) & 0x0F) != 0) {
                    continue;
                }
                if (((htUsed + 1) << 1) >= htStamp.length) {
                    growHashTable(false);
                }
                final int curStamp = htCurStamp;
                final int mask = htMask;
                final int baseAttrs = qBaseAttrs[i];
                final int color = qColor[i];
                final int texSlot = qTexSlot[i];
                final float plane = qPlane[i];
                final float u0 = qU0[i];
                final float u1 = qU1[i];
                final float v0 = qV0[i];
                final float v1 = qV1[i];

                int slot = hashQuadKey(bucket, baseAttrs, color, texSlot, aoPacked, plane, u0, u1) & mask;
                while (htStamp[slot] == curStamp) {
                    final int qi = htQuadIdx[slot];
                    if (qBucket[qi] == bucket
                        && qBaseAttrs[qi] == baseAttrs
                        && qColor[qi] == color
                        && qTexSlot[qi] == texSlot
                        && (qAo[qi] & 0xFF) == aoPacked
                        && qPlane[qi] == plane
                        && qU0[qi] == u0
                        && qU1[qi] == u1) {
                        if (qV1[qi] == v0) {
                            qV1[qi] = v1;
                            qBucket[i] = -1;
                        } else if (qV0[qi] == v1) {
                            qV0[qi] = v0;
                            qBucket[i] = -1;
                        } else {
                            htQuadIdx[slot] = i;
                        }
                        slot = -1;
                        break;
                    }
                    slot = (slot + 1) & mask;
                }
                if (slot >= 0) {
                    htStamp[slot] = curStamp;
                    htQuadIdx[slot] = i;
                    htUsed++;
                }
            }

            int tCount = 0;
            for (int i = 0; i < n; i++) {
                final int bucket = qBucket[i];
                if (bucket < 0) {
                    continue;
                }
                if (bucket == BUCKET_TRANSLUCENT || bucket == BUCKET_TRANSLUCENT_OVERLAY) {
                    if (tCount == translucentOrderScratch.length) {
                        translucentOrderScratch = Arrays.copyOf(
                            translucentOrderScratch, translucentOrderScratch.length << 1
                        );
                    }
                    translucentOrderScratch[tCount++] = i;
                    continue;
                }
                emitBufferedAxisQuad(i, bucket);
            }
            if (tCount > 0) {
                if (tCount > 1) {
                    sortTranslucentQuadOrder(translucentOrderScratch, tCount);
                }
                for (int k = 0; k < tCount; k++) {
                    final int qi = translucentOrderScratch[k];
                    emitBufferedAxisQuad(qi, qBucket[qi]);
                }
            }
            qCount = 0;
        }

        private float quadMinY(final int qi) {
            final int faceDir = qBaseAttrs[qi] & MeshVertexFormat.FACE_DIR_MASK;
            return (faceDir == MeshVertexFormat.FACE_POS_Y || faceDir == MeshVertexFormat.FACE_NEG_Y)
                ? qPlane[qi]
                : qV0[qi];
        }

        private float quadMaxY(final int qi) {
            final int faceDir = qBaseAttrs[qi] & MeshVertexFormat.FACE_DIR_MASK;
            return (faceDir == MeshVertexFormat.FACE_POS_Y || faceDir == MeshVertexFormat.FACE_NEG_Y)
                ? qPlane[qi]
                : qV1[qi];
        }

        /**
         * Deterministic back-to-front translucent ordering for downward oblique cameras:
         * fluids ({@link #BUCKET_TRANSLUCENT}) always precede non-fluid overlays
         * ({@link #BUCKET_TRANSLUCENT_OVERLAY}), and within each bucket lower-Y layers always
         * precede higher-Y layers (independent of greedy-merge corner order) so depth-writing
         * translucent passes blend stacked layers instead of depth-culling lower sheets.
         */
        private int compareTranslucentQuads(final int a, final int b) {
            final int bucketCmp = Integer.compare(qBucket[a], qBucket[b]);
            if (bucketCmp != 0) {
                return bucketCmp;
            }
            final int minYCmp = Float.compare(quadMinY(a), quadMinY(b));
            if (minYCmp != 0) {
                return minYCmp;
            }
            final int maxYCmp = Float.compare(quadMaxY(a), quadMaxY(b));
            if (maxYCmp != 0) {
                return maxYCmp;
            }
            return Integer.compare(a, b);
        }

        private void sortTranslucentQuadOrder(final int[] order, final int count) {
            if (count <= 32) {
                for (int i = 1; i < count; i++) {
                    final int key = order[i];
                    int j = i - 1;
                    while (j >= 0 && compareTranslucentQuads(order[j], key) > 0) {
                        order[j + 1] = order[j];
                        j--;
                    }
                    order[j + 1] = key;
                }
                return;
            }
            // Zero-allocation in-place heapsort for larger translucent counts (O(k log k) worst case).
            for (int start = (count >>> 1) - 1; start >= 0; start--) {
                siftDownTranslucent(order, start, count);
            }
            for (int end = count - 1; end > 0; end--) {
                final int tmp = order[0];
                order[0] = order[end];
                order[end] = tmp;
                siftDownTranslucent(order, 0, end);
            }
        }

        private void siftDownTranslucent(final int[] order, int root, final int end) {
            while (true) {
                final int left = (root << 1) + 1;
                if (left >= end) {
                    return;
                }
                int largest = root;
                if (compareTranslucentQuads(order[left], order[largest]) > 0) {
                    largest = left;
                }
                final int right = left + 1;
                if (right < end && compareTranslucentQuads(order[right], order[largest]) > 0) {
                    largest = right;
                }
                if (largest == root) {
                    return;
                }
                final int tmp = order[root];
                order[root] = order[largest];
                order[largest] = tmp;
                root = largest;
            }
        }

        private void emitBufferedAxisQuad(final int i, final int bucket) {
            final int baseAttrs = qBaseAttrs[i];
            final int faceDir = baseAttrs & MeshVertexFormat.FACE_DIR_MASK;
            final int aoPacked = qAo[i] & 0xFF;
            final int a00 = baseAttrs | ((aoPacked & 3) << MeshVertexFormat.AO_SHIFT);
            final int a10 = baseAttrs | (((aoPacked >>> 2) & 3) << MeshVertexFormat.AO_SHIFT);
            final int a01 = baseAttrs | (((aoPacked >>> 4) & 3) << MeshVertexFormat.AO_SHIFT);
            final int a11 = baseAttrs | (((aoPacked >>> 6) & 3) << MeshVertexFormat.AO_SHIFT);
            final float p = qPlane[i];
            final float u0 = qU0[i];
            final float u1 = qU1[i];
            final float v0 = qV0[i];
            final float v1 = qV1[i];
            final int color = qColor[i];
            final int texSlot = qTexSlot[i];

            switch (faceDir) {
                case MeshVertexFormat.FACE_POS_X:
                    appendQuad4Rel(bucket,
                        p, v0, u1, a10,
                        p, v0, u0, a00,
                        p, v1, u0, a01,
                        p, v1, u1, a11,
                        color, texSlot);
                    break;
                case MeshVertexFormat.FACE_NEG_X:
                    appendQuad4Rel(bucket,
                        p, v0, u0, a00,
                        p, v0, u1, a10,
                        p, v1, u1, a11,
                        p, v1, u0, a01,
                        color, texSlot);
                    break;
                case MeshVertexFormat.FACE_POS_Y:
                    appendQuad4Rel(bucket,
                        u0, p, v0, a00,
                        u0, p, v1, a01,
                        u1, p, v1, a11,
                        u1, p, v0, a10,
                        color, texSlot);
                    break;
                case MeshVertexFormat.FACE_NEG_Y:
                    appendQuad4Rel(bucket,
                        u0, p, v0, a00,
                        u1, p, v0, a10,
                        u1, p, v1, a11,
                        u0, p, v1, a01,
                        color, texSlot);
                    break;
                case MeshVertexFormat.FACE_POS_Z:
                    appendQuad4Rel(bucket,
                        u0, v0, p, a00,
                        u1, v0, p, a10,
                        u1, v1, p, a11,
                        u0, v1, p, a01,
                        color, texSlot);
                    break;
                default:
                    appendQuad4Rel(bucket,
                        u1, v0, p, a10,
                        u0, v0, p, a00,
                        u0, v1, p, a01,
                        u1, v1, p, a11,
                        color, texSlot);
                    break;
            }
        }

        /** Appends a 4-vertex quad with chunk-relative coordinates, pre-resolved color, and texture slot. */
        private void appendQuad4Rel(
            final int bucket,
            final float rx0, final float ry0, final float rz0, final int a0,
            final float rx1, final float ry1, final float rz1, final int a1,
            final float rx2, final float ry2, final float rz2, final int a2,
            final float rx3, final float ry3, final float rz3, final int a3,
            final int outArgb,
            final int texSlot
        ) {
            final int v0 = vertexCount;
            vertexCount = v0 + 4;
            final int base = v0 * MeshVertexFormat.VERTEX_INTS;
            final int needed = base + 4 * MeshVertexFormat.VERTEX_INTS;
            if (needed > vertexInts.length) {
                vertexInts = Arrays.copyOf(vertexInts, Math.max(vertexInts.length << 1, needed));
            }
            final float loY = Math.min(Math.min(ry0, ry1), Math.min(ry2, ry3));
            final float hiY = Math.max(Math.max(ry0, ry1), Math.max(ry2, ry3));
            if (loY < minRelY) minRelY = loY;
            if (hiY > maxRelY) maxRelY = hiY;

            final int[] vi = vertexInts;
            vi[base]      = Float.floatToRawIntBits(rx0);
            vi[base + 1]  = Float.floatToRawIntBits(ry0);
            vi[base + 2]  = Float.floatToRawIntBits(rz0);
            vi[base + 3]  = a0;
            vi[base + 4]  = outArgb;
            vi[base + 5]  = texSlot;

            vi[base + 6]  = Float.floatToRawIntBits(rx1);
            vi[base + 7]  = Float.floatToRawIntBits(ry1);
            vi[base + 8]  = Float.floatToRawIntBits(rz1);
            vi[base + 9]  = a1;
            vi[base + 10] = outArgb;
            vi[base + 11] = texSlot;

            vi[base + 12] = Float.floatToRawIntBits(rx2);
            vi[base + 13] = Float.floatToRawIntBits(ry2);
            vi[base + 14] = Float.floatToRawIntBits(rz2);
            vi[base + 15] = a2;
            vi[base + 16] = outArgb;
            vi[base + 17] = texSlot;

            vi[base + 18] = Float.floatToRawIntBits(rx3);
            vi[base + 19] = Float.floatToRawIntBits(ry3);
            vi[base + 20] = Float.floatToRawIntBits(rz3);
            vi[base + 21] = a3;
            vi[base + 22] = outArgb;
            vi[base + 23] = texSlot;

            appendQuadIndices(bucket, v0, v0 + 1, v0 + 2, v0 + 3);
        }

        private static int aoLevel(final boolean s1, final boolean s2, final boolean corner) {
            return (s1 && s2) ? 0 : (3 - ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (corner ? 1 : 0)));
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
            final float relY = worldY - originY;
            if (relY < minRelY) minRelY = relY;
            if (relY > maxRelY) maxRelY = relY;
            int texSlot = 0;
            int outArgb = argb;
            if ((attributes & MeshVertexFormat.ATTR_FLUID) == 0) {
                final int faceDir = attributes & MeshVertexFormat.FACE_DIR_MASK;
                final boolean useTop = faceDir == MeshVertexFormat.FACE_POS_Y
                    || faceDir >= MeshVertexFormat.FACE_DIAG_NEG_X_POS_Z;
                final int rawSlot = useTop ? currentTopTexSlot : currentSideTexSlot;
                final int baseId = BlockTextureRegistry.baseTexId(rawSlot);
                if (baseId != BlockTextureRegistry.UNTEXTURED && BlockTextureRegistry.isSlotAvailable(baseId)) {
                    final int rawOverId = BlockTextureRegistry.overlayTexId(rawSlot);
                    final boolean hadOverlay = rawOverId != BlockTextureRegistry.UNTEXTURED;
                    final boolean overAvail = hadOverlay && BlockTextureRegistry.isSlotAvailable(rawOverId);
                    final int effectiveOverId = overAvail ? rawOverId : BlockTextureRegistry.UNTEXTURED;
                    texSlot = BlockTextureRegistry.packTexSlot(baseId, effectiveOverId);
                    // If a dual-layer overlay (e.g. grass_block_side_overlay) is missing from the live
                    // atlas, do NOT apply the overlay's biome tint onto the untinted base sprite.
                    final int tint = (hadOverlay && !overAvail)
                        ? 0xFFFFFFFF
                        : (useTop ? currentTopTintArgb : currentSideTintArgb);
                    final int tintedWithAlpha = (argb & 0xFF000000) | (tint & 0x00FFFFFF);
                    outArgb = MeshVertexFormat.shadeArgbForFace(tintedWithAlpha, faceDir);
                }
            }
            vertexInts[base] = Float.floatToRawIntBits(worldX - originX);
            vertexInts[base + 1] = Float.floatToRawIntBits(relY);
            vertexInts[base + 2] = Float.floatToRawIntBits(worldZ - originZ);
            vertexInts[base + 3] = attributes;
            vertexInts[base + 4] = outArgb;
            vertexInts[base + 5] = texSlot;
            return index;
        }

        private void appendQuadIndices(
            final int bucket,
            final int v0,
            final int v1,
            final int v2,
            final int v3
        ) {
            if (bucket == BUCKET_TRANSLUCENT_OVERLAY) {
                if (translucentOverlayIndexCount + 6 > translucentOverlayIndices.length) {
                    translucentOverlayIndices = Arrays.copyOf(
                        translucentOverlayIndices,
                        Math.max(translucentOverlayIndices.length * 2, translucentOverlayIndexCount + 6)
                    );
                }
                final int c = translucentOverlayIndexCount;
                translucentOverlayIndices[c] = v0;
                translucentOverlayIndices[c + 1] = v1;
                translucentOverlayIndices[c + 2] = v2;
                translucentOverlayIndices[c + 3] = v0;
                translucentOverlayIndices[c + 4] = v2;
                translucentOverlayIndices[c + 5] = v3;
                translucentOverlayIndexCount = c + 6;
            } else if (bucket == BUCKET_TRANSLUCENT) {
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
            } else if (bucket == BUCKET_CUTOUT) {
                if (cutoutIndexCount + 6 > cutoutIndices.length) {
                    cutoutIndices = Arrays.copyOf(
                        cutoutIndices, Math.max(cutoutIndices.length * 2, cutoutIndexCount + 6)
                    );
                }
                final int c = cutoutIndexCount;
                cutoutIndices[c] = v0;
                cutoutIndices[c + 1] = v1;
                cutoutIndices[c + 2] = v2;
                cutoutIndices[c + 3] = v0;
                cutoutIndices[c + 4] = v2;
                cutoutIndices[c + 5] = v3;
                cutoutIndexCount = c + 6;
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

        private static int bucketForAttrFlags(final int attrFlags) {
            if ((attrFlags & MeshVertexFormat.ATTR_TRANSLUCENT) != 0) {
                return (attrFlags & MeshVertexFormat.ATTR_FLUID) != 0
                    ? BUCKET_TRANSLUCENT
                    : BUCKET_TRANSLUCENT_OVERLAY;
            }
            if ((attrFlags & MeshVertexFormat.ATTR_CUTOUT) != 0) {
                return BUCKET_CUTOUT;
            }
            return BUCKET_SOLID;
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
            emitFace(
                faceDir, x0, y0, z0, x1, y1, z1, topArgb, sideArgb, blockLight, attrFlags,
                0, MeshVertexFormat.MAT_DEFAULT
            );
        }

        void emitFace(
            final int faceDir,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final int topArgb,
            final int sideArgb,
            final int blockLight,
            final int attrFlags,
            final int waterDepth,
            final int matClass
        ) {
            final int baseColor = faceDir == MeshVertexFormat.FACE_POS_Y ? topArgb : sideArgb;
            resolveQuadColorAndTex(faceDir, baseColor, attrFlags);
            final int outArgb = resolvedQuadArgb;
            final int texSlot = resolvedQuadTexSlot;
            final int light = Math.max(0, Math.min(15, blockLight));
            final int bucket = bucketForAttrFlags(attrFlags);
            final int baseAttrs = MeshVertexFormat.packAttributes(
                faceDir, 0, light, attrFlags, waterDepth, matClass
            );
            final float rx0 = x0 - originX;
            final float rx1 = x1 - originX;
            final float ry0 = y0 - originY;
            final float ry1 = y1 - originY;
            final float rz0 = z0 - originZ;
            final float rz1 = z1 - originZ;

            final int aoPacked;
            switch (faceDir) {
                case MeshVertexFormat.FACE_POS_X:
                    aoPacked = packAo(
                        computeAo(faceDir, x1, y0, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y0, z1, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y1, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y1, z1, x0, y0, z0, x1, y1, z1)
                    );
                    bufferAxisQuad(bucket, rx1, rz0, rz1, ry0, ry1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_NEG_X:
                    aoPacked = packAo(
                        computeAo(faceDir, x0, y0, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x0, y0, z1, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x0, y1, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x0, y1, z1, x0, y0, z0, x1, y1, z1)
                    );
                    bufferAxisQuad(bucket, rx0, rz0, rz1, ry0, ry1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_POS_Y:
                    aoPacked = packAo(
                        computeAo(faceDir, x0, y1, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y1, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x0, y1, z1, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y1, z1, x0, y0, z0, x1, y1, z1)
                    );
                    bufferAxisQuad(bucket, ry1, rx0, rx1, rz0, rz1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_NEG_Y:
                    aoPacked = packAo(
                        computeAo(faceDir, x0, y0, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y0, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x0, y0, z1, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y0, z1, x0, y0, z0, x1, y1, z1)
                    );
                    bufferAxisQuad(bucket, ry0, rx0, rx1, rz0, rz1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_POS_Z:
                    aoPacked = packAo(
                        computeAo(faceDir, x0, y0, z1, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y0, z1, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x0, y1, z1, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y1, z1, x0, y0, z0, x1, y1, z1)
                    );
                    bufferAxisQuad(bucket, rz1, rx0, rx1, ry0, ry1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_NEG_Z:
                    aoPacked = packAo(
                        computeAo(faceDir, x0, y0, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y0, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x0, y1, z0, x0, y0, z0, x1, y1, z1),
                        computeAo(faceDir, x1, y1, z0, x0, y0, z0, x1, y1, z1)
                    );
                    bufferAxisQuad(bucket, rz0, rx0, rx1, ry0, ry1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                default:
                    throw new IllegalArgumentException("Invalid box faceDir: " + faceDir);
            }
        }

        /** Integer-grid fast path for axis-aligned full-cube / K1 solid faces (avoids Math.rint). */
        void emitIntFace(
            final int faceDir,
            final int x0, final int y0, final int z0,
            final int x1, final int y1, final int z1,
            final int topArgb,
            final int sideArgb,
            final int blockLight,
            final int attrFlags,
            final int matClass
        ) {
            final int baseColor = faceDir == MeshVertexFormat.FACE_POS_Y ? topArgb : sideArgb;
            resolveQuadColorAndTex(faceDir, baseColor, attrFlags);
            final int outArgb = resolvedQuadArgb;
            final int texSlot = resolvedQuadTexSlot;
            final int light = Math.max(0, Math.min(15, blockLight));
            final int bucket = bucketForAttrFlags(attrFlags);
            final int baseAttrs = MeshVertexFormat.packAttributes(faceDir, 0, light, attrFlags, 0, matClass);
            final float rx0 = x0 - originX;
            final float rx1 = x1 - originX;
            final float ry0 = y0 - originY;
            final float ry1 = y1 - originY;
            final float rz0 = z0 - originZ;
            final float rz1 = z1 - originZ;

            final int aoPacked;
            switch (faceDir) {
                case MeshVertexFormat.FACE_POS_X:
                    aoPacked = packAo(
                        intAoX(x1, y0, -1, z0, -1),
                        intAoX(x1, y0, -1, z1 - 1, 1),
                        intAoX(x1, y1 - 1, 1, z0, -1),
                        intAoX(x1, y1 - 1, 1, z1 - 1, 1)
                    );
                    bufferAxisQuad(bucket, rx1, rz0, rz1, ry0, ry1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_NEG_X:
                    aoPacked = packAo(
                        intAoX(x0 - 1, y0, -1, z0, -1),
                        intAoX(x0 - 1, y0, -1, z1 - 1, 1),
                        intAoX(x0 - 1, y1 - 1, 1, z0, -1),
                        intAoX(x0 - 1, y1 - 1, 1, z1 - 1, 1)
                    );
                    bufferAxisQuad(bucket, rx0, rz0, rz1, ry0, ry1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_POS_Y:
                    aoPacked = packAo(
                        intAoY(y1, x0, -1, z0, -1),
                        intAoY(y1, x1 - 1, 1, z0, -1),
                        intAoY(y1, x0, -1, z1 - 1, 1),
                        intAoY(y1, x1 - 1, 1, z1 - 1, 1)
                    );
                    bufferAxisQuad(bucket, ry1, rx0, rx1, rz0, rz1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_NEG_Y:
                    aoPacked = packAo(
                        intAoY(y0 - 1, x0, -1, z0, -1),
                        intAoY(y0 - 1, x1 - 1, 1, z0, -1),
                        intAoY(y0 - 1, x0, -1, z1 - 1, 1),
                        intAoY(y0 - 1, x1 - 1, 1, z1 - 1, 1)
                    );
                    bufferAxisQuad(bucket, ry0, rx0, rx1, rz0, rz1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_POS_Z:
                    aoPacked = packAo(
                        intAoZ(z1, x0, -1, y0, -1),
                        intAoZ(z1, x1 - 1, 1, y0, -1),
                        intAoZ(z1, x0, -1, y1 - 1, 1),
                        intAoZ(z1, x1 - 1, 1, y1 - 1, 1)
                    );
                    bufferAxisQuad(bucket, rz1, rx0, rx1, ry0, ry1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                case MeshVertexFormat.FACE_NEG_Z:
                    aoPacked = packAo(
                        intAoZ(z0 - 1, x0, -1, y0, -1),
                        intAoZ(z0 - 1, x1 - 1, 1, y0, -1),
                        intAoZ(z0 - 1, x0, -1, y1 - 1, 1),
                        intAoZ(z0 - 1, x1 - 1, 1, y1 - 1, 1)
                    );
                    bufferAxisQuad(bucket, rz0, rx0, rx1, ry0, ry1, aoPacked, baseAttrs, outArgb, texSlot);
                    break;
                default:
                    throw new IllegalArgumentException("Invalid box faceDir: " + faceDir);
            }
        }

        private int intAoX(final int outX, final int by, final int oy, final int bz, final int oz) {
            final boolean s1 = isSolid(outX, by + oy, bz);
            final boolean s2 = isSolid(outX, by, bz + oz);
            if (s1 && s2) return 0;
            final boolean corner = isSolid(outX, by + oy, bz + oz);
            return 3 - ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (corner ? 1 : 0));
        }

        private int intAoY(final int outY, final int bx, final int ox, final int bz, final int oz) {
            final boolean s1 = isSolid(bx + ox, outY, bz);
            final boolean s2 = isSolid(bx, outY, bz + oz);
            if (s1 && s2) return 0;
            final boolean corner = isSolid(bx + ox, outY, bz + oz);
            return 3 - ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (corner ? 1 : 0));
        }

        private int intAoZ(final int outZ, final int bx, final int ox, final int by, final int oy) {
            final boolean s1 = isSolid(bx + ox, by, outZ);
            final boolean s2 = isSolid(bx, by + oy, outZ);
            if (s1 && s2) return 0;
            final boolean corner = isSolid(bx + ox, by + oy, outZ);
            return 3 - ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (corner ? 1 : 0));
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
            final boolean integerPlane = isIntegerBoundary(plane);
            final int outN;
            if (integerPlane) {
                outN = nSign > 0 ? Math.round(plane) : (Math.round(plane) - 1);
            } else {
                // Partial-height faces (slabs, snow layers, stairs, fluid surfaces) sit inside
                // voxel floor(plane); adjacent occluders only count if they rise beyond the plane.
                outN = (int) Math.floor(plane);
            }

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
                if (integerPlane) {
                    s1 = isSolid(b1 + o1, outN, b2);
                    s2 = isSolid(b1, outN, b2 + o2);
                    corner = isSolid(b1 + o1, outN, b2 + o2);
                } else {
                    final boolean above = nSign > 0;
                    s1 = isSolidBeyondHorizontalPlane(b1 + o1, outN, b2, plane, above);
                    s2 = isSolidBeyondHorizontalPlane(b1, outN, b2 + o2, plane, above);
                    corner = isSolidBeyondHorizontalPlane(b1 + o1, outN, b2 + o2, plane, above);
                }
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

        /**
         * Height-aware AO occlusion query for partial-height horizontal faces (snow layers,
         * bottom/top slabs, water surfaces). Adjacent coplanar snow/slab nodes do not self-occlude,
         * while taller adjacent slabs or full blocks (including riverbanks beside water) properly
         * cast AO onto the vertex.
         */
        private boolean isSolidBeyondHorizontalPlane(
            final int wx,
            final int wy,
            final int wz,
            final float planeY,
            final boolean above
        ) {
            if (mode == MODE_SHELL) {
                final int cx = Math.floorDiv(wx, 16);
                final int cz = Math.floorDiv(wz, 16);
                final ChunkShell shell = shellFor(cx, cz);
                if (shell == null) {
                    if (cx == chunkX && cz == chunkZ) {
                        return false;
                    }
                    return isK1ColumnSolidBeyondPlane(sampleNeighborK1(wx, wz), wy, planeY, above);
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
                    final int yTop = shell.nodeYTop(i);
                    if (wy > yTop) {
                        return false;
                    }
                    final int yBot = shell.nodeYBottom(i);
                    if (wy >= yBot) {
                        if (!isOccluderNode(shell, i)) {
                            return false;
                        }
                        final ShellShape shape = shell.nodeShape(i);
                        final float nBot;
                        final float nTop;
                        if (shape == ShellShape.SLAB_BOTTOM || shape == ShellShape.SNOW_LAYER) {
                            nBot = yBot;
                            nTop = yTop + ((shell.nodeMeta(i) & 0xF) + 1) * INV16;
                        } else if (shape == ShellShape.SLAB_TOP) {
                            final float h = ((shell.nodeMeta(i) & 0xF) + 1) * INV16;
                            nBot = yTop + 1.0f - h;
                            nTop = yTop + 1.0f;
                        } else {
                            nBot = yBot;
                            nTop = yTop + 1.0f;
                        }
                        return above ? (nTop > planeY + EPS) : (nBot < planeY - EPS);
                    }
                }
                return false;
            }
            if (mode == MODE_K1) {
                return isK1ColumnSolidBeyondPlane(sampleNeighborK1(wx, wz), wy, planeY, above);
            }
            return isSolidCoarse(wx, wy, wz);
        }

        private static boolean isK1ColumnSolidBeyondPlane(
            final CompositeColumnView.K1Column col,
            final int wy,
            final float planeY,
            final boolean above
        ) {
            if (!isK1ColumnSolidAt(col, wy)) {
                return false;
            }
            // K=1 solid columns always occupy full integer voxels [wy .. wy + 1].
            return above ? ((wy + 1.0f) > planeY + EPS) : (wy < planeY - EPS);
        }

        private static boolean isK1ColumnSolidAt(
            final CompositeColumnView.K1Column col,
            final int wy
        ) {
            if (col == null || !col.valid() || col.voidColumn()) {
                return false;
            }
            if (wy <= Math.floor(k1SolidTopY(col) - 1.0f + EPS)) {
                return true;
            }
            if (isPredictedTreeColumn(col)) {
                final int canopyTopY = col.surfaceY();
                final int treeHeight = canopyTopY - col.floorY();
                final int canopyThickness = treeHeight >= 5 ? 3 : 2;
                final int canopyBottomY = Math.min(
                    Math.max(col.floorY() + 2, canopyTopY - canopyThickness + 1),
                    canopyTopY
                );
                return wy >= canopyBottomY && wy <= canopyTopY;
            }
            return false;
        }

        private boolean isSolidShell(final int wx, final int wy, final int wz) {
            final int relX = wx - originX;
            final int relZ = wz - originZ;
            if (relX >= -K1_BORDER && relX < 16 + K1_BORDER
                && relZ >= -K1_BORDER && relZ < 16 + K1_BORDER) {
                final int slot = (relZ + K1_BORDER) * K1_GRID + (relX + K1_BORDER);
                byte kind = shellOccKind[slot];
                if (kind == OCC_UNKNOWN) {
                    kind = loadShellOccSlot(slot, wx, wz);
                }
                if (kind == OCC_SINGLE_OPAQUE_CUBE || kind == OCC_SINGLE_OCCLUDER) {
                    return wy <= shellOccTop[slot] && wy >= shellOccBot[slot];
                }
                if (kind == OCC_EMPTY || kind == OCC_SINGLE_NON_OCCLUDER) {
                    return false;
                }
            }
            final int cx = wx >> 4;
            final int cz = wz >> 4;
            final ChunkShell shell = shellFor(cx, cz);
            if (shell == null) {
                if (cx == chunkX && cz == chunkZ) {
                    return false;
                }
                return isK1ColumnSolidAt(sampleNeighborK1(wx, wz), wy);
            }
            if (shell.isEmpty()) {
                return false;
            }
            final int colIdx = ((wz & 15) << 4) | (wx & 15);
            final int start = shell.columnStart(colIdx);
            final int end = shell.columnEnd(colIdx);
            for (int i = start; i < end; i++) {
                final int yTop = shell.nodeYTop(i);
                if (wy > yTop) {
                    return false;
                }
                if (wy >= shell.nodeYBottom(i)) {
                    return isOccluderNode(shell, i);
                }
            }
            return false;
        }

        private boolean isSolidK1Slot(final int slot, final int wy) {
            if (wy <= k1Buf.solidTopY[slot]) {
                return true;
            }
            if ((k1Buf.flags[slot] & ObliqueColumnSource.K1GridBuffer.FLAG_TREE) != 0) {
                final int canopyTopY = k1Buf.surfaceY[slot];
                if (wy <= canopyTopY) {
                    final int floorY = k1Buf.floorY[slot];
                    final int canopyThickness = (canopyTopY - floorY) >= 5 ? 3 : 2;
                    final int canopyBottomY = Math.min(
                        Math.max(floorY + 2, canopyTopY - canopyThickness + 1),
                        canopyTopY
                    );
                    return wy >= canopyBottomY;
                }
            }
            return false;
        }

        private boolean isSolidK1(final int wx, final int wy, final int wz) {
            final int relX = wx - originX;
            final int relZ = wz - originZ;
            if (relX >= -K1_BORDER && relX < 16 + K1_BORDER
                && relZ >= -K1_BORDER && relZ < 16 + K1_BORDER) {
                return isSolidK1Slot((relZ + K1_BORDER) * K1_GRID + (relX + K1_BORDER), wy);
            }
            return isK1ColumnSolidAt(view.sampleK1(wx, wz), wy);
        }

        private boolean isSolidCoarse(final int wx, final int wy, final int wz) {
            final int ex = Math.floorDiv(wx - coarseOriginX, coarseStride) + 1;
            final int ez = Math.floorDiv(wz - coarseOriginZ, coarseStride) + 1;
            if (ex < 0 || ex >= coarseGridSize || ez < 0 || ez >= coarseGridSize) {
                return false;
            }
            return wy <= k1Buf.solidTopY[ez * coarseGridSize + ex];
        }

        /** Caches +/-1 border K=1 columns so shell-to-K=1 boundary AO and face culling never re-sample. */
        CompositeColumnView.K1Column sampleNeighborK1(final int wx, final int wz) {
            final int relX = wx - originX;
            final int relZ = wz - originZ;
            if (relX >= -K1_BORDER && relX < 16 + K1_BORDER
                && relZ >= -K1_BORDER && relZ < 16 + K1_BORDER) {
                final int slot = (relZ + K1_BORDER) * K1_GRID + (relX + K1_BORDER);
                if (!k1GridLoaded[slot]) {
                    CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                    if (col == null) {
                        col = CompositeColumnView.K1Column.UNKNOWN;
                    }
                    k1Grid[slot] = col;
                    k1GridLoaded[slot] = true;
                }
                return k1Grid[slot];
            }
            return view.sampleK1(wx, wz);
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

        private static boolean isOccluderNode(final ChunkShell shell, final int i) {
            final byte flags = shell.nodeFlags(i);
            if ((flags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_CUTOUT)) != 0) {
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
            return (flags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_CUTOUT)) == 0;
        }

        private static boolean isFluidOrWaterloggedNode(final ChunkShell shell, final int i) {
            if (shell.nodeShape(i) == ShellShape.FLUID_SURFACE) {
                return true;
            }
            final byte flags = shell.nodeFlags(i);
            return (flags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_WATERLOGGED)) != 0;
        }

        // ---- Shell emission ------------------------------------------------------------

        private static final int TRANSLUCENT_ALPHA_THRESHOLD = 250;
        private static final int FULL_CUBE_OPAQUE = 0;
        private static final int FULL_CUBE_CUTOUT = 1;
        private static final int FULL_CUBE_BLENDED = 2;
        private static final int FULL_CUBE_FOLIAGE = 3;

        private static int attrFlagsForShellFlags(final byte flags, final int argb) {
            int attrFlags = 0;
            final boolean isFluid = (flags & ChunkShell.FLAG_FLUID) != 0;
            if (isFluid) {
                attrFlags |= MeshVertexFormat.ATTR_FLUID | MeshVertexFormat.ATTR_TRANSLUCENT;
            } else if ((flags & ChunkShell.FLAG_CUTOUT) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_CUTOUT;
            } else if ((flags & ChunkShell.FLAG_TRANSLUCENT) != 0
                && ((argb >>> 24) & 0xFF) < TRANSLUCENT_ALPHA_THRESHOLD) {
                // Only genuinely semi-transparent blocks (water, stained glass, ice with alpha < 250)
                // belong in the depth-read-only translucent pass; opaque-alpha leaves stay opaque.
                attrFlags |= MeshVertexFormat.ATTR_TRANSLUCENT;
            }
            if ((flags & ChunkShell.FLAG_EMISSIVE) != 0) {
                attrFlags |= MeshVertexFormat.ATTR_EMISSIVE;
            }
            return attrFlags;
        }

        private static int nonFluidFullCubeKind(final byte flags, final int topArgb) {
            if ((flags & ChunkShell.FLAG_FLUID) != 0) {
                return FULL_CUBE_OPAQUE;
            }
            if ((flags & ChunkShell.FLAG_CUTOUT) != 0) {
                return FULL_CUBE_CUTOUT;
            }
            if ((flags & ChunkShell.FLAG_TRANSLUCENT) != 0) {
                return ((topArgb >>> 24) & 0xFF) < TRANSLUCENT_ALPHA_THRESHOLD
                    ? FULL_CUBE_BLENDED
                    : FULL_CUBE_FOLIAGE;
            }
            return FULL_CUBE_OPAQUE;
        }

        private static boolean isSameNonOpaqueFullCube(
            final ChunkShell shell,
            final int nodeIndex,
            final int selfKind,
            final int selfTopArgb
        ) {
            if (shell.nodeShape(nodeIndex) != ShellShape.FULL_CUBE) {
                return false;
            }
            final byte nf = shell.nodeFlags(nodeIndex);
            if ((nf & ChunkShell.FLAG_FLUID) != 0) {
                return false;
            }
            final int nTopArgb = shell.nodeTopArgb(nodeIndex);
            final int neighborKind = nonFluidFullCubeKind(nf, nTopArgb);
            if (neighborKind != selfKind) {
                return false;
            }
            return selfKind != FULL_CUBE_CUTOUT || nTopArgb == selfTopArgb;
        }

        private static boolean isBottomMostOpaqueGroundNode(
            final ChunkShell shell,
            final int colEnd,
            final int nodeIndex
        ) {
            for (int j = nodeIndex + 1; j < colEnd; j++) {
                final byte f = shell.nodeFlags(j);
                if ((f & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_CUTOUT)) != 0) {
                    continue;
                }
                final ShellShape s = shell.nodeShape(j);
                if (s == ShellShape.FULL_CUBE || s == ShellShape.SLAB_BOTTOM || s == ShellShape.SNOW_LAYER) {
                    return false;
                }
            }
            return true;
        }

        void emitShellFullCube(
            final ChunkShell shell,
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
            final int x0 = wx;
            final int x1 = wx + 1;
            final int z0 = wz;
            final int z1 = wz + 1;
            final int y0 = shell.nodeYBottom(nodeIndex);
            final int y1 = shell.nodeYTop(nodeIndex) + 1;
            final int attrFlags = attrFlagsForShellFlags(nodeFlags, topArgb);
            final int selfKind = nonFluidFullCubeKind(nodeFlags, topArgb);
            final boolean opaque = (nodeFlags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_CUTOUT)) == 0;
            final boolean closeBase = opaque && isBottomMostOpaqueGroundNode(shell, colEnd, nodeIndex);
            // Only opaque-alpha FLAG_TRANSLUCENT full cubes (leaves) carry MAT_FOLIAGE;
            // cutout full cubes (clear glass, copper grates, spawners) keep MAT_DEFAULT.
            final int matClass = selfKind == FULL_CUBE_FOLIAGE
                ? MeshVertexFormat.MAT_FOLIAGE
                : MeshVertexFormat.MAT_DEFAULT;

            boolean cullTop = false;
            boolean cullBottom = false;
            if (nodeIndex > colStart) {
                final int above = nodeIndex - 1;
                if (shell.nodeYBottom(above) == shell.nodeYTop(nodeIndex) + 1
                    && (isOpaqueFullCubeNode(shell, above)
                        || (selfKind != FULL_CUBE_OPAQUE
                            && isSameNonOpaqueFullCube(shell, above, selfKind, topArgb)))) {
                    cullTop = true;
                }
            }
            if (nodeIndex + 1 < colEnd) {
                final int below = nodeIndex + 1;
                if (shell.nodeYTop(below) == shell.nodeYBottom(nodeIndex) - 1
                    && (isOpaqueFullCubeNode(shell, below)
                        || (selfKind != FULL_CUBE_OPAQUE
                            && isSameNonOpaqueFullCube(shell, below, selfKind, topArgb)))) {
                    cullBottom = true;
                }
            }
            if (!cullTop) {
                emitIntFace(MeshVertexFormat.FACE_POS_Y, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags, matClass);
            }
            if (!cullBottom) {
                emitIntFace(MeshVertexFormat.FACE_NEG_Y, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags, matClass);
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
                final int nwx = wx + dx;
                final int nwz = wz + dz;
                final int nSlot = ((nwz - originZ) + K1_BORDER) * K1_GRID + ((nwx - originX) + K1_BORDER);
                byte occKind = shellOccKind[nSlot];
                if (occKind == OCC_UNKNOWN) {
                    occKind = loadShellOccSlot(nSlot, nwx, nwz);
                }
                if (occKind == OCC_SINGLE_OPAQUE_CUBE) {
                    final int nBot = shellOccBot[nSlot];
                    final int nTop = shellOccTop[nSlot] + 1;
                    final int faceY0 = (closeBase && nTop < y0 && (y0 - nTop) <= MAX_SHELL_BASE_CLOSURE_DEPTH)
                        ? nTop
                        : y0;
                    final int na = Math.max(faceY0, nBot);
                    final int nb = Math.min(y1, nTop);
                    if (na <= faceY0 && nb >= y1) {
                        continue;
                    }
                    if (nb > na) {
                        if (na > faceY0) {
                            emitIntFace(faceDir, x0, faceY0, z0, x1, na, z1,
                                topArgb, sideArgb, blockLight, attrFlags, matClass);
                        }
                        if (nb < y1) {
                            emitIntFace(faceDir, x0, nb, z0, x1, y1, z1,
                                topArgb, sideArgb, blockLight, attrFlags, matClass);
                        }
                        continue;
                    }
                    emitIntFace(faceDir, x0, faceY0, z0, x1, y1, z1,
                        topArgb, sideArgb, blockLight, attrFlags, matClass);
                    continue;
                }
                if (occKind == OCC_SINGLE_OCCLUDER) {
                    final int nBot = shellOccBot[nSlot];
                    final int faceY0 = (closeBase && nBot < y0 && (y0 - nBot) <= MAX_SHELL_BASE_CLOSURE_DEPTH)
                        ? nBot
                        : y0;
                    emitIntFace(faceDir, x0, faceY0, z0, x1, y1, z1,
                        topArgb, sideArgb, blockLight, attrFlags, matClass);
                    continue;
                }
                if (occKind == OCC_EMPTY
                    || (opaque && occKind == OCC_SINGLE_NON_OCCLUDER)) {
                    emitIntFace(faceDir, x0, y0, z0, x1, y1, z1,
                        topArgb, sideArgb, blockLight, attrFlags, matClass);
                    continue;
                }
                final ChunkShell nShell = shellFor(nwx >> 4, nwz >> 4);
                int faceY0 = y0;
                int coverCount = 0;
                if (nShell != null) {
                    if (!nShell.isEmpty()) {
                        final int nCol = ((nwz & 15) << 4) | (nwx & 15);
                        final int ns = nShell.columnStart(nCol);
                        final int ne = nShell.columnEnd(nCol);
                        if (closeBase) {
                            boolean neighborTouchesY0 = false;
                            int highestSupportBelowY0 = Integer.MIN_VALUE;
                            for (int j = ns; j < ne; j++) {
                                if (isOpaqueFullCubeNode(nShell, j)) {
                                    final int nb = nShell.nodeYBottom(j);
                                    final int nt = nShell.nodeYTop(j) + 1;
                                    if (nb <= y0 && nt >= y0) {
                                        neighborTouchesY0 = true;
                                        break;
                                    }
                                    if (nt < y0 && nt > highestSupportBelowY0) {
                                        highestSupportBelowY0 = nt;
                                    }
                                } else if (isOccluderNode(nShell, j)) {
                                    final int nb = nShell.nodeYBottom(j);
                                    final int nt = nShell.nodeYTop(j) + 1;
                                    if (nb < y0 && nt >= y0) {
                                        // Extend behind partial-height neighbor (slab/snow/stairs) down to its base.
                                        if (nb > highestSupportBelowY0) {
                                            highestSupportBelowY0 = nb;
                                        }
                                    } else if (nt <= y0 && nb > highestSupportBelowY0) {
                                        highestSupportBelowY0 = nb;
                                    }
                                }
                            }
                            if (!neighborTouchesY0
                                && highestSupportBelowY0 != Integer.MIN_VALUE
                                && (y0 - highestSupportBelowY0) <= MAX_SHELL_BASE_CLOSURE_DEPTH) {
                                faceY0 = highestSupportBelowY0;
                            }
                        }
                        for (int j = ns; j < ne && coverCount < coverA.length; j++) {
                            final boolean covers = isOpaqueFullCubeNode(nShell, j)
                                || (!opaque && selfKind != FULL_CUBE_OPAQUE
                                    && isSameNonOpaqueFullCube(nShell, j, selfKind, topArgb));
                            if (!covers) {
                                continue;
                            }
                            final int a = Math.max(faceY0, nShell.nodeYBottom(j));
                            final int b = Math.min(y1, nShell.nodeYTop(j) + 1);
                            if (b > a) {
                                coverA[coverCount] = a;
                                coverB[coverCount] = b;
                                coverCount++;
                            }
                        }
                    }
                } else {
                    // Neighbor chunk has no shell (K=1 fallback or predicted terrain): cull hidden
                    // subterranean side faces below the neighbor's solid ground top, and close any
                    // vertical drop down to a lower K=1 solid ground top so borders stay watertight.
                    final CompositeColumnView.K1Column nCol = sampleNeighborK1(nwx, nwz);
                    if (nCol != null && nCol.valid() && !nCol.voidColumn()) {
                        final int nSolidTop = Math.round(k1SolidTopY(nCol));
                        if (closeBase && nSolidTop < y0 && (y0 - nSolidTop) <= MAX_SHELL_BASE_CLOSURE_DEPTH) {
                            faceY0 = nSolidTop;
                        }
                        final int b = Math.min(y1, nSolidTop);
                        if (b > faceY0) {
                            coverA[0] = faceY0;
                            coverB[0] = b;
                            coverCount = 1;
                        }
                    }
                }
                sortIntIntervals(coverA, coverB, coverCount);
                int cursor = faceY0;
                for (int p = 0; p < coverCount; p++) {
                    final int a = coverA[p];
                    final int b = coverB[p];
                    if (a > cursor) {
                        emitIntFace(faceDir, x0, cursor, z0, x1, a, z1,
                            topArgb, sideArgb, blockLight, attrFlags, matClass);
                    }
                    if (b > cursor) {
                        cursor = b;
                    }
                }
                if (cursor < y1) {
                    emitIntFace(faceDir, x0, cursor, z0, x1, y1, z1,
                        topArgb, sideArgb, blockLight, attrFlags, matClass);
                }
            }
        }

        /**
         * Neighbor-aware fluid volume emission: eliminates internal 1x1 vertical water curtains
         * between adjacent ocean/river columns and seafloor-coplanar {@code -Y} faces that
         * otherwise Z-fight and alpha-flicker across chunk boundaries.
         */
        void emitShellFluidVolume(
            final ChunkShell shell,
            final int colStart,
            final int colEnd,
            final int nodeIndex,
            final int wx,
            final int wz,
            final float y0,
            final float y1,
            final int topArgb,
            final int sideArgb,
            final byte fluidFlags,
            final int blockLight
        ) {
            emitShellFluidVolume(
                shell, colStart, colEnd, nodeIndex, wx, wz,
                y0, y1, topArgb, sideArgb, fluidFlags, blockLight,
                false, false, false
            );
        }

        void emitShellFluidVolume(
            final ChunkShell shell,
            final int colStart,
            final int colEnd,
            final int nodeIndex,
            final int wx,
            final int wz,
            final float y0,
            final float y1,
            final int topArgb,
            final int sideArgb,
            final byte fluidFlags,
            final int blockLight,
            final boolean forceCullTop,
            final boolean forceCullBottom,
            final boolean skipSides
        ) {
            if (y1 <= y0 + EPS) {
                return;
            }
            final float x0 = wx;
            final float x1 = wx + 1.0f;
            final float z0 = wz;
            final float z1 = wz + 1.0f;
            final int attrFlags = attrFlagsForShellFlags(fluidFlags, topArgb);
            final int waterDepth = Math.max(1, Math.min(MeshVertexFormat.WATER_DEPTH_MASK, Math.round(y1 - y0)));
            final int nodeTop = shell.nodeYTop(nodeIndex);
            final boolean reachesFullTop = y1 >= nodeTop + 1.0f - EPS;

            boolean cullTop = forceCullTop;
            if (!cullTop && reachesFullTop && nodeIndex > colStart) {
                final int above = nodeIndex - 1;
                if (shell.nodeYBottom(above) <= nodeTop + 1
                    && (isOpaqueFullCubeNode(shell, above)
                        || isFluidOrWaterloggedNode(shell, above))) {
                    cullTop = true;
                }
            }
            boolean cullBottom = forceCullBottom;
            if (!cullBottom && nodeIndex + 1 < colEnd) {
                final int below = nodeIndex + 1;
                if (Math.abs((shell.nodeYTop(below) + 1.0f) - y0) < EPS
                    && (isOpaqueFullCubeNode(shell, below)
                        || isFluidOrWaterloggedNode(shell, below))) {
                    cullBottom = true;
                }
            }

            if (!cullTop) {
                emitFace(MeshVertexFormat.FACE_POS_Y, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags, waterDepth, MeshVertexFormat.MAT_WATER);
            }
            if (!cullBottom) {
                emitFace(MeshVertexFormat.FACE_NEG_Y, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags, waterDepth, MeshVertexFormat.MAT_WATER);
            }

            if (skipSides) {
                return;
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
                final int count = collectFluidSideCovers(wx + dx, wz + dz, y0, y1);
                emitUncoveredSideIntervals(
                    faceDir, x0, z0, x1, z1, y0, y1, count,
                    topArgb, sideArgb, blockLight, attrFlags, waterDepth, MeshVertexFormat.MAT_WATER
                );
            }
        }

        /**
         * Emits the waterlogged fluid volume for a non-fluid host block without creating faces
         * coplanar with the host block's own full-width slabs/steps/cubes or neighboring water/solids.
         */
        void emitWaterloggedFluidVolume(
            final ChunkShell shell,
            final int colStart,
            final int colEnd,
            final int nodeIndex,
            final ShellShape hostShape,
            final int hostMeta,
            final int wx,
            final int wz,
            final ShellShapeGeometry.SubBox waterBox,
            final int blockLight
        ) {
            float fy0 = waterBox.y0();
            float fy1 = waterBox.y1();
            boolean cullHostTop = false;
            boolean cullHostBottom = false;
            boolean skipSides = false;
            if (hostShape == ShellShape.FULL_CUBE) {
                // Host cube occupies the full 1x1x1 bounds; skip coplanar bottom and side faces
                // so waterlogged roots/leaves do not Z-fight with the host shell.
                cullHostBottom = true;
                skipSides = true;
            } else if (hostShape == ShellShape.SLAB_BOTTOM || hostShape == ShellShape.SNOW_LAYER) {
                final float h = ((hostMeta & 0xF) + 1) * INV16;
                final float slabTop = shell.nodeYTop(nodeIndex) + h;
                if (slabTop >= fy0 - EPS) {
                    fy0 = Math.max(fy0, slabTop);
                    cullHostBottom = true;
                }
            } else if (hostShape == ShellShape.SLAB_TOP) {
                final float t = ((hostMeta & 0xF) + 1) * INV16;
                final float slabBottom = shell.nodeYTop(nodeIndex) + 1.0f - t;
                if (slabBottom <= fy1 + EPS) {
                    fy1 = Math.min(fy1, slabBottom);
                    cullHostTop = true;
                }
            } else if (hostShape == ShellShape.STAIRS) {
                final boolean topHalf = (hostMeta & 0x4) != 0;
                final float mid = shell.nodeYTop(nodeIndex) + 0.5f;
                if (!topHalf) {
                    if (mid >= fy0 - EPS) {
                        fy0 = Math.max(fy0, mid);
                        cullHostBottom = true;
                    }
                } else {
                    if (mid <= fy1 + EPS) {
                        fy1 = Math.min(fy1, mid);
                        cullHostTop = true;
                    }
                }
            }
            if (fy1 <= fy0 + EPS) {
                return;
            }
            emitShellFluidVolume(
                shell, colStart, colEnd, nodeIndex, wx, wz,
                fy0, fy1, waterBox.topArgb(), waterBox.sideArgb(), waterBox.flags(), blockLight,
                cullHostTop, cullHostBottom, skipSides
            );
        }

        private int collectFluidSideCovers(
            final int nwx,
            final int nwz,
            final float y0,
            final float y1
        ) {
            final ChunkShell nShell = shellFor(Math.floorDiv(nwx, 16), Math.floorDiv(nwz, 16));
            int count = 0;
            if (nShell != null) {
                if (!nShell.isEmpty()) {
                    final int nlx = Math.floorMod(nwx, 16);
                    final int nlz = Math.floorMod(nwz, 16);
                    final int nCol = (nlz << 4) | nlx;
                    final int ns = nShell.columnStart(nCol);
                    final int ne = nShell.columnEnd(nCol);
                    for (int j = ns; j < ne && count < fCoverA.length; j++) {
                        final ShellShape nShape = nShell.nodeShape(j);
                        final byte nFlags = nShell.nodeFlags(j);
                        final boolean isBottomNode = (j == ne - 1);
                        float na;
                        float nb;
                        if (isOpaqueFullCubeNode(nShell, j)) {
                            // Bottom-most opaque ground stops vertical shell scanning; extend
                            // subsurface cover to y0 so stepped riverbeds/banks never leak curtains.
                            na = isBottomNode
                                ? Math.min(y0, (float) nShell.nodeYBottom(j))
                                : nShell.nodeYBottom(j);
                            nb = nShell.nodeYTop(j) + 1.0f;
                        } else if (nShape == ShellShape.FLUID_SURFACE) {
                            na = fluidNodeBottomY(nShell, ns, ne, j);
                            if (isBottomNode) {
                                // Handle QualityTier.maxLayers truncation below a neighbor fluid surface.
                                na = Math.min(na, y0);
                            }
                            nb = nShell.nodeYTop(j) + ((nShell.nodeMeta(j) & 0xF) + 1) * INV16;
                        } else if ((nFlags & ChunkShell.FLAG_WATERLOGGED) != 0) {
                            na = nShell.nodeYBottom(j);
                            if (j + 1 < ne) {
                                // Extend through submerged water down to the next neighbor layer (e.g. mud seafloor).
                                na = Math.min(na, nShell.nodeYTop(j + 1) + 1.0f);
                            } else {
                                // Bottom-most waterlogged node (e.g. truncated by maxLayers): cover down to y0.
                                na = Math.min(na, y0);
                            }
                            final boolean submergedUnderFluid = j > ns
                                && ((nShell.nodeShape(j - 1) == ShellShape.FLUID_SURFACE
                                        && fluidNodeBottomY(nShell, ns, ne, j - 1) <= nShell.nodeYTop(j) + 1.0f + EPS)
                                    || ((nShell.nodeFlags(j - 1) & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_WATERLOGGED)) != 0
                                        && nShell.nodeYBottom(j - 1) <= nShell.nodeYTop(j) + 1));
                            nb = (nShape == ShellShape.FULL_CUBE || submergedUnderFluid)
                                ? (nShell.nodeYTop(j) + 1.0f)
                                : (nShell.nodeYTop(j) + 14.0f * INV16);
                        } else if (nShape == ShellShape.FULL_CUBE
                            && (nFlags & ChunkShell.FLAG_FLUID) == 0
                            && ((nFlags & ChunkShell.FLAG_CUTOUT) != 0
                                || nonFluidFullCubeKind(nFlags, nShell.nodeTopArgb(j)) == FULL_CUBE_FOLIAGE)) {
                            // Cutout/foliage full cubes (e.g. mangrove_roots, leaves) bordering water:
                            // cover their vertical span (and subsurface if truncated bottom-most).
                            final boolean isTruncated = (nFlags
                                & (ChunkShell.FLAG_TRUNCATED_BY_LAYER_LIMIT | ChunkShell.FLAG_TRUNCATED_BY_SCAN_DEPTH)) != 0;
                            na = (isBottomNode && isTruncated)
                                ? Math.min(y0, (float) nShell.nodeYBottom(j))
                                : nShell.nodeYBottom(j);
                            nb = nShell.nodeYTop(j) + 1.0f;
                        } else if ((nFlags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_CUTOUT)) == 0
                            && (nShape == ShellShape.SLAB_BOTTOM
                                || nShape == ShellShape.SNOW_LAYER
                                || nShape == ShellShape.SLAB_TOP)) {
                            final float h = ((nShell.nodeMeta(j) & 0xF) + 1) * INV16;
                            na = nShape == ShellShape.SLAB_TOP
                                ? (nShell.nodeYTop(j) + 1.0f - h)
                                : nShell.nodeYBottom(j);
                            nb = nShape == ShellShape.SLAB_TOP
                                ? (nShell.nodeYTop(j) + 1.0f)
                                : (nShell.nodeYTop(j) + h);
                        } else {
                            continue;
                        }
                        final float a = Math.max(y0, na);
                        final float b = Math.min(y1, nb);
                        if (b > a + EPS) {
                            fCoverA[count] = a;
                            fCoverB[count] = b;
                            count++;
                        }
                    }
                }
            } else {
                final CompositeColumnView.K1Column nCol = sampleNeighborK1(nwx, nwz);
                if (nCol != null && nCol.valid() && !nCol.voidColumn()) {
                    final float nTop = nCol.water()
                        ? Math.max(nCol.floorY() + 1.0f, nCol.surfaceY() + 14.0f * INV16)
                        : k1SolidTopY(nCol);
                    final float b = Math.min(y1, nTop);
                    if (b > y0 + EPS) {
                        fCoverA[0] = y0;
                        fCoverB[0] = b;
                        count = 1;
                    }
                }
            }
            sortFloatIntervals(fCoverA, fCoverB, count);
            return count;
        }

        void emitShellHorizontalSlab(
            final ChunkShell shell,
            final int colStart,
            final int colEnd,
            final int nodeIndex,
            final int wx,
            final int wz,
            final float y0,
            final float y1,
            final int topArgb,
            final int sideArgb,
            final byte nodeFlags,
            final int blockLight,
            final int matClass
        ) {
            if (y1 <= y0 + EPS) {
                return;
            }
            final float x0 = wx;
            final float x1 = wx + 1.0f;
            final float z0 = wz;
            final float z1 = wz + 1.0f;
            final int attrFlags = attrFlagsForShellFlags(nodeFlags, topArgb);
            final boolean opaque = (nodeFlags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_CUTOUT)) == 0;
            final boolean closeBase = opaque
                && shell.nodeShape(nodeIndex) != ShellShape.SLAB_TOP
                && isBottomMostOpaqueGroundNode(shell, colEnd, nodeIndex);

            boolean cullTop = false;
            boolean cullBottom = false;
            if (nodeIndex > colStart) {
                final int above = nodeIndex - 1;
                if (Math.abs(shell.nodeYBottom(above) - y1) < EPS
                    && isOpaqueFullCubeNode(shell, above)) {
                    cullTop = true;
                }
            }
            if (nodeIndex + 1 < colEnd) {
                final int below = nodeIndex + 1;
                if (Math.abs((shell.nodeYTop(below) + 1.0f) - y0) < EPS
                    && isOpaqueFullCubeNode(shell, below)) {
                    cullBottom = true;
                }
            }
            if (!cullTop) {
                emitFace(MeshVertexFormat.FACE_POS_Y, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags, 0, matClass);
            }
            if (!cullBottom) {
                emitFace(MeshVertexFormat.FACE_NEG_Y, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags, 0, matClass);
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
                final float faceY0 = closeBase
                    ? resolveOpaqueSlabBaseClosureY0(wx + dx, wz + dz, y0)
                    : y0;
                final int count = collectOpaqueSlabSideCovers(wx + dx, wz + dz, faceY0, y1, opaque);
                emitUncoveredSideIntervals(
                    faceDir, x0, z0, x1, z1, faceY0, y1, count,
                    topArgb, sideArgb, blockLight, attrFlags, 0, matClass
                );
            }
        }

        private float resolveOpaqueSlabBaseClosureY0(final int nwx, final int nwz, final float y0) {
            final ChunkShell nShell = shellFor(Math.floorDiv(nwx, 16), Math.floorDiv(nwz, 16));
            if (nShell != null) {
                if (nShell.isEmpty()) {
                    return y0;
                }
                final int nlx = Math.floorMod(nwx, 16);
                final int nlz = Math.floorMod(nwz, 16);
                final int nCol = (nlz << 4) | nlx;
                final int ns = nShell.columnStart(nCol);
                final int ne = nShell.columnEnd(nCol);
                float highestBelow = Float.NEGATIVE_INFINITY;
                for (int j = ns; j < ne; j++) {
                    if (isOpaqueFullCubeNode(nShell, j)) {
                        final float nb = nShell.nodeYBottom(j);
                        final float nt = nShell.nodeYTop(j) + 1.0f;
                        if (nb <= y0 + EPS && nt >= y0 - EPS) {
                            return y0;
                        }
                        if (nt < y0 - EPS && nt > highestBelow) {
                            highestBelow = nt;
                        }
                    } else if (isOccluderNode(nShell, j)) {
                        final float nb = nShell.nodeYBottom(j);
                        final float nt = nShell.nodeYTop(j) + 1.0f;
                        if (nb < y0 - EPS && nt >= y0 - EPS) {
                            if (nb > highestBelow) {
                                highestBelow = nb;
                            }
                        } else if (nt <= y0 + EPS && nb > highestBelow) {
                            highestBelow = nb;
                        }
                    }
                }
                if (highestBelow != Float.NEGATIVE_INFINITY
                    && (y0 - highestBelow) <= MAX_SHELL_BASE_CLOSURE_DEPTH) {
                    return highestBelow;
                }
                return y0;
            }
            final CompositeColumnView.K1Column nCol = sampleNeighborK1(nwx, nwz);
            if (nCol != null && nCol.valid() && !nCol.voidColumn()) {
                final float nSolidTop = k1SolidTopY(nCol);
                if (nSolidTop < y0 - EPS && (y0 - nSolidTop) <= MAX_SHELL_BASE_CLOSURE_DEPTH) {
                    return nSolidTop;
                }
            }
            return y0;
        }

        private int collectOpaqueSlabSideCovers(
            final int nwx,
            final int nwz,
            final float y0,
            final float y1,
            final boolean includeNeighborSlabs
        ) {
            final ChunkShell nShell = shellFor(Math.floorDiv(nwx, 16), Math.floorDiv(nwz, 16));
            int count = 0;
            if (nShell != null) {
                if (!nShell.isEmpty()) {
                    final int nlx = Math.floorMod(nwx, 16);
                    final int nlz = Math.floorMod(nwz, 16);
                    final int nCol = (nlz << 4) | nlx;
                    final int ns = nShell.columnStart(nCol);
                    final int ne = nShell.columnEnd(nCol);
                    for (int j = ns; j < ne && count < fCoverA.length; j++) {
                        final byte nFlags = nShell.nodeFlags(j);
                        if ((nFlags & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT | ChunkShell.FLAG_CUTOUT)) != 0) {
                            continue;
                        }
                        final ShellShape nShape = nShell.nodeShape(j);
                        final float na;
                        final float nb;
                        if (nShape == ShellShape.FULL_CUBE) {
                            na = nShell.nodeYBottom(j);
                            nb = nShell.nodeYTop(j) + 1.0f;
                        } else if (includeNeighborSlabs
                            && (nShape == ShellShape.SLAB_BOTTOM
                                || nShape == ShellShape.SNOW_LAYER
                                || nShape == ShellShape.SLAB_TOP)) {
                            final float h = ((nShell.nodeMeta(j) & 0xF) + 1) * INV16;
                            na = nShape == ShellShape.SLAB_TOP
                                ? (nShell.nodeYTop(j) + 1.0f - h)
                                : nShell.nodeYBottom(j);
                            nb = nShape == ShellShape.SLAB_TOP
                                ? (nShell.nodeYTop(j) + 1.0f)
                                : (nShell.nodeYTop(j) + h);
                        } else {
                            continue;
                        }
                        final float a = Math.max(y0, na);
                        final float b = Math.min(y1, nb);
                        if (b > a + EPS) {
                            fCoverA[count] = a;
                            fCoverB[count] = b;
                            count++;
                        }
                    }
                }
            } else {
                final CompositeColumnView.K1Column nCol = sampleNeighborK1(nwx, nwz);
                if (nCol != null && nCol.valid() && !nCol.voidColumn()) {
                    final float b = Math.min(y1, k1SolidTopY(nCol));
                    if (b > y0 + EPS) {
                        fCoverA[0] = y0;
                        fCoverB[0] = b;
                        count = 1;
                    }
                }
            }
            sortFloatIntervals(fCoverA, fCoverB, count);
            return count;
        }

        private void emitUncoveredSideIntervals(
            final int faceDir,
            final float x0,
            final float z0,
            final float x1,
            final float z1,
            final float y0,
            final float y1,
            final int coverCount,
            final int topArgb,
            final int sideArgb,
            final int blockLight,
            final int attrFlags,
            final int waterDepth,
            final int matClass
        ) {
            float cursor = y0;
            for (int p = 0; p < coverCount; p++) {
                final float a = fCoverA[p];
                final float b = fCoverB[p];
                if (a > cursor + EPS) {
                    emitFace(faceDir, x0, cursor, z0, x1, a, z1,
                        topArgb, sideArgb, blockLight, attrFlags, waterDepth, matClass);
                }
                if (b > cursor) {
                    cursor = b;
                }
            }
            if (cursor < y1 - EPS) {
                emitFace(faceDir, x0, cursor, z0, x1, y1, z1,
                    topArgb, sideArgb, blockLight, attrFlags, waterDepth, matClass);
            }
        }

        private static void sortIntIntervals(final int[] a, final int[] b, final int count) {
            for (int p = 1; p < count; p++) {
                final int ka = a[p];
                final int kb = b[p];
                int q = p - 1;
                while (q >= 0 && a[q] > ka) {
                    a[q + 1] = a[q];
                    b[q + 1] = b[q];
                    q--;
                }
                a[q + 1] = ka;
                b[q + 1] = kb;
            }
        }

        private static void sortFloatIntervals(final float[] a, final float[] b, final int count) {
            for (int p = 1; p < count; p++) {
                final float ka = a[p];
                final float kb = b[p];
                int q = p - 1;
                while (q >= 0 && a[q] > ka) {
                    a[q + 1] = a[q];
                    b[q + 1] = b[q];
                    q--;
                }
                a[q + 1] = ka;
                b[q + 1] = kb;
            }
        }

        void emitSubBoxCulled(
            final ChunkShell shell,
            final int colStart,
            final int colEnd,
            final int nodeIndex,
            final int wx,
            final int wz,
            final ShellShapeGeometry.SubBox box,
            final int blockLight
        ) {
            final int attrFlags = attrFlagsForShellFlags(box.flags(), box.topArgb());
            final int top = box.topArgb();
            final int side = box.sideArgb();
            final float x0 = box.x0();
            final float y0 = box.y0();
            final float z0 = box.z0();
            final float x1 = box.x1();
            final float y1 = box.y1();
            final float z1 = box.z1();
            final boolean fullXZ = Math.abs(x0 - wx) < EPS
                && Math.abs(x1 - (wx + 1.0f)) < EPS
                && Math.abs(z0 - wz) < EPS
                && Math.abs(z1 - (wz + 1.0f)) < EPS;

            for (int faceDir = 0; faceDir < 6; faceDir++) {
                if (isSubBoxFaceCoveredByOpaqueNeighbor(
                    shell, colStart, colEnd, nodeIndex, wx, wz,
                    faceDir, x0, y0, z0, x1, y1, z1, fullXZ
                )) {
                    continue;
                }
                emitFace(faceDir, x0, y0, z0, x1, y1, z1, top, side, blockLight, attrFlags);
            }
        }

        private boolean isSubBoxFaceCoveredByOpaqueNeighbor(
            final ChunkShell shell,
            final int colStart,
            final int colEnd,
            final int nodeIndex,
            final int wx,
            final int wz,
            final int faceDir,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final boolean fullXZ
        ) {
            if (faceDir == MeshVertexFormat.FACE_POS_Y) {
                if (!fullXZ || nodeIndex <= colStart) {
                    return false;
                }
                final int above = nodeIndex - 1;
                return Math.abs(shell.nodeYBottom(above) - y1) < EPS
                    && isOpaqueFullCubeNode(shell, above);
            }
            if (faceDir == MeshVertexFormat.FACE_NEG_Y) {
                if (!fullXZ || nodeIndex + 1 >= colEnd) {
                    return false;
                }
                final int below = nodeIndex + 1;
                return Math.abs((shell.nodeYTop(below) + 1.0f) - y0) < EPS
                    && isOpaqueFullCubeNode(shell, below);
            }
            final int nwx;
            final int nwz;
            if (faceDir == MeshVertexFormat.FACE_POS_X) {
                if (Math.abs(x1 - (wx + 1.0f)) >= EPS) return false;
                nwx = wx + 1;
                nwz = wz;
            } else if (faceDir == MeshVertexFormat.FACE_NEG_X) {
                if (Math.abs(x0 - wx) >= EPS) return false;
                nwx = wx - 1;
                nwz = wz;
            } else if (faceDir == MeshVertexFormat.FACE_POS_Z) {
                if (Math.abs(z1 - (wz + 1.0f)) >= EPS) return false;
                nwx = wx;
                nwz = wz + 1;
            } else {
                if (Math.abs(z0 - wz) >= EPS) return false;
                nwx = wx;
                nwz = wz - 1;
            }
            final ChunkShell nShell = shellFor(Math.floorDiv(nwx, 16), Math.floorDiv(nwz, 16));
            if (nShell == null || nShell.isEmpty()) {
                return false;
            }
            final int nlx = Math.floorMod(nwx, 16);
            final int nlz = Math.floorMod(nwz, 16);
            final int nCol = (nlz << 4) | nlx;
            final int ns = nShell.columnStart(nCol);
            final int ne = nShell.columnEnd(nCol);
            for (int j = ns; j < ne; j++) {
                if (!isOpaqueFullCubeNode(nShell, j)) {
                    continue;
                }
                if (nShell.nodeYBottom(j) <= y0 + EPS && nShell.nodeYTop(j) + 1.0f >= y1 - EPS) {
                    return true;
                }
            }
            return false;
        }

        /** Zero-allocation diagonal cross-plant emission carrying 1-bit botanical cutout UVs. */
        void emitShellCrossPlant(
            final int wx,
            final int yTop,
            final int wz,
            final int meta,
            final int topArgb,
            final byte flags,
            final int blockLight
        ) {
            final float h = ((meta & 0xF) + 1) * INV16;
            final float qy0 = yTop;
            final float qy1 = yTop + h;
            final float a = 2.0f * INV16;
            final float b = 14.0f * INV16;
            final float xA = wx + a;
            final float xB = wx + b;
            final float zA = wz + a;
            final float zB = wz + b;
            emitDoubleSidedCutoutQuad(
                xA, qy0, zA, xB, qy0, zB, xB, qy1, zB, xA, qy1, zA,
                MeshVertexFormat.FACE_DIAG_NEG_X_POS_Z, topArgb, flags, blockLight
            );
            emitDoubleSidedCutoutQuad(
                xB, qy0, zA, xA, qy0, zB, xA, qy1, zB, xB, qy1, zA,
                MeshVertexFormat.FACE_DIAG_NEG_X_NEG_Z, topArgb, flags, blockLight
            );
        }

        private void emitDoubleSidedCutoutQuad(
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final float x2, final float y2, final float z2,
            final float x3, final float y3, final float z3,
            final int frontDir,
            final int argb,
            final byte qFlags,
            final int blockLight
        ) {
            // Cutout plants belong in the depth-writing cutout segment of opaque indices
            // so they cast shadows, allow Early-Z on pure solid terrain, and aren't overwritten by water.
            final int attrFlags = MeshVertexFormat.ATTR_DOUBLE_SIDED | MeshVertexFormat.ATTR_CUTOUT
                | (attrFlagsForShellFlags(qFlags, argb) & ~MeshVertexFormat.ATTR_TRANSLUCENT);
            final int light = Math.max(0, Math.min(15, blockLight));
            final int matClass = MeshVertexFormat.MAT_FOLIAGE;

            final int frontColor = MeshVertexFormat.shadeArgbForFace(argb, frontDir);
            final int f0 = appendVertex(x0, y0, z0,
                MeshVertexFormat.packQuadAttributes(frontDir, 3, light, attrFlags, 0, 0, matClass), frontColor);
            final int f1 = appendVertex(x1, y1, z1,
                MeshVertexFormat.packQuadAttributes(frontDir, 3, light, attrFlags, 1, 0, matClass), frontColor);
            final int f2 = appendVertex(x2, y2, z2,
                MeshVertexFormat.packQuadAttributes(frontDir, 3, light, attrFlags, 1, 1, matClass), frontColor);
            final int f3 = appendVertex(x3, y3, z3,
                MeshVertexFormat.packQuadAttributes(frontDir, 3, light, attrFlags, 0, 1, matClass), frontColor);
            appendQuadIndices(BUCKET_CUTOUT, f0, f1, f2, f3);

            final int backDir = MeshVertexFormat.oppositeFaceDir(frontDir);
            final int backColor = MeshVertexFormat.shadeArgbForFace(argb, backDir);
            final int b0 = appendVertex(x0, y0, z0,
                MeshVertexFormat.packQuadAttributes(backDir, 3, light, attrFlags, 0, 0, matClass), backColor);
            final int b1 = appendVertex(x3, y3, z3,
                MeshVertexFormat.packQuadAttributes(backDir, 3, light, attrFlags, 0, 1, matClass), backColor);
            final int b2 = appendVertex(x2, y2, z2,
                MeshVertexFormat.packQuadAttributes(backDir, 3, light, attrFlags, 1, 1, matClass), backColor);
            final int b3 = appendVertex(x1, y1, z1,
                MeshVertexFormat.packQuadAttributes(backDir, 3, light, attrFlags, 1, 0, matClass), backColor);
            appendQuadIndices(BUCKET_CUTOUT, b0, b1, b2, b3);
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
            int attrFlags = attrFlagsForShellFlags(quad.flags(), quad.argb());
            if (quad.doubleSided()) {
                attrFlags |= MeshVertexFormat.ATTR_DOUBLE_SIDED;
            }
            if (quad.cutout()) {
                attrFlags |= MeshVertexFormat.ATTR_CUTOUT;
                attrFlags &= ~MeshVertexFormat.ATTR_TRANSLUCENT;
            }
            final int bucket = bucketForAttrFlags(attrFlags);
            final int matClass = quad.cutout()
                ? MeshVertexFormat.MAT_FOLIAGE
                : MeshVertexFormat.MAT_DEFAULT;
            final int light = Math.max(0, Math.min(15, blockLight));

            final int frontDir = dir;
            final int frontColor = MeshVertexFormat.shadeArgbForFace(quad.argb(), frontDir);
            final int f0 = appendVertex(quad.x0(), quad.y0(), quad.z0(),
                MeshVertexFormat.packQuadAttributes(frontDir, 3, light, attrFlags, 0, 0, matClass), frontColor);
            final int f1 = appendVertex(quad.x1(), quad.y1(), quad.z1(),
                MeshVertexFormat.packQuadAttributes(frontDir, 3, light, attrFlags, 1, 0, matClass), frontColor);
            final int f2 = appendVertex(quad.x2(), quad.y2(), quad.z2(),
                MeshVertexFormat.packQuadAttributes(frontDir, 3, light, attrFlags, 1, 1, matClass), frontColor);
            final int f3 = appendVertex(quad.x3(), quad.y3(), quad.z3(),
                MeshVertexFormat.packQuadAttributes(frontDir, 3, light, attrFlags, 0, 1, matClass), frontColor);
            appendQuadIndices(bucket, f0, f1, f2, f3);

            if (quad.doubleSided()) {
                final int backDir = MeshVertexFormat.oppositeFaceDir(frontDir);
                final int backColor = MeshVertexFormat.shadeArgbForFace(quad.argb(), backDir);
                final int b0 = appendVertex(quad.x0(), quad.y0(), quad.z0(),
                    MeshVertexFormat.packQuadAttributes(backDir, 3, light, attrFlags, 0, 0, matClass), backColor);
                final int b1 = appendVertex(quad.x3(), quad.y3(), quad.z3(),
                    MeshVertexFormat.packQuadAttributes(backDir, 3, light, attrFlags, 0, 1, matClass), backColor);
                final int b2 = appendVertex(quad.x2(), quad.y2(), quad.z2(),
                    MeshVertexFormat.packQuadAttributes(backDir, 3, light, attrFlags, 1, 1, matClass), backColor);
                final int b3 = appendVertex(quad.x1(), quad.y1(), quad.z1(),
                    MeshVertexFormat.packQuadAttributes(backDir, 3, light, attrFlags, 1, 0, matClass), backColor);
                appendQuadIndices(bucket, b0, b1, b2, b3);
            }
        }

        // ---- K=1 fallback emission (zero-allocation primitive grid path) ---------------

        void emitK1PredictedTreeColumnFast(
            final int lx,
            final int lz,
            final int wx,
            final int wz,
            final int slot
        ) {
            final int groundY = k1Buf.floorY[slot];
            final int canopyTopY = k1Buf.surfaceY[slot];
            final int treeHeight = canopyTopY - groundY;
            final int groundArgb = k1Buf.floorArgb[slot];
            emitK1SolidColumnFast(
                lx, lz, wx, wz, groundY,
                groundArgb, CompositeColumnView.darkenSide(groundArgb), 0
            );

            final int canopyThickness = treeHeight >= 5 ? 3 : 2;
            final int canopyBottomY = Math.max(groundY + 2, canopyTopY - canopyThickness + 1);
            final int x0 = wx;
            final int x1 = wx + 1;
            final int z0 = wz;
            final int z1 = wz + 1;
            final int y0 = Math.min(canopyBottomY, canopyTopY);
            final int y1 = canopyTopY + 1;
            final int topArgb = k1Buf.topArgb[slot];
            final int sideArgb = k1Buf.sideArgb[slot];
            final int light = k1Buf.blockLight[slot] & 0xF;
            emitIntFace(MeshVertexFormat.FACE_POS_Y, x0, y0, z0, x1, y1, z1,
                topArgb, sideArgb, light, 0, MeshVertexFormat.MAT_FOLIAGE);
            emitIntFace(MeshVertexFormat.FACE_NEG_Y, x0, y0, z0, x1, y1, z1,
                sideArgb, sideArgb, light, 0, MeshVertexFormat.MAT_FOLIAGE);

            final byte[] flags = k1Buf.flags;
            final short[] surfY = k1Buf.surfaceY;
            final short[] flrY = k1Buf.floorY;
            for (int d = 0; d < 4; d++) {
                final int nSlot;
                final int faceDir;
                switch (d) {
                    case 0: nSlot = slot + 1; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: nSlot = slot - 1; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: nSlot = slot + K1_GRID; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: nSlot = slot - K1_GRID; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                if ((flags[nSlot] & ObliqueColumnSource.K1GridBuffer.FLAG_TREE) != 0) {
                    final int nbTop = surfY[nSlot];
                    final int nbFloor = flrY[nSlot];
                    final int nbThickness = (nbTop - nbFloor) >= 5 ? 3 : 2;
                    final int nbY0 = Math.min(Math.max(nbFloor + 2, nbTop - nbThickness + 1), nbTop);
                    final int nbY1 = nbTop + 1;
                    if (nbY0 <= y0 && nbY1 >= y1) {
                        continue;
                    }
                }
                emitIntFace(faceDir, x0, y0, z0, x1, y1, z1,
                    topArgb, sideArgb, light, 0, MeshVertexFormat.MAT_FOLIAGE);
            }

            if (y0 > groundY + 1 && isPredictedTrunkColumnFast(slot, wx, wz, canopyTopY)) {
                final int trunkY0 = groundY + 1;
                final int trunkY1 = y0;
                emitIntFace(MeshVertexFormat.FACE_POS_X, x0, trunkY0, z0, x1, trunkY1, z1,
                    PREDICTED_TRUNK_TOP_ARGB, PREDICTED_TRUNK_SIDE_ARGB, 0, 0, MeshVertexFormat.MAT_DEFAULT);
                emitIntFace(MeshVertexFormat.FACE_NEG_X, x0, trunkY0, z0, x1, trunkY1, z1,
                    PREDICTED_TRUNK_TOP_ARGB, PREDICTED_TRUNK_SIDE_ARGB, 0, 0, MeshVertexFormat.MAT_DEFAULT);
                emitIntFace(MeshVertexFormat.FACE_POS_Z, x0, trunkY0, z0, x1, trunkY1, z1,
                    PREDICTED_TRUNK_TOP_ARGB, PREDICTED_TRUNK_SIDE_ARGB, 0, 0, MeshVertexFormat.MAT_DEFAULT);
                emitIntFace(MeshVertexFormat.FACE_NEG_Z, x0, trunkY0, z0, x1, trunkY1, z1,
                    PREDICTED_TRUNK_TOP_ARGB, PREDICTED_TRUNK_SIDE_ARGB, 0, 0, MeshVertexFormat.MAT_DEFAULT);
            }
        }

        private boolean isPredictedTrunkColumnFast(
            final int slot,
            final int wx,
            final int wz,
            final int canopyTopY
        ) {
            boolean allNeighborsFoliage = true;
            boolean strictPeak = true;
            final byte[] flags = k1Buf.flags;
            final short[] surfY = k1Buf.surfaceY;
            for (int d = 0; d < 4; d++) {
                final int nSlot = d == 0 ? slot + 1 : (d == 1 ? slot - 1 : (d == 2 ? slot + K1_GRID : slot - K1_GRID));
                if ((flags[nSlot] & ObliqueColumnSource.K1GridBuffer.FLAG_TREE) == 0) {
                    allNeighborsFoliage = false;
                    continue;
                }
                final int nbY = surfY[nSlot];
                if (nbY > canopyTopY) {
                    return false;
                }
                if (nbY == canopyTopY) {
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

        void emitK1SolidColumnFast(
            final int lx,
            final int lz,
            final int wx,
            final int wz,
            final int topBlockY,
            final int topArgb,
            final int sideArgb,
            final int blockLight
        ) {
            final int x0 = wx;
            final int x1 = wx + 1;
            final int z0 = wz;
            final int z1 = wz + 1;
            final int topY = topBlockY + 1;
            final int slot = (lz + K1_BORDER) * K1_GRID + (lx + K1_BORDER);
            emitIntFace(MeshVertexFormat.FACE_POS_Y, x0, topBlockY, z0, x1, topY, z1,
                topArgb, sideArgb, blockLight, 0, MeshVertexFormat.MAT_DEFAULT);
            final short[] solidTop = k1Buf.solidTopY;
            for (int d = 0; d < 4; d++) {
                final int nSlot;
                final int faceDir;
                switch (d) {
                    case 0: nSlot = slot + 1; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: nSlot = slot - 1; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: nSlot = slot + K1_GRID; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: nSlot = slot - K1_GRID; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                final int nSolid = solidTop[nSlot];
                final int base;
                if (nSolid != Short.MIN_VALUE) {
                    final int nTop = nSolid + 1;
                    if (topY <= nTop) {
                        continue;
                    }
                    base = nTop;
                } else {
                    base = topY - (int) K1_SKIRT_DEPTH;
                }
                emitIntFace(faceDir, x0, base, z0, x1, topY, z1,
                    topArgb, sideArgb, blockLight, 0, MeshVertexFormat.MAT_DEFAULT);
            }
        }

        void emitK1WaterColumnFast(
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
            float waterTop = surfaceY + 14.0f * INV16;
            final float waterBottom = floorY + 1.0f;
            if (waterTop <= waterBottom) {
                waterTop = waterBottom + 0.0625f;
            }
            final int waterDepth = Math.max(
                1, Math.min(MeshVertexFormat.WATER_DEPTH_MASK, Math.round(waterTop - waterBottom))
            );
            final int attrFlags = MeshVertexFormat.ATTR_TRANSLUCENT | MeshVertexFormat.ATTR_FLUID;
            final int light = Math.max(0, Math.min(15, blockLight));
            final int slot = (lz + K1_BORDER) * K1_GRID + (lx + K1_BORDER);

            // Fast integer-grid top water quad (no Math.rint / computeAo).
            final int outY = (int) Math.floor(waterTop);
            final boolean oNx = isSolidK1Slot(slot - 1, outY);
            final boolean oPx = isSolidK1Slot(slot + 1, outY);
            final boolean oNz = isSolidK1Slot(slot - K1_GRID, outY);
            final boolean oPz = isSolidK1Slot(slot + K1_GRID, outY);
            final int ao0 = aoLevel(oNx, oNz, isSolidK1Slot(slot - K1_GRID - 1, outY));
            final int ao1 = aoLevel(oNx, oPz, isSolidK1Slot(slot + K1_GRID - 1, outY));
            final int ao2 = aoLevel(oPx, oPz, isSolidK1Slot(slot + K1_GRID + 1, outY));
            final int ao3 = aoLevel(oPx, oNz, isSolidK1Slot(slot - K1_GRID + 1, outY));
            final int topAttrs = MeshVertexFormat.packAttributes(
                MeshVertexFormat.FACE_POS_Y, 0, light, attrFlags, waterDepth, MeshVertexFormat.MAT_WATER
            );
            bufferAxisQuad(
                BUCKET_TRANSLUCENT,
                waterTop - originY,
                x0 - originX, x1 - originX,
                z0 - originZ, z1 - originZ,
                packAo(ao0, ao3, ao1, ao2),
                topAttrs, topArgb, 0
            );

            final byte[] flags = k1Buf.flags;
            final short[] surfY = k1Buf.surfaceY;
            final short[] solidTop = k1Buf.solidTopY;
            for (int d = 0; d < 4; d++) {
                final int nSlot;
                final int faceDir;
                switch (d) {
                    case 0: nSlot = slot + 1; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: nSlot = slot - 1; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: nSlot = slot + K1_GRID; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: nSlot = slot - K1_GRID; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                final byte nf = flags[nSlot];
                final float base;
                if ((nf & ObliqueColumnSource.K1GridBuffer.FLAG_VALID) != 0
                    && (nf & ObliqueColumnSource.K1GridBuffer.FLAG_VOID) == 0) {
                    final float nTop = (nf & ObliqueColumnSource.K1GridBuffer.FLAG_WATER) != 0
                        ? surfY[nSlot] + 14.0f * INV16
                        : solidTop[nSlot] + 1.0f;
                    if (waterTop <= nTop + EPS) {
                        continue;
                    }
                    base = Math.max(waterBottom, nTop);
                } else {
                    base = Math.max(waterBottom, waterTop - K1_SKIRT_DEPTH);
                }
                if (base < waterTop - EPS) {
                    emitFace(faceDir, x0, base, z0, x1, waterTop, z1,
                        topArgb, sideArgb, light, attrFlags, waterDepth, MeshVertexFormat.MAT_WATER);
                }
            }
        }

        // ---- Coarse emission (LOD 1-4, fast integer-grid path) -------------------------

        private int coarseSolidTopBlockY(final int nSlot) {
            final byte nf = k1Buf.flags[nSlot];
            if ((nf & ObliqueColumnSource.K1GridBuffer.FLAG_VALID) == 0
                || (nf & ObliqueColumnSource.K1GridBuffer.FLAG_VOID) != 0) {
                return Integer.MIN_VALUE;
            }
            return (nf & ObliqueColumnSource.K1GridBuffer.FLAG_WATER) != 0
                ? k1Buf.floorY[nSlot]
                : k1Buf.surfaceY[nSlot];
        }

        private void emitCoarseTopQuad(
            final int slot,
            final int gs,
            final float x0, final float x1, final float z0, final float z1,
            final float yTop,
            final int aoCheckY,
            final int topArgb,
            final int light,
            final int attrFlags,
            final int waterDepth,
            final int matClass,
            final int bucket
        ) {
            final short[] solid = k1Buf.solidTopY;
            final boolean oNx = aoCheckY <= solid[slot - 1];
            final boolean oPx = aoCheckY <= solid[slot + 1];
            final boolean oNz = aoCheckY <= solid[slot - gs];
            final boolean oPz = aoCheckY <= solid[slot + gs];
            final int ao0 = aoLevel(oNx, oNz, aoCheckY <= solid[slot - gs - 1]);
            final int ao1 = aoLevel(oNx, oPz, aoCheckY <= solid[slot + gs - 1]);
            final int ao2 = aoLevel(oPx, oPz, aoCheckY <= solid[slot + gs + 1]);
            final int ao3 = aoLevel(oPx, oNz, aoCheckY <= solid[slot - gs + 1]);
            final int baseAttrs = MeshVertexFormat.packAttributes(
                MeshVertexFormat.FACE_POS_Y, 0, light, attrFlags, waterDepth, matClass
            );
            bufferAxisQuad(
                bucket,
                yTop - originY,
                x0 - originX, x1 - originX,
                z0 - originZ, z1 - originZ,
                packAo(ao0, ao3, ao1, ao2),
                baseAttrs, topArgb, 0
            );
        }

        private void emitCoarseSideQuad(
            final int faceDir,
            final int nSlot,
            final int perpStep,
            final float x0, final float y0, final float z0,
            final float x1, final float y1, final float z1,
            final int sideArgb,
            final int light,
            final int attrFlags,
            final int waterDepth,
            final int matClass,
            final int bucket
        ) {
            final short[] solid = k1Buf.solidTopY;
            final int hMid = solid[nSlot];
            final int hNeg = solid[nSlot - perpStep];
            final int hPos = solid[nSlot + perpStep];
            final int yLo = (int) Math.floor(y0);
            final int yHi = (int) Math.ceil(y1) - 1;
            final boolean sMidLo = (yLo - 1) <= hMid;
            final boolean sMidHi = (yHi + 1) <= hMid;
            final int aoLoNeg = aoLevel(sMidLo, yLo <= hNeg, (yLo - 1) <= hNeg);
            final int aoLoPos = aoLevel(sMidLo, yLo <= hPos, (yLo - 1) <= hPos);
            final int aoHiNeg = aoLevel(sMidHi, yHi <= hNeg, (yHi + 1) <= hNeg);
            final int aoHiPos = aoLevel(sMidHi, yHi <= hPos, (yHi + 1) <= hPos);
            final int shaded = MeshVertexFormat.shadeArgbForFace(sideArgb, faceDir);
            final int baseAttrs = MeshVertexFormat.packAttributes(
                faceDir, 0, light, attrFlags, waterDepth, matClass
            );
            final int aoPacked = packAo(aoLoNeg, aoLoPos, aoHiNeg, aoHiPos);
            final float rx0 = x0 - originX;
            final float rx1 = x1 - originX;
            final float ry0 = y0 - originY;
            final float ry1 = y1 - originY;
            final float rz0 = z0 - originZ;
            final float rz1 = z1 - originZ;
            switch (faceDir) {
                case MeshVertexFormat.FACE_POS_X:
                    bufferAxisQuad(bucket, rx1, rz0, rz1, ry0, ry1, aoPacked, baseAttrs, shaded, 0);
                    break;
                case MeshVertexFormat.FACE_NEG_X:
                    bufferAxisQuad(bucket, rx0, rz0, rz1, ry0, ry1, aoPacked, baseAttrs, shaded, 0);
                    break;
                case MeshVertexFormat.FACE_POS_Z:
                    bufferAxisQuad(bucket, rz1, rx0, rx1, ry0, ry1, aoPacked, baseAttrs, shaded, 0);
                    break;
                default:
                    bufferAxisQuad(bucket, rz0, rx0, rx1, ry0, ry1, aoPacked, baseAttrs, shaded, 0);
                    break;
            }
        }

        void emitCoarseCellFast(final int i, final int j, final int slot) {
            final int stride = coarseStride;
            final int gs = coarseGridSize;
            final float x0 = coarseOriginX + i * stride;
            final float x1 = x0 + stride;
            final float z0 = coarseOriginZ + j * stride;
            final float z1 = z0 + stride;
            final float skirt = Math.max(12.0f, stride * 2.5f);
            final byte f = k1Buf.flags[slot];

            if ((f & ObliqueColumnSource.K1GridBuffer.FLAG_WATER) != 0) {
                final int floorY = k1Buf.floorY[slot];
                final float floorTop = floorY + 1.0f;
                final int floorArgb = k1Buf.floorArgb[slot];
                final int floorSide = CompositeColumnView.darkenSide(floorArgb);
                emitCoarseTopQuad(
                    slot, gs, x0, x1, z0, z1, floorTop, floorY + 1,
                    floorArgb, 0, 0, 0, MeshVertexFormat.MAT_DEFAULT, BUCKET_SOLID
                );
                for (int d = 0; d < 4; d++) {
                    final int nSlot;
                    final int perpStep;
                    final int faceDir;
                    switch (d) {
                        case 0: nSlot = slot + 1; perpStep = gs; faceDir = MeshVertexFormat.FACE_POS_X; break;
                        case 1: nSlot = slot - 1; perpStep = gs; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                        case 2: nSlot = slot + gs; perpStep = 1; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                        default: nSlot = slot - gs; perpStep = 1; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                    }
                    final int nSolidBlock = coarseSolidTopBlockY(nSlot);
                    final float base;
                    if (nSolidBlock != Integer.MIN_VALUE) {
                        final float nSolidTop = nSolidBlock + 1.0f;
                        if (floorTop <= nSolidTop + EPS) {
                            continue;
                        }
                        base = nSolidTop;
                    } else {
                        base = floorTop - skirt;
                    }
                    emitCoarseSideQuad(
                        faceDir, nSlot, perpStep, x0, base, z0, x1, floorTop, z1,
                        floorSide, 0, 0, 0, MeshVertexFormat.MAT_DEFAULT, BUCKET_SOLID
                    );
                }

                final int surfaceY = k1Buf.surfaceY[slot];
                float waterTop = surfaceY + 14.0f * INV16;
                if (waterTop <= floorTop) {
                    waterTop = floorTop + 0.0625f;
                }
                final int waterDepth = Math.max(
                    1, Math.min(MeshVertexFormat.WATER_DEPTH_MASK, Math.round(waterTop - floorTop))
                );
                final int waterFlags = MeshVertexFormat.ATTR_TRANSLUCENT | MeshVertexFormat.ATTR_FLUID;
                final int light = k1Buf.blockLight[slot] & 0xF;
                final int topArgb = k1Buf.topArgb[slot];
                final int sideArgb = k1Buf.sideArgb[slot];
                emitCoarseTopQuad(
                    slot, gs, x0, x1, z0, z1, waterTop, (int) Math.floor(waterTop),
                    topArgb, light, waterFlags, waterDepth, MeshVertexFormat.MAT_WATER, BUCKET_TRANSLUCENT
                );
                final byte[] flags = k1Buf.flags;
                final short[] surfY = k1Buf.surfaceY;
                for (int d = 0; d < 4; d++) {
                    final int nSlot;
                    final int perpStep;
                    final int faceDir;
                    switch (d) {
                        case 0: nSlot = slot + 1; perpStep = gs; faceDir = MeshVertexFormat.FACE_POS_X; break;
                        case 1: nSlot = slot - 1; perpStep = gs; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                        case 2: nSlot = slot + gs; perpStep = 1; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                        default: nSlot = slot - gs; perpStep = 1; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                    }
                    final byte nf = flags[nSlot];
                    final float base;
                    if ((nf & ObliqueColumnSource.K1GridBuffer.FLAG_VALID) != 0
                        && (nf & ObliqueColumnSource.K1GridBuffer.FLAG_VOID) == 0) {
                        final float nTop = (nf & ObliqueColumnSource.K1GridBuffer.FLAG_WATER) != 0
                            ? surfY[nSlot] + 14.0f * INV16
                            : surfY[nSlot] + 1.0f;
                        if (waterTop <= nTop + EPS) {
                            continue;
                        }
                        base = Math.max(floorTop, nTop);
                    } else {
                        base = Math.max(floorTop, waterTop - skirt);
                    }
                    if (base < waterTop - EPS) {
                        emitCoarseSideQuad(
                            faceDir, nSlot, perpStep, x0, base, z0, x1, waterTop, z1,
                            sideArgb, light, waterFlags, waterDepth, MeshVertexFormat.MAT_WATER, BUCKET_TRANSLUCENT
                        );
                    }
                }
                return;
            }

            final int surfaceY = k1Buf.surfaceY[slot];
            final float topY = surfaceY + 1.0f;
            final int light = k1Buf.blockLight[slot] & 0xF;
            final int topArgb = k1Buf.topArgb[slot];
            final int sideArgb = k1Buf.sideArgb[slot];
            emitCoarseTopQuad(
                slot, gs, x0, x1, z0, z1, topY, surfaceY + 1,
                topArgb, light, 0, 0, MeshVertexFormat.MAT_DEFAULT, BUCKET_SOLID
            );
            for (int d = 0; d < 4; d++) {
                final int nSlot;
                final int perpStep;
                final int faceDir;
                switch (d) {
                    case 0: nSlot = slot + 1; perpStep = gs; faceDir = MeshVertexFormat.FACE_POS_X; break;
                    case 1: nSlot = slot - 1; perpStep = gs; faceDir = MeshVertexFormat.FACE_NEG_X; break;
                    case 2: nSlot = slot + gs; perpStep = 1; faceDir = MeshVertexFormat.FACE_POS_Z; break;
                    default: nSlot = slot - gs; perpStep = 1; faceDir = MeshVertexFormat.FACE_NEG_Z; break;
                }
                final int nSolidBlock = coarseSolidTopBlockY(nSlot);
                final float base;
                if (nSolidBlock != Integer.MIN_VALUE) {
                    final float nSolidTop = nSolidBlock + 1.0f;
                    if (topY <= nSolidTop + EPS) {
                        continue;
                    }
                    base = nSolidTop;
                } else {
                    base = topY - skirt;
                }
                emitCoarseSideQuad(
                    faceDir, nSlot, perpStep, x0, base, z0, x1, topY, z1,
                    sideArgb, light, 0, 0, MeshVertexFormat.MAT_DEFAULT, BUCKET_SOLID
                );
            }
        }
    }
}
