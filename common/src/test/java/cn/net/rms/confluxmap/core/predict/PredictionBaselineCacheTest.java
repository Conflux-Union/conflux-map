package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class PredictionBaselineCacheTest {
    @Test
    void baselineIdentityIncludesSeedPresetReloadAndNetherHeight() {
        final PredictionBaselineCache cache = new PredictionBaselineCache(
            16L * PredictionBaselineCache.SAMPLE_ENTRY_BYTES);
        final FlatBaseline flat1 = new FlatBaseline(1, 64, 0, 0, 0, "minecraft:stone");
        final FlatBaseline flat2 = new FlatBaseline(1, 64, 0, 0, 0, "minecraft:dirt");
        final QuadrantLayout q1 = new QuadrantLayout(
            QuadrantLayout.Style.NOISE, null, QuadrantLayout.Style.NOISE, null,
            QuadrantLayout.Style.NOISE, null, QuadrantLayout.Style.NOISE, null
        );
        final QuadrantLayout q1Clone = new QuadrantLayout(
            QuadrantLayout.Style.NOISE, null, QuadrantLayout.Style.NOISE, null,
            QuadrantLayout.Style.NOISE, null, QuadrantLayout.Style.NOISE, null
        );
        final QuadrantLayout q2 = new QuadrantLayout(
            QuadrantLayout.Style.FLAT, flat1, QuadrantLayout.Style.NOISE, null,
            QuadrantLayout.Style.NOISE, null, QuadrantLayout.Style.NOISE, null
        );

        final PredictionBaselineCache.Key baseKey = fullKey(0, 1, 0, 28, WorldPreset.DEFAULT, flat1, q1, 127,
            PredictionBaselineCache.ENGINE_GPU);
        cache.put(baseKey, tile());

        assertNotNull(cache.get(baseKey));
        // QuadrantLayout value equality: equal new instance must hit
        assertNotNull(cache.get(fullKey(0, 1, 0, 28, WorldPreset.DEFAULT, flat1, q1Clone, 127,
            PredictionBaselineCache.ENGINE_GPU)));

        // Distinct dimension checks
        assertNull(cache.get(fullKey(0, 2, 0, 28, WorldPreset.DEFAULT, flat1, q1, 127,
            PredictionBaselineCache.ENGINE_GPU)), "seed mismatch");
        assertNull(cache.get(fullKey(0, 1, 1, 28, WorldPreset.DEFAULT, flat1, q1, 127,
            PredictionBaselineCache.ENGINE_GPU)), "generation mismatch");
        assertNull(cache.get(fullKey(0, 1, 0, 29, WorldPreset.DEFAULT, flat1, q1, 127,
            PredictionBaselineCache.ENGINE_GPU)), "version mismatch");
        assertNull(cache.get(fullKey(0, 1, 0, 28, WorldPreset.FLAT, flat1, q1, 127,
            PredictionBaselineCache.ENGINE_GPU)), "preset mismatch");
        assertNull(cache.get(fullKey(0, 1, 0, 28, WorldPreset.DEFAULT, flat2, q1, 127,
            PredictionBaselineCache.ENGINE_GPU)), "flat mismatch");
        assertNull(cache.get(fullKey(0, 1, 0, 28, WorldPreset.DEFAULT, flat1, q2, 127,
            PredictionBaselineCache.ENGINE_GPU)), "quadrant mismatch");
        assertNull(cache.get(fullKey(0, 1, 0, 28, WorldPreset.DEFAULT, flat1, q1, 63,
            PredictionBaselineCache.ENGINE_GPU)), "netherY mismatch");
        assertNull(cache.get(fullKey(1, 1, 0, 28, WorldPreset.DEFAULT, flat1, q1, 127,
            PredictionBaselineCache.ENGINE_GPU)), "tile coord mismatch");
        // The serving-engine dimension keeps CPU-reference and GPU planes apart: the two
        // backends only agree within the recalibrated waterline drift bounds, so an entry
        // published under one engine must never serve the other.
        assertNull(cache.get(fullKey(0, 1, 0, 28, WorldPreset.DEFAULT, flat1, q1, 127,
            PredictionBaselineCache.ENGINE_CPU)), "serving engine mismatch");
        assertNull(cache.get(fullKey(0, 1, 0, 28, WorldPreset.DEFAULT, flat1, q1, 127,
            PredictionBaselineCache.ENGINE_NONE)), "unknown engine mismatch");

        cache.clear();
        assertEquals(0, cache.size());
    }

    private static PredictionBaselineCache.Key fullKey(
        final int x, final long seed, final long generation, final int version,
        final WorldPreset preset, final FlatBaseline flat, final QuadrantLayout quadrants,
        final int netherY, final int servingEngine
    ) {
        return new PredictionBaselineCache.Key(
            new TileKey(WorldIdentity.singleplayer("baseline-cache"), DimensionId.OVERWORLD,
                "surface!pred", 0, x, 0),
            1L, generation, seed, version, preset, flat, quadrants, netherY, servingEngine
        );
    }

    @Test
    void sharesOnlyBaselinePlanesAndEvictsLeastRecentlyUsedEntry() {
        final PredictionMipCache.Tile first = tile();
        final long entryBytes = PredictionBaselineCache.sampleEntryBytes(
            first.packedSurfaceKind(),
            PredictionBaselineCache.compressWithGuard(first.fluidDepth()),
            PredictionBaselineCache.compressWithGuard(first.biomes())
        );
        final PredictionBaselineCache cache = new PredictionBaselineCache(2L * entryBytes);
        cache.put(key(0, 1, 0, WorldPreset.DEFAULT, 127), first);
        cache.put(key(1, 1, 0, WorldPreset.DEFAULT, 127), tile());
        final PredictionBaselineCache.Planes planes = cache.get(key(0, 1, 0, WorldPreset.DEFAULT, 127));
        assertSame(first.packedSurfaceKind(), planes.surfaceKind());
        final BaselineGrid reconstructedGrid = new BaselineGrid(0, 0, 0);
        final DerivedGrid reconstructedDerived = new DerivedGrid();
        planes.reconstruct(reconstructedGrid, reconstructedDerived);
        for (int i = 0; i < PackedSurfacePlane.CELLS; i++) {
            assertEquals(first.fluidDepth()[i] & 0xFF, reconstructedDerived.fluidDepth[i]);
        }
        for (int z = 0; z < BaselineGrid.PIXELS; z++) {
            for (int x = 0; x < BaselineGrid.PIXELS; x++) {
                assertEquals(first.biomes()[z * BaselineGrid.PIXELS + x] & 0xFF,
                    reconstructedGrid.biomeId[BaselineGrid.index(x, z)]);
            }
        }
        cache.put(key(2, 1, 0, WorldPreset.DEFAULT, 127), tile());
        assertNull(cache.get(key(1, 1, 0, WorldPreset.DEFAULT, 127)));
        assertNotNull(cache.get(key(0, 1, 0, WorldPreset.DEFAULT, 127)));
        cache.setBudget(entryBytes);
        assertEquals(1, cache.size());
    }

    /** The bound is bytes, not entries: an exact budget holds its entries and evicts on overflow. */
    @Test
    void budgetEvictsByBytesNotCount() {
        final PredictionMipCache.Tile entry = tile();
        final long entryBytes = PredictionBaselineCache.sampleEntryBytes(
            entry.packedSurfaceKind(),
            PredictionBaselineCache.compressWithGuard(entry.fluidDepth()),
            PredictionBaselineCache.compressWithGuard(entry.biomes())
        );
        final PredictionBaselineCache cache = new PredictionBaselineCache(3L * entryBytes);
        for (int i = 0; i < 3; i++) {
            cache.put(key(i, 1, 0, WorldPreset.DEFAULT, 127), tile());
        }
        assertEquals(3, cache.size(),
            "entries at exactly the budget's worth of bytes all stay resident");
        cache.put(key(3, 1, 0, WorldPreset.DEFAULT, 127), tile());
        assertEquals(3, cache.size(), "one byte-budget overflow triggers one eviction");
        assertNull(cache.get(key(0, 1, 0, WorldPreset.DEFAULT, 127)),
            "the least recently used entry goes when the bytes overflow");
        assertNotNull(cache.get(key(3, 1, 0, WorldPreset.DEFAULT, 127)));
    }

    /** Decision 1: the legacy 256-entry clamp is gone from both the constructor and setBudget. */
    @Test
    void sampleBudgetIgnoresLegacyClamp() {
        final long budget = 512L * PredictionBaselineCache.SAMPLE_ENTRY_BYTES;
        final PredictionBaselineCache cache = new PredictionBaselineCache(budget);
        assertEquals(budget, cache.budgetForTest(), "the constructor must not clamp to 256 entries");
        cache.setBudget(budget);
        assertEquals(budget, cache.budgetForTest(), "setBudget must not clamp to 256 entries");
        for (int i = 0; i < 257; i++) {
            cache.put(key(i, 1, 0, WorldPreset.DEFAULT, 127), tile());
        }
        assertEquals(257, cache.size(),
            "more than the legacy 256-entry clamp stays resident within the byte budget");
    }

    /** The budget constant and the per-entry formula are two views of one measured model. */
    @Test
    void sampleEntryBytesTracksTheMeasuredWorstCase() {
        final long worst = PredictionBaselineCache.sampleEntryBytes(
            new short[PackedSurfacePlane.CELLS],
            new PredictionBaselineCache.GuardedRle(new byte[PackedSurfacePlane.CELLS], true),
            new PredictionBaselineCache.GuardedRle(
                new byte[BaselineGrid.PIXELS * BaselineGrid.PIXELS], true)
        );
        assertEquals(PredictionBaselineCache.SAMPLE_ENTRY_BYTES, worst,
            "the budget constant and the per-entry formula must not drift apart");
    }

    @Test
    void guardedRleRoundTripConsistencyAndFallback() {
        // Case 1: Homogeneous array (65536 identical bytes) -> massive compression
        final byte[] uniform = new byte[65536];
        Arrays.fill(uniform, (byte) 42);
        final PredictionBaselineCache.GuardedRle rleUniform = PredictionBaselineCache.compressWithGuard(uniform);
        org.junit.jupiter.api.Assertions.assertFalse(rleUniform.isRaw());
        org.junit.jupiter.api.Assertions.assertTrue(rleUniform.data().length < 600);

        final int[] outFluid = new int[65536];
        PredictionBaselineCache.decompressFluidZeroAlloc(rleUniform, outFluid);
        for (int i = 0; i < 65536; i++) {
            assertEquals(42, outFluid[i]);
        }

        // Case 2: Alternating high-frequency noise -> guarded fallback to raw
        final byte[] noise = new byte[65536];
        for (int i = 0; i < noise.length; i++) {
            noise[i] = (byte) (i & 1);
        }
        final PredictionBaselineCache.GuardedRle rleNoise = PredictionBaselineCache.compressWithGuard(noise);
        org.junit.jupiter.api.Assertions.assertTrue(rleNoise.isRaw(), "Incompressible noise must trip guard");
        assertEquals(65536, rleNoise.data().length);

        final int[] outBiomes = new int[PackedSurfacePlane.CELLS];
        PredictionBaselineCache.decompressBiomesZeroAlloc(rleNoise, outBiomes);
        for (int z = 0; z < BaselineGrid.PIXELS; z++) {
            for (int x = 0; x < BaselineGrid.PIXELS; x++) {
                assertEquals(noise[z * BaselineGrid.PIXELS + x] & 0xFF, outBiomes[BaselineGrid.index(x, z)]);
            }
        }
    }

    private static PredictionBaselineCache.Key key(
        final int x, final long seed, final long generation, final WorldPreset preset, final int netherY
    ) {
        return new PredictionBaselineCache.Key(
            new TileKey(WorldIdentity.singleplayer("baseline-cache"), DimensionId.OVERWORLD,
                "surface!pred", 0, x, 0),
            1L, generation, seed, 28, preset, null, null, netherY,
            PredictionBaselineCache.ENGINE_CPU
        );
    }

    private static PredictionMipCache.Tile tile() {
        return new PredictionMipCache.Tile(
            0, new short[PackedSurfacePlane.CELLS], new byte[PackedSurfacePlane.CELLS],
            new byte[PatchCodec.PIXELS], new byte[PatchCodec.PIXELS], new byte[PatchCodec.MASK_BYTES],
            null, false, 0L, 0L, CorrectionProfile.LEGACY_V1
        );
    }
}
