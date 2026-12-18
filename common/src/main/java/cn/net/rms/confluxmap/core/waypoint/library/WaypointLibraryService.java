package cn.net.rms.confluxmap.core.waypoint.library;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Logger;

/** World-bound private metadata; malformed/future documents are preserved read-only. */
public final class WaypointLibraryService {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting()
        .registerTypeAdapter(WaypointMetadata.class, WaypointJson.readUsing(MetadataData.class, MetadataData::toMetadata))
        .registerTypeAdapter(WaypointCollection.class, WaypointJson.readUsing(CollectionData.class, CollectionData::toCollection))
        .create();

    private static final class Document {
        int schemaVersion = 1;
        Map<UUID, WaypointMetadata> waypoints = new LinkedHashMap<>();
        List<WaypointCollection> collections = List.of();
        Set<UUID> sharedStars = Set.of();
        Map<UUID, WaypointMetadata> sharedMetadata = new LinkedHashMap<>();
    }

    private static final class MetadataData {
        String note;
        Set<String> tags, resourceItems;
        boolean starred;
        Set<UUID> collections;
        Map<String, Integer> resourceAmounts;

        WaypointMetadata toMetadata() {
            return new WaypointMetadata(note, tags, starred, collections, resourceItems, resourceAmounts);
        }
    }

    private static final class CollectionData {
        UUID id;
        String name, icon;
        int colorArgb;

        WaypointCollection toCollection() {
            return new WaypointCollection(id, name, colorArgb, icon);
        }
    }

    private static final class State {
        final WorldIdentity world;
        final WaypointLibrary library = new WaypointLibrary();
        boolean readOnly;
        volatile boolean saveFailed;
        private long mutationSeq;
        private long flushedSeq;
        private long lastSaveSeq = -1L;
        private CompletableFuture<Boolean> lastSaveFuture = CompletableFuture.completedFuture(true);

        State(final WorldIdentity world) {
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

    private final Path root;
    private final MapExecutors executors;
    private final Logger logger;
    private volatile State state;

    public WaypointLibraryService(final Path root, final MapExecutors executors, final Logger logger) {
        this.root = root;
        this.executors = executors;
        this.logger = logger;
    }

    public WorldIdentity world() {
        final State current = state;
        return current == null ? null : current.world;
    }

    public boolean writable() {
        final State current = state;
        return current != null && !current.readOnly && !current.saveFailed;
    }

    public WaypointLibrary library() {
        final State current = state;
        if (current == null) {
            throw new IllegalStateException("No active world");
        }
        return current.library;
    }

    /** True while the active session still has mutations not known to be on disk. */
    public boolean hasUnsavedChanges() {
        final State current = state;
        return current != null && current.hasUnsavedChanges();
    }

    public void onSessionChanged(final SessionGuard.Session session) {
        final WorldIdentity next = session.active() ? session.world() : null;
        if (java.util.Objects.equals(next, world())) {
            return;
        }
        final State outgoing = state;
        if (outgoing != null) {
            flushOutgoing(outgoing);
        }
        state = next == null ? null : load(next);
    }

    private State load(final WorldIdentity world) {
        final State loaded = new State(world);
        final Path file = WorldStorageMigration.file(root, world, ".json", logger);
        if (!Files.exists(file)) {
            return loaded;
        }
        try {
            final JsonObject json = GSON.fromJson(Files.readString(file), JsonObject.class);
            if (!json.has("schemaVersion") || !json.get("schemaVersion").isJsonPrimitive()
                || !json.get("schemaVersion").getAsJsonPrimitive().isNumber()
                || json.get("schemaVersion").getAsBigDecimal().compareTo(java.math.BigDecimal.ONE) != 0
                || !json.has("waypoints") || !json.has("collections")) {
                throw new IllegalArgumentException("Unsupported library schema");
            }
            final Document document = GSON.fromJson(json, Document.class);
            if (document.waypoints == null || document.collections == null) {
                throw new IllegalArgumentException("Missing library data");
            }
            for (final WaypointCollection collection : document.collections) {
                loaded.library.putCollection(collection);
            }
            document.waypoints.forEach(loaded.library::put);
            if (document.sharedMetadata != null) {
                document.sharedMetadata.forEach((id, extra) -> loaded.library.put(id, true, extra));
            }
            if (document.sharedStars != null) {
                document.sharedStars.forEach(id -> loaded.library.setStarred(id, true, true));
            }
        } catch (final IOException | RuntimeException e) {
            loaded.readOnly = true;
            logger.error("Private waypoint library {} is read-only; original file preserved", file, e);
        }
        return loaded;
    }

    /** Call after a successful main-thread aggregate mutation. IO snapshots are immutable. */
    public void save() {
        if (!writable()) {
            return;
        }
        final State captured = state;
        final long mutation = captured.nextMutation();
        scheduleSave(captured, mutation);
    }

    /**
     * Ensures the active session's latest snapshot reaches disk without blocking the
     * caller. Returns a completed {@code true} future when there is nothing to write.
     */
    public CompletableFuture<Boolean> flushAsync() {
        final State captured = state;
        if (captured == null || !captured.hasUnsavedChanges()) {
            return CompletableFuture.completedFuture(true);
        }
        final CompletableFuture<Boolean> pending = captured.pendingFlush();
        if (pending != null) {
            return pending;
        }
        if (captured.readOnly || captured.saveFailed) {
            return CompletableFuture.completedFuture(false);
        }
        return scheduleSave(captured, captured.mutationSeq());
    }

    private CompletableFuture<Boolean> scheduleSave(final State captured, final long mutation) {
        final Document snapshot = new Document();
        snapshot.waypoints = captured.library.metadata();
        snapshot.collections = captured.library.collections();
        snapshot.sharedStars = captured.library.sharedStars();
        snapshot.sharedMetadata = captured.library.sharedMetadata();
        final Path file = root.resolve(captured.world.serverId()).resolve(captured.world.worldId() + ".json");
        final CompletableFuture<Boolean> future = new CompletableFuture<>();
        captured.recordSave(mutation, future);
        try {
            executors.io().execute(() -> {
                final boolean saved = writeSnapshot(captured, file, snapshot);
                if (saved) {
                    captured.markSaved(mutation);
                }
                future.complete(saved);
            });
        } catch (final RuntimeException e) {
            captured.saveFailed = true;
            logger.error("Failed to queue private waypoint library save {}", file, e);
            future.complete(false);
        }
        return future;
    }

    private boolean writeSnapshot(final State captured, final Path file, final Document snapshot) {
        try {
            Files.createDirectories(file.getParent());
            final Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temporary, GSON.toJson(snapshot), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (final IOException | RuntimeException e) {
            captured.saveFailed = true;
            logger.error("Failed to save private waypoint library {}", file, e);
            return false;
        }
    }

    /** Only authoritative local-store mutations trigger cleanup, never render/sync omissions. */
    public void onWaypointsChanged(final List<Waypoint> waypoints) {
        if (!writable()) {
            return;
        }
        final Set<UUID> existing = waypoints.stream().map(waypoint -> waypoint.id).collect(Collectors.toSet());
        if (!existing.containsAll(state.library.metadata().keySet())) {
            state.library.retainWaypoints(existing);
            save();
        }
    }

    private void flushOutgoing(final State outgoing) {
        if (outgoing.isClean()) {
            return;
        }
        if (!outgoing.hasUnsavedChanges()) {
            awaitSave(outgoing.lastSaveFuture(), outgoing.world);
            return;
        }
        final CompletableFuture<Boolean> pending = outgoing.pendingFlush();
        if (pending != null) {
            awaitSave(pending, outgoing.world);
            return;
        }
        if (outgoing.readOnly || outgoing.saveFailed) {
            return;
        }
        awaitSave(scheduleSave(outgoing, outgoing.mutationSeq()), outgoing.world);
    }

    public void flush() {
        final State captured = state;
        if (captured == null || captured.isClean()) {
            return;
        }
        if (captured.hasUnsavedChanges()) {
            final CompletableFuture<Boolean> pending = captured.pendingFlush();
            if (pending != null) {
                awaitSave(pending, captured.world);
            } else if (!captured.readOnly && !captured.saveFailed) {
                awaitSave(scheduleSave(captured, captured.mutationSeq()), captured.world);
            }
        } else {
            awaitSave(captured.lastSaveFuture(), captured.world);
        }
    }

    private void awaitSave(final CompletableFuture<Boolean> future, final WorldIdentity world) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (!future.get()) {
                        logger.error("Failed to save private waypoint library for {}", world);
                    }
                    return;
                } catch (final InterruptedException e) {
                    interrupted = true;
                } catch (final ExecutionException e) {
                    logger.error("Failed to save private waypoint library for {}", world, e.getCause());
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
