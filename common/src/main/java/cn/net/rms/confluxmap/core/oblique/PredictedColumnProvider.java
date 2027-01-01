package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.predict.BaselineDeriver;
import cn.net.rms.confluxmap.core.predict.BaselineGrid;
import cn.net.rms.confluxmap.core.predict.BaselineSampler;
import cn.net.rms.confluxmap.core.predict.BiomeTable;
import cn.net.rms.confluxmap.core.predict.CanopyStylizer;
import cn.net.rms.confluxmap.core.predict.DerivedGrid;
import cn.net.rms.confluxmap.core.predict.LodSampling;
import cn.net.rms.confluxmap.core.predict.PredictionPalette;
import cn.net.rms.confluxmap.core.util.Argb;
import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bridges ConfluxMap's real cubiomes prediction pipeline
 * ({@link LodSampling} -> {@link BaselineDeriver} -> {@link CanopyStylizer} -> {@link PredictionPalette})
 * into {@link CompositeColumnView.PredictedSource} (Section 4).
 *
 * <p>Uses a bounded access-order LRU cache keyed by {@code (lod, tx, tz)} with in-flight
 * deduplication so coarse 2.5D views ({@code LOD 2–6}) sample at matched prediction LOD rather
 * than thrashing full-resolution {@code LOD 0} grids. Also exposes {@link #cacheOnlyView()} for
 * render-thread callers that must never trigger synchronous native sampling.
 */
public final class PredictedColumnProvider implements CompositeColumnView.PredictedSource {
    private static final int SEAFLOOR_BASE = 0xFFC2A876;
    private static final int DIRT_SIDE = 0xFF866043;
    private static final int STONE_SIDE = 0xFF7D7D7D;
    private static final int SAND_SIDE = 0xFFD9CE9A;
    private static final int SNOW_SIDE = 0xFFDDE8EE;
    private static final int LOG_SIDE = 0xFF6B5133;
    private static final int MAX_CACHED_TILES = 256;
    private static final int MAX_SAMPLE_LOD = 4;

    private record TileCacheCoord(int lod, int tx, int tz) {
    }

    private static final class CachedTile {
        // Retain only the two BaselineGrid planes actually read after derivation, letting GC
        // reclaim terrainY/fluidY/surfaceFlags (~800 KB saved per tile) so 256 cached tiles fit
        // in roughly the same heap as 128 uncompacted tiles.
        final int[] biomeId;
        final int[] baseSurfaceY;
        final DerivedGrid derived;
        final short[] solidTopY;
        final short[] surfaceTopY;
        final int maxSolidY;

        CachedTile(final BaselineGrid baseline, final DerivedGrid derived) {
            this.biomeId = baseline.biomeId;
            this.baseSurfaceY = baseline.baseSurfaceY;
            this.derived = derived;
            // Pack interior 256x256 without BaselineGrid's 1-pixel margin so direct region lookups
            // indexed by ((wz & 255) << 8) | (wx & 255) align with zero stride shear.
            final short[] topY = new short[BaselineGrid.PIXELS * BaselineGrid.PIXELS];
            final short[] surfY = new short[BaselineGrid.PIXELS * BaselineGrid.PIXELS];
            int maxY = Integer.MIN_VALUE;
            for (int lz = 0; lz < BaselineGrid.PIXELS; lz++) {
                final int outRow = lz << 8;
                for (int lx = 0; lx < BaselineGrid.PIXELS; lx++) {
                    final int srcIdx = BaselineGrid.index(lx, lz);
                    final int dstIdx = outRow | lx;
                    final SurfaceKind kind = SurfaceKind.byOrdinal(derived.kind[srcIdx]);
                    if (kind == SurfaceKind.UNKNOWN || kind == SurfaceKind.VOID) {
                        topY[dstIdx] = Short.MIN_VALUE;
                        surfY[dstIdx] = Short.MIN_VALUE;
                    } else {
                        final int sy = derived.surfaceY[srcIdx];
                        final int solid = kind == SurfaceKind.WATER
                            ? (sy - Math.max(1, derived.fluidDepth[srcIdx]))
                            : sy;
                        topY[dstIdx] = (short) solid;
                        surfY[dstIdx] = (short) sy;
                        if (solid > maxY) {
                            maxY = solid;
                        }
                    }
                }
            }
            this.solidTopY = topY;
            this.surfaceTopY = surfY;
            this.maxSolidY = maxY == Integer.MIN_VALUE ? 64 : maxY;
        }
    }

    private final BaselineSampler sampler;
    private final long seed;
    private final PredictionPalette palette;
    private final boolean end;
    private final Object cacheLock = new Object();
    private final LinkedHashMap<TileCacheCoord, CachedTile> tileCache =
        new LinkedHashMap<>(MAX_CACHED_TILES, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<TileCacheCoord, CachedTile> eldest) {
                return size() > MAX_CACHED_TILES;
            }
        };
    private final ConcurrentHashMap<TileCacheCoord, CompletableFuture<CachedTile>> inFlight =
        new ConcurrentHashMap<>();
    private final CompositeColumnView.PredictedSource cacheOnly = new CacheOnlyView();

    public PredictedColumnProvider(
        final BaselineSampler sampler,
        final long seed,
        final PredictionPalette palette,
        final boolean end
    ) {
        this.sampler = sampler;
        this.seed = seed;
        this.palette = palette != null ? palette : PredictionPalette.defaults();
        this.end = end;
    }

    /** Read-only view that consults {@link #tileCache} only and never runs native sampling. */
    public CompositeColumnView.PredictedSource cacheOnlyView() {
        return cacheOnly;
    }

    @Override
    public int defaultMinY() {
        return 0;
    }

    @Override
    public int defaultMaxY() {
        return 384;
    }

    public int cachedTileCount() {
        synchronized (cacheLock) {
            return tileCache.size();
        }
    }

    /**
     * Uncorrected raw baseline surface height for Section 6 Terrain Modification Diff mode
     * (compares observed {@code surfaceY} against raw cubiomes {@link BaselineGrid}).
     * Returns {@link Integer#MIN_VALUE} when unavailable or void.
     */
    public int sampleRawBaselineSurfaceY(final int wx, final int wz) {
        final int tx = Math.floorDiv(wx, 256);
        final int tz = Math.floorDiv(wz, 256);
        final CachedTile tile = getOrSampleTile(0, tx, tz);
        if (tile == null) {
            return Integer.MIN_VALUE;
        }
        final int idx = BaselineGrid.index(Math.floorMod(wx, 256), Math.floorMod(wz, 256));
        final int raw = tile.baseSurfaceY[idx];
        return raw == BaselineGrid.NO_SURFACE ? Integer.MIN_VALUE : raw;
    }

    @Override
    public int sampleSolidTopY(final int wx, final int wz) {
        return sampleSolidTopYInternal(wx, wz, 0, false);
    }

    @Override
    public int sampleSolidTopY(final int wx, final int wz, final int sampleLod) {
        return sampleSolidTopYInternal(wx, wz, sampleLod, false);
    }

    @Override
    public short[] regionSolidTopY(final int regionX, final int regionZ) {
        final CachedTile tile = getOrSampleTile(0, regionX, regionZ);
        return tile != null ? tile.solidTopY : null;
    }

    @Override
    public short[] regionSurfaceY(final int regionX, final int regionZ) {
        final CachedTile tile = getOrSampleTile(0, regionX, regionZ);
        return tile != null ? tile.surfaceTopY : null;
    }

    @Override
    public int regionMaxSolidY(final int regionX, final int regionZ) {
        final CachedTile tile = getOrSampleTile(0, regionX, regionZ);
        return tile != null ? tile.maxSolidY : defaultMaxY();
    }

    @Override
    public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
        return sampleColumnInternal(wx, wz, 0, false);
    }

    @Override
    public CompositeColumnView.K1Column sampleColumn(
        final int wx, final int wz, final int sampleLod
    ) {
        return sampleColumnInternal(wx, wz, sampleLod, false);
    }

    @Override
    public void sampleGridMissing(
        final int startWx,
        final int startWz,
        final int step,
        final int gridW,
        final int gridH,
        final int sampleLod,
        final ObliqueColumnSource.K1GridBuffer out
    ) {
        sampleGridMissingInternal(startWx, startWz, step, gridW, gridH, sampleLod, false, out);
    }

    private void sampleGridMissingInternal(
        final int startWx,
        final int startWz,
        final int step,
        final int gridW,
        final int gridH,
        final int requestedLod,
        final boolean cacheOnlyMode,
        final ObliqueColumnSource.K1GridBuffer out
    ) {
        if (gridW <= 0 || gridH <= 0) {
            return;
        }
        final int lod = Math.max(0, Math.min(MAX_SAMPLE_LOD, requestedLod));
        final int tileShift = 8 + lod;
        final int tileMask = (1 << tileShift) - 1;
        final int endWx = startWx + (gridW - 1) * step;
        final int endWz = startWz + (gridH - 1) * step;
        final int minTx = startWx >> tileShift;
        final int maxTx = endWx >> tileShift;
        final int minTz = startWz >> tileShift;
        final int maxTz = endWz >> tileShift;

        final int waterBase = palette.waterBase;
        final int sandBase = palette.sandBase;
        final int snowBase = palette.snowBase;
        final int iceBase = palette.iceBase;
        final int iceSide = CompositeColumnView.darkenSide(iceBase);

        for (int tz = minTz; tz <= maxTz; tz++) {
            final int tileMinZ = tz << tileShift;
            final int tileMaxZ = tileMinZ + tileMask;
            final int gzStart = tileMinZ <= startWz ? 0 : (tileMinZ - startWz + step - 1) / step;
            final int gzEnd = Math.min(gridH, (tileMaxZ - startWz) / step + 1);
            if (gzStart >= gzEnd) {
                continue;
            }
            for (int tx = minTx; tx <= maxTx; tx++) {
                final int tileMinX = tx << tileShift;
                final int tileMaxX = tileMinX + tileMask;
                final int gxStart = tileMinX <= startWx ? 0 : (tileMinX - startWx + step - 1) / step;
                final int gxEnd = Math.min(gridW, (tileMaxX - startWx) / step + 1);
                if (gxStart >= gxEnd) {
                    continue;
                }
                // Skip fetching/sampling a predicted tile completely if all cells in its slice
                // are already populated by explored terrain.
                boolean anyNeeded = false;
                outerCheck:
                for (int gz = gzStart; gz < gzEnd; gz++) {
                    final int outRow = gz * gridW;
                    for (int gx = gxStart; gx < gxEnd; gx++) {
                        if (out.flags[outRow + gx] == 0) {
                            anyNeeded = true;
                            break outerCheck;
                        }
                    }
                }
                if (!anyNeeded) {
                    continue;
                }
                final CachedTile tile = cacheOnlyMode
                    ? getCachedTile(lod, tx, tz)
                    : getOrSampleTile(lod, tx, tz);
                if (tile == null) {
                    continue;
                }
                final byte[] kinds = tile.derived.kind;
                final int[] surfaceYs = tile.derived.surfaceY;
                final int[] fluidDepths = tile.derived.fluidDepth;
                final int[] biomeIds = tile.biomeId;
                final int[] baseSurfaceYs = tile.baseSurfaceY;

                int cachedBiome = Integer.MIN_VALUE;
                BiomeTable.Entry cachedEntry = null;
                int cachedGroundColor = 0;
                int cachedCanopyColor = 0;
                int cachedWaterArgb = 0;

                for (int gz = gzStart; gz < gzEnd; gz++) {
                    final int wz = startWz + gz * step;
                    final int lz = (wz & tileMask) >> lod;
                    final int outRow = gz * gridW;
                    for (int gx = gxStart; gx < gxEnd; gx++) {
                        final int slot = outRow + gx;
                        if (out.flags[slot] != 0) {
                            continue;
                        }
                        final int wx = startWx + gx * step;
                        final int lx = (wx & tileMask) >> lod;
                        final int idx = BaselineGrid.index(lx, lz);
                        final SurfaceKind kind = SurfaceKind.byOrdinal(kinds[idx]);
                        if (kind == SurfaceKind.UNKNOWN) {
                            continue;
                        }
                        if (kind == SurfaceKind.VOID) {
                            out.writeVoid(slot);
                            continue;
                        }
                        final int biomeId = biomeIds[idx];
                        if (biomeId != cachedBiome) {
                            cachedBiome = biomeId;
                            cachedEntry = BiomeTable.get(biomeId);
                            cachedGroundColor = palette.groundColor(biomeId);
                            cachedCanopyColor = palette.canopyColor(biomeId);
                            final int waterTint = cachedEntry.waterBiome()
                                ? BiomeTable.DEFAULT_WATER_TINT
                                : palette.waterTint(biomeId);
                            cachedWaterArgb = (0xA8 << 24)
                                | (Argb.multiply(waterBase, waterTint) & 0x00FFFFFF);
                        }
                        final int surfaceY = surfaceYs[idx];
                        if (kind == SurfaceKind.WATER) {
                            final int depth = Math.max(1, fluidDepths[idx]);
                            out.writeWater(
                                slot, surfaceY, surfaceY - depth,
                                cachedWaterArgb, cachedWaterArgb, SEAFLOOR_BASE, 0
                            );
                            continue;
                        }
                        final int topArgb;
                        final int sideArgb;
                        switch (kind) {
                            case SAND:
                                topArgb = sandBase;
                                sideArgb = SAND_SIDE;
                                break;
                            case SNOW:
                                topArgb = snowBase;
                                sideArgb = SNOW_SIDE;
                                break;
                            case ICE:
                                topArgb = iceBase;
                                sideArgb = iceSide;
                                break;
                            case FOLIAGE:
                                topArgb = cachedCanopyColor;
                                sideArgb = Argb.scale(topArgb, 0.80f);
                                break;
                            default:
                                topArgb = cachedGroundColor;
                                sideArgb = cachedEntry.grassTinted()
                                    ? (surfaceY > 110 ? STONE_SIDE : DIRT_SIDE)
                                    : CompositeColumnView.darkenSide(topArgb);
                                break;
                        }
                        final int detailedTop = palette.applyMaterialDetail(kind, biomeId, topArgb, wx, wz);
                        if (kind == SurfaceKind.FOLIAGE) {
                            final int baseGroundY = baseSurfaceYs[idx];
                            if (baseGroundY != BaselineGrid.NO_SURFACE && surfaceY - baseGroundY >= 2) {
                                final int groundArgb = palette.applyMaterialDetail(
                                    SurfaceKind.LAND, biomeId, cachedGroundColor, wx, wz
                                );
                                out.writeTree(
                                    slot, surfaceY, baseGroundY,
                                    detailedTop, sideArgb, groundArgb, 0
                                );
                                continue;
                            }
                            final int resolvedSide = ((wx ^ wz) & 3) == 0 ? LOG_SIDE : sideArgb;
                            out.writeSolid(slot, surfaceY, detailedTop, resolvedSide, 0);
                            continue;
                        }
                        out.writeSolid(slot, surfaceY, detailedTop, sideArgb, 0);
                    }
                }
            }
        }
    }

    private int sampleSolidTopYInternal(
        final int wx, final int wz, final int requestedLod, final boolean cacheOnlyMode
    ) {
        final int lod = Math.max(0, Math.min(MAX_SAMPLE_LOD, requestedLod));
        final int tileSpan = 256 << lod;
        final int tx = Math.floorDiv(wx, tileSpan);
        final int tz = Math.floorDiv(wz, tileSpan);
        final CachedTile tile = cacheOnlyMode
            ? getCachedTile(lod, tx, tz)
            : getOrSampleTile(lod, tx, tz);
        if (tile == null) {
            return Integer.MIN_VALUE;
        }
        final int lx = Math.floorMod(wx, tileSpan) >> lod;
        final int lz = Math.floorMod(wz, tileSpan) >> lod;
        final short y = tile.solidTopY[(lz << 8) | lx];
        return y == Short.MIN_VALUE ? Integer.MIN_VALUE : y;
    }

    private CompositeColumnView.K1Column sampleColumnInternal(
        final int wx, final int wz, final int requestedLod, final boolean cacheOnlyMode
    ) {
        final int lod = Math.max(0, Math.min(MAX_SAMPLE_LOD, requestedLod));
        final int tileSpan = 256 << lod;
        final int tx = Math.floorDiv(wx, tileSpan);
        final int tz = Math.floorDiv(wz, tileSpan);
        final CachedTile tile = cacheOnlyMode
            ? getCachedTile(lod, tx, tz)
            : getOrSampleTile(lod, tx, tz);
        if (tile == null) {
            return CompositeColumnView.K1Column.UNKNOWN;
        }
        final int lx = Math.floorMod(wx, tileSpan) >> lod;
        final int lz = Math.floorMod(wz, tileSpan) >> lod;
        final int idx = BaselineGrid.index(lx, lz);
        final SurfaceKind kind = SurfaceKind.byOrdinal(tile.derived.kind[idx]);
        if (kind == SurfaceKind.UNKNOWN) {
            return CompositeColumnView.K1Column.UNKNOWN;
        }
        if (kind == SurfaceKind.VOID) {
            return CompositeColumnView.K1Column.VOID;
        }
        final int biomeId = tile.biomeId[idx];
        final int surfaceY = tile.derived.surfaceY[idx];
        if (kind == SurfaceKind.WATER) {
            final int depth = Math.max(1, tile.derived.fluidDepth[idx]);
            final int floorY = surfaceY - depth;
            final int waterTint = BiomeTable.get(biomeId).waterBiome()
                ? BiomeTable.DEFAULT_WATER_TINT
                : palette.waterTint(biomeId);
            final int waterRgb = Argb.multiply(palette.waterBase, waterTint);
            final int waterArgb = (0xA8 << 24) | (waterRgb & 0x00FFFFFF);
            return new CompositeColumnView.K1Column(
                true, false,
                (short) surfaceY,
                waterArgb,
                waterArgb,
                true,
                depth,
                floorY,
                SEAFLOOR_BASE,
                0
            );
        }

        final int topArgb;
        final int sideArgb;
        switch (kind) {
            case SAND:
                topArgb = palette.sandBase;
                sideArgb = SAND_SIDE;
                break;
            case SNOW:
                topArgb = palette.snowBase;
                sideArgb = SNOW_SIDE;
                break;
            case ICE:
                topArgb = palette.iceBase;
                sideArgb = CompositeColumnView.darkenSide(palette.iceBase);
                break;
            case FOLIAGE:
                topArgb = palette.canopyColor(biomeId);
                sideArgb = Argb.scale(topArgb, 0.80f);
                break;
            default: {
                final BiomeTable.Entry entry = BiomeTable.get(biomeId);
                topArgb = palette.groundColor(biomeId);
                if (entry.grassTinted()) {
                    sideArgb = surfaceY > 110 ? STONE_SIDE : DIRT_SIDE;
                } else {
                    sideArgb = CompositeColumnView.darkenSide(topArgb);
                }
                break;
            }
        }
        final int detailedTop = palette.applyMaterialDetail(kind, biomeId, topArgb, wx, wz);
        if (kind == SurfaceKind.FOLIAGE) {
            final int baseGroundY = tile.baseSurfaceY[idx];
            if (baseGroundY != BaselineGrid.NO_SURFACE && surfaceY - baseGroundY >= 2) {
                final int groundBase = palette.groundColor(biomeId);
                final int groundArgb = palette.applyMaterialDetail(
                    SurfaceKind.LAND, biomeId, groundBase, wx, wz
                );
                return new CompositeColumnView.K1Column(
                    true, false,
                    (short) surfaceY,
                    detailedTop,
                    sideArgb,
                    false,
                    surfaceY - baseGroundY,
                    baseGroundY,
                    groundArgb,
                    0
                );
            }
        }
        return new CompositeColumnView.K1Column(
            true, false,
            (short) surfaceY,
            detailedTop,
            kind == SurfaceKind.FOLIAGE && ((wx ^ wz) & 3) == 0 ? LOG_SIDE : sideArgb,
            false,
            0,
            surfaceY,
            detailedTop,
            0
        );
    }

    private static final class LastTileCache {
        private static final int SLOTS = 4;

        /** Weakly-held slot so replaced providers and their ~2MB tile grids stay GC-eligible. */
        private static final class Slot {
            WeakReference<PredictedColumnProvider> owner;
            WeakReference<CachedTile> tile;
            int lod;
            int tx;
            int tz;
        }

        private final Slot[] slots = new Slot[SLOTS];
        private int nextSlot;

        CachedTile find(final PredictedColumnProvider owner, final int lod, final int tx, final int tz) {
            for (int i = 0; i < SLOTS; i++) {
                final Slot slot = slots[i];
                if (slot == null || slot.owner == null) {
                    continue;
                }
                final PredictedColumnProvider cachedOwner = slot.owner.get();
                if (cachedOwner == null) {
                    slots[i] = null;
                    continue;
                }
                if (cachedOwner == owner && slot.lod == lod && slot.tx == tx && slot.tz == tz) {
                    final CachedTile tile = slot.tile != null ? slot.tile.get() : null;
                    if (tile != null) {
                        return tile;
                    }
                    slots[i] = null;
                }
            }
            return null;
        }

        void store(final PredictedColumnProvider owner, final int lod, final int tx, final int tz, final CachedTile tile) {
            for (int i = 0; i < SLOTS; i++) {
                final Slot slot = slots[i];
                if (slot == null || slot.owner == null) {
                    continue;
                }
                final PredictedColumnProvider cachedOwner = slot.owner.get();
                if (cachedOwner == null) {
                    slots[i] = null;
                    continue;
                }
                if (cachedOwner == owner && slot.lod == lod && slot.tx == tx && slot.tz == tz) {
                    slot.tile = new WeakReference<>(tile);
                    return;
                }
            }
            final int index = nextSlot;
            nextSlot = (index + 1) & (SLOTS - 1);
            Slot slot = slots[index];
            if (slot == null) {
                slot = new Slot();
                slots[index] = slot;
            }
            slot.owner = new WeakReference<>(owner);
            slot.tile = new WeakReference<>(tile);
            slot.lod = lod;
            slot.tx = tx;
            slot.tz = tz;
        }
    }

    /** Per-thread 4-slot fast cache eliminating global cacheLock contention and tile-border thrashing. */
    private static final ThreadLocal<LastTileCache> THREAD_LAST_TILE =
        ThreadLocal.withInitial(LastTileCache::new);

    private CachedTile getCachedTile(final int lod, final int tx, final int tz) {
        final LastTileCache local = THREAD_LAST_TILE.get();
        final CachedTile localHit = local.find(this, lod, tx, tz);
        if (localHit != null) {
            return localHit;
        }
        final TileCacheCoord key = new TileCacheCoord(lod, tx, tz);
        final CachedTile hit;
        synchronized (cacheLock) {
            hit = tileCache.get(key);
        }
        if (hit != null) {
            local.store(this, lod, tx, tz, hit);
        }
        return hit;
    }

    private CachedTile getOrSampleTile(final int lod, final int tx, final int tz) {
        final LastTileCache local = THREAD_LAST_TILE.get();
        final CachedTile localHit = local.find(this, lod, tx, tz);
        if (localHit != null) {
            return localHit;
        }
        final TileCacheCoord key = new TileCacheCoord(lod, tx, tz);
        synchronized (cacheLock) {
            final CachedTile hit = tileCache.get(key);
            if (hit != null) {
                local.store(this, lod, tx, tz, hit);
                return hit;
            }
        }
        final CompletableFuture<CachedTile> mine = new CompletableFuture<>();
        final CompletableFuture<CachedTile> existing = inFlight.putIfAbsent(key, mine);
        if (existing != null) {
            final CachedTile joined = existing.join();
            if (joined != null) {
                local.store(this, lod, tx, tz, joined);
            }
            return joined;
        }
        try {
            final int tileSpan = 256 << lod;
            final int originX = tx * tileSpan;
            final int originZ = tz * tileSpan;
            final BaselineGrid grid = LodSampling.sample(sampler, end, lod, originX, originZ);
            if (grid == null) {
                mine.complete(null);
                return null;
            }
            final DerivedGrid derived = BaselineDeriver.derive(grid);
            CanopyStylizer.apply(derived, grid, seed, lod, originX, originZ);
            final CachedTile created = new CachedTile(grid, derived);
            synchronized (cacheLock) {
                tileCache.put(key, created);
            }
            local.store(this, lod, tx, tz, created);
            mine.complete(created);
            return created;
        } finally {
            if (!mine.isDone()) {
                mine.complete(null);
            }
            inFlight.remove(key, mine);
        }
    }

    private final class CacheOnlyView implements CompositeColumnView.PredictedSource {
        @Override
        public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
            return sampleColumnInternal(wx, wz, 0, true);
        }

        @Override
        public CompositeColumnView.K1Column sampleColumn(
            final int wx, final int wz, final int sampleLod
        ) {
            return sampleColumnInternal(wx, wz, sampleLod, true);
        }

        @Override
        public void sampleGridMissing(
            final int startWx,
            final int startWz,
            final int step,
            final int gridW,
            final int gridH,
            final int sampleLod,
            final ObliqueColumnSource.K1GridBuffer out
        ) {
            sampleGridMissingInternal(startWx, startWz, step, gridW, gridH, sampleLod, true, out);
        }

        @Override
        public int sampleSolidTopY(final int wx, final int wz) {
            return sampleSolidTopYInternal(wx, wz, 0, true);
        }

        @Override
        public int sampleSolidTopY(final int wx, final int wz, final int sampleLod) {
            return sampleSolidTopYInternal(wx, wz, sampleLod, true);
        }

        @Override
        public short[] regionSolidTopY(final int regionX, final int regionZ) {
            final CachedTile tile = getCachedTile(0, regionX, regionZ);
            return tile != null ? tile.solidTopY : null;
        }

        @Override
        public short[] regionSurfaceY(final int regionX, final int regionZ) {
            final CachedTile tile = getCachedTile(0, regionX, regionZ);
            return tile != null ? tile.surfaceTopY : null;
        }

        @Override
        public int regionMaxSolidY(final int regionX, final int regionZ) {
            final CachedTile tile = getCachedTile(0, regionX, regionZ);
            return tile != null ? tile.maxSolidY : defaultMaxY();
        }

        @Override
        public int defaultMinY() {
            return PredictedColumnProvider.this.defaultMinY();
        }

        @Override
        public int defaultMaxY() {
            return PredictedColumnProvider.this.defaultMaxY();
        }
    }
}
