package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * {@link TilePyramid#discardQueuedUploads}: the mailbox drop and the matching nodes'
 * {@code uploadQueued} clears land as one step, the other plane's queued uploads stay, and the
 * freed room re-pumps the compositions that upload back-pressure had parked.
 */
class TilePyramidDiscardQueuedUploadsTest {

    private static TileKey key(final String layer, final int tileX) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, layer, 0, tileX, 0);
    }

    /**
     * Wired like {@code TileService}: every bus callback reaches this plane's own pyramid and
     * scheduler.
     */
    private static final class Plane implements TilePlane {
        private final String layer;
        private final TileUploadBus bus;
        private final FakeTileSource source;
        private final TileScheduler<TileKey> scheduler;
        private final TilePyramid<TileKey> pyramid;
        /** Nodes the discard should release, checked when the bus announces freed room. */
        private List<TileKey> watched = List.of();
        private boolean freedUnderPyramidMonitor;
        private boolean freedUnderMailboxMonitor;
        private boolean watchedNodesClearedWhenFreed;
        private int pendingWhenFreed;

        Plane(final String layer, final TileUploadBus bus, final MapExecutors executors) {
            this.layer = layer;
            this.bus = bus;
            this.source = new FakeTileSource(new RealAdmission());
            this.scheduler = new TileScheduler<>(executors, bus.mailbox());
            this.pyramid = new TilePyramid<>(scheduler, new InputEpochs());
            pyramid.bindUploads(bus.mailbox());
            pyramid.attachSource(source);
        }

        @Override
        public boolean owns(final TileCacheKey key) {
            return key instanceof TileKey && ((TileKey) key).planeId().equals(layer);
        }

        @Override
        public void requestTile(final TileCacheKey key) {
            pyramid.requestTile((TileKey) key);
        }

        @Override
        public void onUploadsDrained(final List<TileUpdate> drained) {
            for (final TileUpdate update : drained) {
                if (owns(update.key())) {
                    pyramid.uploadLanded(update.world2dKey());
                }
            }
            scheduler.onUploadDrained();
        }

        @Override
        public void onUploadDisplaced(final TileCacheKey key) {
            pyramid.requestTile((TileKey) key);
        }

        @Override
        public void onUploadCapacityFreed() {
            freedUnderPyramidMonitor = Thread.holdsLock(pyramid);
            freedUnderMailboxMonitor = Thread.holdsLock(bus.mailbox());
            watchedNodesClearedWhenFreed = watched.stream()
                .allMatch(key -> !pyramid.node(key).uploadQueued);
            pendingWhenFreed = bus.mailbox().pending();
            scheduler.onUploadDrained();
        }

        @Override
        public void onTileEvicted(final TileCacheKey key) {
            pyramid.textureEvicted((TileKey) key);
        }
    }

    @Test
    void discardingQueuedUploadsReleasesTheirNodesAndTheParkedCompositions() throws Exception {
        final TileUploadBus bus = new TileUploadBus();
        final MapExecutors executors = new MapExecutors(2);
        final Plane real = new Plane("surface", bus, executors);
        final Plane predicted = new Plane("surface!pred", bus, executors);
        bus.registerPlane(real);
        bus.registerPlane(predicted);
        try {
            final List<TileKey> stale = List.of(
                key("surface", 0), key("surface", 1), key("surface", 2), key("surface", 3)
            );
            final List<TileKey> parked = List.of(
                key("surface", 10), key("surface", 11), key("surface", 12), key("surface", 13)
            );
            final TileKey predictedTile = key("surface!pred", 0);
            real.pyramid.demandTiles(stale, DemandRegistry.VIEWPORT);
            predicted.pyramid.demandTiles(List.of(predictedTile), DemandRegistry.VIEWPORT);
            assertTrue(
                settles(() -> real.pyramid.isIdleForTest() && predicted.pyramid.isIdleForTest()),
                "the first compositions never settled"
            );
            assertEquals(5, bus.mailbox().pending());

            // A full mailbox parks the next real tiles behind upload back-pressure.
            for (int i = 0; i < UploadMailbox.CAPACITY - 5; i++) {
                bus.mailbox().submit(TileUpdate.fullTile(key("foreign", i), new int[0]));
            }
            real.pyramid.demandTiles(parked, DemandRegistry.VIEWPORT);
            assertEquals(UploadMailbox.CAPACITY, bus.mailbox().pending());
            assertEquals(4, real.source.admittedCount(), "nothing composes into a full mailbox");
            real.watched = stale;

            final List<TileCacheKey> dropped = real.pyramid.discardQueuedUploads(bus, real::owns);

            assertEquals(Set.copyOf(stale), Set.copyOf(dropped));
            for (final TileKey key : stale) {
                assertFalse(
                    real.pyramid.node(key).uploadQueued,
                    key + " must stop waiting on the upload that will never land"
                );
            }
            assertTrue(
                predicted.pyramid.node(predictedTile).uploadQueued,
                "the other plane's queued upload stays"
            );
            assertEquals(UploadMailbox.CAPACITY - stale.size(), real.pendingWhenFreed);
            assertTrue(
                real.watchedNodesClearedWhenFreed,
                "the re-pump must not find a node still waiting on a dropped upload"
            );
            assertFalse(
                real.freedUnderPyramidMonitor,
                "freed capacity was announced under the discarding pyramid's monitor"
            );
            assertFalse(
                real.freedUnderMailboxMonitor,
                "freed capacity was announced under the mailbox monitor"
            );

            // No drain ran: the freed room alone re-pumps the parked tiles.
            assertTrue(
                settles(real.pyramid::isIdleForTest),
                "the parked tiles never composed after the discard"
            );
            assertEquals(8, real.source.admittedCount());
            final Set<TileKey> queued = new HashSet<>();
            for (final TileUpdate update : bus.mailbox().drain(UploadMailbox.CAPACITY)) {
                queued.add(update.world2dKey());
            }
            assertTrue(queued.containsAll(parked));
            assertTrue(queued.contains(predictedTile));
            assertTrue(
                queued.stream().noneMatch(stale::contains),
                "a discarded upload comes back only through a new request"
            );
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
