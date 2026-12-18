package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.predict.BaselineGrid;
import cn.net.rms.confluxmap.core.predict.BaselineSampler;
import cn.net.rms.confluxmap.core.predict.CorrectionStore;
import cn.net.rms.confluxmap.core.predict.FlatBaseline;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.predict.WorldPreset;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.nativepredict.McVersions;
import cn.net.rms.confluxmap.nativepredict.NativeLib;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The scheduler's cheap channel: {@link TileScheduler#request} consults {@link
 * TileSource#cheapFor} on the calling thread (the render thread, via every setDemand /
 * demandTiles / markStale) for every node that still needs work, so the probe must answer
 * "would a composition of this node be served by a cache plane?" without paying for the
 * composition - no grid reconstruction, no shading, no masking, no pixel arrays.
 *
 * <p>The honest observable is the mask instance: {@link RealCoverageMask} is final, but its
 * constructor takes the {@code currentWorld} supplier, and that supplier is read exactly once
 * per {@code maskPredictedPixels} call - after argument validation, before any session check -
 * so counting the supplier's invocations counts the masking calls this source makes. On the
 * cached path masking runs strictly after shading within the same materialisation block, so a
 * probe that leaves the count untouched has run neither.
 */
class PredictedTileSourceCheapChannelTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final WorldIdentity WORLD = WorldIdentity.singleplayer("cheap-channel-test");

    /**
     * A deterministic land sampler: uniform biome 11 at height 70, so every seeded tile
     * composes identically and a sampled baseline hit reproduces the fresh pixels bit-exactly.
     */
    private static final class FlatFakeSampler implements BaselineSampler {
        @Override
        public boolean biomes(
            final int scale, final int x, final int z, final int w, final int h, final int[] out
        ) {
            Arrays.fill(out, 0, w * h, 11);
            return true;
        }

        @Override
        public boolean heights(final int x4, final int z4, final int w, final int h, final int[] outY) {
            Arrays.fill(outY, 0, w * h, 70);
            return true;
        }

        @Override
        public boolean surfaceColumns(
            final int blockX,
            final int blockZ,
            final int w,
            final int h,
            final int stride,
            final int[] outSolidY,
            final int[] outFluidY,
            final int[] outSurfaceY,
            final int[] outFlags
        ) {
            for (int i = 0; i < w * h; i++) {
                outSolidY[i] = 70;
                outFluidY[i] = BaselineGrid.NO_FLUID;
                outSurfaceY[i] = 70;
                outFlags[i] = 0;
            }
            return true;
        }

        @Override
        public boolean endHeights(final int x4, final int z4, final int w, final int h, final int[] outY) {
            Arrays.fill(outY, 0, w * h, 70);
            return true;
        }
    }

    /** One source wired the way the facade wires it, with the counters the assertions read. */
    private static final class Harness implements AutoCloseable {
        final SessionGuard sessionGuard = new SessionGuard();
        final PredictionState state = new PredictionState();
        final MapExecutors executors = new MapExecutors(2);
        final AtomicInteger maskingCalls = new AtomicInteger();
        final AtomicInteger samplerCreations = new AtomicInteger();
        final AtomicInteger settledCalls = new AtomicInteger();
        final AtomicReference<PredictedTileSource.Composition> lastSettled = new AtomicReference<>();
        /** When set, compositions sample through it instead of the flat fake. */
        volatile BaselineSampler samplerOverride;
        final PredictedTileSource source;

        private Harness(final boolean seeded) {
            if (seeded) {
                // A seeded default generator: the precheck gates need the native predictor to
                // call the tile predictable, while the sampling itself runs on the fake below.
                state.setPresets(WorldPreset.DEFAULT, WorldPreset.DEFAULT);
                state.setSeed(146008555L, McVersions.toCubiomes("1.17").orElseThrow());
            } else {
                state.setPresets(WorldPreset.FLAT, WorldPreset.DEFAULT);
                state.setFlatBaseline(new FlatBaseline(1, 63, SurfaceKind.LAND.ordinal(), 11, 0));
            }
            final RealCoverageMask mask = new RealCoverageMask(() -> {
                maskingCalls.incrementAndGet();
                return null;
            });
            source = new PredictedTileSource(
                sessionGuard, state, executors, () -> 1_000L, mask,
                new PredictedTileSource.Host() {
                    @Override
                    public void markDirty(final TileKey key) {
                    }

                    @Override
                    public void markBiomeDirtyIfRequested(final TileKey key) {
                    }

                    @Override
                    public long reloadGeneration() {
                        return 0L;
                    }

                    @Override
                    public void compositionStarted(final TileKey key) {
                    }

                    @Override
                    public void compositionSettled(
                        final TileKey key,
                        final PredictedTileSource.Composition composition,
                        final long composeNanos
                    ) {
                        settledCalls.incrementAndGet();
                        lastSettled.set(composition);
                    }
                },
                () -> {
                    samplerCreations.incrementAndGet();
                    final BaselineSampler override = samplerOverride;
                    return override != null
                        ? (mcVersion, seed, nativeDim, flags) -> override
                        : (mcVersion, seed, nativeDim, flags) -> new FlatFakeSampler();
                },
                () -> null
            );
            source.bindDaylightModel(new DaylightModel());
            sessionGuard.begin(WORLD, DIM);
        }

        @Override
        public void close() {
            executors.shutdown(2000L);
        }
    }

    @Test
    void emptyCorrectionLookupsDoNotAllocateTilePlanes(@TempDir final Path tempDir) {
        try (Harness harness = new Harness(false)) {
            final CorrectionStore store = new CorrectionStore(tempDir);
            store.setNamespace(WORLD);
            harness.source.bindCorrectionStore(store);
            final TileNode[] nodes = new TileNode[32];
            for (int x = 0; x < nodes.length; x++) {
                nodes[x] = new TileNode(new TileKey(WORLD, DIM, "surface!pred", 4, x, 0));
            }
            for (int x = -4; x < 0; x++) {
                harness.source.cheapFor(new TileNode(new TileKey(WORLD, DIM, "surface!pred", 4, x, 0)));
            }
            final ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
            final boolean measure = bean != null && bean.isThreadAllocatedMemorySupported()
                && bean.isThreadAllocatedMemoryEnabled();
            final long threadId = Thread.currentThread().getId();
            for (int pass = 0; pass < 2; pass++) {
                final long before = measure ? bean.getThreadAllocatedBytes(threadId) : 0L;
                for (final TileNode node : nodes) {
                    assertFalse(harness.source.cheapFor(node));
                }
                if (measure) {
                    final long allocated = bean.getThreadAllocatedBytes(threadId) - before;
                    assertTrue(allocated < 4L * 1024 * 1024, "32 misses allocated " + allocated + " bytes");
                }
                for (int x = 0; x < nodes.length; x++) {
                    assertNull(store.loadedCoverage(WORLD, DIM, 4, x, 0), "empty tile at x=" + x);
                }
            }
        }
    }

    /** The TileUpdate equality the record cannot do itself: pixel planes by value. */
    private static void assertSameTileUpdate(final TileUpdate expected, final TileUpdate actual) {
        assertEquals(expected.key(), actual.key());
        assertArrayEquals(expected.argbPixels(), actual.argbPixels(), "pixel planes must match");
        assertEquals(expected.changed(), actual.changed());
        assertEquals(expected.payloadBounds(), actual.payloadBounds());
        if (expected.relight() == null) {
            assertEquals(null, actual.relight());
            return;
        }
        assertNotNull(actual.relight());
        assertEquals(expected.relight().composedDaylight(), actual.relight().composedDaylight());
        assertEquals(expected.relight().composedGamma(), actual.relight().composedGamma());
        assertEquals(expected.relight().style(), actual.relight().style());
        assertArrayEquals(expected.relight().lightLevels(), actual.relight().lightLevels());
    }

    @Test
    void cheapProbeOnADerivedServedNodeReportsTrueWithoutMasking() {
        try (Harness harness = new Harness(false)) {
            final TileKey key = new TileKey(WORLD, DIM, "surface!pred", 0, 3, 4);
            final TileNode node = new TileNode(key);
            final TileUpdate fresh = harness.source.compose(node);
            assertEquals(1, harness.maskingCalls.get(),
                "the fresh composition masks exactly once");
            assertNotEquals(Argb.TRANSPARENT, fresh.argbPixels()[8 * 256 + 8],
                "the superflat land tile must carry prediction, not holes");

            assertTrue(harness.source.cheapFor(node),
                "a node whose last composition sits in the mip plane is a cheap-channel hit");
            assertEquals(1, harness.maskingCalls.get(),
                "the cheap probe must not run the cached path's shade, mask and light block");

            final TileUpdate recomposed = harness.source.compose(node);
            assertEquals(2, harness.maskingCalls.get(),
                "the composition after the probe masks exactly once more");
            assertSameTileUpdate(fresh, recomposed);
            assertEquals(0, harness.samplerCreations.get(),
                "the superflat fixture never samples: neither probe nor composition may create one");
        }
    }

    @Test
    void cheapProbeOnABaselineServedNodeReportsTrue() {
        Assumptions.assumeTrue(NativeLib.initForTests(),
            "native prediction library unavailable on this platform");
        try (Harness harness = new Harness(true)) {
            final TileKey key = new TileKey(WORLD, DIM, "surface!pred", 0, 0, 0);
            final TileNode node = new TileNode(key);
            final TileUpdate fresh = harness.source.compose(node);
            assertEquals(1, harness.samplerCreations.get(),
                "the fresh composition samples once through the injected factory");
            assertEquals(1, harness.maskingCalls.get());

            assertTrue(harness.source.cheapFor(node), "the exact mip entry serves the probe");
            assertEquals(1, harness.maskingCalls.get(), "the mip probe must not mask");

            // Drop the tile's own composition: only the directly sampled baseline plane can
            // serve the node now - the inputs nothing but the sampler could produce.
            harness.source.invalidateCachedTile(key);
            assertFalse(harness.source.planarCacheCovers(key),
                "the mip plane must really be empty for this tile");

            assertTrue(harness.source.cheapFor(node),
                "a node whose sampled baseline sits in the baseline plane is a cheap-channel hit");
            assertEquals(1, harness.maskingCalls.get(), "the baseline probe must not mask either");

            final TileUpdate served = harness.source.compose(node);
            assertEquals(1, harness.samplerCreations.get(),
                "a baseline hit serves the sampled inputs without paying the sampler again");
            assertSameTileUpdate(fresh, served);
        }
    }

    @Test
    void cheapProbeOnANodeThatNeedsSamplingReportsFalseAndSamplesNothing() {
        Assumptions.assumeTrue(NativeLib.initForTests(),
            "native prediction library unavailable on this platform");
        try (Harness harness = new Harness(true)) {
            final TileNode node = new TileNode(new TileKey(WORLD, DIM, "surface!pred", 0, 9, 9));
            assertFalse(harness.source.cheapFor(node),
                "a node with no cache plane behind it needs the sampling path");
            assertEquals(0, harness.samplerCreations.get(),
                "the probe itself must never sample");

            assertNotNull(harness.source.compose(node), "the real composition still composes");
            assertEquals(1, harness.samplerCreations.get(),
                "the real composition samples exactly once");
        }
    }

    /**
     * A fault inside a native sampling call settles the tile as abandoned instead of escaping
     * the worker: {@code compose} returns null, throws nothing, and the host sees exactly one
     * settled callback carrying a null composition.
     */
    @Test
    void aFaultingCompositionSettlesAsAbandonedWithoutThrowing() {
        Assumptions.assumeTrue(NativeLib.initForTests(),
            "native prediction library unavailable on this platform");
        try (Harness harness = new Harness(true)) {
            // Every entry the sampling path can reach throws: the first call must already be
            // the fault, whichever branch the LOD takes.
            final String fault = "native sampling fault";
            harness.samplerOverride = new BaselineSampler() {
                @Override
                public boolean biomes(final int scale, final int x, final int z, final int w, final int h, final int[] out) {
                    throw new IllegalStateException(fault);
                }

                @Override
                public boolean heights(final int x4, final int z4, final int w, final int h, final int[] outY) {
                    throw new IllegalStateException(fault);
                }

                @Override
                public boolean overviewHeights(
                    final int blockX, final int blockZ, final int w, final int h, final int stride, final int[] out
                ) {
                    throw new IllegalStateException(fault);
                }

                @Override
                public boolean overviewHeightsCoarse(
                    final int blockX, final int blockZ, final int w, final int h, final int stride, final int[] out
                ) {
                    throw new IllegalStateException(fault);
                }

                @Override
                public boolean overviewHeightsSparse(final int[] blockX, final int[] blockZ, final int n, final int[] out) {
                    throw new IllegalStateException(fault);
                }

                @Override
                public boolean surfaceColumns(
                    final int blockX,
                    final int blockZ,
                    final int w,
                    final int h,
                    final int stride,
                    final int[] outSolidY,
                    final int[] outFluidY,
                    final int[] outSurfaceY,
                    final int[] outFlags
                ) {
                    throw new IllegalStateException(fault);
                }

                @Override
                public boolean surfaceBiomes(
                    final int blockX, final int blockZ, final int w, final int h, final int stride,
                    final int[] terrainY, final int[] outBiomeIds
                ) {
                    throw new IllegalStateException(fault);
                }

                @Override
                public boolean surfaceBiomesSparse(
                    final int[] cellX, final int[] cellZ, final int edge, final int stride,
                    final int[] terrainYPacked, final int n, final int[] outBiomeIdsPacked
                ) {
                    throw new IllegalStateException(fault);
                }

                @Override
                public boolean endHeights(final int x4, final int z4, final int w, final int h, final int[] outY) {
                    throw new IllegalStateException(fault);
                }
            };
            final TileNode node = new TileNode(new TileKey(WORLD, DIM, "surface!pred", 0, 1, 1));

            final TileUpdate result = harness.source.compose(node);

            assertNull(result, "a faulting composition must settle as abandoned, not throw");
            assertEquals(1, harness.settledCalls.get(),
                "compositionSettled must run exactly once for the faulting tile");
            assertNull(harness.lastSettled.get(),
                "the settled composition must be null: the host must see the tile as abandoned");
        }
    }
}
