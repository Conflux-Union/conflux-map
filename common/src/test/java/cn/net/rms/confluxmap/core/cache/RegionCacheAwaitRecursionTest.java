package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Regression coverage for issue #255: await paths must never recurse on the caller's stack. */
class RegionCacheAwaitRecursionTest {
    @TempDir
    Path tempDir;

    @Test
    void awaitRegionsLoadedOverWideResidentSquareCompletesWithoutRecursion() {
        final MapExecutors executors = new MapExecutors();
        try {
            final List<Runnable> queued = new CopyOnWriteArrayList<>();
            final RegionDiskCache cache = newCache(executors, queued);
            final int regionsPerSide = 80;
            final int total = regionsPerSide * regionsPerSide;
            // Prime every slot with a completed load handle (a region already resident in memory).
            for (int start = 0; start < total; start += RegionDiskCache.MAX_PENDING_REGION_LOADS) {
                final int end = Math.min(total, start + RegionDiskCache.MAX_PENDING_REGION_LOADS);
                for (int index = start; index < end; index++) {
                    assertNotNull(cache.ensureRegionLoadedAsync(
                        MapLayer.Type.SURFACE, index % regionsPerSide, index / regionsPerSide
                    ));
                }
                assertEquals(1, queued.size(), "one IO drain owns each accepted batch");
                queued.remove(0).run();
            }
            assertFalse(cache.loadingRegions());

            final CompletableFuture<Void> loaded =
                cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, regionsPerSide);
            assertTrue(loaded.isDone(), "all 6,400 resident regions must resolve iteratively");
            assertDoesNotThrow(loaded::join);
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void awaitRegionLoadedParksBeyondQueueCapacityAndHonorsCancellation() throws Exception {
        final MapExecutors executors = new MapExecutors();
        final ExecutorService requesters = Executors.newFixedThreadPool(4);
        try {
            final List<Runnable> queued = new CopyOnWriteArrayList<>();
            final RegionDiskCache cache = newCache(executors, queued);
            for (int i = 0; i < RegionDiskCache.MAX_PENDING_REGION_LOADS; i++) {
                assertNotNull(
                    cache.ensureRegionLoadedAsync(MapLayer.Type.SURFACE, i, 0),
                    "filling the bounded load queue"
                );
            }
            assertEquals(1, queued.size(), "one IO drain owns the full queue");
            assertTrue(cache.loadingRegions());

            // Cancelling a parked waiter must remove it from the table; re-awaiting the slot creates
            // a fresh waiter that is promoted normally when capacity frees.
            final CompletableFuture<Void> cancelledSlot =
                cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 9_000, 0);
            assertTrue(cancelledSlot.cancel(true));
            final CompletableFuture<Void> reawaited =
                cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 9_000, 0);
            assertNotSame(cancelledSlot, reawaited);
            assertFalse(reawaited.isDone());
            // A second cancelled slot is never re-awaited before the drain; it must not occupy a slot.
            final CompletableFuture<Void> abandoned =
                cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 9_001, 0);
            assertTrue(abandoned.cancel(true));

            final int requestersCount = 4;
            final int perRequester = RegionDiskCache.MAX_PENDING_REGION_LOADS * 2;
            final List<CompletableFuture<Void>> futures =
                Collections.synchronizedList(new ArrayList<>());
            final CountDownLatch issued = new CountDownLatch(requestersCount);
            final CountDownLatch start = new CountDownLatch(1);
            for (int requester = 0; requester < requestersCount; requester++) {
                final int baseX = 1_000 + requester * perRequester;
                requesters.execute(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perRequester; i++) {
                            futures.add(cache.awaitRegionLoaded(
                                MapLayer.Type.SURFACE, baseX + i, 0
                            ));
                        }
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        issued.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(issued.await(5, TimeUnit.SECONDS), "all callers must finish enqueueing");
            assertEquals(requestersCount * perRequester, futures.size());
            assertEquals(1, queued.size(), "waiters must not schedule extra drains while parked");

            final List<CompletableFuture<Void>> cancelled = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                if (i % 3 == 0) {
                    final CompletableFuture<Void> future = futures.get(i);
                    assertTrue(future.cancel(true), "parked waiter must be cancellable");
                    cancelled.add(future);
                }
            }

            // Releasing the drain must promote every uncancelled waiter without stack growth.
            assertDoesNotThrow(() -> queued.remove(0).run());

            int completedCount = 0;
            for (final CompletableFuture<Void> future : futures) {
                if (cancelled.contains(future)) {
                    assertTrue(future.isCancelled());
                    continue;
                }
                assertEquals(null, future.get(5, TimeUnit.SECONDS));
                completedCount++;
            }
            assertEquals(futures.size() - cancelled.size(), completedCount);
            assertEquals(null, reawaited.get(5, TimeUnit.SECONDS));
            assertFalse(cache.loadingRegions(), "every promoted load must release its queue slot");
            assertTrue(queued.isEmpty(), "pumping inside the drain must not spawn another drain");

            // The abandoned cancelled slot must not sit in the waiter table blocking later callers.
            final CompletableFuture<Void> reloaded =
                cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 9_001, 0);
            if (!reloaded.isDone()) {
                assertEquals(1, queued.size());
                queued.remove(0).run();
            }
            assertEquals(null, reloaded.get(5, TimeUnit.SECONDS));
        } finally {
            requesters.shutdownNow();
            executors.shutdown(1_000L);
        }
    }

    @Test
    void awaitRegionLoadedSurfacesTheExecutorsOwnRejectionInOneSubmission() {
        final MapExecutors executors = new MapExecutors();
        try {
            final AtomicInteger submissions = new AtomicInteger();
            final RejectedExecutionException rejection =
                new RejectedExecutionException("executor unavailable");
            final RegionDiskCache cache = newCache(executors, command -> {
                submissions.incrementAndGet();
                throw rejection;
            });

            final CompletableFuture<Void> future =
                cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 0, 0);

            assertTrue(future.isCompletedExceptionally());
            final CompletionException error = assertThrows(CompletionException.class, future::join);
            assertSame(rejection, error.getCause(), "a caller must see why its load never started");
            assertEquals(1, submissions.get(), "a rejected executor ends the await at once");
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void awaitRegionsLoadedSurfacesTheSameRejectionAndStopsAtTheFirstRegion() {
        final MapExecutors executors = new MapExecutors();
        try {
            final AtomicInteger submissions = new AtomicInteger();
            final RejectedExecutionException rejection =
                new RejectedExecutionException("executor unavailable");
            final RegionDiskCache cache = newCache(executors, command -> {
                submissions.incrementAndGet();
                throw rejection;
            });

            final CompletableFuture<Void> group =
                cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, 4);

            final CompletionException error = assertThrows(CompletionException.class, group::join);
            assertSame(rejection, error.getCause());
            assertEquals(1, submissions.get(), "no region after the first may be offered");
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void cancellingSequentialLoadDoesNotPoisonLaterAwaitsForTheSameRegion() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final List<Runnable> queued = new CopyOnWriteArrayList<>();
            final RegionDiskCache cache = newCache(executors, queued);
            final CompletableFuture<Void> loading =
                cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, 4);
            assertEquals(1, queued.size());
            assertTrue(loading.cancel(true));
            queued.remove(0).run();

            final CompletableFuture<Void> later =
                cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 0, 0);
            if (!later.isDone()) {
                assertEquals(1, queued.size());
                queued.remove(0).run();
            }
            assertEquals(null, later.get(5, TimeUnit.SECONDS));
            assertFalse(later.isCancelled());
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void cancellingOneSequentialAwaitDoesNotCancelRegionLoadSharedWithAnotherCaller() throws Exception {
        final MapExecutors executors = new MapExecutors();
        try {
            final List<Runnable> queued = new CopyOnWriteArrayList<>();
            final RegionDiskCache cache = newCache(executors, queued);
            final CompletableFuture<Void> sequential =
                cache.awaitRegionsLoaded(MapLayer.Type.SURFACE, 0, 0, 4);
            final CompletableFuture<Void> shared =
                cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 0, 0);
            assertEquals(1, queued.size());
            assertTrue(sequential.cancel(true));
            queued.remove(0).run();

            assertEquals(null, shared.get(5, TimeUnit.SECONDS));
            assertFalse(shared.isCancelled(), "one caller's cancel must not poison a shared load handle");
            final CompletableFuture<Void> later =
                cache.awaitRegionLoaded(MapLayer.Type.SURFACE, 0, 0);
            assertEquals(null, later.get(5, TimeUnit.SECONDS));
        } finally {
            executors.shutdown(1_000L);
        }
    }

    private RegionDiskCache newCache(final MapExecutors executors, final List<Runnable> queued) {
        return newCache(executors, (Executor) queued::add);
    }

    private RegionDiskCache newCache(final MapExecutors executors, final Executor io) {
        final SessionGuard.Session session = new SessionGuard.Session(
            1L, new WorldIdentity("local", "await-recursion-test"), DimensionId.OVERWORLD
        );
        final MapWorldService mapWorlds = new MapWorldService();
        mapWorlds.switchSession(session);
        return new RegionDiskCache(
            tempDir, session, mapWorlds, io, null, null,
            LogManager.getLogger("RegionCacheAwaitRecursionTest")
        );
    }
}
