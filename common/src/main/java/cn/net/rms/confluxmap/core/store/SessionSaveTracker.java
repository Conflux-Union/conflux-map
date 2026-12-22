package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.apache.logging.log4j.Logger;

/**
 * Per-session dirty sequence and in-flight save tracker shared by world-scoped JSON stores.
 *
 * <p>Avoids submitting redundant session-end barrier writes onto the shared IO executor when no
 * mutation occurred (or when the latest mutation has already flushed to disk).
 */
public final class SessionSaveTracker {
    private final WorldIdentity world;
    private long mutationSeq;
    private long flushedSeq;
    private long lastSaveSeq = -1L;
    private CompletableFuture<Boolean> lastSaveFuture = CompletableFuture.completedFuture(true);

    public SessionSaveTracker(final WorldIdentity world) {
        this.world = world;
    }

    public WorldIdentity world() {
        return world;
    }

    public synchronized long nextMutation() {
        return ++mutationSeq;
    }

    public synchronized long mutationSeq() {
        return mutationSeq;
    }

    public synchronized void recordSave(
        final long mutation,
        final CompletableFuture<Boolean> future
    ) {
        if (mutation >= lastSaveSeq) {
            lastSaveSeq = mutation;
            lastSaveFuture = future;
        }
    }

    public synchronized void markSaved(final long mutation) {
        if (mutation > flushedSeq) {
            flushedSeq = mutation;
        }
    }

    public synchronized boolean isSavedAtLeast(final long mutation) {
        return flushedSeq >= mutation;
    }

    public synchronized boolean hasUnsavedChanges() {
        return mutationSeq > flushedSeq;
    }

    public synchronized boolean isClean() {
        return flushedSeq == mutationSeq && lastSaveFuture.isDone();
    }

    public synchronized CompletableFuture<Boolean> pendingFlush() {
        return lastSaveSeq == mutationSeq && !lastSaveFuture.isDone() ? lastSaveFuture : null;
    }

    public synchronized CompletableFuture<Boolean> lastSaveFuture() {
        return lastSaveFuture;
    }

    /** Blocks uninterruptibly on an in-flight save future and logs failures consistently. */
    public static void awaitSave(
        final CompletableFuture<Boolean> future,
        final Logger logger,
        final String failureMessage,
        final WorldIdentity world
    ) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (!Boolean.TRUE.equals(future.get())) {
                        logger.error(failureMessage, world);
                    }
                    return;
                } catch (final InterruptedException e) {
                    interrupted = true;
                } catch (final ExecutionException e) {
                    logger.error(failureMessage, world, e.getCause());
                    return;
                } catch (final CancellationException e) {
                    logger.error(failureMessage, world, e);
                    return;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
