package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.predict.StructureIndex;
import java.util.List;
import org.junit.jupiter.api.Test;

final class StructureMarkerMergeTest {
    @Test
    void searchedMarkersAreAddedAndDeduplicatedAgainstTheRegularLayer() {
        final StructureIndex.Marker layer = marker(100, 200);
        final StructureIndex.Marker duplicate = marker(100, 200);
        final StructureIndex.Marker searched = marker(300, 400);

        assertEquals(
            List.of(layer, searched),
            FullscreenMapScreen.mergeStructureMarkers(List.of(layer), List.of(duplicate, searched))
        );
    }

    @Test
    void searchedMarkersSurviveWhenTheRegularLayerIsHidden() {
        final StructureIndex.Marker searched = marker(300, 400);

        assertEquals(
            List.of(searched),
            FullscreenMapScreen.mergeStructureMarkers(List.of(), List.of(searched))
        );
        assertEquals(List.of(), FullscreenMapScreen.mergeStructureMarkers(List.of(), List.of()));
    }

    private static StructureIndex.Marker marker(final int x, final int z) {
        return new StructureIndex.Marker(
            StructureIndex.StructureType.VILLAGE, x, z, StructureIndex.State.CANDIDATE
        );
    }
}
