package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;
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
 */
public final class UploadMailbox {
    /** Maximum queued uploads; a submission over this evicts the oldest pending entry. */
    public static final int CAPACITY = 64;

    private final Consumer<TileKey> onEvicted;
    /** Guarded by {@code this}: pending uploads in submission order, merged per key. */
    private final LinkedHashMap<TileKey, TileUpdate> uploads = new LinkedHashMap<>();
    /**
     * Guarded by {@code this}: the demand tier ({@link DemandRegistry} bits) each entry was
     * last submitted under. The drain pops the urgent/viewport band before ring-only (risk R6);
     * submission order holds within a band.
     */
    private final Map<TileKey, Integer> tiers = new HashMap<>();
    /**
     * Guarded by {@code this}: mirror of the producer's composition generation. A submission
     * carrying an older generation is a result whose global rendering inputs changed while it
     * was being composed; it is dropped instead of queued.
     */
    private long generation;

    public UploadMailbox(final Consumer<TileKey> onEvicted) {
        this.onEvicted = onEvicted;
    }

    /**
     * Refreshes the generation mirror, from the same critical section that bumps the mirrored
     * value; otherwise a submission could slip an obsolete result past the drop check between
     * the bump and the refresh.
     */
    public void setGeneration(final long generation) {
        synchronized (this) {
            this.generation = generation;
        }
    }

    /** Drops every queued upload without requeueing any of them: session or generation invalidation. */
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
     * work: the real plane's pump only composes viewport tiles.
     */
    public void submit(final TileUpdate update) {
        submit(update, DemandRegistry.VIEWPORT);
    }

    /** As {@link #submit(TileUpdate, int)} for the real plane's generation-checked submissions. */
    public void submit(final TileUpdate update, final Long expectedGeneration) {
        submit(update, expectedGeneration, DemandRegistry.VIEWPORT);
    }

    /**
     * Queues a finished composition under the node's demand tier, evicting the oldest pending
     * upload over capacity; see {@link #drain} for the band order.
     */
    public void submit(final TileUpdate update, final int tier) {
        submit(update, null, tier);
    }

    /**
     * Shared enqueue body. A non-null {@code expectedGeneration} older than the mirrored
     * generation drops the update instead of queueing it.
     */
    private void submit(
        final TileUpdate update, final Long expectedGeneration, final int tier
    ) {
        final List<TileKey> evicted;
        synchronized (this) {
            if (expectedGeneration != null && expectedGeneration.longValue() != generation) {
                return;
            }
            evicted = enqueueLocked(update, tier);
        }
        // Outside the monitor: recomposing goes back through the producer's dirty map and pump.
        for (final TileKey key : evicted) {
            onEvicted.accept(key);
        }
    }

    /** Drops queued uploads matching a cache-plane predicate before that plane is rebuilt. */
    public void discard(final Predicate<TileKey> predicate) {
        synchronized (this) {
            uploads.keySet().removeIf(predicate);
            tiers.keySet().removeIf(predicate);
        }
    }

    /**
     * Render thread: pop up to {@code max} freshly-composed tiles to upload to the GPU - the
     * urgent/viewport band first, then ring-only, submission order within each.
     */
    public List<TileUpdate> drain(final int max) {
        final List<TileUpdate> result = new ArrayList<>(Math.min(max, CAPACITY));
        synchronized (this) {
            collectBand(result, max, true);
            if (result.size() < max) {
                collectBand(result, max, false);
            }
        }
        return result;
    }

    /** Caller must hold the monitor: pops one band in submission order, removing what it takes. */
    private void collectBand(
        final List<TileUpdate> result, final int max, final boolean visible
    ) {
        final List<TileKey> taken = new ArrayList<>();
        for (final Map.Entry<TileKey, TileUpdate> entry : uploads.entrySet()) {
            if (result.size() >= max) {
                break;
            }
            final int tier = tiers.getOrDefault(entry.getKey(), 0);
            if (((tier & (DemandRegistry.URGENT | DemandRegistry.VIEWPORT)) != 0) == visible) {
                result.add(entry.getValue());
                taken.add(entry.getKey());
            }
        }
        for (final TileKey key : taken) {
            uploads.remove(key);
            tiers.remove(key);
        }
    }

    /** Caller must hold the monitor. Returns the keys evicted by queue capacity for recompose. */
    private List<TileKey> enqueueLocked(final TileUpdate update, final int tier) {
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
        final List<TileKey> evicted = new ArrayList<>();
        while (uploads.size() > CAPACITY) {
            final TileKey oldest = uploads.keySet().iterator().next();
            uploads.remove(oldest);
            tiers.remove(oldest);
            evicted.add(oldest);
        }
        return evicted;
    }
}
