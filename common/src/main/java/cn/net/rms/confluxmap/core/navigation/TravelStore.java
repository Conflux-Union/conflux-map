package cn.net.rms.confluxmap.core.navigation;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.util.AtomicFiles;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.apache.logging.log4j.Logger;

/** Main-thread mutations, immutable snapshots queued on the single IO executor. */
public final class TravelStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private final Path root;
    private final Executor io;
    private final Logger logger;
    private WorldIdentity world = WorldIdentity.NONE;
    private Path file;
    private TravelNetwork network = TravelNetwork.EMPTY;
    private CompletableFuture<Void> pending = CompletableFuture.completedFuture(null);
    private volatile boolean writeFailed;
    private volatile boolean writeFailureAlertPending;

    /**
     * @param io executor for snapshot writes; it must run accepted tasks in submission order
     *           (the production single-thread FIFO {@code MapExecutors.io()} does)
     */
    public TravelStore(final Path root, final Executor io, final Logger logger) {
        this.root = root;
        this.io = io;
        this.logger = logger;
    }

    public TravelNetwork network() {
        return network;
    }

    public boolean writable() {
        return file != null;
    }

    public boolean consumeWriteFailure() {
        if (!writeFailed) return false;
        writeFailed = false;
        return true;
    }

    public boolean consumeWriteFailureAlert() {
        if (!writeFailureAlertPending) return false;
        writeFailureAlertPending = false;
        return true;
    }

    public void onSessionChanged(final SessionGuard.Session session) {
        if (world.equals(session.world())) {
            return;
        }
        awaitPending();
        world = session.world();
        network = TravelNetwork.EMPTY;
        file = null;
        writeFailed = false;
        writeFailureAlertPending = false;
        if (session.active()) {
            final Path path = WorldStorageMigration.file(root, world, ".json", logger);
            try {
                if (!Files.notExists(path)) {
                    network = decode(GSON.fromJson(Files.readString(path), JsonObject.class));
                }
                file = path;
            } catch (final IOException | RuntimeException fault) {
                logger.warn("Preserving unreadable travel network {} as read-only", path, fault);
            }
        }
    }

    private void awaitPending() {
        try {
            pending.join();
        } catch (final RuntimeException fault) {
            logger.warn("Pending travel network save ended with an error", fault);
        }
    }

    /** A stale editor cannot overwrite a newer portal pairing or a different world's data. */
    public boolean update(final WorldIdentity owner, final TravelNetwork expected, final TravelNetwork next) {
        if (!writable() || !world.equals(owner) || network != expected) {
            return false;
        }
        final Path target = file;
        final String content = GSON.toJson(encode(next));
        final CompletableFuture<Void> save = new CompletableFuture<>();
        try {
            io.execute(() -> {
                try {
                    if (!AtomicFiles.writeStringAtomicChecked(
                        target, content, logger, "Failed to save travel network {}"
                    )) {
                        writeFailed = true;
                        writeFailureAlertPending = true;
                    }
                } catch (final RuntimeException fault) {
                    logger.warn("Failed to save travel network {}", target, fault);
                    writeFailed = true;
                    writeFailureAlertPending = true;
                } finally {
                    save.complete(null);
                }
            });
        } catch (final RuntimeException rejected) {
            writeFailed = true;
            writeFailureAlertPending = true;
            logger.warn("Failed to queue travel network save {}", target, rejected);
            return false;
        }
        network = next;
        pending = save;
        return true;
    }

    /**
     * Merges a source profile's travel network into {@code targetFile}, keeping existing target
     * nodes and pairings on id conflict. Throws {@link IOException} if either file cannot be
     * parsed or saved so callers never delete unmigrated user data.
     */
    public static int mergeFiles(
        final Path sourceFile,
        final Path targetFile,
        final Logger logger
    ) throws IOException {
        if (!Files.isRegularFile(sourceFile)) {
            return 0;
        }
        final TravelNetwork source;
        try {
            final JsonObject json = GSON.fromJson(Files.readString(sourceFile), JsonObject.class);
            if (json == null) {
                throw new IllegalArgumentException("Empty travel network document");
            }
            source = decode(json);
        } catch (final RuntimeException e) {
            throw new IOException("source travel network file is unreadable: " + sourceFile, e);
        }
        final TravelNetwork target;
        if (Files.isRegularFile(targetFile)) {
            try {
                final JsonObject json = GSON.fromJson(Files.readString(targetFile), JsonObject.class);
                if (json == null) {
                    throw new IllegalArgumentException("Empty travel network document");
                }
                target = decode(json);
            } catch (final RuntimeException e) {
                throw new IOException("target travel network file is unreadable: " + targetFile, e);
            }
        } else {
            target = TravelNetwork.EMPTY;
        }
        final Map<UUID, TravelNode> nodes = new LinkedHashMap<>(target.nodes());
        final Map<UUID, UUID> pairs = new LinkedHashMap<>();
        for (final TravelNode node : target.nodes().values()) {
            final TravelNode partner = target.partner(node.id());
            if (partner != null) {
                pairs.put(node.id(), partner.id());
            }
        }
        int migrated = 0;
        for (final TravelNode node : source.nodes().values()) {
            if (nodes.putIfAbsent(node.id(), node) == null) {
                migrated++;
            }
        }
        for (final TravelNode node : source.nodes().values()) {
            final TravelNode partner = source.partner(node.id());
            if (partner != null
                && nodes.containsKey(node.id())
                && nodes.containsKey(partner.id())
                && !pairs.containsKey(node.id())
                && !pairs.containsKey(partner.id())) {
                pairs.put(node.id(), partner.id());
                pairs.put(partner.id(), node.id());
            }
        }
        final TravelNetwork merged = new TravelNetwork(nodes, pairs);
        if (!AtomicFiles.writeStringAtomicChecked(
            targetFile, GSON.toJson(encode(merged)), logger, "Failed to save travel network {}"
        )) {
            throw new IOException("could not write merged travel network file " + targetFile);
        }
        return migrated;
    }

    private static JsonObject encode(final TravelNetwork network) {
        final JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", 1);
        final JsonArray nodes = new JsonArray();
        for (final TravelNode node : network.nodes().values()) {
            final JsonObject entry = new JsonObject();
            entry.addProperty("id", node.id().toString());
            entry.addProperty("name", node.name());
            entry.addProperty("kind", node.kind().name());
            entry.addProperty("dimension", node.dimension().toString());
            entry.addProperty("x", node.x());
            entry.addProperty("y", node.y());
            entry.addProperty("z", node.z());
            final TravelNode partner = network.partner(node.id());
            if (partner != null) {
                entry.addProperty("partner", partner.id().toString());
            }
            nodes.add(entry);
        }
        root.add("nodes", nodes);
        return root;
    }

    private static TravelNetwork decode(final JsonObject root) {
        if (root.get("schemaVersion").getAsInt() != 1) {
            throw new IllegalArgumentException("Unknown travel network schema");
        }
        final Map<UUID, TravelNode> nodes = new LinkedHashMap<>();
        final Map<UUID, UUID> pairs = new LinkedHashMap<>();
        for (final JsonElement element : root.getAsJsonArray("nodes")) {
            final JsonObject entry = element.getAsJsonObject();
            final UUID id = UUID.fromString(entry.get("id").getAsString());
            final TravelNode node = new TravelNode(id, entry.get("name").getAsString(),
                TravelNode.Kind.valueOf(entry.get("kind").getAsString()),
                DimensionId.parse(entry.get("dimension").getAsString()),
                entry.get("x").getAsInt(), entry.get("y").getAsInt(), entry.get("z").getAsInt());
            if (nodes.put(id, node) != null) {
                throw new IllegalArgumentException("Duplicate travel node");
            }
            if (entry.has("partner")) {
                pairs.put(id, UUID.fromString(entry.get("partner").getAsString()));
            }
        }
        return new TravelNetwork(nodes, pairs);
    }
}
