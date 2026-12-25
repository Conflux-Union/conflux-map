package cn.net.rms.confluxmap.core.task;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread pools owned by the mod. The tile pool runs both map planes' tile
 * compositions, chunk snapshot storage and the lower-coverage reduce; the side
 * pool runs everything else: structure viewport queries, loot previews,
 * structure and biome candidate searches (including the biome search's
 * parallel bands), PNG export snapshots, public API snapshots and entity
 * icons. A small scan pool runs multi-second region-file backfill scans, and
 * one IO thread serves disk reads/writes. All threads are daemons so a hung
 * task can never block game shutdown.
 *
 * <p>A running job cannot be preempted, so a long-running job never belongs
 * on the tile pool.
 */
public final class MapExecutors {
    private static final int SCAN_THREADS = 2;

    private final ExecutorService tiles;
    private final ExecutorService side;
    private final ExecutorService scans;
    private final ExecutorService io;
    private final ExecutorService snapshots;
    private final ExecutorService obliqueMesh;
    private final int threadsPerPool;
    private final int obliqueMeshThreads;

    /**
     * Pool sized by the AUTO worker-thread policy; the production wiring passes the
     * user's chosen mode explicitly, and this constructor stays for tests and tools
     * that just want the default behavior.
     */
    public MapExecutors() {
        this(WorkerThreadPolicy.resolve(
            ConfluxConfig.WorkerThreadMode.AUTO,
            ConfluxConfig.DEFAULT_CUSTOM_WORKER_THREADS,
            CpuTopologyDetector.defaults().detect()
        ));
    }

    /**
     * @param threadsPerPool size of each worker pool; the caller decides it (see
     *     {@link WorkerThreadPolicy}) and the constructor only enforces a minimum of 1
     */
    public MapExecutors(final int threadsPerPool) {
        this.threadsPerPool = Math.max(1, threadsPerPool);
        this.obliqueMeshThreads = Math.max(1, Math.min(4, this.threadsPerPool));
        tiles = Executors.newFixedThreadPool(this.threadsPerPool, factory("ConfluxMap-Tile"));
        side = Executors.newFixedThreadPool(this.threadsPerPool, factory("ConfluxMap-Side"));
        scans = Executors.newFixedThreadPool(SCAN_THREADS, factory("ConfluxMap-Scan"));
        io = Executors.newSingleThreadExecutor(factory("ConfluxMap-IO"));
        snapshots = Executors.newSingleThreadExecutor(factory("ConfluxMap-Snapshot"));
        obliqueMesh = Executors.newFixedThreadPool(
            this.obliqueMeshThreads, factory("ConfluxMap-ObliqueMesh")
        );
    }

    private static ThreadFactory factory(final String prefix) {
        final AtomicInteger n = new AtomicInteger();
        return runnable -> {
            final Thread thread = new Thread(runnable, prefix + "-" + n.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    public ExecutorService tiles() {
        return tiles;
    }

    public ExecutorService side() {
        return side;
    }

    public ExecutorService scans() {
        return scans;
    }

    public ExecutorService io() {
        return io;
    }

    /** Dedicated single-thread queue for heavy snapshot copy/delete work; keeps the IO thread responsive. */
    public ExecutorService snapshots() {
        return snapshots;
    }

    /**
     * Dedicated bounded pool for Full-3D oblique chunk meshing and heightfield tile preparation
     * so interactive 2D tile loading and live chunk captures on {@link #tiles()} are never starved.
     */
    public ExecutorService obliqueMesh() {
        return obliqueMesh;
    }

    public int tileThreads() {
        return threadsPerPool;
    }

    public int sideThreads() {
        return threadsPerPool;
    }

    public int obliqueMeshThreads() {
        return obliqueMeshThreads;
    }

    /**
     * Stops accepting tile, side and scan jobs, drains them in that order while IO remains
     * open, then drains queued IO. This ordering lets an already-accepted task finish
     * scheduling its persistence work.
     */
    public void shutdown(final long timeoutMs) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        boolean interrupted = false;
        obliqueMesh.shutdown();
        try {
            obliqueMesh.awaitTermination(remainingNanos(deadline), TimeUnit.NANOSECONDS);
        } catch (final InterruptedException e) {
            interrupted = true;
        }
        tiles.shutdown();
        try {
            tiles.awaitTermination(remainingNanos(deadline), TimeUnit.NANOSECONDS);
        } catch (final InterruptedException e) {
            interrupted = true;
        }
        side.shutdown();
        try {
            side.awaitTermination(remainingNanos(deadline), TimeUnit.NANOSECONDS);
        } catch (final InterruptedException e) {
            interrupted = true;
        }
        scans.shutdown();
        try {
            scans.awaitTermination(remainingNanos(deadline), TimeUnit.NANOSECONDS);
        } catch (final InterruptedException e) {
            interrupted = true;
        }
        io.shutdown();
        try {
            io.awaitTermination(remainingNanos(deadline), TimeUnit.NANOSECONDS);
        } catch (final InterruptedException e) {
            interrupted = true;
        }
        // Snapshot saves flush on IO before copying; shutting snapshots down after IO has
        // drained lets an accepted flush still hand off its copy while bounding shutdown.
        snapshots.shutdown();
        try {
            snapshots.awaitTermination(remainingNanos(deadline), TimeUnit.NANOSECONDS);
        } catch (final InterruptedException e) {
            interrupted = true;
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static long remainingNanos(final long deadline) {
        return Math.max(0L, deadline - System.nanoTime());
    }
}
