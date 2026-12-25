package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BoundedTaskCacheTest {
    private static final long TTL = 100L;

    @Test
    void identicalKeysShareOneTaskAndRefreshItsRequestTimestamp() {
        final BoundedTaskCache<String, Integer> cache = new BoundedTaskCache<>(2, TTL);
        final AtomicInteger creations = new AtomicInteger();
        final CompletableFuture<Integer> future = new CompletableFuture<>();

        final BoundedTaskCache.Task<Integer> first = cache.acquire("a", 10L, () -> {
            creations.incrementAndGet();
            return new BoundedTaskCache.Task<>(future, 10L);
        });
        final BoundedTaskCache.Task<Integer> second = cache.acquire("a", 80L, () -> {
            creations.incrementAndGet();
            return new BoundedTaskCache.Task<>(new CompletableFuture<>(), 80L);
        });

        assertNotNull(first);
        assertSame(first, second, "a duplicate request must reuse the in-flight task");
        assertEquals(1, creations.get());
        assertEquals(80L, first.lastRequestedAtNanos(), "reuse refreshes the idle timestamp");
        assertEquals(1, cache.size());
    }

    @Test
    void fullCacheOfRunningTasksRejectsWithoutInvokingTheFactory() {
        final BoundedTaskCache<String, Integer> cache = new BoundedTaskCache<>(2, TTL);
        cache.acquire("a", 10L, () -> new BoundedTaskCache.Task<>(new CompletableFuture<>(), 10L));
        cache.acquire("b", 10L, () -> new BoundedTaskCache.Task<>(new CompletableFuture<>(), 10L));
        final AtomicInteger creations = new AtomicInteger();

        assertNull(cache.acquire("c", 10L, () -> {
            creations.incrementAndGet();
            return new BoundedTaskCache.Task<>(new CompletableFuture<>(), 10L);
        }));
        assertEquals(0, creations.get());
        assertFalse(cache.containsKey("c"));
    }

    @Test
    void completedOldestTaskMakesRoomUnderCapacityPressure() {
        final BoundedTaskCache<String, Integer> cache = new BoundedTaskCache<>(2, TTL);
        final CompletableFuture<Integer> doneA = CompletableFuture.completedFuture(1);
        final CompletableFuture<Integer> runningB = new CompletableFuture<>();
        cache.acquire("a", 10L, () -> new BoundedTaskCache.Task<>(doneA, 10L));
        cache.acquire("b", 10L, () -> new BoundedTaskCache.Task<>(runningB, 10L));

        final BoundedTaskCache.Task<Integer> c = cache.acquire(
            "c", 20L, () -> new BoundedTaskCache.Task<>(CompletableFuture.completedFuture(3), 20L)
        );

        assertNotNull(c);
        assertFalse(cache.containsKey("a"), "the oldest completed entry is evicted");
        assertTrue(cache.containsKey("b"), "in-flight tasks survive capacity pressure");
        assertTrue(cache.containsKey("c"));
    }

    @Test
    void accessOrderKeepsRecentlyRequestedEntries() {
        final BoundedTaskCache<String, Integer> cache = new BoundedTaskCache<>(2, TTL);
        cache.acquire("a", 10L, () -> new BoundedTaskCache.Task<>(
            CompletableFuture.completedFuture(1), 10L
        ));
        cache.acquire("b", 10L, () -> new BoundedTaskCache.Task<>(
            CompletableFuture.completedFuture(2), 10L
        ));
        // Touch "a" so "b" becomes the least-recently-used completed entry.
        cache.acquire("a", 20L, () -> {
            throw new AssertionError("existing entry must not invoke the factory");
        });

        cache.acquire("c", 30L, () -> new BoundedTaskCache.Task<>(
            CompletableFuture.completedFuture(3), 30L
        ));

        assertTrue(cache.containsKey("a"));
        assertFalse(cache.containsKey("b"));
        assertTrue(cache.containsKey("c"));
    }

    @Test
    void evictRemovesExpiredEntryBehindFreshAccessOrderedEntry() {
        final BoundedTaskCache<String, Integer> cache = new BoundedTaskCache<>(4, TTL);
        final CompletableFuture<Integer> stale = new CompletableFuture<>();
        cache.acquire("stale", 0L, () -> new BoundedTaskCache.Task<>(stale, 0L));
        cache.acquire("fresh", 100L, () -> new BoundedTaskCache.Task<>(
            new CompletableFuture<>(), 100L
        ));
        // A peek reorders access order without refreshing the stale entry's timestamp.
        assertSame(stale, cache.get("stale").future());

        cache.evict(101L);

        assertFalse(cache.containsKey("stale"), "expiry is checked across the whole cache");
        assertTrue(stale.isCancelled());
        assertTrue(cache.containsKey("fresh"));
    }

    @Test
    void evictRemovesIdleEntriesEvenWhenInFlight() {
        final BoundedTaskCache<String, Integer> cache = new BoundedTaskCache<>(4, TTL);
        final CompletableFuture<Integer> old = new CompletableFuture<>();
        cache.acquire("old", 0L, () -> new BoundedTaskCache.Task<>(old, 0L));
        cache.acquire("fresh", 100L, () -> new BoundedTaskCache.Task<>(
            new CompletableFuture<>(), 100L
        ));

        cache.evict(100L);
        assertTrue(cache.containsKey("old"), "elapsed == TTL is not expired yet");
        cache.evict(101L);
        assertFalse(cache.containsKey("old"));
        assertTrue(old.isCancelled());
        assertTrue(cache.containsKey("fresh"));
    }

    @Test
    void removeMatchingCancelsOnlyMatchedTasks() {
        final BoundedTaskCache<String, Integer> cache = new BoundedTaskCache<>(4, TTL);
        final CompletableFuture<Integer> alpha = new CompletableFuture<>();
        final CompletableFuture<Integer> beta = new CompletableFuture<>();
        cache.acquire("alpha", 10L, () -> new BoundedTaskCache.Task<>(alpha, 10L));
        cache.acquire("beta", 10L, () -> new BoundedTaskCache.Task<>(beta, 10L));
        final List<BoundedTaskCache.Task<Integer>> removed = new ArrayList<>();

        cache.removeMatching(key -> key.startsWith("a"), task -> {
            removed.add(task);
            task.future().cancel(false);
        });

        assertEquals(1, removed.size());
        assertFalse(cache.containsKey("alpha"));
        assertTrue(alpha.isCancelled());
        assertTrue(cache.containsKey("beta"));
        assertFalse(beta.isCancelled());
    }

    @Test
    void cancelAllCancelsEveryFutureAndEmptiesTheCache() {
        final BoundedTaskCache<String, Integer> cache = new BoundedTaskCache<>(4, TTL);
        final CompletableFuture<Integer> first = new CompletableFuture<>();
        final CompletableFuture<Integer> second = new CompletableFuture<>();
        cache.acquire("a", 10L, () -> new BoundedTaskCache.Task<>(first, 10L));
        cache.acquire("b", 10L, () -> new BoundedTaskCache.Task<>(second, 10L));

        cache.cancelAll();

        assertTrue(first.isCancelled());
        assertTrue(second.isCancelled());
        assertEquals(0, cache.size());
    }
}
