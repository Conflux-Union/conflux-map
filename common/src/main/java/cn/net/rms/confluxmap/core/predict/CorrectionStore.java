package cn.net.rms.confluxmap.core.predict;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.net.ChunkPatchCodec;
import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.MapSyncCompatibility;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.net.ProtoException;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import cn.net.rms.confluxmap.core.util.TileMath;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Session-scoped correction store with optional persistent tile files.
 *
 * <p>The in-memory tables are published through {@link ConcurrentHashMap}s so the render-thread
 * {@link #lookupResident} probe never takes a monitor. Disk probing and reads run outside the
 * state monitor with a generation guard that rejects results loaded for a cleared namespace;
 * disk writes in {@link #flush} snapshot under the monitor and write outside it. Writer
 * operations and namespace transitions are serialized by a separate lifecycle lock, which the
 * render-thread probe never acquires.
 */
public final class CorrectionStore {
    private static final Logger LOGGER = LogManager.getLogger("ConfluxMap/CorrectionStore");
    public static final long CORRECTION_REUSE_TTL_MS = 30L * 60L * 1_000L;
    private static final int INVALIDATION_FORMAT_VERSION = 2;
    private static final int MAX_INVALIDATIONS = 65_536;
    private static final int MAX_MISSING_TILES = 4096;
    private static final long MISSING_TILE_RETRY_NANOS = TimeUnit.SECONDS.toNanos(5);

    public record Key(String dimension, int lod, int tileX, int tileZ) {
    }

    private final Path root;
    private final Predicate<Path> tileFileExists;
    private final LongSupplier nanoClock;
    /** Guards in-memory map updates, dirty tracking, and journal state; never held across disk I/O. */
    private final Object lock = new Object();
    /** Serializes writer operations, flushes, and namespace transitions without blocking lookups. */
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private volatile WorldIdentity world = new WorldIdentity("local", "world");
    private volatile Path worldRoot;
    private final Map<Key, CorrectionTile> tiles = new ConcurrentHashMap<>();
    private final Map<Key, Long> missingTiles = new ConcurrentHashMap<>();
    private final Map<Key, Boolean> dirty = new HashMap<>();
    private final Map<Key, Long> invalidations = new HashMap<>();
    /** Bumped whenever resident state is cleared so in-flight disk loads cannot republish stale data. */
    private long generation;
    /** Conservative floor when capacity evicts a still-reusable invalidation entry. */
    private long invalidationFloorMillis;
    private boolean invalidationJournalDirty;
    private long journalVersion;
    private long lastFlushMillis;

    public CorrectionStore(final Path root) {
        this(root, Files::isRegularFile, System::nanoTime);
    }

    CorrectionStore(final Path root, final Predicate<Path> tileFileExists, final LongSupplier nanoClock) {
        this.root = root;
        this.tileFileExists = tileFileExists;
        this.nanoClock = nanoClock;
        this.worldRoot = root.resolve(world.serverId()).resolve(world.worldId());
        loadInvalidations();
    }

    public CorrectionTile get(final DimensionId dimension, final int lod, final int tileX, final int tileZ) {
        return get(new Key(dimension.toString(), lod, tileX, tileZ));
    }

    /** Reads resident synchronized coverage without opening a file or creating an empty tile. */
    public byte[] loadedCoverage(final WorldIdentity identity, final DimensionId dimension,
                                 final int lod, final int x, final int z) {
        final CorrectionTile tile;
        synchronized (lock) {
            if (!world.equals(identity)) {
                return null;
            }
            tile = tiles.get(new Key(dimension.toString(), lod, x, z));
        }
        return tile == null ? null : tile.copyEvaluated();
    }

    public CorrectionTile get(final Key key) {
        return ensureResident(key);
    }

    /**
     * Returns the resident tile for {@code key}, loading a persisted one outside the monitor and
     * creating an empty tile on a miss. The generation check rejects loads that raced with a
     * namespace clear; a concurrent loader that published first wins.
     */
    private CorrectionTile ensureResident(final Key key) {
        for (;;) {
            final CorrectionTile resident = tiles.get(key);
            if (resident != null) {
                return resident;
            }
            final long expectedGeneration;
            final Path rootSnapshot;
            synchronized (lock) {
                final CorrectionTile recheck = tiles.get(key);
                if (recheck != null) {
                    missingTiles.remove(key);
                    return recheck;
                }
                expectedGeneration = generation;
                rootSnapshot = worldRoot;
            }
            final CorrectionTile loaded = loadPersisted(key, rootSnapshot);
            synchronized (lock) {
                if (generation != expectedGeneration) {
                    continue;
                }
                final CorrectionTile recheck = tiles.get(key);
                if (recheck != null) {
                    missingTiles.remove(key);
                    return recheck;
                }
                final CorrectionTile tile = loaded == null ? new CorrectionTile(key.lod()) : loaded;
                if (loaded != null && invalidatedAfter(key, loaded.newestValidatedAtMillis())) {
                    loaded.invalidateValidation();
                }
                tiles.put(key, tile);
                missingTiles.remove(key);
                return tile;
            }
        }
    }

    /** Loads an existing tile, including progressive state, without creating a tile on a miss. */
    public CorrectionTile residentOrPersisted(
        final DimensionId dimension, final int lod, final int tileX, final int tileZ
    ) {
        return residentOrPersisted(new Key(dimension.toString(), lod, tileX, tileZ));
    }

    /**
     * What the strictly in-memory {@link #lookupResident} could say about one key. A
     * {@code KNOWN_MISSING} answer is a still-live negative record from an earlier full
     * lookup; {@code UNKNOWN} means the key has not been resolved or that record expired, so
     * only the disk-probing {@link #residentOrPersisted} path can answer it.
     */
    public enum MemoryState { RESIDENT, KNOWN_MISSING, UNKNOWN }

    /** One {@link #lookupResident} answer: the resident tile, or the memory state without one. */
    public record MemoryLookup(MemoryState state, CorrectionTile tile) {
        public boolean known() {
            return state != MemoryState.UNKNOWN;
        }
    }

    /**
     * Render-thread-safe correction lookup: reads only this store's in-memory tables, never
     * probes or reads a tile file, never allocates a tile, and never acquires the store
     * monitor or lifecycle lock. A caller that gets {@link MemoryState#UNKNOWN} must fall back
     * to the worker-thread path instead of discarding the tile's possible persisted committed
     * state.
     */
    public MemoryLookup lookupResident(
        final DimensionId dimension, final int lod, final int tileX, final int tileZ
    ) {
        final Key key = new Key(dimension.toString(), lod, tileX, tileZ);
        final CorrectionTile resident = tiles.get(key);
        if (resident != null) {
            return new MemoryLookup(MemoryState.RESIDENT, resident);
        }
        final Long retryAt = missingTiles.get(key);
        if (retryAt != null && nanoClock.getAsLong() - retryAt < 0L) {
            return new MemoryLookup(MemoryState.KNOWN_MISSING, null);
        }
        return new MemoryLookup(MemoryState.UNKNOWN, null);
    }

    private CorrectionTile residentOrPersisted(final Key key) {
        for (;;) {
            final CorrectionTile resident = tiles.get(key);
            if (resident != null) {
                return resident;
            }
            final long now = nanoClock.getAsLong();
            final Long retryAt = missingTiles.get(key);
            if (retryAt != null && now - retryAt < 0L) {
                return null;
            }
            final long expectedGeneration;
            final Path rootSnapshot;
            synchronized (lock) {
                final CorrectionTile recheck = tiles.get(key);
                if (recheck != null) {
                    return recheck;
                }
                final long lockedNow = nanoClock.getAsLong();
                final Long lockedRetryAt = missingTiles.get(key);
                if (lockedRetryAt != null && lockedNow - lockedRetryAt < 0L) {
                    return null;
                }
                expectedGeneration = generation;
                rootSnapshot = worldRoot;
                missingTiles.remove(key);
            }
            final CorrectionTile loaded = loadPersisted(key, rootSnapshot);
            synchronized (lock) {
                if (generation != expectedGeneration) {
                    continue;
                }
                final CorrectionTile recheck = tiles.get(key);
                if (recheck != null) {
                    return recheck;
                }
                if (loaded != null) {
                    if (invalidatedAfter(key, loaded.newestValidatedAtMillis())) {
                        loaded.invalidateValidation();
                    }
                    tiles.put(key, loaded);
                    return loaded;
                }
                // Expiry lets files published outside this store become visible without probing each frame.
                if (missingTiles.size() >= MAX_MISSING_TILES) {
                    missingTiles.entrySet().removeIf(entry -> now - entry.getValue() >= 0L);
                    if (missingTiles.size() >= MAX_MISSING_TILES) {
                        Key oldestKey = null;
                        long oldestRetryAt = 0L;
                        for (final Map.Entry<Key, Long> entry : missingTiles.entrySet()) {
                            final long entryRetryAt = entry.getValue();
                            if (oldestKey == null || entryRetryAt - oldestRetryAt < 0L) {
                                oldestKey = entry.getKey();
                                oldestRetryAt = entryRetryAt;
                            }
                        }
                        if (oldestKey != null) {
                            missingTiles.remove(oldestKey);
                        }
                    }
                }
                missingTiles.put(key, now + MISSING_TILE_RETRY_NANOS);
                return null;
            }
        }
    }

    /** Runs filesystem probes and tile decoding without holding the state monitor. */
    private CorrectionTile loadPersisted(final Key key, final Path rootSnapshot) {
        final Path path = pathFor(rootSnapshot, key);
        if (!tileFileExists.test(path)) {
            return null;
        }
        try {
            final PredictionTileCodec.FileData data = PredictionTileCodec.read(path);
            final CorrectionTile tile = new CorrectionTile(key.lod());
            tile.applyPatch(
                data.revision(), data.presence(), data.patch(),
                data.patchMode(), data.baselineProfile(),
                data.hasChunkMetadata() ? data.validatedAtMillis() : 0L,
                data.correctionProfile()
            );
            if (data.hasChunkMetadata()) {
                tile.restoreChunkMetadata(
                    data.generatedChunks(), data.chunkRevisions(), data.chunkValidatedAtMillis()
                );
            }
            return tile;
        } catch (final IOException | ProtoException e) {
            quarantine(path);
            return null;
        }
    }

    public boolean apply(
        final Key key, final long revision, final byte[] presence, final PatchCodec.Patch patch
    ) {
        return apply(key, revision, presence, patch, 0L);
    }

    public boolean apply(
        final Key key,
        final long revision,
        final byte[] presence,
        final PatchCodec.Patch patch,
        final long validatedAtMillis
    ) {
        return apply(
            key, revision, presence, patch,
            Proto.PATCH_MODE_RESIDUAL,
            MapSyncCompatibility.STABLE_PREDICTOR,
            validatedAtMillis
        );
    }

    public boolean apply(
        final Key key,
        final long revision,
        final byte[] presence,
        final PatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis
    ) {
        return apply(
            key, revision, presence, patch, patchMode, baselineProfile, validatedAtMillis,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean apply(
        final Key key,
        final long revision,
        final byte[] presence,
        final PatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        lifecycleLock.lock();
        try {
            final CorrectionTile tile = ensureResident(key);
            synchronized (lock) {
                final boolean changed = tile.applyPatch(
                    revision, presence, patch, patchMode, baselineProfile, validatedAtMillis,
                    correctionProfile
                );
                if (changed) {
                    dirty.put(key, Boolean.TRUE);
                }
                return changed;
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    public boolean applyRegionSlice(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final ChunkPatchCodec.Patch patch,
        final long validatedAtMillis
    ) {
        return applyRegionSlice(
            dimension, lod, slice, patch,
            Proto.PATCH_MODE_RESIDUAL,
            MapSyncCompatibility.STABLE_PREDICTOR,
            validatedAtMillis
        );
    }

    public boolean applyRegionSlice(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final ChunkPatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis
    ) {
        return applyRegionSlice(
            dimension, lod, slice, patch, patchMode, baselineProfile, validatedAtMillis,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean applyRegionSlice(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final ChunkPatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        lifecycleLock.lock();
        try {
            final RegionTarget target = regionTarget(dimension, lod, slice);
            final CorrectionTile tile = ensureResident(target.key());
            synchronized (lock) {
                final boolean changed = tile.applyRegionSlice(
                    target.minTileChunkX(), target.minTileChunkZ(), patch,
                    patchMode, baselineProfile, validatedAtMillis, correctionProfile
                );
                if (changed) {
                    dirty.put(target.key(), Boolean.TRUE);
                }
                return changed;
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    public boolean validateRegionSlice(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long revision,
        final long validatedAtMillis
    ) {
        return validateRegionSlice(
            dimension, lod, slice, revision, validatedAtMillis,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean validateRegionSlice(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long revision,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        lifecycleLock.lock();
        try {
            final RegionTarget target = regionTarget(dimension, lod, slice);
            final CorrectionTile tile = residentOrPersisted(target.key());
            synchronized (lock) {
                if (tile == null || tile.correctionProfile() != correctionProfile) {
                    return false;
                }
                final boolean changed = tile.validateRegionSlice(
                    target.minTileChunkX(), target.minTileChunkZ(),
                    slice.width(), slice.height(), revision, validatedAtMillis,
                    slice.regionX(), slice.regionZ(), slice.minLocalChunkX(), slice.minLocalChunkZ()
                );
                if (changed) {
                    dirty.put(target.key(), Boolean.TRUE);
                }
                return changed;
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    public long regionSliceRevision(
        final String dimension, final int lod, final ChunkRegionSlice slice
    ) {
        final RegionTarget target = regionTarget(dimension, lod, slice);
        final CorrectionTile tile = residentOrPersisted(target.key());
        return tile == null ? Long.MIN_VALUE : tile.regionSliceRevision(
            target.minTileChunkX(), target.minTileChunkZ(), slice
        );
    }

    public long regionSliceRevision(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final int expectedPatchMode,
        final String expectedBaselineProfile
    ) {
        return regionSliceRevision(
            dimension, lod, slice, expectedPatchMode, expectedBaselineProfile,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public long regionSliceRevision(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final int expectedPatchMode,
        final String expectedBaselineProfile,
        final CorrectionProfile correctionProfile
    ) {
        final RegionTarget target = regionTarget(dimension, lod, slice);
        final CorrectionTile tile = residentOrPersisted(target.key());
        if (tile == null || !tile.matchesSource(
            expectedPatchMode, expectedBaselineProfile, correctionProfile
        )) {
            return Long.MIN_VALUE;
        }
        return tile.regionSliceRevision(
            target.minTileChunkX(), target.minTileChunkZ(), slice
        );
    }

    public boolean regionSliceFreshAt(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long nowMillis,
        final long ttlMillis,
        final int expectedPatchMode,
        final String expectedBaselineProfile
    ) {
        return regionSliceFreshAt(
            dimension, lod, slice, nowMillis, ttlMillis,
            expectedPatchMode, expectedBaselineProfile,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean regionSliceFreshAt(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long nowMillis,
        final long ttlMillis
    ) {
        final RegionTarget target = regionTarget(dimension, lod, slice);
        final CorrectionTile tile = residentOrPersisted(target.key());
        return tile != null && tile.regionSliceFreshAt(
            target.minTileChunkX(), target.minTileChunkZ(),
            slice.width(), slice.height(), nowMillis, ttlMillis
        );
    }

    public boolean regionSliceFreshAt(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long nowMillis,
        final long ttlMillis,
        final int expectedPatchMode,
        final String expectedBaselineProfile,
        final CorrectionProfile correctionProfile
    ) {
        final RegionTarget target = regionTarget(dimension, lod, slice);
        final CorrectionTile tile = residentOrPersisted(target.key());
        return tile != null
            && tile.matchesSource(expectedPatchMode, expectedBaselineProfile, correctionProfile)
            && tile.regionSliceFreshAt(
                target.minTileChunkX(), target.minTileChunkZ(),
                slice.width(), slice.height(), nowMillis, ttlMillis
            );
    }

    /**
     * Crops fresh outer borders from {@code slice} when its tile matches the active sync source.
     * Returns {@code null} when every chunk in {@code slice} is already fresh.
     */
    public ChunkRegionSlice trimFreshRegionSlice(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long nowMillis,
        final long ttlMillis,
        final int expectedPatchMode,
        final String expectedBaselineProfile,
        final CorrectionProfile correctionProfile
    ) {
        final RegionTarget target = regionTarget(dimension, lod, slice);
        final CorrectionTile tile = residentOrPersisted(target.key());
        if (tile == null || !tile.matchesSource(expectedPatchMode, expectedBaselineProfile, correctionProfile)) {
            return slice;
        }
        return tile.trimFreshBorders(
            target.minTileChunkX(), target.minTileChunkZ(), slice, nowMillis, ttlMillis
        );
    }

    /**
     * Invalidates the world region slice at every loaded LOD without allocating missing tiles,
     * and records a persistent invalidation so unloaded persisted tiles are stale when reopened.
     */
    public boolean invalidateRegionSlice(
        final String dimension, final int lod, final ChunkRegionSlice slice
    ) {
        return invalidateRegionSlices(dimension, lod, List.of(slice));
    }

    /** Invalidates one network invalidation batch with a single journal rewrite. */
    public boolean invalidateRegionSlices(
        final String dimension, final int lod, final Collection<ChunkRegionSlice> slices
    ) {
        return invalidateRegionBatch(dimension, lod, slices, true);
    }

    /** Batch transient invalidation; journal persistence is deferred to the periodic flush. */
    public boolean invalidateRegionSliceTransientBatch(
        final String dimension, final int lod, final Collection<ChunkRegionSlice> slices
    ) {
        return invalidateRegionBatch(dimension, lod, slices, false);
    }

    private boolean invalidateRegionBatch(
        final String dimension,
        final int lod,
        final Collection<ChunkRegionSlice> slices,
        final boolean persistNow
    ) {
        if (slices == null || slices.isEmpty()) {
            return false;
        }
        final List<ChunkRegionSlice> valid = new ArrayList<>(slices.size());
        for (final ChunkRegionSlice slice : slices) {
            if (slice != null) {
                regionTarget(dimension, lod, slice);
                valid.add(slice);
            }
        }
        if (valid.isEmpty()) {
            return false;
        }
        lifecycleLock.lock();
        try {
            final long now = System.currentTimeMillis();
            final boolean changed;
            synchronized (lock) {
                changed = invalidateResidentRegionSlices(dimension, valid);
                for (final ChunkRegionSlice slice : valid) {
                    recordRegionInvalidationAreas(dimension, slice, now);
                }
                journalVersion++;
                if (!persistNow) {
                    invalidationJournalDirty = true;
                }
            }
            if (persistNow) {
                persistInvalidations();
            }
            return changed;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** One pass over resident tiles for a whole network invalidation batch. */
    private boolean invalidateResidentRegionSlices(
        final String dimension, final Collection<ChunkRegionSlice> slices
    ) {
        final Map<Long, List<ChunkRegionSlice>> byRegion = new HashMap<>();
        for (final ChunkRegionSlice slice : slices) {
            byRegion.computeIfAbsent(regionKey(slice.regionX(), slice.regionZ()),
                ignored -> new ArrayList<>()).add(slice);
        }
        if (byRegion.isEmpty()) {
            return false;
        }
        boolean changed = false;
        for (final Map.Entry<Key, CorrectionTile> entry : tiles.entrySet()) {
            final Key key = entry.getKey();
            if (!key.dimension().equals(dimension)) {
                continue;
            }
            final int chunksPerTile = 16 << key.lod();
            final long tileMinX = (long) key.tileX() * chunksPerTile;
            final long tileMinZ = (long) key.tileZ() * chunksPerTile;
            final long tileMaxX = tileMinX + chunksPerTile - 1L;
            final long tileMaxZ = tileMinZ + chunksPerTile - 1L;
            final int minRegionX = (int) Math.floorDiv(tileMinX, ChunkRegionSlice.REGION_CHUNKS);
            final int maxRegionX = (int) Math.floorDiv(tileMaxX, ChunkRegionSlice.REGION_CHUNKS);
            final int minRegionZ = (int) Math.floorDiv(tileMinZ, ChunkRegionSlice.REGION_CHUNKS);
            final int maxRegionZ = (int) Math.floorDiv(tileMaxZ, ChunkRegionSlice.REGION_CHUNKS);
            for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
                for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
                    final List<ChunkRegionSlice> candidates =
                        byRegion.get(regionKey(regionX, regionZ));
                    if (candidates == null) {
                        continue;
                    }
                    for (final ChunkRegionSlice slice : candidates) {
                        final long overlapMinX = Math.max(slice.minChunkX(), tileMinX);
                        final long overlapMaxX = Math.min(slice.maxChunkX(), tileMaxX);
                        final long overlapMinZ = Math.max(slice.minChunkZ(), tileMinZ);
                        final long overlapMaxZ = Math.min(slice.maxChunkZ(), tileMaxZ);
                        if (overlapMinX > overlapMaxX || overlapMinZ > overlapMaxZ) {
                            continue;
                        }
                        final int localMinX = (int) (overlapMinX - tileMinX);
                        final int localMaxX = (int) (overlapMaxX - tileMinX);
                        final int localMinZ = (int) (overlapMinZ - tileMinZ);
                        final int localMaxZ = (int) (overlapMaxZ - tileMinZ);
                        if (entry.getValue().invalidateRegionSlice(
                            localMinX, localMinZ, localMaxX - localMinX + 1, localMaxZ - localMinZ + 1
                        )) {
                            dirty.put(key, Boolean.TRUE);
                            changed = true;
                        }
                    }
                }
            }
        }
        return changed;
    }

    private static long regionKey(final int regionX, final int regionZ) {
        return ((long) regionX << 32) ^ (regionZ & 0xFFFFFFFFL);
    }

    private void recordRegionInvalidationAreas(
        final String dimension, final ChunkRegionSlice slice, final long now
    ) {
        final int minX = slice.minChunkX();
        final int maxX = slice.maxChunkX();
        final int minZ = slice.minChunkZ();
        final int maxZ = slice.maxChunkZ();
        // A region slice is one LOD-0 tile; overlap checks work across every candidate LOD.
        final int minTileX = Math.floorDiv(minX, 16);
        final int maxTileX = Math.floorDiv(maxX, 16);
        final int minTileZ = Math.floorDiv(minZ, 16);
        final int maxTileZ = Math.floorDiv(maxZ, 16);
        for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
            for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
                invalidations.put(new Key(dimension, 0, tileX, tileZ), now);
            }
        }
    }

    /** Refreshes an unchanged committed snapshot without treating an empty body as replacement. */
    public boolean validate(
        final Key key,
        final long revision,
        final byte[] presence,
        final long validatedAtMillis
    ) {
        return validate(
            key, revision, presence, validatedAtMillis,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean validate(
        final Key key,
        final long revision,
        final byte[] presence,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        lifecycleLock.lock();
        try {
            final CorrectionTile tile = residentOrPersisted(key);
            synchronized (lock) {
                if (tile == null || tile.correctionProfile() != correctionProfile) {
                    return false;
                }
                final boolean changed = tile.validate(revision, presence, validatedAtMillis);
                if (changed) {
                    dirty.put(key, Boolean.TRUE);
                }
                return changed;
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** Applies an ephemeral progressive scan overlay; it is intentionally not persisted. */
    public boolean applyPartial(
        final Key key, final byte[] presence, final PatchCodec.Patch patch
    ) {
        lifecycleLock.lock();
        try {
            final CorrectionTile tile = ensureResident(key);
            synchronized (lock) {
                return tile.applyPartial(presence, patch);
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** Invalidates every loaded correction overlapping an invalidated tile at any LOD. */
    public boolean invalidateCoverage(final Key area) {
        return invalidateCoverages(List.of(area));
    }

    /** Applies one bounded server invalidation batch and persists its journal once. */
    public boolean invalidateCoverages(final Collection<Key> areas) {
        if (areas == null || areas.isEmpty()) {
            return false;
        }
        lifecycleLock.lock();
        try {
            final long now = System.currentTimeMillis();
            final List<Key> valid = new ArrayList<>();
            for (final Key area : areas) {
                if (area != null) {
                    valid.add(area);
                }
            }
            if (valid.isEmpty()) {
                return false;
            }
            synchronized (lock) {
                for (final Map.Entry<Key, CorrectionTile> entry : tiles.entrySet()) {
                    if (overlapsAny(valid, entry.getKey()) && entry.getValue().invalidateValidation()) {
                        dirty.put(entry.getKey(), Boolean.TRUE);
                    }
                }
                invalidations.entrySet().removeIf(entry -> {
                    if (entry.getValue() > now) {
                        return false;
                    }
                    for (final Key area : valid) {
                        if (covers(area, entry.getKey())) {
                            return true;
                        }
                    }
                    return false;
                });
                for (final Key area : valid) {
                    invalidations.put(area, now);
                }
                journalVersion++;
            }
            persistInvalidations();
            return true;
        } finally {
            lifecycleLock.unlock();
        }
    }

    public void flush() {
        lifecycleLock.lock();
        try {
            final List<Key> pendingKeys = new ArrayList<>();
            final List<CorrectionTile> pendingTiles = new ArrayList<>();
            final List<Path> pendingPaths = new ArrayList<>();
            synchronized (lock) {
                for (final Key key : dirty.keySet()) {
                    final CorrectionTile tile = tiles.get(key);
                    if (tile == null) {
                        continue;
                    }
                    pendingKeys.add(key);
                    pendingTiles.add(tile);
                    pendingPaths.add(pathFor(worldRoot, key));
                }
            }
            for (int index = 0; index < pendingKeys.size(); index++) {
                final Key key = pendingKeys.get(index);
                final CorrectionTile tile = pendingTiles.get(index);
                try {
                    PredictionTileCodec.writeAtomic(pendingPaths.get(index), new PredictionTileCodec.FileData(
                        key.lod(), key.tileX(), key.tileZ(), tile.storedRevision(), tile.validatedAtMillis(),
                        tile.presence(), tile.copyPatch(), tile.copyGeneratedChunkMask(),
                        tile.copyChunkRevisions(), tile.copyChunkValidatedAtMillis(),
                        tile.patchMode(), tile.baselineProfile(), tile.correctionProfile()
                    ));
                    synchronized (lock) {
                        // Mutations are excluded by the lifecycle lock during the write.
                        dirty.remove(key);
                    }
                } catch (final IOException e) {
                    // Keep it dirty; a later session-end flush can retry.
                }
            }
            final boolean journalDirty;
            synchronized (lock) {
                journalDirty = invalidationJournalDirty;
            }
            if (journalDirty) {
                persistInvalidations();
            }
            synchronized (lock) {
                lastFlushMillis = System.currentTimeMillis();
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    public void flushIfDue(final long nowMillis) {
        final boolean due;
        synchronized (lock) {
            due = (!dirty.isEmpty() || invalidationJournalDirty)
                && (lastFlushMillis == 0L || nowMillis - lastFlushMillis >= 30_000L);
        }
        if (due) {
            flush();
        }
    }

    public void clear() {
        lifecycleLock.lock();
        try {
            synchronized (lock) {
                tiles.clear();
                missingTiles.clear();
                dirty.clear();
                generation++;
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** Main thread, from the session tracker: binds corrections to the same identity as all other world storage. */
    public void onSessionChanged(final SessionGuard.Session session) {
        lifecycleLock.lock();
        try {
            if (!session.active()) {
                flush();
                clear();
                return;
            }
            synchronized (lock) {
                missingTiles.clear();
            }
            setNamespace(session.world());
        } finally {
            lifecycleLock.unlock();
        }
    }

    public void setNamespace(final WorldIdentity world) {
        lifecycleLock.lock();
        try {
            synchronized (lock) {
                if (this.world.equals(world)) {
                    return;
                }
            }
            flush();
            final Path nextRoot = WorldStorageMigration.directory(root, world, LOGGER);
            final Invalidations loaded = readInvalidations(nextRoot);
            synchronized (lock) {
                tiles.clear();
                missingTiles.clear();
                dirty.clear();
                generation++;
                this.world = world;
                this.worldRoot = nextRoot;
                invalidations.clear();
                invalidations.putAll(loaded.entries());
                invalidationFloorMillis = loaded.floor();
                pruneInvalidations(System.currentTimeMillis());
                invalidationJournalDirty = false;
                journalVersion++;
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    private Path pathFor(final Path rootSnapshot, final Key key) {
        return rootSnapshot.resolve(sanitize(key.dimension())).resolve("pred").resolve(Integer.toString(key.lod()))
            .resolve("t." + key.tileX() + "." + key.tileZ() + ".cfp");
    }

    private static boolean overlaps(final Key first, final Key second) {
        return first.dimension().equals(second.dimension()) && TileMath.overlaps(
            first.lod(), first.tileX(), first.tileZ(),
            second.lod(), second.tileX(), second.tileZ()
        );
    }

    private static boolean overlapsAny(final Collection<Key> areas, final Key candidate) {
        for (final Key area : areas) {
            if (area != null && overlaps(area, candidate)) {
                return true;
            }
        }
        return false;
    }

    /** Caller holds {@link #lock}. */
    private boolean invalidatedAfter(final Key key, final long validatedAtMillis) {
        if (validatedAtMillis <= 0L) {
            return false;
        }
        if (validatedAtMillis <= invalidationFloorMillis) {
            return true;
        }
        for (final Map.Entry<Key, Long> invalidation : invalidations.entrySet()) {
            if (invalidation.getValue() >= validatedAtMillis && overlaps(invalidation.getKey(), key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean covers(final Key area, final Key candidate) {
        return area.dimension().equals(candidate.dimension())
            && area.lod() >= candidate.lod()
            && overlaps(area, candidate);
    }

    /** Caller holds {@link #lock}. */
    private void pruneInvalidations(final long nowMillis) {
        final long oldestUseful = nowMillis - CORRECTION_REUSE_TTL_MS;
        invalidations.entrySet().removeIf(entry -> entry.getValue() < oldestUseful);
        if (invalidations.size() <= MAX_INVALIDATIONS) {
            return;
        }
        final long[] timestamps = new long[invalidations.size()];
        int index = 0;
        for (final Long value : invalidations.values()) {
            timestamps[index++] = value;
        }
        Arrays.sort(timestamps);
        final long cutoff = timestamps[invalidations.size() - MAX_INVALIDATIONS - 1];
        invalidationFloorMillis = Math.max(invalidationFloorMillis, cutoff);
        invalidations.entrySet().removeIf(entry -> entry.getValue() <= cutoff);
    }

    private void loadInvalidations() {
        final Path rootSnapshot;
        synchronized (lock) {
            rootSnapshot = worldRoot;
        }
        final Invalidations loaded = readInvalidations(rootSnapshot);
        synchronized (lock) {
            invalidations.clear();
            invalidations.putAll(loaded.entries());
            invalidationFloorMillis = loaded.floor();
            pruneInvalidations(System.currentTimeMillis());
            invalidationJournalDirty = false;
            journalVersion++;
        }
    }

    /** Reads the invalidation journal from disk without holding the state monitor. */
    private Invalidations readInvalidations(final Path rootSnapshot) {
        final Map<Key, Long> entries = new HashMap<>();
        long floor = 0L;
        final Path path = rootSnapshot.resolve("correction-invalidations.cfi");
        if (!Files.isRegularFile(path)) {
            return new Invalidations(floor, entries);
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            final int magic = in.readInt();
            final int version = in.readUnsignedByte();
            if (magic != 0x43464956 || (version != 1 && version != INVALIDATION_FORMAT_VERSION)) {
                throw new IOException("invalid correction invalidation header");
            }
            floor = version >= 2 ? in.readLong() : 0L;
            final int count = in.readInt();
            if (count < 0 || count > MAX_INVALIDATIONS) {
                throw new IOException("invalid correction invalidation count " + count);
            }
            for (int i = 0; i < count; i++) {
                final Key key = new Key(in.readUTF(), in.readUnsignedByte(), in.readInt(), in.readInt());
                if (key.lod() < 0 || key.lod() > TileMath.MAX_LOD) {
                    throw new IOException("invalid correction invalidation LOD " + key.lod());
                }
                entries.put(key, in.readLong());
            }
        } catch (final IOException e) {
            quarantine(path);
            entries.clear();
            floor = 0L;
        }
        return new Invalidations(floor, entries);
    }

    private void persistInvalidations() {
        final long version;
        final long floor;
        final List<Map.Entry<Key, Long>> entries;
        final Path rootSnapshot;
        synchronized (lock) {
            pruneInvalidations(System.currentTimeMillis());
            version = journalVersion;
            floor = invalidationFloorMillis;
            rootSnapshot = worldRoot;
            entries = new ArrayList<>(invalidations.entrySet());
        }
        final Path path = rootSnapshot.resolve("correction-invalidations.cfi");
        final Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        boolean written = false;
        try {
            Files.createDirectories(path.getParent());
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(0x43464956);
                out.writeByte(INVALIDATION_FORMAT_VERSION);
                out.writeLong(floor);
                out.writeInt(entries.size());
                for (final Map.Entry<Key, Long> entry : entries) {
                    out.writeUTF(entry.getKey().dimension());
                    out.writeByte(entry.getKey().lod());
                    out.writeInt(entry.getKey().tileX());
                    out.writeInt(entry.getKey().tileZ());
                    out.writeLong(entry.getValue());
                }
            }
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            written = true;
        } catch (final IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (final IOException ignored) {
                // Best effort cleanup; a stale temp file is never read as authoritative state.
            }
        }
        synchronized (lock) {
            if (written) {
                if (journalVersion == version) {
                    invalidationJournalDirty = false;
                }
            } else {
                invalidationJournalDirty = true;
            }
        }
    }

    private static String sanitize(final String value) {
        final String cleaned = value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.startsWith(".") ? "_" + cleaned.replaceFirst("^\\.+", "") : cleaned;
    }

    private record RegionTarget(Key key, int minTileChunkX, int minTileChunkZ) {
    }

    private record Invalidations(long floor, Map<Key, Long> entries) {
    }

    private static RegionTarget regionTarget(
        final String dimension, final int lod, final ChunkRegionSlice slice
    ) {
        if (dimension == null || slice == null || lod < 0 || lod > TileMath.MAX_LOD) {
            throw new IllegalArgumentException("invalid correction region target");
        }
        final int chunksPerTile = 16 << lod;
        final int minChunkX = slice.minChunkX();
        final int minChunkZ = slice.minChunkZ();
        final int maxChunkX = Math.addExact(minChunkX, slice.width() - 1);
        final int maxChunkZ = Math.addExact(minChunkZ, slice.height() - 1);
        final int tileX = Math.floorDiv(minChunkX, chunksPerTile);
        final int tileZ = Math.floorDiv(minChunkZ, chunksPerTile);
        if (Math.floorDiv(maxChunkX, chunksPerTile) != tileX
            || Math.floorDiv(maxChunkZ, chunksPerTile) != tileZ) {
            throw new IllegalArgumentException("summary region crosses a correction tile");
        }
        return new RegionTarget(
            new Key(dimension, lod, tileX, tileZ),
            Math.floorMod(minChunkX, chunksPerTile),
            Math.floorMod(minChunkZ, chunksPerTile)
        );
    }

    private static void quarantine(final Path path) {
        try {
            Files.move(path, path.resolveSibling(path.getFileName() + ".bad"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // Corrupt cache data is non-authoritative; the next patch can recreate it.
        }
    }
}
