package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.MaterialDetailProfile;
import cn.net.rms.confluxmap.core.util.Argb;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Foliage-tinted synchronized materials must pick up the biome's foliage color. */
class SyncedMaterialPaletteTest {
    private static final int MANGROVE_SWAMP_ID = 184;
    /** 1.21.4 mangrove_leaves.png average: greyscale, so it only turns green after tinting. */
    private static final int MANGROVE_LEAVES_BASE = 0xFF818080;
    private static final int MANGROVE_FOLIAGE_TINT = 0xFF8DB127;

    @Test
    void foliageTintTurnsGreyscaleMangroveLeavesGreen() {
        final PredictionPalette palette = PredictionPalette.fromSamples(
            Map.of(MANGROVE_SWAMP_ID, new int[] {0xFF6A7039, MANGROVE_FOLIAGE_TINT, 0xFF3A7A6A})
        );
        final SyncedMaterialPalette synced = new SyncedMaterialPalette();
        synced.put("minecraft:mangrove_leaves", new SyncedMaterialPalette.Sample(
            MANGROVE_LEAVES_BASE,
            MaterialDetailProfile.flat(),
            SyncedMaterialPalette.Tint.FOLIAGE,
            0xFFFFFFFF,
            0
        ));

        final int color = synced.color(
            "minecraft:mangrove_leaves", MANGROVE_SWAMP_ID, 0, 0, 0, palette
        );

        assertEquals(Argb.multiply(MANGROVE_LEAVES_BASE, MANGROVE_FOLIAGE_TINT), color);
        assertTrue(Argb.green(color) > Argb.red(color), "mangrove foliage must be green-dominant");
        assertTrue(Argb.green(color) > Argb.blue(color), "mangrove foliage must not stay grey");
    }

    @Test
    void untintedMaterialKeepsItsRawTextureColor() {
        final PredictionPalette palette = PredictionPalette.fromSamples(
            Map.of(MANGROVE_SWAMP_ID, new int[] {0xFF6A7039, MANGROVE_FOLIAGE_TINT, 0xFF3A7A6A})
        );
        final SyncedMaterialPalette synced = new SyncedMaterialPalette();
        synced.put("minecraft:mud", new SyncedMaterialPalette.Sample(
            0xFF3C3531,
            MaterialDetailProfile.flat(),
            SyncedMaterialPalette.Tint.NONE,
            0xFFFFFFFF,
            0
        ));

        assertEquals(
            0xFF3C3531,
            synced.color("minecraft:mud", MANGROVE_SWAMP_ID, 0, 0, 0, palette)
        );
    }
}
