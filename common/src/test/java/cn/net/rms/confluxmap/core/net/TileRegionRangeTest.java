package cn.net.rms.confluxmap.core.net;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.net.rms.confluxmap.core.util.TileMath;
import org.junit.jupiter.api.Test;

class TileRegionRangeTest {

    @Test
    void acceptsTilesWhoseEntireRegionSpanFits() {
        for (int lod = 0; lod <= TileMath.MAX_LOD; lod++) {
            final int level = lod;
            final int span = 1 << level;
            final int firstTile = Math.floorDiv(Integer.MIN_VALUE, span);
            final int lastTile = Math.floorDiv(Integer.MAX_VALUE, span);
            assertDoesNotThrow(() -> WireIo.validateTileRegionRange(level, firstTile, lastTile));
            assertDoesNotThrow(() -> WireIo.validateTileRegionRange(level, lastTile, firstTile));
        }
    }

    @Test
    void rejectsEitherAxisOutsideTheRepresentableRegionSpan() {
        for (int lod = 1; lod <= TileMath.MAX_LOD; lod++) {
            final int level = lod;
            final int span = 1 << level;
            final int belowRange = Math.floorDiv(Integer.MIN_VALUE, span) - 1;
            final int aboveRange = Math.floorDiv(Integer.MAX_VALUE, span) + 1;
            assertThrows(ProtoException.class, () -> WireIo.validateTileRegionRange(level, belowRange, 0));
            assertThrows(ProtoException.class, () -> WireIo.validateTileRegionRange(level, aboveRange, 0));
            assertThrows(ProtoException.class, () -> WireIo.validateTileRegionRange(level, 0, belowRange));
            assertThrows(ProtoException.class, () -> WireIo.validateTileRegionRange(level, 0, aboveRange));
        }
    }
}
