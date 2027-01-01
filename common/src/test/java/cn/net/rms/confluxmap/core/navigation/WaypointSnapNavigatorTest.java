package cn.net.rms.confluxmap.core.navigation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

final class WaypointSnapNavigatorTest {
    private static final long FRAME_NS = 16_666_667L;
    private static final double CENTER_X = 320.0;
    private static final double CENTER_Y = 180.0;

    private static WaypointSnapNavigator.Candidate<String> candidate(
        final String key,
        final double screenX,
        final double screenY
    ) {
        return new WaypointSnapNavigator.Candidate<>(key, screenX, screenY, 100.5, -40.25);
    }

    private static WaypointSnapNavigator.Input<String> input(
        final long now,
        final List<WaypointSnapNavigator.Candidate<String>> candidates,
        final double panX,
        final double panY,
        final boolean panning,
        final boolean shiftHeld
    ) {
        return new WaypointSnapNavigator.Input<>(
            now, candidates, CENTER_X, CENTER_Y, panX, panY, panning, shiftHeld
        );
    }

    private static WaypointSnapNavigator.Input<String> pan(
        final long now,
        final List<WaypointSnapNavigator.Candidate<String>> candidates
    ) {
        return input(now, candidates, 4.0, 0.0, true, false);
    }

    @Test
    void acquiresTheNearestVisibleCandidateDuringAKeyboardPan() {
        final var navigator = new WaypointSnapNavigator<String>();
        final var far = candidate("far", CENTER_X + 20.0, CENTER_Y + 5.0);
        final var nearest = candidate("nearest", CENTER_X + 10.0, CENTER_Y);
        final var outside = candidate("outside", CENTER_X - 30.0, CENTER_Y);

        final var snap = navigator.update(pan(0L, List.of(far, nearest, outside)));

        assertNotNull(snap);
        assertEquals("nearest", snap.key());
        assertEquals(CENTER_X + 10.0, snap.screenX(), 0.0);
        assertEquals(CENTER_Y, snap.screenY(), 0.0);
        assertEquals(100.5, snap.worldX(), 0.0);
        assertEquals(-40.25, snap.worldZ(), 0.0);
        assertEquals(10.0, snap.distancePx(), 1e-9);
        assertTrue(navigator.snapped());
        assertEquals("nearest", navigator.snappedKey());
    }

    @Test
    void equalDistanceTiesKeepTheFirstCandidateInListOrder() {
        final var navigator = new WaypointSnapNavigator<String>();
        final var first = candidate("first", CENTER_X + 5.0, CENTER_Y + 10.0);
        final var second = candidate("second", CENTER_X + 5.0, CENTER_Y - 10.0);

        // Both are ahead of the rightward pan and equally distant; list order breaks the tie.
        final var snap = navigator.update(pan(0L, List.of(first, second)));

        assertNotNull(snap);
        assertEquals("first", snap.key());
    }

    @Test
    void doesNotAcquireWithoutKeyboardPanShiftOrActualPanDelta() {
        final var near = List.of(candidate("near", CENTER_X + 5.0, CENTER_Y));

        final var idle = new WaypointSnapNavigator<String>();
        assertNull(idle.update(input(0L, near, 0.0, 0.0, false, false)));

        final var shifted = new WaypointSnapNavigator<String>();
        assertNull(shifted.update(input(0L, near, 4.0, 0.0, true, true)));
        assertFalse(shifted.snapped());

        final var cancelledKeys = new WaypointSnapNavigator<String>();
        assertNull(cancelledKeys.update(input(0L, near, 0.0, 0.0, true, false)));
        assertFalse(cancelledKeys.snapped());

        final var beyondRadius = new WaypointSnapNavigator<String>();
        final var far = List.of(candidate(
            "far", CENTER_X + WaypointSnapNavigator.ACQUIRE_RADIUS_PX + 0.5, CENTER_Y
        ));
        assertNull(beyondRadius.update(pan(0L, far)));
    }

    @Test
    void ignoresCandidatesTheUserIsPanningAwayFrom() {
        final var behind = new WaypointSnapNavigator<String>();
        final var behindCandidate = List.of(candidate("behind", CENTER_X - 10.0, CENTER_Y));
        assertNull(behind.update(pan(0L, behindCandidate)));
        assertFalse(behind.snapped());

        final var ahead = new WaypointSnapNavigator<String>();
        final var aheadCandidate = List.of(candidate("ahead", CENTER_X + 10.0, CENTER_Y));
        final var snap = ahead.update(pan(0L, aheadCandidate));
        assertNotNull(snap);
        assertEquals("ahead", snap.key());
    }

    @Test
    void hysteresisKeepsTheLockBetweenAcquireAndReleaseRadii() {
        final var navigator = new WaypointSnapNavigator<String>();
        final var center = List.of(candidate("home", CENTER_X, CENTER_Y));
        assertNotNull(navigator.update(pan(0L, center)));

        // 30px from center: outside the 24px acquire radius, inside the 36px release radius.
        final var drifted = List.of(candidate("home", CENTER_X - 30.0, CENTER_Y));
        final var held = navigator.update(input(FRAME_NS, drifted, 0.0, 0.0, false, false));
        assertNotNull(held);
        assertEquals("home", held.key());
        assertEquals(30.0, held.distancePx(), 1e-9);

        final var beyondRelease = List.of(candidate("home", CENTER_X - 36.5, CENTER_Y));
        assertNull(navigator.update(input(2 * FRAME_NS, beyondRelease, 0.0, 0.0, false, false)));
        assertFalse(navigator.snapped());
    }

    @Test
    void shiftReleasesImmediatelyAndBlocksReacquisitionUntilReleased() {
        final var navigator = new WaypointSnapNavigator<String>();
        final var near = List.of(candidate("home", CENTER_X + 5.0, CENTER_Y));
        assertNotNull(navigator.update(pan(0L, near)));

        assertNull(navigator.update(input(FRAME_NS, near, 4.0, 0.0, true, true)));
        assertFalse(navigator.snapped());
        assertNull(navigator.update(input(2 * FRAME_NS, near, 4.0, 0.0, true, true)));
        assertFalse(navigator.snapped());

        final var reacquired = navigator.update(pan(3 * FRAME_NS, near));
        assertNotNull(reacquired);
        assertEquals("home", reacquired.key());
    }

    @Test
    void missingCandidateReleasesTheLock() {
        final var navigator = new WaypointSnapNavigator<String>();
        assertNotNull(navigator.update(pan(0L, List.of(candidate("home", CENTER_X, CENTER_Y)))));

        assertNull(navigator.update(input(FRAME_NS, List.of(), 0.0, 0.0, false, false)));
        assertFalse(navigator.snapped());
    }

    @Test
    void outwardPanHasNoPullAndBreaksFreePastTheReleaseRadius() {
        final var navigator = new WaypointSnapNavigator<String>();
        assertNotNull(navigator.update(pan(0L, List.of(candidate("home", CENTER_X, CENTER_Y)))));

        // Panning right (+4) while the target sits left of center (-20): the user moves away.
        final var movingAway = List.of(candidate("home", CENTER_X - 20.0, CENTER_Y));
        final var noPull = navigator.update(
            input(FRAME_NS, movingAway, 4.0, 0.0, true, false)
        );
        assertNotNull(noPull);
        assertEquals(0.0, noPull.pullScreenX(), 0.0);
        assertEquals(0.0, noPull.pullScreenY(), 0.0);

        final var stillLocked = List.of(candidate("home", CENTER_X - 36.0, CENTER_Y));
        assertNotNull(navigator.update(input(2 * FRAME_NS, stillLocked, 4.0, 0.0, true, false)));

        final var broken = List.of(candidate("home", CENTER_X - 36.1, CENTER_Y));
        assertNull(navigator.update(input(3 * FRAME_NS, broken, 4.0, 0.0, true, false)));
        assertFalse(navigator.snapped());
    }

    @Test
    void panningTowardTheTargetPullsItTowardTheCrosshair() {
        final var navigator = new WaypointSnapNavigator<String>();
        final var ahead = List.of(candidate("home", CENTER_X + 20.0, CENTER_Y));
        // First frame starts the clock: no pull step yet, only acquisition.
        final var acquired = navigator.update(pan(0L, ahead));
        assertNotNull(acquired);
        assertEquals(0.0, acquired.pullScreenX(), 0.0);

        final var pulled = navigator.update(pan(FRAME_NS, ahead));
        assertNotNull(pulled);
        final double expected = 20.0 * (1.0 - Math.exp(
            -WaypointSnapNavigator.PULL_RATE_PER_SECOND * (FRAME_NS * 1e-9)
        ));
        assertEquals(expected, pulled.pullScreenX(), 1e-9);
        assertTrue(pulled.pullScreenX() > 0.0 && pulled.pullScreenX() < 20.0);
        assertEquals(0.0, pulled.pullScreenY(), 0.0);
    }

    @Test
    void stationarySettleKeepsPullingAndLandsExactlyOnTinyOffsets() {
        final var navigator = new WaypointSnapNavigator<String>();
        assertNotNull(navigator.update(pan(0L, List.of(candidate("home", CENTER_X, CENTER_Y)))));

        final var offset = List.of(candidate("home", CENTER_X, CENTER_Y + 8.0));
        final var settle = navigator.update(input(FRAME_NS, offset, 0.0, 0.0, false, false));
        assertNotNull(settle);
        assertTrue(settle.pullScreenY() > 0.0 && settle.pullScreenY() < 8.0);
        assertEquals(0.0, settle.pullScreenX(), 0.0);

        final var tiny = List.of(candidate("home", CENTER_X + 0.1, CENTER_Y - 0.1));
        final var landed = navigator.update(input(2 * FRAME_NS, tiny, 0.0, 0.0, false, false));
        assertNotNull(landed);
        assertEquals(0.1, landed.pullScreenX(), 1e-9);
        assertEquals(-0.1, landed.pullScreenY(), 1e-9);
    }

    @Test
    void longFrameGapsResumeWithoutAnInstantPullJump() {
        final var navigator = new WaypointSnapNavigator<String>();
        final var ahead = List.of(candidate("home", CENTER_X + 20.0, CENTER_Y));
        assertNotNull(navigator.update(pan(0L, ahead)));

        // Two seconds of idle: the next frame restarts the clock instead of applying a huge dt.
        final var resumed = navigator.update(pan(2_000_000_000L, ahead));
        assertNotNull(resumed);
        assertEquals(0.0, resumed.pullScreenX(), 0.0);

        final var next = navigator.update(pan(2_000_000_000L + FRAME_NS, ahead));
        assertNotNull(next);
        assertTrue(next.pullScreenX() > 0.0);

        // Non-monotonic clock contributes no negative or backward pull.
        final var backward = navigator.update(pan(1_000_000_000L, ahead));
        assertNotNull(backward);
        assertEquals(0.0, backward.pullScreenX(), 0.0);

        // A long but valid frame is capped so the pull never overshoots the target.
        final var capped = navigator.update(pan(1_000_000_000L + 200_000_000L, ahead));
        assertNotNull(capped);
        final double cappedExpected = 20.0 * (1.0 - Math.exp(
            -WaypointSnapNavigator.PULL_RATE_PER_SECOND * 0.05
        ));
        assertEquals(cappedExpected, capped.pullScreenX(), 1e-9);
        assertTrue(capped.pullScreenX() < 20.0);
    }

    @Test
    void cancelReleasesAndValidationRejectsNonFiniteInputs() {
        final var navigator = new WaypointSnapNavigator<String>();
        assertNotNull(navigator.update(pan(0L, List.of(candidate("home", CENTER_X, CENTER_Y)))));
        navigator.cancel();
        assertFalse(navigator.snapped());
        assertNull(navigator.snappedKey());
        final var near = List.of(candidate("home", CENTER_X, CENTER_Y));
        assertNull(navigator.update(input(FRAME_NS, near, 0.0, 0.0, false, false)));

        assertThrows(IllegalArgumentException.class, () -> candidate("bad", Double.NaN, CENTER_Y));
        assertThrows(IllegalArgumentException.class, () -> new WaypointSnapNavigator.Candidate<>(
            "bad", 0.0, 0.0, Double.POSITIVE_INFINITY, 0.0
        ));
        assertThrows(NullPointerException.class, () -> new WaypointSnapNavigator.Candidate<>(
            null, 0.0, 0.0, 0.0, 0.0
        ));
    }
}
