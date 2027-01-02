package cn.net.rms.confluxmap.core.loadstate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ChunkLoadOverlayStyleTest {
    @Test
    void denseGridFadesOnceTheSharedEdgeReachesOnePixel() {
        assertEquals(1f, ChunkLoadOverlayStyle.rangeWidth(4f));
        assertEquals(1f, ChunkLoadOverlayStyle.rangeWidth(10f));
        assertEquals(1.5f, ChunkLoadOverlayStyle.rangeWidth(24f));
        assertEquals(2f, ChunkLoadOverlayStyle.rangeWidth(64f));
        assertEquals(0x40101018, ChunkLoadOverlayStyle.gridColor(0x80101018, 8f));
        assertEquals(0x80101018, ChunkLoadOverlayStyle.gridColor(0x80101018, 32f));
        assertEquals(0, ChunkLoadOverlayStyle.gridColor(0, 8f));
    }

    @Test
    void zoomAndDetailModeChooseOnlyLegibleDecorations() {
        assertFalse(ChunkLoadOverlayStyle.forChunkWidth(3.9, ChunkLoadDetailMode.EXACT).drawOutline());
        assertTrue(ChunkLoadOverlayStyle.forChunkWidth(4.0, ChunkLoadDetailMode.BANDS).drawOutline());
        assertFalse(ChunkLoadOverlayStyle.forChunkWidth(23.9, ChunkLoadDetailMode.EXACT).drawLevelLabel());
        assertTrue(ChunkLoadOverlayStyle.forChunkWidth(24.0, ChunkLoadDetailMode.EXACT).drawLevelLabel());
        assertFalse(ChunkLoadOverlayStyle.forChunkWidth(100.0, ChunkLoadDetailMode.BANDS).drawLevelLabel());
    }
}
