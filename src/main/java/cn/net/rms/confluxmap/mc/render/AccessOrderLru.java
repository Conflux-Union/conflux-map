package cn.net.rms.confluxmap.mc.render;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * The access-order LRU behind {@link TileTextureManager}'s texture map backed by a single
 * {@link HashMap} plus an intrusive doubly-linked list: {@link #get} is the binding path and
 * ages the entry to the fresh end in O(1), {@link #peek} answers read-only queries without
 * moving anything, and {@link #iterator} walks oldest-first with O(1) removal. Generic over
 * the key type so any {@code TileCacheKey} plane can reuse it.
 */
final class AccessOrderLru<K, V> {

    private static final class Node<K, V> implements Map.Entry<K, V> {
        final K key;
        V value;
        Node<K, V> prev;
        Node<K, V> next;

        Node(final K key, final V value) {
            this.key = key;
            this.value = value;
        }

        @Override
        public K getKey() {
            return key;
        }

        @Override
        public V getValue() {
            return value;
        }

        @Override
        public V setValue(final V newValue) {
            final V previous = value;
            value = newValue;
            return previous;
        }
    }

    private final HashMap<K, Node<K, V>> index = new HashMap<>(64, 0.75f);
    /** Oldest (least-recently-used) node. */
    private Node<K, V> head;
    /** Newest (most-recently-used) node. */
    private Node<K, V> tail;

    void put(final K key, final V value) {
        final Node<K, V> existing = index.get(key);
        if (existing != null) {
            existing.value = value;
            moveToTail(existing);
            return;
        }
        final Node<K, V> node = new Node<>(key, value);
        index.put(key, node);
        appendTail(node);
    }

    /** Access-ordered read: the entry moves to the fresh end, exactly like a bind does. */
    V get(final K key) {
        final Node<K, V> node = index.get(key);
        if (node == null) {
            return null;
        }
        moveToTail(node);
        return node.value;
    }

    /** Read-only probe: resolves through the index and leaves the LRU order untouched. */
    V peek(final K key) {
        final Node<K, V> node = index.get(key);
        return node == null ? null : node.value;
    }

    boolean containsKey(final K key) {
        return index.containsKey(key);
    }

    int size() {
        return index.size();
    }

    void clear() {
        index.clear();
        head = null;
        tail = null;
    }

    /** Oldest-first; the iterator's remove drops the entry from both the list and the index. */
    Iterator<Map.Entry<K, V>> iterator() {
        return new Iterator<>() {
            private Node<K, V> next = head;
            private Node<K, V> current;

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public Map.Entry<K, V> next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                current = next;
                next = next.next;
                return current;
            }

            @Override
            public void remove() {
                if (current == null) {
                    throw new IllegalStateException();
                }
                index.remove(current.key);
                unlink(current);
                current = null;
            }
        };
    }

    Set<K> keySet() {
        return index.keySet();
    }

    private void appendTail(final Node<K, V> node) {
        node.prev = tail;
        node.next = null;
        if (tail == null) {
            head = node;
        } else {
            tail.next = node;
        }
        tail = node;
    }

    private void moveToTail(final Node<K, V> node) {
        if (node == tail) {
            return;
        }
        unlink(node);
        appendTail(node);
    }

    private void unlink(final Node<K, V> node) {
        final Node<K, V> prev = node.prev;
        final Node<K, V> next = node.next;
        if (prev == null) {
            head = next;
        } else {
            prev.next = next;
        }
        if (next == null) {
            tail = prev;
        } else {
            next.prev = prev;
        }
        node.prev = null;
        node.next = null;
    }
}
