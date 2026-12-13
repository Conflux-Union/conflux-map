package cn.net.rms.confluxmap.core.predict;

import cn.net.rms.confluxmap.core.model.TileKey;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * Bounded, exact native baselines independent of server corrections and their validation times.
 * Only directly sampled planes enter this cache; reduced child coverage must remain in the mip
 * cache, whose correction invalidation and freshness rules are deliberately separate. The bound
 * is a byte budget with plain LRU eviction: per-entry bytes are computed from the cached planes,
 * and budgets are sized on the measured per-entry worst case.
 */
public final class PredictionBaselineCache {
    /**
     * Measured worst case per entry (HotSpot Java 16, compressed oops): fixed planes 133,320 B,
     * plus both RLE planes raw at 66,584 B (fluid over 258^2 cells) and 65,552 B (biomes over
     * 256^2 pixels). Budgets are sized on this ceiling, not on the measured mean.
     */
    public static final long SAMPLE_ENTRY_BYTES = 265_456L;

    /** Key 64 + TileKey 40 + Planes 24 + 2x GuardedRle 24 bytes around the cached arrays. */
    private static final long ENTRY_OVERHEAD_BYTES = 176L;

    /** Effective serving identities a cache entry can be keyed under; {@code 0} is "no data". */
    public static final int ENGINE_NONE = 0;
    public static final int ENGINE_CPU = 1;
    public static final int ENGINE_GPU = 2;

    /**
     * The {@code servingEngine} dimension keeps CPU-reference and FP32-GPU planes apart: the two
     * backends agree only within the recalibrated drift bounds near waterlines, so a hit must
     * reconstruct planes the requesting session's own engine produced, never the other one's.
     */
    public record Key(
        TileKey tile, long token, long generation, long seed, int version,
        WorldPreset preset, FlatBaseline flat, QuadrantLayout quadrants, int netherY,
        int servingEngine
    ) {
    }

    record GuardedRle(byte[] data, boolean isRaw) {
    }

    /**
     * Compact baseline planes: preserves surface heights and kinds as raw shorts for zero-overhead
     * hillshading, while storing fluid depths and biomes in guarded run-length encoding.
     */
    public record Planes(short[] surfaceKind, GuardedRle fluidRle, GuardedRle biomeRle) {
        public void reconstruct(final BaselineGrid grid, final DerivedGrid derived) {
            PackedSurfacePlane.unpackPlane(surfaceKind, derived.surfaceY, derived.kind);
            decompressFluidZeroAlloc(fluidRle, derived.fluidDepth);
            decompressBiomesZeroAlloc(biomeRle, grid.biomeId);
        }
    }

    private final LinkedHashMap<Key, Planes> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long budgetBytes;

    public PredictionBaselineCache(final long budgetBytes) {
        if (budgetBytes <= 0) {
            throw new IllegalArgumentException("prediction baseline cache budget must be positive");
        }
        this.budgetBytes = budgetBytes;
    }

    /** One entry's live bytes: the fixed planes plus the two RLE arrays at their stored length. */
    static long sampleEntryBytes(final short[] surfaceKind, final GuardedRle fluid, final GuardedRle biome) {
        return ENTRY_OVERHEAD_BYTES
            + arrayBytes(surfaceKind.length, Short.BYTES)
            + arrayBytes(fluid.data().length, Byte.BYTES)
            + arrayBytes(biome.data().length, Byte.BYTES);
    }

    /** HotSpot array cost (compressed oops): 16-byte header, 8-byte alignment. */
    private static long arrayBytes(final int length, final int elementBytes) {
        final long raw = 16L + (long) length * elementBytes;
        return (raw + 7L) & ~7L;
    }

    public synchronized long budgetForTest() {
        return budgetBytes;
    }

    public synchronized void setBudget(final long budgetBytes) {
        this.budgetBytes = budgetBytes;
        trim();
    }

    public synchronized Planes get(final Key key) {
        return entries.get(key);
    }

    public synchronized void put(final Key key, final PredictionMipCache.Tile tile) {
        if (tile != null) {
            final GuardedRle fluidRle = compressWithGuard(tile.fluidDepth());
            final GuardedRle biomeRle = compressWithGuard(tile.biomes());
            entries.put(key, new Planes(tile.packedSurfaceKind(), fluidRle, biomeRle));
            trim();
        }
    }

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size() {
        return entries.size();
    }

    private void trim() {
        long used = 0L;
        for (final Planes planes : entries.values()) {
            used += entryBytes(planes);
        }
        final Iterator<Planes> lru = entries.values().iterator();
        while (used > budgetBytes && lru.hasNext()) {
            used -= entryBytes(lru.next());
            lru.remove();
        }
    }

    private static long entryBytes(final Planes planes) {
        return sampleEntryBytes(planes.surfaceKind(), planes.fluidRle(), planes.biomeRle());
    }

    static GuardedRle compressWithGuard(final byte[] input) {
        if (input == null || input.length == 0) {
            return new GuardedRle(new byte[0], false);
        }
        final int inputLen = input.length;
        final byte[] buf = new byte[inputLen];
        int outPos = 0;
        int i = 0;
        while (i < inputLen) {
            final byte b = input[i];
            int run = 1;
            while (i + run < inputLen && input[i + run] == b && run < 255) {
                run++;
            }
            if (outPos + 2 >= inputLen) {
                return new GuardedRle(input.clone(), true);
            }
            buf[outPos++] = (byte) run;
            buf[outPos++] = b;
            i += run;
        }
        return new GuardedRle(Arrays.copyOf(buf, outPos), false);
    }

    static void decompressBiomesZeroAlloc(final GuardedRle rle, final int[] outBiomes) {
        if (rle.isRaw()) {
            final int copyLen = Math.min(rle.data().length, BaselineGrid.PIXELS * BaselineGrid.PIXELS);
            for (int z = 0; z < BaselineGrid.PIXELS; z++) {
                final int rowOffset = z * BaselineGrid.PIXELS;
                for (int x = 0; x < BaselineGrid.PIXELS; x++) {
                    final int idx = rowOffset + x;
                    if (idx < copyLen) {
                        outBiomes[BaselineGrid.index(x, z)] = rle.data()[idx] & 0xFF;
                    }
                }
            }
            return;
        }
        final byte[] d = rle.data();
        int pos = 0;
        final int len = d.length & ~1; // enforce even length
        final int maxPixels = BaselineGrid.PIXELS * BaselineGrid.PIXELS;
        for (int i = 0; i < len && pos < maxPixels; i += 2) {
            final int run = d[i] & 0xFF;
            final int val = d[i + 1] & 0xFF;
            final int limit = Math.min(pos + run, maxPixels);
            while (pos < limit) {
                final int p = pos++;
                final int x = p & 255;
                final int z = p >>> 8;
                outBiomes[BaselineGrid.index(x, z)] = val;
            }
        }
    }

    static void decompressFluidZeroAlloc(final GuardedRle rle, final int[] outFluid) {
        if (rle.isRaw()) {
            final int copyLen = Math.min(rle.data().length, outFluid.length);
            for (int i = 0; i < copyLen; i++) {
                outFluid[i] = rle.data()[i] & 0xFF;
            }
            return;
        }
        final byte[] d = rle.data();
        int pos = 0;
        final int len = d.length & ~1;
        final int maxCells = outFluid.length;
        for (int i = 0; i < len && pos < maxCells; i += 2) {
            final int run = d[i] & 0xFF;
            final int val = d[i + 1] & 0xFF;
            final int limit = Math.min(pos + run, maxCells);
            while (pos < limit) {
                outFluid[pos++] = val;
            }
        }
    }
}
