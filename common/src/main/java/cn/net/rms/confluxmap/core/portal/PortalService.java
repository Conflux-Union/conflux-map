package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.apache.logging.log4j.Logger;

/**
 * Owns the current world's {@link PortalRegistry}, bound to
 * {@code WorldSessionTracker} sessions exactly like
 * {@link cn.net.rms.confluxmap.core.waypoint.WaypointService}: a genuinely new
 * world identity loads that world's file (blocking, main thread - the files
 * are small), the outgoing world is saved before switching away, and every
 * scan that changes state schedules an atomic save on the IO executor.
 * Dimension changes inside one world touch nothing: every dimension of one
 * world lives in the same file.
 */
public final class PortalService {
    private final Path baseDir;
    private final MapExecutors executors;
    private final Logger logger;

    private final PortalRegistry registry = new PortalRegistry();
    private volatile WorldIdentity currentWorld;
    private volatile SessionState activeSession;

    /** Dirty tracking for one loaded world session; all fields guarded by this instance. */
    private static final class SessionState {
        final WorldIdentity world;
        private long mutationSeq;
        private long flushedSeq;
        private long lastSaveSeq = -1L;
        private CompletableFuture<Boolean> lastSaveFuture = CompletableFuture.completedFuture(true);

        SessionState(final WorldIdentity world) {
            this.world = world;
        }

        synchronized long nextMutation() {
            return ++mutationSeq;
        }

        synchronized long mutationSeq() {
            return mutationSeq;
        }

        synchronized void recordSave(final long mutation, final CompletableFuture<Boolean> future) {
            lastSaveSeq = mutation;
            lastSaveFuture = future;
        }

        synchronized void markSaved(final long mutation) {
            if (mutation > flushedSeq) {
                flushedSeq = mutation;
            }
        }

        synchronized boolean hasUnsavedChanges() {
            return mutationSeq > flushedSeq;
        }

        synchronized boolean isClean() {
            return flushedSeq == mutationSeq && lastSaveFuture.isDone();
        }

        synchronized CompletableFuture<Boolean> pendingFlush() {
            return lastSaveSeq == mutationSeq && !lastSaveFuture.isDone() ? lastSaveFuture : null;
        }

        synchronized CompletableFuture<Boolean> lastSaveFuture() {
            return lastSaveFuture;
        }
    }

    public PortalService(final Path baseDir, final MapExecutors executors, final Logger logger) {
        this.baseDir = baseDir;
        this.executors = executors;
        this.logger = logger;
    }

    /** Main thread only: {@code WorldSessionTracker} listener. */
    public void onSessionChanged(final SessionGuard.Session session) {
        final WorldIdentity newWorld = session.active() ? session.world() : null;
        if (Objects.equals(newWorld, currentWorld)) {
            return;
        }
        final WorldIdentity oldWorld = currentWorld;
        final SessionState outgoing = activeSession;
        if (oldWorld != null && outgoing != null) {
            flushOutgoing(oldWorld, outgoing);
        }
        currentWorld = newWorld;
        registry.load(newWorld == null
            ? Map.of()
            : PortalIo.load(fileFor(newWorld), logger));
        activeSession = newWorld == null ? null : new SessionState(newWorld);
    }

    /**
     * Reconciles one chunk's scan result into the registry; saves when the
     * state changed. Main thread only.
     */
    public void applyChunkScan(
        final DimensionId dimension,
        final int chunkX,
        final int chunkZ,
        final List<PortalMarker> found
    ) {
        if (!registry.applyChunkScan(dimension, chunkX, chunkZ, found)) {
            return;
        }
        final WorldIdentity world = currentWorld;
        final SessionState active = activeSession;
        if (world != null && active != null) {
            // Snapshot on the main thread: the registry is main-thread-only and the
            // IO executor must never read it while another scan mutates it.
            final Map<DimensionId, List<PortalMarker>> snapshot = registry.snapshot();
            final long mutation = active.nextMutation();
            scheduleSave(world, snapshot, active, mutation);
        }
    }

    /** Immutable markers of one dimension, or an empty list between sessions. */
    public List<PortalMarker> list(final DimensionId dimension) {
        return registry.list(dimension);
    }

    /** True when a block update in this chunk should trigger a rescan. */
    public boolean hasMarkersInChunk(final DimensionId dimension, final int chunkX, final int chunkZ) {
        return registry.hasMarkersInChunk(dimension, chunkX, chunkZ);
    }

    /** True while the active session still has mutations not known to be on disk. */
    public boolean hasUnsavedChanges() {
        final SessionState active = activeSession;
        return active != null && active.hasUnsavedChanges();
    }

    /**
     * Ensures the active session's latest snapshot reaches disk without blocking the
     * caller. Returns a completed {@code true} future when there is nothing to write.
     */
    public CompletableFuture<Boolean> flushAsync() {
        final WorldIdentity world = currentWorld;
        final SessionState active = activeSession;
        if (world == null || active == null || !active.hasUnsavedChanges()) {
            return CompletableFuture.completedFuture(true);
        }
        final CompletableFuture<Boolean> pending = active.pendingFlush();
        if (pending != null) {
            return pending;
        }
        final long mutation = active.mutationSeq();
        final Map<DimensionId, List<PortalMarker>> snapshot = registry.snapshot();
        return scheduleSave(world, snapshot, active, mutation);
    }

    private CompletableFuture<Boolean> scheduleSave(
        final WorldIdentity world,
        final Map<DimensionId, List<PortalMarker>> snapshot,
        final SessionState owner,
        final long mutation
    ) {
        final Path file = fileFor(world);
        final CompletableFuture<Boolean> future = new CompletableFuture<>();
        owner.recordSave(mutation, future);
        try {
            executors.io().execute(() -> {
                final boolean saved = PortalIo.save(file, snapshot, logger);
                if (saved) {
                    owner.markSaved(mutation);
                }
                future.complete(saved);
            });
        } catch (final RuntimeException e) {
            logger.error("Failed to queue portal marker save for {}", world, e);
            future.complete(false);
        }
        return future;
    }

    private void flushOutgoing(final WorldIdentity world, final SessionState outgoing) {
        if (outgoing.isClean()) {
            return;
        }
        if (!outgoing.hasUnsavedChanges()) {
            awaitSave(outgoing.lastSaveFuture(), world);
            return;
        }
        final CompletableFuture<Boolean> pending = outgoing.pendingFlush();
        if (pending != null) {
            awaitSave(pending, world);
            return;
        }
        final long mutation = outgoing.mutationSeq();
        final Map<DimensionId, List<PortalMarker>> snapshot = registry.snapshot();
        // Queue behind any pending scan save instead of writing from the main
        // thread: both would write the same .tmp file and race the atomic move,
        // which can leave a truncated file that the next load quarantines.
        awaitSave(scheduleSave(world, snapshot, outgoing, mutation), world);
    }

    private void awaitSave(final CompletableFuture<Boolean> future, final WorldIdentity world) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (!future.get()) {
                        logger.error("Failed to save portal markers for {}", world);
                    }
                    return;
                } catch (final InterruptedException e) {
                    interrupted = true;
                } catch (final ExecutionException e) {
                    logger.error("Failed to save portal markers for {}", world, e.getCause());
                    return;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Path fileFor(final WorldIdentity world) {
        return WorldStorageMigration.file(baseDir, world, ".json", logger);
    }
}
