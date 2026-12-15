package cn.net.rms.confluxmap.core.loadstate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

final class RenderDistanceOutlineTest {
    @Test
    void matchesVanillaRowsAndLegacySquare() {
        for (int r = 2; r <= 32; r++) {
            final RenderDistanceOutline rounded = new RenderDistanceOutline(r, true);
            final RenderDistanceOutline square = new RenderDistanceOutline(r, false);
            for (int z = -r; z <= r; z++) {
                assertEquals(r, square.extent(z));
                for (int x = -r; x <= r; x++) {
                    final int dx = Math.max(0, Math.abs(x) - 1);
                    final int dz = Math.max(0, Math.abs(z) - 1);
                    assertEquals(dx * dx + dz * dz < r * r, Math.abs(x) <= rounded.extent(z));
                }
            }
        }
    }

    @Test
    void cyclesAllChoicesAndReturnsToDefault() {
        assertEquals(ChunkLoadDisplay.DISTANCE, ChunkLoadDisplay.BOTH.next());
        assertEquals(ChunkLoadDisplay.LEVELS, ChunkLoadDisplay.DISTANCE.next());
        assertEquals(ChunkLoadDisplay.BOTH, ChunkLoadDisplay.LEVELS.next());
    }
}
