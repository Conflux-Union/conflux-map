package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The plane's data plane, plugged into the shared scheduling mechanism. Real and
 * predicted sources implement this; the scheduler never sees their internals. No data-event
 * subscription lives on this interface: capture and correction events enter the pyramid
 * through its own demand and stale-mark entry points, and this interface only answers the
 * scheduling queries below.
 */
public interface TileSource {

    /** Whether this plane composes the tile. */
    boolean serves(TileKey key);

    /** Whether the node's inputs still match its last compose (freshness). */
    boolean isCurrent(TileNode node);

    /** Worker thread only; returns the update to upload, null = abandon. */
    TileUpdate compose(TileNode node);

    /**
     * Whether the node needs only shade+mask (a mip or baseline hit): the cheap channel.
     * Cheap work runs no wave, books no wave slot, and is dispatched immediately -
     * a visible tile's re-masking must not starve behind a wave. Default false: real work
     * never takes the cheap channel.
     */
    default boolean cheapFor(TileNode node) {
        return false;
    }

    /**
     * Whether the node belongs to a staged wave this source composes through the
     * six-stage skeleton. A pure query - source-side facts only (dimension, layer, seed
     * state) - so the pyramid's assembly pass can call it outside every monitor. Default
     * false: real work never stages.
     */
    default boolean stageable(TileNode node) {
        return false;
    }

    /**
     * The pyramid hands a formed wave group to the source, once, outside its
     * lock. The members' list carries the group's size and membership; the source registers
     * its staging table there, the first member to compose builds the exact-size wave
     * composer from the registered group, and the registration clears when the whole group
     * finishes composing. {@code stageable} stays a pure query; this tell is the one stateful
     * seam. Default: no staging table.
     */
    default void stageWave(java.util.List<TileNode> members) {
    }

    /** The admission order for this plane's work; cached by the scheduler at attach time. */
    AdmissionPolicy admission();
}
