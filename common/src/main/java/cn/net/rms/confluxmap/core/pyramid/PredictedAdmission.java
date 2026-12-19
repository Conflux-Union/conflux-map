package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;

/**
 * The predicted plane's {@link AdmissionPolicy}: tiers granted by demand level - {@code
 * URGENT > VIEWPORT > RING}, the shared demand-tier ladder - then viewport-center distance
 * ({@link ViewportRect#centerDistanceSq}), with the row-major tiebreak so a pick never
 * depends on the node table's iteration order.
 *
 * <p>The comparator needs the consumer's viewport rect, and the policy instance is cached by
 * the scheduler at attach time, so the rect rides along as a plain field: the plane owner
 * re-publishes it on every viewport change, before (or after) the matching
 * {@link TilePyramid#setDemand} anchoring. {@code volatile} because dispatch decisions read it
 * under the scheduler monitor while the render thread writes it. There is no background tier:
 * a node without demand is removed (I7), and the RING band's order shares the center-out
 * comparator the visible tier uses.
 */
public final class PredictedAdmission implements AdmissionPolicy<TileKey> {

    /** The viewport rect the center-out comparator measures against; volatile, see class javadoc. */
    private volatile ViewportRect rect;

    /** Re-publishes the rect the center-out comparator measures against; called every viewport change. */
    public void setViewportRect(final ViewportRect published) {
        this.rect = published;
    }

    @Override
    public int tier(final TileNode<TileKey> node) {
        return AdmissionPolicy.demandTier(node);
    }

    @Override
    public int compare(final TileNode<TileKey> a, final TileNode<TileKey> b) {
        final ViewportRect published = rect;
        final long distA = published == null ? 0L : published.centerDistanceSq(a.key);
        final long distB = published == null ? 0L : published.centerDistanceSq(b.key);
        int order = Long.compare(distA, distB);
        if (order != 0) {
            return order;
        }
        return AdmissionPolicy.rowMajorBefore(a.key, b.key);
    }
}
