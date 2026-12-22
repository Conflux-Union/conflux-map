package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The plane's data plane, plugged into the shared scheduling mechanism. Real and
 * predicted sources implement this; the scheduler never sees their internals. No data-event
 * subscription lives on this interface: capture and correction events enter the pyramid
 * through its own demand and stale-mark entry points, and this interface only answers the
 * scheduling queries below.
 */
public interface TileSource<K extends TileCacheKey> {

    /** Whether this plane composes the tile. */
    boolean serves(K key);

    /** Whether the node's inputs still match its last compose (freshness). */
    boolean isCurrent(TileNode<K> node);

    /** Worker thread only; returns the update to upload, null = abandon. */
    TileUpdate compose(TileNode<K> node);

    /**
     * Whether the node needs only shade+mask (a mip or baseline hit): the cheap channel.
     * Cheap work books no composition slot, so a visible tile's re-masking never starves
     * behind a composition; it does queue for upload room like any other work. Default
     * false: real work never takes the cheap channel.
     */
    default boolean cheapFor(TileNode<K> node) {
        return false;
    }

    /**
     * Called inside {@link TilePyramid#commit}'s monitor when a compose result is accepted and
     * enqueued into the upload mailbox. Implementations must be lock-free and fast (for example,
     * promoting staged per-node state into a {@code ConcurrentHashMap}); never acquire external
     * locks or re-enter the pyramid.
     */
    default void onCommitAccepted(TileNode<K> node) {
    }

    /**
     * Called inside {@link TilePyramid#commit}'s monitor (or if {@link #compose} throws) when a
     * compose result is dropped or abandoned. Implementations must be lock-free and fast; never
     * acquire external locks or re-enter the pyramid.
     */
    default void onCommitDropped(TileNode<K> node) {
    }

    /**
     * Called outside {@link TilePyramid#commit}'s monitor after an accepted commit (for example,
     * to schedule asynchronous follow-up work).
     */
    default void afterCommitAccepted(TileNode<K> node) {
    }

    /** The admission order for this plane's work; cached by the scheduler at attach time. */
    AdmissionPolicy<K> admission();
}
