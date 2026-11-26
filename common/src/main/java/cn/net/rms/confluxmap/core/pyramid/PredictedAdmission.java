package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;

/**
 * The predicted plane's {@link AdmissionPolicy} (§3.7): tiers granted by demand level -
 * {@code URGENT > VIEWPORT > RING}, the dispatch-tier ladder the prediction pump used
 * (PTS:1393-1405) - then viewport-center distance ({@link ViewportRect#centerDistanceSq},
 * the parity of PTS:3207+), with the row-major tiebreak (the parity of PTS:1467-1470) so a
 * pick never depends on the node table's iteration order.
 *
 * <p>The comparator needs the consumer's viewport rect, and the policy instance is cached by
 * the scheduler at attach time, so the rect rides along as a plain field: the plane owner
 * re-publishes it on every viewport change, before (or after) the matching
 * {@link TilePyramid#setDemand} anchoring. {@code volatile} because dispatch decisions read it
 * under the scheduler monitor while the render thread writes it. There is no background tier:
 * a node without demand is removed (I7), and the RING band's order shares the center-out
 * comparator the visible tier uses.
 */
public final class PredictedAdmission implements AdmissionPolicy {

    /** The viewport rect the center-out comparator measures against; volatile, see class javadoc. */
    private volatile ViewportRect rect;

    /** Re-publishes the rect the center-out comparator measures against; called every viewport change. */
    public void setViewportRect(final ViewportRect published) {
        this.rect = published;
    }

    @Override
    public int tier(final TileNode node) {
        if ((node.demand & DemandRegistry.URGENT) != 0) {
            return 0;
        }
        return (node.demand & DemandRegistry.VIEWPORT) != 0 ? 1 : 2;
    }

    @Override
    public int compare(final TileNode a, final TileNode b) {
        final ViewportRect published = rect;
        final long distA = published == null ? 0L : published.centerDistanceSq(a.key);
        final long distB = published == null ? 0L : published.centerDistanceSq(b.key);
        int order = Long.compare(distA, distB);
        if (order != 0) {
            return order;
        }
        return rowMajorBefore(a.key, b.key);
    }

    /** Row-major tiebreak, parity with PTS:1467-1470; deterministic within equal distance. */
    private static int rowMajorBefore(final TileKey candidate, final TileKey current) {
        final int byZ = Integer.compare(candidate.tileZ(), current.tileZ());
        return byZ != 0 ? byZ : Integer.compare(candidate.tileX(), current.tileX());
    }
}
