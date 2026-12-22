package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.predict.CorrectionTile;
import cn.net.rms.confluxmap.core.predict.MapSourceSelector;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.tile.BiomeTileKeys;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.ChunkViewport;
import java.util.Arrays;
import java.util.function.Supplier;

/**
 * The predicted-pixel alpha mask: for each chunk footprint of a predicted tile it decides
 * whether a real source - the live captured store, or the synchronized corrections - beats
 * the predicted pixel there, and clears the pixel ({@link Argb#TRANSPARENT}) when one does.
 * It also reads the local-authority viewport published by its owner (the server send-distance
 * snapshot inside which locally captured chunks keep painting regardless of the sync decision).
 *
 * <p>{@code realKey} is the predicted tile's real twin, its prediction suffix removed; a
 * biome suffix is stripped too, so the biome plane is masked against the same base store
 * the surface plane is.
 */
public final class RealCoverageMask {

    private final Supplier<MapWorld> currentWorld;
    private final Supplier<ChunkViewport> localAuthorityViewport;

    /** currentWorld supplies the live session's world; the store is looked up per layerId. */
    public RealCoverageMask(final Supplier<MapWorld> currentWorld) {
        this(currentWorld, () -> null);
    }

    /** Reads the local-authority viewport from its owner, typically {@code MapWorldService}. */
    public RealCoverageMask(
        final Supplier<MapWorld> currentWorld,
        final Supplier<ChunkViewport> localAuthorityViewport
    ) {
        this.currentWorld = currentWorld;
        this.localAuthorityViewport = localAuthorityViewport;
    }

    /**
     * Clears predicted pixels whose exact block footprint belongs to a real cached/live chunk.
     * Every supported LOD remains chunk-aligned: LOD0 has 16 pixels per chunk and LOD4 has one.
     */
    public void maskKnownRealPixels(final TileKey realKey, final int[] predictedPixels) {
        maskPredictedPixels(
            realKey, predictedPixels, null, CorrectionProfile.LEGACY_V1
        );
    }

    /**
     * Keeps prediction below available real sources while allowing newer synchronized chunks
     * through. The revision plane is chunk-granular: one cell per correction chunk at the
     * tile's LOD, because a chunk's pixels share a single source revision.
     */
    public void maskPredictedPixels(
        final TileKey realKey,
        final int[] predictedPixels,
        final CorrectionTile corrections,
        final CorrectionProfile profile
    ) {
        maskPredictedPixels(
            realKey,
            predictedPixels,
            corrections == null ? null : corrections.copyEvaluated(),
            corrections == null ? null : corrections.copyChunkSourceRevisions(),
            profile
        );
    }

    public void maskPredictedPixels(
        final TileKey realKey,
        final int[] predictedPixels,
        final byte[] syncEvaluated,
        final long[] syncChunkSourceRevisions,
        final CorrectionProfile profile
    ) {
        if (predictedPixels.length != RegionColumns.SIZE * RegionColumns.SIZE) {
            throw new IllegalArgumentException("predictedPixels must contain one 256x256 tile");
        }
        if (syncEvaluated != null && syncEvaluated.length != PatchCodec.MASK_BYTES) {
            throw new IllegalArgumentException("sync evaluated mask has the wrong length");
        }
        final int chunksPerTile = 16 << realKey.lod();
        if (syncChunkSourceRevisions != null
            && syncChunkSourceRevisions.length != chunksPerTile * chunksPerTile) {
            throw new IllegalArgumentException("sync chunk source revisions have the wrong length");
        }
        final MapWorld world = currentWorld.get();
        if (world == null
            || !realKey.world().equals(world.session().world())
            || !realKey.dimension().equals(world.session().dimension())) {
            return;
        }
        final MapLayer layer = MapLayer.parse(BiomeTileKeys.realLayerId(realKey.layerId()));
        final ColumnStore store = world.store(layer);
        final int pixelsPerChunk = 16 >> realKey.lod();
        final int baseChunkX = realKey.tileX() * chunksPerTile;
        final int baseChunkZ = realKey.tileZ() * chunksPerTile;
        final ChunkViewport localViewport = localAuthorityViewport.get();
        // Tile boundaries also align to the store's 16x16-chunk regions. A missing region has
        // no local pixels to mask, so high LODs need one map lookup per region rather than one
        // per world chunk (256 rather than 65,536 for an uncaptured LOD4 tile).
        for (int regionDz = 0; regionDz < chunksPerTile; regionDz += RegionColumns.CHUNKS) {
            for (int regionDx = 0; regionDx < chunksPerTile; regionDx += RegionColumns.CHUNKS) {
                final RegionColumns region = store.region(
                    (baseChunkX + regionDx) >> 4, (baseChunkZ + regionDz) >> 4
                );
                if (region == null) {
                    continue;
                }
                for (int localZ = 0; localZ < RegionColumns.CHUNKS; localZ++) {
                    final int chunkDz = regionDz + localZ;
                    for (int localX = 0; localX < RegionColumns.CHUNKS; localX++) {
                        final boolean localPresent = region.chunkSource(localX, localZ).isExplored();
                        if (!localPresent) {
                            continue;
                        }
                        final int chunkDx = regionDx + localX;
                        final int chunkX = baseChunkX + chunkDx;
                        final int chunkZ = baseChunkZ + chunkDz;
                        final boolean locallyAuthoritative = localViewport != null
                            && localViewport.contains(chunkX, chunkZ);
                        final long localRevision = region.chunkSourceRevision(localX, localZ);
                        final long syncChunkRevision = syncChunkSourceRevisions == null
                            ? MapSourceSelector.UNKNOWN_REVISION
                            : syncChunkSourceRevisions[chunkDz * chunksPerTile + chunkDx];
                        final int pixelX = chunkDx * pixelsPerChunk;
                        final int pixelZ = chunkDz * pixelsPerChunk;
                        // MapSourceSelector.syncWins returns false whenever syncEvaluated is false,
                        // so if sync cannot win for this chunk (or local authority overrides it),
                        // every pixel in the chunk footprint is unconditionally cleared.
                        final boolean syncCanWin = !locallyAuthoritative
                            && syncEvaluated != null
                            && MapSourceSelector.syncWins(
                                true, localRevision, true, syncChunkRevision, profile
                            );
                        if (!syncCanWin) {
                            for (int dz = 0; dz < pixelsPerChunk; dz++) {
                                final int start = (pixelZ + dz) * RegionColumns.SIZE + pixelX;
                                Arrays.fill(predictedPixels, start, start + pixelsPerChunk, Argb.TRANSPARENT);
                            }
                        } else {
                            for (int dz = 0; dz < pixelsPerChunk; dz++) {
                                final int row = (pixelZ + dz) * RegionColumns.SIZE;
                                for (int dx = 0; dx < pixelsPerChunk; dx++) {
                                    final int pixel = row + pixelX + dx;
                                    if ((syncEvaluated[pixel >>> 3] & (1 << (pixel & 7))) == 0) {
                                        predictedPixels[pixel] = Argb.TRANSPARENT;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
