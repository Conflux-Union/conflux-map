package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link TileBenchmarkOptions} property parsing: the shipped defaults reproduce the historical
 * fixed matrix exactly, explicit overrides win, and garbage input falls back to the default
 * instead of poisoning a benchmark run with a half-parsed configuration.
 */
class TileBenchmarkOptionsTest {
    @BeforeEach
    void clearBenchmarkProperties() {
        clear();
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    private static void clear() {
        System.clearProperty("confluxmap.bench.scenario");
        System.clearProperty("confluxmap.bench.seed");
        System.clearProperty("confluxmap.bench.originX");
        System.clearProperty("confluxmap.bench.originZ");
        System.clearProperty("confluxmap.bench.lods");
        System.clearProperty("confluxmap.bench.sides");
        System.clearProperty("confluxmap.bench.rounds");
        System.clearProperty("confluxmap.bench.warmup");
        System.clearProperty("confluxmap.bench.order");
        System.clearProperty("confluxmap.bench.workers");
        System.clearProperty("confluxmap.bench.sideLoad");
    }

    @Test
    void defaultsReproduceTheHistoricalFixedMatrix() {
        assertEquals(146008555L, TileBenchmarkOptions.seed());
        assertEquals(0, TileBenchmarkOptions.originTileX());
        assertEquals(0, TileBenchmarkOptions.originTileZ());
        assertArrayEquals(new int[] {1, 2, 3, 4}, TileBenchmarkOptions.lods());
        assertArrayEquals(new int[] {1, 3, 5}, TileBenchmarkOptions.sides());
        assertEquals(3, TileBenchmarkOptions.measuredRounds());
        assertEquals(1, TileBenchmarkOptions.warmupRounds());
        assertFalse(TileBenchmarkOptions.cpuFirst(), "historical order is GPU leg first");
    }

    @Test
    void explicitOverridesWin() {
        System.setProperty("confluxmap.bench.seed", "99");
        System.setProperty("confluxmap.bench.originX", "160");
        System.setProperty("confluxmap.bench.originZ", "-128");
        System.setProperty("confluxmap.bench.lods", "2,4");
        System.setProperty("confluxmap.bench.sides", "3");
        System.setProperty("confluxmap.bench.rounds", "7");
        System.setProperty("confluxmap.bench.warmup", "3");
        System.setProperty("confluxmap.bench.order", "cpu-first");

        assertEquals(99L, TileBenchmarkOptions.seed());
        assertEquals(160, TileBenchmarkOptions.originTileX());
        assertEquals(-128, TileBenchmarkOptions.originTileZ());
        assertArrayEquals(new int[] {2, 4}, TileBenchmarkOptions.lods());
        assertArrayEquals(new int[] {3}, TileBenchmarkOptions.sides());
        assertEquals(7, TileBenchmarkOptions.measuredRounds());
        assertEquals(3, TileBenchmarkOptions.warmupRounds());
        assertTrue(TileBenchmarkOptions.cpuFirst());
    }

    @Test
    void garbageValuesFallBackToDefaults() {
        System.setProperty("confluxmap.bench.seed", "not-a-number");
        System.setProperty("confluxmap.bench.originX", "99999999999999");
        System.setProperty("confluxmap.bench.lods", "1,oops,4");
        System.setProperty("confluxmap.bench.rounds", "0");
        System.setProperty("confluxmap.bench.warmup", "-3");
        System.setProperty("confluxmap.bench.order", "sideways");

        assertEquals(146008555L, TileBenchmarkOptions.seed(), "garbage seed falls back");
        assertEquals(0, TileBenchmarkOptions.originTileX(), "out-of-range origin falls back");
        assertArrayEquals(new int[] {1, 4}, TileBenchmarkOptions.lods(), "bad entries are skipped");
        assertEquals(3, TileBenchmarkOptions.measuredRounds(), "rounds below 1 fall back");
        assertEquals(1, TileBenchmarkOptions.warmupRounds(), "negative warmup falls back");
        assertFalse(TileBenchmarkOptions.cpuFirst(), "unknown order falls back to gpu-first");
    }

    @Test
    void scenarioPresetPinsSeedAndOrigin() {
        System.setProperty("confluxmap.bench.scenario", "default");
        assertEquals(TileBenchmarkOptions.DEFAULT_SCENARIO, TileBenchmarkOptions.scenario());

        System.setProperty("confluxmap.bench.scenario", "no-such-scenario");
        assertEquals(TileBenchmarkOptions.DEFAULT_SCENARIO, TileBenchmarkOptions.scenario());
        for (final TileBenchmarkOptions.Scenario preset : TileBenchmarkOptions.SCENARIOS.values()) {
            assertTrue(preset.seed() != 0L, "every preset pins a seed");
        }
    }

    @Test
    void scenarioPresetsCoverCoastInlandAndMixed() {
        for (final String name : new String[] {"coast", "inland", "mixed"}) {
            final TileBenchmarkOptions.Scenario preset = TileBenchmarkOptions.SCENARIOS.get(name);
            assertTrue(preset != null, "preset \"" + name + "\" must exist");
            assertTrue(preset.seed() != 0L, "preset \"" + name + "\" must pin a seed");
            System.setProperty("confluxmap.bench.scenario", name);
            assertEquals(preset, TileBenchmarkOptions.scenario(), "preset \"" + name + "\" must resolve");
        }
    }

    @Test
    void explicitSeedOverridesScenario() {
        System.setProperty("confluxmap.bench.scenario", "coast");
        System.setProperty("confluxmap.bench.seed", "7");
        assertEquals(7L, TileBenchmarkOptions.seed(), "an explicit seed beats the scenario preset");
    }

    @Test
    void workersDefaultToSixAndClampToOne() {
        assertEquals(6, TileBenchmarkOptions.workers());
        System.setProperty("confluxmap.bench.workers", "0");
        assertEquals(1, TileBenchmarkOptions.workers());
        System.setProperty("confluxmap.bench.workers", "100000");
        assertEquals(64, TileBenchmarkOptions.workers());
        System.setProperty("confluxmap.bench.workers", "many");
        assertEquals(6, TileBenchmarkOptions.workers());
    }

    @Test
    void sideLoadDefaultsToZeroAndRejectsGarbage() {
        assertEquals(0, TileBenchmarkOptions.sideLoad());
        System.setProperty("confluxmap.bench.sideLoad", "-4");
        assertEquals(0, TileBenchmarkOptions.sideLoad());
        System.setProperty("confluxmap.bench.sideLoad", "6");
        assertEquals(6, TileBenchmarkOptions.sideLoad());
    }
}
