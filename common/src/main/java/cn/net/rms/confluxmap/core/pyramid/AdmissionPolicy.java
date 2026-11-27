package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;

/**
 * §3.7 admission strategy, injected by the source: the mechanism ({@link TileScheduler}) owns
 * slots, back-pressure, and the wave ledger, while the policy decides what order work is
 * admitted in. Implementations must be pure and cheap - they are consulted under the
 * scheduler monitor on every dispatch decision.
 */
public interface AdmissionPolicy {

    /** Lower admits first (URGENT=0, then VIEWPORT, RING; source-specific tiers follow). */
    int tier(TileNode node);

    /** Deterministic within a tier (viewport row-major, center distance, ...). */
    int compare(TileNode a, TileNode b);

    /**
     * The demand-tier ladder both planes order work by: a node carrying the URGENT bit
     * admits before one carrying only VIEWPORT, which admits before a node with neither
     * visible bit (the RING band and below). Lower returns first.
     */
    static int demandTier(final TileNode node) {
        if ((node.demand & DemandRegistry.URGENT) != 0) {
            return 0;
        }
        return (node.demand & DemandRegistry.VIEWPORT) != 0 ? 1 : 2;
    }

    /**
     * Row-major tiebreak - ascending tileZ, then ascending tileX - so a pick between equal
     * candidates never depends on the node table's iteration order.
     */
    static int rowMajorBefore(final TileKey candidate, final TileKey incumbent) {
        final int byZ = Integer.compare(candidate.tileZ(), incumbent.tileZ());
        return byZ != 0 ? byZ : Integer.compare(candidate.tileX(), incumbent.tileX());
    }
}
