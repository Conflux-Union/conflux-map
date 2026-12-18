package cn.net.rms.confluxmap.core.annotation;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.apache.logging.log4j.Logger;

/** Owns the current world's private annotation store and persistence lifecycle. */
public final class AnnotationService {
    private final Path baseDir;
    private final MapExecutors executors;
    private final Logger logger;

    private volatile AnnotationStore current;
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

    public AnnotationService(final Path baseDir, final MapExecutors executors, final Logger logger) {
        this.baseDir = baseDir;
        this.executors = executors;
        this.logger = logger;
    }

    /** Dimension changes retain the same store; a world identity change flushes and reloads it. */
    public void onSessionChanged(final SessionGuard.Session session) {
        final WorldIdentity newWorld = session.active() ? session.world() : null;
        final WorldIdentity oldWorld = current == null ? null : current.world();
        if (Objects.equals(newWorld, oldWorld)) {
            return;
        }
        if (current != null) {
            flushOutgoing(current, activeSession);
        }
        if (newWorld == null) {
            current = null;
            activeSession = null;
            return;
        }
        final AnnotationStore.State loaded = AnnotationIo.load(fileFor(newWorld), logger);
        final AnnotationStore store = new AnnotationStore(newWorld, loaded);
        final SessionState newSession = new SessionState(newWorld);
        store.addListener(state -> saveAsync(newWorld, state, newSession));
        current = store;
        activeSession = newSession;
    }

    public AnnotationStore current() {
        return current;
    }

    public List<Annotation> list() {
        final AnnotationStore store = current;
        return store == null ? List.of() : store.list();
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
        final AnnotationStore store = current;
        final SessionState active = activeSession;
        if (store == null || active == null || !active.hasUnsavedChanges()) {
            return CompletableFuture.completedFuture(true);
        }
        final CompletableFuture<Boolean> pending = active.pendingFlush();
        if (pending != null) {
            return pending;
        }
        final long mutation = active.mutationSeq();
        final AnnotationStore.State snapshot = store.state();
        if (!snapshot.persistenceWritable()) {
            return CompletableFuture.completedFuture(false);
        }
        return scheduleSave(active.world, snapshot, active, mutation);
    }

    private void saveAsync(
        final WorldIdentity world,
        final AnnotationStore.State state,
        final SessionState owner
    ) {
        // Read-only stores (future schema / partial recovery) may still hold transient
        // annotations, but they are never persisted and must not mark the session dirty.
        if (!state.persistenceWritable()) {
            return;
        }
        final long mutation = owner.nextMutation();
        scheduleSave(world, state, owner, mutation);
    }

    private CompletableFuture<Boolean> scheduleSave(
        final WorldIdentity world,
        final AnnotationStore.State snapshot,
        final SessionState owner,
        final long mutation
    ) {
        final Path file = fileFor(world);
        final CompletableFuture<Boolean> future = new CompletableFuture<>();
        owner.recordSave(mutation, future);
        try {
            executors.io().execute(() -> {
                final boolean saved = AnnotationIo.save(file, snapshot, logger);
                if (saved) {
                    owner.markSaved(mutation);
                }
                future.complete(saved);
            });
        } catch (final RuntimeException e) {
            logger.error("Failed to queue annotation save for {}", world, e);
            future.complete(false);
        }
        return future;
    }

    private void flushOutgoing(final AnnotationStore store, final SessionState outgoing) {
        if (outgoing == null || outgoing.isClean()) {
            return;
        }
        final WorldIdentity world = store.world();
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
        final AnnotationStore.State snapshot = store.state();
        if (!snapshot.persistenceWritable()) {
            return;
        }
        awaitSave(scheduleSave(world, snapshot, outgoing, mutation), world);
    }

    private void awaitSave(final CompletableFuture<Boolean> future, final WorldIdentity world) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (!future.get()) {
                        logger.error("Failed to save annotations for {}", world);
                    }
                    return;
                } catch (final InterruptedException e) {
                    interrupted = true;
                } catch (final ExecutionException e) {
                    logger.error("Failed to save annotations for {}", world, e.getCause());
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
