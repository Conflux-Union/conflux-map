package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.ChunkShell;

/**
 * Unified read-only spatial query contract consumed by {@link ObliqueTileRasterizer},
 * {@link ObliqueShadowCache}, and {@link ObliqueProjection}.
 *
 * <p>Implemented by both the lightweight in-memory {@link CompositeColumnView} (used by unit tests
 * and synthetic scenes) and the live production {@link WorldCompositeColumnView} (bridging
 * {@code ColumnStore}, lazy {@code RegionDiskCache}, and {@code PredictedColumnProvider}).
 */
public interface ObliqueColumnSource {
    /** Level 1 coarse region Y envelope check. Writes {@code [minY, maxY]} into {@code outMinMax}. */
    boolean regionYBounds(int regionX, int regionZ, int[] outMinMax);

    /** Level 2 precise per-chunk Y envelope check. Writes {@code [minY, maxY]} into {@code outMinMax}. */
    boolean chunkYBounds(int chunkX, int chunkZ, int[] outMinMax);

    /** Returns the multi-layer {@link ChunkShell} for {@code (chunkX, chunkZ)}, or {@code null} if K=1/unexplored. */
    ChunkShell getShell(int chunkX, int chunkZ);

    /** True if {@code (chunkX, chunkZ)} holds explored data (shell, K=1, or authoritative void). */
    boolean isChunkExplored(int chunkX, int chunkZ);

    /** Returns K=1 summary column (explored or predicted fallback) without triggering Frame 2 lazy loading. */
    CompositeColumnView.K1Column sampleK1(int wx, int wz);

    /** Coarse-LOD K=1 summary query passing {@code sampleLod} ({@code 0..4}) to any predicted terrain fallback. */
    default CompositeColumnView.K1Column sampleK1(final int wx, final int wz, final int sampleLod) {
        return sampleK1(wx, wz);
    }

    /**
     * Bulk-samples a regular {@code gridW x gridH} grid of K=1 columns starting at
     * {@code (startWx, startWz)} with block spacing {@code step} into caller-owned primitive
     * arrays {@code out}. Production implementations override this to batch region locks and
     * predicted tile lookups with zero per-column heap allocation.
     */
    default void sampleK1Grid(
        final int startWx,
        final int startWz,
        final int step,
        final int gridW,
        final int gridH,
        final int sampleLod,
        final K1GridBuffer out
    ) {
        out.clear(gridW * gridH);
        int slot = 0;
        for (int gz = 0; gz < gridH; gz++) {
            final int wz = startWz + gz * step;
            for (int gx = 0; gx < gridW; gx++) {
                final CompositeColumnView.K1Column col =
                    sampleK1(startWx + gx * step, wz, sampleLod);
                out.writeColumn(slot++, col);
            }
        }
    }

    /**
     * Reusable structure-of-arrays buffer holding a sampled K=1 column grid (e.g. 18x18 for a
     * chunk or coarse macro-tile plus its 1-cell border) with zero per-column heap allocation.
     */
    final class K1GridBuffer {
        public static final byte FLAG_VALID = 1;
        public static final byte FLAG_VOID = 2;
        public static final byte FLAG_WATER = 4;
        public static final byte FLAG_TREE = 8;

        public final byte[] flags;
        public final short[] surfaceY;
        public final short[] floorY;
        /** Solid ground top block Y ({@code floorY} for water/tree, {@code surfaceY} for land), or {@link Short#MIN_VALUE}. */
        public final short[] solidTopY;
        public final int[] topArgb;
        public final int[] sideArgb;
        public final int[] floorArgb;
        public final byte[] blockLight;

        public K1GridBuffer(final int capacity) {
            this.flags = new byte[capacity];
            this.surfaceY = new short[capacity];
            this.floorY = new short[capacity];
            this.solidTopY = new short[capacity];
            this.topArgb = new int[capacity];
            this.sideArgb = new int[capacity];
            this.floorArgb = new int[capacity];
            this.blockLight = new byte[capacity];
        }

        public void clear(final int count) {
            java.util.Arrays.fill(flags, 0, count, (byte) 0);
            java.util.Arrays.fill(solidTopY, 0, count, Short.MIN_VALUE);
        }

        public void writeUnknown(final int slot) {
            flags[slot] = 0;
            solidTopY[slot] = Short.MIN_VALUE;
        }

        public void writeVoid(final int slot) {
            flags[slot] = (byte) (FLAG_VALID | FLAG_VOID);
            solidTopY[slot] = Short.MIN_VALUE;
        }

        public void writeSolid(
            final int slot,
            final int sy,
            final int topColor,
            final int sideColor,
            final int light
        ) {
            flags[slot] = FLAG_VALID;
            surfaceY[slot] = (short) sy;
            floorY[slot] = (short) sy;
            solidTopY[slot] = (short) sy;
            topArgb[slot] = topColor;
            sideArgb[slot] = sideColor;
            floorArgb[slot] = topColor;
            blockLight[slot] = (byte) light;
        }

        public void writeWater(
            final int slot,
            final int sy,
            final int fy,
            final int waterTopColor,
            final int waterSideColor,
            final int seafloorColor,
            final int light
        ) {
            flags[slot] = (byte) (FLAG_VALID | FLAG_WATER);
            surfaceY[slot] = (short) sy;
            floorY[slot] = (short) fy;
            solidTopY[slot] = (short) fy;
            topArgb[slot] = waterTopColor;
            sideArgb[slot] = waterSideColor;
            floorArgb[slot] = seafloorColor;
            blockLight[slot] = (byte) light;
        }

        public void writeTree(
            final int slot,
            final int canopyTopY,
            final int groundY,
            final int canopyTopColor,
            final int canopySideColor,
            final int groundColor,
            final int light
        ) {
            flags[slot] = (byte) (FLAG_VALID | FLAG_TREE);
            surfaceY[slot] = (short) canopyTopY;
            floorY[slot] = (short) groundY;
            solidTopY[slot] = (short) groundY;
            topArgb[slot] = canopyTopColor;
            sideArgb[slot] = canopySideColor;
            floorArgb[slot] = groundColor;
            blockLight[slot] = (byte) light;
        }

        public void writeColumn(final int slot, final CompositeColumnView.K1Column col) {
            if (col == null || !col.valid()) {
                writeUnknown(slot);
                return;
            }
            if (col.voidColumn()) {
                writeVoid(slot);
                return;
            }
            if (col.water()) {
                writeWater(
                    slot, col.surfaceY(), col.floorY(),
                    col.topArgb(), col.sideArgb(), col.floorArgb(), col.blockLight()
                );
            } else if (col.floorY() < col.surfaceY() && col.surfaceY() - col.floorY() >= 2) {
                writeTree(
                    slot, col.surfaceY(), col.floorY(),
                    col.topArgb(), col.sideArgb(), col.floorArgb(), col.blockLight()
                );
            } else {
                writeSolid(slot, col.surfaceY(), col.topArgb(), col.sideArgb(), col.blockLight());
            }
        }
    }

    /**
     * Returns an isolated single-threaded reader view with fresh per-frame/per-worker region
     * locality state so concurrent background mesh workers never share mutable caches or observe
     * stale {@code null} region lookups after disk hydration.
     */
    default ObliqueColumnSource freshReader() {
        return this;
    }

    /** Fast 3D shadow occlusion probe at world coordinates {@code (wx, wy, wz)}. */
    boolean isShadowOccluder(int wx, float wy, int wz);

    /** Conservative global lowest Y across currently loaded/predicted regions. */
    int globalMinY();

    /** Conservative global highest Y across currently loaded/predicted regions. */
    int globalMaxY();

    /** Highest solid surface Y at {@code (wx, wz)} at or below {@code refY + 6} for local AO. */
    int neighborSurfaceY(int wx, int wz, int refY);

    /** Minimum vertical clearance above {@code (wx, wy, wz)} to an overhead solid node (or MAX_VALUE). */
    int overheadClearance(int wx, int wy, int wz);

    /** Optional seed-predicted terrain source for unexplored columns. */
    CompositeColumnView.PredictedSource predictedSource();

    /** LOD index used when sampling {@link #predictedSource()} (0 for LOD 0-1, 1..4 for coarse LODs). */
    default int predictedSampleLod() {
        return 0;
    }

    /** Instrumentation hook invoked whenever a chunk passes Level 2 culling. */
    default void recordChunkFetched() {
    }

    /**
     * Hook invoked by {@link ObliqueTileRasterizer} ONLY during {@code LOD 0–1} detail composition
     * when a region intersects the tile. Production implementations use this to trigger lazy Frame 2
     * shell hydration ({@code RegionDiskCache.ensureShellLoadedAsync}) and Frame 1 loading.
     */
    default void onRegionVisitedForDetail(final int regionX, final int regionZ) {
    }

    /**
     * Hook invoked by {@link ObliqueTileRasterizer} during {@code LOD 2–6} coarse composition.
     * Production implementations may trigger Frame 1 (v7) loads ONLY and must NEVER trigger Frame 2
     * shell hydration (Section 5.2).
     */
    default void onRegionVisitedForCoarse(final int regionX, final int regionZ) {
    }
}
