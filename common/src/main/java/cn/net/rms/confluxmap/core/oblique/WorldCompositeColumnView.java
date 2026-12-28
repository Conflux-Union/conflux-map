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
        if (rx == cachedRx && rz == cachedRz) {
            return cachedRegion;
        }
        final RegionColumns reg = store.region(rx, rz);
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
    public void sampleHeightfieldTile(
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
        if (terrainDiffMode || store == null) {
            ObliqueColumnSource.super.sampleHeightfieldTile(
                startWx, startWz, strideBlocks, tileSize, sampleLod,
                outStatus, outSurfaceY, outFloorY, outTopRgb, outFloorRgb, outBlockLight
            );
            return;
        }
        final int total = tileSize * tileSize;
        java.util.Arrays.fill(outStatus, 0, total, (byte) 0);
        final boolean useXaero = colorStyle == MapColorStyle.XAERO;

        // Group tile texels by (regionX, regionZ) so each overlapped RegionColumns is locked ONCE.
        int lz = 0;
        while (lz < tileSize) {
            final int wzStart = startWz + lz * strideBlocks;
            final int rz = wzStart >> 8;
            final int regionMaxWz = (rz << 8) + 255;
            int countZ = 1;
            while (lz + countZ < tileSize
                && (startWz + (lz + countZ) * strideBlocks) <= regionMaxWz) {
                countZ++;
            }
            int lx = 0;
            while (lx < tileSize) {
                final int wxStart = startWx + lx * strideBlocks;
                final int rx = wxStart >> 8;
                final int regionMaxWx = (rx << 8) + 255;
                int countX = 1;
                while (lx + countX < tileSize
                    && (startWx + (lx + countX) * strideBlocks) <= regionMaxWx) {
                    countX++;
                }
                final RegionColumns reg = regionAt(rx, rz);
                if (reg != null) {
                    reg.sampleHeightfieldSubgrid(
                        wxStart & 255, wzStart & 255,
                        strideBlocks, countX, countZ,
                        lx, lz, tileSize, useXaero,
                        outStatus, outSurfaceY, outFloorY, outTopRgb, outFloorRgb, outBlockLight
                    );
                }
                lx += countX;
            }
            lz += countZ;
        }

        // Fill any remaining unexplored/shell-only cells via shell or predictedSource fallback.
        final int effLod = Math.max(0, Math.min(4, Math.max(predictedSampleLod, sampleLod)));
        for (int tz = 0; tz < tileSize; tz++) {
            final int wz = startWz + tz * strideBlocks;
            final int rowOff = tz * tileSize;
            for (int tx = 0; tx < tileSize; tx++) {
                final int idx = rowOff + tx;
                if (outStatus[idx] != 0) {
                    continue;
                }
                final int wx = startWx + tx * strideBlocks;
                final RegionColumns reg = regionAt(wx >> 8, wz >> 8);
                if (reg != null) {
                    final ChunkShell shell = reg.chunkShell((wx >> 4) & 15, (wz >> 4) & 15);
                    if (shell != null) {
                        final CompositeColumnView.K1Column col = sampleK1FromShell(shell, wx & 15, wz & 15);
                        if (col.valid()) {
                            if (col.voidColumn()) {
                                outStatus[idx] = 1;
                            } else {
                                outStatus[idx] = col.water() ? (byte) 3 : (byte) 2;
                                outSurfaceY[idx] = (short) col.surfaceY();
                                outFloorY[idx] = (short) col.floorY();
                                outTopRgb[idx] = col.topArgb() & 0x00FFFFFF;
                                outFloorRgb[idx] = col.floorArgb() & 0x00FFFFFF;
                                outBlockLight[idx] = (byte) Math.max(0, Math.min(15, col.blockLight()));
                            }
                            continue;
                        }
                    }
                }
                if (predictedSource != null) {
                    final CompositeColumnView.K1Column col = predictedSource.sampleColumn(wx, wz, effLod);
                    if (col != null && col.valid()) {
                        if (col.voidColumn()) {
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
