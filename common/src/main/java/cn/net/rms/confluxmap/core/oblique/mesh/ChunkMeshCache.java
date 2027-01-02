package cn.net.rms.confluxmap.core.oblique.mesh;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Thread-safe bounded LRU cache of {@link ChunkMeshData} buffers keyed by {@link ChunkMeshKey}.
 *
 * <p>Enforces a configurable resident heap budget (default 64 MiB) using
 * {@link ChunkMeshData#estimatedHeapBytes()}, evicting least-recently-used entries. Supports
 * targeted chunk/region invalidation, stale content-epoch invalidation, and session clear.
 */
public final class ChunkMeshCache {
    public static final long DEFAULT_MAX_BYTES = 64L * 1024L * 1024L;

    private final long maxBytes;
    private final LinkedHashMap<ChunkMeshKey, ChunkMeshData> entries;
    private final int[] countsByLod = new int[ChunkShellMesher.MAX_LOD + 1];
    private final long[] bytesByLod = new long[ChunkShellMesher.MAX_LOD + 1];
    /** Soft per-LOD warm reserve fraction kept during pass-1 eviction so coarse/adjacent LODs survive zoom churn. */
    private static final double LOD_WARM_RESERVE_FRACTION = 0.12;

    private long residentBytes;
    private long evictions;
    private long hits;
    private long misses;

    public ChunkMeshCache() {
        this(DEFAULT_MAX_BYTES);
    }

    public ChunkMeshCache(final long maxBytes) {
        if (maxBytes <= 0L) {
            throw new IllegalArgumentException("maxBytes must be positive: " + maxBytes);
        }
        this.maxBytes = maxBytes;
        this.entries = new LinkedHashMap<>(64, 0.75f, true);
    }

    public long maxBytes() {
        return maxBytes;
    }

    /** Returns the cached mesh and marks it most-recently-used, or {@code null} on a miss. */
    public synchronized ChunkMeshData get(final ChunkMeshKey key) {
        Objects.requireNonNull(key, "key");
        final ChunkMeshData mesh = entries.get(key);
        if (mesh == null) {
            misses++;
        } else {
            hits++;
        }
        return mesh;
    }

    /**
     * Stores {@code mesh} under {@code key}, evicting least-recently-used entries until the byte
     * budget is satisfied. A mesh larger than the whole budget is not retained.
     *
     * @return the previous mesh stored under {@code key}, or {@code null}
     */
    public synchronized ChunkMeshData put(final ChunkMeshKey key, final ChunkMeshData mesh) {
        return putRetaining(key, mesh, null);
    }

    /**
     * Like {@link #put(ChunkMeshKey, ChunkMeshData)}, but skips evicting any key present in
     * {@code pinned} so currently visible chunks in the same frame cannot thrash each other out
     * of the LRU and cause periodic flicker.
     */
    public synchronized ChunkMeshData putRetaining(
        final ChunkMeshKey key,
        final ChunkMeshData mesh,
        final Set<ChunkMeshKey> pinned
    ) {
        return putRetaining(key, mesh, pinned, null);
    }

    /**
     * Stores {@code mesh} under {@code key} without running LRU eviction yet. Intended for batch
     * integration (e.g. draining completed async mesh builds) that immediately follows with a
     * single {@link #trimRetaining} pass once the active frame's pinned set is known, preventing
     * newly drained peers from evicting each other mid-batch and avoiding quadratic eviction scans.
     *
     * @return the previous mesh stored under {@code key}, or {@code null}
     */
    public synchronized ChunkMeshData putWithoutEviction(
        final ChunkMeshKey key,
        final ChunkMeshData mesh,
        final java.util.function.Consumer<ChunkMeshKey> onEvicted
    ) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(mesh, "mesh");
        final ChunkMeshData previous = entries.remove(key);
        if (previous != null) {
            final long prevBytes = previous.estimatedHeapBytes();
            residentBytes -= prevBytes;
            adjustLodStats(key.lod(), -1, -prevBytes);
        }
        final long meshBytes = mesh.estimatedHeapBytes();
        if (meshBytes <= maxBytes) {
            entries.put(key, mesh);
            residentBytes += meshBytes;
            adjustLodStats(key.lod(), 1, meshBytes);
        } else {
            if (previous != null) {
                evictions++;
            }
            if (onEvicted != null) {
                onEvicted.accept(key);
            }
        }
        return previous;
    }

    /**
     * Like {@link #putRetaining(ChunkMeshKey, ChunkMeshData, Set)}, additionally notifying
     * {@code onEvicted} for every distinct entry evicted to satisfy the byte budget.
     */
    public synchronized ChunkMeshData putRetaining(
        final ChunkMeshKey key,
        final ChunkMeshData mesh,
        final Set<ChunkMeshKey> pinned,
        final java.util.function.Consumer<ChunkMeshKey> onEvicted
    ) {
        final ChunkMeshData previous = putWithoutEviction(key, mesh, onEvicted);
        if (residentBytes > maxBytes && !entries.isEmpty()) {
            evictExcessLocked(key, pinned, onEvicted);
        }
        return previous;
    }

    /**
     * Evicts unpinned least-recently-used entries until {@link #residentBytes()} is within
     * {@link #maxBytes()}. Call after a frame finishes collecting hits so temporary over-budget
     * pinning recovers as soon as the camera moves.
     */
    public synchronized void trimRetaining(
        final Set<ChunkMeshKey> pinned,
        final java.util.function.Consumer<ChunkMeshKey> onEvicted
    ) {
        if (residentBytes > maxBytes && !entries.isEmpty()) {
            evictExcessLocked(null, pinned, onEvicted);
        }
    }

    private void evictExcessLocked(
        final ChunkMeshKey justInserted,
        final Set<ChunkMeshKey> pinned,
        final java.util.function.Consumer<ChunkMeshKey> onEvicted
    ) {
        final long lodReserveBytes = (long) (maxBytes * LOD_WARM_RESERVE_FRACTION);
        // Pass 1: evict unpinned LRU entries only from LODs currently above their soft warm
        // reserve so zooming into a dense fine LOD does not wipe out compact coarse LODs (3/4)
        // or recently visited adjacent LODs needed for rapid back-and-forth zooming.
        if (lodReserveBytes > 0L) {
            final Iterator<Map.Entry<ChunkMeshKey, ChunkMeshData>> it =
                entries.entrySet().iterator();
            while (residentBytes > maxBytes && it.hasNext()) {
                final Map.Entry<ChunkMeshKey, ChunkMeshData> candidate = it.next();
                final ChunkMeshKey candidateKey = candidate.getKey();
                if ((justInserted != null && candidateKey.equals(justInserted))
                    || (pinned != null && pinned.contains(candidateKey))) {
                    continue;
                }
                final int lod = candidateKey.lod();
                if (lod >= 0 && lod < bytesByLod.length && bytesByLod[lod] <= lodReserveBytes) {
                    continue;
                }
                final long evictedBytes = candidate.getValue().estimatedHeapBytes();
                it.remove();
                residentBytes -= evictedBytes;
                adjustLodStats(lod, -1, -evictedBytes);
                evictions++;
                if (onEvicted != null) {
                    onEvicted.accept(candidateKey);
                }
            }
        }
        if (residentBytes <= maxBytes) {
            return;
        }
        // Pass 2: fallback global unpinned LRU eviction if active pinned working set + reserves
        // still exceed maxBytes.
        final Iterator<Map.Entry<ChunkMeshKey, ChunkMeshData>> it =
            entries.entrySet().iterator();
        while (residentBytes > maxBytes && it.hasNext()) {
            final Map.Entry<ChunkMeshKey, ChunkMeshData> candidate = it.next();
            final ChunkMeshKey candidateKey = candidate.getKey();
            if ((justInserted != null && candidateKey.equals(justInserted))
                || (pinned != null && pinned.contains(candidateKey))) {
                continue;
            }
            final long evictedBytes = candidate.getValue().estimatedHeapBytes();
            it.remove();
            residentBytes -= evictedBytes;
            adjustLodStats(candidateKey.lod(), -1, -evictedBytes);
            evictions++;
            if (onEvicted != null) {
                onEvicted.accept(candidateKey);
            }
        }
    }

    /** Removes exactly {@code key}; returns the removed mesh or {@code null}. */
    public synchronized ChunkMeshData remove(final ChunkMeshKey key) {
        Objects.requireNonNull(key, "key");
        final ChunkMeshData removed = entries.remove(key);
        if (removed != null) {
            final long removedBytes = removed.estimatedHeapBytes();
            residentBytes -= removedBytes;
            adjustLodStats(key.lod(), -1, -removedBytes);
        }
        return removed;
    }

    /**
     * Removes every entry for {@code (dimension, chunkX, chunkZ)} across all layers, LODs, and
     * epochs (including coarse macro-tile meshes whose footprint contains {@code (chunkX, chunkZ)}).
     *
     * @return number of entries removed
     */
    public synchronized int invalidateChunk(
        final DimensionId dimension,
        final int chunkX,
        final int chunkZ
    ) {
        Objects.requireNonNull(dimension, "dimension");
        return removeWhere(key -> {
            if (!key.dimension().equals(dimension)) {
                return false;
            }
            final int shift = Math.max(0, Math.min(ChunkShellMesher.MAX_LOD, key.lod()));
            return (chunkX >> shift) == key.chunkX() && (chunkZ >> shift) == key.chunkZ();
        });
    }

    /**
     * Removes every entry whose chunk/macro-tile footprint falls inside region
     * {@code (regionX, regionZ)} (16x16 chunks per region) for {@code dimension}.
     *
     * @return number of entries removed
     */
    public synchronized int invalidateRegion(
        final DimensionId dimension,
        final int regionX,
        final int regionZ
    ) {
        Objects.requireNonNull(dimension, "dimension");
        return removeWhere(key -> {
            if (!key.dimension().equals(dimension)) {
                return false;
            }
            final int shift = Math.max(0, Math.min(ChunkShellMesher.MAX_LOD, key.lod()));
            return ((key.chunkX() << shift) >> 4) == regionX
                && ((key.chunkZ() << shift) >> 4) == regionZ;
        });
    }

    /**
     * Removes every entry for {@code dimension} whose content epoch differs from
     * {@code currentEpoch}.
     *
     * @return number of entries removed
     */
    public synchronized int invalidateStaleEpoch(
        final DimensionId dimension,
        final long currentEpoch
    ) {
        Objects.requireNonNull(dimension, "dimension");
        return removeWhere(key -> key.dimension().equals(dimension)
            && key.contentEpoch() != currentEpoch);
    }

    /** Removes every entry for {@code dimension}. Returns the number of entries removed. */
    public synchronized int invalidateDimension(final DimensionId dimension) {
        Objects.requireNonNull(dimension, "dimension");
        return removeWhere(key -> key.dimension().equals(dimension));
    }

    /** Clears all cached meshes and resets session statistics (resident bytes return to 0). */
    public synchronized void clear() {
        entries.clear();
        java.util.Arrays.fill(countsByLod, 0);
        java.util.Arrays.fill(bytesByLod, 0L);
        residentBytes = 0L;
        evictions = 0L;
        hits = 0L;
        misses = 0L;
    }

    /** Copies the current resident entry counts for LODs {@code 0..MAX_LOD} into {@code out}. */
    public synchronized void copyResidentCountsByLod(final int[] out) {
        final int len = Math.min(out.length, countsByLod.length);
        System.arraycopy(countsByLod, 0, out, 0, len);
    }

    private void adjustLodStats(final int lod, final int countDelta, final long byteDelta) {
        if (lod >= 0 && lod < countsByLod.length) {
            countsByLod[lod] = Math.max(0, countsByLod[lod] + countDelta);
            bytesByLod[lod] = Math.max(0L, bytesByLod[lod] + byteDelta);
        }
    }

    private int removeWhere(final java.util.function.Predicate<ChunkMeshKey> predicate) {
        int removed = 0;
        final Iterator<Map.Entry<ChunkMeshKey, ChunkMeshData>> it =
            entries.entrySet().iterator();
        while (it.hasNext()) {
            final Map.Entry<ChunkMeshKey, ChunkMeshData> entry = it.next();
            if (predicate.test(entry.getKey())) {
                final long removedBytes = entry.getValue().estimatedHeapBytes();
                it.remove();
                residentBytes -= removedBytes;
                adjustLodStats(entry.getKey().lod(), -1, -removedBytes);
                removed++;
            }
        }
        return removed;
    }

    public synchronized int residentCount() {
        return entries.size();
    }

    public synchronized long residentBytes() {
        return residentBytes;
    }

    public synchronized long evictions() {
        return evictions;
    }

    public synchronized long hits() {
        return hits;
    }

    public synchronized long misses() {
        return misses;
    }
}
