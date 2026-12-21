package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RegionPageTaskCacheTest {
    private static final long TTL = 100L;
    private static final int UNAVAILABLE = -1;

    private record PageResult(int mode, long revision) {
    }

    private static final class Fixture {
        final RegionPageTaskCache<String, PageResult> cache;
        final List<Throwable> permanentFailures = new ArrayList<>();
        final AtomicInteger creations = new AtomicInteger();

        Fixture(final int capacity) {
            cache = new RegionPageTaskCache<>(
                capacity,
                TTL,
                result -> result.mode() == UNAVAILABLE,
                cause -> cause instanceof RegionPageTaskCache.SourceChangedException,
                () -> new PageResult(UNAVAILABLE, 0L)
            );
        }

        BoundedTaskCache.Task<PageResult> acquire(
            final String key, final long now, final CompletableFuture<PageResult> future
        ) {
            creations.incrementAndGet();
            return cache.acquire(key, now, () -> new BoundedTaskCache.Task<>(future, now));
        }

        PageResult poll(
            final String key,
            final BoundedTaskCache.Task<PageResult> task,
            final Predicate<PageResult> current
        ) {
            return cache.poll(key, task, current, permanentFailures::add);
        }
    }

    @ParameterizedTest
    @CsvSource({"11, 20", "10, 21"})
    void sourceStampChangeLeavesTheRequestPendingForAFreshRetry(
        final long mtimeAfter, final long epochAfter
    ) {
        final Fixture fixture = new Fixture(4);
        final PageResult fresh = new PageResult(0, 5L);
        final CompletableFuture<PageResult> stale = new CompletableFuture<>();
        final BoundedTaskCache.Task<PageResult> task = fixture.acquire("page", 1L, stale);
        try {
            RegionPageTaskCache.requireUnchangedSource(10L, mtimeAfter, 20L, epochAfter);
            fail("changed source stamps must fail the build");
        } catch (final RegionPageTaskCache.SourceChangedException expected) {
            stale.completeExceptionally(expected);
        }

        assertNull(
            fixture.poll("page", task, result -> {
                fail("A discarded stale build must not reach the freshness check");
                return false;
            }),
            "a source-changed failure is transient"
        );
        assertTrue(fixture.permanentFailures.isEmpty(), "transient failures are not fatal");
        assertFalse(fixture.cache.containsKey("page"), "the stale entry is dropped");

        final BoundedTaskCache.Task<PageResult> rebuilt =
            fixture.acquire("page", 2L, CompletableFuture.completedFuture(fresh));
        assertSame(fresh, fixture.poll("page", rebuilt, result -> true));
        assertEquals(2, fixture.creations.get());
        assertTrue(fixture.cache.containsKey("page"));
        assertTrue(fixture.permanentFailures.isEmpty());
    }

    @Test
    void requireUnchangedSourceAcceptsIdenticalStampsAndRejectsEitherChange() {
        RegionPageTaskCache.requireUnchangedSource(10L, 10L, 20L, 20L);

        assertThrows(
            RegionPageTaskCache.SourceChangedException.class,
            () -> RegionPageTaskCache.requireUnchangedSource(10L, 11L, 20L, 20L)
        );
        assertThrows(
            RegionPageTaskCache.SourceChangedException.class,
            () -> RegionPageTaskCache.requireUnchangedSource(10L, 10L, 20L, 21L)
        );
    }

    @Test
    void completedResultThatNoLongerMatchesCurrentIsRebuilt() {
        final Fixture fixture = new Fixture(4);
        final BoundedTaskCache.Task<PageResult> first =
            fixture.acquire("page", 1L, CompletableFuture.completedFuture(new PageResult(0, 1L)));

        assertNull(fixture.poll("page", first, result -> result.revision() == 2L));
        assertFalse(fixture.cache.containsKey("page"), "a stale result must not be served");

        final PageResult current = new PageResult(0, 2L);
        final BoundedTaskCache.Task<PageResult> rebuilt =
            fixture.acquire("page", 2L, CompletableFuture.completedFuture(current));
        assertSame(current, fixture.poll("page", rebuilt, result -> result.revision() == 2L));
        assertEquals(2, fixture.creations.get());
    }

    @Test
    void unavailableResultIsReturnedWithoutFreshnessCheckAndStaysCached() {
        final Fixture fixture = new Fixture(4);
        final PageResult unavailable = new PageResult(UNAVAILABLE, 0L);
        final BoundedTaskCache.Task<PageResult> task = fixture.acquire(
            "page", 1L, CompletableFuture.completedFuture(unavailable)
        );

        assertSame(unavailable, fixture.poll("page", task, result -> {
            fail("An unavailable page does not have a source version");
            return false;
        }));
        assertTrue(fixture.cache.containsKey("page"));
        assertTrue(fixture.permanentFailures.isEmpty());
    }

    @Test
    void permanentFailureCachesOneDegradedResultAndReportsOnce() {
        final Fixture fixture = new Fixture(4);
        final BoundedTaskCache.Task<PageResult> failed = fixture.acquire(
            "page", 1L, CompletableFuture.failedFuture(new IllegalStateException("boom"))
        );

        final PageResult degraded = fixture.poll("page", failed, result -> {
            fail("A degraded result must not be freshness checked");
            return false;
        });

        assertEquals(UNAVAILABLE, degraded.mode());
        assertEquals(1, fixture.permanentFailures.size());
        assertTrue(fixture.permanentFailures.get(0) instanceof IllegalStateException);
        final BoundedTaskCache.Task<PageResult> cached = fixture.cache.get("page");
        assertNotNull(cached);
        assertNotSame(failed, cached, "the failed task is replaced by a completed degraded entry");

        assertSame(degraded, fixture.poll("page", cached, result -> {
            fail("The cached degraded result is served without rebuilding");
            return false;
        }));
        assertEquals(1, fixture.permanentFailures.size(), "permanent failure is reported once");
        assertEquals(1, fixture.creations.get(), "no rebuild is attempted");
    }

    @Test
    void cancelledBuildIsDroppedWithoutCachingDegradedResult() {
        final Fixture fixture = new Fixture(4);
        final BoundedTaskCache.Task<PageResult> cancelled = fixture.acquire(
            "page", 1L, CompletableFuture.failedFuture(new CancellationException("cancelled"))
        );

        assertNull(fixture.poll("page", cancelled, result -> true));

        assertTrue(fixture.permanentFailures.isEmpty(), "cancellation is not a permanent failure");
        assertFalse(fixture.cache.containsKey("page"), "the cancelled entry is dropped");
        assertNull(fixture.cache.get("page"), "no degraded result is cached");
    }

    @Test
    void stalePollCannotResurrectARemovedEntry() {
        final Fixture fixture = new Fixture(4);
        final BoundedTaskCache.Task<PageResult> failed = fixture.acquire(
            "page", 1L, CompletableFuture.failedFuture(new IllegalStateException("boom"))
        );
        fixture.cache.removeMatching(key -> key.equals("page"));

        assertNull(fixture.poll("page", failed, result -> true));

        assertFalse(fixture.cache.containsKey("page"), "a stale poll must not resurrect the entry");
        assertTrue(fixture.permanentFailures.isEmpty(), "stale poll reports no permanent failure");
    }

    @Test
    void stalePollCannotOverwriteANewerTask() {
        final Fixture fixture = new Fixture(4);
        final BoundedTaskCache.Task<PageResult> stale = fixture.acquire(
            "page", 1L, CompletableFuture.failedFuture(new IllegalStateException("boom"))
        );
        fixture.cache.removeMatching(key -> key.equals("page"));
        final CompletableFuture<PageResult> newerFuture = new CompletableFuture<>();
        final BoundedTaskCache.Task<PageResult> newer =
            fixture.acquire("page", 2L, newerFuture);

        assertNull(fixture.poll("page", stale, result -> true));

        assertSame(newer, fixture.cache.get("page"), "the newer task stays cached");
        assertFalse(newerFuture.isDone(), "the newer task is not replaced by a degraded result");
        assertTrue(fixture.permanentFailures.isEmpty(), "stale poll reports no permanent failure");
    }

    @Test
    void runningBuildReturnsNullUntilItCompletes() {
        final Fixture fixture = new Fixture(4);
        final CompletableFuture<PageResult> future = new CompletableFuture<>();
        final BoundedTaskCache.Task<PageResult> task = fixture.acquire("page", 1L, future);

        assertNull(fixture.poll("page", task, result -> true));
        assertTrue(fixture.cache.containsKey("page"));

        final PageResult result = new PageResult(0, 3L);
        future.complete(result);
        assertSame(result, fixture.poll("page", task, result2 -> true));
    }

    @Test
    void invalidationCancelsAndDropsOnlyMatchingTasks() {
        final Fixture fixture = new Fixture(4);
        final CompletableFuture<PageResult> page = new CompletableFuture<>();
        final CompletableFuture<PageResult> other = new CompletableFuture<>();
        fixture.acquire("region:0,0", 1L, page);
        fixture.acquire("region:1,0", 1L, other);

        fixture.cache.removeMatching(key -> key.equals("region:0,0"));

        assertTrue(page.isCancelled());
        assertFalse(fixture.cache.containsKey("region:0,0"));
        assertTrue(fixture.cache.containsKey("region:1,0"));
        assertFalse(other.isCancelled());
    }

    @Test
    void cancelAllCancelsEveryCachedTask() {
        final Fixture fixture = new Fixture(4);
        final CompletableFuture<PageResult> first = new CompletableFuture<>();
        final CompletableFuture<PageResult> second = new CompletableFuture<>();
        fixture.acquire("a", 1L, first);
        fixture.acquire("b", 1L, second);

        fixture.cache.cancelAll();

        assertTrue(first.isCancelled());
        assertTrue(second.isCancelled());
        assertEquals(0, fixture.cache.size());
    }

    @Test
    void evictionDropsExpiredAndCompletedOverflowEntries() {
        final Fixture fixture = new Fixture(2);
        final CompletableFuture<PageResult> running = new CompletableFuture<>();
        fixture.acquire("running", 0L, running);
        fixture.acquire("done", 0L, CompletableFuture.completedFuture(new PageResult(0, 1L)));

        fixture.cache.evict(TTL);
        assertTrue(fixture.cache.containsKey("running"), "elapsed == TTL is not expired yet");
        fixture.cache.evict(TTL + 1L);
        assertFalse(fixture.cache.containsKey("running"));
        assertFalse(fixture.cache.containsKey("done"));
        assertTrue(running.isCancelled());
    }
}
