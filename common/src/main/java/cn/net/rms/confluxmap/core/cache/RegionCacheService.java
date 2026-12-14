package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
        if (!readOnly && endingCache != null && endingWorld != null) {
            endingCache.flushAllOnSessionEnd(endingWorld);
        }
        final boolean waitForEndingFlush = !readOnly
            && migrationMustFollowEndingFlush(session, endingSession);
        final RegionDiskCache next = session.active()
            ? new RegionDiskCache(
                root, session, mapWorlds, executors.io(), tiles, logger,
                !readOnly && !waitForEndingFlush
            )
            : null;
        if (waitForEndingFlush) {
            // Both jobs use the single IO queue. The previous session's flush therefore writes
            // into its old namespace before this move, rather than recreating it afterwards.
            executors.io().execute(() -> {
                WorldStorageMigration.directory(root, session.world(), logger);
                WorldStorageMigration.directory(root.resolveSibling("snapshots"), session.world(), logger);
            });
        } else if (!readOnly && session.active()) {
            executors.io().execute(
                () -> WorldStorageMigration.directory(root.resolveSibling("snapshots"), session.world(), logger)
            );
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
        return updateSnapshots(world, snapshots -> {});
    }

    public CompletableFuture<List<Long>> saveSnapshot(final WorldIdentity world) {
        final RegionDiskCache cache = current;
        final MapWorld live = mapWorlds.current();
        return updateSnapshots(world, snapshots -> {
            if (cache != null && live != null && live.session().world().equals(world)) {
                cache.flushForSnapshot(live);
            }
            snapshots.save(System.currentTimeMillis());
        });
    }

    public CompletableFuture<List<Long>> deleteSnapshot(final WorldIdentity world, final long timestamp) {
        return updateSnapshots(world, snapshots -> snapshots.delete(timestamp));
    }

    @FunctionalInterface
    private interface SnapshotOperation {
        void run(MapSnapshots snapshots) throws IOException;
    }

    private CompletableFuture<List<Long>> updateSnapshots(
        final WorldIdentity world, final SnapshotOperation operation
    ) {
        if (readOnly) throw new IllegalStateException("Snapshot management requires the live cache");
        return CompletableFuture.supplyAsync(() -> {
            try {
                final MapSnapshots snapshots = new MapSnapshots(root, world, logger);
                operation.run(snapshots);
                return snapshots.list();
            } catch (final IOException e) {
                throw new CompletionException(e);
            }
        }, executors.io());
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
