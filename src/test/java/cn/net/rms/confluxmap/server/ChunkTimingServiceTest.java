package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

final class ChunkTimingServiceTest {
    @Test
    void combinesWorkPerTickAndPreservesIntermittentSpikes() {
        final var samples = new ChunkTimingService.Samples();
        final var first = new LoadStateSubscribeC2S(1, 0, true, -1, -2, -1, -2);
        final var second = new LoadStateSubscribeC2S(2, 0, true, -2, -1, -2, -1);
        samples.setPendingRegions(new ArrayList<>(List.of(first, second)));

        // Mid-tick subscription before latchTick() must not advance the window.
        assertFalse(samples.finishTick());

        // Chunk (-1,-2) is active on only 2 of 20 ticks; chunk (-2,-1) on only 1 of 20 ticks.
        for (int tick = 0; tick < ChunkTimingService.WINDOW; tick++) {
            samples.latchTick();
            if (tick == 0) {
                assertTrue(samples.start(-1, -2) > 0);
                samples.record(-1, -2, 15_000);
            }
            if (tick == 10) {
                assertTrue(samples.start(-1, -2) > 0);
                samples.record(-1, -2, 5_000);
                assertTrue(samples.start(-2, -1) > 0);
                samples.record(-2, -1, 7_000);
            }
            assertEquals(tick == ChunkTimingService.WINDOW - 1, samples.finishTick());
        }

        assertEquals(new TimingSnapshotS2C(1, List.of(new TimingSnapshotS2C.Entry(-1, -2, 1000))),
            samples.snapshot(first));
        assertEquals(new TimingSnapshotS2C(2, List.of(new TimingSnapshotS2C.Entry(-2, -1, 350))),
            samples.snapshot(second));
    }

    @Test
    void midWindowPanExcludesNewlyEnteredChunksUntilFullWindowCompletes() {
        final var samples = new ChunkTimingService.Samples();
        final var initial = new LoadStateSubscribeC2S(1, 0, true, 0, 0, 0, 0);
        final var panned = new LoadStateSubscribeC2S(2, 0, true, 0, 0, 1, 0);
        samples.setPendingRegions(new ArrayList<>(List.of(initial)));

        for (int tick = 0; tick < ChunkTimingService.WINDOW; tick++) {
            if (tick == 10) {
                samples.setPendingRegions(new ArrayList<>(List.of(panned)));
            }
            samples.latchTick();
            if (samples.start(0, 0) > 0) samples.record(0, 0, 2_000);
            if (samples.start(1, 0) > 0) samples.record(1, 0, 4_000);
            assertEquals(tick == ChunkTimingService.WINDOW - 1, samples.finishTick());
        }

        // Chunk (0,0) was covered all 20 ticks; chunk (1,0) entered halfway through and is withheld.
        assertEquals(
            new TimingSnapshotS2C(2, List.of(new TimingSnapshotS2C.Entry(0, 0, 2_000))),
            samples.snapshot(panned)
        );
        assertTrue(samples.readyFor(panned));

        // A viewer that jumped to a completely disjoint region mid-window is not ready yet.
        final var disjoint = new LoadStateSubscribeC2S(3, 0, true, 100, 100, 105, 105);
        assertFalse(samples.readyFor(disjoint));
    }

    @Test
    void exceptionSkippingEndResetsOnNextTickAndIgnoresNonPositiveElapsed() {
        final var samples = new ChunkTimingService.Samples();
        final var viewport = new LoadStateSubscribeC2S(1, 0, true, 0, 0, 0, 0);
        samples.setPendingRegions(new ArrayList<>(List.of(viewport)));

        // Simulate tick 0 throwing inside tickChunk / tickEntity so end* never runs.
        samples.latchTick();
        samples.beginChunk(0, 0);
        samples.beginEntity(0, 0);
        samples.record(0, 0, -5_000);
        assertFalse(samples.finishTick());

        // Subsequent ticks must self-heal depth counters and record valid work normally.
        for (int tick = 1; tick < ChunkTimingService.WINDOW; tick++) {
            samples.latchTick();
            samples.beginChunk(0, 0);
            samples.endChunk(0, 0);
            samples.record(0, 0, 20_000);
            assertEquals(tick == ChunkTimingService.WINDOW - 1, samples.finishTick());
        }

        final TimingSnapshotS2C snap = samples.snapshot(viewport);
        assertEquals(1, snap.entries().size());
        assertTrue(snap.entries().get(0).nanosPerTick() >= 19_000);
    }

    @Test
    void recordsElapsedWorkEvenWhenNanoClockStartsAtZero() {
        final AtomicLong clock = new AtomicLong(0L);
        final var samples = new ChunkTimingService.Samples(clock::get);
        final var viewport = new LoadStateSubscribeC2S(1, 0, true, 0, 0, 0, 0);
        samples.setPendingRegions(new ArrayList<>(List.of(viewport)));

        for (int tick = 0; tick < ChunkTimingService.WINDOW; tick++) {
            samples.latchTick();
            clock.set(0L);
            samples.beginChunk(0, 0);
            clock.set(1_000L);
            samples.endChunk(0, 0);

            clock.set(0L);
            samples.beginEntity(0, 0);
            clock.set(2_000L);
            samples.endEntity();
            assertEquals(tick == ChunkTimingService.WINDOW - 1, samples.finishTick());
        }

        assertEquals(
            new TimingSnapshotS2C(1, List.of(new TimingSnapshotS2C.Entry(0, 0, 3_000))),
            samples.snapshot(viewport)
        );
    }

    @Test
    void clearReleasesStaticActiveReferenceAndWorldSamples() {
        final Object worldKey = new Object();
        final var service = new ChunkTimingService();
        final var viewport = new LoadStateSubscribeC2S(1, 0, true, 0, 0, 1, 1);
        try {
            service.subscribeWorld(worldKey, UUID.randomUUID(), viewport, () -> ChunkTimingService.AccessState.ALLOWED, snap -> {});
            assertNotNull(ChunkTimingService.samplesForKey(worldKey));

            service.clear();
            assertNull(ChunkTimingService.samplesForKey(worldKey));
        } finally {
            service.clear();
        }
    }
}
