package cn.net.rms.confluxmap.server;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Access-ordered cache of in-flight and completed tasks keyed by request identity. Identical
 * requests share the same {@link Task} instead of starting duplicate work, while idle and
 * completed entries are evicted to stay within a hard capacity. Shared by the Fabric and Paper
 * companions' region page and baseline caches.
 *
 * <p>All operations are synchronized on the cache so adapters can create futures inside the
 * factory while holding the cache lock, matching the original per-map locking.
 */
public final class BoundedTaskCache<K, R> {
    /** One cached future plus the nano-timestamp of the newest request that selected it. */
    public static class Task<R> {
        private final CompletableFuture<R> future;
        private volatile long lastRequestedAtNanos;

        public Task(final CompletableFuture<R> future, final long lastRequestedAtNanos) {
            this.future = future;
            this.lastRequestedAtNanos = lastRequestedAtNanos;
        }

        public CompletableFuture<R> future() {
            return future;
        }

        public long lastRequestedAtNanos() {
            return lastRequestedAtNanos;
        }
    }

    private final int capacity;
    private final long idleTtlNanos;
    private final LinkedHashMap<K, Task<R>> tasks;

    public BoundedTaskCache(final int capacity, final long idleTtlNanos) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.capacity = capacity;
        this.idleTtlNanos = idleTtlNanos;
        this.tasks = new LinkedHashMap<>(Math.min(capacity, 64), 0.75f, true);
    }

    /**
     * Returns the cached task for {@code key}, refreshing its request timestamp, or asks
     * {@code factory} to create one when the cache has room. Returns {@code null} when the cache
     * is full of tasks that cannot be evicted yet.
     */
    public synchronized Task<R> acquire(
        final K key,
        final long nowNanos,
        final Supplier<Task<R>> factory
    ) {
        final Task<R> existing = tasks.get(key);
        if (existing != null) {
            existing.lastRequestedAtNanos = nowNanos;
            return existing;
        }
        makeRoom(nowNanos);
        if (tasks.size() >= capacity) {
            return null;
        }
        final Task<R> created = factory.get();
        if (created == null) {
            return null;
        }
        tasks.put(key, created);
        return created;
    }

    /** Drops every expired entry and completed entries above capacity, oldest access first. */
    public synchronized void evict(final long nowNanos) {
        final Iterator<Map.Entry<K, Task<R>>> iterator = tasks.entrySet().iterator();
        while (iterator.hasNext()) {
            final Task<R> task = iterator.next().getValue();
            final boolean expired = expired(task, nowNanos);
            final boolean overLimit = tasks.size() > capacity && task.future.isDone();
            if (expired || overLimit) {
                task.future.cancel(false);
                iterator.remove();
            }
        }
    }

    /** Removes the mapping only when it still points at {@code task}. */
    public synchronized boolean remove(final K key, final Task<R> task) {
        return tasks.remove(key, task);
    }

    /**
     * Replaces the mapping only when it still points at {@code expected}, so a stale poll can
     * never overwrite a newer task or resurrect a removed entry.
     */
    public synchronized boolean replaceIfSame(
        final K key,
        final Task<R> expected,
        final Task<R> replacement
    ) {
        if (expected == null || tasks.get(key) != expected) {
            return false;
        }
        tasks.put(key, replacement);
        return true;
    }

    /** Removes matching entries, handing each removed task to {@code onRemoved}. */
    public synchronized void removeMatching(
        final Predicate<K> matcher,
        final Consumer<Task<R>> onRemoved
    ) {
        final Iterator<Map.Entry<K, Task<R>>> iterator = tasks.entrySet().iterator();
        while (iterator.hasNext()) {
            final Map.Entry<K, Task<R>> entry = iterator.next();
            if (!matcher.test(entry.getKey())) {
                continue;
            }
            final Task<R> removed = entry.getValue();
            iterator.remove();
            onRemoved.accept(removed);
        }
    }

    /** Cancels every cached future and empties the cache. */
    public synchronized void cancelAll() {
        for (final Task<R> task : tasks.values()) {
            task.future.cancel(false);
        }
        tasks.clear();
    }

    public synchronized int size() {
        return tasks.size();
    }

    public synchronized boolean containsKey(final K key) {
        return tasks.containsKey(key);
    }

    public synchronized Task<R> get(final K key) {
        return tasks.get(key);
    }

    private void makeRoom(final long nowNanos) {
        final Iterator<Map.Entry<K, Task<R>>> iterator = tasks.entrySet().iterator();
        while (tasks.size() >= capacity && iterator.hasNext()) {
            final Task<R> task = iterator.next().getValue();
            if (expired(task, nowNanos) || task.future.isDone()) {
                task.future.cancel(false);
                iterator.remove();
            }
        }
    }

    private boolean expired(final Task<R> task, final long nowNanos) {
        return nowNanos - task.lastRequestedAtNanos > idleTtlNanos;
    }
}
