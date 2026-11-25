package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
        }
    }

    /** Snapshot of the queued count, for producer-side capacity checks. */
    public synchronized int pending() {
        return uploads.size();
    }

    /** Queues a finished composition for the render thread; see {@link #submit(TileUpdate, Long)}. */
    public void submit(final TileUpdate update) {
        submit(update, null);
    }

    /**
     * Queues a finished composition for the render thread, evicting the oldest pending upload
     * while the queue is over capacity. A non-null {@code expectedGeneration} older than the
     * mirrored generation drops the update instead of queueing it.
     */
    public void submit(final TileUpdate update, final Long expectedGeneration) {
        final List<TileKey> evicted;
        synchronized (this) {
            if (expectedGeneration != null && expectedGeneration.longValue() != generation) {
                return;
            }
            evicted = enqueueLocked(update);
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
        }
    }

    /** Render thread: pop up to {@code max} freshly-composed tiles to upload to the GPU. */
    public List<TileUpdate> drain(final int max) {
        final List<TileUpdate> result = new ArrayList<>(Math.min(max, CAPACITY));
        synchronized (this) {
            final var it = uploads.entrySet().iterator();
            while (it.hasNext() && result.size() < max) {
                result.add(it.next().getValue());
                it.remove();
            }
        }
        return result;
    }

    /** Caller must hold the monitor. Returns the keys evicted by queue capacity for recompose. */
    private List<TileKey> enqueueLocked(final TileUpdate update) {
        final TileUpdate pending = uploads.remove(update.key());
        uploads.put(
            update.key(),
            pending == null ? update : TileUpdate.merge(pending, update)
        );
        if (uploads.size() <= CAPACITY) {
            return List.of();
        }
        final List<TileKey> evicted = new ArrayList<>();
        while (uploads.size() > CAPACITY) {
            final TileKey oldest = uploads.keySet().iterator().next();
            uploads.remove(oldest);
            evicted.add(oldest);
        }
        return evicted;
    }
}
