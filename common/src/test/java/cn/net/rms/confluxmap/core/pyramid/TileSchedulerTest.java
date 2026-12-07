package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The scheduler mechanism's capacity, cheap channel, back-pressure, and cancel/abandon
 * paths, driven through {@link FakeTileSource}: admission admits by the source's policy while
 * a slot is free; the cheap channel runs past full capacity without booking a slot; the upload
 * term holds queued nodes until the mailbox drains; the teardown abandons running composes at
 * once.
 */
class TileSchedulerTest {

    private static AdmissionPolicy tiered() {
        return new AdmissionPolicy() {
            @Override
            public int tier(final TileNode node) {
                return node.demand;
            }

            @Override
            public int compare(final TileNode a, final TileNode b) {
                int c = Integer.compare(a.key.lod(), b.key.lod());
                if (c == 0) {
                    c = Integer.compare(a.key.tileX(), b.key.tileX());
                }
                if (c == 0) {
                    c = Integer.compare(a.key.tileZ(), b.key.tileZ());
                }
                return c;
            }
        };
    }

    private static TileKey key(final int lod, final int tileX, final int tileZ) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain", lod, tileX, tileZ);
    }

    private static boolean awaitTrue(final BooleanSupplier condition, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(5);
        }
        return true;
    }

    @Test
    void aQueuedNodeWaitsForAFreeSlotAndAdmitsInAdmissionOrder() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final TileScheduler scheduler = new TileScheduler(executors, new UploadMailbox(key -> { }));
            scheduler.attachSource(source);

            final TileKey busy = key(0, 0, 0);
            source.serve(busy);
            final CountDownLatch hold = new CountDownLatch(1);
            source.hold(busy, hold);
            assertTrue(scheduler.request(new TileNode(busy)));
            assertTrue(source.awaitAdmitted(1, 5000));

            final TileKey low = key(0, 0, 1);
            final TileKey mid = key(0, 0, 2);
            final TileKey top = key(0, 0, 3);
            final TileNode lowNode = new TileNode(low);
            lowNode.demand = 2;
            final TileNode midNode = new TileNode(mid);
            midNode.demand = 1;
            final TileNode topNode = new TileNode(top);
            topNode.demand = 0;
            for (final TileNode node : List.of(lowNode, midNode, topNode)) {
                source.serve(node.key);
                assertTrue(scheduler.request(node));
            }
            assertEquals(1, source.admittedCount(), "a node is never handed to a full pool");

            hold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(List.of(busy, top, mid, low), source.admittedOrder(),
                "the best node goes first whenever a slot frees");
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void aDispatchRejectedByAShutDownPoolReleasesTheNode() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        executors.shutdown(500L);
        final FakeTileSource source = new FakeTileSource(tiered());
        final TileScheduler scheduler = new TileScheduler(executors, new UploadMailbox(key -> { }));
        scheduler.attachSource(source);

        final TileKey key = key(0, 7, 0);
        source.serve(key);
        final TileNode node = new TileNode(key);
        assertTrue(scheduler.request(node));

        assertEquals(TileNode.Work.IDLE, node.work);
        assertTrue(scheduler.isQuiescent());
    }

    @Test
    void cheapWorkIsAdmittedWhileEveryTileThreadIsBusy() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final TileScheduler scheduler = new TileScheduler(executors, new UploadMailbox(key -> { }));
            scheduler.attachSource(source);

            final TileKey busy = key(0, 0, 0);
            source.serve(busy);
            final CountDownLatch hold = new CountDownLatch(1);
            source.hold(busy, hold);
            assertTrue(scheduler.request(new TileNode(busy)));
            assertTrue(source.awaitAdmitted(1, 5000));

            final TileKey cheap = key(0, 1, 0);
            source.serve(cheap);
            source.makeCheap(cheap);
            final TileNode cheapNode = new TileNode(cheap);
            assertTrue(scheduler.request(cheapNode));
            assertEquals(TileNode.Work.RUNNING, cheapNode.work,
                "the cheap channel does not wait for a composition slot");
            assertTrue(scheduler.runningKeysForTest().contains(cheap));

            hold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(List.of(busy, cheap), source.admittedOrder());
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void uploadBackpressureHoldsQueuedNodes() throws Exception {
        final MapExecutors executors = new MapExecutors(4);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final UploadMailbox uploads = new UploadMailbox(key -> { });
            final TileScheduler scheduler = new TileScheduler(executors, uploads);
            scheduler.attachSource(source);

            // Fill the shared mailbox to capacity: the upload term blocks any new dispatch.
            // Distinct keys - the mailbox merges per key and would collapse repeats to one.
            for (int i = 0; i < UploadMailbox.CAPACITY; i++) {
                uploads.submit(TileUpdate.fullTile(key(0, 300 + i, 0), new int[0]));
            }
            assertEquals(UploadMailbox.CAPACITY, uploads.pending());

            final TileKey heldKey = key(0, 50, 0);
            source.serve(heldKey);
            assertTrue(scheduler.request(new TileNode(heldKey)));
            assertEquals(0, source.admittedCount());
            assertFalse(scheduler.isQuiescent());

            // Freed upload room releases the back-pressure; the refilled term admits exactly one.
            uploads.drain(1);
            scheduler.onUploadDrained();
            assertTrue(source.awaitAdmitted(1, 5000));
            assertEquals(1, source.admittedCount());
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void cancelIfQueuedReleasesTheSlotBeforeDispatch() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final TileScheduler scheduler = new TileScheduler(executors, new UploadMailbox(key -> { }));
            scheduler.attachSource(source);

            final TileKey runningKey = key(0, 0, 0);
            source.serve(runningKey);
            final CountDownLatch hold = new CountDownLatch(1);
            source.hold(runningKey, hold);
            assertTrue(scheduler.request(new TileNode(runningKey)));
            assertTrue(source.awaitAdmitted(1, 5000));

            final TileNode cancelled = new TileNode(key(0, 1, 0));
            source.serve(cancelled.key);
            assertTrue(scheduler.request(cancelled));
            assertEquals(TileNode.Work.QUEUED, cancelled.work);

            scheduler.cancelIfQueued(cancelled);
            assertEquals(TileNode.Work.IDLE, cancelled.work);

            hold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(1, source.admittedCount());
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void abandonedComposeFreesTheSlotWithoutUploading() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final UploadMailbox uploads = new UploadMailbox(key -> { });
            final TileScheduler scheduler = new TileScheduler(executors, uploads);
            scheduler.attachSource(source);

            final TileKey faultKey = key(0, 3, 0);
            source.serve(faultKey);
            source.fault(faultKey);
            assertTrue(scheduler.request(new TileNode(faultKey)));
            assertTrue(source.awaitAdmitted(1, 5000));
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(0, uploads.pending());
        } finally {
            executors.shutdown(5000);
        }
    }

    /**
     * The session teardown's reclaim. A dead session's compose occupying a slot stops counting
     * against admission the moment the session ends - the new session's queued request admits
     * at once instead of waiting for the dead compose's worker - and the dead compose's return
     * settles the scheduler quiet without touching the new session's state.
     */
    @Test
    void sessionTeardownReclaimsTheDeadSlotAndAdmitsNewWorkAtOnce() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final UploadMailbox uploads = new UploadMailbox(key -> { });
            final TileScheduler scheduler = new TileScheduler(executors, uploads);
            scheduler.attachSource(source);

            // The dead session's compose occupies the only slot, held open past the session end.
            final TileKey deadKey = key(0, 0, 0);
            source.serve(deadKey);
            final CountDownLatch deadHold = new CountDownLatch(1);
            source.hold(deadKey, deadHold);
            assertTrue(scheduler.request(new TileNode(deadKey)));
            assertTrue(source.awaitAdmitted(1, 5000));

            // The new session's first request cannot dispatch while the dead slot still counts.
            final TileKey newKey = key(0, 1, 0);
            source.serve(newKey);
            final TileNode newNode = new TileNode(newKey);
            assertTrue(scheduler.request(newNode));
            assertFalse(scheduler.runningKeysForTest().contains(newKey),
                "the pool is full; the new session's request waits for a slot");

            // The session ends: the dead slot stops counting, and the queued request admits.
            scheduler.abandonRunning();
            assertTrue(awaitTrue(() -> scheduler.runningKeysForTest().contains(newKey), 5000),
                "the new session's work must admit immediately after the session change; a"
                    + " dead session's slot must not hold it");

            // The dead compose returns after the reclaim; the scheduler settles quiet.
            deadHold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
        } finally {
            executors.shutdown(5000);
        }
    }

    /**
     * The reclaim's settle half on its own: a compose abandoned by the session teardown
     * returns after the teardown and leaves the scheduler quiet - no node still counts as
     * running once the dead compose's finish lands.
     */
    @Test
    void aComposeAbandonedBySessionTeardownSettlesTheSchedulerQuietly() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final UploadMailbox uploads = new UploadMailbox(key -> { });
            final TileScheduler scheduler = new TileScheduler(executors, uploads);
            scheduler.attachSource(source);

            final TileKey deadKey = key(0, 0, 0);
            source.serve(deadKey);
            final CountDownLatch deadHold = new CountDownLatch(1);
            source.hold(deadKey, deadHold);
            assertTrue(scheduler.request(new TileNode(deadKey)));
            assertTrue(source.awaitAdmitted(1, 5000));

            // The session ends while the dead compose still runs; it returns after.
            scheduler.abandonRunning();
            deadHold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
        } finally {
            executors.shutdown(5000);
        }
    }
}
