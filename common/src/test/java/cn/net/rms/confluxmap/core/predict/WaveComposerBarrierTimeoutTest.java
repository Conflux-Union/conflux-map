package cn.net.rms.confluxmap.core.predict;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * The barrier safety net (Ruling R35): a staged wave whose party can never assemble - a member
 * whose compose was delayed past the wave's staged registration (a queued task behind a
 * non-compose job) and then ran outside the wave - used to park its arrived mates on
 * {@code Phaser.arriveAndAwaitAdvance} forever: five leaked workers in the gated-gametest
 * viewport-load stall, every later wave starved on {@code fits}. The net caps one barrier wait:
 * on timeout the composer dissolves, the arrived members return false, their slots release, and
 * they retry as singles; a fresh full-party composer composes normally afterwards. The pins run
 * against a 200 ms cap so the net's own timing is what they observe; production runs the
 * thirty-second default.
 */
class WaveComposerBarrierTimeoutTest {

    private static final long TEST_BARRIER_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(200L);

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
    void aPartyShortOfItsQuorumTimesOutAndDissolves() throws Exception {
        final RecordingWaveSampler sampler = new RecordingWaveSampler();
        final int[] originX = new int[6];
        final int[] originZ = new int[6];
        for (int i = 0; i < 6; i++) {
            originX[i] = 512 * (10 + i);
            originZ[i] = 0;
        }
        // Never-expiring session: only the barrier net may end the wait.
        final WaveComposer composer = new WaveComposer(
            6, () -> false, sampler, RecordingWaveSampler.SEED, RecordingWaveSampler.MC_VERSION,
            false, 1, originX, originZ, null, TEST_BARRIER_TIMEOUT_NANOS
        );
        final AtomicInteger dissolutions = new AtomicInteger();
        composer.onDissolve(dissolutions::incrementAndGet);
        final ExecutorService members = Executors.newFixedThreadPool(5);
        try {
            final List<Future<Boolean>> results = new ArrayList<>();
            for (int index = 0; index < 5; index++) {
                final int member = index;
                results.add(members.submit(() -> composer.runMember(member)));
            }
            for (final Future<Boolean> result : results) {
                assertTrue(awaitTrue(result::isDone, 5_000),
                    "a member whose mates can never arrive must be released by the barrier net; "
                        + "the unguarded composer parks it forever");
                assertFalse(result.get(), "the timed-out wave dissolved, so every arrived member"
                    + " leaves without a grid");
            }
            assertTrue(composer.terminated(), "the composer must be terminated after the net fired");
            assertEquals(1, dissolutions.get(),
                "the five simultaneous timeouts announce one dissolution");
        } finally {
            members.shutdownNow();
        }
    }

    @Test
    void aFullPartyStillAdvancesAndComposes() throws Exception {
        final RecordingWaveSampler sampler = new RecordingWaveSampler();
        final int[] originX = {512, 1024};
        final int[] originZ = {0, 0};
        final WaveComposer composer = new WaveComposer(
            2, () -> false, sampler, RecordingWaveSampler.SEED, RecordingWaveSampler.MC_VERSION,
            false, 1, originX, originZ, null, TEST_BARRIER_TIMEOUT_NANOS
        );
        final AtomicInteger dissolutions = new AtomicInteger();
        composer.onDissolve(dissolutions::incrementAndGet);
        final ExecutorService members = Executors.newFixedThreadPool(2);
        try {
            final List<Future<Boolean>> results = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                final int member = index;
                results.add(members.submit(() -> composer.runMember(member)));
            }
            for (final Future<Boolean> result : results) {
                assertTrue(awaitTrue(result::isDone, 5_000), "a full party must not trip the net");
                assertTrue(result.get(), "a healthy wave composes through every barrier");
            }
            assertEquals(0, dissolutions.get(), "a full party never dissolves");
        } finally {
            members.shutdownNow();
        }
    }
}
