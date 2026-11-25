package cn.net.rms.confluxmap.core.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Descendant UV mapping used by ancestor stand-ins: the descendant's rectangle inside this
 * tile's texture, inset half a texel so nearest sampling at the sub-rectangle borders cannot
 * reach a neighbouring quadrant's texel.
 */
class TileMathDescendantUvTest {
    private static final float INSET = 0.5f / 256;

    @Test
    void level1PositiveQuadrant() {
        final float[] uv = new float[4];
        TileMath.descendantUv(1, 1, 1, uv);
        assertArrayEquals(new float[]{0.5f + INSET, 0.5f + INSET, 1f - INSET, 1f - INSET}, uv);
    }

    @Test
    void level2NegativeCoordinates() {
        // LOD 2 tile (-1, -2) covers LOD 0 tiles [-4, -1] x [-8, -5]; the relative values are
        // what those negative world tiles map to inside it.
        final float[] uv = new float[4];
        TileMath.descendantUv(2, 1, 1, uv);
        assertArrayEquals(new float[]{0.25f + INSET, 0.25f + INSET, 0.5f - INSET, 0.5f - INSET}, uv);
        TileMath.descendantUv(2, 3, 0, uv);
        assertArrayEquals(new float[]{0.75f + INSET, INSET, 1f - INSET, 0.25f - INSET}, uv);
    }

    @Test
    void uvIsInsetByHalfTexel() {
        final float[] uv = new float[4];
        TileMath.descendantUv(1, 0, 0, uv);
        assertArrayEquals(new float[]{INSET, INSET, 0.5f - INSET, 0.5f - INSET}, uv);
        assertEquals(0.5f / 256, uv[0], 0.0f);
    }
}
