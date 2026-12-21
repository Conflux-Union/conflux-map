package cn.net.rms.confluxmap.server;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Bounded in-flight/completed task cache with the shared region page failure state machine:
 * a stale-source failure is transient and drops the entry so the pending request rebuilds from
 * the new source, while a deterministic failure caches one degraded (unavailable) result so it
 * is not rebuilt on every poll. Used by the Fabric companion and tested as the shared kernel.
 */
public final class RegionPageTaskCache<K, R> {
    /** Thrown when a page's source changed while it was being built; the caller should retry. */
    public static final class SourceChangedException extends RuntimeException {
        public SourceChangedException() {
            super("region source changed during page build");
        }
    }

    private final BoundedTaskCache<K, R> tasks;
    private final Predicate<R> unavailable;
    private final Predicate<Throwable> transientFailure;
    private final Supplier<R> degraded;

    /**
     * @param unavailable classifies a result as the cached degraded/unavailable outcome
     * @param transientFailure classifies a build failure that should be retried on a later poll
     * @param degraded produces the degraded result cached after a permanent build failure
     */
    public RegionPageTaskCache(
        final int capacity,
        final long idleTtlNanos,
        final Predicate<R> unavailable,
        final Predicate<Throwable> transientFailure,
        final Supplier<R> degraded
    ) {
        this.tasks = new BoundedTaskCache<>(capacity, idleTtlNanos);
        this.unavailable = unavailable;
        this.transientFailure = transientFailure;
        this.degraded = degraded;
    }

    public BoundedTaskCache.Task<R> acquire(
        final K key,
        final long nowNanos,
        final Supplier<BoundedTaskCache.Task<R>> factory
    ) {
        return tasks.acquire(key, nowNanos, factory);
    }

    /**
     * Polls a task for its result. Returns {@code null} while the build is still running, when a
     * completed result no longer matches {@code current}, or when the build failed transiently
     * (the entry is dropped so the next poll rebuilds). A permanent failure is reported to
     * {@code onPermanentFailure}, cached as the degraded result, and returned immediately.
     */
    public R poll(
        final K key,
        final BoundedTaskCache.Task<R> task,
        final Predicate<R> current,
        final Consumer<Throwable> onPermanentFailure
    ) {
        final CompletableFuture<R> future = task.future();
        if (!future.isDone()) {
            return null;
        }
        try {
            final R result = future.join();
            if (!unavailable.test(result) && !current.test(result)) {
                tasks.remove(key, task);
                return null;
            }
            return result;
        } catch (final CompletionException | CancellationException e) {
            final Throwable cause = e instanceof CompletionException && e.getCause() != null
                ? e.getCause() : e;
            if (cause instanceof CancellationException) {
                // Cache eviction, region invalidation, or shutdown cancelled the build; drop the
                // entry without logging a permanent failure or caching a degraded result.
                tasks.remove(key, task);
                return null;
            }
            if (transientFailure.test(cause)) {
                // Keep the queued request pending so the next poll can build from the new source.
                tasks.remove(key, task);
                return null;
            }
            final R result = degraded.get();
            // Cache the bounded degraded result so a deterministic failure is not rebuilt on
            // every poll and cannot starve later region requests in the player's queue. A stale
            // poll must not overwrite a newer task or resurrect a removed entry.
            if (!tasks.replaceIfSame(key, task, new BoundedTaskCache.Task<>(
                CompletableFuture.completedFuture(result), task.lastRequestedAtNanos()
            ))) {
                return null;
            }
            if (onPermanentFailure != null) {
                onPermanentFailure.accept(cause);
            }
            return result;
        }
    }

    public R poll(
        final K key,
        final BoundedTaskCache.Task<R> task,
        final Predicate<R> current
    ) {
        return poll(key, task, current, null);
    }

    public void evict(final long nowNanos) {
        tasks.evict(nowNanos);
    }

    /** Cancels and removes every cached task matching {@code matcher}. */
    public void removeMatching(final Predicate<K> matcher) {
        tasks.removeMatching(matcher, task -> task.future().cancel(false));
    }

    public void cancelAll() {
        tasks.cancelAll();
    }

    public int size() {
        return tasks.size();
    }

    public boolean containsKey(final K key) {
        return tasks.containsKey(key);
    }

    public BoundedTaskCache.Task<R> get(final K key) {
        return tasks.get(key);
    }

    public static void requireUnchangedSource(
        final long mtimeBefore,
        final long mtimeAfter,
        final long liveEpochBefore,
        final long liveEpochAfter
    ) {
        if (mtimeBefore != mtimeAfter || liveEpochBefore != liveEpochAfter) {
            throw new SourceChangedException();
        }
    }
}
