package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * §3.8: the plane's data plane, plugged into the shared scheduling mechanism. Real and
 * predicted sources implement this; the scheduler never sees their internals. Data-event
 * subscriptions stay as the two concrete entry points ({@code onCoverageChanged},
 * {@code onCorrectionChanged}) - no generic event abstraction.
 */
public interface TileSource {

    /** Whether this plane composes the tile. */
    boolean serves(TileKey key);

    /** Whether the node's inputs still match its last compose (§3.3 freshness). */
    boolean isCurrent(TileNode node);

    /** Worker thread only; returns the update to upload, null = abandon. */
    TileUpdate compose(TileNode node);

    /**
     * Deviation 3: whether the node needs only shade+mask (mip/baseline hit, §3.7 cheap
     * channel). Cheap work runs no wave, books no wave slot, and is dispatched immediately -
     * a visible tile's re-masking must not starve behind a wave. Default false: real work
     * never takes the cheap channel.
     */
    default boolean cheapFor(TileNode node) {
        return false;
    }

    /** The admission order for this plane's work; cached by the scheduler at attach time. */
    AdmissionPolicy admission();
}
