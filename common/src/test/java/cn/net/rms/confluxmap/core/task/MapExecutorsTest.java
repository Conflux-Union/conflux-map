package cn.net.rms.confluxmap.core.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class MapExecutorsTest {
    @Test
    void threadCountsAreHonoredWithAMinimumOfOne() {
        final MapExecutors four = new MapExecutors(4);
        final MapExecutors none = new MapExecutors(0);

        assertEquals(4, four.tileThreads());
        assertEquals(4, four.sideThreads());
        assertEquals(1, none.tileThreads());
        assertEquals(1, none.sideThreads());

        four.shutdown(100L);
        none.shutdown(100L);
    }

    @Test
    void shutdownLetsQueuedWorkerTasksFinishSubmittingIoBeforeIoCloses() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        final CountDownLatch workerStarted = new CountDownLatch(1);
        final CountDownLatch releaseWorker = new CountDownLatch(1);
        final CountDownLatch ioFinished = new CountDownLatch(1);
        final AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        executors.tiles().execute(() -> {
            workerStarted.countDown();
            try {
                releaseWorker.await();
                executors.io().execute(ioFinished::countDown);
            } catch (final Throwable failure) {
                workerFailure.set(failure);
            }
        });
        assertTrue(workerStarted.await(1, TimeUnit.SECONDS));

        final Thread shutdown = new Thread(() -> executors.shutdown(2_000L));
        shutdown.start();
        awaitPoolShutdown(executors.tiles());
        releaseWorker.countDown();
        shutdown.join(3_000L);

        assertNull(workerFailure.get());
        assertTrue(ioFinished.await(1, TimeUnit.SECONDS));
    }

    @Test
    void shutdownLetsQueuedSideTasksFinishSubmittingIoBeforeIoCloses() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        final CountDownLatch sideStarted = new CountDownLatch(1);
        final CountDownLatch releaseSide = new CountDownLatch(1);
        final CountDownLatch ioFinished = new CountDownLatch(1);
        final AtomicReference<Throwable> sideFailure = new AtomicReference<>();
        executors.side().execute(() -> {
            sideStarted.countDown();
            try {
                releaseSide.await();
                executors.io().execute(ioFinished::countDown);
            } catch (final Throwable failure) {
                sideFailure.set(failure);
            }
        });
        assertTrue(sideStarted.await(1, TimeUnit.SECONDS));

        final Thread shutdown = new Thread(() -> executors.shutdown(2_000L));
        shutdown.start();
        awaitPoolShutdown(executors.side());
        releaseSide.countDown();
        shutdown.join(3_000L);

        assertNull(sideFailure.get());
        assertTrue(ioFinished.await(1, TimeUnit.SECONDS));
    }

    @Test
    void scanWorkRunsOnDedicatedThreads() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        try {
            final CountDownLatch done = new CountDownLatch(1);
            final AtomicReference<String> threadName = new AtomicReference<>();
            executors.scans().execute(() -> {
                threadName.set(Thread.currentThread().getName());
                done.countDown();
            });
            assertTrue(done.await(2, TimeUnit.SECONDS));
            assertTrue(threadName.get().startsWith("ConfluxMap-Scan"),
                "scan work must not share the worker pool, ran on " + threadName.get());
        } finally {
            executors.shutdown(1_000L);
        }
    }

    @Test
    void shutdownDrainsScanWorkBeforeIoCloses() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        final CountDownLatch scanStarted = new CountDownLatch(1);
        final CountDownLatch releaseScan = new CountDownLatch(1);
        final CountDownLatch ioFinished = new CountDownLatch(1);
        final AtomicReference<Throwable> scanFailure = new AtomicReference<>();
        executors.scans().execute(() -> {
            scanStarted.countDown();
            try {
                releaseScan.await();
                executors.io().execute(ioFinished::countDown);
            } catch (final Throwable failure) {
                scanFailure.set(failure);
            }
        });
        assertTrue(scanStarted.await(1, TimeUnit.SECONDS));

        final Thread shutdown = new Thread(() -> executors.shutdown(2_000L));
        shutdown.start();
        awaitPoolShutdown(executors.scans());
        releaseScan.countDown();
        shutdown.join(3_000L);

        assertNull(scanFailure.get());
        assertTrue(ioFinished.await(1, TimeUnit.SECONDS));
    }

    @Test
    void tileWorkRunsWhileTheSidePoolIsBlocked() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final CountDownLatch releaseSide = blockPool(executors.side(), 1);
            final CountDownLatch tileDone = new CountDownLatch(1);
            executors.tiles().execute(tileDone::countDown);
            assertTrue(tileDone.await(2, TimeUnit.SECONDS),
                "tile work must not queue behind the side pool");
            releaseSide.countDown();
        } finally {
            executors.shutdown(500L);
        }
    }

    @Test
    void sideWorkRunsWhileTheTilePoolIsBlocked() throws Exception {
        final MapExecutors executors = new MapExecutors(1);
        try {
            final CountDownLatch releaseTile = blockPool(executors.tiles(), 1);
            final CountDownLatch sideDone = new CountDownLatch(1);
            executors.side().execute(sideDone::countDown);
            assertTrue(sideDone.await(2, TimeUnit.SECONDS),
                "side work must not queue behind the tile pool");
            releaseTile.countDown();
        } finally {
            executors.shutdown(500L);
        }
    }

    @Test
    void tileAndSideWorkRunOnDedicatedThreads() throws Exception {
        final MapExecutors executors = new MapExecutors(2);
        try {
            assertTrue(threadNamePrefix(executors.tiles()).startsWith("ConfluxMap-Tile-"));
            assertTrue(threadNamePrefix(executors.side()).startsWith("ConfluxMap-Side-"));
        } finally {
            executors.shutdown(1_000L);
        }
    }

    /**
     * Fills {@code pool} with {@code threads} tasks that park until the returned latch is
     * released; the test must count it down so the workers exit before the pool shuts down.
     */
    private static CountDownLatch blockPool(final ExecutorService pool, final int threads)
            throws InterruptedException {
        final CountDownLatch started = new CountDownLatch(threads);
        final CountDownLatch release = new CountDownLatch(1);
        for (int i = 0; i < threads; i++) {
            pool.execute(() -> {
                started.countDown();
                try {
                    release.await();
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    release.countDown();
                }
            });
        }
        assertTrue(started.await(2, TimeUnit.SECONDS));
        return release;
    }

    /** The thread name of one task run on {@code pool}, up to and including the last dash. */
    private static String threadNamePrefix(final ExecutorService pool) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> name = new AtomicReference<>();
        pool.execute(() -> {
            final String full = Thread.currentThread().getName();
            name.set(full.substring(0, full.lastIndexOf('-') + 1));
            done.countDown();
        });
        assertTrue(done.await(2, TimeUnit.SECONDS));
        return name.get();
    }

    private static void awaitPoolShutdown(final java.util.concurrent.ExecutorService pool)
        throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (!pool.isShutdown() && System.nanoTime() < deadline) {
            Thread.sleep(1L);
        }
        assertTrue(pool.isShutdown());
    }
}
