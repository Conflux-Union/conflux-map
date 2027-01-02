package cn.net.rms.confluxmap.core.waypoint.library;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.store.NamespaceAdoption;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import org.apache.logging.log4j.Logger;

/** Private, world/source scoped media. All disk access and decoding run on the supplied IO executor. */
public final class WaypointMediaService implements AutoCloseable {
    public record Key(WorldIdentity world, boolean shared, UUID waypoint) {
        public Key { Objects.requireNonNull(world); Objects.requireNonNull(waypoint); }
        String binding() { return (shared ? "shared/" : "local/") + waypoint; }
    }
    public record Photo(UUID id, String extension, String caption, int width, int height, double rotation) {
        public Photo {
            rotation = PhotoRotation.normalize(rotation);
        }
    }
    public record Pixels(int width, int height, int[] argb) {}
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting()
        .registerTypeAdapter(Photo.class, WaypointJson.readUsing(PhotoData.class, PhotoData::toPhoto))
        .create();
    private static final long MAX_BYTES = 32L * 1024 * 1024;
    private static final long MAX_PIXELS = 40_000_000;
    private static final int MAX_PHOTOS = 64;
    private static final int MAX_CAPTION = 512;
    private static final class Document {
        int schemaVersion = 1;
        Map<String, List<Photo>> bindings = new LinkedHashMap<>();
    }
    private static final class PhotoData {
        UUID id;
        String extension, caption;
        int width, height;
        double rotation;

        Photo toPhoto() {
            return new Photo(id, extension, caption, width, height, rotation);
        }
    }
    private final Path root;
    private final Executor executor;
    private ExecutorService ownedExecutor;
    public WaypointMediaService(Path root) {
        this(root, Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "confluxmap-media"); thread.setDaemon(true); return thread;
        }));
        ownedExecutor = (ExecutorService) executor;
    }
    public WaypointMediaService(Path root, Executor executor) {
        this.root = root.toAbsolutePath().normalize(); this.executor = executor;
    }
    private Path folder(Key key) throws IOException {
        Path result = root.resolve(key.world.serverId()).resolve(key.world.worldId()).normalize();
        if (!result.startsWith(root) || result.equals(root)) throw new IOException("Invalid world media path");
        return result;
    }
    private Path image(Key key, Photo photo, boolean thumbnail) throws IOException {
        if (photo.id == null || !("png".equals(photo.extension) || "jpg".equals(photo.extension)))
            throw new IOException("Invalid media entry");
        return folder(key).resolve(photo.id + (thumbnail ? ".thumb.png" : "." + photo.extension));
    }
    private Document load(Key key) throws IOException {
        Path file = folder(key).resolve("index.json");
        if (!Files.exists(file)) return new Document();
        try {
            var json = GSON.fromJson(Files.readString(file), JsonObject.class);
            if (!json.has("schemaVersion") || !json.get("schemaVersion").isJsonPrimitive()
                || !json.getAsJsonPrimitive("schemaVersion").isNumber()
                || json.get("schemaVersion").getAsBigDecimal().compareTo(java.math.BigDecimal.ONE) != 0)
                throw new IOException("Unsupported media index; original preserved");
            Document doc = GSON.fromJson(json, Document.class);
            if (doc == null || doc.schemaVersion != 1 || doc.bindings == null) throw new IOException("Unsupported media index; original preserved");
            for (List<Photo> photos : doc.bindings.values()) {
                if (photos == null || photos.size() > MAX_PHOTOS) throw new IOException("Invalid media index");
                for (Photo photo : photos) {
                    if (photo == null || photo.width <= 0 || photo.height <= 0 || photo.caption == null)
                        throw new IOException("Invalid photo metadata");
                    image(key, photo, false);
                }
            }
            return doc;
        } catch (RuntimeException e) { throw new IOException("Invalid media index; original preserved", e); }
    }
    private void save(Key key, Document doc) throws IOException {
        Path dir = folder(key); Files.createDirectories(dir);
        Path temp = Files.createTempFile(dir, "index-", ".tmp");
        try {
            Files.writeString(temp, GSON.toJson(doc));
            try { Files.move(temp, dir.resolve("index.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, dir.resolve("index.json"), StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
    @FunctionalInterface private interface IO<T> { T run() throws IOException; }
    private <T> CompletableFuture<T> async(IO<T> task) {
        return CompletableFuture.supplyAsync(() -> { synchronized (this) {
            try { return task.run(); } catch (IOException e) { throw new CompletionException(e); }
        } }, executor);
    }
    public void adoptNamespace(WorldIdentity world, String legacyWorldId, Logger logger) {
        adoptNamespaceAsync(world, legacyWorldId, logger);
    }

    /** Completion-visible variant; ordered on the media executor before a new session binds. */
    public CompletableFuture<Void> adoptNamespaceAsync(WorldIdentity world, String legacyWorldId, Logger logger) {
        if (legacyWorldId == null || legacyWorldId.equals(world.worldId())) {
            return CompletableFuture.completedFuture(null);
        }
        return async(() -> NamespaceAdoption.adopt(
            List.of(new NamespaceAdoption.Store(root, "")), world, legacyWorldId, logger
        )).handle((ignored, error) -> {
            if (error != null) {
                logger.warn("Could not adopt waypoint media for {}", world, error);
            }
            return null;
        });
    }
    /**
     * Merges a source world's waypoint media index and photo/thumbnail files into {@code target},
     * then removes the source world's media directory. Throws {@link IOException} on unreadable
     * indexes or copy failures so callers never lose unmigrated media.
     */
    public static int mergeWorlds(
        final Path mediaRoot,
        final WorldIdentity source,
        final WorldIdentity target
    ) throws IOException {
        final Path normalizedRoot = mediaRoot.toAbsolutePath().normalize();
        final Path sourceDir = normalizedRoot.resolve(source.serverId()).resolve(source.worldId()).normalize();
        final Path targetDir = normalizedRoot.resolve(target.serverId()).resolve(target.worldId()).normalize();
        if (!sourceDir.startsWith(normalizedRoot) || !targetDir.startsWith(normalizedRoot)
            || !Files.isDirectory(sourceDir)) {
            return 0;
        }
        final WaypointMediaService helper = new WaypointMediaService(normalizedRoot, Runnable::run);
        final Key sourceKey = new Key(source, false, new UUID(0, 0));
        final Key targetKey = new Key(target, false, new UUID(0, 0));
        final Document sourceDoc = helper.load(sourceKey);
        final Document targetDoc = helper.load(targetKey);
        if (sourceDoc.bindings.isEmpty()) {
            return 0;
        }
        Files.createDirectories(targetDir);
        int migrated = 0;
        for (final Map.Entry<String, List<Photo>> entry : sourceDoc.bindings.entrySet()) {
            final List<Photo> targetList = new ArrayList<>(
                targetDoc.bindings.getOrDefault(entry.getKey(), List.of())
            );
            final Set<UUID> existingIds = new HashSet<>();
            for (final Photo existing : targetList) {
                existingIds.add(existing.id());
            }
            for (final Photo photo : entry.getValue()) {
                if (existingIds.contains(photo.id()) || targetList.size() >= MAX_PHOTOS) {
                    continue;
                }
                final Path srcImage = helper.image(sourceKey, photo, false);
                final Path dstImage = helper.image(targetKey, photo, false);
                if (Files.isRegularFile(srcImage) && !Files.exists(dstImage)) {
                    Files.copy(srcImage, dstImage);
                }
                final Path srcThumb = helper.image(sourceKey, photo, true);
                final Path dstThumb = helper.image(targetKey, photo, true);
                if (Files.isRegularFile(srcThumb) && !Files.exists(dstThumb)) {
                    Files.copy(srcThumb, dstThumb);
                }
                targetList.add(photo);
                existingIds.add(photo.id());
                migrated++;
            }
            targetDoc.bindings.put(entry.getKey(), targetList);
        }
        helper.save(targetKey, targetDoc);
        return migrated;
    }

    public CompletableFuture<List<Photo>> list(Key key) {
        return async(() -> List.copyOf(load(key).bindings.getOrDefault(key.binding(), List.of())));
    }
    public CompletableFuture<Map<Key, Photo>> firstPhotos(WorldIdentity world) {
        return async(() -> {
            Document document = load(new Key(world, false, new UUID(0, 0)));
            Map<Key, Photo> photos = new HashMap<>();
            for (var binding : document.bindings.entrySet()) {
                final String name = binding.getKey();
                if (binding.getValue().isEmpty() || !(name.startsWith("local/") || name.startsWith("shared/"))) continue;
                final int separator = name.indexOf('/');
                final String id = name.substring(separator + 1);
                if (id.length() != 36) continue;
                final UUID waypoint;
                try { waypoint = UUID.fromString(id); }
                catch (IllegalArgumentException invalidBinding) { continue; }
                photos.put(new Key(world, name.startsWith("shared/"), waypoint), binding.getValue().get(0));
            }
            return Map.copyOf(photos);
        });
    }

    public CompletableFuture<Photo> add(Key key, Path external) {
        return async(() -> {
            Document doc = load(key);
            List<Photo> photos = new ArrayList<>(doc.bindings.getOrDefault(key.binding(), List.of()));
            if (photos.size() >= MAX_PHOTOS) throw new IOException("Each waypoint supports at most " + MAX_PHOTOS + " photos");
            if (Files.size(external) > MAX_BYTES) throw new IOException("Image exceeds 32 MiB");
            // Copy first: header validation and decode must operate on the same immutable input.
            Files.createDirectories(folder(key));
            Path staged = Files.createTempFile(folder(key), "import-", ".tmp");
            Path original = null, thumb = null;
            boolean committed = false;
            try {
                try (var in = Files.newInputStream(external); var out = Files.newOutputStream(staged)) {
                    byte[] buffer = new byte[8192]; long total = 0; int read;
                    while ((read = in.read(buffer)) != -1) {
                        total += read; if (total > MAX_BYTES) throw new IOException("Image exceeds 32 MiB");
                        out.write(buffer, 0, read);
                    }
                }
                BufferedImage decoded; String extension;
                int width, height;
                try (ImageInputStream stream = ImageIO.createImageInputStream(staged.toFile())) {
                    Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
                    if (!readers.hasNext()) throw new IOException("Only PNG and JPEG images are supported");
                    ImageReader reader = readers.next();
                    try {
                        String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                        if (!(format.equals("png") || format.equals("jpeg") || format.equals("jpg"))) throw new IOException("Only PNG and JPEG images are supported");
                        extension = format.equals("png") ? "png" : "jpg";
                        reader.setInput(stream, true, true);
                        width = reader.getWidth(0);
                        height = reader.getHeight(0);
                        decoded = decodePreview(reader, width, height, 256);
                    } finally { reader.dispose(); }
                }
                Photo photo = new Photo(UUID.randomUUID(), extension, "", width, height, 0);
                original = image(key, photo, false); thumb = image(key, photo, true);
                Files.move(staged, original);
                ImageIO.write(decoded, "png", thumb.toFile());
                photos.add(photo); doc.bindings.put(key.binding(), photos); save(key, doc);
                committed = true; return photo;
            } finally {
                Files.deleteIfExists(staged);
                if (!committed) { if (original != null) Files.deleteIfExists(original); if (thumb != null) Files.deleteIfExists(thumb); }
            }
        });
    }
    private static void validateSize(int width, int height) throws IOException {
        if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) throw new IOException("Image exceeds 40 million pixels");
    }
    private static BufferedImage decodePreview(ImageReader reader, int width, int height, int limit) throws IOException {
        validateSize(width, height);
        int longest = Math.max(width, height);
        int stride = 1 + (longest - 1) / limit;
        var parameters = reader.getDefaultReadParam();
        parameters.setSourceSubsampling(stride, stride, 0, 0);
        BufferedImage input = reader.read(0, parameters);
        double scale = Math.min(1, (double) limit / longest);
        int outputWidth = Math.max(1, (int) (width * scale));
        int outputHeight = Math.max(1, (int) (height * scale));
        if (input.getWidth() == outputWidth && input.getHeight() == outputHeight) return input;
        BufferedImage result = new BufferedImage(outputWidth, outputHeight, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = result.createGraphics();
        try { graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR); graphics.drawImage(input, 0, 0, result.getWidth(), result.getHeight(), null); }
        finally { graphics.dispose(); }
        return result;
    }
    /** Encodes the saved photo for publication without changing its original file. */
    public CompletableFuture<byte[]> webCopy(Key key, UUID id) {
        return async(() -> {
            Photo photo = load(key).bindings.getOrDefault(key.binding(), List.of()).stream()
                .filter(candidate -> candidate.id.equals(id)).findFirst()
                .orElseThrow(() -> new IOException("Photo no longer exists"));
            try (var input = ImageIO.createImageInputStream(image(key, photo, false).toFile())) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) throw new IOException("Unsupported photo");
                var reader = readers.next();
                try {
                    reader.setInput(input, false, true);
                    for (int limit = 1280; limit >= 160; limit /= 2) {
                        var scaled = decodePreview(reader, photo.width(), photo.height(), limit);
                        var bytes = new java.io.ByteArrayOutputStream();
                        ImageIO.write(rotatedForWeb(scaled, photo.rotation()), "png", bytes);
                        if (bytes.size() <= 2 * 1024 * 1024) return bytes.toByteArray();
                    }
                    throw new IOException("Could not fit the web photo upload");
                } finally {
                    reader.dispose();
                }
            }
        });
    }

    private static BufferedImage rotatedForWeb(BufferedImage source, double degrees) {
        if (degrees == 0) return source;
        final double radians = Math.toRadians(degrees);
        final int width = (int) Math.ceil(
            Math.abs(source.getWidth() * Math.cos(radians)) + Math.abs(source.getHeight() * Math.sin(radians))
        );
        final int height = (int) Math.ceil(
            Math.abs(source.getWidth() * Math.sin(radians)) + Math.abs(source.getHeight() * Math.cos(radians))
        );
        final BufferedImage result = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D graphics = result.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.translate(width / 2.0, height / 2.0);
            graphics.rotate(radians);
            graphics.translate(-source.getWidth() / 2.0, -source.getHeight() / 2.0);
            graphics.drawImage(source, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return result;
    }

    public CompletableFuture<Pixels> pixels(Key key, UUID id, boolean thumbnail) {
        return async(() -> {
            Photo photo = load(key).bindings.getOrDefault(key.binding(), List.of()).stream().filter(p -> p.id.equals(id)).findFirst().orElseThrow(() -> new IOException("Photo no longer exists"));
            return decodePixels(image(key, photo, thumbnail), thumbnail);
        });
    }

    public CompletableFuture<Pixels> waypointThumbnail(Key key, Photo photo) {
        return async(() -> decodePixels(image(key, photo, true), true));
    }

    public CompletableFuture<Pixels> screenshotPixels(Path file, boolean thumbnail) {
        return async(() -> decodePixels(file, thumbnail));
    }

    private static Pixels decodePixels(Path file, boolean thumbnail) throws IOException {
        if (Files.size(file) > MAX_BYTES) throw new IOException("Image exceeds 32 MiB");
        BufferedImage input;
        try (ImageInputStream stream = ImageIO.createImageInputStream(file.toFile())) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException("Invalid image");
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                input = decodePreview(reader, reader.getWidth(0), reader.getHeight(0), thumbnail ? 256 : 2048);
            }
            finally { reader.dispose(); }
        }
        return new Pixels(input.getWidth(), input.getHeight(), input.getRGB(0, 0, input.getWidth(), input.getHeight(), null, 0, input.getWidth()));
    }
    public CompletableFuture<Photo> saveRotation(Key key, UUID id, double rotation) {
        return async(() -> {
            Document doc = load(key);
            List<Photo> photos = new ArrayList<>(doc.bindings.getOrDefault(key.binding(), List.of()));
            int index = findPhoto(photos, id);
            Photo old = photos.get(index);
            Photo rotated = new Photo(old.id, old.extension, old.caption, old.width, old.height, rotation);
            photos.set(index, rotated);
            doc.bindings.put(key.binding(), photos);
            save(key, doc);
            return rotated;
        });
    }

    private static int findPhoto(List<Photo> photos, UUID id) throws IOException {
        for (int i = 0; i < photos.size(); i++) {
            if (photos.get(i).id.equals(id)) return i;
        }
        throw new IOException("Photo no longer exists");
    }

    /** Reorder/caption changes preserve all other photos. Deletion only unlinks private owned copies. */
    public CompletableFuture<Void> edit(Key key, UUID id, String caption, int move, boolean remove) {
        return async(() -> {
            Document doc = load(key); List<Photo> photos = new ArrayList<>(doc.bindings.getOrDefault(key.binding(), List.of()));
            int index = findPhoto(photos, id);
            Photo old = photos.get(index);
            if (remove) photos.remove(index);
            else {
                if (caption == null || caption.length() > MAX_CAPTION) throw new IOException("Caption exceeds 512 characters");
                photos.set(index, new Photo(old.id, old.extension, caption, old.width, old.height, old.rotation));
                int target = Math.max(0, Math.min(photos.size() - 1, index + Integer.signum(move)));
                Collections.swap(photos, index, target);
            }
            doc.bindings.put(key.binding(), photos); save(key, doc);
            // Keep removed owned files as recoverable orphans; never touch the selected external file.
            return null;
        });
    }
    @Override public void close() { if (ownedExecutor != null) ownedExecutor.shutdown(); }
}
