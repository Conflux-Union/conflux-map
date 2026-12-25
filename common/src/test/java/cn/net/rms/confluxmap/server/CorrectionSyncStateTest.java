package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.MapInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapRegionInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapRegionSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapViewReqC2S;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CorrectionSyncStateTest {
    private static final UUID PLAYER = new UUID(7L, 7L);
    private static final long T0 = 10_000L;

    @Test
    void partialTileAcknowledgementKeepsRejectedTileAndRegionInvalidations() {
        final CorrectionSyncState state = new CorrectionSyncState();
        assertTrue(state.subscribeTiles(
            PLAYER, new MapSyncSubscribeC2S(0, 0, true, 0, 1, 0, 0)
        ));
        assertTrue(state.subscribeRegions(
            PLAYER, new MapRegionSyncSubscribeC2S(0, 0, true, 0, 31, 0, 15)
        ));
        state.invalidateRegion(0, 0, 0);
        state.invalidateRegion(0, 1, 0);

        state.acknowledge(PLAYER, new MapViewReqC2S(
            1, 0, 0, List.of(new MapViewReqC2S.TileReq(0, 0, Long.MIN_VALUE))
        ), T0);

        final MapInvalidateS2C tileInvalidation = state.pollTiles(PLAYER);
        assertNotNull(tileInvalidation);
        assertEquals(List.of(new MapInvalidateS2C.Tile(1, 0)), tileInvalidation.tiles());
        final MapRegionInvalidateS2C regionInvalidation = state.pollRegions(PLAYER);
        assertNotNull(regionInvalidation);
        assertEquals(
            List.of(new MapRegionInvalidateS2C.Region(1, 0)), regionInvalidation.regions()
        );
        assertTrue(state.demand().contains(0, 0, 0, T0));
    }

    @Test
    void partialRegionAcknowledgementKeepsRejectedRegionInvalidation() {
        final CorrectionSyncState state = new CorrectionSyncState();
        assertTrue(state.subscribeRegions(
            PLAYER, new MapRegionSyncSubscribeC2S(0, 0, true, 0, 31, 0, 15)
        ));
        state.invalidateRegion(0, 0, 0);
        state.invalidateRegion(0, 1, 0);

        state.acknowledge(PLAYER, new MapRegionViewReqC2S(
            1, 0, 0,
            List.of(new MapRegionViewReqC2S.RegionReq(
                new ChunkRegionSlice(0, 0, 0, 0, 15, 15), Long.MIN_VALUE
            ))
        ), T0);

        final MapRegionInvalidateS2C invalidation = state.pollRegions(PLAYER);
        assertNotNull(invalidation);
        assertEquals(List.of(new MapRegionInvalidateS2C.Region(1, 0)), invalidation.regions());
        assertTrue(state.demand().contains(0, 16, 0, T0));
    }

    @Test
    void subscribeRollsBackInvalidationsWhenTheDemandWatchIsRejected() {
        final CorrectionSyncState state = new CorrectionSyncState();

        assertFalse(state.subscribeTiles(
            PLAYER, new MapSyncSubscribeC2S(0, 0, true, Integer.MAX_VALUE, Integer.MAX_VALUE, 0, 0)
        ));

        assertFalse(state.watches(0, 0, Integer.MAX_VALUE, 0));
        assertTrue(state.demand().isEmpty());
        state.invalidateRegion(0, 0, 0);
        assertNull(state.pollTiles(PLAYER));
    }

    @Test
    void invalidViewportRequestIsRejectedWithoutRecordingDemand() {
        final CorrectionSyncState state = new CorrectionSyncState();

        assertFalse(state.subscribeTiles(
            PLAYER, new MapSyncSubscribeC2S(0, 0, true, 2, 1, 0, 0)
        ));
        assertFalse(state.subscribeRegions(
            PLAYER, new MapRegionSyncSubscribeC2S(0, 0, true, 31, 0, 0, 15)
        ));

        assertTrue(state.demand().isEmpty());
        assertNull(state.pollTiles(PLAYER));
        assertNull(state.pollRegions(PLAYER));
    }

    @Test
    void regionChangeFansOutToTileAndRegionSubscribers() {
        final CorrectionSyncState state = new CorrectionSyncState();
        assertTrue(state.subscribeTiles(
            PLAYER, new MapSyncSubscribeC2S(2, 0, true, 3, 3, 4, 4)
        ));
        assertTrue(state.subscribeRegions(
            PLAYER, new MapRegionSyncSubscribeC2S(2, 0, true, 48, 63, 64, 79)
        ));

        state.invalidateRegion(2, 3, 4);

        final MapInvalidateS2C tiles = state.pollTiles(PLAYER);
        assertNotNull(tiles);
        assertEquals(List.of(new MapInvalidateS2C.Tile(3, 4)), tiles.tiles());
        final MapRegionInvalidateS2C regions = state.pollRegions(PLAYER);
        assertNotNull(regions);
        assertEquals(List.of(new MapRegionInvalidateS2C.Region(3, 4)), regions.regions());
        assertTrue(state.watches(2, 0, 3, 4));
        assertFalse(state.watches(2, 1, 3, 4), "watches match the subscribed LOD");
    }

    @Test
    void tickExpiresRequestDemandButKeepsSubscribedViewport() {
        final CorrectionSyncState state = new CorrectionSyncState();
        assertTrue(state.subscribeTiles(
            PLAYER, new MapSyncSubscribeC2S(0, 0, true, 0, 0, 0, 0)
        ));
        state.acknowledge(PLAYER, new MapViewReqC2S(
            1, 0, 0, List.of(new MapViewReqC2S.TileReq(0, 0, Long.MIN_VALUE))
        ), T0);
        final UUID other = new UUID(8L, 8L);
        state.acknowledge(other, new MapViewReqC2S(
            2, 0, 0, List.of(new MapViewReqC2S.TileReq(5, 5, Long.MIN_VALUE))
        ), T0);

        state.tick(T0 + LiveDemandTracker.REQUEST_TTL_NANOS);

        assertEquals(0, state.demand().pendingRequests());
        assertFalse(state.demand().contains(0, 80, 80, T0 + LiveDemandTracker.REQUEST_TTL_NANOS));
        assertTrue(state.demand().contains(0, 0, 0, T0 + LiveDemandTracker.REQUEST_TTL_NANOS));
    }

    @Test
    void removeDropsSubscriptionsAndDemandForOnePlayer() {
        final CorrectionSyncState state = new CorrectionSyncState();
        assertTrue(state.subscribeTiles(
            PLAYER, new MapSyncSubscribeC2S(0, 0, true, 0, 0, 0, 0)
        ));
        assertTrue(state.subscribeRegions(
            PLAYER, new MapRegionSyncSubscribeC2S(0, 0, true, 0, 15, 0, 15)
        ));
        state.invalidateRegion(0, 0, 0);

        state.remove(PLAYER);

        assertFalse(state.watches(0, 0, 0, 0));
        assertNull(state.pollTiles(PLAYER));
        assertNull(state.pollRegions(PLAYER));
        assertFalse(state.demand().contains(0, 0, 0, T0));
    }

    @Test
    void clearDropsEverySubscriptionAndDemandEntry() {
        final CorrectionSyncState state = new CorrectionSyncState();
        assertTrue(state.subscribeTiles(
            PLAYER, new MapSyncSubscribeC2S(0, 0, true, 0, 0, 0, 0)
        ));
        state.invalidateRegion(0, 0, 0);

        state.clear();

        assertFalse(state.watches(0, 0, 0, 0));
        assertNull(state.pollTiles(PLAYER));
        assertTrue(state.demand().isEmpty());
    }
}
