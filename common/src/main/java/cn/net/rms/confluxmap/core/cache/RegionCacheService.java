package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.NamespaceAdoption;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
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
    private final TileService tiles;
    private final Logger logger;
    private final boolean readOnly;

    private volatile RegionDiskCache current;
    private SessionGuard.Session currentSession;
    /** Serializes snapshot operations and namespace moves; always completed normally. */
    private CompletableFuture<Void> snapshotTail = CompletableFuture.completedFuture(null);

    public RegionCacheService(
        final Path root,
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final TileService tiles,
        final Logger logger
    ) {
        this(root, mapWorlds, executors, tiles, logger, false);
    }

    /**
     * @param readOnly true for the fullscreen archive browser, which may load but never flush cache data
     */
    public RegionCacheService(
        final Path root,
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final TileService tiles,
        final Logger logger,
        final boolean readOnly
    ) {
        this.root = root;
        this.mapWorlds = mapWorlds;
        this.executors = executors;
        this.tiles = tiles;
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
        final boolean waitForEndingFlush = !readOnly
            && migrationMustFollowEndingFlush(session, endingSession);
        final RegionDiskCache next = session.active()
            ? new RegionDiskCache(
                root, session, mapWorlds, executors.io(), tiles, logger,
                !readOnly && !waitForEndingFlush
            )
            : null;
        if (waitForEndingFlush) {
            // Wait for the previous session's flush before moving namespaces, and keep new
            // session IO work behind the move so it cannot recreate the old namespace first.
            final CompletableFuture<Void> migration = enqueueSnapshotTask(() ->
                endingFlush.thenCompose(ignored -> runOn(executors.snapshots(), () -> {
                    WorldStorageMigration.directory(root, session.world(), logger);
                    WorldStorageMigration.directory(
                        root.resolveSibling("snapshots"), session.world(), logger
                    );
                }))
            );
            try {
                executors.io().execute(() -> {
                    try {
                        migration.join();
                    } catch (final RuntimeException ignored) {
                        // A failed namespace move is already logged by the migration helper.
                    }
                });
            } catch (final RejectedExecutionException ignored) {
                // Executors are shutting down.
            }
        } else if (!readOnly && session.active()) {
            enqueueSnapshotTask(() -> runOn(executors.snapshots(), () ->
                WorldStorageMigration.directory(
                    root.resolveSibling("snapshots"), session.world(), logger
                )
            ));
        }
        current = next;
        currentSession = session;
    }

    /** The archive browser owns its own session and tile cache, even for the live dimension. */
    public void browseSnapshot(final SessionGuard.Session session, final long timestamp) {
        if (!readOnly) throw new IllegalStateException("Cannot replace the live cache");
        mapWorlds.switchSession(session);
        current = new RegionDiskCache(session, new MapSnapshots(root, session.world()).at(timestamp),
            mapWorlds, executors.io(), tiles, logger, false);
        currentSession = session;
    }

    public CompletableFuture<List<Long>> snapshots(final WorldIdentity world) {
        requireLiveCache();
        return enqueueSnapshot(() -> supplyOn(
            executors.snapshots(), () -> listSnapshots(world)
        ));
    }

    public CompletableFuture<List<Long>> saveSnapshot(final WorldIdentity world) {
        requireLiveCache();
        final RegionDiskCache cache = current;
        final MapWorld live = mapWorlds.current();
        final CompletableFuture<Void> flush = cache != null && live != null
            && live.session().world().equals(world)
            ? runOn(executors.io(), () -> {
                try {
                    cache.flushForSnapshot(live);
                } catch (final IOException e) {
                    throw new CompletionException(e);
                }
            })
            : CompletableFuture.completedFuture(null);
        return enqueueSnapshot(() -> flush.thenCompose(ignored -> supplyOn(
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
        // queued store save that used the old namespace.
        final CompletableFuture<Void> ioBarrier = runOn(executors.io(), () -> { });
        return enqueueSnapshot(() -> ioBarrier.thenCompose(ignored -> runOn(executors.io(), () ->
            NamespaceAdoption.adopt(stores, identity, legacyWorldId, adoptionLogger)
        )));
    }

    public CompletableFuture<List<Long>> deleteSnapshot(final WorldIdentity world, final long timestamp) {
        requireLiveCache();
        return enqueueSnapshot(() -> supplyOn(executors.snapshots(), () -> {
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
        final CompletableFuture<Void> result = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    task.run();
                    result.complete(null);
                } catch (final Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (final RuntimeException rejected) {
            result.completeExceptionally(rejected);
        }
        return result;
    }

    private static <T> CompletableFuture<T> supplyOn(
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
            final CompletableFuture<T> next = snapshotTail
                .handle((ignored, error) -> null)
                .thenCompose(ignored -> {
                    try {
                        return task.get();
                    } catch (final RuntimeException rejected) {
                        return CompletableFuture.failedFuture(rejected);
                    }
                });
            snapshotTail = next.handle((ignored, error) -> null);
            return next;
        }
    }

    private CompletableFuture<Void> enqueueSnapshotTask(
        final Supplier<CompletableFuture<Void>> task
    ) {
        return enqueueSnapshot(task);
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
}
