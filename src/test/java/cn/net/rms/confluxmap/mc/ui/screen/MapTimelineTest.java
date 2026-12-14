package cn.net.rms.confluxmap.mc.ui.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

final class MapTimelineTest {
    @Test
    void scrollingStopsAtEitherEndAndIncludesLiveSlot() {
        assertEquals(0, MapTimeline.clampFirst(-1, 20, 5));
        assertEquals(16, MapTimeline.clampFirst(17, 20, 5));
        assertEquals(1, MapTimeline.clampFirst(1, 5, 5));
        assertEquals(0, MapTimeline.clampFirst(3, 0, 5));
        assertEquals(0, MapTimeline.clampFirst(4, 10, 0));
    }

    @Test
    void liveIsAfterTheLastSnapshot() {
        final List<Long> nodes = List.of(10L, 20L, 50L);
        assertEquals(1, MapTimeline.selectedIndex(nodes, 20L));
        assertEquals(2, MapTimeline.selectedIndex(nodes, 50L));
        assertEquals(3, MapTimeline.selectedIndex(nodes, null));
    }

    @Test
    void missingSelectedNodeStopsPlaybackInsteadOfIndexingNegatively() {
        final List<Long> nodes = List.of(10L, 20L, 50L);
        assertEquals(1, MapTimeline.nextPlaybackIndex(nodes, 10L));
        assertEquals(2, MapTimeline.nextPlaybackIndex(nodes, 20L));
        assertEquals(-1, MapTimeline.nextPlaybackIndex(nodes, 50L));
        assertEquals(-1, MapTimeline.nextPlaybackIndex(nodes, null));
        assertEquals(-1, MapTimeline.nextPlaybackIndex(nodes, 35L));
        assertEquals(-1, MapTimeline.nextPlaybackIndex(nodes, 5L));
    }
}
