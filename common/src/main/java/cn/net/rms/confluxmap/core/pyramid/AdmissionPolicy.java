package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileCacheKey;

/**
 * Admission strategy, injected by the source: the mechanism ({@link TileScheduler}) owns
 * capacity and upload back-pressure, while the policy decides what order work is
 * admitted in. Implementations must be pure and cheap - they are consulted under the
 * scheduler monitor on every dispatch decision.
 */
public interface AdmissionPolicy<K extends TileCacheKey> {

    /** Lower admits first (URGENT=0, then VIEWPORT, RING; source-specific tiers follow). */
    int tier(TileNode<K> node);

    /** Deterministic within a tier (viewport row-major, center distance, ...). */
    int compare(TileNode<K> a, TileNode<K> b);

    /**
     * The demand-tier ladder every plane orders work by: a node carrying the URGENT bit
     * admits before one carrying only VIEWPORT, which admits before a node with neither
     * visible bit (the RING band and below). Lower returns first.
     */
    static int demandTier(final TileNode<?> node) {
        if ((node.demand & DemandRegistry.URGENT) != 0) {
            return 0;
        }
        return (node.demand & DemandRegistry.VIEWPORT) != 0 ? 1 : 2;
    }

    /**
     * Row-major tiebreak - ascending gridZ, then ascending gridX - so a pick between equal
     * candidates never depends on the node table's iteration order.
     */
    static int rowMajorBefore(final TileCacheKey candidate, final TileCacheKey incumbent) {
        final int byZ = Integer.compare(candidate.gridZ(), incumbent.gridZ());
        return byZ != 0 ? byZ : Integer.compare(candidate.gridX(), incumbent.gridX());
    }
}
