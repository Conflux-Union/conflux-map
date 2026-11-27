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
 * The scheduler mechanism's wave ledger, cheap channel, back-pressure, and cancel/abandon
 * paths, driven through {@link FakeTileSource}: the wave ledger books a dispatched wave's
 * slots as one row until its LAST member finishes; the cheap channel runs past a full ledger
 * without touching it; §3.7's upload term holds queued nodes until the mailbox drains.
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

    /** A full wave of 8 members, every member blocked on its own latch once compose is entered. */
    private static List<CountDownLatch> holdWaveOf8(final FakeTileSource source, final List<TileNode> members) {
        final List<CountDownLatch> holds = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            final TileKey waveKey = key(0, 100 + i, 0);
            source.serve(waveKey);
            final CountDownLatch hold = new CountDownLatch(1);
            source.hold(waveKey, hold);
            holds.add(hold);
            members.add(new TileNode(waveKey));
        }
        return holds;
    }

    @Test
    void waveLedgerMatchesReservedSlots() throws Exception {
        final MapExecutors executors = new MapExecutors(8);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final TileScheduler scheduler = new TileScheduler(executors, new UploadMailbox(key -> { }));
            scheduler.attachSource(source);

            final List<TileNode> members = new ArrayList<>();
            final List<CountDownLatch> holds = holdWaveOf8(source, members);

            assertTrue(scheduler.requestWave(members));
            assertTrue(source.awaitAdmitted(8, 5000));

            // Dispatched as one: the ledger row books all 8 slots; held only counts finishes.
            assertEquals(8, scheduler.reservedWaveSlotsForTest());
            assertEquals(0, scheduler.heldWaveSlotsForTest());
            assertFalse(scheduler.isQuiescent());

            // A staggered finish moves remaining→held one member at a time; the row survives.
            for (int finished = 1; finished < 8; finished++) {
                final int held = finished;
                holds.get(finished - 1).countDown();
                assertTrue(awaitTrue(() -> scheduler.heldWaveSlotsForTest() == held, 5000),
                    "member " + finished + " did not move its slot to held");
                assertEquals(8, scheduler.reservedWaveSlotsForTest());
            }

            // The last member drops the row: remaining==0 is the only exit.
            holds.get(7).countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(0, scheduler.reservedWaveSlotsForTest());
            assertEquals(0, scheduler.heldWaveSlotsForTest());
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void cheapWorkIsAdmittedWhileWaveSlotsAreFull() throws Exception {
        final MapExecutors executors = new MapExecutors(8);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final TileScheduler scheduler = new TileScheduler(executors, new UploadMailbox(key -> { }));
            scheduler.attachSource(source);

            final List<TileNode> members = new ArrayList<>();
            final List<CountDownLatch> holds = holdWaveOf8(source, members);
            assertTrue(scheduler.requestWave(members));
            assertTrue(source.awaitAdmitted(8, 5000));
            assertEquals(8, scheduler.reservedWaveSlotsForTest());

            final TileKey cheapKey = key(0, 200, 0);
            source.serve(cheapKey);
            source.makeCheap(cheapKey);
            assertTrue(scheduler.request(new TileNode(cheapKey)));

            // The wave saturates the pool; free one member so the cheap task can run. It was
            // dispatched at request time - the cheap channel never queued behind the ledger.
            holds.get(0).countDown();
            assertTrue(source.awaitAdmitted(9, 5000));
            assertEquals(cheapKey, source.admittedOrder().get(8));
            assertEquals(8, scheduler.reservedWaveSlotsForTest());
            assertEquals(1, scheduler.heldWaveSlotsForTest());

            for (int i = 1; i < 8; i++) {
                holds.get(i).countDown();
            }
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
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

            // Fill the shared mailbox to capacity: §3.7's upload term blocks any new dispatch.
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
     * The staged composition's party guard reads {@code sameWaveInFlight} to decide whether a
     * registered group's members are all still dispatched members of one live wave, so the
     * membership must persist from dispatch until each member's own finish - a wave reads whole
     * while its members run, shrinks one member per staggered finish, and reads empty once the
     * last one releases. (The guard dissolves a registration whose live count falls short of
     * its member list; that is the composed side of this pin.)
     */
    /**
     * Ruling R36: the session teardown's reclaim. A dead session's compose occupying a slot
     * stops counting against admission the moment the session ends - the new session's queued
     * request admits at once instead of waiting for the dead compose's worker - and the dead
     * composition's late result is dropped on return instead of uploading into the new session.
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
            scheduler.clearWaves();
            assertTrue(awaitTrue(() -> scheduler.runningKeysForTest().contains(newKey), 5000),
                "the new session's work must admit immediately after the session change; a"
                    + " dead session's slot must not hold it");

            // The dead compose's late result is dropped without effect; the new session's commits.
            deadHold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(1, uploads.pending(), "only the new session's result may upload");
            assertEquals(newKey, uploads.drain(1).get(0).key(),
                "the uploaded result must be the new session's, never the dead session's");
        } finally {
            executors.shutdown(5000);
        }
    }

    /** R36's drop half on its own: the abandoned compose returns a result after the session ended. */
    @Test
    void aLateResultFromTheAbandonedSessionIsDroppedWithoutEffect() throws Exception {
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

            // The session ends while the dead compose still runs; its result returns after.
            scheduler.clearWaves();
            deadHold.countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(0, uploads.pending(),
                "the dead session's late result must be dropped, not uploaded");
        } finally {
            executors.shutdown(5000);
        }
    }

    @Test
    void waveMembershipPersistsUntilEachMemberFinishes() throws Exception {
        final MapExecutors executors = new MapExecutors(3);
        try {
            final FakeTileSource source = new FakeTileSource(tiered());
            final TileScheduler scheduler = new TileScheduler(executors, new UploadMailbox(key -> { }));
            scheduler.attachSource(source);

            final List<TileNode> members = new ArrayList<>();
            final List<TileKey> keys = new ArrayList<>();
            final List<CountDownLatch> holds = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                final TileKey waveKey = key(0, 300 + i, 0);
                source.serve(waveKey);
                final CountDownLatch hold = new CountDownLatch(1);
                source.hold(waveKey, hold);
                holds.add(hold);
                keys.add(waveKey);
                members.add(new TileNode(waveKey));
            }
            assertTrue(scheduler.requestWave(members));
            assertTrue(source.awaitAdmitted(3, 5000));
            assertEquals(Set.copyOf(keys), scheduler.runningKeysForTest(),
                "the wave's members are exactly the keys assigned to workers");

            assertEquals(3, scheduler.sameWaveInFlight(keys),
                "a dispatched wave's members read as one live wave while they compose");
            holds.get(0).countDown();
            assertTrue(awaitTrue(() -> scheduler.sameWaveInFlight(keys) == 2, 5000),
                "a finished member stops reading as in flight");
            holds.get(1).countDown();
            assertTrue(awaitTrue(() -> scheduler.sameWaveInFlight(keys) == 1, 5000));
            holds.get(2).countDown();
            assertTrue(awaitTrue(scheduler::isQuiescent, 5000));
            assertEquals(0, scheduler.sameWaveInFlight(keys),
                "the wave reads empty once every member released");
        } finally {
            executors.shutdown(5000);
        }
    }
}
