package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.predict.BaselineSampler;
import java.util.Arrays;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Cached biome reads for the 2.5D cursor readout: the provider must answer from already sampled
 * tiles only, never triggering native sampling on the render thread.
 */
final class PredictedColumnProviderBiomeTest {
    @Test
    void cachedBiomeAtNeverSamplesAndReportsOnlyCachedTiles() {
        final AtomicInteger biomeQueries = new AtomicInteger();
        final PredictedColumnProvider provider =
            new PredictedColumnProvider(endSampler(biomeQueries), 123L, null, true);

        assertTrue(provider.cachedBiomeAt(0, 0, 0).isEmpty());
        assertTrue(provider.cachedBiomeAtOrCoarser(0, 0, 0).isEmpty());
        assertEquals(0, biomeQueries.get(), "cache lookups must not trigger native sampling");

        provider.sampleColumn(17, -3, 0);
        assertTrue(biomeQueries.get() > 0);
        assertEquals(OptionalInt.of(biomeAt(17, -3)), provider.cachedBiomeAt(17, -3, 0));

        final int queriesBeforeMiss = biomeQueries.get();
        assertTrue(provider.cachedBiomeAt(300, -3, 0).isEmpty());
        assertEquals(queriesBeforeMiss, biomeQueries.get(), "a cache miss must not sample");
    }

    @Test
    void cachedBiomeAtMapsEachSampleLodAndCoordinateIncludingNegativeTiles() {
        final AtomicInteger biomeQueries = new AtomicInteger();
        final PredictedColumnProvider provider =
            new PredictedColumnProvider(endSampler(biomeQueries), 123L, null, true);

        provider.sampleColumn(-300, 5, 1);

        assertEquals(OptionalInt.of(biomeAt(-300, 4)), provider.cachedBiomeAt(-300, 5, 1));
        assertTrue(
            provider.cachedBiomeAt(-300, 5, 0).isEmpty(),
            "exact sample-LOD lookup must not borrow a coarser tile"
        );
        assertEquals(
            OptionalInt.of(biomeAt(-300, 4)),
            provider.cachedBiomeAtOrCoarser(-300, 5, 0),
            "coarser cached tiles stand in while the exact LOD tile is absent"
        );

        final int queriesBeforeClamp = biomeQueries.get();
        assertTrue(provider.cachedBiomeAt(300, 5, 99).isEmpty());
        assertTrue(provider.cachedBiomeAt(300, 5, -5).isEmpty());
        assertEquals(queriesBeforeClamp, biomeQueries.get());
    }

    @Test
    void cacheOnlyViewExposesCachedBiomesWithoutSampling() {
        final AtomicInteger biomeQueries = new AtomicInteger();
        final PredictedColumnProvider provider =
            new PredictedColumnProvider(endSampler(biomeQueries), 123L, null, true);
        final CompositeColumnView.PredictedSource cacheOnly = provider.cacheOnlyView();

        assertTrue(cacheOnly.cachedBiomeAt(0, 0, 0).isEmpty());
        assertEquals(0, biomeQueries.get());

        provider.sampleColumn(0, 0, 0);
        assertEquals(OptionalInt.of(biomeAt(0, 0)), cacheOnly.cachedBiomeAt(0, 0, 0));
        assertEquals(OptionalInt.of(biomeAt(123, 45)), cacheOnly.cachedBiomeAt(123, 45, 0));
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
