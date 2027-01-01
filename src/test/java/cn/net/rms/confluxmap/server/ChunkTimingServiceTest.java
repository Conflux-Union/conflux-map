package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import java.util.ArrayList;
import java.util.List;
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
    void exceptionSkippingEndResetsOnNextTickAndIgnoresNegativeElapsed() {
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
    void loadedChunksWithoutTickWorkAreReportedWithZeroCost() {
        final var samples = new ChunkTimingService.Samples();
        final var viewport = new LoadStateSubscribeC2S(1, 0, true, 0, 0, 2, 1);
        samples.setPendingRegions(new ArrayList<>(List.of(viewport)));

        for (int tick = 0; tick < ChunkTimingService.WINDOW; tick++) {
            samples.latchTick();
            if (tick == 1) {
                assertTrue(samples.start(0, 0) > 0);
                samples.record(0, 0, 4_000);
            }
            assertEquals(tick == ChunkTimingService.WINDOW - 1, samples.finishTick());
        }

        // Border/ticking chunks that never ran tickChunk, had no entity, or had no block
        // entity still exist on the server and must not leave holes in the overlay.
        final var snapshot = samples.snapshot(viewport, (x, z) ->
            (x == 0 && z == 0) || (x == 1 && z == 0) || (x == 2 && z == 1));

        assertEquals(
            new TimingSnapshotS2C(1, List.of(
                new TimingSnapshotS2C.Entry(0, 0, 200),
                new TimingSnapshotS2C.Entry(1, 0, 0),
                new TimingSnapshotS2C.Entry(2, 1, 0)
            )),
            snapshot
        );
    }

    @Test
    void zeroElapsedSamplesAreKeptAndNegativeElapsedIsDropped() {
        final var samples = new ChunkTimingService.Samples();
        final var viewport = new LoadStateSubscribeC2S(3, 0, true, 1, 1, 2, 1);
        samples.setPendingRegions(new ArrayList<>(List.of(viewport)));

        for (int tick = 0; tick < ChunkTimingService.WINDOW; tick++) {
            samples.latchTick();
            if (tick == 0) {
                // Sub-resolution work on Windows reports 0 ns; it must still create an entry.
                samples.record(1, 1, 0);
                samples.record(2, 1, -5_000);
            }
            assertEquals(tick == ChunkTimingService.WINDOW - 1, samples.finishTick());
        }

        // No loaded-chunk probe: the entries here come solely from recorded samples.
        assertEquals(
            new TimingSnapshotS2C(3, List.of(new TimingSnapshotS2C.Entry(1, 1, 0))),
            samples.snapshot(viewport)
        );
    }
}
