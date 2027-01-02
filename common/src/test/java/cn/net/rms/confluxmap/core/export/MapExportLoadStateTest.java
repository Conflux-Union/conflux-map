package cn.net.rms.confluxmap.core.export;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.net.ChunkLoadBand;
import cn.net.rms.confluxmap.core.net.LoadStateDeltaS2C;
import cn.net.rms.confluxmap.core.util.Argb;
import java.util.List;
import org.junit.jupiter.api.Test;

final class MapExportLoadStateTest {
    @Test
    void followsNegativeChunkCoordinatesAndScreenOutlineThreshold() {
        final MapExportLoadState plane = new MapExportLoadState(List.of(
            new LoadStateDeltaS2C.Entry(-1, -1, 31, ChunkLoadBand.ENTITY_TICKING)
        ));
        final int fill = 0x5A48B85E;
        final int outline = 0xB3101018;

        assertEquals(
            Argb.over(outline, fill),
            plane.overlayAt(-16, -16, MapExportResolution.ONE_BLOCK)
        );
        assertEquals(fill, plane.overlayAt(-15, -15, MapExportResolution.ONE_BLOCK));
        assertEquals(fill, plane.overlayAt(-16, -16, MapExportResolution.SIXTEEN_BLOCKS));
        assertEquals(Argb.TRANSPARENT, plane.overlayAt(0, 0, MapExportResolution.ONE_BLOCK));
    }

    @Test
    void pagedChunksUseTheExportTransparencyForBothFillAndOutline() {
        final MapExportLoadState page = new MapExportLoadState(List.of(
            new LoadStateDeltaS2C.Entry(0, 0, 31, ChunkLoadBand.ENTITY_TICKING)
        ));
        final var hidden = new MapExportLoadState(List.of(), 100).palette();
        final var opaque = new MapExportLoadState(List.of(), 0).palette();
        assertEquals(0, page.overlayAt(0, 0, MapExportResolution.ONE_BLOCK, hidden));
        assertEquals(0, page.overlayAt(1, 1, MapExportResolution.ONE_BLOCK, hidden));
        assertEquals(0xFF48B85E, page.overlayAt(1, 1, MapExportResolution.ONE_BLOCK, opaque));
        assertEquals(0xFF101018, page.overlayAt(0, 0, MapExportResolution.ONE_BLOCK, opaque));
    }

    @Test
    void unloadedEntriesRemainTransparent() {
        final MapExportLoadState plane = new MapExportLoadState(List.of(
            new LoadStateDeltaS2C.Entry(0, 0, 0, ChunkLoadBand.UNLOADED)
        ));

        assertEquals(Argb.TRANSPARENT, plane.overlayAt(0, 0, MapExportResolution.ONE_BLOCK));
    }
}
