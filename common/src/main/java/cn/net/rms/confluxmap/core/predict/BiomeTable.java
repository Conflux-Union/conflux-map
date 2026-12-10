package cn.net.rms.confluxmap.core.predict;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Static per-cubiomes-biome-id data used to turn a raw (biomeId, terrainY) baseline sample
 * into a renderable pixel: which {@link SurfaceKind} the biome renders as when the water rule
 * (see {@link BaselineDeriver}) doesn't apply, whether it counts as oceanic/river, how dense its
 * tree canopy is (see {@link CanopyStylizer}), whether its ground/canopy accept a biome tint, and fallback
 * tint/base colors used until {@code mc.predict.PredictionPaletteBuilder} overwrites the tint
 * fields with real client biome-registry samples (or forever, for a biome id the running client
 * doesn't know about at all). Ground and canopy follow the same shape: a per-biome base color
 * plus a tinted flag; when the flag is off the base IS the final color, immune to sampling -
 * that is how surfaces vanilla does not actually paint with the biome's grass/foliage color
 * (terracotta, mycelium, bare stone, pink cherry leaves) keep their look, since vanilla pins
 * e.g. badlands grass to a dull olive that would otherwise repaint the whole biome.
 *
 * <p>Ids and dimension/existence rules were read directly off the vendored {@code
 * native/cubiomes/biomes.c} ({@code biomeExists}/{@code isOverworld}/{@code getDimension}/{@code
 * isOceanic}), not guessed from changelogs. Every id generated in the Overworld by any supported
 * version, plus the Nether and End ids, has an entry here (see {@code BiomeTableTest} for the frozen parity
 * list). Aliases introduced by biome renames reuse their older numeric ids.
 *
 * <p>{@code // tuning data, not behavior}: treeCover values and the exact fallback colors below
 * are approximations the plan explicitly leaves to implementer judgment ("tune later"); nothing
 * downstream depends on their precise values being "correct", only on every known id having SOME
 * entry and the water/canopy/kind mechanics reading them consistently.
 */
public final class BiomeTable {
    private static final int NO_SNOW_LINE = Integer.MAX_VALUE;
    /** Pre-tint base ARGB per {@link SurfaceKind}; {@link PredictionPalette} copies these as its own per-kind defaults. */
    public static final int LAND_BASE = 0xFF96966E;
    public static final int SAND_BASE = 0xFFDDCE9B;
    public static final int SNOW_BASE = 0xFFF7FAFF;
    public static final int ICE_BASE = 0xFFA4C6E8;
    /** Deliberately not fully opaque (alpha 0xCC), mirroring vanilla's own semi-transparent water rendering. */
    public static final int WATER_BASE = 0xCCCFE0F2;
    public static final int FOLIAGE_BASE = 0xFF889F63;

    /** Fallback biome tints used before the live palette builds (or for an id it never sees). */
    public static final int DEFAULT_GRASS_TINT = 0xFF7CB556;
    public static final int DEFAULT_FOLIAGE_TINT = 0xFF59AE30;
    public static final int DEFAULT_WATER_TINT = 0xFF3F76E4;
    private static final int NEUTRAL_TINT = 0xFFFFFFFF;

    /** One biome id's kind/canopy/tint data. Tint fields are {@link PredictionPalette}'s starting point, not a hard rule. */
    public record Entry(
        SurfaceKind kind,
        boolean waterBiome,
        double treeCover,
        int groundBase,
        boolean grassTinted,
        int grassTint,
        int canopyBase,
        boolean foliageTinted,
        int foliageTint,
        int waterTint
    ) {
    }

    private static final Map<Integer, Entry> TABLE = new HashMap<>();
    private static final Map<Integer, Integer> SNOW_LINES = new HashMap<>();
    private static final Set<Integer> NETHER_IDS = Set.of(8, 170, 171, 172, 173);
    private static final Set<Integer> END_IDS = Set.of(9, 40, 41, 42, 43);

    private BiomeTable() {
    }

    /** The known entry for {@code cubiomesBiomeId}, or a neutral land fallback if unrecognized (e.g. a modded/future id). */
    public static Entry get(final int cubiomesBiomeId) {
        return TABLE.getOrDefault(cubiomesBiomeId, DEFAULT_FALLBACK);
    }

    /** Every cubiomes biome id this table has a dedicated entry for (excludes the {@link #get} fallback). */
    public static Set<Integer> knownIds() {
        return TABLE.keySet();
    }

    /** Whether this cubiomes biome belongs to the End, where Overworld sea-level fill does not apply. */
    public static boolean isEnd(final int cubiomesBiomeId) {
        return END_IDS.contains(cubiomesBiomeId);
    }

    /** Whether a vanilla biome belongs to the requested generation dimension. */
    public static boolean supports(final DimensionId dimension, final int cubiomesBiomeId) {
        if (dimension.equals(DimensionId.NETHER)) {
            return NETHER_IDS.contains(cubiomesBiomeId);
        }
        if (dimension.equals(DimensionId.END)) {
            return END_IDS.contains(cubiomesBiomeId);
        }
        return dimension.equals(DimensionId.OVERWORLD)
            && !NETHER_IDS.contains(cubiomesBiomeId)
            && !END_IDS.contains(cubiomesBiomeId);
    }

    /**
     * Whether vanilla's altitude cooling would turn a predicted land surface into snow. The
     * exact game rule varies the cutoff by roughly four blocks using horizontal temperature
     * noise; prediction uses the deterministic midpoint because {@link BaselineGrid} carries no
     * temperature-noise sample.
     */
    public static boolean hasAltitudeSnow(final int cubiomesBiomeId, final int surfaceY) {
        return surfaceY >= SNOW_LINES.getOrDefault(cubiomesBiomeId, NO_SNOW_LINE);
    }

    /** Midpoint snow-line metadata for non-Minecraft renderers; empty means no altitude snow. */
    public static java.util.OptionalInt altitudeSnowLine(final int cubiomesBiomeId) {
        final Integer line = SNOW_LINES.get(cubiomesBiomeId);
        return line == null ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(line);
    }

    private static final Entry DEFAULT_FALLBACK =
        new Entry(
            SurfaceKind.LAND,
            false,
            0.0,
            LAND_BASE,
            true,
            DEFAULT_GRASS_TINT,
            FOLIAGE_BASE,
            true,
            DEFAULT_FOLIAGE_TINT,
            DEFAULT_WATER_TINT
        );

    private static void put(final Entry entry, final int... ids) {
        for (final int id : ids) {
            TABLE.put(id, entry);
        }
    }

    private static void snowLine(final int surfaceY, final int... ids) {
        for (final int id : ids) {
            SNOW_LINES.put(id, surfaceY);
        }
    }

    private static Entry land(final double treeCover, final int grassTint, final int foliageTint) {
        return new Entry(
            SurfaceKind.LAND,
            false,
            treeCover,
            LAND_BASE,
            true,
            grassTint,
            FOLIAGE_BASE,
            true,
            foliageTint,
            DEFAULT_WATER_TINT
        );
    }

    /**
     * Land whose real ground is not grass (terracotta, mycelium, bare stone): the given color is
     * final, never multiplied by the live-sampled grass tint - vanilla's sampled grass color for
     * these biomes has nothing to do with what their terrain looks like from above.
     */
    private static Entry fixedGround(final double treeCover, final int groundColor) {
        return new Entry(
            SurfaceKind.LAND,
            false,
            treeCover,
            groundColor,
            false,
            NEUTRAL_TINT,
            FOLIAGE_BASE,
            true,
            DEFAULT_FOLIAGE_TINT,
            DEFAULT_WATER_TINT
        );
    }

    private static Entry netherRoof(final int groundColor) {
        return new Entry(
            SurfaceKind.BEDROCK_CEILING,
            false,
            0.0,
            groundColor,
            false,
            NEUTRAL_TINT,
            FOLIAGE_BASE,
            true,
            DEFAULT_FOLIAGE_TINT,
            DEFAULT_WATER_TINT
        );
    }

    private static Entry water(final boolean waterBiome, final int waterTint) {
        return new Entry(
            SurfaceKind.LAND,
            waterBiome,
            0.0,
            LAND_BASE,
            true,
            DEFAULT_GRASS_TINT,
            FOLIAGE_BASE,
            true,
            DEFAULT_FOLIAGE_TINT,
            waterTint
        );
    }

    private static Entry frozenWater(final int waterTint) {
        return new Entry(
            SurfaceKind.ICE,
            true,
            0.0,
            ICE_BASE,
            false,
            DEFAULT_GRASS_TINT,
            FOLIAGE_BASE,
            true,
            DEFAULT_FOLIAGE_TINT,
            waterTint
        );
    }

    static {
        // cubiomes biome ids, see native/cubiomes/biomes.h.
        final int ocean = 0, plains = 1, desert = 2, mountains = 3, forest = 4, taiga = 5, swamp = 6, river = 7;
        final int nether_wastes = 8;
        final int the_end = 9, frozen_ocean = 10, frozen_river = 11, snowy_tundra = 12, snowy_mountains = 13;
        final int mushroom_fields = 14, mushroom_field_shore = 15, beach = 16, desert_hills = 17, wooded_hills = 18;
        final int taiga_hills = 19, jungle = 21, jungle_hills = 22, jungle_edge = 23, deep_ocean = 24;
        final int stone_shore = 25, snowy_beach = 26, birch_forest = 27, birch_forest_hills = 28, dark_forest = 29;
        final int snowy_taiga = 30, snowy_taiga_hills = 31, giant_tree_taiga = 32, giant_tree_taiga_hills = 33;
        final int wooded_mountains = 34, savanna = 35, savanna_plateau = 36, badlands = 37;
        final int wooded_badlands_plateau = 38, badlands_plateau = 39;
        final int small_end_islands = 40, end_midlands = 41, end_highlands = 42, end_barrens = 43;
        final int warm_ocean = 44, lukewarm_ocean = 45, cold_ocean = 46;
        final int deep_lukewarm_ocean = 48, deep_cold_ocean = 49, deep_frozen_ocean = 50;
        final int sunflower_plains = 129, desert_lakes = 130, gravelly_mountains = 131, flower_forest = 132;
        final int taiga_mountains = 133, swamp_hills = 134, ice_spikes = 140, modified_jungle = 149;
        final int modified_jungle_edge = 151, tall_birch_forest = 155, tall_birch_hills = 156;
        final int dark_forest_hills = 157, snowy_taiga_mountains = 158, giant_spruce_taiga = 160;
        final int giant_spruce_taiga_hills = 161, modified_gravelly_mountains = 162, shattered_savanna = 163;
        final int shattered_savanna_plateau = 164, eroded_badlands = 165, modified_wooded_badlands_plateau = 166;
        final int modified_badlands_plateau = 167, bamboo_jungle = 168, bamboo_jungle_hills = 169;
        final int soul_sand_valley = 170, crimson_forest = 171, warped_forest = 172, basalt_deltas = 173;
        final int dripstone_caves = 174, lush_caves = 175, meadow = 177, grove = 178;
        final int snowy_slopes = 179, jagged_peaks = 180, frozen_peaks = 181, stony_peaks = 182;
        final int deep_dark = 183, mangrove_swamp = 184, cherry_grove = 185, pale_garden = 186;
        final int sulfur_caves = 187, dappled_forest = 188, ice_caves = 189;

        final int green = DEFAULT_GRASS_TINT;
        final int foliageGreen = DEFAULT_FOLIAGE_TINT;

        // Oceans (LAND kind is a near-unreachable fallback; the water rule almost always wins).
        put(water(true, DEFAULT_WATER_TINT), ocean, deep_ocean);
        put(water(true, 0xFF43D5EE), warm_ocean);
        put(water(true, 0xFF45ADF2), lukewarm_ocean, deep_lukewarm_ocean);
        put(water(true, 0xFF3D57D6), cold_ocean, deep_cold_ocean);
        put(frozenWater(0xFF3D57D6), frozen_ocean, deep_frozen_ocean);
        put(water(true, DEFAULT_WATER_TINT), river);
        put(frozenWater(DEFAULT_WATER_TINT), frozen_river);

        // Plains-like: sparse trees per the plan's "sparse 0.05 savanna/plains" guidance.
        put(land(0.02, green, foliageGreen), plains, sunflower_plains);

        // Desert (SAND kind, no vegetation).
        put(new Entry(
            SurfaceKind.SAND, false, 0.0, SAND_BASE, false, NEUTRAL_TINT,
            FOLIAGE_BASE, true, foliageGreen, DEFAULT_WATER_TINT
        ), desert, desert_hills, desert_lakes);

        // Mountains: bare rock is sparse, "wooded" variants have real forest cover.
        put(land(0.05, 0xFF8FA377, foliageGreen), mountains, gravelly_mountains, modified_gravelly_mountains);
        put(land(0.25, 0xFF7A9660, foliageGreen), wooded_mountains);

        // Forest family.
        put(
            land(0.35, 0xFF6FA84B, 0xFF52A62C),
            forest, wooded_hills, birch_forest, birch_forest_hills, flower_forest, tall_birch_forest, tall_birch_hills
        );
        put(land(0.5, 0xFF3F7A3A, 0xFF2E6E2E), dark_forest, dark_forest_hills);

        // Taiga family (non-snowy: LAND; snowy: SNOW per the plan's biome-kind table).
        put(land(0.2, 0xFF6C8E56, 0xFF3B6E3B), taiga, taiga_hills, taiga_mountains);
        put(land(0.4, 0xFF5E8250, 0xFF335F33), giant_tree_taiga, giant_tree_taiga_hills, giant_spruce_taiga, giant_spruce_taiga_hills);
        put(new Entry(
            SurfaceKind.SNOW, false, 0.2, SNOW_BASE, false, green,
            FOLIAGE_BASE, true, 0xFF3B6E3B, DEFAULT_WATER_TINT
        ), snowy_taiga, snowy_taiga_hills, snowy_taiga_mountains);

        // Jungle family.
        put(land(0.9, 0xFF59C93C, 0xFF44C430), jungle, jungle_hills, modified_jungle, bamboo_jungle, bamboo_jungle_hills);
        put(land(0.3, 0xFF6ED04F, 0xFF44C430), jungle_edge, modified_jungle_edge);

        // Savanna family.
        put(land(0.05, 0xFFBFB755, 0xFFAEA53E), savanna, savanna_plateau, shattered_savanna, shattered_savanna_plateau);

        // Badlands/mesa: the ground is red sand/terracotta, whose shared vanilla map color is
        // ORANGE #D87F33; darkened ~10% like the other kind bases. Fixed, because vanilla pins
        // badlands grass to a dull olive (#90814D, every supported version) that must not
        // repaint the terrain (deliberately not a distinct SurfaceKind).
        final int badlandsGround = 0xFFC2722D;
        put(fixedGround(0.0, badlandsGround), badlands, badlands_plateau, eroded_badlands, modified_badlands_plateau);
        put(fixedGround(0.15, badlandsGround), wooded_badlands_plateau, modified_wooded_badlands_plateau);

        // Snowy tundra family (SNOW kind, no trees).
        put(new Entry(
            SurfaceKind.SNOW, false, 0.0, SNOW_BASE, false, green,
            FOLIAGE_BASE, true, foliageGreen, DEFAULT_WATER_TINT
        ), snowy_tundra, snowy_mountains, ice_spikes);

        // Mushroom fields: mycelium ground, vanilla map color PURPLE #7F3FB2 darkened ~10%.
        put(fixedGround(0.0, 0xFF7238A0), mushroom_fields, mushroom_field_shore);

        // Beaches.
        put(new Entry(
            SurfaceKind.SAND, false, 0.0, SAND_BASE, false, NEUTRAL_TINT,
            FOLIAGE_BASE, true, foliageGreen, DEFAULT_WATER_TINT
        ), beach);
        put(new Entry(
            SurfaceKind.SNOW, false, 0.0, SNOW_BASE, false, NEUTRAL_TINT,
            FOLIAGE_BASE, true, foliageGreen, DEFAULT_WATER_TINT
        ), snowy_beach);

        // Bare rock: stone/gravel map color #707070 darkened ~10%.
        final int stoneGround = 0xFF656565;
        put(fixedGround(0.0, stoneGround), stone_shore);

        // Swamp: murky tints (including its own water color), sparse trees. While cubiomes'
        // isOceanic/river does not cover swamp, its shallow ponds at or below sea-level ceiling
        // (solidY <= 61) are gated as fluid to eliminate false-land artifacts.
        put(new Entry(
            SurfaceKind.LAND, false, 0.15, LAND_BASE, true, 0xFF6A7039,
            FOLIAGE_BASE, true, 0xFF6A7039, 0xFF617B64
        ), swamp, swamp_hills);

        // Modern Overworld biomes. Cave biomes are retained because the 3D biome source may
        // expose them beside cave openings; surface-oriented sampling normally selects one of
        // the climate biomes below instead. Their floors are bare stone, not grass.
        put(fixedGround(0.0, stoneGround), dripstone_caves, deep_dark);
        put(land(0.12, 0xFF64A84A, 0xFF4FA63A), lush_caves);
        // Sulfur caves: like lush caves its floor grows instead of staying bare stone; the
        // registry pins an olive grass tint (#aba64f) and sulfuric teal water (#34bf89).
        put(new Entry(
            SurfaceKind.LAND, false, 0.0, LAND_BASE, true, 0xFFABA64F,
            FOLIAGE_BASE, true, foliageGreen, 0xFF34BF89
        ), sulfur_caves);
        // Ice caves (26.4): underground frozen cave biome with packed-ice surfaces and deep cold
        // water (#14559b).
        put(new Entry(
            SurfaceKind.ICE, false, 0.0, ICE_BASE, false, NEUTRAL_TINT,
            FOLIAGE_BASE, true, foliageGreen, 0xFF14559B
        ), ice_caves);
        put(land(0.02, 0xFF83B55B, 0xFF63A947), meadow);
        put(new Entry(
            SurfaceKind.SNOW, false, 0.22, SNOW_BASE, false, green,
            FOLIAGE_BASE, true, 0xFF3B6E3B, DEFAULT_WATER_TINT
        ), grove);
        put(new Entry(
            SurfaceKind.SNOW, false, 0.0, SNOW_BASE, false, green,
            FOLIAGE_BASE, true, foliageGreen, DEFAULT_WATER_TINT
        ), snowy_slopes, jagged_peaks, frozen_peaks);
        put(fixedGround(0.0, stoneGround), stony_peaks);
        put(new Entry(
            SurfaceKind.LAND, false, 0.45, LAND_BASE, true, 0xFF6A7039,
            FOLIAGE_BASE, true, 0xFF4C763C, 0xFF617B64
        ), mangrove_swamp);
        // Cherry grove: vanilla does not biome-tint cherry leaves (their pink is baked into the
        // block, map color PINK #F27FA5 darkened ~10%), so the canopy ignores the sampled
        // foliage color - which vanilla defines as a plain green for this biome.
        put(new Entry(
            SurfaceKind.LAND, false, 0.3, LAND_BASE, true, 0xFF83B55B,
            0xFFD97294, false, 0xFFD97294, DEFAULT_WATER_TINT
        ), cherry_grove);
        // Pale garden: vanilla registers no tint provider for pale oak leaves, so their washed-out
        // grey is baked into the block exactly like cherry blossom, and the biome's own foliage
        // colour (#878D76) is only ever applied to the *other* plants growing there. Multiplying it
        // into FOLIAGE_BASE painted the canopy a dark forest green - the one colour a pale garden
        // never is. The fixed canopy is the pale-oak-leaves texture average, which is what the
        // captured map draws for the same block. The ground really is grass block under the litter,
        // so it keeps the biome's (equally desaturated) grass tint.
        put(new Entry(
            SurfaceKind.LAND, false, 0.45, LAND_BASE, true, 0xFF77816E,
            0xFF747972, false, 0xFF747972, DEFAULT_WATER_TINT
        ), pale_garden);
        // Dappled forest: unlike the two fixed-canopy biomes above, vanilla dyes this biome
        // through explicit registry tints (grass #df6827, foliage #e68e30, water #375154), so
        // ground and canopy both stay live-sampled; the seeds below are those registry values.
        put(new Entry(
            SurfaceKind.LAND, false, 0.35, LAND_BASE, true, 0xFFDF6827,
            FOLIAGE_BASE, true, 0xFFE68E30, 0xFF375154
        ), dappled_forest);

        // Nether roof prediction uses biome-coloured terrain as a navigational proxy until real
        // bedrock or player construction data replaces it. These are fixed block-material colours,
        // never Overworld grass tints, and carry no synthetic canopy.
        put(netherRoof(0xFF8C463B), nether_wastes);
        put(netherRoof(0xFF67564A), soul_sand_valley);
        put(netherRoof(0xFF8F3543), crimson_forest);
        put(netherRoof(0xFF397B73), warped_forest);
        put(netherRoof(0xFF555158), basalt_deltas);

        // The End: pale end-stone look, no vegetation, never water.
        put(new Entry(
            SurfaceKind.LAND,
            false,
            0.0,
            MapColorTable.argb(2),
            false,
            NEUTRAL_TINT,
            FOLIAGE_BASE,
            true,
            foliageGreen,
            DEFAULT_WATER_TINT
        ),
            the_end, small_end_islands, end_midlands, end_highlands, end_barrens);

        // Vanilla 1.17.1 cools rainy biomes above Y=64 by 0.05 per 30 blocks. These
        // midpoint snow lines cover every generated biome cold enough to cross the 0.15 snow
        // threshold within the 1.17 build height; already-snowy biomes keep their SNOW kind.
        snowLine(95, mountains, wooded_mountains, gravelly_mountains, modified_gravelly_mountains, stone_shore);
        snowLine(125, taiga, taiga_hills, taiga_mountains, giant_spruce_taiga, giant_spruce_taiga_hills);
        snowLine(155, giant_tree_taiga, giant_tree_taiga_hills);
    }
}
