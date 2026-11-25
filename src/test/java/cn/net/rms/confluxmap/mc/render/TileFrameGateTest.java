package cn.net.rms.confluxmap.mc.render;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pins the per-frame protocol decision: the owner call opens the frame and always carries the
 * frame work; a joiner carries it only when no owner opened the frame, and no joiner repeats
 * it after that - the split-map screens join twice per frame (the embedded map render plus the
 * blurred backdrop), and a doubled roll would age the eviction guard mid-frame.
 */
class TileFrameGateTest {

    @Test
    void joinAfterBeginLeavesTheFrameWorkToTheOwner() {
        final TileFrameGate gate = new TileFrameGate();

        gate.beginFrame();

        assertFalse(gate.joinFrame());
    }

    @Test
    void bothSplitScreenJoinsRunWithoutRepeatingTheFrameWork() {
        final TileFrameGate gate = new TileFrameGate();

        gate.beginFrame();

        assertFalse(gate.joinFrame());
        assertFalse(gate.joinFrame());
    }

    @Test
    void aFrameWithoutOwnerLetsItsFirstJoinTakeOver() {
        final TileFrameGate gate = new TileFrameGate();

        assertTrue(gate.joinFrame());
        assertFalse(gate.joinFrame());
    }

    @Test
    void eachBeginOpensAFreshFrame() {
        final TileFrameGate gate = new TileFrameGate();

        gate.beginFrame();
        assertFalse(gate.joinFrame());

        gate.beginFrame();
        assertFalse(gate.joinFrame());
    }
}
