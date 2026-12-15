package cn.net.rms.confluxmap.server;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/** Eviction policy for a bounded, access-ordered task map. Callers hold the map's monitor. */
final class BoundedTaskCache<T> {
    private final LinkedHashMap<?, T> tasks;
    private final int limit;
    private final long idleTtlNanos;
    private final Function<T, Future<?>> future;
    private final ToLongFunction<T> lastRequestedAtNanos;

    BoundedTaskCache(
        final LinkedHashMap<?, T> tasks,
        final int limit,
        final long idleTtlNanos,
        final Function<T, Future<?>> future,
        final ToLongFunction<T> lastRequestedAtNanos
    ) {
        this.tasks = tasks;
        this.limit = limit;
        this.idleTtlNanos = idleTtlNanos;
        this.future = future;
        this.lastRequestedAtNanos = lastRequestedAtNanos;
    }

    void evict(final long nowNanos) {
        final Iterator<T> iterator = tasks.values().iterator();
        while (iterator.hasNext()) {
            final T task = iterator.next();
            final boolean expired = isExpired(task, nowNanos);
            final boolean overLimit = tasks.size() > limit && future.apply(task).isDone();
            if (expired || overLimit) {
                future.apply(task).cancel(false);
                iterator.remove();
            }
            if (tasks.size() <= limit && !expired) {
                break;
            }
        }
    }

    /** Tries to free a slot without displacing unfinished tasks that are still fresh. */
    boolean makeCapacity(final long nowNanos) {
        final Iterator<T> iterator = tasks.values().iterator();
        while (tasks.size() >= limit && iterator.hasNext()) {
            final T task = iterator.next();
            if (isExpired(task, nowNanos) || future.apply(task).isDone()) {
                future.apply(task).cancel(false);
                iterator.remove();
            }
        }
        return tasks.size() < limit;
    }

    private boolean isExpired(final T task, final long nowNanos) {
        return nowNanos - lastRequestedAtNanos.applyAsLong(task) > idleTtlNanos;
    }
}
