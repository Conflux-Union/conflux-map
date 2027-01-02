package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.core.net.ProtoException;
import cn.net.rms.confluxmap.core.net.SummaryCodec;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Map;

/** Persistent region-summary cache; corrupt entries are quarantined and treated as cold. */
public final class SummaryDiskCache {
    private static final int LOCK_STRIPES = 64;

    private final Path root;
    private final Object[] pathLocks = new Object[LOCK_STRIPES];

    public SummaryDiskCache(final Path worldFolder) {
        this.root = worldFolder.resolve("confluxmap").resolve("summary");
        for (int i = 0; i < pathLocks.length; i++) {
            pathLocks[i] = new Object();
        }
    }

    Object lockFor(final Path path) {
        return pathLocks[(path.toAbsolutePath().normalize().hashCode() & 0x7fffffff) % pathLocks.length];
    }

    public SummaryCodec.Region load(final String dimension, final int regionX, final int regionZ) {
        final Path path = pathFor(dimension, regionX, regionZ);
        synchronized (lockFor(path)) {
            if (!Files.isRegularFile(path)) {
                return null;
            }
            try {
                final SummaryCodec.Region region = SummaryCodec.decode(Files.readAllBytes(path));
                if (region.rx() != regionX || region.rz() != regionZ) {
                    throw new ProtoException("summary coordinates do not match file name");
                }
                return region;
            } catch (IOException | ProtoException e) {
                quarantine(path);
                return null;
            }
        }
    }

    /** Loads a full or partial summary only when it describes the current region file version. */
    public SummaryCodec.Region loadCurrent(
        final String dimension,
        final int regionX,
        final int regionZ,
        final long sourceMcaMtimeMs
    ) {
        if (sourceMcaMtimeMs <= 0L) {
            return null;
        }
        final SummaryCodec.Region region = load(dimension, regionX, regionZ);
        return region != null && absoluteMtime(region.sourceMcaMtimeMs()) == sourceMcaMtimeMs
            ? region
            : null;
    }

    /**
     * Loads only the centered columns consumed by the requested LOD when the cache still matches
     * the source region. This avoids materializing every fine column for a coarse tile.
     */
    public SummaryCodec.SampledRegion loadCurrentSampled(
        final String dimension,
        final int regionX,
        final int regionZ,
        final long sourceMcaMtimeMs,
        final int lod
    ) {
        if (sourceMcaMtimeMs <= 0L) {
            return null;
        }
        if (lod < 0 || lod > 4) {
            throw new IllegalArgumentException("unsupported summary LOD " + lod);
        }
        final Path path = pathFor(dimension, regionX, regionZ);
        synchronized (lockFor(path)) {
            if (!Files.isRegularFile(path)) {
                return null;
            }
            try (InputStream in = new BufferedInputStream(Files.newInputStream(path))) {
                final SummaryCodec.SampledRegion region = SummaryCodec.decodeSampled(in, 1 << lod);
                if (region.rx() != regionX || region.rz() != regionZ) {
                    throw new ProtoException("summary coordinates do not match file name");
                }
                return absoluteMtime(region.sourceMcaMtimeMs()) == sourceMcaMtimeMs ? region : null;
            } catch (IOException | ProtoException e) {
                quarantine(path);
                return null;
            }
        }
    }

    /**
     * Loads a current sampled summary only when every chunk slot has been resolved from Anvil.
     * Callers that treat empty slots as authoritative {@code generated=false} must use this form;
     * a partial live summary requires an Anvil fallback for its unresolved slots.
     */
    public SummaryCodec.SampledRegion loadCurrentCompleteSampled(
        final String dimension,
        final int regionX,
        final int regionZ,
        final long sourceMcaMtimeMs,
        final int lod
    ) {
        final SummaryCodec.SampledRegion region = loadCurrentSampled(
            dimension, regionX, regionZ, sourceMcaMtimeMs, lod
        );
        return region != null && region.sourceMcaMtimeMs() > 0L ? region : null;
    }

    public void save(final String dimension, final SummaryCodec.Region region) throws IOException {
        final Path path = pathFor(dimension, region.rx(), region.rz());
        synchronized (lockFor(path)) {
            Files.createDirectories(path.getParent());
            final Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.write(tmp, SummaryCodec.encode(region));
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /**
     * Persists one live chunk without pretending the other 255 slots were checked.
     *
     * <p>A negative source mtime marks a partial region. Slots from a previous snapshot are kept
     * only while they describe the same underlying {@code .mca} file version; a changed mtime
     * conservatively drops them. {@link RegionSummaryService} fills empty partial slots from NBT.
     */
    public void saveLiveChunk(
        final String dimension,
        final int chunkX,
        final int chunkZ,
        final long sourceMcaMtimeMs,
        final SummaryCodec.Chunk chunk
    ) throws IOException {
        if (chunk == null) {
            return;
        }
        final int regionX = Math.floorDiv(chunkX, 16);
        final int regionZ = Math.floorDiv(chunkZ, 16);
        final int localX = Math.floorMod(chunkX, 16);
        final int localZ = Math.floorMod(chunkZ, 16);
        saveLiveChunks(
            dimension,
            regionX,
            regionZ,
            sourceMcaMtimeMs,
            Map.of(localZ * 16 + localX, chunk)
        );
    }

    /** Atomically merges several live chunk slots belonging to one level-0 region. */
    public void saveLiveChunks(
        final String dimension,
        final int regionX,
        final int regionZ,
        final long sourceMcaMtimeMs,
        final Map<Integer, SummaryCodec.Chunk> updates
    ) throws IOException {
        if (sourceMcaMtimeMs <= 0L || updates == null || updates.isEmpty()) {
            return;
        }
        final Path path = pathFor(dimension, regionX, regionZ);
        synchronized (lockFor(path)) {
            final SummaryCodec.Region existing = load(dimension, regionX, regionZ);
            final SummaryCodec.Chunk[] chunks = new SummaryCodec.Chunk[SummaryCodec.CHUNKS];
            final long existingMtime = existing == null ? 0L : absoluteMtime(existing.sourceMcaMtimeMs());
            if (existing != null && existingMtime == sourceMcaMtimeMs) {
                System.arraycopy(existing.chunks(), 0, chunks, 0, chunks.length);
            } else {
                Arrays.fill(chunks, SummaryCodec.Chunk.empty());
            }
            for (final Map.Entry<Integer, SummaryCodec.Chunk> update : updates.entrySet()) {
                final int index = update.getKey();
                final SummaryCodec.Chunk chunk = update.getValue();
                if (index >= 0 && index < chunks.length && chunk != null && chunk.generated()) {
                    chunks[index] = chunk;
                }
            }
            save(dimension, new SummaryCodec.Region(regionX, regionZ, -sourceMcaMtimeMs, chunks));
        }
    }

    /**
     * Persists a complete or partial region summary under its per-path lock only when
     * {@code stillCurrent} confirms the source {@code .mca} timestamp has not moved. Both complete
     * and partial saves preserve any strictly newer live chunk already persisted for the same
     * timestamp, and a partial save never downgrades an already-complete region back to partial.
     */
    public boolean saveIfCurrent(
        final String dimension,
        final int regionX,
        final int regionZ,
        final long sourceMcaMtimeMs,
        final boolean complete,
        final SummaryCodec.Chunk[] chunks,
        final Map<Integer, SummaryCodec.Chunk> updates,
        final java.util.function.BooleanSupplier stillCurrent
    ) throws IOException {
        if (sourceMcaMtimeMs <= 0L) {
            return false;
        }
        final Path path = pathFor(dimension, regionX, regionZ);
        synchronized (lockFor(path)) {
            if (!stillCurrent.getAsBoolean()) {
                return false;
            }
            final SummaryCodec.Region existing = load(dimension, regionX, regionZ);
            final boolean sameMtime = existing != null
                && absoluteMtime(existing.sourceMcaMtimeMs()) == sourceMcaMtimeMs;
            if (complete) {
                final SummaryCodec.Chunk[] merged = chunks.clone();
                if (sameMtime) {
                    for (int i = 0; i < merged.length; i++) {
                        final SummaryCodec.Chunk prev = existing.chunks()[i];
                        if (prev.generated() && (!merged[i].generated() || prev.revision() > merged[i].revision())) {
                            merged[i] = prev;
                        }
                    }
                }
                save(dimension, new SummaryCodec.Region(regionX, regionZ, sourceMcaMtimeMs, merged));
            } else if (updates != null && !updates.isEmpty()) {
                final SummaryCodec.Chunk[] merged = new SummaryCodec.Chunk[SummaryCodec.CHUNKS];
                if (sameMtime) {
                    System.arraycopy(existing.chunks(), 0, merged, 0, merged.length);
                } else {
                    Arrays.fill(merged, SummaryCodec.Chunk.empty());
                }
                for (final Map.Entry<Integer, SummaryCodec.Chunk> update : updates.entrySet()) {
                    final int index = update.getKey();
                    final SummaryCodec.Chunk chunk = update.getValue();
                    if (index >= 0 && index < merged.length && chunk != null && chunk.generated()
                        && (!merged[index].generated() || chunk.revision() >= merged[index].revision())) {
                        merged[index] = chunk;
                    }
                }
                final long mtime = sameMtime && existing.sourceMcaMtimeMs() > 0L
                    ? sourceMcaMtimeMs
                    : -sourceMcaMtimeMs;
                save(dimension, new SummaryCodec.Region(regionX, regionZ, mtime, merged));
            }
            return true;
        }
    }

    private static long absoluteMtime(final long value) {
        return value == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(value);
    }

    Path directory(final String dimension) {
        return root.resolve(sanitize(dimension));
    }

    Path pathFor(final String dimension, final int x, final int z) {
        return directory(dimension).resolve("r." + x + "." + z + ".cfs");
    }

    private static String sanitize(final String value) {
        final String safe = value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.startsWith(".") ? "_" + safe.replaceFirst("^\\.+", "") : safe;
    }

    private static void quarantine(final Path path) {
        try {
            Files.move(path, path.resolveSibling(path.getFileName() + ".bad"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // Cache corruption must not affect world loading.
        }
    }
}
