package cn.net.rms.confluxmap.core.pyramid;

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
}
