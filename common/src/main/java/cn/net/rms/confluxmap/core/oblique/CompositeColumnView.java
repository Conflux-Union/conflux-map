package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.ShellShapeGeometry;
import cn.net.rms.confluxmap.core.model.SurfaceShellCodec;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.util.ChunkKeys;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unified read-only spatial view combining explored multi-layer {@link ChunkShell}s,
 * single-layer {@code K=1} fallback data, authoritative empty (void) chunks, and
 * unexplored seed-predicted terrain (Section 1.2 & Section 5.2).
 *
 * <p>Implements the two-level (region -> chunk) Y-envelope hierarchy so a sparse tall tower
 * only extends the Z-strip fetch range for its own chunk column instead of the whole 256x256
 * region.
 */
public final class CompositeColumnView implements ObliqueColumnSource {
    public static final int DEFAULT_MIN_Y = -64;
    public static final int DEFAULT_MAX_Y = 384;

    /** Lightweight single-layer fallback column (legacy v7, offline .mca, LOD 2-6). */
    public record K1Column(
        boolean valid,
        boolean voidColumn,
        short surfaceY,
        int topArgb,
        int sideArgb,
        boolean water,
        int fluidDepth,
        int floorY,
        int floorArgb,
        int blockLight
    ) {
        public static final K1Column UNKNOWN = new K1Column(false, false, ChunkSnapshot.NO_SURFACE, 0, 0, false, 0, 0, 0, 0);
        public static final K1Column VOID = new K1Column(true, true, ChunkSnapshot.NO_SURFACE, 0, 0, false, 0, 0, 0, 0);
    }

    /** Optional predicted terrain source for unexplored columns. */
    public interface PredictedSource {
        /** Returns a 2-layer-capable column (land/foliage/water+seafloor) for world {@code (wx, wz)}. */
        K1Column sampleColumn(int wx, int wz);

        /** Coarse-LOD sampling entry point; defaults to full-resolution {@link #sampleColumn(int, int)}. */
        default K1Column sampleColumn(final int wx, final int wz, final int sampleLod) {
            return sampleColumn(wx, wz);
        }

        /**
         * Bulk-fills only unexplored slots ({@code out.flags[slot] == 0}) in a {@code gridW x gridH}
         * grid at spacing {@code step}. Production implementations override this to resolve each
         * predicted tile once with zero per-column allocations.
         */
        default void sampleGridMissing(
            final int startWx,
            final int startWz,
            final int step,
            final int gridW,
            final int gridH,
            final int sampleLod,
            final ObliqueColumnSource.K1GridBuffer out
        ) {
            int slot = 0;
            for (int gz = 0; gz < gridH; gz++) {
                final int wz = startWz + gz * step;
                for (int gx = 0; gx < gridW; gx++, slot++) {
                    if (out.flags[slot] == 0) {
                        out.writeColumn(slot, sampleColumn(startWx + gx * step, wz, sampleLod));
                    }
                }
            }
        }

        /** Zero-allocation fast height probe for 3D shadow ray-marching and local AO. */
        default int sampleSolidTopY(final int wx, final int wz) {
            final K1Column col = sampleColumn(wx, wz);
            if (!col.valid() || col.voidColumn()) return Integer.MIN_VALUE;
            return col.water() ? col.floorY() : col.surfaceY();
        }

        /** Coarse-LOD height probe for zoomed-out shadow ray-marching. */
        default int sampleSolidTopY(final int wx, final int wz, final int sampleLod) {
            return sampleSolidTopY(wx, wz);
        }

        /**
         * Optional direct 256x256 region solid-top height array indexed by {@code (lz << 8) | lx},
         * with {@link Short#MIN_VALUE} for unknown/void columns. Eliminates per-step map lookups
         * inside shadow ray-marching loops.
         */
        default short[] regionSolidTopY(final int regionX, final int regionZ) {
            return null;
        }

        /**
         * Optional direct 256x256 region visible top surface Y (water surface or terrain top)
         * indexed by {@code (lz << 8) | lx}, used to accelerate shadow apron ray-picking.
         */
        default short[] regionSurfaceY(final int regionX, final int regionZ) {
            return null;
        }

        /** Optional region-level tight max solid Y for early shadow ray termination. */
        default int regionMaxSolidY(final int regionX, final int regionZ) {
            return defaultMaxY();
        }

        /** Bounded Y envelope for predicted regions (default {@code [seaLevel-64, seaLevel+192]}). */
        default int defaultMinY() {
            return 0;
        }

        default int defaultMaxY() {
            return 255;
        }
    }

    /** Per-region (16x16 chunks = 256x256 blocks) two-level Y envelope holder. */
    public static final class RegionEnvelope {
        public final int regionX;
        public final int regionZ;
        public int regionMinY = Integer.MAX_VALUE;
        public int regionMaxY = Integer.MIN_VALUE;
        public final short[] chunkMinY = new short[256];
        public final short[] chunkMaxY = new short[256];
        public final boolean[] chunkPresent = new boolean[256];
        public final ChunkShell[] shells = new ChunkShell[256];
        public final K1Column[][] k1Fallbacks = new K1Column[256][];

        public RegionEnvelope(final int regionX, final int regionZ) {
            this.regionX = regionX;
            this.regionZ = regionZ;
            Arrays.fill(chunkMinY, ChunkSnapshot.NO_SURFACE);
            Arrays.fill(chunkMaxY, ChunkSnapshot.NO_SURFACE);
        }

        public void recomputeRegionBounds() {
            int min = Integer.MAX_VALUE;
            int max = Integer.MIN_VALUE;
            for (int i = 0; i < 256; i++) {
                if (chunkPresent[i] && chunkMinY[i] != ChunkSnapshot.NO_SURFACE) {
                    if (chunkMinY[i] < min) min = chunkMinY[i];
                    if (chunkMaxY[i] > max) max = chunkMaxY[i];
                }
            }
            this.regionMinY = min;
            this.regionMaxY = max;
        }
    }

    private final Map<Long, RegionEnvelope> regions = new ConcurrentHashMap<>();
    private volatile PredictedSource predictedSource;
    private volatile int defaultMinY = DEFAULT_MIN_Y;
    private volatile int defaultMaxY = DEFAULT_MAX_Y;

    // Instrumentation for verifying two-level envelope effectiveness
    private long regionEnvelopeChecks;
    private long chunkEnvelopeChecks;
    private long chunksFetched;

    public void setPredictedSource(final PredictedSource source) {
        this.predictedSource = source;
        if (source != null) {
            this.defaultMinY = source.defaultMinY();
            this.defaultMaxY = source.defaultMaxY();
        }
    }

    public PredictedSource predictedSource() {
        return predictedSource;
    }

    public void setDefaultYEnvelope(final int minY, final int maxY) {
        this.defaultMinY = minY;
        this.defaultMaxY = maxY;
    }

    public void putChunkShell(final int chunkX, final int chunkZ, final ChunkShell shell) {
        final int rx = Math.floorDiv(chunkX, 16);
        final int rz = Math.floorDiv(chunkZ, 16);
        final RegionEnvelope reg = regions.computeIfAbsent(
            ChunkKeys.pack(rx, rz), k -> new RegionEnvelope(rx, rz)
        );
        final int lx = Math.floorMod(chunkX, 16);
        final int lz = Math.floorMod(chunkZ, 16);
        final int idx = (lz << 4) | lx;
        reg.shells[idx] = shell;
        reg.k1Fallbacks[idx] = null;
        reg.chunkPresent[idx] = true;
        if (shell == null || shell.isEmpty()) {
            reg.chunkMinY[idx] = ChunkSnapshot.NO_SURFACE;
            reg.chunkMaxY[idx] = ChunkSnapshot.NO_SURFACE;
        } else {
            reg.chunkMinY[idx] = shell.minY();
            reg.chunkMaxY[idx] = shell.maxY();
        }
        reg.recomputeRegionBounds();
    }

    public void putK1Chunk(final int chunkX, final int chunkZ, final K1Column[] columns256) {
        if (columns256.length != 256) {
            throw new IllegalArgumentException("Expected 256 K=1 columns");
        }
        final int rx = Math.floorDiv(chunkX, 16);
        final int rz = Math.floorDiv(chunkZ, 16);
        final RegionEnvelope reg = regions.computeIfAbsent(
            ChunkKeys.pack(rx, rz), k -> new RegionEnvelope(rx, rz)
        );
        final int lx = Math.floorMod(chunkX, 16);
        final int lz = Math.floorMod(chunkZ, 16);
        final int idx = (lz << 4) | lx;
        reg.shells[idx] = null;
        reg.k1Fallbacks[idx] = columns256.clone();
        reg.chunkPresent[idx] = true;
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (final K1Column c : columns256) {
            if (c != null && c.valid() && !c.voidColumn()) {
                final int lo = c.water() ? Math.min(c.floorY(), c.surfaceY()) : c.surfaceY();
                min = Math.min(min, lo);
                max = Math.max(max, c.surfaceY());
            }
        }
        if (min <= max) {
            reg.chunkMinY[idx] = (short) min;
            reg.chunkMaxY[idx] = (short) max;
        } else {
            reg.chunkMinY[idx] = ChunkSnapshot.NO_SURFACE;
            reg.chunkMaxY[idx] = ChunkSnapshot.NO_SURFACE;
        }
        reg.recomputeRegionBounds();
    }

    public RegionEnvelope getRegion(final int regionX, final int regionZ) {
        return regions.get(ChunkKeys.pack(regionX, regionZ));
    }

    public ChunkShell getShell(final int chunkX, final int chunkZ) {
        final RegionEnvelope reg = getRegion(Math.floorDiv(chunkX, 16), Math.floorDiv(chunkZ, 16));
        if (reg == null) return null;
        final int idx = (Math.floorMod(chunkZ, 16) << 4) | Math.floorMod(chunkX, 16);
        return reg.shells[idx];
    }

    public boolean isChunkExplored(final int chunkX, final int chunkZ) {
        final RegionEnvelope reg = getRegion(Math.floorDiv(chunkX, 16), Math.floorDiv(chunkZ, 16));
        if (reg == null) return false;
        final int idx = (Math.floorMod(chunkZ, 16) << 4) | Math.floorMod(chunkX, 16);
        return reg.chunkPresent[idx];
    }

    /**
     * Queries the Y envelope for one region (Level 1 coarse filter).
     * Writes {@code [minY, maxY]} into {@code outMinMax}. Returns false if the region has no data
     * and no predicted fallback.
     */
    public boolean regionYBounds(final int regionX, final int regionZ, final int[] outMinMax) {
        regionEnvelopeChecks++;
        final RegionEnvelope reg = getRegion(regionX, regionZ);
        if (reg == null) {
            if (predictedSource == null) {
                return false;
            }
            outMinMax[0] = defaultMinY;
            outMinMax[1] = defaultMaxY;
            return true;
        }
        if (reg.regionMinY > reg.regionMaxY) {
            if (predictedSource == null) return false;
            outMinMax[0] = defaultMinY;
            outMinMax[1] = defaultMaxY;
            return true;
        }
        if (predictedSource != null) {
            outMinMax[0] = Math.min(reg.regionMinY, defaultMinY);
            outMinMax[1] = Math.max(reg.regionMaxY, defaultMaxY);
        } else {
            outMinMax[0] = reg.regionMinY;
            outMinMax[1] = reg.regionMaxY;
        }
        return true;
    }

    /**
     * Queries the Y envelope for one chunk (Level 2 precise filter).
     * Writes {@code [minY, maxY]} into {@code outMinMax}. Returns false if empty/absent.
     */
    public boolean chunkYBounds(final int chunkX, final int chunkZ, final int[] outMinMax) {
        chunkEnvelopeChecks++;
        final RegionEnvelope reg = getRegion(Math.floorDiv(chunkX, 16), Math.floorDiv(chunkZ, 16));
        if (reg != null) {
            final int idx = (Math.floorMod(chunkZ, 16) << 4) | Math.floorMod(chunkX, 16);
            if (reg.chunkPresent[idx]) {
                if (reg.chunkMinY[idx] == ChunkSnapshot.NO_SURFACE) {
                    return false; // authoritative empty chunk
                }
                outMinMax[0] = reg.chunkMinY[idx];
                outMinMax[1] = reg.chunkMaxY[idx];
                return true;
            }
        }
        if (predictedSource != null) {
            outMinMax[0] = defaultMinY;
            outMinMax[1] = defaultMaxY;
            return true;
        }
        return false;
    }

    public void recordChunkFetched() {
        chunksFetched++;
    }

    public void resetCounters() {
        regionEnvelopeChecks = 0;
        chunkEnvelopeChecks = 0;
        chunksFetched = 0;
    }

    public long regionEnvelopeChecks() { return regionEnvelopeChecks; }
    public long chunkEnvelopeChecks() { return chunkEnvelopeChecks; }
    public long chunksFetched() { return chunksFetched; }

    /**
     * Returns K=1 summary column for LOD 2-6 fallback or shadow/AO neighbor queries.
     * Never triggers Frame 2 lazy loading in production; here it reads shell top or K=1/predicted directly.
     */
    public K1Column sampleK1(final int wx, final int wz) {
        final int cx = Math.floorDiv(wx, 16);
        final int cz = Math.floorDiv(wz, 16);
        final int lx = Math.floorMod(wx, 16);
        final int lz = Math.floorMod(wz, 16);
        final int colIdx = (lz << 4) | lx;
        final RegionEnvelope reg = getRegion(Math.floorDiv(cx, 16), Math.floorDiv(cz, 16));
        if (reg != null) {
            final int cIdx = (Math.floorMod(cz, 16) << 4) | Math.floorMod(cx, 16);
            if (reg.chunkPresent[cIdx]) {
                final ChunkShell shell = reg.shells[cIdx];
                if (shell != null) {
                    final int start = shell.columnStart(colIdx);
                    final int end = shell.columnEnd(colIdx);
                    if (start == end) {
                        return K1Column.VOID;
                    }
                    final int topIdx = start;
                    final boolean isWater = shell.nodeShape(topIdx) == ShellShape.FLUID_SURFACE;
                    int floorY = shell.nodeYTop(topIdx);
                    int floorArgb = shell.nodeTopArgb(topIdx);
                    int depth = 0;
                    if (isWater) {
                        depth = Math.max(1, ShellShape.fluidDepthBucket(shell.nodeMeta(topIdx)) * 2);
                        if (topIdx + 1 < end) {
                            floorY = shell.nodeYTop(topIdx + 1);
                            floorArgb = shell.nodeTopArgb(topIdx + 1);
                            depth = Math.max(1, shell.nodeYTop(topIdx) - floorY);
                        } else {
                            floorY = shell.nodeYTop(topIdx) - depth;
                        }
                    }
                    return new K1Column(
                        true, false,
                        shell.nodeYTop(topIdx),
                        shell.nodeTopArgb(topIdx),
                        shell.nodeSideArgb(topIdx),
                        isWater, depth, floorY, floorArgb,
                        shell.nodeBlockLight(topIdx)
                    );
                }
                final K1Column[] k1 = reg.k1Fallbacks[cIdx];
                if (k1 != null) {
                    return k1[colIdx] != null ? k1[colIdx] : K1Column.VOID;
                }
                return K1Column.VOID;
            }
        }
        if (predictedSource != null) {
            return predictedSource.sampleColumn(wx, wz);
        }
        return K1Column.UNKNOWN;
    }

    @Override
    public void sampleK1Grid(
        final int startWx,
        final int startWz,
        final int step,
        final int gridW,
        final int gridH,
        final int sampleLod,
        final K1GridBuffer out
    ) {
        final int total = gridW * gridH;
        out.clear(total);
        final PredictedSource pred = this.predictedSource;
        if (regions.isEmpty()) {
            if (pred != null) {
                pred.sampleGridMissing(startWx, startWz, step, gridW, gridH, sampleLod, out);
            }
            return;
        }
        int cachedRx = Integer.MIN_VALUE;
        int cachedRz = Integer.MIN_VALUE;
        RegionEnvelope cachedReg = null;
        boolean anyMissing = false;
        int slot = 0;
        for (int gz = 0; gz < gridH; gz++) {
            final int wz = startWz + gz * step;
            final int rz = wz >> 8;
            final int czInReg = (wz >> 4) & 15;
            final int lz = wz & 15;
            final int colRow = lz << 4;
            for (int gx = 0; gx < gridW; gx++, slot++) {
                final int wx = startWx + gx * step;
                final int rx = wx >> 8;
                if (rx != cachedRx || rz != cachedRz) {
                    cachedRx = rx;
                    cachedRz = rz;
                    cachedReg = regions.get(ChunkKeys.pack(rx, rz));
                }
                if (cachedReg != null) {
                    final int cIdx = (czInReg << 4) | ((wx >> 4) & 15);
                    if (cachedReg.chunkPresent[cIdx]) {
                        final ChunkShell shell = cachedReg.shells[cIdx];
                        if (shell != null) {
                            writeShellTopToGrid(shell, colRow | (wx & 15), slot, out);
                            continue;
                        }
                        final K1Column[] k1 = cachedReg.k1Fallbacks[cIdx];
                        if (k1 != null) {
                            final K1Column c = k1[colRow | (wx & 15)];
                            if (c != null) {
                                out.writeColumn(slot, c);
                            } else {
                                out.writeVoid(slot);
                            }
                            continue;
                        }
                        out.writeVoid(slot);
                        continue;
                    }
                }
                anyMissing = true;
            }
        }
        if (anyMissing && pred != null) {
            pred.sampleGridMissing(startWx, startWz, step, gridW, gridH, sampleLod, out);
        }
    }

    private static void writeShellTopToGrid(
        final ChunkShell shell,
        final int colIdx,
        final int slot,
        final K1GridBuffer out
    ) {
        final int start = shell.columnStart(colIdx);
        final int end = shell.columnEnd(colIdx);
        if (start == end) {
            out.writeVoid(slot);
            return;
        }
        final int topIdx = start;
        final short sy = shell.nodeYTop(topIdx);
        final int topArgb = shell.nodeTopArgb(topIdx);
        final int sideArgb = shell.nodeSideArgb(topIdx);
        final int bl = shell.nodeBlockLight(topIdx);
        if (shell.nodeShape(topIdx) == ShellShape.FLUID_SURFACE) {
            final int floorY;
            final int floorArgb;
            if (topIdx + 1 < end) {
                floorY = shell.nodeYTop(topIdx + 1);
                floorArgb = shell.nodeTopArgb(topIdx + 1);
            } else {
                final int depth = Math.max(1, ShellShape.fluidDepthBucket(shell.nodeMeta(topIdx)) * 2);
                floorY = sy - depth;
                floorArgb = topArgb;
            }
            out.writeWater(slot, sy, floorY, topArgb, sideArgb, floorArgb, bl);
        } else {
            out.writeSolid(slot, sy, topArgb, sideArgb, bl);
        }
    }

    /**
     * Fast occlusion probe for 3D shadow ray-stepping (Section 5.2): returns {@code true} if
     * an opaque/shadow-casting layer exists at world block {@code (wx, wy, wz)}.
     * Translucent fluids and non-occluding air return {@code false}; solid blocks, overhangs,
     * tree canopies, stairs, fences, and walls cast shadows.
     */
    public boolean isShadowOccluder(final int wx, final float wy, final int wz) {
        final int cx = Math.floorDiv(wx, 16);
        final int cz = Math.floorDiv(wz, 16);
        final int lx = Math.floorMod(wx, 16);
        final int lz = Math.floorMod(wz, 16);
        final RegionEnvelope reg = getRegion(Math.floorDiv(cx, 16), Math.floorDiv(cz, 16));
        if (reg != null) {
            final int cIdx = (Math.floorMod(cz, 16) << 4) | Math.floorMod(cx, 16);
            if (reg.chunkPresent[cIdx]) {
                final ChunkShell shell = reg.shells[cIdx];
                if (shell != null) {
                    if (shell.isEmpty() || wy > shell.maxY() + 1.0f || wy < shell.minY()) {
                        return false;
                    }
                    final int colIdx = (lz << 4) | lx;
                    final int start = shell.columnStart(colIdx);
                    final int end = shell.columnEnd(colIdx);
                    for (int i = start; i < end; i++) {
                        final int top = shell.nodeYTop(i);
                        final int bot = shell.nodeYBottom(i);
                        if (wy > top + 1.0f) {
                            return false; // nodes are strictly descending
                        }
                        if (wy >= bot && isShellNodeShadowOccluder(shell, i, wy)) {
                            return true;
                        }
                    }
                    return false;
                }
                final K1Column[] k1 = reg.k1Fallbacks[cIdx];
                if (k1 != null) {
                    final K1Column col = k1[(lz << 4) | lx];
                    if (col == null || !col.valid() || col.voidColumn()) return false;
                    final int solidTop = col.water() ? col.floorY() : col.surfaceY();
                    return wy <= solidTop + 1.0f;
                }
                return false;
            }
        }
        if (predictedSource != null) {
            final int solidTop = predictedSource.sampleSolidTopY(wx, wz);
            return solidTop != Integer.MIN_VALUE && wy <= solidTop + 1.0f;
        }
        return false;
    }

    static boolean isNonOccludingAoShape(final ShellShape shape) {
        return shape == ShellShape.FLUID_SURFACE
            || shape == ShellShape.CROSS_PLANT
            || shape == ShellShape.THIN_COVER
            || shape == ShellShape.DECOR_SMALL;
    }

    static boolean isShellNodeShadowOccluder(final ChunkShell shell, final int nodeIdx, final float wy) {
        final ShellShape s = shell.nodeShape(nodeIdx);
        if (isNonOccludingAoShape(s)) {
            return false;
        }
        if ((shell.nodeFlags(nodeIdx) & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT)) != 0) {
            return false;
        }
        final int top = shell.nodeYTop(nodeIdx);
        // Partial heights (slab/snow) refine top/bottom check to match ShellShapeGeometry
        float effectiveTop = top + 1.0f;
        if (s == ShellShape.SLAB_BOTTOM || s == ShellShape.SNOW_LAYER) {
            effectiveTop = top + ((shell.nodeMeta(nodeIdx) & 0xF) + 1) / 16.0f;
        } else if (s == ShellShape.SLAB_TOP) {
            final float t = ((shell.nodeMeta(nodeIdx) & 0xF) + 1) / 16.0f;
            if (wy < top + 1.0f - t) {
                return false;
            }
        }
        return wy <= effectiveTop;
    }

    /** Global highest Y across all loaded regions (for fast shadow ray early-exit). */
    public int globalMaxY() {
        int max = predictedSource != null ? defaultMaxY : Integer.MIN_VALUE;
        for (final RegionEnvelope reg : regions.values()) {
            if (reg.regionMaxY > max) max = reg.regionMaxY;
        }
        return max;
    }

    /** Global lowest Y across all loaded regions (for tight coarse-LOD sweep bounds). */
    public int globalMinY() {
        int min = predictedSource != null ? defaultMinY : Integer.MAX_VALUE;
        for (final RegionEnvelope reg : regions.values()) {
            if (reg.regionMinY < min) min = reg.regionMinY;
        }
        return min == Integer.MAX_VALUE ? DEFAULT_MIN_Y : min;
    }

    /**
     * Queries the highest surface Y at {@code (wx, wz)} at or below {@code refY + 6} for local AO.
     * Returns {@link Integer#MIN_VALUE} if unknown/void.
     */
    public int neighborSurfaceY(final int wx, final int wz, final int refY) {
        final int cx = Math.floorDiv(wx, 16);
        final int cz = Math.floorDiv(wz, 16);
        final int lx = Math.floorMod(wx, 16);
        final int lz = Math.floorMod(wz, 16);
        final RegionEnvelope reg = getRegion(Math.floorDiv(cx, 16), Math.floorDiv(cz, 16));
        if (reg != null) {
            final int cIdx = (Math.floorMod(cz, 16) << 4) | Math.floorMod(cx, 16);
            if (reg.chunkPresent[cIdx]) {
                final ChunkShell shell = reg.shells[cIdx];
                if (shell != null) {
                    final int colIdx = (lz << 4) | lx;
                    final int start = shell.columnStart(colIdx);
                    final int end = shell.columnEnd(colIdx);
                    int best = Integer.MIN_VALUE;
                    for (int i = start; i < end; i++) {
                        if (isNonOccludingAoShape(shell.nodeShape(i))) {
                            continue;
                        }
                        final int y = shell.nodeYTop(i);
                        if (y <= refY + 6) {
                            best = y;
                            break;
                        }
                    }
                    return best;
                }
            }
        }
        final K1Column col = sampleK1(wx, wz);
        if (!col.valid() || col.voidColumn()) return Integer.MIN_VALUE;
        return col.water() ? col.floorY() : col.surfaceY();
    }

    /**
     * Returns minimum clearance (in blocks) to an overhead solid node above {@code (wx, wy, wz)}
     * within 12 blocks, or {@link Integer#MAX_VALUE} if open to sky. Drives overhang/bridge/canopy AO.
     */
    public int overheadClearance(final int wx, final int wy, final int wz) {
        final int cx = Math.floorDiv(wx, 16);
        final int cz = Math.floorDiv(wz, 16);
        final RegionEnvelope reg = getRegion(Math.floorDiv(cx, 16), Math.floorDiv(cz, 16));
        if (reg == null) return Integer.MAX_VALUE;
        final int cIdx = (Math.floorMod(cz, 16) << 4) | Math.floorMod(cx, 16);
        final ChunkShell shell = reg.shells[cIdx];
        if (shell == null || shell.isEmpty() || shell.maxY() <= wy) {
            return Integer.MAX_VALUE;
        }
        final int colIdx = (Math.floorMod(wz, 16) << 4) | Math.floorMod(wx, 16);
        final int start = shell.columnStart(colIdx);
        final int end = shell.columnEnd(colIdx);
        int bestGap = Integer.MAX_VALUE;
        for (int i = start; i < end; i++) {
            final int bot = shell.nodeYBottom(i);
            if (bot > wy) {
                if (isNonOccludingAoShape(shell.nodeShape(i))) {
                    continue;
                }
                final int gap = bot - wy;
                if (gap < bestGap) {
                    bestGap = gap;
                }
            }
        }
        return bestGap;
    }

    public void clear() {
        regions.clear();
        resetCounters();
    }

    public int regionCount() {
        return regions.size();
    }

    public int totalExploredChunks() {
        int count = 0;
        for (final RegionEnvelope reg : regions.values()) {
            for (final boolean p : reg.chunkPresent) {
                if (p) count++;
            }
        }
        return count;
    }

    /** Builds a {@link ChunkShell} directly from a {@link SampleSource} fallback helper. */
    public static ChunkShell wrapK1AsShell(
        final K1Column[] columns256,
        final SampleSource source,
        final long revision
    ) {
        final ChunkShell.Builder b = new ChunkShell.Builder(ChunkShell.QualityTier.COMPACT, source, revision);
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                final K1Column c = columns256[(lz << 4) | lx];
                if (c == null || !c.valid() || c.voidColumn()) continue;
                if (c.water()) {
                    final int bucket = Math.max(0, Math.min(15, c.fluidDepth() / 2));
                    b.addSegment(
                        lx, lz, c.surfaceY(), 1,
                        ShellShape.FLUID_SURFACE,
                        ShellShape.fluidSurfaceMeta(14, false, bucket),
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                        c.topArgb(), c.sideArgb(), 15, c.blockLight(), 16
                    );
                    b.addSegment(
                        lx, lz, c.floorY(), 4,
                        ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        c.floorArgb(), darkenSide(c.floorArgb()), 10, 0, 0
                    );
                } else {
                    b.addSegment(
                        lx, lz, c.surfaceY(), 8,
                        ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        c.topArgb(), c.sideArgb(), 15, c.blockLight(), 16
                    );
                }
            }
        }
        return b.build();
    }

    public static int darkenSide(final int argb) {
        final int a = argb & 0xFF000000;
        final int r = ((argb >>> 16) & 0xFF) * 208 / 255;
        final int g = ((argb >>> 8) & 0xFF) * 202 / 255;
        final int b = (argb & 0xFF) * 195 / 255;
        return a | (r << 16) | (g << 8) | b;
    }
}
