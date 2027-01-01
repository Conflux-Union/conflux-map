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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalInt;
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
    private static final int MAX_CACHED_TILES = 128;
    private static final int MAX_SAMPLE_LOD =
        CompositeColumnView.PredictedSource.MAX_SAMPLE_LOD;

    private record TileCacheCoord(int lod, int tx, int tz) {
    }

    private static final class CachedTile {
        final BaselineGrid baseline;
        final DerivedGrid derived;
        final short[] solidTopY;
        final short[] surfaceTopY;
        final int maxSolidY;

        CachedTile(final BaselineGrid baseline, final DerivedGrid derived) {
            this.baseline = baseline;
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
     * Predicted biome id at one world column from an already sampled tile cache entry at
     * {@code sampleLod}, or empty when that tile has not been sampled. Never triggers native
     * sampling, so render-thread callers can query it safely.
     */
    @Override
    public OptionalInt cachedBiomeAt(final int wx, final int wz, final int sampleLod) {
        final int lod = Math.max(0, Math.min(MAX_SAMPLE_LOD, sampleLod));
        final int tileSpan = 256 << lod;
        final int tx = Math.floorDiv(wx, tileSpan);
        final int tz = Math.floorDiv(wz, tileSpan);
        final CachedTile tile = getCachedTile(lod, tx, tz);
        if (tile == null) {
            return OptionalInt.empty();
        }
        final int lx = Math.floorMod(wx, tileSpan) >> lod;
        final int lz = Math.floorMod(wz, tileSpan) >> lod;
        return OptionalInt.of(tile.baseline.biomeId[BaselineGrid.index(lx, lz)]);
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
        final int raw = tile.baseline.baseSurfaceY[idx];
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
        final int biomeId = tile.baseline.biomeId[idx];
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

    private static final class LastTileSlot {
        PredictedColumnProvider owner;
        int lod;
        int tx;
        int tz;
        CachedTile tile;
    }

    /** Per-thread 1-slot fast cache eliminating global cacheLock contention and TileCacheCoord allocs. */
    private static final ThreadLocal<LastTileSlot> THREAD_LAST_TILE =
        ThreadLocal.withInitial(LastTileSlot::new);

    private CachedTile getCachedTile(final int lod, final int tx, final int tz) {
        final LastTileSlot slot = THREAD_LAST_TILE.get();
        if (slot.owner == this && slot.lod == lod && slot.tx == tx && slot.tz == tz && slot.tile != null) {
            return slot.tile;
        }
        final TileCacheCoord key = new TileCacheCoord(lod, tx, tz);
        final CachedTile hit;
        synchronized (cacheLock) {
            hit = tileCache.get(key);
        }
        if (hit != null) {
            slot.owner = this;
            slot.lod = lod;
            slot.tx = tx;
            slot.tz = tz;
            slot.tile = hit;
        }
        return hit;
    }

    private CachedTile getOrSampleTile(final int lod, final int tx, final int tz) {
        final LastTileSlot slot = THREAD_LAST_TILE.get();
        if (slot.owner == this && slot.lod == lod && slot.tx == tx && slot.tz == tz && slot.tile != null) {
            return slot.tile;
        }
        final TileCacheCoord key = new TileCacheCoord(lod, tx, tz);
        synchronized (cacheLock) {
            final CachedTile hit = tileCache.get(key);
            if (hit != null) {
                slot.owner = this;
                slot.lod = lod;
                slot.tx = tx;
                slot.tz = tz;
                slot.tile = hit;
                return hit;
            }
        }
        final CompletableFuture<CachedTile> mine = new CompletableFuture<>();
        final CompletableFuture<CachedTile> existing = inFlight.putIfAbsent(key, mine);
        if (existing != null) {
            final CachedTile joined = existing.join();
            if (joined != null) {
                slot.owner = this;
                slot.lod = lod;
                slot.tx = tx;
                slot.tz = tz;
                slot.tile = joined;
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
            slot.owner = this;
            slot.lod = lod;
            slot.tx = tx;
            slot.tz = tz;
            slot.tile = created;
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

        @Override
        public OptionalInt cachedBiomeAt(final int wx, final int wz, final int sampleLod) {
            return PredictedColumnProvider.this.cachedBiomeAt(wx, wz, sampleLod);
        }
    }
}
