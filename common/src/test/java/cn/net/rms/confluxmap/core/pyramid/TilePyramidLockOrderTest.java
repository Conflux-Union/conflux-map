package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The monitor order across the two planes. Both pyramids commit into one shared
 * {@link UploadMailbox}, so a commit evicting the other plane's tile calls back into the other
 * pyramid. That callback must run outside the committing pyramid's monitor: two commits each
 * holding their own pyramid and waiting for the other's deadlock, and the render thread's next
 * upload landing joins them. The observation is the real lock state at the callback, as
 * {@code Thread.holdsLock} reports it.
 */
class TilePyramidLockOrderTest {

    private static TileKey key(final String layer, final int tileX) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, layer, 0, tileX, 0);
    }

    @Test
    void anEvictionNotifiesTheOtherPlaneOutsideTheCommittingPyramidsMonitor() throws Exception {
        // The callback is the facade's recompose: the evicted key goes back to the plane that
        // composes it. It also records whether its thread holds a pyramid monitor there.
        final List<TilePyramid> pyramids = new ArrayList<>();
        final Map<TileKey, TilePyramid> planes = new HashMap<>();
        final List<Boolean> callbackUnderPyramidMonitor = new ArrayList<>();
        final UploadMailbox uploads = new UploadMailbox(key -> {
            callbackUnderPyramidMonitor.add(pyramids.stream().anyMatch(Thread::holdsLock));
            final TilePyramid owner = planes.get(key);
            if (owner != null) {
                owner.requestTile(key);
            }
        });
        final MapExecutors executors = new MapExecutors(2);
        final TileScheduler realScheduler = new TileScheduler(executors, uploads);
        final TileScheduler predictedScheduler = new TileScheduler(executors, uploads);
        final TilePyramid real = new TilePyramid(realScheduler, new InputEpochs());
        final TilePyramid predicted = new TilePyramid(predictedScheduler, new InputEpochs());
        pyramids.add(real);
        pyramids.add(predicted);
        try {
            real.bindUploads(uploads);
            real.attachSource(new FakeTileSource(new RealAdmission()));
            predicted.bindUploads(uploads);
            predicted.attachSource(new FakeTileSource(new PredictedAdmission()));

            final TileKey oldestPredicted = key("surface!pred", 0);
            final TileKey freshReal = key("surface", 1);
            // Both planes compose once: the nodes exist, current, for the commit below.
            real.demandTiles(List.of(freshReal), DemandRegistry.VIEWPORT);
            predicted.demandTiles(List.of(oldestPredicted), DemandRegistry.VIEWPORT);
            assertTrue(settles(() -> real.isIdleForTest() && predicted.isIdleForTest()),
                "the first compositions never settled");

            // A full mailbox whose oldest entry is the other plane's tile.
            uploads.drain(UploadMailbox.CAPACITY);
            uploads.submit(TileUpdate.fullTile(oldestPredicted, new int[0]));
            for (int i = 0; i < UploadMailbox.CAPACITY - 1; i++) {
                uploads.submit(TileUpdate.fullTile(key("filler", i), new int[0]));
            }
            assertEquals(UploadMailbox.CAPACITY, uploads.pending());
            planes.put(oldestPredicted, predicted);

            real.commit(real.node(freshReal), TileUpdate.fullTile(freshReal, new int[0]), false);

            assertEquals(List.of(false), callbackUnderPyramidMonitor,
                "the eviction callback ran under a pyramid monitor");

            final Set<TileKey> queued = new HashSet<>();
            for (final TileUpdate update : uploads.drain(UploadMailbox.CAPACITY)) {
                queued.add(update.world2dKey());
            }
            assertEquals(UploadMailbox.CAPACITY, queued.size());
            assertTrue(queued.contains(freshReal), "the commit's upload must be queued");
            assertFalse(queued.contains(oldestPredicted),
                "the evicted tile must have left the queue");

            // The drained room is what lets the evicted tile recompose on its own plane.
            predictedScheduler.onUploadDrained();
            assertTrue(settles(predicted::isIdleForTest),
                "the evicted tile's recomposition never settled");
            final Set<TileKey> recomposed = new HashSet<>();
            for (final TileUpdate update : uploads.drain(UploadMailbox.CAPACITY)) {
                recomposed.add(update.world2dKey());
            }
            assertEquals(Set.of(oldestPredicted), recomposed,
                "the evicted tile must be handed back to the plane that composes it");
        } finally {
            executors.shutdown(5000);
        }
    }

    private static boolean settles(final BooleanSupplier condition) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(5);
        }
        return true;
    }
}
