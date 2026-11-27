package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;

/**
 * The real plane's {@link AdmissionPolicy} (§3.7): tiers granted by demand bits -
 * {@code URGENT > VIEWPORT > RING}, the {@link DemandRegistry} ladder - the visible tiers
 * submitted in viewport row-major order (the parity of {@code TileService.nearestDirty}'s
 * in-viewport pick, TileService.java:773-779), and the RING band ordered by the squared
 * distance from the tile's CENTER to the published viewpoint - {@code dx = originBlockX +
 * (128L << lod) - viewpointX}, the tile's own half edge, TileService.java:784-793 - with
 * row-major as the deterministic tiebreak so a pick never depends on the node table's
 * iteration order.
 *
 * <p>The policy is cached by the scheduler at attach, so the viewpoint rides along as one
 * volatile field the plane owner re-publishes per tick (the parity of TileService.java:92
 * and {@link PredictedAdmission}'s rect field). Packed into a single {@code long} so the
 * comparator's two reads come from one publish - {@code nearestDirty}'s two volatile ints
 * can straddle a republish; {@code volatile} because dispatch reads it under the scheduler
 * monitor while the render thread writes it.
 */
public final class RealAdmission implements AdmissionPolicy {

    /** The published viewpoint, {@code (blockX << 32) | (blockZ & 0xFFFFFFFF)}. */
    private volatile long viewpoint;

    /** Re-publishes the viewer position the RING comparator measures against; called per tick. */
    public void setViewpoint(final int blockX, final int blockZ) {
        viewpoint = ((long) blockX << 32) | (blockZ & 0xFFFFFFFFL);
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
        if (inRingBand(a) && inRingBand(b)) {
            final long published = viewpoint;
            final int order = Long.compare(
                centerDistanceSq(a.key, (int) (published >> 32), (int) published),
                centerDistanceSq(b.key, (int) (published >> 32), (int) published)
            );
            if (order != 0) {
                return order;
            }
        }
        return rowMajorBefore(a.key, b.key);
    }

    /** Neither demand bit grants a visible tier, so only the RING band orders by distance. */
    private static boolean inRingBand(final TileNode node) {
        return (node.demand & (DemandRegistry.URGENT | DemandRegistry.VIEWPORT)) == 0;
    }

    /** Parity with TileService.java:786-789; the key is the tile's center, not its corner. */
    private static long centerDistanceSq(
        final TileKey key, final int viewpointX, final int viewpointZ
    ) {
        final long half = 128L << key.lod();
        final long dx = key.originBlockX() + half - viewpointX;
        final long dz = key.originBlockZ() + half - viewpointZ;
        return dx * dx + dz * dz;
    }

    /** Row-major tiebreak, parity with TileService.java:798-801; deterministic within equal distance. */
    private static int rowMajorBefore(final TileKey candidate, final TileKey current) {
        final int byZ = Integer.compare(candidate.tileZ(), current.tileZ());
        return byZ != 0 ? byZ : Integer.compare(candidate.tileX(), current.tileX());
    }
}
