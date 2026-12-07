package cn.net.rms.confluxmap.nativepredict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pins the backend-to-engine-mode mapping and that configuration is safe before the library
 * exists (the mode push itself is exercised end to end by the OFF-mode golden test in
 * {@link CubiomesNativeTest}). Pure mappings over values, so no native state and no latch
 * ordering across tests is involved.
 */
class GpuBackendTest {
    @Test
    void engineModeMapsCpuToOffAndOthersToAuto() {
        assertEquals(CubiomesNative.GPU_MODE_OFF, GpuBackend.engineMode(PredictionBackend.CPU));
        assertEquals(CubiomesNative.GPU_MODE_AUTO, GpuBackend.engineMode(PredictionBackend.GPU));
        assertEquals(CubiomesNative.GPU_MODE_AUTO, GpuBackend.engineMode(PredictionBackend.AUTO),
            "AUTO keeps the engine's auto mode; only the winner choice differs (resolved later)");
    }

    @Test
    void configureAcceptsBothBackendsWithoutALoadedLibrary() {
        // No native assumption here: pre-load configuration only stores the choice and is
        // replayed by NativeLib's success hook.
        GpuBackend.configure(PredictionBackend.CPU);
        GpuBackend.configure(PredictionBackend.GPU);
    }

    @Test
    void warmupEligibilityRequiresGpuSideBackendAndLoadedLibrary() {
        assertTrue(GpuBackend.warmupEligible(PredictionBackend.GPU, true),
            "the GPU backend on a loaded library must start the warmup");
        assertTrue(GpuBackend.warmupEligible(PredictionBackend.AUTO, true),
            "AUTO needs the warmup too: the benchmark's GPU leg waits on the build");
        assertFalse(GpuBackend.warmupEligible(PredictionBackend.CPU, true),
            "a CPU backend must not warm the engine");
        assertFalse(GpuBackend.warmupEligible(PredictionBackend.GPU, false),
            "without the native library there is nothing to warm");
    }
}
