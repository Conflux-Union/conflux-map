package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.predict.BaselineSampler;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.pyramid.TileUploadBus;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.Arrays;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 2.5D cursor biome fallback: cached oblique prediction only, honoring every renderer gate. */
final class ObliqueTileServiceBiomeTest {
    private static final WorldIdentity WORLD = new WorldIdentity("local", "oblique-biome-test");

    @Test
    void mapsObliqueLodToPredictedSampleLod() {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = true;
        config.obliqueShowPrediction = true;
        try {
            worlds.switchSession(new SessionGuard.Session(100L, WORLD, DimensionId.OVERWORLD));
            final ObliqueTileService oblique = service(worlds, executors, config, new PredictionState());
            oblique.setOverridePredictedSourceForTest(new CompositeColumnView.PredictedSource() {
                @Override
                public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                    return CompositeColumnView.K1Column.UNKNOWN;
                }

                @Override
                public OptionalInt cachedBiomeAt(final int wx, final int wz, final int sampleLod) {
                    return OptionalInt.of(100 + sampleLod);
                }
            });

            final int[] expectedSampleLods = {0, 0, 1, 2, 3, 4, 4};
            for (int obliqueLod = 0; obliqueLod < expectedSampleLods.length; obliqueLod++) {
                assertEquals(
                    OptionalInt.of(100 + expectedSampleLods[obliqueLod]),
                    oblique.predictedBiomeAt(MapLayer.SURFACE, obliqueLod, 12, -34),
                    "oblique LOD " + obliqueLod
                );
            }
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void fallsBackToCoarserCachedTileWhenExactLodIsMissing() {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = true;
        config.obliqueShowPrediction = true;
        try {
            worlds.switchSession(new SessionGuard.Session(101L, WORLD, DimensionId.OVERWORLD));
            final ObliqueTileService oblique = service(worlds, executors, config, new PredictionState());
            oblique.setOverridePredictedSourceForTest(new CompositeColumnView.PredictedSource() {
                @Override
                public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                    return CompositeColumnView.K1Column.UNKNOWN;
                }

                @Override
                public OptionalInt cachedBiomeAt(final int wx, final int wz, final int sampleLod) {
                    return sampleLod < 2 ? OptionalInt.empty() : OptionalInt.of(200 + sampleLod);
                }
            });

            assertEquals(
                OptionalInt.of(202),
                oblique.predictedBiomeAt(MapLayer.SURFACE, 1, 0, 0)
            );
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void noCurrentWorldReturnsEmptyWithoutResolvingPrediction() {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        try {
            final ObliqueTileService oblique = service(worlds, executors, config, new PredictionState());
            oblique.setOverridePredictedSourceForTest(new CompositeColumnView.PredictedSource() {
                @Override
                public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                    return CompositeColumnView.K1Column.UNKNOWN;
                }

                @Override
                public OptionalInt cachedBiomeAt(final int wx, final int wz, final int sampleLod) {
                    return OptionalInt.of(42);
                }
            });

            assertTrue(oblique.predictedBiomeAt(MapLayer.SURFACE, 0, 0, 0).isEmpty());
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void unseededOrUnsupportedLayerReturnsEmptyWithoutConstructingSampler() {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = true;
        config.obliqueShowPrediction = true;
        final AtomicInteger samplerConstructions = new AtomicInteger();
        try {
            worlds.switchSession(new SessionGuard.Session(102L, WORLD, DimensionId.OVERWORLD));
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, new TileUploadBus(), new ViewportPinRegistry(),
                () -> null, new PredictionState(), executors.side(),
                (mcVersion, seed, nativeDim, flags) -> {
                    samplerConstructions.incrementAndGet();
                    return neverCalledSampler();
                },
                () -> true
            );

            assertTrue(
                oblique.predictedBiomeAt(MapLayer.SURFACE, 0, 0, 0).isEmpty(),
                "unseeded prediction has no cached biome"
            );
            assertTrue(
                oblique.predictedBiomeAt(MapLayer.NETHER_CEILING, 0, 0, 0).isEmpty(),
                "the oblique renderer never predicts Nether planes"
            );
            assertEquals(0, samplerConstructions.get());
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void respectsPredictionObliqueServerAndLayerGates() {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = true;
        config.obliqueShowPrediction = true;
        final AtomicBoolean serverAllows = new AtomicBoolean(true);
        try {
            worlds.switchSession(new SessionGuard.Session(103L, WORLD, DimensionId.OVERWORLD));
            final ObliqueTileService oblique = new ObliqueTileService(
                worlds, executors, config, new TileUploadBus(), new ViewportPinRegistry(),
                () -> null, new PredictionState(), serverAllows::get
            );
            oblique.setOverridePredictedSourceForTest(new CompositeColumnView.PredictedSource() {
                @Override
                public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                    return CompositeColumnView.K1Column.UNKNOWN;
                }

                @Override
                public OptionalInt cachedBiomeAt(final int wx, final int wz, final int sampleLod) {
                    return OptionalInt.of(42);
                }
            });

            assertEquals(OptionalInt.of(42), oblique.predictedBiomeAt(MapLayer.SURFACE, 0, 0, 0));

            config.obliqueShowPrediction = false;
            assertTrue(oblique.predictedBiomeAt(MapLayer.SURFACE, 0, 0, 0).isEmpty());
            config.obliqueShowPrediction = true;

            config.predictionEnabled = false;
            assertTrue(oblique.predictedBiomeAt(MapLayer.SURFACE, 0, 0, 0).isEmpty());
            config.predictionEnabled = true;

            serverAllows.set(false);
            assertTrue(oblique.predictedBiomeAt(MapLayer.SURFACE, 0, 0, 0).isEmpty());
            serverAllows.set(true);

            assertTrue(oblique.predictedBiomeAt(MapLayer.NETHER_CEILING, 0, 0, 0).isEmpty());
            assertTrue(oblique.predictedBiomeAt(MapLayer.CAVE_AUTO, 0, 0, 0).isEmpty());
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void readsCachedBiomeFromTheObliquePredictedProvider() {
        final MapWorldService worlds = new MapWorldService();
        final MapExecutors executors = new MapExecutors(2);
        final ConfluxConfig config = new ConfluxConfig();
        config.predictionEnabled = true;
        config.obliqueShowPrediction = true;
        final AtomicInteger biomeQueries = new AtomicInteger();
        try {
            worlds.switchSession(new SessionGuard.Session(104L, WORLD, DimensionId.END));
            final ObliqueTileService oblique = service(worlds, executors, config, new PredictionState());
            final PredictedColumnProvider provider =
                new PredictedColumnProvider(endSampler(biomeQueries), 42L, null, true);
            oblique.setOverridePredictedSourceForTest(provider);

            assertTrue(
                oblique.predictedBiomeAt(MapLayer.END_SURFACE, 2, 300, 5).isEmpty(),
                "no cached tile before the rasterizer samples one"
            );

            provider.sampleColumn(300, 5, 1);
            assertEquals(
                OptionalInt.of(biomeAt(300, 4)),
                oblique.predictedBiomeAt(MapLayer.END_SURFACE, 2, 300, 5)
            );
        } finally {
            executors.shutdown(5000);
        }
    }

    private static ObliqueTileService service(
        final MapWorldService worlds,
        final MapExecutors executors,
        final ConfluxConfig config,
        final PredictionState state
    ) {
        return new ObliqueTileService(
            worlds, executors, config, new TileUploadBus(), new ViewportPinRegistry(),
            () -> null, state, () -> true
        );
    }

    private static BaselineSampler neverCalledSampler() {
        return new BaselineSampler() {
            @Override
            public boolean biomes(
                final int scale, final int x, final int z, final int w, final int h, final int[] out
            ) {
                throw new AssertionError("biome sampling must not run during a cursor lookup");
            }

            @Override
            public boolean heights(
                final int x4, final int z4, final int w, final int h, final int[] outY
            ) {
                throw new AssertionError("height sampling must not run during a cursor lookup");
            }

            @Override
            public boolean endHeights(
                final int x4, final int z4, final int w, final int h, final int[] outY
            ) {
                throw new AssertionError("height sampling must not run during a cursor lookup");
            }
        };
    }

    private static BaselineSampler endSampler(final AtomicInteger biomeQueries) {
        return new BaselineSampler() {
            @Override
            public boolean biomes(
                final int scale, final int x, final int z, final int w, final int h, final int[] out
            ) {
                biomeQueries.incrementAndGet();
                for (int zz = 0; zz < h; zz++) {
                    for (int xx = 0; xx < w; xx++) {
                        out[zz * w + xx] = biomeAt((x + xx) * scale, (z + zz) * scale);
                    }
                }
                return true;
            }

            @Override
            public boolean heights(
                final int x4, final int z4, final int w, final int h, final int[] outY
            ) {
                Arrays.fill(outY, 64);
                return true;
            }

            @Override
            public boolean endHeights(
                final int x4, final int z4, final int w, final int h, final int[] outY
            ) {
                Arrays.fill(outY, 64);
                return true;
            }
        };
    }

    private static int biomeAt(final int blockX, final int blockZ) {
        final int[] ids = {1, 4, 21, 30, 35, 37};
        return ids[Math.floorMod(Math.floorDiv(blockX, 16) + Math.floorDiv(blockZ, 16), ids.length)];
    }
}
