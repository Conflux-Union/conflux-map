package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.SessionSaveTracker;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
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
    private static final String SAVE_FAILURE_LOG = "Failed to save portal markers for {}";

    private final Path baseDir;
    private final MapExecutors executors;
    private final Logger logger;

    private final PortalRegistry registry = new PortalRegistry();
    private volatile WorldIdentity currentWorld;
    private volatile SessionSaveTracker activeSession;
    private volatile Path currentFile;
    private volatile boolean persistenceWritable = true;
    private final AtomicLong latestSaveSequence = new AtomicLong();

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
        final SessionSaveTracker outgoing = activeSession;
        final Path outgoingFile = currentFile;
        final boolean outgoingWritable = persistenceWritable;
        if (oldWorld != null && outgoing != null && outgoingWritable) {
            flushOutgoing(oldWorld, outgoingFile, outgoing);
        }
        currentWorld = newWorld;
        if (newWorld == null) {
            currentFile = null;
            persistenceWritable = true;
            registry.load(Map.of());
            activeSession = null;
            return;
        }
        final Path resolvedFile = WorldStorageMigration.file(baseDir, newWorld, ".json", logger);
        final PortalIo.LoadResult loaded = PortalIo.loadState(resolvedFile, logger);
        currentFile = resolvedFile;
        persistenceWritable = loaded.persistenceWritable();
        registry.load(loaded.markers());
        activeSession = new SessionSaveTracker(newWorld);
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
        final SessionSaveTracker active = activeSession;
        final Path file = currentFile;
        if (world != null && active != null && file != null && persistenceWritable) {
            // Snapshot on the main thread: the registry is main-thread-only and the
            // IO executor must never read it while another scan mutates it.
            final Map<DimensionId, List<PortalMarker>> snapshot = registry.snapshot();
            final long mutation = active.nextMutation();
            scheduleSave(world, file, snapshot, active, mutation);
        }
    }

    /** Immutable chunk-granular markers of one dimension, or an empty list between sessions. */
    public List<PortalMarker> list(final DimensionId dimension) {
        return registry.list(dimension);
    }

    /** Deduplicated portal icons of one dimension, merging cross-chunk portals. */
    public List<PortalIcon> icons(final DimensionId dimension) {
        return registry.icons(dimension);
    }

    /** True when a block update in this chunk should trigger a rescan. */
    public boolean hasMarkersInChunk(final DimensionId dimension, final int chunkX, final int chunkZ) {
        return registry.hasMarkersInChunk(dimension, chunkX, chunkZ);
    }

    /** True while the active session still has mutations not known to be on disk. */
    public boolean hasUnsavedChanges() {
        final SessionSaveTracker active = activeSession;
        return active != null && active.hasUnsavedChanges();
    }

    /**
     * Ensures the active session's latest snapshot reaches disk without blocking the
     * caller. Returns a completed {@code true} future when there is nothing to write.
     */
    public CompletableFuture<Boolean> flushAsync() {
        final WorldIdentity world = currentWorld;
        final SessionSaveTracker active = activeSession;
        final Path file = currentFile;
        if (world == null || active == null || file == null || !active.hasUnsavedChanges()) {
            return CompletableFuture.completedFuture(true);
        }
        if (!persistenceWritable) {
            return CompletableFuture.completedFuture(false);
        }
        final CompletableFuture<Boolean> pending = active.pendingFlush();
        if (pending != null) {
            return pending;
        }
        final long mutation = active.mutationSeq();
        final Map<DimensionId, List<PortalMarker>> snapshot = registry.snapshot();
        return scheduleSave(world, file, snapshot, active, mutation);
    }

    private CompletableFuture<Boolean> scheduleSave(
        final WorldIdentity world,
        final Path file,
        final Map<DimensionId, List<PortalMarker>> snapshot,
        final SessionSaveTracker owner,
        final long mutation
    ) {
        final long sequence = latestSaveSequence.incrementAndGet();
        final CompletableFuture<Boolean> future = new CompletableFuture<>();
        owner.recordSave(mutation, future);
        try {
            executors.io().execute(() -> {
                if (sequence < latestSaveSequence.get() && owner == activeSession) {
                    // Superseded by a newer save for the same active session: chain completion
                    // to the latest save so flushAsync() callers never observe early completion.
                    final CompletableFuture<Boolean> latest = owner.lastSaveFuture();
                    if (latest != future) {
                        latest.whenComplete((ok, err) -> {
                            if (err != null) {
                                future.completeExceptionally(err);
                            } else {
                                future.complete(Boolean.TRUE.equals(ok) || owner.isSavedAtLeast(mutation));
                            }
                        });
                    } else {
                        future.complete(owner.isSavedAtLeast(mutation));
                    }
                    return;
                }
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

    private void flushOutgoing(
        final WorldIdentity world,
        final Path file,
        final SessionSaveTracker outgoing
    ) {
        if (outgoing.isClean()) {
            return;
        }
        if (!outgoing.hasUnsavedChanges()) {
            SessionSaveTracker.awaitSave(outgoing.lastSaveFuture(), logger, SAVE_FAILURE_LOG, world);
            return;
        }
        final CompletableFuture<Boolean> pending = outgoing.pendingFlush();
        if (pending != null) {
            SessionSaveTracker.awaitSave(pending, logger, SAVE_FAILURE_LOG, world);
            return;
        }
        final long mutation = outgoing.mutationSeq();
        final Map<DimensionId, List<PortalMarker>> snapshot = registry.snapshot();
        // Queue behind any pending scan save instead of writing from the main
        // thread: both would write the same .tmp file and race the atomic move,
        // which can leave a truncated file that the next load quarantines.
        SessionSaveTracker.awaitSave(
            scheduleSave(world, file, snapshot, outgoing, mutation), logger, SAVE_FAILURE_LOG, world
        );
    }
}
