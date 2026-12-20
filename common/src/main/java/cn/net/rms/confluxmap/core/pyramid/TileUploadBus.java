package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * The shared upload boundary between composition planes and the render-side texture cache. It
 * exclusively owns one {@link UploadMailbox} and routes every callback - capacity displacement,
 * render-thread requests, drain notifications, retention and eviction - to the registered
 * {@link TilePlane} whose {@code owns(key)} matches. No plane holds a reference to another.
 */
public final class TileUploadBus {
    private final UploadMailbox mailbox;
    private final CopyOnWriteArrayList<TilePlane> planes = new CopyOnWriteArrayList<>();

    public TileUploadBus() {
        this.mailbox = new UploadMailbox(this::dispatchDisplaced);
    }

    /** Registers a plane so it receives the callbacks for keys it owns; idempotent. */
    public void registerPlane(final TilePlane plane) {
        if (plane != null) {
            planes.addIfAbsent(plane);
        }
    }

    public void unregisterPlane(final TilePlane plane) {
        planes.remove(plane);
    }

    /** The single bounded queue every registered plane's pyramid commits into. */
    public UploadMailbox mailbox() {
        return mailbox;
    }

    /**
     * Render thread: pop up to {@code max} updates and notify every registered plane of the
     * drained batch. Empty drains notify nobody.
     */
    public List<TileUpdate> drainUploads(final int max) {
        final List<TileUpdate> drained = mailbox.drain(max);
        if (!drained.isEmpty()) {
            for (final TilePlane plane : planes) {
                plane.onUploadsDrained(drained);
            }
        }
        return drained;
    }

    /** Render thread: request the tile from the plane that owns {@code key}. */
    public void requestTile(final TileCacheKey key) {
        for (final TilePlane plane : planes) {
            if (plane.owns(key)) {
                plane.requestTile(key);
                return;
            }
        }
    }

    /** Render thread: the tile's texture or tracked empty slot became resident. */
    public void notifyTileRetained(final TileCacheKey key) {
        for (final TilePlane plane : planes) {
            if (plane.owns(key)) {
                plane.onTileRetained(key);
                return;
            }
        }
    }

    /** Render thread: the tile's texture or tracked empty slot was evicted or released. */
    public void notifyTileEvicted(final TileCacheKey key) {
        for (final TilePlane plane : planes) {
            if (plane.owns(key)) {
                plane.onTileEvicted(key);
                return;
            }
        }
    }

    /** Render thread: whether any registered plane requested per-tile upload timing. */
    public boolean needsUploadTiming() {
        for (final TilePlane plane : planes) {
            if (plane.needsUploadTiming()) {
                return true;
            }
        }
        return false;
    }

    /** Render thread: notify the owning plane that {@code key}'s GPU upload completed. */
    public void notifyTileUploaded(final TileCacheKey key, final long uploadNanos) {
        for (final TilePlane plane : planes) {
            if (plane.owns(key)) {
                plane.onTileUploaded(key, uploadNanos);
                return;
            }
        }
    }

    /**
     * Any thread: notify all registered planes that queued uploads were discarded and mailbox
     * capacity is available again. Must be called outside pyramid and mailbox monitors.
     */
    public void notifyUploadCapacityFreed() {
        for (final TilePlane plane : planes) {
            plane.onUploadCapacityFreed();
        }
    }

    /**
     * Atomically drops the queued uploads owned by {@code plane} and returns the removed keys,
     * so the plane can clear the matching nodes' {@code uploadQueued} flags. Other planes'
     * queued uploads are untouched.
     */
    public List<TileCacheKey> discardForPlane(final TilePlane plane) {
        return discardForPlane(plane::owns);
    }

    /** Predicate-filtered counterpart of {@link #discardForPlane(TilePlane)}. */
    public List<TileCacheKey> discardForPlane(final Predicate<TileCacheKey> filter) {
        return mailbox.discard(filter);
    }

    /** Mailbox capacity eviction callback: hand the key back to the plane that composes it. */
    private void dispatchDisplaced(final TileCacheKey key) {
        for (final TilePlane plane : planes) {
            if (plane.owns(key)) {
                plane.onUploadDisplaced(key);
                return;
            }
        }
    }
}
