package cn.net.rms.confluxmap.core.backfill;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.ChunkSnapshotArrays;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.net.SummaryCodec;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/**
 * Assembles scanned Anvil summary columns into {@link ChunkSnapshot}s tagged
 * {@link SampleSource#REAL_SCAN}. Color semantics live in {@link McaColumnBaker};
 * this class owns the column bookkeeping: array orientation, void semantics,
 * and the {@code sourceRevision} contract — the MCA file's mtime, so the disk
 * cache can detect stale scans and sync arbitration can rank the chunk.
 */
public final class McaSnapshotConverter {
    private McaSnapshotConverter() {
    }

    /**
     * Converts one scanned summary region into snapshots for its generated
     * chunks. Only the LOD0 stride (all 256 columns per chunk) is accepted —
     * backfill always scans at full column density and lets tile composition
     * downsample. {@code biomeNamer} maps each column's stored cubiomes biome id
     * to its registry name, or returns null when the id is unknown.
     */
    public static List<ChunkSnapshot> toSnapshots(
        final SummaryCodec.SampledRegion region,
        final long sessionToken,
        final McaColumnBaker baker,
        final IntFunction<String> biomeNamer
    ) {
        if (region.sampleStride() != 1) {
            throw new IllegalArgumentException("backfill scans must use the full column stride");
        }
        final SummaryCodec.SampledChunk[] chunks = region.chunks();
        final List<ChunkSnapshot> out = new ArrayList<>(chunks.length);
        for (int index = 0; index < chunks.length; index++) {
            final SummaryCodec.SampledChunk chunk = chunks[index];
            if (!chunk.generated()) {
                continue;
            }
            final int chunkX = region.rx() * 16 + index % 16;
            final int chunkZ = region.rz() * 16 + index / 16;
            out.add(toSnapshot(
                chunk, chunkX, chunkZ, sessionToken, baker, region.sourceMcaMtimeMs(), biomeNamer
            ));
        }
        return out;
    }

    private static ChunkSnapshot toSnapshot(
        final SummaryCodec.SampledChunk chunk,
        final int chunkX,
        final int chunkZ,
        final long sessionToken,
        final McaColumnBaker baker,
        final long sourceRevision,
        final IntFunction<String> biomeNamer
    ) {
        final ChunkSnapshotArrays arrays = new ChunkSnapshotArrays();

        for (int z = 0; z < 16; z++) {
            final int row = z * 16;
            for (int x = 0; x < 16; x++) {
                final int index = row + x;
                final SummaryCodec.Column column = chunk.column(x, z);
                final SurfaceKind surfaceKind = SurfaceKind.byOrdinal(column.kind());
                arrays.kind[index] = (byte) surfaceKind.ordinal();
                arrays.biomeId[index] = biomeNamer.apply(column.biomeId());
                arrays.light[index] = (byte) column.blockLight();
                if (surfaceKind == SurfaceKind.VOID) {
                    arrays.surfaceY[index] = ChunkSnapshot.NO_SURFACE;
                    continue;
                }
                arrays.surfaceY[index] = (short) column.surfaceY();
                arrays.fluidDepth[index] = (byte) column.fluidDepth();
                final McaColumnBaker.Baked baked =
                    baker.bake(column, chunkX * 16 + x, chunkZ * 16 + z, column.biomeId());
                arrays.baseArgb[index] = baked.baseArgb();
                arrays.xaeroBaseArgb[index] = baked.xaeroBaseArgb();
                arrays.tintArgb[index] = baked.tintArgb();
                arrays.overlayArgb[index] = baked.overlayArgb();
                arrays.xaeroOverlayArgb[index] = baked.xaeroOverlayArgb();
            }
        }
        return arrays.toSnapshot(chunkX, chunkZ, sessionToken, sourceRevision);
    }
}
