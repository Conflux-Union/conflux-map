package cn.net.rms.confluxmap.core.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MapRegionInvalidationPublisherTest {
    @Test
    void publishesOnlyChangedRegionsIntersectingExactChunkViewport() {
        final UUID player = UUID.randomUUID();
        final MapRegionInvalidationPublisher publisher = new MapRegionInvalidationPublisher();
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 4, true, 15, 16, 3, 4
        ));

        publisher.invalidateRegion(0, -1, 0);
        publisher.invalidateRegion(0, 0, 0);
        publisher.invalidateRegion(0, 1, 0);

        final MapRegionInvalidateS2C invalidation = publisher.poll(player);
        assertEquals(
            List.of(
                new MapRegionInvalidateS2C.Region(0, 0),
                new MapRegionInvalidateS2C.Region(1, 0)
            ),
            invalidation.regions()
        );
        publisher.acknowledge(player, new MapRegionViewReqC2S(
            1, 0, 4, List.of(
                new MapRegionViewReqC2S.RegionReq(0, 0, 15, 3, 15, 4, Long.MIN_VALUE),
                new MapRegionViewReqC2S.RegionReq(1, 0, 0, 3, 0, 4, Long.MIN_VALUE)
            )
        ));
        assertNull(publisher.poll(player));
    }

    @Test
    void tileRefreshAcknowledgesRegionSoTheNextTerrainChangeIsPublished() throws Exception {
        final UUID player = UUID.randomUUID();
        final MapRegionInvalidationPublisher publisher = new MapRegionInvalidationPublisher();
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 1, true, 0, 31, 0, 31
        ));

        publisher.invalidateRegion(0, 0, 0);
        assertNotNull(publisher.poll(player));
        final MapViewReqC2S tileRefresh = new MapViewReqC2S(
            7, 0, 1, List.of(new MapViewReqC2S.TileReq(0, 0, Long.MIN_VALUE))
        );
        try {
            MapRegionInvalidationPublisher.class
                .getMethod("acknowledge", UUID.class, MapViewReqC2S.class)
                .invoke(publisher, player, tileRefresh);
        } catch (final NoSuchMethodException missingTileAcknowledgement) {
            fail("tile refresh does not acknowledge region invalidations");
        }

        publisher.invalidateRegion(0, 0, 0);
        assertNotNull(publisher.poll(player));
    }

    @Test
    void aFailedRefreshCannotSuppressTheNextTerrainChange() {
        final UUID player = UUID.randomUUID();
        final MapRegionInvalidationPublisher publisher = new MapRegionInvalidationPublisher();
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 1, true, 0, 31, 0, 31
        ));

        publisher.invalidateRegion(0, 0, 0);
        assertNotNull(publisher.poll(player));

        publisher.invalidateRegion(0, 0, 0);
        assertNotNull(publisher.poll(player));
    }

    @Test
    void viewportPanWithinSameRegionKeepsUndeliveredInvalidationDespiteDisjointChunkMasks() {
        final UUID player = UUID.randomUUID();
        final MapRegionInvalidationPublisher publisher = new MapRegionInvalidationPublisher();
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 0, true, 0, 7, 0, 0
        ));
        publisher.invalidateRegion(0, 0, 0);

        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 0, true, 8, 15, 0, 0
        ));

        final MapRegionInvalidateS2C invalidation = publisher.poll(player);
        assertNotNull(invalidation, "a pan inside the region must not drop its pending invalidation");
        assertEquals(List.of(new MapRegionInvalidateS2C.Region(0, 0)), invalidation.regions());
    }

    @Test
    void viewportPanDoesNotRestoreAlreadyAcknowledgedChunksWithoutANewChange() {
        final UUID player = UUID.randomUUID();
        final MapRegionInvalidationPublisher publisher = new MapRegionInvalidationPublisher();
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 0, true, 0, 15, 0, 0
        ));
        publisher.invalidateRegion(0, 0, 0);
        publisher.acknowledge(player, new MapRegionViewReqC2S(
            1, 0, 0, List.of(new MapRegionViewReqC2S.RegionReq(0, 0, 0, 0, 7, 0, Long.MIN_VALUE))
        ));
        final MapRegionInvalidateS2C first = publisher.poll(player);
        assertNotNull(first);
        assertEquals(List.of(new MapRegionInvalidateS2C.Region(0, 0)), first.regions());

        // Pan within the region to a range that was already acknowledged and unchanged.
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 0, true, 0, 7, 0, 0
        ));
        assertNull(publisher.poll(player));
    }

    @Test
    void partialSliceAcknowledgementRetainsRemainingInvalidatedChunks() {
        final UUID player = UUID.randomUUID();
        final MapRegionInvalidationPublisher publisher = new MapRegionInvalidationPublisher();
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 0, true, 0, 14, 0, 0
        ));

        publisher.invalidateRegion(0, 0, 0);
        // Client pans and requests only the new column (14, 0) while (0..13, 0) stay dirty.
        publisher.acknowledge(player, new MapRegionViewReqC2S(
            1, 0, 0, List.of(new MapRegionViewReqC2S.RegionReq(0, 0, 14, 0, 14, 0, Long.MIN_VALUE))
        ));
        final MapRegionInvalidateS2C remaining = publisher.poll(player);
        assertNotNull(remaining, "partial slice ack must not drop invalidation for unrequested chunks");
        assertEquals(List.of(new MapRegionInvalidateS2C.Region(0, 0)), remaining.regions());

        // Acknowledging all visible chunks in the region clears the pending invalidation.
        publisher.invalidateRegion(0, 0, 0);
        publisher.acknowledge(player, new MapRegionViewReqC2S(
            2, 0, 0, List.of(
                new MapRegionViewReqC2S.RegionReq(0, 0, 0, 0, 13, 0, Long.MIN_VALUE),
                new MapRegionViewReqC2S.RegionReq(0, 0, 14, 0, 14, 0, Long.MIN_VALUE)
            )
        ));
        assertNull(publisher.poll(player));
    }

    @Test
    void newRegionChangeClearsAcknowledgedSlicesIncludingOffViewportOnes() {
        final UUID player = UUID.randomUUID();
        final MapRegionInvalidationPublisher publisher = new MapRegionInvalidationPublisher();
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 0, true, 0, 15, 0, 0
        ));
        publisher.invalidateRegion(0, 0, 0);
        publisher.acknowledge(player, new MapRegionViewReqC2S(
            1, 0, 0, List.of(new MapRegionViewReqC2S.RegionReq(0, 0, 0, 0, 7, 0, Long.MIN_VALUE))
        ));

        // Pan to the other half; the acknowledged half is now outside the viewport.
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 0, true, 8, 15, 0, 0
        ));
        publisher.invalidateRegion(0, 0, 0);

        // Panning back must publish again: the new change invalidated the old acknowledged slice.
        publisher.subscribe(player, new MapRegionSyncSubscribeC2S(
            0, 0, true, 0, 7, 0, 0
        ));
        final MapRegionInvalidateS2C invalidation = publisher.poll(player);
        assertNotNull(invalidation, "a new region change must clear all previous acknowledgements");
    }
}
