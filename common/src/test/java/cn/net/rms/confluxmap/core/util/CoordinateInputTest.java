package cn.net.rms.confluxmap.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

final class CoordinateInputTest {
    @Test
    void acceptsSignedBlockCoordinatesWithinTheWorld() {
        assertEquals(-1234, CoordinateInput.parseCoordinate(" -1234 "));
        assertEquals(0, CoordinateInput.parseCoordinate("0"));
        assertEquals(30_000_000, CoordinateInput.parseCoordinate("+30000000"));
        assertEquals(-30_000_000, CoordinateInput.parseCoordinate("-30000000"));
    }

    @Test
    void rejectsIncompleteFractionalAndOutOfRangeCoordinates() {
        for (final String value : new String[]{
            null, "", "-", "1.5", "-30000001", "30000001", "9999999999999999"
        }) {
            assertNull(CoordinateInput.parseCoordinate(value), String.valueOf(value));
        }
    }

    @Test
    void parsesTwoValueTargetsWithCommaOrSpaceSeparators() {
        assertTarget(CoordinateInput.parseTarget("-3456 -789"), -3456, -789, null);
        assertTarget(CoordinateInput.parseTarget(" 100 , -200 "), 100, -200, null);
        assertTarget(CoordinateInput.parseTarget("100,-200"), 100, -200, null);
        assertTarget(CoordinateInput.parseTarget("100   200"), 100, 200, null);
    }

    @Test
    void parsesThreeValueTargetsAsXThenYThenZ() {
        assertTarget(CoordinateInput.parseTarget("100 64 -200"), 100, -200, 64);
        assertTarget(CoordinateInput.parseTarget("100, 64, -200"), 100, -200, 64);
        assertTarget(CoordinateInput.parseTarget("+30000000 -30000000 0"), 30_000_000, 0, -30_000_000);
    }

    @Test
    void rejectsMissingExtraAndOutOfRangeTargetValues() {
        for (final String value : new String[]{
            null, "", "   ", "100", "100 200 300 400", "100,,200", "100 200,",
            ",100 200", "100 x 200", "100 1.5 200", "100 64 30000001", "30000001 0", "1 2.5"
        }) {
            assertNull(CoordinateInput.parseTarget(value), String.valueOf(value));
        }
    }

    @Test
    void prefillIsReadableByTheSameParser() {
        final String prefill = CoordinateInput.formatTarget(-3456, 789);
        assertEquals("-3456, 789", prefill);
        assertTarget(CoordinateInput.parseTarget(prefill), -3456, 789, null);
    }

    private static void assertTarget(
        final CoordinateInput.Target target,
        final int x,
        final int z,
        final Integer y
    ) {
        assertNotNull(target);
        assertEquals(x, target.blockX());
        assertEquals(z, target.blockZ());
        if (y == null) {
            assertFalse(target.blockY().isPresent());
            assertEquals(OptionalInt.empty(), target.blockY());
        } else {
            assertTrue(target.blockY().isPresent());
            assertEquals(y.intValue(), target.blockY().getAsInt());
        }
    }
}
