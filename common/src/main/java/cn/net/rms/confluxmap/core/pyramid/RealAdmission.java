package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;

/**
 * The real plane's {@link AdmissionPolicy}: tiers granted by demand bits - {@code URGENT >
 * VIEWPORT > RING}, the {@link DemandRegistry} ladder. The RING band (neither visible bit
 * set) orders by the squared distance from the tile's CENTER to the published viewpoint -
 * {@code dx = originBlockX + (128L << lod) - viewpointX}, the tile's own half edge - while
 * the visible tiers ignore distance and submit in viewport row-major order; equal distances
 * break by row-major, so a pick never depends on the node table's iteration order.
 *
 * <p>The policy is cached by the scheduler at attach, so the viewpoint rides along as one
 * volatile field the plane owner re-publishes per tick. Packed into a single {@code long} so
 * the comparator's two reads come from one publish - two volatile ints can straddle a
 * republish; {@code volatile} because dispatch reads it under the scheduler monitor while
 * the render thread writes it.
 */
public final class RealAdmission implements AdmissionPolicy<TileKey> {

    /** The published viewpoint, {@code (blockX << 32) | (blockZ & 0xFFFFFFFF)}. */
    private volatile long viewpoint;

    /** Re-publishes the viewer position the RING comparator measures against; called per tick. */
    public void setViewpoint(final int blockX, final int blockZ) {
        viewpoint = ((long) blockX << 32) | (blockZ & 0xFFFFFFFFL);
    }

    @Override
    public int tier(final TileNode<TileKey> node) {
        return AdmissionPolicy.demandTier(node);
    }

    @Override
    public int compare(final TileNode<TileKey> a, final TileNode<TileKey> b) {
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
        return AdmissionPolicy.rowMajorBefore(a.key, b.key);
    }

    /** Neither demand bit grants a visible tier, so only the RING band orders by distance. */
    private static boolean inRingBand(final TileNode<?> node) {
        return (node.demand & (DemandRegistry.URGENT | DemandRegistry.VIEWPORT)) == 0;
    }

    /** Measures from the tile's center, not its corner. */
    private static long centerDistanceSq(
        final TileKey key, final int viewpointX, final int viewpointZ
    ) {
        final long half = 128L << key.lod();
        final long dx = key.originBlockX() + half - viewpointX;
        final long dz = key.originBlockZ() + half - viewpointZ;
        return dx * dx + dz * dz;
    }
}
