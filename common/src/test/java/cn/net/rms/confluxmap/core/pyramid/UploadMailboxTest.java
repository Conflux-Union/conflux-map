package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The shared mailbox's tier split: the drain returns urgent/viewport-tier updates before
 * ring-band ones, so prefetch uploads cannot queue ahead of visible tiles inside one
 * {@code UPLOADS_PER_FRAME} pass (the split changes which updates a pass returns, not how
 * often it runs). Bands keep submission order; the tier-less submits (no tier passed)
 * count as visible work.
 */
class UploadMailboxTest {

    @Test
    void drainPrefersHigherTierUpdates() {
        final UploadMailbox mailbox = new UploadMailbox(ignored -> { });
        // Ring entries submitted first: the drain still returns the visible band ahead of them.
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

    @Test
    void anEvictionIsNotifiedAtOnceOrByTheCallerAfterItsCriticalSection() {
        final List<TileCacheKey> notified = new ArrayList<>();
        final UploadMailbox mailbox = new UploadMailbox(notified::add);
        for (int i = 0; i < UploadMailbox.CAPACITY; i++) {
            mailbox.submit(full(key(10, i)));
        }
        mailbox.submit(full(key(11, 0)));
        assertEquals(List.of(key(10, 0)), notified, "submit notifies what it evicts");

        // A caller holding a lock the recompose re-enters splits the two halves.
        notified.clear();
        final List<TileCacheKey> evicted = mailbox.enqueue(full(key(11, 1)), DemandRegistry.VIEWPORT);
        assertEquals(List.of(key(10, 1)), evicted, "enqueue reports what it dropped");
        assertEquals(UploadMailbox.CAPACITY, mailbox.pending());
        assertTrue(notified.isEmpty(), "enqueue holds the notification back");

        mailbox.notifyEvicted(evicted);
        assertEquals(List.of(key(10, 1)), notified);
    }

    private static TileUpdate full(final TileKey key) {
        return TileUpdate.fullTile(key, new int[0]);
    }

    private static List<TileKey> keys(final List<TileUpdate> updates) {
        return updates.stream().map(TileUpdate::world2dKey).toList();
    }

    private static TileKey key(final int tileX, final int tileZ) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain", 0, tileX, tileZ);
    }
}
