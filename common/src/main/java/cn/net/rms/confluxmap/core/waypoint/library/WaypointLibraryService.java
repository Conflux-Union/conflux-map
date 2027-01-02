package cn.net.rms.confluxmap.core.waypoint.library;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.SessionSaveTracker;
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
import java.util.stream.Collectors;
import org.apache.logging.log4j.Logger;

/** World-bound private metadata; malformed/future documents are preserved read-only. */
public final class WaypointLibraryService {
    private static final String SAVE_FAILURE_LOG = "Failed to save private waypoint library for {}";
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
        final SessionSaveTracker saves;
        boolean readOnly;
        volatile boolean saveFailed;

        State(final WorldIdentity world) {
            this.world = world;
            this.saves = new SessionSaveTracker(world);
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
        return current != null && current.saves.hasUnsavedChanges();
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
            readLibraryInto(file, loaded.library);
        } catch (final IOException | RuntimeException e) {
            loaded.readOnly = true;
            logger.error("Private waypoint library {} is read-only; original file preserved", file, e);
        }
        return loaded;
    }

    private static void readLibraryInto(final Path file, final WaypointLibrary target) throws IOException {
        final JsonObject json = GSON.fromJson(Files.readString(file), JsonObject.class);
        if (json == null || !json.has("schemaVersion") || !json.get("schemaVersion").isJsonPrimitive()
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
            target.putCollection(collection);
        }
        document.waypoints.forEach(target::put);
        if (document.sharedMetadata != null) {
            document.sharedMetadata.forEach((id, extra) -> target.put(id, true, extra));
        }
        if (document.sharedStars != null) {
            document.sharedStars.forEach(id -> target.setStarred(id, true, true));
        }
    }

    /**
     * Merges a source profile's private waypoint library (collections, local metadata, shared
     * metadata and shared stars) into {@code targetFile} without overwriting existing target
     * entries. Throws {@link IOException} if either file cannot be parsed or saved so callers
     * never delete unmigrated user data.
     */
    public static int mergeFiles(
        final Path sourceFile,
        final Path targetFile,
        final Logger logger
    ) throws IOException {
        if (!Files.isRegularFile(sourceFile)) {
            return 0;
        }
        final WaypointLibrary source = new WaypointLibrary();
        try {
            readLibraryInto(sourceFile, source);
        } catch (final RuntimeException e) {
            throw new IOException("source waypoint library file is unreadable: " + sourceFile, e);
        }
        final WaypointLibrary target = new WaypointLibrary();
        if (Files.isRegularFile(targetFile)) {
            try {
                readLibraryInto(targetFile, target);
            } catch (final RuntimeException e) {
                throw new IOException("target waypoint library file is unreadable: " + targetFile, e);
            }
        }
        final Map<UUID, UUID> collectionIdMap = new LinkedHashMap<>();
        for (final WaypointCollection srcCollection : source.collections()) {
            UUID mappedId = null;
            for (final WaypointCollection existing : target.collections()) {
                if (existing.id().equals(srcCollection.id())
                    || existing.name().equalsIgnoreCase(srcCollection.name())) {
                    mappedId = existing.id();
                    break;
                }
            }
            if (mappedId == null) {
                target.putCollection(srcCollection);
                mappedId = srcCollection.id();
            }
            collectionIdMap.put(srcCollection.id(), mappedId);
        }
        int migrated = 0;
        for (final Map.Entry<UUID, WaypointMetadata> entry : source.metadata().entrySet()) {
            final UUID id = entry.getKey();
            final WaypointMetadata remapped = remapCollections(entry.getValue(), collectionIdMap);
            if (!WaypointMetadata.EMPTY.equals(remapped)
                && WaypointMetadata.EMPTY.equals(target.get(id))) {
                target.put(id, remapped);
                migrated++;
            }
        }
        for (final Map.Entry<UUID, WaypointMetadata> entry : source.sharedMetadata().entrySet()) {
            final UUID id = entry.getKey();
            final WaypointMetadata srcMeta = source.get(id, true);
            final WaypointMetadata remapped = remapCollections(srcMeta, collectionIdMap);
            final WaypointMetadata existingShared = target.sharedMetadata()
                .getOrDefault(id, WaypointMetadata.EMPTY);
            if (!WaypointMetadata.EMPTY.equals(remapped)
                && WaypointMetadata.EMPTY.equals(existingShared)) {
                final boolean starred = target.isStarred(id, true) || remapped.starred();
                target.put(id, true, new WaypointMetadata(
                    remapped.note(), remapped.tags(), starred, remapped.collections(),
                    remapped.resourceItems(), remapped.resourceAmounts()
                ));
                migrated++;
            }
        }
        for (final UUID starredId : source.sharedStars()) {
            if (!target.isStarred(starredId, true)) {
                target.setStarred(starredId, true, true);
                migrated++;
            }
        }
        final Document snapshot = new Document();
        snapshot.waypoints = target.metadata();
        snapshot.collections = target.collections();
        snapshot.sharedStars = target.sharedStars();
        snapshot.sharedMetadata = target.sharedMetadata();
        if (!cn.net.rms.confluxmap.core.util.AtomicFiles.writeStringAtomicChecked(
            targetFile, GSON.toJson(snapshot), logger, "Failed to save private waypoint library {}"
        )) {
            throw new IOException("could not write merged waypoint library file " + targetFile);
        }
        return migrated;
    }

    private static WaypointMetadata remapCollections(
        final WaypointMetadata value,
        final Map<UUID, UUID> collectionIdMap
    ) {
        final java.util.Set<UUID> remapped = new java.util.LinkedHashSet<>();
        for (final UUID id : value.collections()) {
            final UUID mapped = collectionIdMap.get(id);
            if (mapped != null) {
                remapped.add(mapped);
            }
        }
        return new WaypointMetadata(
            value.note(), value.tags(), value.starred(), remapped,
            value.resourceItems(), value.resourceAmounts()
        );
    }

    /** Call after a successful main-thread aggregate mutation. IO snapshots are immutable. */
    public void save() {
        if (!writable()) {
            return;
        }
        final State captured = state;
        final long mutation = captured.saves.nextMutation();
        scheduleSave(captured, mutation);
    }

    /**
     * Ensures the active session's latest snapshot reaches disk without blocking the
     * caller. Returns a completed {@code true} future when there is nothing to write.
     */
    public CompletableFuture<Boolean> flushAsync() {
        final State captured = state;
        if (captured == null || !captured.saves.hasUnsavedChanges()) {
            return CompletableFuture.completedFuture(true);
        }
        final CompletableFuture<Boolean> pending = captured.saves.pendingFlush();
        if (pending != null) {
            return pending;
        }
        if (captured.readOnly || captured.saveFailed) {
            return CompletableFuture.completedFuture(false);
        }
        return scheduleSave(captured, captured.saves.mutationSeq());
    }

    private CompletableFuture<Boolean> scheduleSave(final State captured, final long mutation) {
        final Document snapshot = new Document();
        snapshot.waypoints = captured.library.metadata();
        snapshot.collections = captured.library.collections();
        snapshot.sharedStars = captured.library.sharedStars();
        snapshot.sharedMetadata = captured.library.sharedMetadata();
        final Path file = root.resolve(captured.world.serverId()).resolve(captured.world.worldId() + ".json");
        final CompletableFuture<Boolean> future = new CompletableFuture<>();
        captured.saves.recordSave(mutation, future);
        try {
            executors.io().execute(() -> {
                final boolean saved = writeSnapshot(captured, file, snapshot);
                if (saved) {
                    captured.saves.markSaved(mutation);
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
        final boolean saved = cn.net.rms.confluxmap.core.util.AtomicFiles.writeStringAtomicChecked(
            file, GSON.toJson(snapshot), logger, "Failed to save private waypoint library {}"
        );
        if (!saved) {
            captured.saveFailed = true;
        }
        return saved;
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
        if (outgoing.saves.isClean()) {
            return;
        }
        if (!outgoing.saves.hasUnsavedChanges()) {
            SessionSaveTracker.awaitSave(
                outgoing.saves.lastSaveFuture(), logger, SAVE_FAILURE_LOG, outgoing.world
            );
            return;
        }
        final CompletableFuture<Boolean> pending = outgoing.saves.pendingFlush();
        if (pending != null) {
            SessionSaveTracker.awaitSave(pending, logger, SAVE_FAILURE_LOG, outgoing.world);
            return;
        }
        if (outgoing.readOnly || outgoing.saveFailed) {
            return;
        }
        SessionSaveTracker.awaitSave(
            scheduleSave(outgoing, outgoing.saves.mutationSeq()),
            logger, SAVE_FAILURE_LOG, outgoing.world
        );
    }

    public void flush() {
        final State captured = state;
        if (captured == null) {
            return;
        }
        flushOutgoing(captured);
    }
}
