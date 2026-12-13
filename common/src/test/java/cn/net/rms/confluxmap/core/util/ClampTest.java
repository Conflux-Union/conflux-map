package cn.net.rms.confluxmap.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ClampTest {
    @Test
    void clampsIntWithinBounds() {
        assertEquals(0, Clamp.clamp(-5, 0, 10));
        assertEquals(5, Clamp.clamp(5, 0, 10));
        assertEquals(10, Clamp.clamp(15, 0, 10));
    }

    @Test
    void clampsFloatAndDoubleWithinBounds() {
        assertEquals(0.0f, Clamp.clamp(-1.5f, 0.0f, 1.0f));
        assertEquals(0.5f, Clamp.clamp(0.5f, 0.0f, 1.0f));
        assertEquals(1.0f, Clamp.clamp(2.5f, 0.0f, 1.0f));
        assertTrue(Float.isNaN(Clamp.clamp(Float.NaN, 0.0f, 1.0f)));

        assertEquals(-2.0, Clamp.clamp(-9.0, -2.0, 3.0));
        assertEquals(1.25, Clamp.clamp(1.25, -2.0, 3.0));
        assertEquals(3.0, Clamp.clamp(9.0, -2.0, 3.0));
        assertTrue(Double.isNaN(Clamp.clamp(Double.NaN, 0.0, 1.0)));
    }

    @Test
    void invertedBoundsDoNotThrow() {
        assertEquals(5, Clamp.clamp(7, 10, 5));
        assertEquals(10.0f, Clamp.clamp(7.0f, 10.0f, 5.0f));
        assertEquals(5.0f, Clamp.clamp(12.0f, 10.0f, 5.0f));
        assertEquals(10.0, Clamp.clamp(7.0, 10.0, 5.0));
        assertEquals(5.0, Clamp.clamp(12.0, 10.0, 5.0));
    }
}
