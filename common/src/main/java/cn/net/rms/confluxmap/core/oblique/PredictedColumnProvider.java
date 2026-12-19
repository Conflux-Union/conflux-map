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
import cn.net.rms.confluxmap.core.util.ChunkKeys;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bridges ConfluxMap's real cubiomes prediction pipeline
 * ({@link LodSampling} -> {@link BaselineDeriver} -> {@link CanopyStylizer} -> {@link PredictionPalette})
 * into {@link CompositeColumnView.PredictedSource} (Section 4).
 *
 * <p>Caches 256x256 LOD0 predicted tiles in memory (never written to {@code .cfr} v8 disk) and
 * supplies terrain height, two-layer translucent water (surface + seafloor depth), and stylized
 * forest canopy directly to the 2.5D rasterizer and 5-slot shadow ray stepper.
 */
public final class PredictedColumnProvider implements CompositeColumnView.PredictedSource {
    private static final int SEAFLOOR_BASE = 0xFFC2A876;
    private static final int DIRT_SIDE = 0xFF866043;
    private static final int STONE_SIDE = 0xFF7D7D7D;
    private static final int SAND_SIDE = 0xFFD9CE9A;
    private static final int SNOW_SIDE = 0xFFDDE8EE;
    private static final int LOG_SIDE = 0xFF6B5133;

    private static final class CachedTile {
        final BaselineGrid baseline;
        final DerivedGrid derived;
        final short[] solidTopY;
        final short[] surfaceTopY;
        final int maxSolidY;

        CachedTile(final BaselineGrid baseline, final DerivedGrid derived) {
            this.baseline = baseline;
            this.derived = derived;
            final short[] topY = new short[BaselineGrid.SIZE * BaselineGrid.SIZE];
            final short[] surfY = new short[BaselineGrid.SIZE * BaselineGrid.SIZE];
            int maxY = Integer.MIN_VALUE;
            for (int i = 0; i < topY.length; i++) {
                final SurfaceKind kind = SurfaceKind.byOrdinal(derived.kind[i]);
                if (kind == SurfaceKind.UNKNOWN || kind == SurfaceKind.VOID) {
                    topY[i] = Short.MIN_VALUE;
                    surfY[i] = Short.MIN_VALUE;
                } else {
                    final int sy = derived.surfaceY[i];
                    final int solid = kind == SurfaceKind.WATER
                        ? (sy - Math.max(1, derived.fluidDepth[i]))
                        : sy;
                    topY[i] = (short) solid;
                    surfY[i] = (short) sy;
                    if (solid > maxY) {
                        maxY = solid;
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
    private final Map<Long, CachedTile> tileCache = new ConcurrentHashMap<>();
    private final ThreadLocal<CachedTileRef> lastTileRef = ThreadLocal.withInitial(CachedTileRef::new);

    private static final class CachedTileRef {
        long key = Long.MIN_VALUE;
        CachedTile tile;
    }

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

    @Override
    public int defaultMinY() {
        return 0;
    }

    @Override
    public int defaultMaxY() {
        return 255;
    }

    public int cachedTileCount() {
        return tileCache.size();
    }

    /**
     * Uncorrected raw baseline surface height for Section 6 Terrain Modification Diff mode
     * (compares observed {@code surfaceY} against raw cubiomes {@link BaselineGrid}).
     * Returns {@link Integer#MIN_VALUE} when unavailable or void.
     */
    public int sampleRawBaselineSurfaceY(final int wx, final int wz) {
        final int tx = Math.floorDiv(wx, 256);
        final int tz = Math.floorDiv(wz, 256);
        final CachedTile tile = getOrSampleTile(tx, tz);
        if (tile == null) {
            return Integer.MIN_VALUE;
        }
        final int idx = BaselineGrid.index(Math.floorMod(wx, 256), Math.floorMod(wz, 256));
        final int raw = tile.baseline.baseSurfaceY[idx];
        return raw == BaselineGrid.NO_SURFACE ? Integer.MIN_VALUE : raw;
    }

    @Override
    public int sampleSolidTopY(final int wx, final int wz) {
        final int tx = Math.floorDiv(wx, 256);
        final int tz = Math.floorDiv(wz, 256);
        final CachedTile tile = getOrSampleTile(tx, tz);
        if (tile == null) {
            return Integer.MIN_VALUE;
        }
        final int idx = BaselineGrid.index(Math.floorMod(wx, 256), Math.floorMod(wz, 256));
        final short y = tile.solidTopY[idx];
        return y == Short.MIN_VALUE ? Integer.MIN_VALUE : y;
    }

    @Override
    public short[] regionSolidTopY(final int regionX, final int regionZ) {
        final CachedTile tile = getOrSampleTile(regionX, regionZ);
        return tile != null ? tile.solidTopY : null;
    }

    @Override
    public short[] regionSurfaceY(final int regionX, final int regionZ) {
        final CachedTile tile = getOrSampleTile(regionX, regionZ);
        return tile != null ? tile.surfaceTopY : null;
    }

    @Override
    public int regionMaxSolidY(final int regionX, final int regionZ) {
        final CachedTile tile = getOrSampleTile(regionX, regionZ);
        return tile != null ? tile.maxSolidY : defaultMaxY();
    }

    @Override
    public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
        final int tx = Math.floorDiv(wx, 256);
        final int tz = Math.floorDiv(wz, 256);
        final CachedTile tile = getOrSampleTile(tx, tz);
        if (tile == null) {
            return CompositeColumnView.K1Column.UNKNOWN;
        }
        final int lx = Math.floorMod(wx, 256);
        final int lz = Math.floorMod(wz, 256);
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
                // Canopy side uses slightly deeper foliage color for rich volumetric tree crowns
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

    private CachedTile getOrSampleTile(final int tx, final int tz) {
        final long key = ChunkKeys.pack(tx, tz);
        final CachedTileRef local = lastTileRef.get();
        if (key == local.key && local.tile != null) {
            return local.tile;
        }
        CachedTile tile = tileCache.get(key);
        if (tile == null) {
            final int originX = tx * 256;
            final int originZ = tz * 256;
            final BaselineGrid grid = LodSampling.sample(sampler, end, 0, originX, originZ);
            if (grid == null) {
                return null;
            }
            final DerivedGrid derived = BaselineDeriver.derive(grid);
            CanopyStylizer.apply(derived, grid, seed, 0, originX, originZ);
            final CachedTile created = new CachedTile(grid, derived);
            if (tileCache.size() >= 64) {
                tileCache.clear();
            }
            final CachedTile prev = tileCache.putIfAbsent(key, created);
            tile = prev != null ? prev : created;
        }
        local.key = key;
        local.tile = tile;
        return tile;
    }
}
