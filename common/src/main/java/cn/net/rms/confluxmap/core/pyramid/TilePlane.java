package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.List;

/**
 * One peer composition plane plugged into a shared {@link TileUploadBus} and the render-side
 * texture cache. Every callback is fanned out by {@link TileUploadBus} only to the plane whose
 * {@link #owns(TileCacheKey)} matches the key, so planes never reference one another.
 */
public interface TilePlane {
    /** Fast predicate matching the keys this plane composes. */
    boolean owns(TileCacheKey key);

    /** Render thread: cache miss on bind - request asynchronous composition for {@code key}. */
    void requestTile(TileCacheKey key);

    /** Render thread: a GPU texture or tracked empty-tile slot for {@code key} became resident. */
    default void onTileRetained(TileCacheKey key) {
    }

    /**
     * Render thread: the shared mailbox drained a batch of updates. The plane marks its landed
     * keys resident and releases its scheduler's upload back-pressure.
     */
    void onUploadsDrained(List<TileUpdate> drained);

    /** Any thread: the mailbox displaced an un-drained update for capacity; re-queue it. */
    void onUploadDisplaced(TileCacheKey key);

    /**
     * Any thread: queued uploads were discarded from the shared mailbox, freeing capacity. Planes
     * should release scheduler back-pressure so parked compositions can proceed.
     */
    default void onUploadCapacityFreed() {
    }

    /** Render thread: whether this plane wants per-tile GPU upload timing callbacks. */
    default boolean needsUploadTiming() {
        return false;
    }

    /**
     * Render thread: the GPU texture upload for {@code key} finished in {@code uploadNanos}.
     * Called only when {@link #needsUploadTiming()} returned {@code true} for the upload.
     */
    default void onTileUploaded(TileCacheKey key, long uploadNanos) {
    }

    /** Render thread: the GPU texture or tracked empty-tile slot for {@code key} was evicted. */
    void onTileEvicted(TileCacheKey key);
}
