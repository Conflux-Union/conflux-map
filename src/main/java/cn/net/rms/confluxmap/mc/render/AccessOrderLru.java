package cn.net.rms.confluxmap.mc.render;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The access-order LRU behind {@link TileTextureManager}'s texture map, plus a plain index
 * so a probe can resolve an entry without the access-order side effect: {@link #get} is the
 * binding path and ages the entry to the fresh end, {@link #peek} answers read-only queries
 * without moving anything, and the iterator's remove keeps both views in step. Generic over
 * the key type so any {@code TileCacheKey} plane can reuse it.
 */
final class AccessOrderLru<K, V> {

    /** Access-order so the least-recently-bound entry is always first (LRU eviction). */
    private final LinkedHashMap<K, V> map = new LinkedHashMap<>(64, 0.75f, true);
    private final Map<K, V> index = new HashMap<>();

    void put(final K key, final V value) {
        map.put(key, value);
        index.put(key, value);
    }

    /** Access-ordered read: the entry moves to the fresh end, exactly like a bind does. */
    V get(final K key) {
        return map.get(key);
    }

    /** Read-only probe: resolves through the plain index and leaves the LRU order untouched. */
    V peek(final K key) {
        return index.get(key);
    }

    boolean containsKey(final K key) {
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
    Iterator<Map.Entry<K, V>> iterator() {
        return new Iterator<>() {
            private final Iterator<Map.Entry<K, V>> delegate = map.entrySet().iterator();
            private K lastKey;

            @Override
            public boolean hasNext() {
                return delegate.hasNext();
            }

            @Override
            public Map.Entry<K, V> next() {
                final Map.Entry<K, V> entry = delegate.next();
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

    Set<K> keySet() {
        return map.keySet();
    }
}
