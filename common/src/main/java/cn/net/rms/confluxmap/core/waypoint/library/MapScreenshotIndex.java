package cn.net.rms.confluxmap.core.waypoint.library;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import org.apache.logging.log4j.Logger;

/** Separate local records for vanilla screenshots. Only references to original PNGs are stored. */
public final class MapScreenshotIndex {
    public record Scope(String server, String world, String dimension) {
        public static Scope of(WorldIdentity world, DimensionId dimension) {
            return new Scope(world.serverId(), world.worldId(), dimension.toString());
        }
    }
    public record Location(Scope scope, double x, double y, double z) {
        public Location {
            Objects.requireNonNull(scope);
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                throw new IllegalArgumentException("Invalid screenshot location");
            }
        }
    }
    public record Shot(Location location, String file, long capturedAt, double rotation) {
        public Shot(Location location, String file, long capturedAt) {
            this(location, file, capturedAt, 0);
        }

        public Shot {
            rotation = PhotoRotation.normalize(rotation);
            Objects.requireNonNull(location);
            if (file == null || !file.toLowerCase(Locale.ROOT).endsWith(".png")
                || file.contains("/") || file.contains("\\") || file.contains(":")) {
                throw new IllegalArgumentException("Invalid screenshot filename");
            }
        }
    }
    private static final class Document {
        int version;
        List<Shot> shots;

        Document(int version, List<Shot> shots) {
            this.version = version;
            this.shots = shots;
        }
    }
    private static final class ScopeData {
        String server, world, dimension;

        Scope toScope() {
            return new Scope(server, world, dimension);
        }
    }
    private static final class LocationData {
        Scope scope;
        double x, y, z;

        Location toLocation() {
            return new Location(scope, x, y, z);
        }
    }
    private static final class ShotData {
        Location location;
        String file;
        long capturedAt;
        double rotation;

        Shot toShot() {
            return new Shot(location, file, capturedAt, rotation);
        }
    }
    private static final Gson GSON = new GsonBuilder()
        .registerTypeAdapter(Scope.class, WaypointJson.readUsing(ScopeData.class, ScopeData::toScope))
        .registerTypeAdapter(Location.class, WaypointJson.readUsing(LocationData.class, LocationData::toLocation))
        .registerTypeAdapter(Shot.class, WaypointJson.readUsing(ShotData.class, ShotData::toShot))
        .create();
    private final Path index;
    private final Path screenshots;
    private final Executor io;
    private final Logger logger;
    private volatile Map<Scope, List<Shot>> byScope = Map.of();
    private List<Shot> all = List.of();
    private boolean writable = true;

    /** The executor serializes initial load and subsequent saves. */
    public MapScreenshotIndex(Path index, Path screenshots, Executor io, Logger logger) {
        this.index = index;
        this.screenshots = screenshots.toAbsolutePath().normalize();
        this.io = io;
        this.logger = logger;
        io.execute(this::load);
    }

    public List<Shot> list(Scope scope) { return byScope.getOrDefault(scope, List.of()); }
    public Path file(Shot shot) { return screenshots.resolve(shot.file()); }

    /** Moves the old world scope once, preserving a destination that already has its own history. */
    public void adoptNamespace(WorldIdentity world, String legacyWorldId) {
        adoptNamespaceAsync(world, legacyWorldId);
    }

    /** Completion-visible variant so a new session is not bound before the move finishes. */
    public CompletableFuture<Void> adoptNamespaceAsync(WorldIdentity world, String legacyWorldId) {
        if (legacyWorldId == null || legacyWorldId.equals(world.worldId())) {
            return CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> done = new CompletableFuture<>();
        io.execute(() -> {
            try {
                if (writable && all.stream().noneMatch(shot -> matchesWorld(shot, world.serverId(), world.worldId()))) {
                    final List<Shot> next = new ArrayList<>(all.size());
                    boolean moved = false;
                    for (Shot shot : all) {
                        if (matchesWorld(shot, world.serverId(), legacyWorldId)) {
                            final Location old = shot.location();
                            final Scope scope = new Scope(world.serverId(), world.worldId(), old.scope().dimension());
                            next.add(new Shot(new Location(scope, old.x(), old.y(), old.z()), shot.file(), shot.capturedAt(), shot.rotation()));
                            moved = true;
                        } else {
                            next.add(shot);
                        }
                    }
                    if (moved) {
                        try { write(next); }
                        catch (IOException error) { logger.warn("Could not adopt screenshot locations for {}", world, error); }
                    }
                }
            } finally {
                done.complete(null);
            }
        });
        return done;
    }

    /** Rewrites all screenshots recorded under {@code source} onto {@code target} in memory and on disk. */
    public CompletableFuture<Void> mergeWorldAsync(final WorldIdentity source, final WorldIdentity target) {
        if (source.equals(target)) {
            return CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<Void> done = new CompletableFuture<>();
        try {
            io.execute(() -> {
                try {
                    if (!writable) {
                        done.completeExceptionally(new IOException("Screenshot index is read-only: " + index));
                        return;
                    }
                    final List<Shot> next = new ArrayList<>(all.size());
                    boolean moved = false;
                    for (final Shot shot : all) {
                        if (matchesWorld(shot, source.serverId(), source.worldId())) {
                            final Location old = shot.location();
                            final Scope scope = new Scope(
                                target.serverId(), target.worldId(), old.scope().dimension()
                            );
                            next.add(new Shot(
                                new Location(scope, old.x(), old.y(), old.z()),
                                shot.file(), shot.capturedAt(), shot.rotation()
                            ));
                            moved = true;
                        } else {
                            next.add(shot);
                        }
                    }
                    if (moved) {
                        write(next);
                    }
                    done.complete(null);
                } catch (final IOException | RuntimeException error) {
                    logger.warn("Could not merge screenshot locations from {} to {}", source, target, error);
                    done.completeExceptionally(error);
                }
            });
        } catch (final RuntimeException error) {
            done.completeExceptionally(error);
        }
        return done;
    }

    /** File-only fallback used when no live {@link MapScreenshotIndex} instance is attached. */
    public static int mergeWorldFiles(
        final Path indexFile,
        final WorldIdentity source,
        final WorldIdentity target
    ) throws IOException {
        if (source.equals(target) || !Files.isRegularFile(indexFile)) {
            return 0;
        }
        final Document doc;
        try {
            doc = GSON.fromJson(Files.readString(indexFile), Document.class);
            if (doc == null || doc.version != 1 || doc.shots == null) {
                throw new IOException("Unsupported screenshot index: " + indexFile);
            }
        } catch (final RuntimeException e) {
            throw new IOException("Invalid screenshot index: " + indexFile, e);
        }
        final List<Shot> next = new ArrayList<>(doc.shots.size());
        int moved = 0;
        for (final Shot shot : doc.shots) {
            if (shot != null && matchesWorld(shot, source.serverId(), source.worldId())) {
                final Location old = shot.location();
                final Scope scope = new Scope(target.serverId(), target.worldId(), old.scope().dimension());
                next.add(new Shot(
                    new Location(scope, old.x(), old.y(), old.z()),
                    shot.file(), shot.capturedAt(), shot.rotation()
                ));
                moved++;
            } else if (shot != null) {
                next.add(shot);
            }
        }
        if (moved > 0) {
            final Path parent = indexFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            final Path temp = Files.createTempFile(parent, "map-screenshots-", ".tmp");
            try {
                Files.writeString(temp, GSON.toJson(new Document(1, next)));
                try {
                    Files.move(temp, indexFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (final AtomicMoveNotSupportedException e) {
                    Files.move(temp, indexFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return moved;
    }

    private static boolean matchesWorld(Shot shot, String server, String world) {
        final Scope scope = shot.location().scope();
        return server.equals(scope.server()) && world.equals(scope.world());
    }

    public void save(Location location, Path screenshot, long capturedAt) {
        Path path = screenshot.toAbsolutePath().normalize();
        if (!screenshots.equals(path.getParent()) || !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png")) return;
        Shot shot = new Shot(location, path.getFileName().toString(), capturedAt);
        io.execute(() -> {
            if (!writable || !Files.isRegularFile(path)) return;
            List<Shot> next = new ArrayList<>(all);
            next.removeIf(previous -> previous.file().equals(shot.file()));
            next.add(0, shot);
            next.sort(Comparator.comparingLong(Shot::capturedAt).reversed());
            try { write(next); }
            catch (IOException error) { logger.warn("Could not save screenshot locations", error); }
        });
    }

    public CompletableFuture<Shot> saveRotation(Shot shot, double rotation) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (!writable) throw new IOException("Screenshot index is read-only");
                List<Shot> next = new ArrayList<>(all);
                for (int i = 0; i < next.size(); i++) {
                    Shot current = next.get(i);
                    if (current.file().equals(shot.file()) && current.capturedAt() == shot.capturedAt()
                        && current.location().equals(shot.location())) {
                        Shot rotated = new Shot(current.location(), current.file(), current.capturedAt(), rotation);
                        next.set(i, rotated);
                        write(next);
                        return rotated;
                    }
                }
                throw new IOException("Screenshot no longer exists");
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        }, io);
    }

    private void write(List<Shot> next) throws IOException {
        Files.createDirectories(index.getParent());
        Path temporary = Files.createTempFile(index.getParent(), "screenshots-", ".tmp");
        try {
            Files.writeString(temporary, GSON.toJson(new Document(1, next)));
            try { Files.move(temporary, index, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException error) { Files.move(temporary, index, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
        publish(next);
    }

    private void load() {
        if (!Files.exists(index)) return;
        try {
            Document document = GSON.fromJson(Files.readString(index), Document.class);
            if (document == null || document.version != 1 || document.shots == null) {
                throw new IOException("Unsupported screenshot location index");
            }
            publish(document.shots.stream()
                .filter(shot -> Files.isRegularFile(file(shot)))
                .sorted(Comparator.comparingLong(Shot::capturedAt).reversed()).toList());
        } catch (IOException | RuntimeException error) {
            writable = false;
            logger.warn("Screenshot location index preserved read-only: {}", index, error);
        }
    }

    private void publish(List<Shot> shots) {
        Map<Scope, List<Shot>> grouped = new HashMap<>();
        for (Shot shot : shots) grouped.computeIfAbsent(shot.location().scope(), ignored -> new ArrayList<>()).add(shot);
        grouped.replaceAll((scope, entries) -> List.copyOf(entries));
        all = List.copyOf(shots);
        byScope = Map.copyOf(grouped);
    }
}
