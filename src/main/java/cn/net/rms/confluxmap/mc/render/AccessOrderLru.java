package cn.net.rms.confluxmap.mc.render;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import cn.net.rms.confluxmap.core.model.TileKey;

/**
 * The access-order LRU behind {@link TileTextureManager}'s texture map, plus a plain index
 * so a probe can resolve an entry without the access-order side effect: {@link #get} is the
 * binding path and ages the entry to the fresh end, {@link #peek} answers read-only queries
 * without moving anything, and the iterator's remove keeps both views in step.
 */
final class AccessOrderLru<V> {

    /** Access-order so the least-recently-bound entry is always first (LRU eviction). */
    private final LinkedHashMap<TileKey, V> map = new LinkedHashMap<>(64, 0.75f, true);
    private final Map<TileKey, V> index = new HashMap<>();

    void put(final TileKey key, final V value) {
        map.put(key, value);
        index.put(key, value);
    }

    /** Access-ordered read: the entry moves to the fresh end, exactly like a bind does. */
    V get(final TileKey key) {
        return map.get(key);
    }

    /** Read-only probe: resolves through the plain index and leaves the LRU order untouched. */
    V peek(final TileKey key) {
        return index.get(key);
    }

    boolean containsKey(final TileKey key) {
        return map.containsKey(key);
    }

    int size() {
        return map.size();
    }

    void clear() {
        map.clear();
        index.clear();
    }

    /** Oldest-first; the iterator's remove drops the entry from both views. */
    Iterator<Map.Entry<TileKey, V>> iterator() {
        return new Iterator<>() {
            private final Iterator<Map.Entry<TileKey, V>> delegate = map.entrySet().iterator();
            private TileKey lastKey;

            @Override
            public boolean hasNext() {
                return delegate.hasNext();
            }

            @Override
            public Map.Entry<TileKey, V> next() {
                final Map.Entry<TileKey, V> entry = delegate.next();
                lastKey = entry.getKey();
                return entry;
            }

            @Override
            public void remove() {
                delegate.remove();
                index.remove(lastKey);
            }
        };
    }

    Set<TileKey> keySet() {
        return map.keySet();
    }
}
