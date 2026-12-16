package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import java.util.Arrays;

/**
 * 256x256 columns of map samples covering 16x16 chunks. Column arrays are
 * indexed {@code localZ * 256 + localX}; chunk-granular metadata (source,
 * update time) is indexed {@code chunkZ * 16 + chunkX} within the region.
 * All access to the data arrays must hold the instance monitor; readers
 * copy out under the lock (see {@link #copyChunkRows}).
 */
public final class RegionColumns {
    public static final int SIZE = 256;
    public static final int CHUNKS = 16;

    public final int regionX;
    public final int regionZ;

    private final short[] surfaceY = new short[SIZE * SIZE];
    private final String[] biomeId = new String[SIZE * SIZE];
    private final byte[] fluidDepth = new byte[SIZE * SIZE];
    private final int[] baseArgb = new int[SIZE * SIZE];
    private final int[] tintArgb = new int[SIZE * SIZE];
    private final int[] overlayArgb = new int[SIZE * SIZE];
    // Many layers capture identical colors for both styles. Split each plane on its first
    // difference under the region monitor, before overwriting the shared colors.
    private int[] xaeroBaseArgb = baseArgb;
    private int[] xaeroOverlayArgb = overlayArgb;
    private final byte[] kind = new byte[SIZE * SIZE];
    /** Block-light (0-15) per column; see {@link ChunkSnapshot#light}. Only read back by the SURFACE layer. */
    private final byte[] light = new byte[SIZE * SIZE];
    private final byte[] chunkSource = new byte[CHUNKS * CHUNKS];
    private final int[] chunkUpdateSeconds = new int[CHUNKS * CHUNKS];
    private final long[] chunkSourceRevision = new long[CHUNKS * CHUNKS];
    private volatile int version;

    public RegionColumns(final int regionX, final int regionZ) {
        this.regionX = regionX;
        this.regionZ = regionZ;
        Arrays.fill(surfaceY, ChunkSnapshot.NO_SURFACE);
        Arrays.fill(chunkSourceRevision, Long.MIN_VALUE);
    }

    /** Monotonic change counter; bumps on every accepted write. */
    public int version() {
        return version;
    }

    synchronized boolean putChunk(final ChunkSnapshot snapshot, final SampleSource source) {
        final int chunkLocalX = snapshot.chunkX & (CHUNKS - 1);
        final int chunkLocalZ = snapshot.chunkZ & (CHUNKS - 1);
        final int chunkIndex = chunkLocalZ * CHUNKS + chunkLocalX;
        final SampleSource existing = SampleSource.byOrdinal(chunkSource[chunkIndex]);
        if (!source.overrides(existing)) {
            return false;
        }
        return writeChunk(chunkLocalX, chunkLocalZ, chunkIndex, snapshot, source, existing);
    }

    /**
     * Merges a chunk loaded from the on-disk region cache. Higher-priority disk data still wins
     * over lower-priority in-memory data, while same-priority disk data only replaces the live
     * session's chunk when both sides carry comparable revisions and the disk copy is strictly
     * newer.
     */
    synchronized boolean putChunkFromDisk(final ChunkSnapshot snapshot, final SampleSource source) {
        final int chunkLocalX = snapshot.chunkX & (CHUNKS - 1);
        final int chunkLocalZ = snapshot.chunkZ & (CHUNKS - 1);
        final int chunkIndex = chunkLocalZ * CHUNKS + chunkLocalX;
        final SampleSource existing = SampleSource.byOrdinal(chunkSource[chunkIndex]);
        if (source.priority() < existing.priority()) {
            return false;
        }
        if (source.priority() == existing.priority()) {
            final long existingRevision = chunkSourceRevision[chunkIndex];
            if (snapshot.sourceRevision == Long.MIN_VALUE
                || existingRevision == Long.MIN_VALUE
                || snapshot.sourceRevision <= existingRevision) {
                return false;
            }
        }
        return writeChunk(chunkLocalX, chunkLocalZ, chunkIndex, snapshot, source, existing);
    }

    private boolean writeChunk(
        final int chunkLocalX,
        final int chunkLocalZ,
        final int chunkIndex,
        final ChunkSnapshot snapshot,
        final SampleSource source,
        final SampleSource existing
    ) {
        final int baseX = chunkLocalX * 16;
        final int baseZ = chunkLocalZ * 16;
        if (existing == source && chunkContentMatches(baseX, baseZ, snapshot)) {
            // Block updates below the captured surface re-mark chunks dirty forever; a
            // byte-identical recapture would bump the version and invalidate tiles for nothing.
            return false;
        }
        if (xaeroBaseArgb == baseArgb && !Arrays.equals(snapshot.baseArgb, snapshot.xaeroBaseArgb)) {
            xaeroBaseArgb = baseArgb.clone();
        }
        if (xaeroOverlayArgb == overlayArgb && !Arrays.equals(snapshot.overlayArgb, snapshot.xaeroOverlayArgb)) {
            xaeroOverlayArgb = overlayArgb.clone();
        }
        for (int z = 0; z < 16; z++) {
            final int rowFrom = z * 16;
            final int rowTo = (baseZ + z) * SIZE + baseX;
            System.arraycopy(snapshot.surfaceY, rowFrom, surfaceY, rowTo, 16);
            System.arraycopy(snapshot.biomeId, rowFrom, biomeId, rowTo, 16);
            System.arraycopy(snapshot.fluidDepth, rowFrom, fluidDepth, rowTo, 16);
            System.arraycopy(snapshot.baseArgb, rowFrom, baseArgb, rowTo, 16);
            if (xaeroBaseArgb != baseArgb) {
                System.arraycopy(snapshot.xaeroBaseArgb, rowFrom, xaeroBaseArgb, rowTo, 16);
            }
            System.arraycopy(snapshot.tintArgb, rowFrom, tintArgb, rowTo, 16);
            System.arraycopy(snapshot.overlayArgb, rowFrom, overlayArgb, rowTo, 16);
            if (xaeroOverlayArgb != overlayArgb) {
                System.arraycopy(snapshot.xaeroOverlayArgb, rowFrom, xaeroOverlayArgb, rowTo, 16);
            }
            System.arraycopy(snapshot.kind, rowFrom, kind, rowTo, 16);
            System.arraycopy(snapshot.light, rowFrom, light, rowTo, 16);
        }
        chunkSource[chunkIndex] = (byte) source.ordinal();
        chunkUpdateSeconds[chunkIndex] = (int) (System.currentTimeMillis() / 1000L);
        chunkSourceRevision[chunkIndex] = snapshot.sourceRevision;
        version++;
        return true;
    }

    /** Caller must hold the monitor: whether the chunk block already stores byte-identical content. */
    private boolean chunkContentMatches(final int baseX, final int baseZ, final ChunkSnapshot snapshot) {
        for (int z = 0; z < 16; z++) {
            final int from = z * 16;
            final int to = (baseZ + z) * SIZE + baseX;
            if (!Arrays.equals(surfaceY, to, to + 16, snapshot.surfaceY, from, from + 16)
                || !Arrays.equals(biomeId, to, to + 16, snapshot.biomeId, from, from + 16)
                || !Arrays.equals(fluidDepth, to, to + 16, snapshot.fluidDepth, from, from + 16)
                || !Arrays.equals(baseArgb, to, to + 16, snapshot.baseArgb, from, from + 16)
                || !Arrays.equals(xaeroBaseArgb, to, to + 16, snapshot.xaeroBaseArgb, from, from + 16)
                || !Arrays.equals(tintArgb, to, to + 16, snapshot.tintArgb, from, from + 16)
                || !Arrays.equals(overlayArgb, to, to + 16, snapshot.overlayArgb, from, from + 16)
                || !Arrays.equals(xaeroOverlayArgb, to, to + 16, snapshot.xaeroOverlayArgb, from, from + 16)
                || !Arrays.equals(kind, to, to + 16, snapshot.kind, from, from + 16)
                || !Arrays.equals(light, to, to + 16, snapshot.light, from, from + 16)) {
                return false;
            }
        }
        return true;
    }

    public synchronized SampleSource chunkSource(final int chunkLocalX, final int chunkLocalZ) {
        return SampleSource.byOrdinal(chunkSource[chunkLocalZ * CHUNKS + chunkLocalX]);
    }

    public synchronized int chunkUpdateSeconds(final int chunkLocalX, final int chunkLocalZ) {
        return chunkUpdateSeconds[chunkLocalZ * CHUNKS + chunkLocalX];
    }

    public synchronized long chunkSourceRevision(final int chunkLocalX, final int chunkLocalZ) {
        return chunkSourceRevision[chunkLocalZ * CHUNKS + chunkLocalX];
    }

    /** Count of chunks whose source priority is at least {@code min}. */
    public synchronized int countChunksAtLeast(final SampleSource min) {
        int n = 0;
        for (final byte b : chunkSource) {
            if (SampleSource.byOrdinal(b).priority() >= min.priority()) {
                n++;
            }
        }
        return n;
    }

    /**
     * Copy {@code rows} consecutive column rows starting at {@code startRow}
     * into caller-owned arrays, all of length {@code rows * 256}. Used by tile
     * composition and disk serialization to read a consistent snapshot without
     * holding the lock during downstream work.
     */
    public synchronized void copyChunkRows(
        final int startRow,
        final int rows,
        final short[] outSurfaceY,
        final String[] outBiomeId,
        final byte[] outFluidDepth,
        final int[] outBaseArgb,
        final int[] outXaeroBaseArgb,
        final int[] outTintArgb,
        final int[] outOverlayArgb,
        final int[] outXaeroOverlayArgb,
        final byte[] outKind,
        final byte[] outLight
    ) {
        copyRows(
            startRow, rows, 0,
            outSurfaceY, outBiomeId, outFluidDepth, outBaseArgb, outXaeroBaseArgb,
            outTintArgb, outOverlayArgb, outXaeroOverlayArgb, outKind, outLight
        );
    }

    /**
     * Caller-owned rendering snapshot, indexed in region coordinates. Only the requested
     * rows and planes are valid after a copy. The two terrain styles share the color buffers.
     */
    public static final class TileRows {
        public final byte[] kind = new byte[SIZE * SIZE];
        public final String[] biomeId = new String[SIZE * SIZE];
        public final short[] surfaceY = new short[SIZE * SIZE];
        public final byte[] fluidDepth = new byte[SIZE * SIZE];
        public final int[] baseArgb = new int[SIZE * SIZE];
        public final int[] tintArgb = new int[SIZE * SIZE];
        public final int[] overlayArgb = new int[SIZE * SIZE];
        public final byte[] light = new byte[SIZE * SIZE];
    }

    /** Flat biome maps need only the biome identifier and the unknown/void mask. */
    public synchronized void copyBiomeRows(final int startRow, final int rows, final TileRows out) {
        final int offset = startRow * SIZE;
        final int length = rows * SIZE;
        System.arraycopy(kind, offset, out.kind, offset, length);
        System.arraycopy(biomeId, offset, out.biomeId, offset, length);
    }

    /** Copy only the active style's terrain planes, under one lock for a consistent snapshot. */
    public synchronized void copyTerrainRows(
        final int startRow, final int rows, final boolean xaero, final TileRows out
    ) {
        final int offset = startRow * SIZE;
        final int length = rows * SIZE;
        System.arraycopy(kind, offset, out.kind, offset, length);
        System.arraycopy(surfaceY, offset, out.surfaceY, offset, length);
        System.arraycopy(fluidDepth, offset, out.fluidDepth, offset, length);
        System.arraycopy(xaero ? xaeroBaseArgb : baseArgb, offset, out.baseArgb, offset, length);
        System.arraycopy(tintArgb, offset, out.tintArgb, offset, length);
        System.arraycopy(xaero ? xaeroOverlayArgb : overlayArgb, offset, out.overlayArgb, offset, length);
        System.arraycopy(light, offset, out.light, offset, length);
    }

    /** Copies biome identifiers and chunk provenance for read-only location searches. */
    public synchronized void copyBiomeSearchData(
        final String[] outBiomeId,
        final byte[] outChunkSource
    ) {
        System.arraycopy(biomeId, 0, outBiomeId, 0, biomeId.length);
        System.arraycopy(chunkSource, 0, outChunkSource, 0, chunkSource.length);
    }

    /** Caller holds this region's monitor through one of the public copy methods. */
    private void copyRows(
        final int startRow,
        final int rows,
        final int destinationOffset,
        final short[] outSurfaceY,
        final String[] outBiomeId,
        final byte[] outFluidDepth,
        final int[] outBaseArgb,
        final int[] outXaeroBaseArgb,
        final int[] outTintArgb,
        final int[] outOverlayArgb,
        final int[] outXaeroOverlayArgb,
        final byte[] outKind,
        final byte[] outLight
    ) {
        final int sourceOffset = startRow * SIZE;
        final int length = rows * SIZE;
        System.arraycopy(surfaceY, sourceOffset, outSurfaceY, destinationOffset, length);
        System.arraycopy(biomeId, sourceOffset, outBiomeId, destinationOffset, length);
        System.arraycopy(fluidDepth, sourceOffset, outFluidDepth, destinationOffset, length);
        System.arraycopy(baseArgb, sourceOffset, outBaseArgb, destinationOffset, length);
        System.arraycopy(xaeroBaseArgb, sourceOffset, outXaeroBaseArgb, destinationOffset, length);
        System.arraycopy(tintArgb, sourceOffset, outTintArgb, destinationOffset, length);
        System.arraycopy(overlayArgb, sourceOffset, outOverlayArgb, destinationOffset, length);
        System.arraycopy(xaeroOverlayArgb, sourceOffset, outXaeroOverlayArgb, destinationOffset, length);
        System.arraycopy(kind, sourceOffset, outKind, destinationOffset, length);
        System.arraycopy(light, sourceOffset, outLight, destinationOffset, length);
    }

    /** Highest real surface at one column, or {@link ChunkSnapshot#NO_SURFACE} for unknown/void. */
    public synchronized short surfaceYAt(final int localX, final int localZ) {
        final int index = localZ * SIZE + localX;
        final byte surfaceKind = kind[index];
        return surfaceY[index] == ChunkSnapshot.NO_SURFACE
            || surfaceKind == SurfaceKind.UNKNOWN.ordinal()
            || surfaceKind == SurfaceKind.VOID.ordinal()
            ? ChunkSnapshot.NO_SURFACE
            : surfaceY[index];
    }

    /** Biome resource id at one column, or null where no snapshot ever wrote one. */
    public synchronized String biomeIdAt(final int localX, final int localZ) {
        return biomeId[localZ * SIZE + localX];
    }

    /**
     * Terrain height used by the detailed relief stencil. Land always uses its visible surface;
     * water/ice optionally expose the recorded floor so bathymetry can shade independently below
     * a flat water surface. Void/unknown columns carry no usable height - the same rule
     * {@link #surfaceYAt} applies - so legacy cached void columns (stored with a fabricated
     * pivot-relative Y before the capture writer switched to {@link ChunkSnapshot#NO_SURFACE})
     * shade as absent neighbors instead of fake cliffs.
     */
    public synchronized short reliefYAt(final int localX, final int localZ, final boolean bathymetry) {
        final int index = localZ * SIZE + localX;
        final short y = surfaceY[index];
        final byte surfaceKind = kind[index];
        if (y == ChunkSnapshot.NO_SURFACE
            || surfaceKind == SurfaceKind.UNKNOWN.ordinal()
            || surfaceKind == SurfaceKind.VOID.ordinal()) {
            return ChunkSnapshot.NO_SURFACE;
        }
        if (!bathymetry) {
            return y;
        }
        if (surfaceKind != SurfaceKind.WATER.ordinal() && surfaceKind != SurfaceKind.ICE.ordinal()) {
            return y;
        }
        final int floorY = y - (fluidDepth[index] & 0xFF);
        return floorY <= ChunkSnapshot.NO_SURFACE ? ChunkSnapshot.NO_SURFACE + 1 : (short) floorY;
    }

    /**
     * Copies one contiguous horizontal slice of relief heights (both visible surface and
     * bathymetry floor) under a single monitor acquisition so neighbor border rows never
     * straddle concurrent chunk writes.
     */
    public synchronized void copyReliefRow(
        final int localZ,
        final int fromX,
        final int endX,
        final int[] outSurface,
        final int[] outFloor,
        final int destOffset,
        final int noHeight
    ) {
        final int rowBase = localZ * SIZE;
        for (int x = fromX, dst = destOffset; x < endX; x++, dst++) {
            final int index = rowBase + x;
            final short y = surfaceY[index];
            final byte surfaceKind = kind[index];
            if (y == ChunkSnapshot.NO_SURFACE
                || surfaceKind == SurfaceKind.UNKNOWN.ordinal()
                || surfaceKind == SurfaceKind.VOID.ordinal()) {
                outSurface[dst] = noHeight;
                outFloor[dst] = noHeight;
                continue;
            }
            outSurface[dst] = y;
            if (surfaceKind == SurfaceKind.WATER.ordinal() || surfaceKind == SurfaceKind.ICE.ordinal()) {
                final int floorY = y - (fluidDepth[index] & 0xFF);
                outFloor[dst] = floorY <= ChunkSnapshot.NO_SURFACE
                    ? ChunkSnapshot.NO_SURFACE + 1
                    : (short) floorY;
            } else {
                outFloor[dst] = y;
            }
        }
    }

    /**
     * Copy every column row together with the chunk table (source + update time),
     * all under one lock, so a disk-cache flush captures a single consistent
     * point-in-time snapshot of the whole region instead of two separately-locked
     * reads that could straddle a concurrent {@link #putChunk}.
     */
    public synchronized int copyForFlush(
        final short[] outSurfaceY,
        final String[] outBiomeId,
        final byte[] outFluidDepth,
        final int[] outBaseArgb,
        final int[] outXaeroBaseArgb,
        final int[] outTintArgb,
        final int[] outOverlayArgb,
        final int[] outXaeroOverlayArgb,
        final byte[] outKind,
        final byte[] outLight,
        final byte[] outChunkSource,
        final int[] outChunkUpdateSeconds,
        final long[] outChunkSourceRevision
    ) {
        copyChunkRows(
            0, SIZE, outSurfaceY, outBiomeId, outFluidDepth,
            outBaseArgb, outXaeroBaseArgb, outTintArgb, outOverlayArgb, outXaeroOverlayArgb,
            outKind, outLight
        );
        System.arraycopy(chunkSource, 0, outChunkSource, 0, chunkSource.length);
        System.arraycopy(chunkUpdateSeconds, 0, outChunkUpdateSeconds, 0, chunkUpdateSeconds.length);
        System.arraycopy(chunkSourceRevision, 0, outChunkSourceRevision, 0, chunkSourceRevision.length);
        return version;
    }
}
