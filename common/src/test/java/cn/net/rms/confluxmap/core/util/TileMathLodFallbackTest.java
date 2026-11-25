package cn.net.rms.confluxmap.core.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Cross-LOD tile coordinate mapping used by ancestor stand-ins: the parent coordinate, the
 * quadrant a child occupies in its parent, and the child coordinates of each parent quadrant.
 * Negative tiles must round toward negative infinity, not toward zero.
 */
class TileMathLodFallbackTest {

    @Test
    void parentOfPositiveTileIsFloorHalved() {
        assertEquals(0, TileMath.parentTile(0));
        assertEquals(0, TileMath.parentTile(1));
        assertEquals(1, TileMath.parentTile(2));
        assertEquals(1, TileMath.parentTile(3));
        assertEquals(5, TileMath.parentTile(10));
        assertEquals(5, TileMath.parentTile(11));
    }

    @Test
    void parentOfNegativeTileRoundsTowardNegativeInfinity() {
        assertEquals(-1, TileMath.parentTile(-1));
        assertEquals(-1, TileMath.parentTile(-2));
        assertEquals(-2, TileMath.parentTile(-3));
        assertEquals(-2, TileMath.parentTile(-4));
        assertEquals(-6, TileMath.parentTile(-11));
        assertEquals(-6, TileMath.parentTile(-12));
    }

    @Test
    void quadrantSplitsEachParentIntoWestEastAndNorthSouthHalves() {
        assertEquals(0, TileMath.quadrantInParent(0));
        assertEquals(1, TileMath.quadrantInParent(1));
        assertEquals(0, TileMath.quadrantInParent(2));
        assertEquals(0, TileMath.quadrantInParent(10));
        assertEquals(1, TileMath.quadrantInParent(11));
        // Negative tiles: the odd ones (…,-3,-1) are the east/south half of their parent.
        assertEquals(1, TileMath.quadrantInParent(-1));
        assertEquals(0, TileMath.quadrantInParent(-2));
        assertEquals(1, TileMath.quadrantInParent(-3));
        assertEquals(0, TileMath.quadrantInParent(-4));
    }

    @Test
    void childTilesReconstructAllFourQuadrants() {
        assertEquals(4, TileMath.childTile(2, 0));
        assertEquals(5, TileMath.childTile(2, 1));
        // Quadrant values other than 0 collapse to the positive half.
        assertEquals(5, TileMath.childTile(2, 7));
        assertEquals(-4, TileMath.childTile(-2, 0));
        assertEquals(-3, TileMath.childTile(-2, 1));
        assertEquals(-2, TileMath.childTile(-1, 0));
        assertEquals(-1, TileMath.childTile(-1, 1));
    }

    @Test
    void parentAndChildrenRoundTripThroughEveryQuadrant() {
        for (int parent = -5; parent <= 5; parent++) {
            for (int quadrant = 0; quadrant <= 1; quadrant++) {
                final int child = TileMath.childTile(parent, quadrant);
                assertEquals(parent, TileMath.parentTile(child));
                assertEquals(quadrant, TileMath.quadrantInParent(child));
            }
        }
    }
}
