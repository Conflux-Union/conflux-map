package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import java.util.Arrays;

/**
 * 256x256 columns of map samples covering 16x16 chunks. Column arrays are
 * indexed {@code localZ * 256 + localX}; chunk-granular metadata (source,
 * update time, multi-layer 2.5D shell, and Y envelope) is indexed
 * {@code chunkZ * 16 + chunkX} within the region. All access to the data
 * arrays must hold the instance monitor; readers copy out under the lock
 * (see {@link #copyChunkRows}).
 */
public final class RegionColumns {
    public static final int SIZE = 256;
    public static final int CHUNKS = 16;

    /**
     * Disk-backed 2.5D Frame 2 hydration state (Section 3.1).
     * Cleanly separates "never hydrated yet" ({@link #NOT_LOADED}) from "confirmed absent on disk"
     * ({@link #ABSENT_ON_DISK}) and "corrupt Frame 2 awaiting rewrite" ({@link #CORRUPT_FALLBACK}).
     */
    public enum ShellLoadState {
        ABSENT_ON_DISK,
        NOT_LOADED,
        LOADED,
        CORRUPT_FALLBACK
    }

    /** Atomic point-in-time flush metadata returned by {@link #copyForFlush}. */
    public record FlushSnapshot(int version, ShellLoadState shellLoadState) {
    }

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
    private final ChunkShell[] chunkShells = new ChunkShell[CHUNKS * CHUNKS];
    private final short[] chunkMinY = new short[CHUNKS * CHUNKS];
    private final short[] chunkMaxY = new short[CHUNKS * CHUNKS];
    private int regionMinY = Integer.MAX_VALUE;
    private int regionMaxY = Integer.MIN_VALUE;
    private long shellEstimatedBytes;
    private volatile ShellLoadState shellLoadState = ShellLoadState.ABSENT_ON_DISK;
    private volatile int version;

    public RegionColumns(final int regionX, final int regionZ) {
        this.regionX = regionX;
        this.regionZ = regionZ;
        Arrays.fill(surfaceY, ChunkSnapshot.NO_SURFACE);
        Arrays.fill(chunkSourceRevision, Long.MIN_VALUE);
        Arrays.fill(chunkMinY, ChunkSnapshot.NO_SURFACE);
        Arrays.fill(chunkMaxY, ChunkSnapshot.NO_SURFACE);
    }

    /** Monotonic change counter; bumps on every accepted write. */
    public int version() {
        return version;
    }

    public ShellLoadState shellLoadState() {
        return shellLoadState;
    }

    public synchronized long shellEstimatedBytes() {
        return shellEstimatedBytes;
    }

    public synchronized ChunkShell chunkShell(final int chunkLocalX, final int chunkLocalZ) {
        return chunkShells[chunkLocalZ * CHUNKS + chunkLocalX];
    }

    public synchronized boolean chunkYBounds(final int chunkLocalX, final int chunkLocalZ, final int[] outMinMax) {
        final int idx = chunkLocalZ * CHUNKS + chunkLocalX;
        if (chunkMinY[idx] == ChunkSnapshot.NO_SURFACE) {
            return false;
        }
        outMinMax[0] = chunkMinY[idx];
        outMinMax[1] = chunkMaxY[idx];
        return true;
    }

    public synchronized boolean regionYBounds(final int[] outMinMax) {
        if (regionMinY > regionMaxY) {
            return false;
        }
        outMinMax[0] = regionMinY;
        outMinMax[1] = regionMaxY;
        return true;
    }

    /** True when this chunk slot has either explored v7 columns or a populated 2.5D shell. */
    public synchronized boolean isChunkExplored(final int chunkLocalX, final int chunkLocalZ) {
        final int idx = chunkLocalZ * CHUNKS + chunkLocalX;
        return SampleSource.byOrdinal(chunkSource[idx]).isExplored() || chunkShells[idx] != null;
    }

    /**
     * Merges a live-captured {@link ChunkShell} into one chunk slot without touching or delaying
     * the 2D v7 planes. Writes {@code [oldMinY, oldMaxY, newMinY, newMaxY]} into
     * {@code outOldNewBounds4} when non-null (using {@link ChunkSnapshot#NO_SURFACE} when empty).
     *
     * @return {@code true} if the stored shell changed (and {@link #version} was incremented)
     */
    public synchronized boolean putChunkShell(
        final int chunkLocalX,
        final int chunkLocalZ,
        final ChunkShell shell,
        final int[] outOldNewBounds4
    ) {
        if (shell == null) {
            return false;
        }
        final int chunkIndex = chunkLocalZ * CHUNKS + chunkLocalX;
        final short oldMin = chunkMinY[chunkIndex];
        final short oldMax = chunkMaxY[chunkIndex];
        if (outOldNewBounds4 != null && outOldNewBounds4.length >= 4) {
            outOldNewBounds4[0] = oldMin;
            outOldNewBounds4[1] = oldMax;
            outOldNewBounds4[2] = oldMin;
            outOldNewBounds4[3] = oldMax;
        }
        final ChunkShell existing = chunkShells[chunkIndex];
        if (existing != null) {
            final int incPri = shell.shellSource().priority();
            final int extPri = existing.shellSource().priority();
            if (incPri < extPri) {
                return false;
            }
            if (incPri == extPri
                && shell.shellSource() == existing.shellSource()
                && shell.shellRevision() < existing.shellRevision()) {
                return false;
            }
            if (existing.shellSource() == shell.shellSource()
                && existing.contentEquals(shell)) {
                return false;
            }
        }
        setChunkShellLocked(chunkIndex, shell);
        updateChunkYEnvelopeFromShellOrColumnsLocked(chunkIndex);
        recomputeRegionYBoundsLocked();
        if (outOldNewBounds4 != null && outOldNewBounds4.length >= 4) {
            outOldNewBounds4[2] = chunkMinY[chunkIndex];
            outOldNewBounds4[3] = chunkMaxY[chunkIndex];
        }
        version++;
        return true;
    }

    /**
     * Records the disk Frame 2 availability observed by 2D {@code decodeColumnsOnly}.
     * Only upgrades {@link ShellLoadState#ABSENT_ON_DISK} -> {@link ShellLoadState#NOT_LOADED}
     * so already-hydrated or fallback states are never regressed. Never bumps {@link #version}.
     */
    public synchronized void markDiskShellPresence(final boolean hasSurfaceShellOnDisk) {
        if (hasSurfaceShellOnDisk && shellLoadState == ShellLoadState.ABSENT_ON_DISK) {
            shellLoadState = ShellLoadState.NOT_LOADED;
        }
    }

    /**
     * Transitions this region to {@link ShellLoadState#CORRUPT_FALLBACK} after Frame 2 corruption
     * and explicitly increments {@link #version} so the next flush rewrites a clean v8 file.
     */
    public synchronized void markShellCorruptFallback() {
        if (shellLoadState != ShellLoadState.CORRUPT_FALLBACK) {
            shellLoadState = ShellLoadState.CORRUPT_FALLBACK;
        }
        version++;
    }

    /**
     * Applies post-flush state transitions (Section 3.1 rules c/d/f):
     * <ul>
     *   <li>{@code NOT_LOADED} stays {@code NOT_LOADED} (disk Frame 2 was preserved on the flush copy
     *       only; memory shells were NOT hydrated).</li>
     *   <li>{@code ABSENT_ON_DISK} becomes {@code LOADED} once written with shells.</li>
     *   <li>{@code CORRUPT_FALLBACK} recovers to {@code LOADED} or {@code ABSENT_ON_DISK} without an
     *       extra {@code version++}.</li>
     * </ul>
     */
    public synchronized void onFlushSucceeded(final ShellLoadState copiedState, final boolean wroteShells) {
        if (copiedState == ShellLoadState.ABSENT_ON_DISK
            && wroteShells
            && shellLoadState == ShellLoadState.ABSENT_ON_DISK) {
            shellLoadState = ShellLoadState.LOADED;
        } else if (copiedState == ShellLoadState.CORRUPT_FALLBACK
            && shellLoadState == ShellLoadState.CORRUPT_FALLBACK) {
            shellLoadState = wroteShells ? ShellLoadState.LOADED : ShellLoadState.ABSENT_ON_DISK;
        }
    }

    /**
     * Hydrates lazily decoded Frame 2 shells into memory without touching any v7 column plane and
     * without bumping {@link #version} (Section 3.2.2). Existing shells of strictly higher priority
     * or newer same-source revision (e.g. {@code REAL_LIVE} captured while Frame 2 was loading) are
     * preserved.
     *
     * @return number of chunks whose shell slot was populated or upgraded
     */
    public synchronized int mergeDiskShells(final ChunkShell[] diskShells, final ShellLoadState targetState) {
        int merged = 0;
        if (diskShells != null) {
            for (int i = 0; i < CHUNKS * CHUNKS; i++) {
                final ChunkShell incoming = diskShells[i];
                if (incoming == null) {
                    continue;
                }
                final ChunkShell existing = chunkShells[i];
                if (existing != null && !shouldShellReplace(existing, incoming.shellSource(), incoming.shellRevision())) {
                    continue;
                }
                // Also protect a newer or higher-priority live K=1 chunk written while NOT_LOADED,
                // using the exact same single source of truth as writeChunk (shouldClearExistingShell)
                // so real disk shells are never dropped solely because K=1 ticked later than the shell.
                if (existing == null) {
                    final SampleSource liveChunkSrc = SampleSource.byOrdinal(chunkSource[i]);
                    if (shouldClearExistingShell(incoming, liveChunkSrc, chunkSourceRevision[i])) {
                        continue;
                    }
                }
                setChunkShellLocked(i, incoming);
                updateChunkYEnvelopeFromShellOrColumnsLocked(i);
                merged++;
            }
            if (merged > 0) {
                recomputeRegionYBoundsLocked();
            }
        }
        shellLoadState = targetState;
        return merged;
    }

    /**
     * Strictly uses {@link SampleSource#priority()} (never {@link Enum#ordinal()}) and same-source
     * revision to decide whether an incoming write supersedes an existing shell (Section 3.2.4).
     */
    public static boolean shouldClearExistingShell(
        final ChunkShell existing,
        final SampleSource incomingSource,
        final long incomingRevision
    ) {
        // Live client capture updates 2D K=1 snapshots and 2.5D ChunkShells on two separate
        // async pipelines; a live K=1 snapshot (snapshot.shell == null) must never wipe an
        // existing REAL_LIVE or REAL_CACHED shell back to K=1 fallback while sliced shell
        // capture is in flight (which causes visible flickering between shells and K=1 pillars).
        if (incomingSource == SampleSource.REAL_LIVE
            && (existing.shellSource() == SampleSource.REAL_LIVE
                || existing.shellSource() == SampleSource.REAL_CACHED
                || existing.shellSource() == SampleSource.REAL_SCAN)) {
            return false;
        }
        final int incPri = incomingSource.priority();
        final int extPri = existing.shellSource().priority();
        if (incPri > extPri) {
            return true;
        }
        return incomingSource == existing.shellSource()
            && incomingRevision != Long.MIN_VALUE
            && incomingRevision > existing.shellRevision();
    }

    public static boolean shouldShellReplace(
        final ChunkShell existing,
        final SampleSource incomingSource,
        final long incomingRevision
    ) {
        final int incPri = incomingSource.priority();
        final int extPri = existing.shellSource().priority();
        if (incPri > extPri) {
            return true;
        }
        if (incPri < extPri) {
            return false;
        }
        if (incomingSource != existing.shellSource()) {
            return false;
        }
        return incomingRevision > existing.shellRevision();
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
     * Merges a chunk loaded from the on-disk region cache. Disk data only fills a lower-priority
     * chunk; a same-priority chunk in memory wins regardless of revisions, which are game time
     * and run backwards after a world rollback.
     */
    synchronized boolean putChunkFromDisk(final ChunkSnapshot snapshot, final SampleSource source) {
        final int chunkLocalX = snapshot.chunkX & (CHUNKS - 1);
        final int chunkLocalZ = snapshot.chunkZ & (CHUNKS - 1);
        final int chunkIndex = chunkLocalZ * CHUNKS + chunkLocalX;
        final SampleSource existing = SampleSource.byOrdinal(chunkSource[chunkIndex]);
        if (source.priority() <= existing.priority()) {
            return false;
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
        final ChunkShell existingShell = chunkShells[chunkIndex];
        final ChunkShell resolvedShell;
        if (snapshot.shell != null) {
            if (existingShell != null
                && existingShell.shellSource().priority() > snapshot.shell.shellSource().priority()) {
                resolvedShell = existingShell;
            } else {
                resolvedShell = snapshot.shell;
            }
        } else if (existingShell != null) {
            resolvedShell = shouldClearExistingShell(existingShell, source, snapshot.sourceRevision)
                ? null
                : existingShell;
        } else {
            resolvedShell = null;
        }

        final int baseX = chunkLocalX * 16;
        final int baseZ = chunkLocalZ * 16;
        if (existing == source && chunkContentMatches(baseX, baseZ, chunkIndex, snapshot, resolvedShell)) {
            // Block updates below the captured surface re-mark chunks dirty forever; a
            // byte-identical recapture (including shell content) would bump the version for nothing.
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
        setChunkShellLocked(chunkIndex, resolvedShell);
        updateChunkYEnvelopeFromShellOrColumnsLocked(chunkIndex);
        recomputeRegionYBoundsLocked();
        version++;
        return true;
    }

    private void setChunkShellLocked(final int chunkIndex, final ChunkShell next) {
        final ChunkShell prev = chunkShells[chunkIndex];
        if (prev == next) {
            return;
        }
        if (prev != null) {
            shellEstimatedBytes -= prev.estimatedBytes();
        }
        chunkShells[chunkIndex] = next;
        if (next != null) {
            shellEstimatedBytes += next.estimatedBytes();
        }
    }

    private void updateChunkYEnvelopeFromShellOrColumnsLocked(final int chunkIndex) {
        final ChunkShell shell = chunkShells[chunkIndex];
        if (shell != null) {
            if (shell.isEmpty()) {
                chunkMinY[chunkIndex] = ChunkSnapshot.NO_SURFACE;
                chunkMaxY[chunkIndex] = ChunkSnapshot.NO_SURFACE;
            } else {
                chunkMinY[chunkIndex] = shell.minY();
                chunkMaxY[chunkIndex] = shell.maxY();
            }
            return;
        }
        final int chunkLocalX = chunkIndex & (CHUNKS - 1);
        final int chunkLocalZ = chunkIndex / CHUNKS;
        final int baseX = chunkLocalX * 16;
        final int baseZ = chunkLocalZ * 16;
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int z = 0; z < 16; z++) {
            final int row = (baseZ + z) * SIZE + baseX;
            for (int x = 0; x < 16; x++) {
                final int idx = row + x;
                final short y = surfaceY[idx];
                final byte k = kind[idx];
                if (y == ChunkSnapshot.NO_SURFACE
                    || k == SurfaceKind.UNKNOWN.ordinal()
                    || k == SurfaceKind.VOID.ordinal()) {
                    continue;
                }
                int low = y;
                if (k == SurfaceKind.WATER.ordinal() || k == SurfaceKind.ICE.ordinal()) {
                    low = Math.max(Short.MIN_VALUE + 1, y - (fluidDepth[idx] & 0xFF));
                }
                if (low < min) min = low;
                if (y > max) max = y;
            }
        }
        if (min > max) {
            chunkMinY[chunkIndex] = ChunkSnapshot.NO_SURFACE;
            chunkMaxY[chunkIndex] = ChunkSnapshot.NO_SURFACE;
        } else {
            chunkMinY[chunkIndex] = (short) min;
            chunkMaxY[chunkIndex] = (short) max;
        }
    }

    private void recomputeRegionYBoundsLocked() {
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < CHUNKS * CHUNKS; i++) {
            if (chunkMinY[i] != ChunkSnapshot.NO_SURFACE) {
                if (chunkMinY[i] < min) min = chunkMinY[i];
                if (chunkMaxY[i] > max) max = chunkMaxY[i];
            }
        }
        this.regionMinY = min;
        this.regionMaxY = max;
    }

    /** Caller must hold the monitor: whether the chunk block already stores byte-identical content + shell. */
    private boolean chunkContentMatches(
        final int baseX,
        final int baseZ,
        final int chunkIndex,
        final ChunkSnapshot snapshot,
        final ChunkShell resolvedShell
    ) {
        final ChunkShell curShell = chunkShells[chunkIndex];
        if (curShell != resolvedShell) {
            if (curShell == null || resolvedShell == null || !curShell.contentEquals(resolvedShell)) {
                return false;
            }
        }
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
     * Raw per-column sample for read-only spatial queries. Keeps every plane-specific summary
     * (2D relief, 2.5D K=1 fallback) in its own package - this store stays the bottom layer.
     */
    public record RawColumn(
        boolean explored,
        SurfaceKind kind,
        short surfaceY,
        int baseArgb,
        int xaeroBaseArgb,
        int tintArgb,
        int overlayArgb,
        int xaeroOverlayArgb,
        int fluidDepth,
        byte light
    ) {
        public static final RawColumn UNEXPLORED = new RawColumn(
            false, SurfaceKind.UNKNOWN, ChunkSnapshot.NO_SURFACE, 0, 0, 0, 0, 0, 0, (byte) 0
        );

        public int baseArgb(final boolean xaero) {
            return xaero ? xaeroBaseArgb : baseArgb;
        }

        public int overlayArgb(final boolean xaero) {
            return xaero ? xaeroOverlayArgb : overlayArgb;
        }
    }

    /** Read-only raw column sample under the region monitor; callers copy the values out. */
    public synchronized RawColumn rawColumn(final int localX, final int localZ) {
        final int chunkIndex = (localZ >> 4) * CHUNKS + (localX >> 4);
        if (!SampleSource.byOrdinal(chunkSource[chunkIndex]).isExplored()) {
            return RawColumn.UNEXPLORED;
        }
        final int index = localZ * SIZE + localX;
        return new RawColumn(
            true,
            SurfaceKind.byOrdinal(kind[index]),
            surfaceY[index],
            baseArgb[index],
            xaeroBaseArgb[index],
            tintArgb[index],
            overlayArgb[index],
            xaeroOverlayArgb[index],
            fluidDepth[index] & 0xFF,
            light[index]
        );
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
     * Batch-samples a strided sub-grid of columns inside this region under a single monitor
     * acquisition with zero heap allocations. Writes raw column fields into the caller-provided
     * tile-sized scratch arrays at {@code outIndex = (dstZ0 + iz) * dstStride + (dstX0 + ix)}:
     * {@code outStatus} gets {@code 0} (unexplored/missing v7 — caller may check shell or
     * prediction), {@code 1} (void), {@code 2} (solid land), or {@code 3} (water).
     */
    public synchronized void sampleHeightfieldSubgrid(
        final int startLx,
        final int startLz,
        final int step,
        final int countX,
        final int countZ,
        final int dstX0,
        final int dstZ0,
        final int dstStride,
        final boolean useXaero,
        final byte[] outStatus,
        final short[] outSurfaceY,
        final short[] outFloorY,
        final int[] outTopRgb,
        final int[] outFloorRgb,
        final byte[] outBlockLight
    ) {
        final int[] baseArr = useXaero ? xaeroBaseArgb : baseArgb;
        final int[] overlayArr = useXaero ? xaeroOverlayArgb : overlayArgb;
        final int unknownOrd = SurfaceKind.UNKNOWN.ordinal();
        final int voidOrd = SurfaceKind.VOID.ordinal();
        final int waterOrd = SurfaceKind.WATER.ordinal();
        final int iceOrd = SurfaceKind.ICE.ordinal();
        for (int iz = 0; iz < countZ; iz++) {
            final int lz = startLz + iz * step;
            final int rowBase = lz * SIZE;
            final int chunkRowBase = (lz >> 4) * CHUNKS;
            final int dstRow = (dstZ0 + iz) * dstStride + dstX0;
            for (int ix = 0; ix < countX; ix++) {
                final int lx = startLx + ix * step;
                final int dst = dstRow + ix;
                if (!SampleSource.byOrdinal(chunkSource[chunkRowBase + (lx >> 4)]).isExplored()) {
                    outStatus[dst] = 0;
                    continue;
                }
                final int idx = rowBase + lx;
                final int k = kind[idx] & 0xFF;
                if (k == unknownOrd) {
                    outStatus[dst] = 0;
                    continue;
                }
                final short sy = surfaceY[idx];
                if (k == voidOrd || sy == ChunkSnapshot.NO_SURFACE) {
                    outStatus[dst] = 1;
                    continue;
                }
                final int rawBase = baseArr[idx];
                final int tint = tintArgb[idx];
                final int rawOverlay = overlayArr[idx];
                outSurfaceY[dst] = sy;
                outBlockLight[dst] = (byte) (light[idx] & 0xF);
                final int mul = cn.net.rms.confluxmap.core.util.Argb.multiply(rawBase, tint);
                if (k == waterOrd) {
                    final int depth = Math.max(1, fluidDepth[idx] & 0xFF);
                    outStatus[dst] = 3;
                    outFloorY[dst] = (short) (sy - depth);
                    outTopRgb[dst] = mul & 0x00FFFFFF;
                    outFloorRgb[dst] = cn.net.rms.confluxmap.core.util.Argb.alpha(rawOverlay) > 0
                        ? (rawOverlay & 0x00FFFFFF)
                        : 0xC2A876;
                } else {
                    int top = mul;
                    if (k == iceOrd) {
                        if (cn.net.rms.confluxmap.core.util.Argb.alpha(rawOverlay) > 0) {
                            top = cn.net.rms.confluxmap.core.util.Argb.blendOver(
                                0xFF000000 | (rawOverlay & 0x00FFFFFF),
                                (0xC8 << 24) | (top & 0x00FFFFFF)
                            );
                        }
                    } else if (cn.net.rms.confluxmap.core.util.Argb.alpha(rawOverlay) > 0) {
                        top = cn.net.rms.confluxmap.core.util.Argb.blendOver(top, rawOverlay);
                    }
                    outStatus[dst] = 2;
                    outFloorY[dst] = sy;
                    outTopRgb[dst] = top & 0x00FFFFFF;
                    outFloorRgb[dst] = top & 0x00FFFFFF;
                }
            }
        }
    }

    /**
     * Atomically captures every column row, chunk table, immutable {@link ChunkShell} array,
     * {@link ShellLoadState}, and {@link #version()} under a single region monitor acquisition
     * (Section 3.2.1).
     */
    public synchronized FlushSnapshot copyForFlushWithShells(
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
        final long[] outChunkSourceRevision,
        final ChunkShell[] outChunkShells
    ) {
        copyChunkRows(
            0, SIZE, outSurfaceY, outBiomeId, outFluidDepth,
            outBaseArgb, outXaeroBaseArgb, outTintArgb, outOverlayArgb, outXaeroOverlayArgb,
            outKind, outLight
        );
        System.arraycopy(chunkSource, 0, outChunkSource, 0, chunkSource.length);
        System.arraycopy(chunkUpdateSeconds, 0, outChunkUpdateSeconds, 0, chunkUpdateSeconds.length);
        System.arraycopy(chunkSourceRevision, 0, outChunkSourceRevision, 0, chunkSourceRevision.length);
        System.arraycopy(chunkShells, 0, outChunkShells, 0, chunkShells.length);
        return new FlushSnapshot(version, shellLoadState);
    }

    /** Legacy v7-only flush snapshot overload kept for backward compatibility. */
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
