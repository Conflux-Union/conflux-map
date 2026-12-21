package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.util.TileMath;
import java.util.Collection;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Column samples for one dimension+layer, grouped into 256x256-column regions
 * (one region backs one LOD-0 tile). Writes obey the source priority rule:
 * higher-priority data always wins, lower priority only fills UNKNOWN chunks.
 * Equal priority is settled by the writer: a live capture replaces the stored
 * chunk, disk backfill never does.
 * Thread-safe: region cells are guarded by the region monitor.
 */
public final class ColumnStore {
    public record SurfaceLookup(boolean known, OptionalInt surfaceY) {
        /** No map answer for this column yet; distinct from a known void column, which has no Y. */
        public static final SurfaceLookup UNKNOWN = new SurfaceLookup(false, OptionalInt.empty());

        public SurfaceLookup {
            surfaceY = surfaceY == null ? OptionalInt.empty() : surfaceY;
        }
    }

    private final ConcurrentHashMap<Long, RegionColumns> regions = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();

    private static long key(final int regionX, final int regionZ) {
        return ((long) regionX << 32) | (regionZ & 0xFFFFFFFFL);
    }

    /**
     * Merge a chunk snapshot. Returns true if the region changed (i.e. the
     * write was not discarded by the priority rule).
     */
    boolean put(final ChunkSnapshot snapshot, final SampleSource source) {
        lifecycle.readLock().lock();
        try {
            final int regionX = snapshot.chunkX >> 4;
            final int regionZ = snapshot.chunkZ >> 4;
            final RegionColumns region = regions.computeIfAbsent(
                key(regionX, regionZ),
                ignored -> new RegionColumns(regionX, regionZ)
            );
            return region.putChunk(snapshot, source);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /**
     * Merge a disk-backfilled chunk snapshot using {@link RegionColumns#putChunkFromDisk}.
     */
    boolean putFromDisk(final ChunkSnapshot snapshot, final SampleSource source) {
        lifecycle.readLock().lock();
        try {
            final int regionX = snapshot.chunkX >> 4;
            final int regionZ = snapshot.chunkZ >> 4;
            final RegionColumns region = regions.computeIfAbsent(
                key(regionX, regionZ),
                ignored -> new RegionColumns(regionX, regionZ)
            );
            return region.putChunkFromDisk(snapshot, source);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /**
     * Merges a live-captured 2.5D {@link ChunkShell} into the chunk's region without blocking
     * or altering 2D column arrays.
     */
    boolean putChunkShell(
        final int chunkX,
        final int chunkZ,
        final ChunkShell shell,
        final int[] outOldNewBounds4
    ) {
        lifecycle.readLock().lock();
        try {
            final int regionX = chunkX >> 4;
            final int regionZ = chunkZ >> 4;
            final RegionColumns region = regions.computeIfAbsent(
                key(regionX, regionZ),
                ignored -> new RegionColumns(regionX, regionZ)
            );
            return region.putChunkShell(chunkX & 15, chunkZ & 15, shell, outOldNewBounds4);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /** The region backing the LOD-0 tile at (regionX, regionZ), or null if untouched. */
    public RegionColumns region(final int regionX, final int regionZ) {
        return regions.get(key(regionX, regionZ));
    }

    /**
     * Ensures a {@link RegionColumns} entry exists for a shell-only v8 region discovered on disk
     * so lazy Frame 2 hydration can track and load its shells without being clobbered later.
     */
    public RegionColumns ensureRegionForDiskShells(final int regionX, final int regionZ) {
        lifecycle.readLock().lock();
        try {
            return regions.computeIfAbsent(
                key(regionX, regionZ),
                ignored -> new RegionColumns(regionX, regionZ)
            );
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public int regionCount() {
        return regions.size();
    }

    /** Whether this chunk has observed map data (imported, cached or live) in memory. */
    public boolean hasRealChunk(final int chunkX, final int chunkZ) {
        final RegionColumns region = region(chunkX >> 4, chunkZ >> 4);
        return region != null && region.chunkSource(chunkX & 15, chunkZ & 15).isExplored();
    }

    /** Highest sampled surface block at one world column, or empty when that column is unknown. */
    public OptionalInt surfaceYAt(final int blockX, final int blockZ) {
        return surfaceAt(blockX, blockZ).surfaceY();
    }

    /**
     * Distinguishes an uncaptured column from an authoritative void column. Both have no surface
     * height, but only the former may fall back to seed prediction in map location actions.
     */
    public SurfaceLookup surfaceAt(final int blockX, final int blockZ) {
        final RegionColumns region = region(TileMath.blockToTile(blockX), TileMath.blockToTile(blockZ));
        if (region == null) {
            return SurfaceLookup.UNKNOWN;
        }
        final int chunkLocalX = Math.floorMod(TileMath.blockToChunk(blockX), RegionColumns.CHUNKS);
        final int chunkLocalZ = Math.floorMod(TileMath.blockToChunk(blockZ), RegionColumns.CHUNKS);
        if (region.chunkSource(chunkLocalX, chunkLocalZ).priority()
                < SampleSource.IMPORTED.priority()) {
            return SurfaceLookup.UNKNOWN;
        }
        final short surfaceY = region.surfaceYAt(
            TileMath.blockInTile(blockX), TileMath.blockInTile(blockZ)
        );
        return new SurfaceLookup(
            true,
            surfaceY == ChunkSnapshot.NO_SURFACE ? OptionalInt.empty() : OptionalInt.of(surfaceY)
        );
    }

    /** Biome resource id at one world column, or empty when that column is unknown. */
    public Optional<String> biomeAt(final int blockX, final int blockZ) {
        final RegionColumns region = region(TileMath.blockToTile(blockX), TileMath.blockToTile(blockZ));
        if (region == null) {
            return Optional.empty();
        }
        final int chunkLocalX = Math.floorMod(TileMath.blockToChunk(blockX), RegionColumns.CHUNKS);
        final int chunkLocalZ = Math.floorMod(TileMath.blockToChunk(blockZ), RegionColumns.CHUNKS);
        if (region.chunkSource(chunkLocalX, chunkLocalZ).priority()
                < SampleSource.IMPORTED.priority()) {
            return Optional.empty();
        }
        final String biome = region.biomeIdAt(
            TileMath.blockInTile(blockX), TileMath.blockInTile(blockZ)
        );
        return biome == null || biome.isEmpty() ? Optional.empty() : Optional.of(biome);
    }

    /**
     * Live, weakly-consistent view of every region currently in memory. Safe to
     * iterate while concurrently calling {@link #remove} (including removing the
     * element the iterator is currently on) - {@link ConcurrentHashMap}'s views
     * never throw {@code ConcurrentModificationException}.
     */
    public Collection<RegionColumns> allRegions() {
        return regions.values();
    }

    /**
     * Drops a region from memory, e.g. for distance-based eviction. Callers must
     * have already flushed any unwritten data first - this never touches disk.
     */
    public boolean remove(final int regionX, final int regionZ) {
        lifecycle.writeLock().lock();
        try {
            return regions.remove(key(regionX, regionZ)) != null;
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    /**
     * Evicts {@code region} only when it is still the mapped instance and has not changed since
     * {@code flushedVersion} was copied to disk. The write lock closes the check/remove race with
     * {@link #put}: a concurrent writer either completes before the version check or creates a new
     * region after removal.
     */
    public boolean evictIfUnchanged(final RegionColumns region, final int flushedVersion) {
        lifecycle.writeLock().lock();
        try {
            final long key = key(region.regionX, region.regionZ);
            if (regions.get(key) != region || region.version() != flushedVersion) {
                return false;
            }
            return regions.remove(key, region);
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    public void clear() {
        lifecycle.writeLock().lock();
        try {
            regions.clear();
        } finally {
            lifecycle.writeLock().unlock();
        }
    }
}
