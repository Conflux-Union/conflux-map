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
     * Batch-samples a {@code tileSize x tileSize} strided tile of K=1 columns into caller-owned
     * primitive arrays to avoid per-texel lock acquisitions and record allocations.
     *
     * <p>{@code outStatus[i]} receives: {@code 0} = unknown/empty, {@code 1} = void, {@code 2} =
     * solid land, {@code 3} = water.
     */
    default void sampleHeightfieldTile(
        final int startWx,
        final int startWz,
        final int strideBlocks,
        final int tileSize,
        final int sampleLod,
        final byte[] outStatus,
        final short[] outSurfaceY,
        final short[] outFloorY,
        final int[] outTopRgb,
        final int[] outFloorRgb,
        final byte[] outBlockLight
    ) {
        for (int lz = 0; lz < tileSize; lz++) {
            final int wz = startWz + lz * strideBlocks;
            final int rowOff = lz * tileSize;
            for (int lx = 0; lx < tileSize; lx++) {
                final int wx = startWx + lx * strideBlocks;
                final CompositeColumnView.K1Column col = sampleK1(wx, wz, sampleLod);
                final int idx = rowOff + lx;
                if (col == null || !col.valid()) {
                    outStatus[idx] = 0;
                } else if (col.voidColumn()) {
                    outStatus[idx] = 1;
                } else {
                    outStatus[idx] = col.water() ? (byte) 3 : (byte) 2;
                    outSurfaceY[idx] = (short) col.surfaceY();
                    outFloorY[idx] = (short) col.floorY();
                    outTopRgb[idx] = col.topArgb() & 0x00FFFFFF;
                    outFloorRgb[idx] = col.floorArgb() & 0x00FFFFFF;
                    outBlockLight[idx] = (byte) Math.max(0, Math.min(15, col.blockLight()));
                }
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
