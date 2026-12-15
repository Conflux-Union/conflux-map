package cn.net.rms.confluxmap.mc.net;

import static org.junit.jupiter.api.Assertions.*;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import cn.net.rms.confluxmap.server.ChunkTimingService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class ChunkTimingClientTest {
    @Test
    void retainsValidSnapshotAcrossSlowServerWindowsAndClearsOnRevocation() {
        final List<LoadStateSubscribeC2S> sent = new ArrayList<>();
        final ChunkTimingClient client = new ChunkTimingClient(
            () -> true,
            dim -> DimensionId.OVERWORLD.equals(dim) ? 0 : -1,
            req -> {
                sent.add(req);
                return true;
            }
        );

        assertTrue(client.available());
        client.update(DimensionId.OVERWORLD, 10, 20);
        assertEquals(1, sent.size());
        final int subId = sent.get(0).subscriptionId();

        // Stale subscription ids are ignored; matching snapshot stays live without wall-clock flicker.
        client.accept(new TimingSnapshotS2C(subId + 99, List.of(new TimingSnapshotS2C.Entry(10, 20, 500))));
        assertNull(client.snapshot());

        final TimingSnapshotS2C valid = new TimingSnapshotS2C(subId, List.of(new TimingSnapshotS2C.Entry(10, 20, 750)));
        client.accept(valid);
        assertSame(valid, client.snapshot());

        // Small pan inside the 4-chunk margin does not re-subscribe or wipe the snapshot.
        client.update(DimensionId.OVERWORLD, 12, 22);
        assertEquals(1, sent.size());
        assertSame(valid, client.snapshot());

        // Server revocation sentinel clears snapshot and marks timings unavailable until reconnect.
        client.accept(new TimingSnapshotS2C(ChunkTimingService.REVOKED_SUBSCRIPTION_ID, List.of()));
        assertNull(client.snapshot());
        assertFalse(client.available());

        client.resetOnDisconnect();
        assertTrue(client.available());
    }

    @Test
    void sessionResetCancelsTheOldSubscriptionAndClearsRevocation() {
        final List<LoadStateSubscribeC2S> sent = new ArrayList<>();
        final ChunkTimingClient client = new ChunkTimingClient(
            () -> true,
            dim -> DimensionId.OVERWORLD.equals(dim) ? 0 : -1,
            req -> {
                sent.add(req);
                return true;
            }
        );
        client.update(DimensionId.OVERWORLD, 10, 20);
        final int firstId = sent.get(0).subscriptionId();

        client.onSessionChanged();

        assertEquals(2, sent.size());
        assertFalse(sent.get(1).active());
        assertEquals(firstId, sent.get(1).subscriptionId());

        client.update(DimensionId.OVERWORLD, 10, 20);
        final int secondId = sent.get(2).subscriptionId();
        client.accept(new TimingSnapshotS2C(ChunkTimingService.REVOKED_SUBSCRIPTION_ID, List.of()));
        assertFalse(client.available());
        client.onSessionChanged();
        assertTrue(client.available());
        assertEquals(3, sent.size(), "revocation already removed the server subscription");
        client.update(DimensionId.OVERWORLD, 10, 20);
        assertEquals(4, sent.size());
        assertTrue(sent.get(3).active());
        assertNotEquals(secondId, sent.get(3).subscriptionId());
    }

    @Test
    void lateRevocationWithoutActiveSubscriptionIsIgnored() {
        final List<LoadStateSubscribeC2S> sent = new ArrayList<>();
        final ChunkTimingClient client = new ChunkTimingClient(
            () -> true,
            dim -> 0,
            req -> {
                sent.add(req);
                return true;
            }
        );
        client.accept(new TimingSnapshotS2C(ChunkTimingService.REVOKED_SUBSCRIPTION_ID, List.of()));
        assertTrue(client.available());
    }

    @Test
    void playerEntityReplacementResubscribesWithoutPermissionRevocation() {
        final List<LoadStateSubscribeC2S> sent = new ArrayList<>();
        final Object[] player = {new Object()};
        final ChunkTimingClient client = new ChunkTimingClient(
            () -> true,
            dim -> 0,
            req -> {
                sent.add(req);
                return true;
            },
            () -> player[0]
        );
        client.update(DimensionId.OVERWORLD, 10, 20);
        assertEquals(1, sent.size());
        final int firstId = sent.get(0).subscriptionId();

        player[0] = new Object();
        client.update(DimensionId.OVERWORLD, 10, 20);

        assertEquals(2, sent.size());
        assertTrue(sent.get(1).active());
        assertNotEquals(firstId, sent.get(1).subscriptionId());
        assertTrue(client.available(), "entity replacement must not look like a permission revocation");
    }

    @Test
    void handshakeResetDropsStaleSubscriptionAndResubscribes() {
        final List<LoadStateSubscribeC2S> sent = new ArrayList<>();
        final ChunkTimingClient client = new ChunkTimingClient(
            () -> true,
            dim -> 0,
            req -> {
                sent.add(req);
                return true;
            }
        );
        client.update(DimensionId.OVERWORLD, 10, 20);
        client.onHandshake();
        client.update(DimensionId.OVERWORLD, 10, 20);
        assertEquals(2, sent.size());
        assertTrue(sent.get(1).active());
    }
}
