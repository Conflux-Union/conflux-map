package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.nativepredict.McVersions;
import cn.net.rms.confluxmap.nativepredict.NativeLib;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The engine's metrics readback ({@link GpuBackend#metrics}): the event timers must agree
 * with the queue's profiling state, and the capability latch must survive repeated probes.
 * Skips where the native library cannot load, where the engine does not serve stages, or
 * where the library predates the metrics export. The engine is process-global, so the
 * timer assertion runs on a before/after delta around exactly one dispatch.
 */
class GpuMetricsTest {
    /** Same fixed seed {@code PredictionNativeIntegrationTest} uses. */
    private static final long SEED = 146008555L;

    // Slot layout mirror of the GPU_METRICS_* defines in native/cubiomes/gpu.h.
    private static final int SLOT_PROFILING = 0;
    private static final int SLOT_H2D_NANOS = 9;
    private static final int SLOT_KERNEL_NANOS = 10;
    private static final int SLOT_D2H_NANOS = 11;
    private static final int SLOT_QUEUE_DELAY_NANOS = 12;
    private static final int SLOT_COUNT = 68;

    private NativeBaselineSampler sampler;

    @BeforeEach
    void requireNativeServingGpu() {
        Assumptions.assumeTrue(NativeLib.initForTests(), "native prediction library unavailable on this platform");
        sampler = new NativeBaselineSampler(
            McVersions.toCubiomes("1.21.4").orElseThrow(), SEED, PredictionDimensions.OVERWORLD, 0
        );
        // The timers only move on an engine-served dispatch, so a CPU-fallback machine
        // (no OpenCL device, mode off) has nothing to observe - skip the same way a
        // missing library skips.
        final long before = sampler.gpuStageStats();
        assertTrue(sampler.overviewHeightsCoarse(0, 0, 130, 130, 4, new int[130 * 130]),
            "probe tile must sample");
        Assumptions.assumeTrue((sampler.gpuStageStats() - before) >>> 32 > 0,
            "engine is not serving stages on a GPU; the timer assertion is unobservable");
    }

    @Test
    void metricsTimersMatchProfilingFlag() {
        final long[] before = GpuBackend.metrics();
        Assumptions.assumeTrue(before != null, "metrics export unavailable on this library");
        assertTrue(sampler.overviewHeightsCoarse(0, 0, 130, 130, 4, new int[130 * 130]),
            "per-tile dispatch failed");

        final long[] after = GpuBackend.metrics();
        // Slot 0 reports the live queue state, the four event timers accumulate only under
        // it: profiling on with a timestamp-dropping driver stack degrades the timers back
        // to zero instead of reporting garbage, so only the biconditional is invariant.
        final boolean profiling = after[SLOT_PROFILING] == 1L;
        final long timerNanos = delta(after, before, SLOT_H2D_NANOS) + delta(after, before, SLOT_KERNEL_NANOS)
            + delta(after, before, SLOT_D2H_NANOS) + delta(after, before, SLOT_QUEUE_DELAY_NANOS);
        assertEquals(profiling, timerNanos > 0L,
            "event timers must be positive exactly when the queue really profiles events");
    }

    @Test
    void metricsCapabilityLatchSurvives() {
        final long[] first = GpuBackend.metrics();
        final long[] second = GpuBackend.metrics();
        if (first == null) {
            // An older library latches the export off; the latch must hold, not flip back.
            assertNull(second, "a latched-off metrics export must stay off");
            return;
        }
        assertEquals(SLOT_COUNT, first.length, "snapshot slot count");
        assertEquals(SLOT_COUNT, second.length, "snapshot slot count");
        assertTrue(GpuBackend.metricsAvailable(), "metricsAvailable after a successful read");
    }

    private static long delta(final long[] after, final long[] before, final int slot) {
        return after[slot] - before[slot];
    }
}
