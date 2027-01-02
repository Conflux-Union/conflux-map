package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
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
 * a slot is free; the cheap channel books no slot but waits for upload room like any other
 * work; the upload term holds queued nodes until the mailbox drains; the teardown abandons
 * running composes at once.
 */
class TileSchedulerTest {

    private static AdmissionPolicy<TileKey> tiered() {
        return new AdmissionPolicy<TileKey>() {
            @Override
            public int tier(final TileNode<TileKey> node) {
                return node.demand;
            }

            @Override
            public int compare(final TileNode<TileKey> a, final TileNode<TileKey> b) {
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
            assertTrue(scheduler.request(new TileNode<TileKey>(busy)));
            assertTrue(source.awaitAdmitted(1, 5000));

            final TileKey low = key(0, 0, 1);
            final TileKey mid = key(0, 0, 2);
            final TileKey top = key(0, 0, 3);
            final TileNode<TileKey> lowNode = new TileNode<TileKey>(low);
            lowNode.demand = 2;
            final TileNode<TileKey> midNode = new TileNode<TileKey>(mid);
            midNode.demand = 1;
            final TileNode<TileKey> topNode = new TileNode<TileKey>(top);
            topNode.demand = 0;
            for (final TileNode<TileKey> node : List.of(lowNode, midNode, topNode)) {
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
        final TileNode<TileKey> node = new TileNode<TileKey>(key);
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
            assertTrue(scheduler.request(new TileNode<TileKey>(busy)));
            assertTrue(source.awaitAdmitted(1, 5000));

            final TileKey cheap = key(0, 1, 0);
            source.serve(cheap);
            source.makeCheap(cheap);
            final TileNode<TileKey> cheapNode = new TileNode<TileKey>(cheap);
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

    /** A full mailbox holds cheap work too: its result lands in the same upload queue. */
    @Test
    void cheapWorkWaitsForUploadRoom() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final UploadMailbox uploads = new UploadMailbox(key -> { });
            final TileScheduler scheduler = new TileScheduler(executors, uploads);
            scheduler.attachSource(source);

            for (int i = 0; i < UploadMailbox.CAPACITY; i++) {
                uploads.submit(TileUpdate.fullTile(key(0, 300 + i, 0), new int[0]));
            }
            assertEquals(UploadMailbox.CAPACITY, uploads.pending());

            final TileKey cheap = key(0, 50, 0);
            source.serve(cheap);
            source.makeCheap(cheap);
            final TileNode<TileKey> cheapNode = new TileNode<TileKey>(cheap);
            assertTrue(scheduler.request(cheapNode));
            assertEquals(0, source.admittedCount(), "a full mailbox holds cheap work too");
            assertEquals(TileNode.Work.QUEUED, cheapNode.work);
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

    /**
     * Freed upload room goes to the best queued node whatever its channel: a visible tile's
     * composition must not wait for a ring tile's re-shade.
     */
    @Test
    void freedUploadRoomGoesToTheBestQueuedNodeWhateverItsChannel() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final UploadMailbox uploads = new UploadMailbox(key -> { });
            final TileScheduler scheduler = new TileScheduler(executors, uploads);
            scheduler.attachSource(source);

            for (int i = 0; i < UploadMailbox.CAPACITY; i++) {
                uploads.submit(TileUpdate.fullTile(key(0, 300 + i, 0), new int[0]));
            }
            assertEquals(UploadMailbox.CAPACITY, uploads.pending());

            final TileKey reshade = key(0, 50, 0);
            final TileKey visible = key(0, 51, 0);
            source.serve(reshade);
            source.serve(visible);
            source.makeCheap(reshade);
            final TileNode<TileKey> reshadeNode = new TileNode<TileKey>(reshade);
            reshadeNode.demand = DemandRegistry.RING;
            final TileNode<TileKey> visibleNode = new TileNode<TileKey>(visible);
            visibleNode.demand = DemandRegistry.VIEWPORT;
            // The better-ranked node asks second: the queue, not the request order, decides.
            final CountDownLatch composing = new CountDownLatch(1);
            source.hold(visible, composing);
            assertTrue(scheduler.request(reshadeNode));
            assertTrue(scheduler.request(visibleNode));
            assertEquals(0, source.admittedCount(), "a full mailbox holds cheap work too");

            // One upload's worth of room goes to the visible composition; the cheap node waits
            // for the next one even though every other worker thread is idle.
            uploads.drain(1);
            scheduler.onUploadDrained();
            assertTrue(source.awaitAdmitted(1, 5000));
            assertEquals(List.of(visible), source.admittedOrder());
            assertEquals(TileNode.Work.QUEUED, reshadeNode.work);

            // The composition ends and frees its upload room: the re-shade follows.
            composing.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(List.of(visible, reshade), source.admittedOrder());
        } finally {
            executors.shutdown(5000);
        }
    }

    /**
     * The cheap channel's one privilege: with every worker slot taken, a cheap node still
     * composes ahead of the better-ranked node waiting for a slot.
     */
    @Test
    void aCheapNodeComposesWhileABetterRankedNodeWaitsForASlot() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final TileScheduler scheduler = new TileScheduler(executors, new UploadMailbox(key -> { }));
            scheduler.attachSource(source);

            final TileKey busy = key(0, 0, 0);
            source.serve(busy);
            final CountDownLatch hold = new CountDownLatch(1);
            source.hold(busy, hold);
            assertTrue(scheduler.request(new TileNode<TileKey>(busy)));
            assertTrue(source.awaitAdmitted(1, 5000));

            final TileKey visible = key(0, 1, 0);
            final TileKey reshade = key(0, 2, 0);
            source.serve(visible);
            source.serve(reshade);
            source.makeCheap(reshade);
            final TileNode<TileKey> visibleNode = new TileNode<TileKey>(visible);
            visibleNode.demand = DemandRegistry.VIEWPORT;
            final TileNode<TileKey> reshadeNode = new TileNode<TileKey>(reshade);
            reshadeNode.demand = DemandRegistry.RING;
            assertTrue(scheduler.request(visibleNode));
            assertEquals(TileNode.Work.QUEUED, visibleNode.work, "the only slot is taken");

            assertTrue(scheduler.request(reshadeNode));
            assertEquals(TileNode.Work.RUNNING, reshadeNode.work, "the cheap node books no slot");
            assertEquals(TileNode.Work.QUEUED, visibleNode.work,
                "the better-ranked node still waits for the slot it needs");

            // The held thread frees: the re-shade was queued on the pool ahead of the composition.
            hold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(List.of(busy, reshade, visible), source.admittedOrder());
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
            assertTrue(scheduler.request(new TileNode<TileKey>(heldKey)));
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
            assertTrue(scheduler.request(new TileNode<TileKey>(runningKey)));
            assertTrue(source.awaitAdmitted(1, 5000));

            final TileNode<TileKey> cancelled = new TileNode<TileKey>(key(0, 1, 0));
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
            assertTrue(scheduler.request(new TileNode<TileKey>(faultKey)));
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
            assertTrue(scheduler.request(new TileNode<TileKey>(deadKey)));
            assertTrue(source.awaitAdmitted(1, 5000));

            // The new session's first request cannot dispatch while the dead slot still counts.
            final TileKey newKey = key(0, 1, 0);
            source.serve(newKey);
            final TileNode<TileKey> newNode = new TileNode<TileKey>(newKey);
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
            assertTrue(scheduler.request(new TileNode<TileKey>(deadKey)));
            assertTrue(source.awaitAdmitted(1, 5000));

            // The session ends while the dead compose still runs; it returns after.
            scheduler.abandonRunning();
            deadHold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void requestBatchDispatchesCenterTileBeforeRowMajorCornerTilesOnIdlePool() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final PredictedAdmission admission = new PredictedAdmission();
            admission.setViewportRect(new ViewportRect(0, 0, 4, 0, 4));
            final FakeTileSource source = new FakeTileSource(admission);
            final TileScheduler<TileKey> scheduler =
                new TileScheduler<>(executors, new UploadMailbox(key -> { }));
            scheduler.attachSource(source);

            final List<TileNode<TileKey>> rowMajor = new ArrayList<>();
            for (int z = 0; z <= 4; z++) {
                for (int x = 0; x <= 4; x++) {
                    final TileKey k = key(0, x, z);
                    source.serve(k);
                    final TileNode<TileKey> node = new TileNode<>(k);
                    node.demand = DemandRegistry.URGENT | DemandRegistry.VIEWPORT;
                    rowMajor.add(node);
                }
            }
            // Hold the center tile so we can assert it was admitted first before corners.
            final TileKey center = key(0, 2, 2);
            final CountDownLatch holdCenter = new CountDownLatch(1);
            source.hold(center, holdCenter);

            scheduler.requestBatch(rowMajor);
            assertTrue(source.awaitAdmitted(1, 5000));
            assertEquals(List.of(center), source.admittedOrder(),
                "Batch admission must dispatch the viewport center first even when input is row-major");

            holdCenter.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(25, source.admittedCount());
        } finally {
            executors.shutdown(5000);
        }
    }
}
