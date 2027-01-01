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

    /** Fast 3D shadow occlusion probe at world coordinates {@code (wx, wy, wz)}. */
    boolean isShadowOccluder(int wx, float wy, int wz);

    /**
     * Allocation-free coarse shadow height probe at world column {@code (wx, wz)}.
     * Writes {@code out[0] = solid top Y} (water uses its seafloor) and {@code out[1] = visible
     * surface Y} (water surface or terrain top) and returns {@code true} when data exists.
     */
    default boolean shadowHeights(final int wx, final int wz, final int[] outSolidSurface) {
        final CompositeColumnView.K1Column col = sampleK1(wx, wz);
        if (col == null || !col.valid() || col.voidColumn()) {
            return false;
        }
        outSolidSurface[0] = col.water() ? col.floorY() : col.surfaceY();
        outSolidSurface[1] = col.surfaceY();
        return true;
    }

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
