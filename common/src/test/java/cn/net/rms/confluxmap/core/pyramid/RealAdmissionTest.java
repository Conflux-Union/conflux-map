package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;

/**
 * The real plane's admission order, pinned against {@code TileService.nearestDirty}'s
 * semantics: demand tiers dominate (URGENT &gt; VIEWPORT &gt; RING), the visible tiers
 * submit in viewport row-major order regardless of viewpoint distance, and the RING band
 * measures the squared distance from the tile's CENTER (origin plus {@code 128L << lod},
 * TileService.java:786-789) to the published viewpoint, row-major breaking ties.
 */
class RealAdmissionTest {

    private static TileKey key(final int lod, final int tileX, final int tileZ) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain", lod, tileX, tileZ);
    }

    private static TileNode node(final int demand, final int lod, final int tileX, final int tileZ) {
        final TileNode node = new TileNode(key(lod, tileX, tileZ));
        node.demand = demand;
        return node;
    }

    @Test
    void viewportTierBeatsRing() {
        final RealAdmission admission = new RealAdmission();
        admission.setViewpoint(128, 128);
        final TileNode inViewport = node(DemandRegistry.VIEWPORT, 0, 1000, 1000);
        final TileNode ring = node(DemandRegistry.RING, 0, 0, 0);
        assertTrue(admission.tier(inViewport) < admission.tier(ring),
            "the viewport tile admits first although the ring tile sits exactly on the viewpoint");
    }

    @Test
    void urgentTierBeatsViewportAndRing() {
        final RealAdmission admission = new RealAdmission();
        final TileNode urgent = node(DemandRegistry.URGENT, 0, 500, 500);
        final TileNode viewport = node(DemandRegistry.VIEWPORT, 0, 0, 0);
        final TileNode ring = node(DemandRegistry.RING, 0, 0, 0);
        assertTrue(admission.tier(urgent) < admission.tier(viewport));
        assertTrue(admission.tier(viewport) < admission.tier(ring));
    }

    @Test
    void viewportOrdersRowMajor() {
        final RealAdmission admission = new RealAdmission();
        // The viewpoint sits exactly on slot (4,3)'s center, yet the row-major-first slot (5,2)
        // still admits first: within the visible tiers distance does not intrude.
        admission.setViewpoint(4 * 256 + 128, 3 * 256 + 128);
        final TileNode rowMajorFirst = node(DemandRegistry.VIEWPORT, 0, 5, 2);
        final TileNode onTheViewpoint = node(DemandRegistry.VIEWPORT, 0, 4, 3);
        final TileNode sameRowEarlier = node(DemandRegistry.VIEWPORT, 0, 4, 2);
        assertTrue(admission.compare(rowMajorFirst, onTheViewpoint) < 0);
        assertTrue(admission.compare(sameRowEarlier, rowMajorFirst) < 0);
        assertTrue(admission.compare(sameRowEarlier, onTheViewpoint) < 0);
        assertTrue(admission.compare(onTheViewpoint, rowMajorFirst) > 0);
    }

    @Test
    void ringOrdersByViewpointDistance() {
        final RealAdmission admission = new RealAdmission();
        // Viewpoint (200, 128) sits between slots (0,0) and (1,0): the center key picks (0,0)
        // (72 vs 184), the tile-origin key would pick (1,0) (200 vs 56) - the pair discriminates.
        admission.setViewpoint(200, 128);
        assertTrue(admission.compare(node(DemandRegistry.RING, 0, 0, 0), node(DemandRegistry.RING, 0, 1, 0)) < 0);
        assertTrue(admission.compare(node(DemandRegistry.RING, 0, 1, 0), node(DemandRegistry.RING, 0, 0, 0)) > 0);

        // A LOD4 tile's center uses its own half edge, 128L << 4 = 2048: with the viewpoint at
        // (2560, 2560), slot (0,0) wins under the per-LOD key; a fixed LOD0-sized offset would
        // hand the win to slot (1,1) (TileService.java:784-785's comment case).
        admission.setViewpoint(2560, 2560);
        final TileNode coarseNear = node(DemandRegistry.RING, 4, 0, 0);
        final TileNode coarseFar = node(DemandRegistry.RING, 4, 1, 1);
        assertTrue(admission.compare(coarseNear, coarseFar) < 0);
    }

    @Test
    void equalDistanceBreaksRowMajor() {
        final RealAdmission admission = new RealAdmission();
        // Viewpoint (256, 0), the midpoint between slots (0,0) and (1,0): both centers sit
        // (-128, 128) and (128, 128) from it, so row-major's x compare must break the tie.
        admission.setViewpoint(256, 0);
        final TileNode left = node(DemandRegistry.RING, 0, 0, 0);
        final TileNode right = node(DemandRegistry.RING, 0, 1, 0);
        assertTrue(admission.compare(left, right) < 0);
        assertTrue(admission.compare(right, left) > 0);

        // Viewpoint (128, 0): slots (0,-1) and (0,0) both sit 128 blocks from it on the z axis;
        // row-major compares z first, so the negative-z row admits first.
        final TileNode above = node(DemandRegistry.RING, 0, 0, -1);
        final TileNode below = node(DemandRegistry.RING, 0, 0, 0);
        assertTrue(admission.compare(above, below) < 0);
        assertTrue(admission.compare(below, above) > 0);
    }
}
