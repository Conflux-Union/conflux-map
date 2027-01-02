package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.TerrainApi;
import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.cache.RegionDiskCache;
import cn.net.rms.confluxmap.core.cache.RegionFileCodec;
import cn.net.rms.confluxmap.core.cache.RegionFileWriter;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.ChunkSnapshotArrays;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldStorageMigration;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.logging.log4j.Logger;

/**
 * Merges third-party chunk-level terrain writes into the current world's map cache at
 * {@link SampleSource#IMPORTED} priority so locally captured or scanned data always wins.
 *
 * <p>Uses a dedicated single-thread worker (never the disk IO pool) so live-dimension
 * read-before-merge barriers ({@link RegionDiskCache#awaitRegionLoadedStrict}) can wait
 * on disk loads without risking pool starvation.
 */
public final class ExternalTerrainService implements TerrainApi {
    private static final long WAIT_POLL_MS = 25L;

    private record RegionBucketKey(DimensionId dimension, MapLayer layer, int regionX, int regionZ) {
    }

    private final SessionGuard guard;
    private final MapWorldService mapWorlds;
    private final RegionCacheService regionCaches;
    private final WorldMutationBus mutations;
    private final Path cacheRoot;
    private final Logger logger;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "ConfluxMap-ApiTerrain");
        thread.setDaemon(true);
        return thread;
    });

    public ExternalTerrainService(
        final SessionGuard guard,
        final MapWorldService mapWorlds,
        final RegionCacheService regionCaches,
        final WorldMutationBus mutations,
        final Path cacheRoot,
        final Logger logger
    ) {
        this.guard = Objects.requireNonNull(guard, "guard");
        this.mapWorlds = Objects.requireNonNull(mapWorlds, "mapWorlds");
        this.regionCaches = regionCaches;
        this.mutations = mutations == null ? new WorldMutationBus() : mutations;
        this.cacheRoot = cacheRoot;
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Override
    public CompletableFuture<TerrainWriteResult> writeChunks(final Collection<ExternalTerrainChunk> chunks) {
        if (chunks == null) {
            return CompletableFuture.completedFuture(
                new TerrainWriteResult(TerrainWriteResult.Status.INVALID, 0, 0)
            );
        }
        final List<ExternalTerrainChunk> copy = new ArrayList<>(chunks);
        if (copy.isEmpty()) {
            return CompletableFuture.completedFuture(
                new TerrainWriteResult(TerrainWriteResult.Status.APPLIED, 0, 0)
            );
        }
        final SessionGuard.Session boundSession = guard.current();
        if (!boundSession.active()) {
            return CompletableFuture.completedFuture(
                new TerrainWriteResult(TerrainWriteResult.Status.NO_SESSION, 0, copy.size())
            );
        }
        try {
            return CompletableFuture.supplyAsync(() -> executeBatch(copy, boundSession), worker);
        } catch (final RejectedExecutionException rejected) {
            return CompletableFuture.completedFuture(
                new TerrainWriteResult(TerrainWriteResult.Status.NO_SESSION, 0, copy.size())
            );
        }
    }

    public void shutdown() {
        worker.shutdown();
        try {
            worker.awaitTermination(2000L, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private TerrainWriteResult executeBatch(
        final List<ExternalTerrainChunk> chunks,
        final SessionGuard.Session boundSession
    ) {
        int accepted = 0;
        int skipped = 0;
        final Map<RegionBucketKey, List<ChunkSnapshot>> buckets = new LinkedHashMap<>();

        for (final ExternalTerrainChunk chunk : chunks) {
            if (chunk == null || chunk.dimensionId().isBlank()) {
                skipped++;
                continue;
            }
            final DimensionId dimension = DimensionId.parse(chunk.dimensionId());
            final MapLayer layer = resolveLayer(dimension, chunk.layer());
            final ChunkSnapshot snapshot = toSnapshot(chunk, boundSession.token());
            if (snapshot == null) {
                skipped++;
                continue;
            }
            final RegionBucketKey key = new RegionBucketKey(
                dimension, layer, chunk.chunkX() >> 4, chunk.chunkZ() >> 4
            );
            buckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(snapshot);
        }

        try {
            for (final Map.Entry<RegionBucketKey, List<ChunkSnapshot>> entry : buckets.entrySet()) {
                if (!isSessionCurrent(boundSession)) {
                    return new TerrainWriteResult(
                        TerrainWriteResult.Status.SESSION_CHANGED, accepted, skipped
                    );
                }
                final RegionBucketKey key = entry.getKey();
                final List<ChunkSnapshot> snapshots = entry.getValue();
                final int written;
                if (key.dimension().equals(boundSession.dimension())) {
                    written = writeLiveRegion(key, snapshots, boundSession);
                } else {
                    written = writeOffDimensionRegion(key, snapshots, boundSession);
                }
                if (written < 0) {
                    return new TerrainWriteResult(
                        TerrainWriteResult.Status.SESSION_CHANGED, accepted, skipped
                    );
                }
                accepted += written;
                skipped += (snapshots.size() - written);
            }
            return new TerrainWriteResult(TerrainWriteResult.Status.APPLIED, accepted, skipped);
        } catch (final Throwable t) {
            logger.warn("External terrain API write failed", t);
            if (t instanceof Error error) {
                throw error;
            }
            return new TerrainWriteResult(TerrainWriteResult.Status.FAILED, accepted, skipped);
        }
    }

    private int writeLiveRegion(
        final RegionBucketKey key,
        final List<ChunkSnapshot> snapshots,
        final SessionGuard.Session boundSession
    ) throws IOException {
        final RegionDiskCache disk = regionCaches == null
            ? null : regionCaches.ifCurrent(boundSession.token());
        final boolean persistentLayer = key.layer().type().persistent();
        if (disk != null && persistentLayer) {
            final CompletableFuture<Void> load = disk.awaitRegionLoadedStrict(
                key.layer().type(), key.regionX(), key.regionZ()
            );
            if (!awaitFuture(load, boundSession)) {
                return -1;
            }
        }
        final MapWorld world = mapWorlds.ifCurrent(boundSession.token());
        if (world == null) {
            return -1;
        }
        final List<ChunkDelta> deltas = new ArrayList<>(snapshots.size());
        int accepted = 0;
        for (final ChunkSnapshot snapshot : snapshots) {
            if (world.put(key.layer(), snapshot, SampleSource.IMPORTED)) {
                accepted++;
                deltas.add(ChunkDelta.fullColumn(snapshot.chunkX, snapshot.chunkZ));
            }
        }
        if (accepted > 0) {
            mutations.fireChunksChanged(
                boundSession.token(), boundSession.dimension(), key.layer(), deltas
            );
        }
        if (disk != null && persistentLayer && accepted > 0) {
            final CompletableFuture<Void> flush = disk.flushRegionIfDirty(
                key.layer().type(), key.regionX(), key.regionZ()
            );
            if (!awaitFuture(flush, boundSession)) {
                return -1;
            }
        }
        return accepted;
    }

    private int writeOffDimensionRegion(
        final RegionBucketKey key,
        final List<ChunkSnapshot> snapshots,
        final SessionGuard.Session boundSession
    ) throws IOException {
        if (cacheRoot == null || !key.layer().type().persistent()) {
            return 0;
        }
        final Path worldDir = WorldStorageMigration.directory(cacheRoot, boundSession.world(), logger);
        final Path file = worldDir.resolve(key.dimension().fileName())
            .resolve(key.layer().cacheId())
            .resolve(String.format("r.%d.%d.cfr", key.regionX(), key.regionZ()));

        final RegionFileCodec.RegionData incoming = buildRegionData(key, snapshots);
        synchronized (RegionFileWriter.lockFor(file)) {
            if (!isSessionCurrent(boundSession)) {
                return -1;
            }
            final RegionFileCodec.RegionData existing = readExisting(file, key);
            final RegionFileCodec.RegionData toWrite;
            final int written;
            if (existing == null) {
                toWrite = incoming;
                written = countImportedChunks(incoming);
            } else {
                int mergedCount = 0;
                RegionFileCodec.RegionData merged = null;
                final byte[] existingSource = existing.chunkSourceOrdinal();
                final byte[] incomingSource = incoming.chunkSourceOrdinal();
                final ChunkShell[] existingShells = existing.chunkShells();
                for (int chunkIndex = 0; chunkIndex < existingSource.length; chunkIndex++) {
                    if (SampleSource.byOrdinal(incomingSource[chunkIndex]) != SampleSource.IMPORTED) {
                        continue;
                    }
                    final SampleSource currentSource = SampleSource.byOrdinal(existingSource[chunkIndex]);
                    // Never overwrite any locally captured or scanned source, or a 2.5D shell.
                    if (currentSource.priority() > SampleSource.IMPORTED.priority()
                        || (existingShells != null && existingShells[chunkIndex] != null)) {
                        continue;
                    }
                    if (merged == null) {
                        merged = existing.copy(System.currentTimeMillis());
                    }
                    RegionFileCodec.copyChunkColumns(
                        incoming, merged,
                        chunkIndex % RegionColumns.CHUNKS,
                        chunkIndex / RegionColumns.CHUNKS
                    );
                    mergedCount++;
                }
                if (mergedCount == 0) {
                    return 0;
                }
                toWrite = merged;
                written = mergedCount;
            }
            if (!isSessionCurrent(boundSession)) {
                return -1;
            }
            if (!RegionFileWriter.writeAtomic(file, toWrite, key.layer().type().ordinal(), logger)) {
                throw new IOException("failed to persist external terrain region " + file);
            }
            return written;
        }
    }

    private RegionFileCodec.RegionData readExisting(
        final Path file,
        final RegionBucketKey key
    ) throws IOException {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            return RegionFileCodec.decodeWithFrame2Isolation(
                in, key.regionX(), key.regionZ(), key.layer().type().ordinal()
            ).data();
        } catch (final NoSuchFileException missing) {
            return null;
        } catch (final RegionFileCodec.RegionFileException e) {
            throw new IOException("existing region file is unreadable: " + file, e);
        }
    }

    private static RegionFileCodec.RegionData buildRegionData(
        final RegionBucketKey key,
        final List<ChunkSnapshot> snapshots
    ) {
        final int area = RegionColumns.SIZE * RegionColumns.SIZE;
        final short[] surfaceY = new short[area];
        Arrays.fill(surfaceY, ChunkSnapshot.NO_SURFACE);
        final String[] biomeId = new String[area];
        final byte[] fluidDepth = new byte[area];
        final int[] baseArgb = new int[area];
        final int[] xaeroBaseArgb = new int[area];
        final int[] tintArgb = new int[area];
        final int[] overlayArgb = new int[area];
        final int[] xaeroOverlayArgb = new int[area];
        final byte[] kind = new byte[area];
        final byte[] light = new byte[area];
        final byte[] chunkSource = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final int[] chunkUpdateSeconds = new int[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final long[] chunkSourceRevision = new long[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final int nowSeconds = (int) (System.currentTimeMillis() / 1000L);

        for (final ChunkSnapshot snapshot : snapshots) {
            final int localChunkX = snapshot.chunkX & 15;
            final int localChunkZ = snapshot.chunkZ & 15;
            final int chunkIndex = localChunkZ * RegionColumns.CHUNKS + localChunkX;
            chunkSource[chunkIndex] = (byte) SampleSource.IMPORTED.ordinal();
            chunkUpdateSeconds[chunkIndex] = nowSeconds;
            chunkSourceRevision[chunkIndex] = Long.MIN_VALUE;

            final int baseX = localChunkX * 16;
            final int baseZ = localChunkZ * 16;
            for (int z = 0; z < 16; z++) {
                final int from = z * 16;
                final int to = (baseZ + z) * RegionColumns.SIZE + baseX;
                System.arraycopy(snapshot.surfaceY, from, surfaceY, to, 16);
                System.arraycopy(snapshot.biomeId, from, biomeId, to, 16);
                System.arraycopy(snapshot.fluidDepth, from, fluidDepth, to, 16);
                System.arraycopy(snapshot.baseArgb, from, baseArgb, to, 16);
                System.arraycopy(snapshot.xaeroBaseArgb, from, xaeroBaseArgb, to, 16);
                System.arraycopy(snapshot.tintArgb, from, tintArgb, to, 16);
                System.arraycopy(snapshot.overlayArgb, from, overlayArgb, to, 16);
                System.arraycopy(snapshot.xaeroOverlayArgb, from, xaeroOverlayArgb, to, 16);
                System.arraycopy(snapshot.kind, from, kind, to, 16);
                System.arraycopy(snapshot.light, from, light, to, 16);
            }
        }
        return new RegionFileCodec.RegionData(
            key.regionX(), key.regionZ(), System.currentTimeMillis(),
            chunkSource, chunkUpdateSeconds, chunkSourceRevision,
            surfaceY, fluidDepth, kind, biomeId, baseArgb, xaeroBaseArgb,
            tintArgb, overlayArgb, xaeroOverlayArgb, light, null
        );
    }

    private static int countImportedChunks(final RegionFileCodec.RegionData data) {
        int count = 0;
        for (final byte source : data.chunkSourceOrdinal()) {
            if (SampleSource.byOrdinal(source) == SampleSource.IMPORTED) {
                count++;
            }
        }
        return count;
    }

    private boolean awaitFuture(
        final CompletableFuture<Void> future,
        final SessionGuard.Session boundSession
    ) throws IOException {
        while (true) {
            if (!isSessionCurrent(boundSession)) {
                return false;
            }
            try {
                future.get(WAIT_POLL_MS, TimeUnit.MILLISECONDS);
                return true;
            } catch (final TimeoutException ignored) {
                // Keep polling so session transitions abort promptly.
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (final ExecutionException e) {
                final Throwable cause = e.getCause() != null ? e.getCause() : e;
                throw new IOException("external terrain cache barrier failed: " + cause, cause);
            }
        }
    }

    private boolean isSessionCurrent(final SessionGuard.Session boundSession) {
        return mapWorlds.ifCurrent(boundSession.token()) != null;
    }

    private static MapLayer resolveLayer(
        final DimensionId dimension,
        final cn.net.rms.confluxmap.api.MapDataApi.ApiLayer requested
    ) {
        if (requested != null) {
            return ApiLayers.toCore(requested);
        }
        if (dimension.equals(DimensionId.NETHER)) {
            return MapLayer.NETHER_CEILING;
        }
        if (dimension.equals(DimensionId.END)) {
            return MapLayer.END_SURFACE;
        }
        return MapLayer.SURFACE;
    }

    static ChunkSnapshot toSnapshot(final ExternalTerrainChunk chunk, final long sessionToken) {
        final ChunkSnapshotArrays arrays = new ChunkSnapshotArrays();
        final int[] colors = chunk.colorArgb();
        final short[] heights = chunk.surfaceY();
        final byte[] lights = chunk.light();
        boolean anyValid = false;

        for (int i = 0; i < COLUMNS_PER_CHUNK; i++) {
            final int color = colors[i];
            final short height = heights[i];
            if ((color >>> 24) == 0 || height == NO_SURFACE) {
                arrays.surfaceY[i] = ChunkSnapshot.NO_SURFACE;
                arrays.kind[i] = (byte) SurfaceKind.UNKNOWN.ordinal();
                continue;
            }
            anyValid = true;
            final int opaque = color | 0xFF000000;
            arrays.surfaceY[i] = height;
            arrays.baseArgb[i] = opaque;
            arrays.xaeroBaseArgb[i] = opaque;
            // White (0xFFFFFFFF) is the identity tint for Argb.multiply(baseArgb, tintArgb).
            arrays.tintArgb[i] = 0xFFFFFFFF;
            arrays.overlayArgb[i] = 0;
            arrays.xaeroOverlayArgb[i] = 0;
            arrays.fluidDepth[i] = 0;
            arrays.kind[i] = (byte) SurfaceKind.LAND.ordinal();
            arrays.light[i] = lights == null
                ? (byte) 15
                : (byte) Math.max(0, Math.min(15, lights[i]));
        }
        if (!anyValid) {
            return null;
        }
        return arrays.toSnapshot(chunk.chunkX(), chunk.chunkZ(), sessionToken, Long.MIN_VALUE);
    }
}
