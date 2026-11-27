package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The pyramid's node lifecycle under demand (plan §8 2b), driven end to end through
 * {@link FakeTileSource}: invariants I1, I2, I3, I4 and I7, the identity-versus-presentation
 * split of §3.3, the §3.7 upload back-pressure, and the R13 demand-lifetime surface. I5 is a
 * placeholder here - the real-plane coverage mask lands with the real plane in Step 3. Since
 * the Task 2.9 cutover {@code setDemand} is pure anchoring (Ruling R26): it creates no nodes
 * and queues no work; work enters through the per-slot entries ({@code demandTiles} /
 * {@code demandUrgent} / {@code requestTile}), which create nodes with no {@code serves()}
 * gate and grant their tier by entry point (Ruling R27). The GPU residency flags ({@code gpu}
 * / {@code uploadQueued}) are produced by the facade's texture callbacks from 2.9; the tests
 * write them directly to simulate an upload landing and an eviction.
 */
class TilePyramidTest {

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

    private static ViewportRect rect(final int lod, final int x0, final int x1, final int z0, final int z1) {
        return new ViewportRect(lod, x0, x1, z0, z1);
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

    /** One wired pyramid: fake source, shared mailbox, single plane bound. */
    private static final class Harness {
        final MapExecutors executors;
        final FakeTileSource source;
        final UploadMailbox uploads;
        final TileScheduler scheduler;
        final TilePyramid pyramid;

        Harness(final int workers) {
            executors = new MapExecutors(workers);
            source = new FakeTileSource(tiered());
            uploads = new UploadMailbox(key -> { });
            scheduler = new TileScheduler(executors, uploads);
            pyramid = new TilePyramid(scheduler, new InputEpochs());
            pyramid.bindUploads(uploads);
            pyramid.attachSource(source);
        }

        void shutdown() {
            executors.shutdown(5000);
        }
    }

    @Test
    void eventNeverCreatesNode() throws Exception {
        final Harness h = new Harness(2);
        try {
            // An event for a key nobody demanded creates nothing (P2/I7).
            h.source.serve(key(0, 99, 99));
            h.pyramid.markStale(key(0, 99, 99));
            assertTrue(h.pyramid.viewportKeysForTest().isEmpty());
            assertTrue(h.pyramid.isIdleForTest());

            // An event for a node whose demand ended leaves it alone as well.
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            final CountDownLatch hold = new CountDownLatch(1);
            h.source.hold(a, hold);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            h.pyramid.clearDemand("c");
            hold.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertTrue(h.pyramid.viewportKeysForTest().contains(a));

            h.pyramid.markStale(a);
            Thread.sleep(300);
            assertEquals(1, h.source.admittedCount());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void leavingViewportCancelsQueuedButKeepsRunning() throws Exception {
        final Harness h = new Harness(1);
        try {
            final TileKey a = key(0, 0, 0);
            final TileKey b = key(0, 1, 0);
            h.source.serve(a);
            h.source.serve(b);
            final CountDownLatch hold = new CountDownLatch(1);
            h.source.hold(a, hold);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            assertEquals(TileNode.Work.RUNNING, h.pyramid.nodeForTest(a).work);
            h.pyramid.demandTiles(List.of(b), DemandRegistry.VIEWPORT);
            assertEquals(TileNode.Work.QUEUED, h.pyramid.nodeForTest(b).work);

            h.pyramid.clearDemand("c");
            assertFalse(h.pyramid.viewportKeysForTest().contains(b));
            assertEquals(TileNode.Work.RUNNING, h.pyramid.nodeForTest(a).work);

            // RUNNING work outlives demand and still commits (I2).
            hold.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertEquals(1, h.uploads.pending());
            assertTrue(h.pyramid.nodeForTest(a).uploadQueued);
        } finally {
            h.shutdown();
        }
    }

    @Test
    void reentryRequeues() throws Exception {
        final Harness h = new Harness(1);
        try {
            // Occupy the only worker so the demanded tile stays queued.
            final TileKey blocker = key(0, 50, 50);
            h.source.serve(blocker);
            final CountDownLatch hold = new CountDownLatch(1);
            h.source.hold(blocker, hold);
            assertTrue(h.scheduler.request(new TileNode(blocker)));
            assertTrue(h.source.awaitAdmitted(1, 5000));

            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertEquals(TileNode.Work.QUEUED, h.pyramid.nodeForTest(a).work);

            h.pyramid.clearDemand("c");
            assertFalse(h.pyramid.viewportKeysForTest().contains(a));

            hold.countDown();
            assertTrue(awaitTrue(h.scheduler::isIdleForTest, 5000));
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.pyramid.viewportKeysForTest().contains(a));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertEquals(2, h.source.admittedCount());
            assertTrue(h.pyramid.current(a));
        } finally {
            h.shutdown();
        }
    }

    @Test
    void invalidateDuringRunRequeuesExactlyOnce() throws Exception {
        final Harness h = new Harness(2);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            final CountDownLatch hold = new CountDownLatch(1);
            h.source.hold(a, hold);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));

            // The input moves while the composition runs: the result still uploads, the node
            // stays stale (current() reads false), and I3 requeues it - exactly once. The
            // rerun is held mid-compose so the intermediate state is observable.
            h.pyramid.markStale(a);
            final CountDownLatch rerun = new CountDownLatch(1);
            h.source.hold(a, rerun);
            hold.countDown();
            assertTrue(h.source.awaitAdmitted(2, 5000));

            assertFalse(h.pyramid.current(a));
            assertTrue(h.pyramid.nodeForTest(a).uploadQueued);
            assertEquals(1, h.uploads.pending());

            // The rerun lands with fresh inputs and nothing runs a third time.
            rerun.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000), () -> {
                final TileNode d = h.pyramid.nodeForTest(a);
                return "rerun did not settle: work=" + d.work + " stale=" + d.stale
                    + " uploadQueued=" + d.uploadQueued + " gpu=" + d.gpu
                    + " pending=" + h.uploads.pending()
                    + " admitted=" + h.source.admittedCount()
                    + " current=" + h.pyramid.current(a);
            });
            assertTrue(h.pyramid.current(a));
            assertEquals(2, h.source.admittedCount());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void runningWorkFromEndedSessionIsDiscarded() throws Exception {
        final Harness h = new Harness(2);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            final CountDownLatch hold = new CountDownLatch(1);
            h.source.hold(a, hold);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));

            // The session (identity) ends mid-compose: the facade bumps every input domain,
            // so the running result's dispatch snapshot no longer matches - it is discarded.
            h.pyramid.invalidateAll(InputEpochs.Input.MAP_COLOR_STYLE);
            h.pyramid.invalidateAll(InputEpochs.Input.VOID_COLUMN_COLOR);
            h.pyramid.invalidateAll(InputEpochs.Input.LIGHTING);
            h.pyramid.invalidateAll(InputEpochs.Input.VIEW_MODE);
            hold.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));

            assertEquals(0, h.uploads.pending());
            assertFalse(h.pyramid.nodeForTest(a).uploadQueued);
            assertFalse(h.pyramid.current(a));
            assertEquals(1, h.source.admittedCount());

            // The next demand refresh composes again under the new inputs and lands.
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(2, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertEquals(1, h.uploads.pending());
            assertTrue(h.pyramid.current(a));
        } finally {
            h.shutdown();
        }
    }

    @Test
    void epochBumpNeedsNoSweep() throws Exception {
        final Harness h = new Harness(2);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));

            // Upload lands: the texture is resident and current.
            final TileNode node = h.pyramid.nodeForTest(a);
            node.gpu = true;
            node.uploadQueued = false;
            assertTrue(h.pyramid.current(a));

            // A presentation bump invalidates without touching any collection: currency
            // flips from the version comparison alone, and the next demand refresh
            // recomposes exactly once.
            h.pyramid.invalidateAll(InputEpochs.Input.LIGHTING);
            assertFalse(h.pyramid.current(a));

            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(2, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertTrue(h.pyramid.current(a));
            assertEquals(2, h.source.admittedCount());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void twoConsumersKeepBothViewportsCurrent() throws Exception {
        final Harness h = new Harness(2);
        try {
            final TileKey a = key(0, 0, 0);
            final TileKey b = key(0, 10, 10);
            h.source.serve(a);
            h.source.serve(b);
            // Two consumers publish their slots; each per-slot demand lives until the next
            // anchoring call, and a union slot keeps whatever bits the last publications gave.
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            h.pyramid.demandTiles(List.of(b), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(2, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertTrue(h.pyramid.current(a));
            assertTrue(h.pyramid.current(b));

            final TileNode nodeA = h.pyramid.nodeForTest(a);
            final TileNode nodeB = h.pyramid.nodeForTest(b);
            nodeA.gpu = true;
            nodeA.uploadQueued = false;
            nodeB.gpu = true;
            nodeB.uploadQueued = false;

            // The minimap goes away: its anchoring expires the per-slot entries, but a resident
            // node survives (I7), and the fullscreen consumer's republished slot is untouched.
            h.pyramid.clearDemand("minimap");
            h.pyramid.demandTiles(List.of(b), DemandRegistry.VIEWPORT);
            assertTrue(h.pyramid.current(a));
            assertTrue(h.pyramid.current(b));

            // Only the surviving consumer's tile recomposes on its own event.
            h.pyramid.markStale(b);
            assertTrue(h.source.awaitAdmitted(3, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertTrue(h.pyramid.current(b));
            assertTrue(h.pyramid.current(a));
            assertTrue(h.pyramid.viewportKeysForTest().contains(a));
            assertTrue(h.pyramid.viewportKeysForTest().contains(b));
        } finally {
            h.shutdown();
        }
    }

    @Test
    void incrementalResultOnEvictedNodeIsDroppedAndRefetchedAsFull() throws Exception {
        final Harness h = new Harness(1);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            final CountDownLatch hold = new CountDownLatch(1);
            h.source.hold(a, hold);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));

            // The texture is evicted while the incremental composition runs (I1).
            final TileNode node = h.pyramid.nodeForTest(a);
            node.gpu = false;
            node.pendingWork = new Object();
            hold.countDown();
            assertTrue(h.source.awaitAdmitted(2, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));

            assertNull(node.pendingWork);
            assertEquals(1, h.uploads.pending());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void uploadBackpressureHoldsQueuedNodes() throws Exception {
        final Harness h = new Harness(4);
        try {
            // Fill the shared mailbox to capacity: §3.7's upload term blocks every dispatch.
            for (int i = 0; i < UploadMailbox.CAPACITY; i++) {
                h.uploads.submit(TileUpdate.fullTile(key(0, 300 + i, 0), new int[0]));
            }
            assertEquals(UploadMailbox.CAPACITY, h.uploads.pending());

            for (int x = 0; x < 4; x++) {
                h.source.serve(key(0, x, 0));
            }
            final java.util.List<TileKey> row = new java.util.ArrayList<>();
            for (int x = 0; x < 4; x++) {
                row.add(key(0, x, 0));
            }
            h.pyramid.demandTiles(row, DemandRegistry.VIEWPORT);
            Thread.sleep(300);
            assertEquals(0, h.source.admittedCount());
            assertFalse(h.pyramid.isIdleForTest());

            // Freed upload room admits exactly one composition; the refilled term holds the rest.
            h.uploads.drain(1);
            h.scheduler.onUploadDrained();
            assertTrue(h.source.awaitAdmitted(1, 5000));
            Thread.sleep(300);
            assertEquals(1, h.source.admittedCount());
            assertEquals(UploadMailbox.CAPACITY, h.uploads.pending());
            assertFalse(h.pyramid.isIdleForTest());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void commitEnqueuesUnderTheNodeDemandTier() throws Exception {
        final Harness h = new Harness(1);
        try {
            // The preload ring composes at RING demand; I4's enqueue must carry that tier so
            // the visible band keeps beating ring pixels (risk R6's drain order).
            final TileKey ring = key(0, 9, 0);
            h.source.serve(ring);
            h.pyramid.demandTiles(List.of(ring), DemandRegistry.RING);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertEquals(1, h.uploads.pending());

            // A later tier-less submission (the real plane's pump shape) is visible work.
            final TileKey visible = key(0, 0, 0);
            h.uploads.submit(TileUpdate.fullTile(visible, new int[0]));

            final java.util.List<TileUpdate> drained = h.uploads.drain(1);
            assertEquals(1, drained.size());
            assertEquals(visible, drained.get(0).key());
            assertEquals(1, h.uploads.pending());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void nodeIsRemovedWhenForgottenAndIdle() throws Exception {
        // A cancelled queued node is removed at once (I7).
        final Harness queued = new Harness(1);
        try {
            final TileKey blocker = key(0, 50, 50);
            queued.source.serve(blocker);
            final CountDownLatch hold = new CountDownLatch(1);
            queued.source.hold(blocker, hold);
            assertTrue(queued.scheduler.request(new TileNode(blocker)));
            assertTrue(queued.source.awaitAdmitted(1, 5000));

            final TileKey a = key(0, 0, 0);
            queued.source.serve(a);
            queued.pyramid.demandTiles(java.util.List.of(a), DemandRegistry.VIEWPORT);
            assertEquals(TileNode.Work.QUEUED, queued.pyramid.nodeForTest(a).work);
            queued.pyramid.clearDemand("c");
            assertFalse(queued.pyramid.viewportKeysForTest().contains(a));
            hold.countDown();
        } finally {
            queued.shutdown();
        }

        // A finished node survives until its upload lands and its texture is evicted; the
        // next demand diff with no demand, no work, and no texture removes it.
        final Harness finished = new Harness(2);
        try {
            final TileKey a = key(0, 0, 0);
            finished.source.serve(a);
            final CountDownLatch hold = new CountDownLatch(1);
            finished.source.hold(a, hold);
            finished.pyramid.demandTiles(java.util.List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(finished.source.awaitAdmitted(1, 5000));
            finished.pyramid.clearDemand("c");
            hold.countDown();
            assertTrue(awaitTrue(finished.pyramid::isIdleForTest, 5000));
            assertTrue(finished.pyramid.viewportKeysForTest().contains(a));

            final TileNode node = finished.pyramid.nodeForTest(a);
            node.gpu = true;
            node.uploadQueued = false;
            finished.pyramid.clearDemand("c");
            assertTrue(finished.pyramid.viewportKeysForTest().contains(a));

            node.gpu = false;
            finished.pyramid.clearDemand("c");
            assertFalse(finished.pyramid.viewportKeysForTest().contains(a));
        } finally {
            finished.shutdown();
        }
    }

    @Test
    void demandedTracksViewportLifetime() throws Exception {
        final Harness h = new Harness(1);
        try {
            final TileKey a = key(0, 0, 0);
            final TileKey ring = key(0, 2, 0);
            h.pyramid.setDemand("c", rect(0, 0, 1, 0, 1));
            assertTrue(h.pyramid.demanded(a));
            assertFalse(h.pyramid.demanded(ring));

            h.pyramid.setDemand("c", rect(0, 10, 11, 10, 11));
            assertFalse(h.pyramid.demanded(a));
            h.pyramid.setDemand("c", rect(0, 0, 1, 0, 1));
            assertTrue(h.pyramid.demanded(a));

            // Union over consumers: one leaving does not end a slot the other still covers.
            h.pyramid.clearDemand("c");
            h.pyramid.setDemand("minimap", rect(0, 0, 0, 0, 0));
            h.pyramid.setDemand("fullscreen", rect(0, 10, 10, 10, 10));
            assertTrue(h.pyramid.demanded(a));
            h.pyramid.clearDemand("minimap");
            assertFalse(h.pyramid.demanded(a));
            h.pyramid.clearDemand("fullscreen");
            assertFalse(h.pyramid.demanded(a));
        } finally {
            h.shutdown();
        }
    }

    @Test
    void anchoringCreatesNoNodesAndQueuesNoWork() throws Exception {
        final Harness h = new Harness(2);
        try {
            h.source.serve(key(0, 0, 0));
            h.source.serve(key(0, 1, 0));
            h.pyramid.setDemand("c", rect(0, 0, 1, 0, 1));
            // Ruling R26: the rect only anchors demand geometry; every slot's work enters
            // through a per-slot entry.
            assertTrue(h.pyramid.viewportKeysForTest().isEmpty());
            assertTrue(h.pyramid.isIdleForTest());
            assertEquals(0, h.source.admittedCount());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void perSlotEntriesCreateNodesWithoutServesAndGrantTheirTier() throws Exception {
        final Harness h = new Harness(2);
        try {
            // Neither key is served by the source; the per-slot entries create their nodes
            // regardless (Ruling R27), and the tier is the entry point's (Ruling R27.2).
            final TileKey viewed = key(0, 0, 0);
            final TileKey ring = key(0, 5, 0);
            h.pyramid.setDemand("c", rect(0, 0, 1, 0, 1));
            h.pyramid.demandTiles(List.of(viewed), DemandRegistry.VIEWPORT);
            h.pyramid.demandTiles(List.of(ring), DemandRegistry.RING);
            assertEquals(DemandRegistry.VIEWPORT, h.pyramid.nodeForTest(viewed).demand);
            assertEquals(DemandRegistry.RING, h.pyramid.nodeForTest(ring).demand);
            assertTrue(h.source.awaitAdmitted(2, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertTrue(h.pyramid.current(viewed));
            assertTrue(h.pyramid.current(ring));
        } finally {
            h.shutdown();
        }
    }

    @Test
    void anchoringExpiresPerSlotDemandAndPrunesTheNode() throws Exception {
        final Harness h = new Harness(1);
        try {
            // Occupy the only worker so the demanded tile stays queued.
            final TileKey blocker = key(0, 50, 50);
            h.source.serve(blocker);
            final CountDownLatch hold = new CountDownLatch(1);
            h.source.hold(blocker, hold);
            assertTrue(h.scheduler.request(new TileNode(blocker)));
            assertTrue(h.source.awaitAdmitted(1, 5000));

            final TileKey a = key(0, 0, 0);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertEquals(TileNode.Work.QUEUED, h.pyramid.nodeForTest(a).work);

            // The next anchoring expires the per-slot entry: I2 cancels the queued node, I7
            // removes it (no texture, no upload in flight).
            h.pyramid.setDemand("c", rect(0, 20, 21, 20, 21));
            assertFalse(h.pyramid.viewportKeysForTest().contains(a));
            assertTrue(h.pyramid.queuedKeysForTest().isEmpty());
            hold.countDown();
        } finally {
            h.shutdown();
        }
    }

    @Test
    void urgentEntryReworksAnIdleResidentNode() throws Exception {
        final Harness h = new Harness(2);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            final TileNode node = h.pyramid.nodeForTest(a);
            node.gpu = true;
            node.uploadQueued = false;
            assertTrue(h.pyramid.current(a));

            // Ruling R29: an idle node re-published as URGENT is stale-and-requeued exactly
            // once, even though it holds a fresh texture; the rerun lands current again.
            h.pyramid.demandUrgent(List.of(a));
            assertEquals(DemandRegistry.URGENT, h.pyramid.nodeForTest(a).demand & DemandRegistry.URGENT);
            assertTrue(h.source.awaitAdmitted(2, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertTrue(h.pyramid.current(a));
            assertEquals(2, h.source.admittedCount());
        } finally {
            h.shutdown();
        }
    }

    @Test
    void requestTileReworksAnIdleResidentNodeAndStaysIdempotentWhileRunning() throws Exception {
        final Harness h = new Harness(1);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            h.pyramid.requestTile(a);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            final TileNode node = h.pyramid.nodeForTest(a);
            node.gpu = true;
            node.uploadQueued = false;

            // Idle: the rework authority requeues a fresh resident node (Ruling R29).
            final CountDownLatch hold = new CountDownLatch(1);
            h.source.hold(a, hold);
            h.pyramid.requestTile(a);
            assertTrue(h.source.awaitAdmitted(2, 5000));
            assertEquals(TileNode.Work.RUNNING, node.work);

            // Running: the same request is idempotent - no third composition either.
            h.pyramid.requestTile(a);
            hold.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertTrue(h.pyramid.current(a));
            assertEquals(2, h.source.admittedCount());
        } finally {
            h.shutdown();
        }
    }

    /**
     * The key-unique queue invariant behind the wave party: a staged key parked in the pending
     * table must hold exactly one entry there, and a later dispatch pass must not enroll it a
     * second time next to its parked entry. Two queue positions for one key would register the
     * key in two staged waves (or hand one wave a duplicate member), so a party index loses its
     * attender and the wave barrier waits forever - the gated gametest stall this pins.
     */
    @Test
    void aParkedStagedKeyStaysASingleQueueEntryAcrossEntries() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        final FakeTileSource plain = new FakeTileSource(tiered());
        final StagingFake source = new StagingFake(plain);
        final UploadMailbox uploads = new UploadMailbox(ignored -> { });
        final TileScheduler scheduler = new TileScheduler(executors, uploads);
        final TilePyramid pyramid = new TilePyramid(scheduler, new InputEpochs());
        pyramid.bindUploads(uploads);
        pyramid.attachSource(source);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            // The held composition keeps the scheduler busy (one of the two workers), so a
            // single-key entry's staged candidate parks instead of dispatching. The held key's
            // layer is not stageable, so its own composition goes out as a single.
            final TileKey held = new TileKey(
                WorldIdentity.NONE, DimensionId.OVERWORLD, "hold", 0, 9, 9);
            plain.serve(held);
            plain.hold(held, release);
            pyramid.requestTile(held);
            assertTrue(plain.awaitAdmitted(1, 5000));

            final TileKey parked = key(0, 0, 0);
            pyramid.requestTile(parked);
            pyramid.requestTile(parked);   // the renderer's retry of the same slot
            assertEquals(
                Map.of("terrain@0", List.of(parked)),
                pyramid.pendingStagedForTest(),
                "one key, one parked entry - however often its slot is re-requested"
            );

            // A later batch pass listing the parked key must leave it to the parked entry's
            // flush instead of enrolling it into a second staged registration.
            final TileKey other = key(0, 1, 0);
            pyramid.demandTiles(List.of(parked, other), DemandRegistry.VIEWPORT);
            final Set<TileKey> parkedNow = new HashSet<>();
            for (final List<TileKey> group : pyramid.pendingStagedForTest().values()) {
                assertTrue(Collections.disjoint(parkedNow, group), "a key parked twice");
                parkedNow.addAll(group);
            }
            for (final List<TileKey> group : source.stagedGroups) {
                assertTrue(Collections.disjoint(parkedNow, group), "a key parked and staged");
            }

            release.countDown();
            // The batch pass's single is dispatched asynchronously: under load the flush
            // below can win the race and admit the parked key first. Wait for `other` to
            // land so the flush stays last.
            assertTrue(awaitTrue(() -> plain.admittedOrder().contains(other), 5000));
            pyramid.flushPendingStaged();
            assertTrue(awaitTrue(pyramid::isIdleForTest, 5000));
            // Dispatch order: the held single first, then the batch pass's other (the parked
            // key is skipped), and the parked key when the explicit flush lets it out.
            assertEquals(List.of(held, other, parked), plain.admittedOrder());
        } finally {
            release.countDown();
            executors.shutdown(5000);
        }
    }

    /**
     * The §3.11 lock rule behind the assembly pass, pinned (Ruling R24): the pyramid
     * classifies the dispatch candidates through the source's {@code stageable} outside its
     * own monitor. A source that took a lock of its own inside the query would otherwise
     * invert the one-way order against the worker path (source monitor → pyramid monitor in
     * {@code beginCompose}).
     */
    @Test
    void theAssemblyPassQueriesStageableOutsideThePyramidMonitor() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        final FakeTileSource plain = new FakeTileSource(tiered());
        final UploadMailbox uploads = new UploadMailbox(ignored -> { });
        final TileScheduler scheduler = new TileScheduler(executors, uploads);
        final TilePyramid pyramid = new TilePyramid(scheduler, new InputEpochs());
        pyramid.bindUploads(uploads);
        final LockObservingSource observed = new LockObservingSource(plain, pyramid);
        pyramid.attachSource(observed);
        try {
            final TileKey a = key(0, 0, 0);
            plain.serve(a);
            pyramid.requestTile(a);
            assertTrue(observed.stageableCalls.get() >= 1,
                "the assembly pass must consult the source about staging");
            assertFalse(observed.stageableUnderLock,
                "stageable must run outside the pyramid monitor (§3.11): a source taking its"
                    + " own lock in the query would invert the lock order against the worker"
                    + " path");
            assertTrue(plain.awaitAdmitted(1, 5000));
            assertTrue(awaitTrue(pyramid::isIdleForTest, 5000));
        } finally {
            executors.shutdown(5000);
        }
    }

    /**
     * The commit's I4 refresh requeue must ask the source's cheap probe outside the pyramid
     * monitor (§3.11): the commit holds the monitor while it settles the result, and the
     * requeue's {@code cheapFor} evaluation runs after that critical section - a source
     * taking its own lock in the probe would invert the lock order against the worker path.
     */
    @Test
    void theCommitRequeueEvaluatesCheapForOutsideThePyramidMonitor() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        final FakeTileSource plain = new FakeTileSource(tiered());
        final UploadMailbox uploads = new UploadMailbox(ignored -> { });
        final TileScheduler scheduler = new TileScheduler(executors, uploads);
        final TilePyramid pyramid = new TilePyramid(scheduler, new InputEpochs());
        pyramid.bindUploads(uploads);
        final LockObservingSource observed = new LockObservingSource(plain, pyramid);
        pyramid.attachSource(observed);
        try {
            final TileKey a = key(0, 0, 0);
            plain.serve(a);
            final CountDownLatch hold = new CountDownLatch(1);
            plain.hold(a, hold);
            pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(plain.awaitAdmitted(1, 5000));

            // The input moves while the composition runs; the commit's requeue then asks the
            // cheap probe for the refresh composition's channel.
            pyramid.markStale(a);
            hold.countDown();
            assertTrue(plain.awaitAdmitted(2, 5000));
            assertTrue(awaitTrue(pyramid::isIdleForTest, 5000));
            assertTrue(observed.cheapForCalls.get() >= 2,
                "the requeue must re-run the cheap probe for the refresh composition");
            assertFalse(observed.cheapForUnderLock,
                "the commit's requeue must evaluate cheapFor outside the pyramid monitor"
                    + " (§3.11): the commit holds the monitor, and a source taking its own"
                    + " lock in the probe would invert the lock order against the worker path");
            assertTrue(pyramid.current(a));
        } finally {
            executors.shutdown(5000);
        }
    }

    /** The fake with staging turned on: delegates composition, records the groups handed over. */
    private static final class StagingFake implements TileSource {
        private final FakeTileSource inner;
        final List<List<TileKey>> stagedGroups = new ArrayList<>();

        private StagingFake(final FakeTileSource inner) {
            this.inner = inner;
        }

        @Override
        public boolean stageable(final TileNode node) {
            return "terrain".equals(node.key.layerId());
        }

        @Override
        public void stageWave(final List<TileNode> members) {
            final List<TileKey> keys = new ArrayList<>(members.size());
            for (final TileNode member : members) {
                keys.add(member.key);
            }
            stagedGroups.add(keys);
        }

        @Override
        public boolean serves(final TileKey key) {
            return inner.serves(key);
        }

        @Override
        public boolean isCurrent(final TileNode node) {
            return inner.isCurrent(node);
        }

        @Override
        public TileUpdate compose(final TileNode node) {
            return inner.compose(node);
        }

        @Override
        public AdmissionPolicy admission() {
            return inner.admission();
        }
    }

    /**
     * The lock-timing observation wrapper (§3.11): delegates everything to a fake and records,
     * per query callback, whether it ran under the pyramid's monitor - the pin for the
     * "the source is only ever called outside it" contract.
     */
    private static final class LockObservingSource implements TileSource {
        private final FakeTileSource inner;
        private final TilePyramid pyramid;
        final AtomicInteger stageableCalls = new AtomicInteger();
        final AtomicInteger cheapForCalls = new AtomicInteger();
        volatile boolean stageableUnderLock;
        volatile boolean cheapForUnderLock;

        private LockObservingSource(final FakeTileSource inner, final TilePyramid pyramid) {
            this.inner = inner;
            this.pyramid = pyramid;
        }

        @Override
        public boolean stageable(final TileNode node) {
            stageableCalls.incrementAndGet();
            if (Thread.holdsLock(pyramid)) {
                stageableUnderLock = true;
            }
            return inner.stageable(node);
        }

        @Override
        public boolean cheapFor(final TileNode node) {
            cheapForCalls.incrementAndGet();
            if (Thread.holdsLock(pyramid)) {
                cheapForUnderLock = true;
            }
            return inner.cheapFor(node);
        }

        @Override
        public boolean serves(final TileKey key) {
            return inner.serves(key);
        }

        @Override
        public boolean isCurrent(final TileNode node) {
            return inner.isCurrent(node);
        }

        @Override
        public TileUpdate compose(final TileNode node) {
            return inner.compose(node);
        }

        @Override
        public AdmissionPolicy admission() {
            return inner.admission();
        }
    }
}
