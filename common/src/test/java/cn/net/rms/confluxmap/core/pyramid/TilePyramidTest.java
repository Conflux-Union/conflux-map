package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The pyramid's node lifecycle under demand, driven end to end through {@link FakeTileSource}:
 * invariants I1, I2, I3, I4 and I7, the identity-versus-presentation split, the upload
 * back-pressure, and the demand-lifetime surface. I5's coverage mask lives on the texture entry and
 * has its own suite ({@code RegionCoverageMaskTest}); it is not exercised here. {@code setDemand}
 * is pure anchoring: it creates no nodes and queues no work; work enters through the per-slot
 * entries ({@code demandTiles} / {@code demandUrgent} / {@code requestTile}), which create nodes
 * with no {@code serves()} gate and grant their tier by entry point. The GPU residency flags
 * ({@code gpu} / {@code uploadQueued}) are produced by the facade's texture callbacks; the tests
 * write them directly to simulate an upload landing and an eviction.
 */
class TilePyramidTest {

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
        final AtomicInteger evictions = new AtomicInteger();

        Harness(final int workers) {
            executors = new MapExecutors(workers);
            source = new FakeTileSource(tiered());
            uploads = new UploadMailbox(this::onEvicted);
            scheduler = new TileScheduler(executors, uploads);
            pyramid = new TilePyramid(scheduler, new InputEpochs());
            pyramid.bindUploads(uploads);
            pyramid.attachSource(source);
        }

        /** The production wiring: an evicted key is re-requested on its owning pyramid. */
        private void onEvicted(final TileCacheKey key) {
            evictions.incrementAndGet();
            if (key instanceof TileKey) {
                pyramid.requestTile((TileKey) key);
            }
        }

        void shutdown() {
            executors.shutdown(5000);
        }
    }

    /** A row of {@code tiles} cache-served keys: every composition takes the cheap channel. */
    private static List<TileKey> cheapRow(final Harness h, final int tiles) {
        final List<TileKey> row = new java.util.ArrayList<>(tiles);
        for (int x = 0; x < tiles; x++) {
            final TileKey key = key(0, x, 0);
            h.source.serve(key);
            h.source.makeCheap(key);
            row.add(key);
        }
        return row;
    }

    @Test
    void eventNeverCreatesNode() throws Exception {
        final Harness h = new Harness(2);
        try {
            // An event for a key nobody demanded creates nothing (I7).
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
            assertEquals(TileNode.Work.RUNNING, h.pyramid.node(a).work);
            h.pyramid.demandTiles(List.of(b), DemandRegistry.VIEWPORT);
            assertEquals(TileNode.Work.QUEUED, h.pyramid.node(b).work);

            h.pyramid.clearDemand("c");
            assertFalse(h.pyramid.viewportKeysForTest().contains(b));
            assertEquals(TileNode.Work.RUNNING, h.pyramid.node(a).work);

            // RUNNING work outlives demand and still commits (I2).
            hold.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertEquals(1, h.uploads.pending());
            assertTrue(h.pyramid.node(a).uploadQueued);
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
            assertEquals(TileNode.Work.QUEUED, h.pyramid.node(a).work);

            h.pyramid.clearDemand("c");
            assertFalse(h.pyramid.viewportKeysForTest().contains(a));

            hold.countDown();
            assertTrue(awaitTrue(h.scheduler::isQuiescent, 5000));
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
        final CountDownLatch hold = new CountDownLatch(1);
        final CountDownLatch rerun = new CountDownLatch(1);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            h.source.hold(a, hold);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));

            // The input moves while the composition runs: the result still uploads, the node
            // stays stale (current() reads false), and I3 requeues it - exactly once. The
            // rerun is held mid-compose so the intermediate state is observable.
            h.pyramid.markStale(a);
            h.source.hold(a, rerun);
            hold.countDown();
            assertTrue(h.source.awaitAdmitted(2, 5000));

            // Only the original worker can run this barrier while the refresh is held.
            h.executors.tiles().submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertEquals(TileNode.Work.RUNNING, h.pyramid.node(a).work);
            assertFalse(h.scheduler.isQuiescent());
            assertFalse(h.pyramid.current(a));
            assertTrue(h.pyramid.node(a).uploadQueued);
            assertEquals(1, h.uploads.pending());

            // The rerun lands with fresh inputs and nothing runs a third time.
            rerun.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000), () -> {
                final TileNode d = h.pyramid.node(a);
                return "rerun did not settle: work=" + d.work + " stale=" + d.stale
                    + " uploadQueued=" + d.uploadQueued + " gpu=" + d.gpu
                    + " pending=" + h.uploads.pending()
                    + " admitted=" + h.source.admittedCount()
                    + " current=" + h.pyramid.current(a);
            });
            assertTrue(h.pyramid.current(a));
            assertEquals(2, h.source.admittedCount());
        } finally {
            hold.countDown();
            rerun.countDown();
            h.shutdown();
        }
    }

    @Test
    void refreshWaitsForRunningComposeBeforeStartingOnAFreeWorker() throws Exception {
        final Harness h = new Harness(2);
        final CountDownLatch hold = new CountDownLatch(1);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            h.source.hold(a, hold);
            h.pyramid.demandTiles(List.of(a), DemandRegistry.VIEWPORT);
            assertTrue(h.source.awaitAdmitted(1, 5000));

            final TileNode<TileKey> node = h.pyramid.node(a);
            h.pyramid.markStale(a);
            h.scheduler.queueRefresh(node);
            // A second worker and upload slots are free, but the running compose still owns the node.
            h.scheduler.onUploadDrained();
            h.executors.tiles().submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertEquals(TileNode.Work.QUEUED, node.work);
            assertEquals(1, h.source.admittedCount());

            hold.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertEquals(2, h.source.admittedCount());
            assertTrue(h.pyramid.current(a));
        } finally {
            hold.countDown();
            h.shutdown();
        }
    }

    @Test
    void aRefreshBlockedByTheLastUploadCanStillBeCancelled() throws Exception {
        final Harness h = new Harness(1);
        final CountDownLatch hold = new CountDownLatch(1);
        try {
            for (int i = 1; i < UploadMailbox.CAPACITY; i++) {
                h.uploads.submit(TileUpdate.fullTile(key(0, i, 0), new int[0]));
            }
            final TileKey a = key(0, 0, 0);
            h.source.hold(a, hold);
            h.pyramid.requestTile(a);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            h.pyramid.markStale(a);
            hold.countDown();
            // The single worker has finished the original compose and filled the mailbox.
            h.executors.tiles().submit(() -> { }).get(5, TimeUnit.SECONDS);
            assertEquals(UploadMailbox.CAPACITY, h.uploads.pending());
            assertEquals(TileNode.Work.QUEUED, h.pyramid.node(a).work);

            h.pyramid.clearDemand("c");
            assertTrue(h.scheduler.isQuiescent());
            h.uploads.drain(1);
            h.scheduler.onUploadDrained();
            assertTrue(h.scheduler.isQuiescent());
            assertEquals(1, h.source.admittedCount());
        } finally {
            hold.countDown();
            h.shutdown();
        }
    }

    @Test
    void leavingDuringAStaleComposeDefersTheRefreshUntilReentry() throws Exception {
        final Harness h = new Harness(1);
        final CountDownLatch hold = new CountDownLatch(1);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.hold(a, hold);
            h.pyramid.setDemand("c", rect(0, 0, 0, 0, 0));
            h.pyramid.requestTile(a);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            h.pyramid.markStale(a);
            h.pyramid.clearDemand("c");
            hold.countDown();
            assertTrue(awaitTrue(h.scheduler::isQuiescent, 5000));
            assertEquals(1, h.source.admittedCount());
            assertEquals(1, h.uploads.drain(1).size());
            h.pyramid.uploadLanded(a);
            assertFalse(h.pyramid.current(a));

            h.pyramid.setDemand("c", rect(0, 0, 0, 0, 0));
            assertTrue(awaitTrue(h.scheduler::isQuiescent, 5000));
            assertEquals(2, h.source.admittedCount());
            assertTrue(h.pyramid.current(a));
        } finally {
            hold.countDown();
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
            assertFalse(h.pyramid.node(a).uploadQueued);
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
            final TileNode<TileKey> node = h.pyramid.node(a);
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

            final TileNode<TileKey> nodeA = h.pyramid.node(a);
            final TileNode<TileKey> nodeB = h.pyramid.node(b);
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
            final TileNode<TileKey> node = h.pyramid.node(a);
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
            // Fill the shared mailbox to capacity: the upload term blocks every dispatch.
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

    /**
     * A burst of re-shades must never evict its own uploads: the eviction callback would
     * re-request every dropped tile onto the same channel. Here nothing drains, so the
     * compositions in flight fill the queue and the rest wait.
     */
    @Test
    void cheapWorkStopsAtTheMailboxCapacityInsteadOfEvictingItsOwnUploads() throws Exception {
        final Harness h = new Harness(2);
        try {
            h.pyramid.demandTiles(cheapRow(h, UploadMailbox.CAPACITY + 12), DemandRegistry.VIEWPORT);

            assertTrue(awaitTrue(() -> h.uploads.pending() == UploadMailbox.CAPACITY, 5000));
            Thread.sleep(300);
            assertEquals(UploadMailbox.CAPACITY, h.source.admittedCount(),
                "one composition per queued upload: a full queue starts nothing and evicts nothing");
            assertEquals(0, h.evictions.get());
        } finally {
            h.shutdown();
        }
    }

    /**
     * The same burst with the render thread draining eight uploads a frame: the queued re-shades
     * resume as room frees, and every tile composes exactly once.
     */
    @Test
    void drainedUploadRoomResumesQueuedCheapWorkWithoutRecomposing() throws Exception {
        final Harness h = new Harness(2);
        try {
            final int tiles = UploadMailbox.CAPACITY + 12;
            h.pyramid.demandTiles(cheapRow(h, tiles), DemandRegistry.VIEWPORT);

            boolean settled = false;
            for (int frame = 0; frame < 100 && !settled; frame++) {
                for (final TileUpdate update : h.uploads.drain(8)) {
                    h.pyramid.uploadLanded(update.world2dKey());
                }
                h.scheduler.onUploadDrained();
                settled = h.uploads.pending() == 0 && h.pyramid.isIdleForTest();
                if (!settled) {
                    Thread.sleep(5);
                }
            }
            assertTrue(settled, "the re-shade must settle once every upload landed");
            assertEquals(tiles, h.source.admittedCount());
            assertEquals(0, h.evictions.get());
            for (int x = 0; x < tiles; x++) {
                final TileNode<TileKey> node = h.pyramid.node(key(0, x, 0));
                assertTrue(node.gpu && !node.stale && !node.uploadQueued, "tile " + x + " must land");
            }
        } finally {
            h.shutdown();
        }
    }

    @Test
    void commitEnqueuesUnderTheNodeDemandTier() throws Exception {
        final Harness h = new Harness(1);
        try {
            // The preload ring composes at RING demand; I4's enqueue must carry that tier so
            // the visible band keeps beating ring pixels in the drain order.
            final TileKey ring = key(0, 9, 0);
            h.source.serve(ring);
            h.pyramid.demandTiles(List.of(ring), DemandRegistry.RING);
            assertTrue(h.source.awaitAdmitted(1, 5000));
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertEquals(1, h.uploads.pending());

            // A later tier-less submission (no demand tier passed) is visible work.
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
            assertEquals(TileNode.Work.QUEUED, queued.pyramid.node(a).work);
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

            final TileNode<TileKey> node = finished.pyramid.node(a);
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
            // The rect only anchors demand geometry; every slot's work enters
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
            // regardless, and the tier is the entry point's.
            final TileKey viewed = key(0, 0, 0);
            final TileKey ring = key(0, 5, 0);
            h.pyramid.setDemand("c", rect(0, 0, 1, 0, 1));
            h.pyramid.demandTiles(List.of(viewed), DemandRegistry.VIEWPORT);
            h.pyramid.demandTiles(List.of(ring), DemandRegistry.RING);
            assertEquals(DemandRegistry.VIEWPORT, h.pyramid.node(viewed).demand);
            assertEquals(DemandRegistry.RING, h.pyramid.node(ring).demand);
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
            assertEquals(TileNode.Work.QUEUED, h.pyramid.node(a).work);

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
            final TileNode<TileKey> node = h.pyramid.node(a);
            node.gpu = true;
            node.uploadQueued = false;
            assertTrue(h.pyramid.current(a));

            // An idle node re-published as URGENT is stale-and-requeued exactly
            // once, even though it holds a fresh texture; the rerun lands current again.
            h.pyramid.demandUrgent(List.of(a));
            assertEquals(DemandRegistry.URGENT, h.pyramid.node(a).demand & DemandRegistry.URGENT);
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
            final TileNode<TileKey> node = h.pyramid.node(a);
            node.gpu = true;
            node.uploadQueued = false;

            // Idle: the rework authority requeues a fresh resident node.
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
     * The commit's I4 refresh requeue must ask the source's cheap probe outside the pyramid
     * monitor: the commit holds the monitor while it settles the result, and the
     * requeue's {@code cheapFor} evaluation runs after that critical section - a source
     * taking its own lock in the probe would invert the lock order against the worker path.
     */
    @Test
    void staleComposeFinishAfterClearAllDoesNotReleaseNewCompositionOnSameKey() throws Exception {
        final Harness h = new Harness(2);
        try {
            final TileKey a = key(0, 0, 0);
            h.source.serve(a);
            final CountDownLatch oldHold = new CountDownLatch(1);
            final CountDownLatch newHold = new CountDownLatch(1);
            h.source.holdNext(a, oldHold);
            h.pyramid.requestTile(a);
            assertTrue(h.source.awaitAdmitted(1, 5000));

            h.pyramid.clearAll();
            h.source.holdNext(a, newHold);
            h.pyramid.requestTile(a);
            assertTrue(h.source.awaitAdmitted(2, 5000));

            oldHold.countDown();
            assertTrue(h.source.awaitReturned(1, 5000));
            Thread.sleep(20);
            assertFalse(
                h.pyramid.current(a),
                "an old worker's finish must not clear the new session's composing state"
            );

            newHold.countDown();
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 5000));
            assertTrue(h.pyramid.current(a));
        } finally {
            h.shutdown();
        }
    }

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

    /**
     * The lock-timing observation wrapper: delegates everything to a fake and records,
     * per query callback, whether it ran under the pyramid's monitor - the pin for the
     * "the source is only ever called outside it" contract.
     */
    private static final class LockObservingSource implements TileSource<TileKey> {
        private final FakeTileSource inner;
        private final TilePyramid pyramid;
        final AtomicInteger cheapForCalls = new AtomicInteger();
        volatile boolean cheapForUnderLock;

        private LockObservingSource(final FakeTileSource inner, final TilePyramid pyramid) {
            this.inner = inner;
            this.pyramid = pyramid;
        }

        @Override
        public boolean cheapFor(final TileNode<TileKey> node) {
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
        public boolean isCurrent(final TileNode<TileKey> node) {
            return inner.isCurrent(node);
        }

        @Override
        public TileUpdate compose(final TileNode<TileKey> node) {
            return inner.compose(node);
        }

        @Override
        public AdmissionPolicy<TileKey> admission() {
            return inner.admission();
        }
    }
}
