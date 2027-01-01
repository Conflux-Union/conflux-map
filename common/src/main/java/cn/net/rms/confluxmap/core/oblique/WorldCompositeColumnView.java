package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.cache.RegionLoadAccess;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.util.Argb;

/**
 * Production {@link ObliqueColumnSource} bridging live {@link ColumnStore} regions,
 * lazy {@link RegionLoadAccess} Frame 2 shell hydration, optional cubiomes
 * {@link CompositeColumnView.PredictedSource}, and Section 6 Terrain Modification Diff tinting.
 *
 * <p>Enforces the strict LOD 2–6 Frame 2 isolation guarantee (Section 5.2):
 * <ul>
 *   <li>{@link #onRegionVisitedForDetail} (called ONLY on {@code LOD 0–1}) schedules Frame 1 loads
 *       for absent regions and {@link RegionLoadAccess#ensureShellLoadedAsync} for
 *       {@link RegionColumns.ShellLoadState#NOT_LOADED} regions.</li>
 *   <li>{@link #onRegionVisitedForCoarse} (called on {@code LOD 2–6}) schedules Frame 1 loads ONLY
 *       and NEVER triggers Frame 2 shell decompression.</li>
 * </ul>
 */
public final class WorldCompositeColumnView implements ObliqueColumnSource {
    private static final int DIFF_RAISED_ARGB = 0xFF28E090;
    private static final int DIFF_LOWERED_ARGB = 0xFFE85A4F;
    private static final int DIFF_UNCHANGED_DESAT_WEIGHT = 45;
    private static final int RAW_GRID_MAX = 18 * 18;

    private static final class RawGridScratch {
        final byte[] state = new byte[RAW_GRID_MAX];
        final byte[] kind = new byte[RAW_GRID_MAX];
        final short[] surfaceY = new short[RAW_GRID_MAX];
        final int[] baseArgb = new int[RAW_GRID_MAX];
        final int[] tintArgb = new int[RAW_GRID_MAX];
        final int[] overlayArgb = new int[RAW_GRID_MAX];
        final byte[] fluidDepth = new byte[RAW_GRID_MAX];
        final byte[] light = new byte[RAW_GRID_MAX];
        final ChunkShell[] shells = new ChunkShell[RAW_GRID_MAX];

        void reset(final int count) {
            java.util.Arrays.fill(state, 0, count, (byte) 0);
            java.util.Arrays.fill(shells, 0, count, null);
        }
    }

    private static final ThreadLocal<RawGridScratch> THREAD_RAW_SCRATCH =
        ThreadLocal.withInitial(RawGridScratch::new);

    private final ColumnStore store;
    private final MapLayer.Type layerType;
    private final RegionLoadAccess regionLoads;
    private final MapColorStyle colorStyle;
    private final CompositeColumnView.PredictedSource predictedSource;
    private final PredictedColumnProvider diffBaselineProvider;
    private final boolean terrainDiffMode;
    private final int predictedSampleLod;
    private final int defaultMinY;
    private final int defaultMaxY;
    /** Single-threaded 1-slot region locality cache avoiding repeated ConcurrentHashMap.get + Long boxing. */
    private int cachedRx = Integer.MIN_VALUE;
    private int cachedRz = Integer.MIN_VALUE;
    private RegionColumns cachedRegion;
    private boolean globalYBoundsCached;
    private int cachedGlobalMinY;
    private int cachedGlobalMaxY;

    private RegionColumns regionAt(final int rx, final int rz) {
        if (store == null) {
            return null;
        }
        if (cachedRegion != null && rx == cachedRx && rz == cachedRz) {
            return cachedRegion;
        }
        final RegionColumns reg = store.region(rx, rz);
        if (reg == null) {
            // Never cache absent-region lookups: a long-lived reader would otherwise keep
            // observing stale null after disk hydration populates the region.
            cachedRx = Integer.MIN_VALUE;
            cachedRz = Integer.MIN_VALUE;
            cachedRegion = null;
            return null;
        }
        cachedRx = rx;
        cachedRz = rz;
        cachedRegion = reg;
        return reg;
    }

    public WorldCompositeColumnView(
        final ColumnStore store,
        final MapLayer.Type layerType,
        final RegionLoadAccess regionLoads,
        final MapColorStyle colorStyle,
        final CompositeColumnView.PredictedSource predictedSource,
        final boolean terrainDiffMode,
        final int defaultMinY,
        final int defaultMaxY
    ) {
        this(
            store, layerType, regionLoads, colorStyle, predictedSource,
            terrainDiffMode, 0, defaultMinY, defaultMaxY
        );
    }

    public WorldCompositeColumnView(
        final ColumnStore store,
        final MapLayer.Type layerType,
        final RegionLoadAccess regionLoads,
        final MapColorStyle colorStyle,
        final CompositeColumnView.PredictedSource predictedSource,
        final boolean terrainDiffMode,
        final int predictedSampleLod,
        final int defaultMinY,
        final int defaultMaxY
    ) {
        this.store = store;
        this.layerType = layerType;
        this.regionLoads = regionLoads;
        this.colorStyle = colorStyle == null ? MapColorStyle.CONFLUX : colorStyle;
        this.predictedSource = predictedSource;
        this.diffBaselineProvider = predictedSource instanceof PredictedColumnProvider
            ? (PredictedColumnProvider) predictedSource
            : null;
        this.terrainDiffMode = terrainDiffMode && this.diffBaselineProvider != null;
        this.predictedSampleLod = Math.max(0, Math.min(4, predictedSampleLod));
        this.defaultMinY = defaultMinY;
        this.defaultMaxY = defaultMaxY;
    }

    @Override
    public ObliqueColumnSource freshReader() {
        return new WorldCompositeColumnView(
            store, layerType, regionLoads, colorStyle, predictedSource,
            terrainDiffMode, predictedSampleLod, defaultMinY, defaultMaxY
        );
    }

    @Override
    public CompositeColumnView.PredictedSource predictedSource() {
        return predictedSource;
    }

    @Override
    public int predictedSampleLod() {
        return predictedSampleLod;
    }

    @Override
    public void onRegionVisitedForDetail(final int regionX, final int regionZ) {
        if (regionLoads == null || !layerType.persistent()) {
            return;
        }
        final RegionColumns reg = regionAt(regionX, regionZ);
        if (reg == null) {
            regionLoads.ensureRegionLoaded(layerType, regionX, regionZ);
            return;
        }
        if (reg.shellLoadState() == RegionColumns.ShellLoadState.NOT_LOADED) {
            regionLoads.ensureShellLoadedAsync(layerType, regionX, regionZ);
        }
    }

    @Override
    public void onRegionVisitedForCoarse(final int regionX, final int regionZ) {
        if (regionLoads == null || !layerType.persistent()) {
            return;
        }
        if (store == null || store.region(regionX, regionZ) == null) {
            // Frame 1 (v7) ONLY — NEVER triggers Frame 2 lazy shell loading!
            regionLoads.ensureRegionLoaded(layerType, regionX, regionZ);
        }
    }

    @Override
    public boolean regionYBounds(final int regionX, final int regionZ, final int[] outMinMax) {
        final RegionColumns reg = regionAt(regionX, regionZ);
        if (reg != null && reg.regionYBounds(outMinMax)) {
            if (predictedSource != null) {
                outMinMax[0] = Math.min(outMinMax[0], predictedSource.defaultMinY());
                outMinMax[1] = Math.max(outMinMax[1], predictedSource.defaultMaxY());
            }
            return true;
        }
        if (predictedSource != null) {
            outMinMax[0] = predictedSource.defaultMinY();
            outMinMax[1] = predictedSource.defaultMaxY();
            return true;
        }
        return false;
    }

    @Override
    public boolean chunkYBounds(final int chunkX, final int chunkZ, final int[] outMinMax) {
        final RegionColumns reg = regionAt(chunkX >> 4, chunkZ >> 4);
        if (reg != null) {
            final int lx = chunkX & 15;
            final int lz = chunkZ & 15;
            if (reg.isChunkExplored(lx, lz)) {
                return reg.chunkYBounds(lx, lz, outMinMax);
            }
        }
        if (predictedSource != null) {
            outMinMax[0] = predictedSource.defaultMinY();
            outMinMax[1] = predictedSource.defaultMaxY();
            return true;
        }
        return false;
    }

    @Override
    public ChunkShell getShell(final int chunkX, final int chunkZ) {
        if (terrainDiffMode || store == null) {
            // In Terrain Diff mode, route through K=1 diff coloring for crisp elevation-delta clarity
            return null;
        }
        final RegionColumns reg = regionAt(chunkX >> 4, chunkZ >> 4);
        return reg == null ? null : reg.chunkShell(chunkX & 15, chunkZ & 15);
    }

    @Override
    public boolean isChunkExplored(final int chunkX, final int chunkZ) {
        if (store == null) {
            return false;
        }
        final RegionColumns reg = regionAt(chunkX >> 4, chunkZ >> 4);
        return reg != null && reg.isChunkExplored(chunkX & 15, chunkZ & 15);
    }

    @Override
    public CompositeColumnView.K1Column sampleK1(final int wx, final int wz) {
        return sampleK1(wx, wz, predictedSampleLod);
    }

    @Override
    public CompositeColumnView.K1Column sampleK1(
        final int wx, final int wz, final int sampleLod
    ) {
        if (store != null) {
            final RegionColumns reg = regionAt(wx >> 8, wz >> 8);
            if (reg != null) {
                final int lx = wx & 255;
                final int lz = wz & 255;
                final CompositeColumnView.K1Column col = sampleK1FromRegion(reg, lx, lz, colorStyle);
                if (col.valid()) {
                    if (terrainDiffMode && !col.voidColumn()) {
                        return applyTerrainDiffTint(wx, wz, col);
                    }
                    return col;
                }
                // If only a ChunkShell exists without v7 columns, read shell top directly
                final ChunkShell shell = reg.chunkShell(lx >> 4, lz >> 4);
                if (shell != null) {
                    final CompositeColumnView.K1Column fromShell = sampleK1FromShell(shell, wx & 15, wz & 15);
                    if (terrainDiffMode && fromShell.valid() && !fromShell.voidColumn()) {
                        return applyTerrainDiffTint(wx, wz, fromShell);
                    }
                    return fromShell;
                }
            }
        }
        if (predictedSource != null) {
            final int effLod = Math.max(0, Math.min(4, Math.max(predictedSampleLod, sampleLod)));
            return predictedSource.sampleColumn(wx, wz, effLod);
        }
        return CompositeColumnView.K1Column.UNKNOWN;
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
        if (total <= 0) {
            return;
        }
        if (total > RAW_GRID_MAX) {
            ObliqueColumnSource.super.sampleK1Grid(startWx, startWz, step, gridW, gridH, sampleLod, out);
            return;
        }
        out.clear(total);
        int filled = 0;
        if (store != null) {
            final RawGridScratch raw = THREAD_RAW_SCRATCH.get();
            raw.reset(total);
            final boolean useXaero = colorStyle == MapColorStyle.XAERO;
            final int endWx = startWx + (gridW - 1) * step;
            final int endWz = startWz + (gridH - 1) * step;
            final int minRx = startWx >> 8;
            final int maxRx = endWx >> 8;
            final int minRz = startWz >> 8;
            final int maxRz = endWz >> 8;

            for (int rz = minRz; rz <= maxRz; rz++) {
                final int regMinZ = rz << 8;
                final int regMaxZ = regMinZ + 255;
                final int gzStart = regMinZ <= startWz ? 0 : (regMinZ - startWz + step - 1) / step;
                final int gzEnd = Math.min(gridH, (regMaxZ - startWz) / step + 1);
                if (gzStart >= gzEnd) {
                    continue;
                }
                for (int rx = minRx; rx <= maxRx; rx++) {
                    final int regMinX = rx << 8;
                    final int regMaxX = regMinX + 255;
                    final int gxStart = regMinX <= startWx ? 0 : (regMinX - startWx + step - 1) / step;
                    final int gxEnd = Math.min(gridW, (regMaxX - startWx) / step + 1);
                    if (gxStart >= gxEnd) {
                        continue;
                    }
                    final RegionColumns reg = regionAt(rx, rz);
                    if (reg == null) {
                        continue;
                    }
                    reg.sampleRawGridSlice(
                        startWx, startWz, step, gridW,
                        gxStart, gxEnd, gzStart, gzEnd, useXaero,
                        raw.state, raw.kind, raw.surfaceY,
                        raw.baseArgb, raw.tintArgb, raw.overlayArgb,
                        raw.fluidDepth, raw.light, raw.shells
                    );
                }
            }

            try {
                int slot = 0;
                for (int gz = 0; gz < gridH; gz++) {
                    final int wz = startWz + gz * step;
                    final int lz = wz & 255;
                    for (int gx = 0; gx < gridW; gx++, slot++) {
                        final byte st = raw.state[slot];
                        if (st == 0) {
                            continue;
                        }
                        final int wx = startWx + gx * step;
                        if (st == 1) {
                            final SurfaceKind k = SurfaceKind.byOrdinal(raw.kind[slot]);
                            final short sy = raw.surfaceY[slot];
                            if (k == SurfaceKind.VOID || sy == ChunkSnapshot.NO_SURFACE) {
                                out.writeVoid(slot);
                                filled++;
                                continue;
                            }
                            final int rawBase = raw.baseArgb[slot];
                            final int tint = raw.tintArgb[slot];
                            final int rawOverlay = raw.overlayArgb[slot];
                            final int bl = raw.light[slot] & 0xF;
                            if (k == SurfaceKind.WATER) {
                                final int waterRgb = Argb.multiply(rawBase, tint);
                                final int depth = Math.max(1, raw.fluidDepth[slot] & 0xFF);
                                final int floorY = sy - depth;
                                int waterArgb = (0xA8 << 24) | (waterRgb & 0x00FFFFFF);
                                int waterSide = waterArgb;
                                final int floorArgb = Argb.alpha(rawOverlay) > 0
                                    ? (0xFF000000 | (rawOverlay & 0x00FFFFFF))
                                    : 0xFFC2A876;
                                if (terrainDiffMode) {
                                    waterArgb = applyDiffColor(wx, wz, sy, waterArgb);
                                    waterSide = waterArgb;
                                }
                                out.writeWater(slot, sy, floorY, waterArgb, waterSide, floorArgb, bl);
                                filled++;
                                continue;
                            }
                            int topArgb = Argb.multiply(rawBase, tint);
                            if (k == SurfaceKind.ICE) {
                                if (Argb.alpha(rawOverlay) > 0) {
                                    topArgb = Argb.blendOver(
                                        0xFF000000 | (rawOverlay & 0x00FFFFFF),
                                        (0xC8 << 24) | (topArgb & 0x00FFFFFF)
                                    );
                                }
                            } else if (Argb.alpha(rawOverlay) > 0) {
                                topArgb = Argb.blendOver(topArgb, rawOverlay);
                            }
                            int sideArgb;
                            if (k == SurfaceKind.FOLIAGE) {
                                sideArgb = (((wx & 255) ^ lz) & 3) == 0 ? 0xFF6B5133 : Argb.scale(topArgb, 0.80f);
                            } else if (k == SurfaceKind.LAND && (tint & 0x00FFFFFF) != 0x00FFFFFF) {
                                sideArgb = 0xFF866043;
                            } else {
                                sideArgb = CompositeColumnView.darkenSide(topArgb);
                            }
                            topArgb = 0xFF000000 | (topArgb & 0x00FFFFFF);
                            if (terrainDiffMode) {
                                topArgb = applyDiffColor(wx, wz, sy, topArgb);
                                sideArgb = applyDiffColor(wx, wz, sy, sideArgb);
                            }
                            out.writeSolid(slot, sy, topArgb, sideArgb, bl);
                            filled++;
                        } else {
                            final ChunkShell shell = raw.shells[slot];
                            if (shell != null) {
                                writeShellTopToGrid(shell, wx, wz, slot, out);
                                filled++;
                            }
                        }
                    }
                }
            } finally {
                java.util.Arrays.fill(raw.shells, 0, total, null);
            }
        }
        if (filled < total && predictedSource != null) {
            final int effLod = Math.max(0, Math.min(4, Math.max(predictedSampleLod, sampleLod)));
            predictedSource.sampleGridMissing(startWx, startWz, step, gridW, gridH, effLod, out);
        }
    }

    private int applyDiffColor(final int wx, final int wz, final int surfaceY, final int argb) {
        final int baseY = diffBaselineProvider.sampleRawBaselineSurfaceY(wx, wz);
        if (baseY == Integer.MIN_VALUE) {
            return argb;
        }
        final int delta = surfaceY - baseY;
        if (Math.abs(delta) <= 1) {
            return desaturate(argb, DIFF_UNCHANGED_DESAT_WEIGHT);
        }
        final int strength = Math.min(210, 85 + Math.abs(delta) * 14);
        final int accent = delta > 0 ? DIFF_RAISED_ARGB : DIFF_LOWERED_ARGB;
        final int overlay = (strength << 24) | (accent & 0x00FFFFFF);
        return Argb.blendOver(argb, overlay);
    }

    private void writeShellTopToGrid(
        final ChunkShell shell,
        final int wx,
        final int wz,
        final int slot,
        final K1GridBuffer out
    ) {
        final int colIdx = ((wz & 15) << 4) | (wx & 15);
        final int start = shell.columnStart(colIdx);
        final int end = shell.columnEnd(colIdx);
        if (start == end) {
            out.writeVoid(slot);
            return;
        }
        final int topIdx = start;
        final short sy = shell.nodeYTop(topIdx);
        int topArgb = shell.nodeTopArgb(topIdx);
        int sideArgb = shell.nodeSideArgb(topIdx);
        final int bl = shell.nodeBlockLight(topIdx);
        if (terrainDiffMode) {
            topArgb = applyDiffColor(wx, wz, sy, topArgb);
            sideArgb = applyDiffColor(wx, wz, sy, sideArgb);
        }
        if (shell.nodeShape(topIdx) == ShellShape.FLUID_SURFACE) {
            final int floorY;
            final int floorArgb;
            if (topIdx + 1 < end) {
                floorY = shell.nodeYTop(topIdx + 1);
                floorArgb = shell.nodeTopArgb(topIdx + 1);
            } else {
                final int depth = Math.max(1, ShellShape.fluidDepthBucket(shell.nodeMeta(topIdx)) * 2);
                floorY = sy - depth;
                floorArgb = shell.nodeTopArgb(topIdx);
            }
            out.writeWater(slot, sy, floorY, topArgb, sideArgb, floorArgb, bl);
        } else {
            out.writeSolid(slot, sy, topArgb, sideArgb, bl);
        }
    }

    @Override
    public boolean isShadowOccluder(final int wx, final float wy, final int wz) {
        if (store != null) {
            final RegionColumns reg = regionAt(wx >> 8, wz >> 8);
            if (reg != null) {
                final int cx = (wx >> 4) & 15;
                final int cz = (wz >> 4) & 15;
                if (reg.isChunkExplored(cx, cz)) {
                    final ChunkShell shell = reg.chunkShell(cx, cz);
                    if (shell != null) {
                        return isShellOccluder(shell, wx & 15, wy, wz & 15);
                    }
                    final CompositeColumnView.K1Column col = sampleK1FromRegion(reg, wx & 255, wz & 255, colorStyle);
                    if (!col.valid() || col.voidColumn()) {
                        return false;
                    }
                    final int solidTop = col.water() ? col.floorY() : col.surfaceY();
                    return wy <= solidTop + 1.0f;
                }
            }
        }
        if (predictedSource != null) {
            final int solidTop = predictedSource.sampleSolidTopY(wx, wz, predictedSampleLod);
            return solidTop != Integer.MIN_VALUE && wy <= solidTop + 1.0f;
        }
        return false;
    }

    private void ensureGlobalYBounds() {
        if (globalYBoundsCached) {
            return;
        }
        int min = predictedSource != null ? predictedSource.defaultMinY() : defaultMinY;
        int max = predictedSource != null ? predictedSource.defaultMaxY() : defaultMaxY;
        if (store != null) {
            final int[] tmp = new int[2];
            for (final RegionColumns reg : store.allRegions()) {
                if (reg.regionYBounds(tmp)) {
                    if (tmp[0] < min) min = tmp[0];
                    if (tmp[1] > max) max = tmp[1];
                }
            }
        }
        cachedGlobalMinY = min;
        cachedGlobalMaxY = max;
        globalYBoundsCached = true;
    }

    @Override
    public int globalMinY() {
        ensureGlobalYBounds();
        return cachedGlobalMinY;
    }

    @Override
    public int globalMaxY() {
        ensureGlobalYBounds();
        return cachedGlobalMaxY;
    }

    @Override
    public int neighborSurfaceY(final int wx, final int wz, final int refY) {
        if (store != null) {
            final RegionColumns reg = regionAt(wx >> 8, wz >> 8);
            if (reg != null) {
                final ChunkShell shell = reg.chunkShell((wx >> 4) & 15, (wz >> 4) & 15);
                if (shell != null) {
                    final int colIdx = ((wz & 15) << 4) | (wx & 15);
                    final int start = shell.columnStart(colIdx);
                    final int end = shell.columnEnd(colIdx);
                    for (int i = start; i < end; i++) {
                        if (CompositeColumnView.isNonOccludingAoShape(shell.nodeShape(i))) {
                            continue;
                        }
                        final int y = shell.nodeYTop(i);
                        if (y <= refY + 6) {
                            return y;
                        }
                    }
                    return Integer.MIN_VALUE;
                }
            }
        }
        final CompositeColumnView.K1Column col = sampleK1(wx, wz);
        if (!col.valid() || col.voidColumn()) {
            return Integer.MIN_VALUE;
        }
        return col.water() ? col.floorY() : col.surfaceY();
    }

    @Override
    public int overheadClearance(final int wx, final int wy, final int wz) {
        if (store == null) {
            return Integer.MAX_VALUE;
        }
        final RegionColumns reg = store.region(wx >> 8, wz >> 8);
        if (reg == null) {
            return Integer.MAX_VALUE;
        }
        final ChunkShell shell = reg.chunkShell((wx >> 4) & 15, (wz >> 4) & 15);
        if (shell == null || shell.isEmpty() || shell.maxY() <= wy) {
            return Integer.MAX_VALUE;
        }
        final int colIdx = ((wz & 15) << 4) | (wx & 15);
        final int start = shell.columnStart(colIdx);
        final int end = shell.columnEnd(colIdx);
        int bestGap = Integer.MAX_VALUE;
        for (int i = start; i < end; i++) {
            final int bot = shell.nodeYBottom(i);
            if (bot > wy) {
                if (CompositeColumnView.isNonOccludingAoShape(shell.nodeShape(i))) {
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

    /**
     * K=1 summary synthesized from {@link RegionColumns}' raw read-only column accessors so
     * {@code core.store} stays free of any {@code core.oblique} dependency.
     */
    private static CompositeColumnView.K1Column sampleK1FromRegion(
        final RegionColumns reg,
        final int lx,
        final int lz,
        final MapColorStyle style
    ) {
        final RegionColumns.RawColumn raw = reg.rawColumn(lx, lz);
        if (!raw.explored()) {
            return CompositeColumnView.K1Column.UNKNOWN;
        }
        final SurfaceKind k = raw.kind();
        if (k == SurfaceKind.UNKNOWN) {
            return CompositeColumnView.K1Column.UNKNOWN;
        }
        final short sy = raw.surfaceY();
        if (k == SurfaceKind.VOID || sy == ChunkSnapshot.NO_SURFACE) {
            return CompositeColumnView.K1Column.VOID;
        }
        final boolean useXaero = style == MapColorStyle.XAERO;
        final int rawBase = raw.baseArgb(useXaero);
        final int tint = raw.tintArgb();
        final int rawOverlay = raw.overlayArgb(useXaero);
        final int bl = raw.light() & 0xF;
        if (k == SurfaceKind.WATER) {
            // In ChunkSnapshot (§5), baseArgb * tint holds the water surface color, while
            // overlayArgb is repurposed for the pre-composited opaque seafloor beneath it.
            final int waterRgb = Argb.multiply(rawBase, tint);
            final int depth = Math.max(1, raw.fluidDepth());
            final int floorY = sy - depth;
            final int waterArgb = (0xA8 << 24) | (waterRgb & 0x00FFFFFF);
            final int floorArgb = Argb.alpha(rawOverlay) > 0
                ? (0xFF000000 | (rawOverlay & 0x00FFFFFF))
                : 0xFFC2A876;
            return new CompositeColumnView.K1Column(
                true, false, sy, waterArgb, waterArgb, true, depth, floorY, floorArgb, bl
            );
        }
        int topArgb = Argb.multiply(rawBase, tint);
        if (k == SurfaceKind.ICE) {
            // Same §5 contract: overlayArgb is the seafloor beneath ice, not a cover on top of it.
            if (Argb.alpha(rawOverlay) > 0) {
                topArgb = Argb.blendOver(
                    0xFF000000 | (rawOverlay & 0x00FFFFFF),
                    (0xC8 << 24) | (topArgb & 0x00FFFFFF)
                );
            }
        } else if (Argb.alpha(rawOverlay) > 0) {
            topArgb = Argb.blendOver(topArgb, rawOverlay);
        }
        final int sideArgb;
        if (k == SurfaceKind.FOLIAGE) {
            sideArgb = ((lx ^ lz) & 3) == 0 ? 0xFF6B5133 : Argb.scale(topArgb, 0.80f);
        } else if (k == SurfaceKind.LAND && (tint & 0x00FFFFFF) != 0x00FFFFFF) {
            sideArgb = 0xFF866043; // classic dirt side under biome-tinted grass lip
        } else {
            sideArgb = CompositeColumnView.darkenSide(topArgb);
        }
        return new CompositeColumnView.K1Column(
            true, false, sy, 0xFF000000 | (topArgb & 0x00FFFFFF), sideArgb, false, 0, sy, topArgb, bl
        );
    }

    private CompositeColumnView.K1Column applyTerrainDiffTint(
        final int wx,
        final int wz,
        final CompositeColumnView.K1Column col
    ) {
        final int baseY = diffBaselineProvider.sampleRawBaselineSurfaceY(wx, wz);
        if (baseY == Integer.MIN_VALUE) {
            return col;
        }
        final int delta = col.surfaceY() - baseY;
        final int tintedTop;
        final int tintedSide;
        if (Math.abs(delta) <= 1) {
            // Subtle muted gray-tinted natural terrain so modifications pop cleanly
            tintedTop = desaturate(col.topArgb(), DIFF_UNCHANGED_DESAT_WEIGHT);
            tintedSide = desaturate(col.sideArgb(), DIFF_UNCHANGED_DESAT_WEIGHT);
        } else {
            final int strength = Math.min(210, 85 + Math.abs(delta) * 14);
            final int accent = delta > 0 ? DIFF_RAISED_ARGB : DIFF_LOWERED_ARGB;
            final int overlay = (strength << 24) | (accent & 0x00FFFFFF);
            tintedTop = Argb.blendOver(col.topArgb(), overlay);
            tintedSide = Argb.blendOver(col.sideArgb(), overlay);
        }
        return new CompositeColumnView.K1Column(
            col.valid(), col.voidColumn(), col.surfaceY(),
            tintedTop, tintedSide,
            col.water(), col.fluidDepth(), col.floorY(), col.floorArgb(), col.blockLight()
        );
    }

    private static int desaturate(final int argb, final int percent) {
        final int a = argb & 0xFF000000;
        final int r = Argb.red(argb);
        final int g = Argb.green(argb);
        final int b = Argb.blue(argb);
        final int lum = (r * 77 + g * 150 + b * 29) >>> 8;
        final int nr = (r * (100 - percent) + lum * percent) / 100;
        final int ng = (g * (100 - percent) + lum * percent) / 100;
        final int nb = (b * (100 - percent) + lum * percent) / 100;
        return a | (nr << 16) | (ng << 8) | nb;
    }

    private static CompositeColumnView.K1Column sampleK1FromShell(
        final ChunkShell shell, final int lx, final int lz
    ) {
        final int colIdx = (lz << 4) | lx;
        final int start = shell.columnStart(colIdx);
        final int end = shell.columnEnd(colIdx);
        if (start == end) {
            return CompositeColumnView.K1Column.VOID;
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
        return new CompositeColumnView.K1Column(
            true, false,
            shell.nodeYTop(topIdx),
            shell.nodeTopArgb(topIdx),
            shell.nodeSideArgb(topIdx),
            isWater, depth, floorY, floorArgb,
            shell.nodeBlockLight(topIdx)
        );
    }

    private static boolean isShellOccluder(
        final ChunkShell shell, final int lx, final float wy, final int lz
    ) {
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
                return false;
            }
            if (wy >= bot && CompositeColumnView.isShellNodeShadowOccluder(shell, i, wy)) {
                return true;
            }
        }
        return false;
    }
}
