package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Parity check between {@link BiomeTable}'s known ids and the union of supported-version
 * Overworld biome ids plus the End ids, transcribed from {@code native/cubiomes/biomes.c}'s
 * {@code biomeExists}/{@code isOverworld}/{@code getDimension} rules.
 */
class BiomeTableTest {
    @Test
    void vanillaBiomesAreRestrictedToTheirGenerationDimension() {
        assertTrue(BiomeTable.supports(DimensionId.OVERWORLD, 1));
        assertFalse(BiomeTable.supports(DimensionId.NETHER, 1));
        assertTrue(BiomeTable.supports(DimensionId.NETHER, 170));
        assertFalse(BiomeTable.supports(DimensionId.END, 170));
        assertTrue(BiomeTable.supports(DimensionId.END, 40));
    }

    /** Every id where {@code isOverworld(21, id)} or {@code getDimension(id) == DIM_END} holds, per biomes.c. */
    private static final Set<Integer> EXPECTED_IDS = Set.of(
        // Oceans + rivers.
        0, 24, 44, 45, 46, 48, 49, 50, 10, 7, 11,
        // Plains, desert.
        1, 129, 2, 17, 130,
        // Mountains.
        3, 131, 162, 34,
        // Forest.
        4, 18, 27, 28, 132, 155, 156, 29, 157,
        // Taiga.
        5, 19, 133, 32, 33, 160, 161, 30, 31, 158,
        // Jungle.
        21, 22, 149, 168, 169, 23, 151,
        // Savanna.
        35, 36, 163, 164,
        // Badlands.
        37, 39, 165, 167, 38, 166,
        // Snowy tundra.
        12, 13, 140,
        // Mushroom.
        14, 15,
        // Beach.
        16, 26,
        // Stone shore.
        25,
        // Swamp.
        6, 134,
        // Modern Overworld biomes with distinct numeric ids.
        174, 175, 177, 178, 179, 180, 181, 182, 183, 184, 185, 186, 187, 188, 189,
        // The Nether.
        8, 170, 171, 172, 173,
        // The End.
        9, 40, 41, 42, 43
    );

    @Test
    void everyExpectedIdHasAnEntry() {
        for (final int id : EXPECTED_IDS) {
            org.junit.jupiter.api.Assertions.assertTrue(
                BiomeTable.knownIds().contains(id), "BiomeTable is missing an entry for biome id " + id
            );
        }
    }

    @Test
    void everyKnownIdIsExpected() {
        for (final int id : BiomeTable.knownIds()) {
            org.junit.jupiter.api.Assertions.assertTrue(
                EXPECTED_IDS.contains(id), "BiomeTable has an unexpected extra entry for biome id " + id
            );
        }
    }

    @Test
    void parityListsAreExactlyEqual() {
        assertEquals(EXPECTED_IDS, BiomeTable.knownIds());
    }

    @Test
    void expectedIdCountMatchesTheDocumentedTotal() {
        // 81 distinct Overworld ids across supported versions + 5 Nether + 5 End ids.
        assertEquals(91, EXPECTED_IDS.size());
    }

    @Test
    void altitudeSnowLinesCoverEveryColdRainyFamily() {
        assertFalse(BiomeTable.hasAltitudeSnow(3, 94));
        assertTrue(BiomeTable.hasAltitudeSnow(3, 95));

        assertFalse(BiomeTable.hasAltitudeSnow(5, 124));
        assertTrue(BiomeTable.hasAltitudeSnow(5, 125));

        assertFalse(BiomeTable.hasAltitudeSnow(32, 154));
        assertTrue(BiomeTable.hasAltitudeSnow(32, 155));

        assertFalse(BiomeTable.hasAltitudeSnow(4, 255), "warm forest must not gain a false snow line");
    }

    @Test
    void nonGrassGroundsAreImmuneToGrassSampling() {
        // Badlands family, mushroom fields, stone shore, stony peaks, cave floors: their real
        // ground is terracotta/mycelium/stone, so the live-sampled grass tint must not apply.
        for (final int id : new int[] {37, 38, 39, 165, 166, 167, 14, 15, 25, 182, 174, 183, 189}) {
            assertFalse(BiomeTable.get(id).grassTinted(), "biome " + id + " must keep a fixed ground color");
        }
        assertTrue(BiomeTable.get(1).grassTinted(), "plains ground must stay grass-tinted");
    }

    @Test
    void onlyUntintedVanillaLeavesHaveAFixedCanopyColor() {
        // Cherry blossom and pale oak are the two leaf blocks vanilla registers no tint provider
        // for, so their canopy colour is baked into the block and the biome's own foliage colour
        // (green in both cases) must never reach it.
        final Set<Integer> fixedCanopies = Set.of(185, 186);
        for (final int id : BiomeTable.knownIds()) {
            if (fixedCanopies.contains(id)) {
                assertFalse(BiomeTable.get(id).foliageTinted(), "biome " + id + " canopy must keep its block colour");
            } else {
                assertTrue(BiomeTable.get(id).foliageTinted(), "biome " + id + " canopy must follow foliage samples");
            }
        }
    }
}
