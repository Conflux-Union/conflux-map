package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The shared mailbox's tier split (plan §8 2c last clause, risk R6): the drain returns
 * urgent/viewport-tier updates before ring-band ones, so prefetch uploads can no longer queue
 * ahead of visible tiles inside one {@code UPLOADS_PER_FRAME} pass (Ruling R7 - the split
 * changes which updates a pass returns, not how often it runs). Bands keep submission order;
 * the legacy tier-less submits (the real plane's pump, which only composes viewport tiles)
 * count as visible work.
 */
class UploadMailboxTest {

    @Test
    void drainPrefersHigherTierUpdates() {
        final UploadMailbox mailbox = new UploadMailbox(ignored -> { });
        // Ring entries submitted first: under the old FIFO drain they would come back first.
        mailbox.submit(full(key(10, 0)), DemandRegistry.RING);
        mailbox.submit(full(key(10, 1)), DemandRegistry.RING);
        mailbox.submit(full(key(10, 2)));
        mailbox.submit(full(key(10, 3)), DemandRegistry.VIEWPORT);
        mailbox.submit(full(key(10, 4)), DemandRegistry.URGENT);

        assertEquals(
            List.of(key(10, 2), key(10, 3), key(10, 4)),
            keys(mailbox.drain(3)),
            "the visible band drains first, in submission order, tier-less submits included"
        );

        // Re-submitting a queued key under a higher tier moves the merged entry forward.
        mailbox.submit(full(key(10, 0)), DemandRegistry.URGENT);
        assertEquals(List.of(key(10, 0)), keys(mailbox.drain(1)));
        assertEquals(List.of(key(10, 1)), keys(mailbox.drain(4)));
        assertEquals(0, mailbox.pending());
    }

    private static TileUpdate full(final TileKey key) {
        return TileUpdate.fullTile(key, new int[0]);
    }

    private static List<TileKey> keys(final List<TileUpdate> updates) {
        return updates.stream().map(TileUpdate::key).toList();
    }

    private static TileKey key(final int tileX, final int tileZ) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain", 0, tileX, tileZ);
    }
}
