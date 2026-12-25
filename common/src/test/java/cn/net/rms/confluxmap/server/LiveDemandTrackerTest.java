package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.MapRegionSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapViewReqC2S;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LiveDemandTrackerTest {
    @Test
    void tileRequestDemandExpiresAfterTheTwoSecondWindow() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        final long requestedAt = 10_000L;
        tracker.nominate(new MapViewReqC2S(
            1, 2, 1, List.of(new MapViewReqC2S.TileReq(-1, 3, Long.MIN_VALUE))
        ), requestedAt);

        assertTrue(tracker.contains(2, -1, 96, requestedAt));
        assertTrue(tracker.contains(2, -1, 127, requestedAt + 1_999_999_999L));
        assertFalse(tracker.contains(2, -1, 127, requestedAt + 2_000_000_000L));
        assertFalse(tracker.contains(0, -1, 96, requestedAt), "other dimensions do not match");
    }

    @Test
    void regionRequestDemandCoversItsChunkSlice() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        final long requestedAt = 20_000L;
        tracker.nominate(new MapRegionViewReqC2S(
            1, 0, 0,
            List.of(new MapRegionViewReqC2S.RegionReq(
                new ChunkRegionSlice(1, 2, 0, 0, 15, 15), Long.MIN_VALUE
            ))
        ), requestedAt);

        assertTrue(tracker.contains(0, 16, 32, requestedAt));
        assertTrue(tracker.contains(0, 31, 47, requestedAt + 1_999_999_999L));
        assertFalse(tracker.contains(0, 15, 32, requestedAt), "before the slice");
        assertFalse(tracker.contains(0, 16, 48, requestedAt), "after the slice");
        assertFalse(tracker.contains(0, 16, 32, requestedAt + 2_000_000_000L));
    }

    @Test
    void outOfRangeTileRequestDemandIsSkipped() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        tracker.nominate(new MapViewReqC2S(
            1, 0, 4, List.of(new MapViewReqC2S.TileReq(Integer.MAX_VALUE, 0, Long.MIN_VALUE))
        ), 0L);

        assertEquals(0, tracker.pendingRequests());
    }

    @Test
    void outOfRangeRegionRequestDemandIsSkippedWithoutOverflow() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        tracker.nominate(new MapRegionViewReqC2S(
            1, 0, 0,
            List.of(new MapRegionViewReqC2S.RegionReq(
                new ChunkRegionSlice(Integer.MAX_VALUE, 0, 0, 0, 15, 15), Long.MIN_VALUE
            ))
        ), 0L);
        tracker.nominate(new MapRegionViewReqC2S(
            1, 0, 0,
            List.of(new MapRegionViewReqC2S.RegionReq(
                new ChunkRegionSlice(0, Integer.MIN_VALUE, 0, 0, 15, 15), Long.MIN_VALUE
            ))
        ), 0L);

        assertEquals(0, tracker.pendingRequests());
    }

    @Test
    void viewportDemandSurvivesUntilUnsubscribed() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        final UUID player = UUID.fromString("00000000-0000-0000-0000-000000000001");

        assertTrue(tracker.watch(player, new MapSyncSubscribeC2S(
            0, 0, true, 4, 4, -2, -2
        )));
        assertTrue(tracker.contains(0, 64, -32, Long.MAX_VALUE - 1L));
        assertTrue(tracker.watch(player, new MapSyncSubscribeC2S(
            -1, 0, false, 0, 0, 0, 0
        )));
        assertFalse(tracker.contains(0, 64, -32, 1L));
        assertTrue(tracker.isEmpty());
    }

    @Test
    void regionViewportWatchCoversExactChunkBounds() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        final UUID player = UUID.fromString("00000000-0000-0000-0000-000000000002");

        assertTrue(tracker.watch(player, new MapRegionSyncSubscribeC2S(
            3, 0, true, 16, 31, -16, 15
        )));
        assertTrue(tracker.contains(3, 16, -16, 1L));
        assertTrue(tracker.contains(3, 31, 15, 1L));
        assertFalse(tracker.contains(3, 15, 0, 1L));
        assertFalse(tracker.contains(3, 32, 0, 1L));

        assertTrue(tracker.watch(player, new MapRegionSyncSubscribeC2S(
            3, 0, false, 0, 0, 0, 0
        )));
        assertFalse(tracker.contains(3, 16, -16, 1L));
    }

    @Test
    void tileViewportWatchOutsideIntChunkRangeIsRejected() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        final UUID player = UUID.fromString("00000000-0000-0000-0000-000000000003");

        assertFalse(tracker.watch(player, new MapSyncSubscribeC2S(
            0, 0, true, Integer.MAX_VALUE, Integer.MAX_VALUE, 0, 0
        )));
        assertTrue(tracker.isEmpty());
    }

    @Test
    void tickExpiresRequestsButKeepsWatchedViewports() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        final long requestedAt = 50_000L;
        final UUID player = UUID.fromString("00000000-0000-0000-0000-000000000004");
        tracker.nominate(new MapViewReqC2S(
            1, 0, 0, List.of(new MapViewReqC2S.TileReq(0, 0, Long.MIN_VALUE))
        ), requestedAt);
        assertTrue(tracker.watch(player, new MapRegionSyncSubscribeC2S(
            1, 0, true, 0, 15, 0, 15
        )));

        tracker.tick(requestedAt + 2_000_000_000L);

        assertEquals(0, tracker.pendingRequests());
        assertTrue(tracker.contains(1, 0, 0, requestedAt + 2_000_000_000L));
        assertFalse(tracker.isEmpty());
    }

    @Test
    void removeDropsOnlyThatPlayersWatchAndClearDropsEverything() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        final UUID first = UUID.fromString("00000000-0000-0000-0000-000000000005");
        final UUID second = UUID.fromString("00000000-0000-0000-0000-000000000006");
        tracker.watch(first, new MapSyncSubscribeC2S(0, 0, true, 0, 0, 0, 0));
        tracker.watch(second, new MapSyncSubscribeC2S(0, 0, true, 5, 5, 5, 5));

        tracker.remove(first);
        assertFalse(tracker.contains(0, 0, 0, 1L));
        assertTrue(tracker.contains(0, 80, 80, 1L));

        tracker.nominate(new MapViewReqC2S(
            0, 0, 0, List.of(new MapViewReqC2S.TileReq(9, 9, Long.MIN_VALUE))
        ), 0L);
        tracker.clear();
        assertFalse(tracker.contains(0, 80, 80, 1L));
        assertFalse(tracker.contains(0, 144, 144, 1L));
        assertEquals(0, tracker.pendingRequests());
        assertTrue(tracker.isEmpty());
    }

    @Test
    void nanoTimeWraparoundExpiresRequestsCorrectlyAndKeepsWatches() {
        final LiveDemandTracker tracker = new LiveDemandTracker();
        final UUID player = UUID.fromString("00000000-0000-0000-0000-000000000007");
        final long nearWrap = Long.MAX_VALUE - 500_000_000L;
        tracker.watch(player, new MapSyncSubscribeC2S(0, 0, true, 1, 1, 1, 1));
        tracker.nominate(new MapViewReqC2S(
            0, 0, 0, List.of(new MapViewReqC2S.TileReq(0, 0, Long.MIN_VALUE))
        ), nearWrap);

        assertTrue(tracker.contains(0, 0, 0, nearWrap + 1_000_000_000L));
        assertTrue(tracker.contains(0, 16, 16, nearWrap + 1_000_000_000L));
        final long afterExpiry = nearWrap + LiveDemandTracker.REQUEST_TTL_NANOS;
        assertFalse(tracker.contains(0, 0, 0, afterExpiry));
        assertTrue(tracker.contains(0, 16, 16, afterExpiry));

        tracker.tick(afterExpiry);
        assertEquals(0, tracker.pendingRequests());
        assertTrue(tracker.contains(0, 16, 16, afterExpiry));
    }
}
