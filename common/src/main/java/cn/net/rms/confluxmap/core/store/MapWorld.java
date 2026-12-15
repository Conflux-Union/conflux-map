package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * All in-memory map data for one world session. Discarded wholesale when the
 * session ends; the session token ties every queued job to this instance.
 */
public final class MapWorld {
    private final SessionGuard.Session session;
    private final ConcurrentHashMap<String, ColumnStore> stores = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private volatile boolean active = true;

    public MapWorld(final SessionGuard.Session session) {
        this.session = session;
    }

    public SessionGuard.Session session() {
        return session;
    }

    public ColumnStore store(final MapLayer layer) {
        return stores.computeIfAbsent(layer.cacheId(), id -> new ColumnStore());
    }

    /** Snapshot only populated, transient cave layers without opening stores for unseen heights. */
    public Set<MapLayer> loadedCaveLayers() {
        final Set<MapLayer> layers = new HashSet<>();
        for (final var entry : stores.entrySet()) {
            if (entry.getValue().regionCount() == 0) continue;
            final MapLayer layer = MapLayer.parse(entry.getKey());
            final MapLayer.Type type = layer.type();
            if (!type.persistent() && (type == MapLayer.Type.CAVE_AUTO
                || type == MapLayer.Type.CAVE_SLICE || type.isNetherFloor())) {
                layers.add(layer);
            }
        }
        return Set.copyOf(layers);
    }

    /**
     * Writes through the session boundary. Once the world is sealed, no queued task can mutate it;
     * the session-end disk flush therefore observes every accepted write and no later ones.
     */
    public boolean put(final MapLayer layer, final ChunkSnapshot snapshot, final SampleSource source) {
        lifecycle.readLock().lock();
        try {
            if (!active || snapshot.sessionToken != session.token()) {
                return false;
            }
            return store(layer).put(snapshot, source);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    void deactivate() {
        lifecycle.writeLock().lock();
        try {
            active = false;
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    boolean active() {
        return active;
    }

    public int totalRegions() {
        int n = 0;
        for (final ColumnStore store : stores.values()) {
            n += store.regionCount();
        }
        return n;
    }
}
