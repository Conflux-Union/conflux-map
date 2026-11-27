package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.pyramid.InputEpochs;
import cn.net.rms.confluxmap.core.pyramid.PredictedAdmission;
import cn.net.rms.confluxmap.core.pyramid.PredictedTileSource;
import cn.net.rms.confluxmap.core.pyramid.TileNode;
import cn.net.rms.confluxmap.core.pyramid.TilePyramid;
import cn.net.rms.confluxmap.core.pyramid.TileScheduler;
import cn.net.rms.confluxmap.core.pyramid.UploadMailbox;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * A staged six-member wave is accepted, but its sixth compose task queues behind a non-compose
 * job. The session tears down (the staged registration and the wave ledger both clear) before
 * that sixth task runs, so its compose finds no registration and runs solo while its five
 * arrived mates wait on a barrier whose party can never assemble - without the net the five
 * workers would park forever. The net releases them: they time out, dissolve,
 * their keys compose again as singles, the dissolution lands on the wave-observation list, and
 * the dead registration leaves the table so the keys re-stage cleanly.
 *
 * <p>The other way a party goes wrong: two composes of one member. A refresh can requeue a
 * node while an earlier task of the same node is still queued, and a later wave then takes
 * the node as a member - so one key reaches the same registration twice. The second compose
 * must not take a second seat at the barrier: two threads arriving for one member unbalance
 * the party and park a member until the net fires.
 */
class PredictedTileSourceBarrierTimeoutTest {
    private static final DimensionId DIM = DimensionId.OVERWORLD;
    private static final WorldIdentity WORLD = WorldIdentity.singleplayer("barrier-net-test");
    private static final long WAVE_COMPOSER_BARRIER_TIMEOUT_NANOS =
        TimeUnit.MILLISECONDS.toNanos(500L);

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

    /** The wired source/pyramid/scheduler stack and the host-side observation points. */
    private static final class Harness implements AutoCloseable {
        final MapExecutors executors = new MapExecutors(6);
        final TilePyramid pyramid;
        final TileScheduler scheduler;
        final PredictedTileSource source;
        final TileService uploads;
        final List<TileKey> keys = new ArrayList<>();
        final Set<TileKey> settledKeys = ConcurrentHashMap.newKeySet();
        final Map<TileKey, PredictedTileSource.Composition> settledResults = new ConcurrentHashMap<>();
        final Set<TileKey> started = ConcurrentHashMap.newKeySet();
        final AtomicInteger buildWaves = new AtomicInteger();
        final List<Integer> admitted = new ArrayList<>();
        final AtomicInteger waveMemberFaultCalls = new AtomicInteger();
        final AtomicBoolean waveMemberFaultUnderSourceLock = new AtomicBoolean();

        Harness() {
            final SessionGuard sessionGuard = new SessionGuard();
            sessionGuard.begin(WORLD, DIM);
            uploads = new TileService(
                new MapWorldService(), executors, new ConfluxConfig(), new DaylightModel()
            );
            final PredictionState state = new PredictionState();
            state.setPresets(WorldPreset.FLAT, WorldPreset.DEFAULT);
            state.setFlatBaseline(new FlatBaseline(1, 63, SurfaceKind.LAND.ordinal(), 11, 0));
            scheduler = new TileScheduler(executors, uploads.uploadQueue());
            pyramid = new TilePyramid(scheduler, new InputEpochs());
            pyramid.bindUploads(uploads.uploadQueue());
            source = new PredictedTileSource(
                sessionGuard, state, executors, () -> 0L, uploads.realCoverageMask(),
                new PredictedTileSource.Host() {
                    @Override
                    public void markDirty(final TileKey key) {
                    }

                    @Override
                    public void markBiomeDirtyIfRequested(final TileKey key) {
                    }

                    @Override
                    public long reloadGeneration() {
                        return 0L;
                    }

                    @Override
                    public void compositionStarted(final TileKey key) {
                        started.add(key);
                    }

                    @Override
                    public void compositionSettled(
                        final TileKey key,
                        final PredictedTileSource.Composition composition,
                        final long composeNanos
                    ) {
                        settledKeys.add(key);
                        if (composition != null) {
                            settledResults.put(key, composition);
                        }
                        pyramid.flushPendingStaged();
                    }

                    @Override
                    public void waveMemberFaulted(final WaveComposer composer) {
                        waveMemberFaultCalls.incrementAndGet();
                        if (Thread.holdsLock(source)) {
                            waveMemberFaultUnderSourceLock.set(true);
                        }
                        if (composer != null) {
                            composer.dissolve();
                        }
                    }

                    @Override
                    public WaveComposer buildWave(
                        final int size,
                        final BooleanSupplier expired,
                        final int lod,
                        final int[] tileOriginX,
                        final int[] tileOriginZ
                    ) {
                        buildWaves.incrementAndGet();
                        // A 500 ms cap so the pins observe the net's own timing; production runs
                        // the thirty-second default.
                        return new WaveComposer(
                            size, expired, new RecordingWaveSampler(), 0L, 1, false, lod,
                            tileOriginX, tileOriginZ, null, WAVE_COMPOSER_BARRIER_TIMEOUT_NANOS
                        );
                    }

                    @Override
                    public void noteWaveAdmissionForTest(final int size) {
                        admitted.add(size);
                    }
                },
                () -> null,
                () -> null
            );
            source.bindAdmission(new PredictedAdmission());
            pyramid.attachSource(source);
            source.bindPyramid(pyramid);
            for (int i = 0; i < 6; i++) {
                keys.add(new TileKey(WORLD, DIM, "surface!pred", 1, 10 + i, 0));
            }
        }

        /** The six wave members as fresh nodes. */
        List<TileNode> waveNodes() {
            final List<TileNode> members = new ArrayList<>();
            for (final TileKey key : keys) {
                members.add(new TileNode(key));
            }
            return members;
        }

        @Override
        public void close() {
            executors.shutdown(5000);
        }
    }

    /**
     * The exact sequence: the whole wave accepted with one compose task parked behind a
     * non-compose job, the session tearing down before that task runs, and the blocker's release
     * sending the sixth member into a solo compose its five barrier-bound mates never see.
     */
    private static void runLeakScenario(final Harness h) throws Exception {
        final List<TileNode> members = h.waveNodes();
        h.source.stageWave(members);

        // Occupy one worker with a non-compose job: the wave's six compose tasks can then
        // place only five workers.
        final CountDownLatch blocker = new CountDownLatch(1);
        final AtomicBoolean blockerStarted = new AtomicBoolean();
        h.executors.workers().execute(() -> {
            blockerStarted.set(true);
            try {
                blocker.await(30, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(awaitTrue(blockerStarted::get, 5_000), "the blocker job must be running");

        // The whole wave is accepted; the sixth task queues behind the blocker.
        assertTrue(h.scheduler.requestWave(members), "the idle scheduler accepts the wave");
        // Every arrived member has passed the party guard (it runs before compositionStarted).
        assertTrue(awaitTrue(() -> h.started.size() >= 5, 5_000),
            "the five placed members must reach their composes");

        // Session teardown while the sixth task still queues.
        h.source.clearCachedState();
        h.scheduler.clearWaves();

        blocker.countDown();   // the sixth member's compose now runs - solo, registration gone

        // The teardown abandons the arrived members' slots, so the scheduler reads idle
        // at once; the release this scenario proves is the members' own settles - the teardown
        // dissolves the dead wave itself, so the members settle at once and every key
        // lands its composition (null or solo real).
        assertTrue(awaitTrue(() -> h.settledKeys.size() >= 6, 10_000),
            "the five arrived members must be released by the teardown's dissolve; an "
                + "unguarded party parks forever on a barrier whose sixth member never attends");
        assertEquals(Set.copyOf(h.keys), h.settledKeys,
            "all six tiles composed (the five arrived members' null settles included)");
    }

    /** The released members' solo retries through the dead registration's party guard. */
    private static void retryReleasedMembersAsSingles(final Harness h) throws Exception {
        for (int i = 0; i < 5; i++) {
            h.pyramid.requestTile(h.keys.get(i));
        }
        assertTrue(awaitTrue(h.pyramid::isIdleForTest, 10_000),
            "the released members' solo retries must settle");
        for (int i = 0; i < 5; i++) {
            assertTrue(h.settledResults.containsKey(h.keys.get(i)),
                "the retried tile " + h.keys.get(i) + " must compose a real result");
        }
        // The retries' uploads land: without this the pyramid's nodes stay upload-pinned and
        // every later stage of the harness reads them as busy.
        for (int i = 0; i < 5; i++) {
            h.pyramid.uploadLanded(h.keys.get(i));
        }
    }

    @Test
    void aWaveWhoseSixthMemberArrivesLateReleasesItsArrivedMembers() throws Exception {
        try (Harness h = new Harness()) {
            runLeakScenario(h);
            // The teardown's dissolve releases the wave before the net's cap can fire,
            // so the observation list records the staging alone. The net's own timing keeps
            // its dedicated composer-level pin in WaveComposerBarrierTimeoutTest.
            assertEquals(List.of(6), h.admitted,
                "the staged group must be released by the teardown's dissolve, not by the"
                    + " barrier net's timeout (which would append -6)");

            retryReleasedMembersAsSingles(h);
        }
    }

    /**
     * The reclaim alone releases the dead session's slots but leaves the composer standing,
     * so the five parked mates would pay the full barrier cap
     * (thirty seconds in production, the cap here) before the net dissolved the wave. The
     * teardown must dissolve the composer itself: the mates settle at once, and the net's
     * timeout notice never fires.
     */
    @Test
    void sessionTeardownDissolvesTheDeadWaveSoItsMatesNeverPayTheBarrierTax() throws Exception {
        try (Harness h = new Harness()) {
            final List<TileNode> members = h.waveNodes();
            h.source.stageWave(members);

            // Occupy one worker with a non-compose job, so only five of the wave's six
            // compose tasks place and the sixth queues behind the blocker.
            final CountDownLatch blocker = new CountDownLatch(1);
            final AtomicBoolean blockerStarted = new AtomicBoolean();
            h.executors.workers().execute(() -> {
                blockerStarted.set(true);
                try {
                    blocker.await(30, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(awaitTrue(blockerStarted::get, 5_000), "the blocker job must be running");

            assertTrue(h.scheduler.requestWave(members), "the idle scheduler accepts the wave");
            assertTrue(awaitTrue(() -> h.started.size() >= 5, 5_000),
                "the five placed members must reach their composes");

            // The production teardown order: the source's staged state first, then the reclaim.
            h.source.clearCachedState();
            h.scheduler.clearWaves();
            blocker.countDown();

            assertTrue(awaitTrue(() -> h.settledKeys.size() >= 6, 5_000),
                "the teardown must release the parked mates at once, not at the net's cap");
            assertEquals(List.of(6), h.admitted,
                "the mates must leave through the teardown's dissolve - the barrier net's"
                    + " timeout notice (-6) must never fire");
        }
    }

    @Test
    void aTimedOutGroupLeavesTheTableAndRestagesCleanly() throws Exception {
        try (Harness h = new Harness()) {
            runLeakScenario(h);
            retryReleasedMembersAsSingles(h);

            // Re-staging the same keys must assemble a fresh wave through a fresh composer -
            // not send every member into the terminated composer the stale registration holds.
            final List<TileNode> restage = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                restage.add(new TileNode(h.keys.get(i)));
            }
            h.source.stageWave(restage);
            assertTrue(h.scheduler.requestWave(restage), "the idle scheduler accepts the re-stage");
            assertTrue(awaitTrue(h.pyramid::isIdleForTest, 10_000),
                "the re-staged wave must run through the staged skeleton and settle");
            assertEquals(2, h.buildWaves.get(),
                "the re-staged group must build a fresh composer, not reuse the timed-out one");
        }
    }

    /**
     * The class's own host-call rule, pinned: the teardown's dissolve of the dead session's
     * wave composers must reach {@code Host.waveMemberFaulted} outside the source monitor.
     * The rule is the same one-way discipline the pyramid side pins - a host side effect that
     * touched this monitor would invert it against the compose path - so the teardown
     * snapshots the live composers under the lock and dissolves them after it.
     */
    @Test
    void theTeardownDissolvesTheDeadWaveComposerOutsideTheSourceMonitor() throws Exception {
        try (Harness h = new Harness()) {
            final List<TileNode> members = h.waveNodes();
            h.source.stageWave(members);

            // Occupy one worker with a non-compose job, so only five of the wave's six
            // compose tasks place; the first placed member builds the wave's composer.
            final CountDownLatch blocker = new CountDownLatch(1);
            final AtomicBoolean blockerStarted = new AtomicBoolean();
            h.executors.workers().execute(() -> {
                blockerStarted.set(true);
                try {
                    blocker.await(30, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(awaitTrue(blockerStarted::get, 5_000), "the blocker job must be running");
            assertTrue(h.scheduler.requestWave(members), "the idle scheduler accepts the wave");
            assertTrue(awaitTrue(() -> h.started.size() >= 5, 5_000),
                "the five placed members must reach their composes");

            // The production teardown: its dissolve must reach the host, and outside the
            // source's own monitor.
            h.source.clearCachedState();
            assertTrue(h.waveMemberFaultCalls.get() >= 1,
                "the teardown must dissolve the live composer through the host");
            assertFalse(h.waveMemberFaultUnderSourceLock.get(),
                "the teardown's host call must not run under the source monitor (the class's"
                    + " own lock rule): a host side effect touching this monitor would invert"
                    + " the order against the compose path");

            h.scheduler.clearWaves();
            blocker.countDown();
            assertTrue(awaitTrue(() -> h.settledKeys.size() >= 6, 5_000),
                "the dissolve must release the parked mates at once");
        }
    }

    /**
     * Two composes of one member of a live wave. The first takes the member's seat; the second
     * must compose the tile solo, leaving the barrier's party at one thread per member and the
     * registration's member count to the seated composes. A second seat makes one member arrive
     * twice for every stage; the party then never assembles again, and the net's timeout
     * dissolves the wave and throws away every member's composition.
     */
    @Test
    void aSecondComposeOfAMemberTakesNoSecondSeatAtTheWaveBarrier() throws Exception {
        try (Harness h = new Harness()) {
            final List<TileNode> members = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                members.add(new TileNode(h.keys.get(i)));
            }
            // A full upload queue keeps the scheduler from dispatching: the wave is registered
            // with the scheduler, and the test drives the member composes itself. The queue
            // merges per key, so every filler needs a key of its own.
            final UploadMailbox queue = h.uploads.uploadQueue();
            for (int i = 0; i < UploadMailbox.CAPACITY; i++) {
                queue.submit(TileUpdate.fullTile(fillerKey(i), new int[0]));
            }
            assertEquals(UploadMailbox.CAPACITY, queue.pending(), "the upload queue is full");
            h.source.stageWave(members);
            assertTrue(h.scheduler.requestWave(members), "the wave is accepted and registered");

            final ConcurrentLinkedQueue<TileUpdate> results =
                new ConcurrentLinkedQueue<>();
            final List<Thread> seated = new ArrayList<>();
            for (final TileNode member : members) {
                seated.add(composing(h, member, results));
            }
            for (final Thread thread : seated) {
                thread.start();
            }
            assertTrue(awaitTrue(() -> h.started.size() >= 3, 5_000),
                "the three members must reach their composes");

            final Thread second = composing(h, members.get(2), results);
            second.start();
            second.join(10_000);
            for (final Thread thread : seated) {
                thread.join(10_000);
            }

            assertEquals(List.of(3), h.admitted,
                "every member reached the barrier once, so the party assembled without the net:"
                    + " a second seat parks a thread until the barrier times out (-3)");
            assertEquals(4, results.size(), "every compose settled: three seated, one solo");
            for (final TileUpdate composition : results) {
                assertTrue(composition != null,
                    "no compose may come back empty - an empty one is a thread the barrier"
                        + " released without running its tile's last stage");
            }
        }
    }

    /** A tile outside every wave of this class, for filling the shared upload queue. */
    private static TileKey fillerKey(final int i) {
        return new TileKey(WORLD, DIM, "surface!pred", 1, 100 + i, 7);
    }

    /** A thread that composes {@code member} through the source and records what it returns. */
    private static Thread composing(
        final Harness h,
        final TileNode member,
        final ConcurrentLinkedQueue<TileUpdate> results
    ) {
        return new Thread(() -> results.add(h.source.compose(member)));
    }
}
