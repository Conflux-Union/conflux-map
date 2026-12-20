package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The bounded, key-deduped render-thread upload queue, shared by every composition producer.
 * Composition runs on worker threads; only {@link #drain} is meant to be called from the render
 * thread.
 *
 * <p>The queue is bounded, so a burst of compositions can outrun the render thread. What it
 * must never do is forget one: composition takes its tile out of the producer's dirty map, and
 * the renderer only re-requests a tile whose texture is missing entirely - so a dropped update
 * would leave an on-screen tile frozen at whatever it last uploaded, missing every chunk
 * captured since, until something unrelated evicted its texture. An evicted update is therefore
 * handed back to whoever can compose it again instead of being forgotten: {@code onEvicted}
 * receives each key dropped for capacity, one call per key in drop order, always outside the
 * mailbox monitor.
 *
 * <p>The callback re-enters a pyramid, so a caller holding one takes {@link #enqueue} under it
 * and {@link #notifyEvicted} after releasing it; {@link #submit} is for a caller holding nothing
 * the recompose blocks on.
 */
public final class UploadMailbox {
    /** Maximum queued uploads; a submission over this evicts the oldest pending entry. */
    public static final int CAPACITY = 128;

    private final Consumer<TileCacheKey> onEvicted;
    /** Guarded by {@code this}: pending uploads in submission order, merged per key. */
    private final LinkedHashMap<TileCacheKey, TileUpdate> uploads = new LinkedHashMap<>();
    /**
     * Guarded by {@code this}: the demand tier ({@link DemandRegistry} bits) each entry was
     * last submitted under. The drain pops the urgent/viewport band before ring-only;
     * submission order holds within a band.
     */
    private final Map<TileCacheKey, Integer> tiers = new HashMap<>();

    public UploadMailbox(final Consumer<TileCacheKey> onEvicted) {
        this.onEvicted = onEvicted;
    }

    /** Drops every queued upload without requeueing any of them: session invalidation. */
    public void clear() {
        synchronized (this) {
            uploads.clear();
            tiers.clear();
        }
    }

    /** Snapshot of the queued count, for producer-side capacity checks. */
    public synchronized int pending() {
        return uploads.size();
    }

    /**
     * Queues a finished composition for the render thread. Tier-less entries count as visible
     * work: {@link #submit(TileUpdate)} carries no demand tier to pass.
     */
    public void submit(final TileUpdate update) {
        submit(update, DemandRegistry.VIEWPORT);
    }

    /**
     * Queues a finished composition under the node's demand tier and notifies what it evicted;
     * for a caller holding nothing the recompose blocks on.
     */
    public void submit(final TileUpdate update, final int tier) {
        notifyEvicted(enqueue(update, tier));
    }

    /**
     * Queues a finished composition under the node's demand tier and reports the keys it dropped
     * for capacity, oldest first, without notifying them - {@link #notifyEvicted} does that once
     * the caller holds no lock the recompose re-enters. See {@link #drain} for the band order.
     */
    public List<TileCacheKey> enqueue(final TileUpdate update, final int tier) {
        synchronized (this) {
            return enqueueLocked(update, tier);
        }
    }

    /** Hands each capacity-dropped key back to whoever can compose it again, in drop order. */
    public void notifyEvicted(final List<TileCacheKey> evicted) {
        // Not under the mailbox monitor: the recompose re-enters a pyramid's request path.
        for (final TileCacheKey key : evicted) {
            onEvicted.accept(key);
        }
    }

    /**
     * Drops queued uploads matching a plane predicate and returns the removed keys in queue
     * order, so the owning plane can clear the matching nodes' {@code uploadQueued} flags - a
     * node must never wait on an upload that will never land.
     */
    public List<TileCacheKey> discard(final Predicate<TileCacheKey> predicate) {
        final List<TileCacheKey> removed = new ArrayList<>();
        synchronized (this) {
            final java.util.Iterator<Map.Entry<TileCacheKey, TileUpdate>> it =
                uploads.entrySet().iterator();
            while (it.hasNext()) {
                final TileCacheKey key = it.next().getKey();
                if (predicate.test(key)) {
                    removed.add(key);
                    it.remove();
                    tiers.remove(key);
                }
            }
        }
        return removed;
    }

    /**
     * Render thread: pop up to {@code max} freshly-composed tiles to upload to the GPU - the
     * urgent/viewport band first, then ring-only, submission order within each.
     */
    public List<TileUpdate> drain(final int max) {
        if (max <= 0) {
            return List.of();
        }
        synchronized (this) {
            if (uploads.isEmpty()) {
                return List.of();
            }
            final List<TileUpdate> result = new ArrayList<>(Math.min(max, uploads.size()));
            collectBand(result, max, true);
            if (result.size() < max && !uploads.isEmpty()) {
                collectBand(result, max, false);
            }
            return result;
        }
    }

    /** Caller must hold the monitor: pops one band in submission order, removing what it takes. */
    private void collectBand(
        final List<TileUpdate> result, final int max, final boolean visible
    ) {
        final java.util.Iterator<Map.Entry<TileCacheKey, TileUpdate>> it =
            uploads.entrySet().iterator();
        while (it.hasNext() && result.size() < max) {
            final Map.Entry<TileCacheKey, TileUpdate> entry = it.next();
            final TileCacheKey key = entry.getKey();
            final int tier = tiers.getOrDefault(key, 0);
            if (((tier & (DemandRegistry.URGENT | DemandRegistry.VIEWPORT)) != 0) == visible) {
                result.add(entry.getValue());
                it.remove();
                tiers.remove(key);
            }
        }
    }

    /** Caller must hold the monitor. Returns the keys evicted by queue capacity for recompose. */
    private List<TileCacheKey> enqueueLocked(final TileUpdate update, final int tier) {
        final TileUpdate pending = uploads.remove(update.key());
        uploads.put(
            update.key(),
            pending == null ? update : TileUpdate.merge(pending, update)
        );
        // The newest submission's tier wins: a higher-tier rework upgrades the pixels already parked.
        tiers.put(update.key(), tier);
        if (uploads.size() <= CAPACITY) {
            return List.of();
        }
        final List<TileCacheKey> evicted = new ArrayList<>();
        while (uploads.size() > CAPACITY) {
            final TileCacheKey oldest = uploads.keySet().iterator().next();
            uploads.remove(oldest);
            tiers.remove(oldest);
            evicted.add(oldest);
        }
        return evicted;
    }
}
