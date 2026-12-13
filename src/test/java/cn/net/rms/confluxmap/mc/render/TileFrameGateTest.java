package cn.net.rms.confluxmap.mc.render;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pins the per-frame protocol decision: the frame work (the drawn-set roll and the relight
 * pass) runs exactly once per frame. The owner call always carries it; a joiner carries it in
 * every frame the owner missed - on 26.1+ the HUD element that owns the frame is not rendered
 * while the GUI is hidden, so a map screen opened then joins alone. No frame counter exists to
 * tell those frames apart, so the gate relies on the call order instead: the owner runs at most
 * once per frame and before any joiner, and the joiner runs at most once per frame.
 */
class TileFrameGateTest {

    @Test
    void aJoinerLeavesTheFrameWorkToTheOwnerOfThatFrame() {
        final TileFrameGate gate = new TileFrameGate();

        gate.beginFrame();

        assertFalse(gate.joinFrame());
    }

    @Test
    void aJoinerTakesOverEveryFrameTheOwnerMissed() {
        final TileFrameGate gate = new TileFrameGate();

        gate.beginFrame();
        assertFalse(gate.joinFrame());

        assertTrue(gate.joinFrame());
        assertTrue(gate.joinFrame());
    }

    @Test
    void theOwnerTakesTheFrameBackAfterAMissedStretch() {
        final TileFrameGate gate = new TileFrameGate();

        gate.beginFrame();
        assertFalse(gate.joinFrame());
        assertTrue(gate.joinFrame());

        gate.beginFrame();
        assertFalse(gate.joinFrame());
    }

    @Test
    void aFreshManagerHandsItsFirstFrameToAJoiner() {
        final TileFrameGate gate = new TileFrameGate();

        assertTrue(gate.joinFrame());
    }
}
