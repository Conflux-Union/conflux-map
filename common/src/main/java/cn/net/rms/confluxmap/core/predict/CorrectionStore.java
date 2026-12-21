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
import java.util.Collection;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Session-scoped correction store with optional persistent tile files. */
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
    private WorldIdentity world = new WorldIdentity("local", "world");
    private Path worldRoot;
    private final Map<Key, CorrectionTile> tiles = new HashMap<>();
    private final Map<Key, Long> missingTiles = new LinkedHashMap<>();
    private final Map<Key, Boolean> dirty = new HashMap<>();
    private final Map<Key, Long> invalidations = new HashMap<>();
    /** Conservative floor when capacity evicts a still-reusable invalidation entry. */
    private long invalidationFloorMillis;
    private boolean invalidationJournalDirty;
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

    public synchronized CorrectionTile get(final DimensionId dimension, final int lod, final int tileX, final int tileZ) {
        return get(new Key(dimension.toString(), lod, tileX, tileZ));
    }

    /** Reads resident synchronized coverage without opening a file or creating an empty tile. */
    public synchronized byte[] loadedCoverage(final WorldIdentity identity, final DimensionId dimension,
                                       final int lod, final int x, final int z) {
        if (!world.equals(identity)) {
            return null;
        }
        final CorrectionTile tile = tiles.get(new Key(dimension.toString(), lod, x, z));
        return tile == null ? null : tile.copyEvaluated();
    }

    public synchronized CorrectionTile get(final Key key) {
        final CorrectionTile resident = tiles.get(key);
        if (resident != null) {
            return resident;
        }
        // A writer must recover any snapshot that appeared since the last read miss.
        final CorrectionTile persisted = loadPersisted(key);
        final CorrectionTile tile = persisted == null ? new CorrectionTile(key.lod()) : persisted;
        missingTiles.remove(key);
        tiles.put(key, tile);
        return tile;
    }

    /** Loads an existing tile, including progressive state, without creating a tile on a miss. */
    public synchronized CorrectionTile residentOrPersisted(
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
     * probes or reads a tile file, and never allocates a tile. A caller that gets
     * {@link MemoryState#UNKNOWN} must fall back to the worker-thread path instead of
     * discarding the tile's possible persisted committed state.
     */
    public synchronized MemoryLookup lookupResident(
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
        final CorrectionTile resident = tiles.get(key);
        if (resident != null) {
            return resident;
        }
        final long now = nanoClock.getAsLong();
        final Long retryAt = missingTiles.get(key);
        if (retryAt != null && now - retryAt < 0L) {
            return null;
        }
        missingTiles.remove(key);
        final CorrectionTile persisted = loadPersisted(key);
        if (persisted != null) {
            tiles.put(key, persisted);
            return persisted;
        }
        // Expiry lets files published outside this store become visible without probing each frame.
        if (missingTiles.size() >= MAX_MISSING_TILES) {
            final var oldest = missingTiles.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
        missingTiles.put(key, now + MISSING_TILE_RETRY_NANOS);
        return null;
    }

    private CorrectionTile loadPersisted(final Key key) {
        final Path path = pathFor(key);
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
            if (invalidatedAfter(key, tile.newestValidatedAtMillis())) {
                tile.invalidateValidation();
            }
            return tile;
        } catch (final IOException | ProtoException e) {
            quarantine(path);
            return null;
        }
    }

    public synchronized boolean apply(
        final Key key, final long revision, final byte[] presence, final PatchCodec.Patch patch
    ) {
        return apply(key, revision, presence, patch, 0L);
    }

    public synchronized boolean apply(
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

    public synchronized boolean apply(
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

    public synchronized boolean apply(
        final Key key,
        final long revision,
        final byte[] presence,
        final PatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        final CorrectionTile tile = get(key);
        final boolean changed = tile.applyPatch(
            revision, presence, patch, patchMode, baselineProfile, validatedAtMillis,
            correctionProfile
        );
        if (changed) {
            dirty.put(key, Boolean.TRUE);
        }
        return changed;
    }

    public synchronized boolean applyRegionSlice(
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

    public synchronized boolean applyRegionSlice(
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

    public synchronized boolean applyRegionSlice(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final ChunkPatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        final RegionTarget target = regionTarget(dimension, lod, slice);
        final CorrectionTile tile = get(target.key());
        final boolean changed = tile.applyRegionSlice(
            target.minTileChunkX(), target.minTileChunkZ(), patch,
            patchMode, baselineProfile, validatedAtMillis, correctionProfile
        );
        if (changed) {
            dirty.put(target.key(), Boolean.TRUE);
        }
        return changed;
    }

    public synchronized boolean validateRegionSlice(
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

    public synchronized boolean validateRegionSlice(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long revision,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        final RegionTarget target = regionTarget(dimension, lod, slice);
        final CorrectionTile tile = residentOrPersisted(target.key());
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

    public synchronized long regionSliceRevision(
        final String dimension, final int lod, final ChunkRegionSlice slice
    ) {
        final RegionTarget target = regionTarget(dimension, lod, slice);
        final CorrectionTile tile = residentOrPersisted(target.key());
        return tile == null ? Long.MIN_VALUE : tile.regionSliceRevision(
            target.minTileChunkX(), target.minTileChunkZ(), slice
        );
    }

    public synchronized long regionSliceRevision(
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

    public synchronized long regionSliceRevision(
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

    public synchronized boolean regionSliceFreshAt(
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

    public synchronized boolean regionSliceFreshAt(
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

    public synchronized boolean regionSliceFreshAt(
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
    public synchronized ChunkRegionSlice trimFreshRegionSlice(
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
    public synchronized boolean invalidateRegionSlice(
        final String dimension, final int lod, final ChunkRegionSlice slice
    ) {
        return invalidateRegionSlices(dimension, lod, List.of(slice));
    }

    /** Invalidates one network invalidation batch with a single journal rewrite. */
    public synchronized boolean invalidateRegionSlices(
        final String dimension, final int lod, final java.util.Collection<ChunkRegionSlice> slices
    ) {
        return invalidateRegionBatch(dimension, lod, slices, true);
    }

    /** Batch transient invalidation; journal persistence is deferred to the periodic flush. */
    public synchronized boolean invalidateRegionSliceTransientBatch(
        final String dimension, final int lod, final java.util.Collection<ChunkRegionSlice> slices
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
        final List<ChunkRegionSlice> valid = new java.util.ArrayList<>(slices.size());
        for (final ChunkRegionSlice slice : slices) {
            if (slice != null) {
                regionTarget(dimension, lod, slice);
                valid.add(slice);
            }
        }
        if (valid.isEmpty()) {
            return false;
        }
        final long now = System.currentTimeMillis();
        final boolean changed = invalidateResidentRegionSlices(dimension, valid);
        for (final ChunkRegionSlice slice : valid) {
            recordRegionInvalidationAreas(dimension, slice, now);
        }
        if (persistNow) {
            persistInvalidations();
        } else {
            invalidationJournalDirty = true;
        }
        return changed;
    }

    /** One pass over resident tiles for a whole network invalidation batch. */
    private boolean invalidateResidentRegionSlices(
        final String dimension, final java.util.Collection<ChunkRegionSlice> slices
    ) {
        final Map<Long, java.util.List<ChunkRegionSlice>> byRegion = new java.util.HashMap<>();
        for (final ChunkRegionSlice slice : slices) {
            byRegion.computeIfAbsent(regionKey(slice.regionX(), slice.regionZ()),
                ignored -> new java.util.ArrayList<>()).add(slice);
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
                    final java.util.List<ChunkRegionSlice> candidates =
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
    public synchronized boolean validate(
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

    public synchronized boolean validate(
        final Key key,
        final long revision,
        final byte[] presence,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        final CorrectionTile tile = residentOrPersisted(key);
        if (tile == null || tile.correctionProfile() != correctionProfile) {
            return false;
        }
        final boolean changed = tile.validate(revision, presence, validatedAtMillis);
        if (changed) {
            dirty.put(key, Boolean.TRUE);
        }
        return changed;
    }

    /** Applies an ephemeral progressive scan overlay; it is intentionally not persisted. */
    public synchronized boolean applyPartial(
        final Key key, final byte[] presence, final PatchCodec.Patch patch
    ) {
        return get(key).applyPartial(presence, patch);
    }

    /** Invalidates every loaded correction overlapping an invalidated tile at any LOD. */
    public synchronized boolean invalidateCoverage(final Key area) {
        return invalidateCoverages(List.of(area));
    }

    /** Applies one bounded server invalidation batch and persists its journal once. */
    public synchronized boolean invalidateCoverages(final Collection<Key> areas) {
        if (areas == null || areas.isEmpty()) {
            return false;
        }
        for (final Map.Entry<Key, CorrectionTile> entry : tiles.entrySet()) {
            if (overlapsAny(areas, entry.getKey()) && entry.getValue().invalidateValidation()) {
                dirty.put(entry.getKey(), Boolean.TRUE);
            }
        }
        final long now = System.currentTimeMillis();
        final java.util.List<Key> valid = new java.util.ArrayList<>();
        for (final Key area : areas) {
            if (area != null) {
                valid.add(area);
            }
        }
        if (valid.isEmpty()) {
            return false;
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
        persistInvalidations();
        return true;
    }

    public synchronized void flush() {
        for (final Key key : dirty.keySet().toArray(new Key[0])) {
            final CorrectionTile tile = tiles.get(key);
            try {
                PredictionTileCodec.writeAtomic(pathFor(key), new PredictionTileCodec.FileData(
                    key.lod(), key.tileX(), key.tileZ(), tile.storedRevision(), tile.validatedAtMillis(),
                    tile.presence(), tile.copyPatch(), tile.copyGeneratedChunkMask(),
                    tile.copyChunkRevisions(), tile.copyChunkValidatedAtMillis(),
                    tile.patchMode(), tile.baselineProfile(), tile.correctionProfile()
                ));
                dirty.remove(key);
            } catch (final IOException e) {
                // Keep it dirty; a later session-end flush can retry.
            }
        }
        if (invalidationJournalDirty) {
            persistInvalidations();
        }
        lastFlushMillis = System.currentTimeMillis();
    }

    public synchronized void flushIfDue(final long nowMillis) {
        if ((!dirty.isEmpty() || invalidationJournalDirty)
            && (lastFlushMillis == 0L || nowMillis - lastFlushMillis >= 30_000L)) {
            flush();
        }
    }

    public synchronized void clear() {
        tiles.clear();
        missingTiles.clear();
        dirty.clear();
    }

    /** Main thread, from the session tracker: binds corrections to the same identity as all other world storage. */
    public synchronized void onSessionChanged(final SessionGuard.Session session) {
        if (!session.active()) {
            flush();
            clear();
            return;
        }
        missingTiles.clear();
        setNamespace(session.world());
    }

    public synchronized void setNamespace(final WorldIdentity world) {
        if (this.world.equals(world)) {
            return;
        }
        flush();
        clear();
        this.world = world;
        this.worldRoot = WorldStorageMigration.directory(root, world, LOGGER);
        loadInvalidations();
    }

    private Path pathFor(final Key key) {
        return worldRoot.resolve(sanitize(key.dimension())).resolve("pred").resolve(Integer.toString(key.lod()))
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

    private Path invalidationPath() {
        return worldRoot.resolve("correction-invalidations.cfi");
    }

    private void loadInvalidations() {
        invalidations.clear();
        invalidationFloorMillis = 0L;
        invalidationJournalDirty = false;
        final Path path = invalidationPath();
        if (!Files.isRegularFile(path)) {
            return;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            final int magic = in.readInt();
            final int version = in.readUnsignedByte();
            if (magic != 0x43464956 || (version != 1 && version != INVALIDATION_FORMAT_VERSION)) {
                throw new IOException("invalid correction invalidation header");
            }
            invalidationFloorMillis = version >= 2 ? in.readLong() : 0L;
            final int count = in.readInt();
            if (count < 0 || count > MAX_INVALIDATIONS) {
                throw new IOException("invalid correction invalidation count " + count);
            }
            for (int i = 0; i < count; i++) {
                final Key key = new Key(in.readUTF(), in.readUnsignedByte(), in.readInt(), in.readInt());
                if (key.lod() < 0 || key.lod() > TileMath.MAX_LOD) {
                    throw new IOException("invalid correction invalidation LOD " + key.lod());
                }
                invalidations.put(key, in.readLong());
            }
            pruneInvalidations(System.currentTimeMillis());
        } catch (final IOException e) {
            quarantine(path);
            invalidations.clear();
        }
    }

    private void persistInvalidations() {
        final Path path = invalidationPath();
        final Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            pruneInvalidations(System.currentTimeMillis());
            Files.createDirectories(path.getParent());
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(0x43464956);
                out.writeByte(INVALIDATION_FORMAT_VERSION);
                out.writeLong(invalidationFloorMillis);
                out.writeInt(invalidations.size());
                for (final Map.Entry<Key, Long> entry : invalidations.entrySet()) {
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
            invalidationJournalDirty = false;
        } catch (final IOException e) {
            invalidationJournalDirty = true;
            try {
                Files.deleteIfExists(tmp);
            } catch (final IOException ignored) {
                // Best effort cleanup; a stale temp file is never read as authoritative state.
            }
        }
    }

    private static String sanitize(final String value) {
        final String cleaned = value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.startsWith(".") ? "_" + cleaned.replaceFirst("^\\.+", "") : cleaned;
    }

    private record RegionTarget(Key key, int minTileChunkX, int minTileChunkZ) {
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
