package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.NamespaceAdoption;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.apache.logging.log4j.Logger;

/**
 * Owns the durable map session boundary: it seals and rotates {@link MapWorldService}, then queues
 * the ending world's final flush before exposing the next session's disk cache.
 */
public final class RegionCacheService {
    private final Path root;
    private final MapWorldService mapWorlds;
    private final MapExecutors executors;
    private final WorldMutationBus mutations;
    private final ViewportPinRegistry viewportPins;
    private final Logger logger;
    private final boolean readOnly;

    private volatile RegionDiskCache current;
    private SessionGuard.Session currentSession;
    /** Serializes snapshot operations and namespace moves; always completed normally. */
    private CompletableFuture<Void> snapshotTail = CompletableFuture.completedFuture(null);
    /**
     * Completion of all session-end region cache flushes queued by this service. The namespace
     * moves wait for it and ignore its outcome: a refused move recovers none of the regions a
     * failed flush lost, and strands everything the ended session had persisted, because the next
     * session starts in the new namespace regardless. A failed flush stays failed here; exposed
     * for observers/tests.
     */
    private volatile CompletableFuture<Void> lastSessionEndFlush = CompletableFuture.completedFuture(null);

    public RegionCacheService(
        final Path root,
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final WorldMutationBus mutations,
        final ViewportPinRegistry viewportPins,
        final Logger logger
    ) {
        this(root, mapWorlds, executors, mutations, viewportPins, logger, false);
    }

    /**
     * @param readOnly true for the fullscreen archive browser, which may load but never flush cache data
     */
    public RegionCacheService(
        final Path root,
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final WorldMutationBus mutations,
        final ViewportPinRegistry viewportPins,
        final Logger logger,
        final boolean readOnly
    ) {
        this.root = root;
        this.mapWorlds = mapWorlds;
        this.executors = executors;
        this.mutations = mutations == null ? new WorldMutationBus() : mutations;
        this.viewportPins = viewportPins == null ? new ViewportPinRegistry() : viewportPins;
        this.logger = logger;
        this.readOnly = readOnly;
    }

    /** Main thread, from the session tracker. */
    public void onSessionChanged(final SessionGuard.Session session) {
        final SessionGuard.Session endingSession = currentSession;
        final MapWorld endingWorld = mapWorlds.switchSession(session);
        final RegionDiskCache endingCache = current;
        final CompletableFuture<Void> endingFlush = !readOnly && endingCache != null && endingWorld != null
            ? endingCache.flushAllOnSessionEnd(endingWorld)
            : CompletableFuture.completedFuture(null);
        final CompletableFuture<Void> pendingFlush =
            chainSessionEndFlushes(lastSessionEndFlush, endingFlush);
        lastSessionEndFlush = pendingFlush;
        endingFlush.whenComplete((ignored, error) -> {
            if (error != null) {
                logger.error(
                    "Session-end region cache flush failed for {} {}: {}",
                    endingSession == null ? "no-session" : endingSession.world(),
                    endingSession == null ? "?" : endingSession.dimension(),
                    rootCauseMessage(error),
                    error
                );
            }
        });
        final boolean waitForEndingFlush = !readOnly
            && migrationMustFollowEndingFlush(session, endingSession);
        final RegionDiskCache next = session.active()
            ? new RegionDiskCache(
                root, session, mapWorlds, executors.io(), mutations, viewportPins, logger,
                !readOnly && !waitForEndingFlush, readOnly
            )
            : null;
        if (waitForEndingFlush) {
            // Wait for the previous session's flush before moving namespaces, and keep new
            // session IO work behind the move so it cannot recreate the old namespace first.
            // Its outcome is ignored, see lastSessionEndFlush.
            final CompletableFuture<Void> migration = enqueueSnapshot(() ->
                pendingFlush.handle((ignored, error) -> null).thenCompose(ignored ->
                    runOn(executors.snapshots(), () -> {
                        WorldStorageMigration.directory(root, session.world(), logger);
                        WorldStorageMigration.directory(
                            root.resolveSibling("snapshots"), session.world(), logger
                        );
                    })
                )
            );
            try {
                executors.io().execute(() -> {
                    try {
                        migration.join();
                    } catch (final RuntimeException error) {
                        logger.error("Namespace migration failed for {}", session.world(), error);
                    }
                });
            } catch (final RejectedExecutionException rejected) {
                logger.error("Namespace migration task was rejected by the IO executor", rejected);
            }
        } else if (!readOnly && session.active()) {
            enqueueSnapshot(() -> runOn(executors.snapshots(), () ->
                WorldStorageMigration.directory(
                    root.resolveSibling("snapshots"), session.world(), logger
                )
            ));
        }
        current = next;
        currentSession = session;
    }

    /** Completion of the pending session-end region cache flushes; fails with concrete errors. */
    public CompletableFuture<Void> lastSessionEndFlush() {
        return lastSessionEndFlush;
    }

    /**
     * Chains every session-end flush so a later successful flush cannot hide an earlier failure
     * from {@link #lastSessionEndFlush()} when sessions switch before anything observes it. Waits
     * for both stages before surfacing the earlier failure.
     */
    private static CompletableFuture<Void> chainSessionEndFlushes(
        final CompletableFuture<Void> pending,
        final CompletableFuture<Void> next
    ) {
        return pending.handle((ignored, pendingError) -> pendingError)
            .thenCompose(pendingError -> pendingError == null
                ? next
                : next.handle((ignored, nextError) -> {
                    if (pendingError instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    if (pendingError instanceof Error fatal) {
                        throw fatal;
                    }
                    throw new CompletionException(pendingError);
                })
            );
    }

    private static String rootCauseMessage(final Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof java.util.concurrent.ExecutionException)
            && current.getCause() != null) {
            current = current.getCause();
        }
        final String message = current.getMessage();
        return message == null ? current.getClass().getSimpleName() : message;
    }

    /** The archive browser owns its own session and tile cache, even for the live dimension. */
    public void browseSnapshot(final SessionGuard.Session session, final long timestamp) {
        if (!readOnly) throw new IllegalStateException("Cannot replace the live cache");
        mapWorlds.switchSession(session);
        current = new RegionDiskCache(session, new MapSnapshots(root, session.world()).at(timestamp),
            mapWorlds, executors.io(), mutations, viewportPins, logger, false, true,
            java.nio.file.Files::newInputStream);
        currentSession = session;
    }

    public CompletableFuture<List<Long>> snapshots(final WorldIdentity world) {
        requireLiveCache();
        return enqueueSnapshot(() -> submit(
            executors.snapshots(), () -> listSnapshots(world)
        ));
    }

    public CompletableFuture<List<Long>> saveSnapshot(final WorldIdentity world) {
        requireLiveCache();
        final RegionDiskCache cache = current;
        final MapWorld live = mapWorlds.current();
        final CompletableFuture<Void> flush;
        if (live != null && live.session().world().equals(world)) {
            if (cache == null || cache.token() != live.session().token()) {
                flush = CompletableFuture.failedFuture(new CompletionException(
                    new IOException("Session changed before region cache could flush for snapshot")
                ));
            } else {
                flush = runOn(executors.io(), () -> {
                    try {
                        cache.flushForSnapshot(live);
                    } catch (final IOException e) {
                        throw new CompletionException(e);
                    }
                });
            }
        } else {
            flush = CompletableFuture.completedFuture(null);
        }
        return enqueueSnapshot(() -> flush.thenCompose(ignored -> submit(
            executors.snapshots(), () -> {
                final MapSnapshots snapshots = new MapSnapshots(root, world, logger);
                try {
                    snapshots.save(System.currentTimeMillis());
                    return snapshots.list();
                } catch (final IOException e) {
                    throw new CompletionException(e);
                }
            }
        )));
    }

    /**
     * Moves legacy-namespace data only after all prior session IO and snapshot work has drained,
     * and keeps later IO/snapshot work behind the move. Runs asynchronously so the caller never
     * blocks the main thread on a large snapshot copy.
     */
    public CompletableFuture<Void> adoptNamespace(
        final WorldIdentity identity,
        final String legacyWorldId,
        final List<NamespaceAdoption.Store> stores,
        final Logger adoptionLogger
    ) {
        if (readOnly || legacyWorldId == null || legacyWorldId.equals(identity.worldId())) {
            return CompletableFuture.completedFuture(null);
        }
        // Barrier queued on the FIFO IO executor: covers the ending session flush and every
        // queued store save that used the old namespace. Run adoption on snapshots() so no
        // snapshotTail task ever submits back to io(), keeping the executor graph acyclic.
        // The last session-end flush is awaited for its completion only, see lastSessionEndFlush.
        final CompletableFuture<Void> pendingFlush = lastSessionEndFlush;
        final CompletableFuture<Void> ioBarrier = runOn(executors.io(), () -> { });
        final CompletableFuture<Void> adoption = enqueueSnapshot(() ->
            pendingFlush.handle((ignored, error) -> null).thenCompose(ignored -> ioBarrier)
                .thenCompose(ignored -> runOn(executors.snapshots(), () ->
                    NamespaceAdoption.adopt(stores, identity, legacyWorldId, adoptionLogger)
                ))
        );
        try {
            executors.io().execute(() -> {
                try {
                    adoption.join();
                } catch (final RuntimeException ignored) {
                    // Failures are reported via the returned future and adoptionLogger.
                }
            });
        } catch (final RejectedExecutionException ignored) {
            // Executors are shutting down.
        }
        return adoption;
    }

    public CompletableFuture<List<Long>> deleteSnapshot(final WorldIdentity world, final long timestamp) {
        requireLiveCache();
        return enqueueSnapshot(() -> submit(executors.snapshots(), () -> {
            final MapSnapshots snapshots = new MapSnapshots(root, world, logger);
            try {
                snapshots.delete(timestamp);
                return snapshots.list();
            } catch (final IOException e) {
                throw new CompletionException(e);
            }
        }));
    }

    private static CompletableFuture<Void> runOn(final java.util.concurrent.Executor executor, final Runnable task) {
        return submit(executor, () -> {
            task.run();
            return null;
        });
    }

    private static <T> CompletableFuture<T> submit(
        final java.util.concurrent.Executor executor, final Supplier<T> task
    ) {
        final CompletableFuture<T> result = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    result.complete(task.get());
                } catch (final Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (final RuntimeException rejected) {
            result.completeExceptionally(rejected);
        }
        return result;
    }

    private void requireLiveCache() {
        if (readOnly) {
            throw new IllegalStateException("Snapshot management requires the live cache");
        }
    }

    private List<Long> listSnapshots(final WorldIdentity world) {
        try {
            return new MapSnapshots(root, world, logger).list();
        } catch (final IOException e) {
            throw new CompletionException(e);
        }
    }

    private <T> CompletableFuture<T> enqueueSnapshot(final Supplier<CompletableFuture<T>> task) {
        synchronized (this) {
            final CompletableFuture<T> next = snapshotTail.thenCompose(ignored -> task.get());
            snapshotTail = next.handle((ignored, error) -> null);
            return next;
        }
    }

    private static boolean migrationMustFollowEndingFlush(
        final SessionGuard.Session session,
        final SessionGuard.Session endingSession
    ) {
        return session.active()
            && endingSession != null
            && endingSession.active()
            && "local".equals(session.world().serverId())
            && session.dimension().equals(endingSession.dimension())
            && session.world().serverId().equals(endingSession.world().serverId())
            && session.world().legacyStorageIds().contains(endingSession.world().worldId());
    }

    /** The disk cache for the active session, or null between sessions. */
    public RegionDiskCache current() {
        return current;
    }

    /** The active disk cache only when it belongs to {@code token}, otherwise null. */
    public RegionDiskCache ifCurrent(final long token) {
        final RegionDiskCache cache = current;
        return cache != null && cache.token() == token ? cache : null;
    }
}
