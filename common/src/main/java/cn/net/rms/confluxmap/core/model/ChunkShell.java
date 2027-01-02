package cn.net.rms.confluxmap.core.model;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SampleSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable sparse multi-layer surface shell for one 16x16 chunk (Section 2.1, 2.3, 3.1).
 *
 * <p>Every node occupies 10 wire bytes in SoA layout:
 * {@code yTop(2) + thicknessMinus1(1) + shape(1) + meta(2) + flags(1) + paletteIdx(2) + light(1)}.
 * All arrays are private and unexposed; invariants and 64-bit {@link #contentHash()} are
 * computed at construction time.
 */
public final class ChunkShell {
    public static final int COLUMNS = ChunkSnapshot.COLUMNS; // 256
    public static final int MAX_THICKNESS = 255;
    public static final int MAX_PALETTE_PER_CHUNK = 4096;
    public static final int MAX_LAYERS_PER_COL_WIRE = 16;
    public static final int MAX_NODES_PER_CHUNK = 4096;

    // Per-node flags (byte)
    public static final byte FLAG_FLUID = 1 << 0;
    public static final byte FLAG_TRANSLUCENT = 1 << 1;
    public static final byte FLAG_WATERLOGGED = 1 << 2;
    public static final byte FLAG_EMISSIVE = 1 << 3;
    public static final byte FLAG_TRUNCATED_BY_LAYER_LIMIT = 1 << 4;
    public static final byte FLAG_TRUNCATED_BY_SCAN_DEPTH = 1 << 5;
    public static final byte FLAG_CUTOUT = 1 << 6;
    public static final byte FLAG_RESERVED_MASK = (byte) 0x80;

    // Chunk-level quality flags (byte)
    public static final byte CHUNK_FLAG_TIER_MASK = 0x03;
    public static final byte CHUNK_FLAG_PROVISIONAL_BORDER = 1 << 2;
    public static final byte CHUNK_FLAG_HAS_LAYER_TRUNCATION = 1 << 3;
    public static final byte CHUNK_FLAG_HAS_DEPTH_TRUNCATION = 1 << 4;
    public static final byte CHUNK_FLAG_HAS_TEXTURES = 1 << 5;
    public static final byte CHUNK_FLAG_RESERVED_MASK = (byte) 0xC0;

    public enum QualityTier {
        COMPACT(0, 4, 64),
        STANDARD(1, 8, 128),
        DEEP(2, 16, 384);

        private final int code;
        private final int maxLayers;
        private final int maxScanDepth;

        QualityTier(final int code, final int maxLayers, final int maxScanDepth) {
            this.code = code;
            this.maxLayers = maxLayers;
            this.maxScanDepth = maxScanDepth;
        }

        public int code() {
            return code;
        }

        public int maxLayers() {
            return maxLayers;
        }

        public int maxScanDepth() {
            return maxScanDepth;
        }

        public static QualityTier byCode(final int code) {
            switch (code & 0x3) {
                case 0: return COMPACT;
                case 1: return STANDARD;
                case 2: return DEEP;
                default: throw new IllegalArgumentException("Invalid QualityTier code: " + code);
            }
        }
    }

    private final byte chunkQualityFlags;
    private final SampleSource shellSource;
    private final long shellRevision;
    private final int chunkWaterArgb;
    private final short minY;
    private final short maxY;

    private final int[] paletteTopArgb;
    private final int[] paletteSideArgb;
    private final int[] paletteTopTexSlot;
    private final int[] paletteSideTexSlot;
    private final int[] paletteTopTintArgb;
    private final int[] paletteSideTintArgb;
    private final int[] colOffsets; // length 257

    // SoA 10B/node arrays
    private final short[] yTop;
    private final byte[] thicknessMinus1;
    private final byte[] shape;
    private final short[] meta;
    private final byte[] flags;
    private final short[] paletteIdx;
    private final byte[] light;

    private final long contentHash;
    private final int estimatedBytes;

    public ChunkShell(
        final byte chunkQualityFlags,
        final SampleSource shellSource,
        final long shellRevision,
        final int chunkWaterArgb,
        final short minY,
        final short maxY,
        final int[] paletteTopArgb,
        final int[] paletteSideArgb,
        final int[] colOffsets,
        final short[] yTop,
        final byte[] thicknessMinus1,
        final byte[] shape,
        final short[] meta,
        final byte[] flags,
        final short[] paletteIdx,
        final byte[] light
    ) {
        this(
            chunkQualityFlags, shellSource, shellRevision, chunkWaterArgb, minY, maxY,
            paletteTopArgb.clone(), paletteSideArgb.clone(), null, null, null, null,
            colOffsets.clone(), yTop.clone(), thicknessMinus1.clone(), shape.clone(),
            meta.clone(), flags.clone(), paletteIdx.clone(), light.clone(), false
        );
    }

    /**
     * Package-private trusted fast constructor for already-validated internal transforms
     * (such as Section 2.4 two-phase fair trimming), avoiding redundant array cloning and
     * O(nodes) re-validation on transient disk-write copies.
     */
    ChunkShell(
        final byte chunkQualityFlags,
        final SampleSource shellSource,
        final long shellRevision,
        final int chunkWaterArgb,
        final short minY,
        final short maxY,
        final int[] ownedPaletteTopArgb,
        final int[] ownedPaletteSideArgb,
        final int[] ownedColOffsets,
        final short[] ownedYTop,
        final byte[] ownedThicknessMinus1,
        final byte[] ownedShape,
        final short[] ownedMeta,
        final byte[] ownedFlags,
        final short[] ownedPaletteIdx,
        final byte[] ownedLight,
        final boolean trustedPrevalidated
    ) {
        this(
            chunkQualityFlags, shellSource, shellRevision, chunkWaterArgb, minY, maxY,
            ownedPaletteTopArgb, ownedPaletteSideArgb, null, null, null, null,
            ownedColOffsets, ownedYTop, ownedThicknessMinus1, ownedShape,
            ownedMeta, ownedFlags, ownedPaletteIdx, ownedLight, trustedPrevalidated
        );
    }

    ChunkShell(
        final byte chunkQualityFlags,
        final SampleSource shellSource,
        final long shellRevision,
        final int chunkWaterArgb,
        final short minY,
        final short maxY,
        final int[] ownedPaletteTopArgb,
        final int[] ownedPaletteSideArgb,
        final int[] ownedPaletteTopTexSlot,
        final int[] ownedPaletteSideTexSlot,
        final int[] ownedPaletteTopTintArgb,
        final int[] ownedPaletteSideTintArgb,
        final int[] ownedColOffsets,
        final short[] ownedYTop,
        final byte[] ownedThicknessMinus1,
        final byte[] ownedShape,
        final short[] ownedMeta,
        final byte[] ownedFlags,
        final short[] ownedPaletteIdx,
        final byte[] ownedLight,
        final boolean trustedPrevalidated
    ) {
        final boolean hasTex = ownedPaletteTopTexSlot != null && ownedPaletteTopArgb.length > 0;
        this.chunkQualityFlags = hasTex
            ? (byte) (chunkQualityFlags | CHUNK_FLAG_HAS_TEXTURES)
            : (byte) (chunkQualityFlags & ~CHUNK_FLAG_HAS_TEXTURES);
        this.shellSource = Objects.requireNonNull(shellSource, "shellSource");
        this.shellRevision = shellRevision;
        this.chunkWaterArgb = chunkWaterArgb;
        this.minY = minY;
        this.maxY = maxY;
        this.paletteTopArgb = ownedPaletteTopArgb;
        this.paletteSideArgb = ownedPaletteSideArgb;
        this.paletteTopTexSlot = hasTex ? ownedPaletteTopTexSlot : null;
        this.paletteSideTexSlot = hasTex ? ownedPaletteSideTexSlot : null;
        this.paletteTopTintArgb = hasTex ? ownedPaletteTopTintArgb : null;
        this.paletteSideTintArgb = hasTex ? ownedPaletteSideTintArgb : null;
        this.colOffsets = ownedColOffsets;
        this.yTop = ownedYTop;
        this.thicknessMinus1 = ownedThicknessMinus1;
        this.shape = ownedShape;
        this.meta = ownedMeta;
        this.flags = ownedFlags;
        this.paletteIdx = ownedPaletteIdx;
        this.light = ownedLight;
        if (!trustedPrevalidated) {
            validateInvariants();
        }
        this.contentHash = computeContentHash();
        this.estimatedBytes = computeEstimatedBytes();
    }

    private void validateInvariants() {
        if (paletteTopArgb.length != paletteSideArgb.length) {
            throw new IllegalArgumentException("Invalid palette size: " + paletteTopArgb.length);
        }
        if (paletteTopTexSlot != null) {
            final int p = paletteTopArgb.length;
            if (paletteTopTexSlot.length != p || paletteSideTexSlot == null || paletteSideTexSlot.length != p
                || paletteTopTintArgb == null || paletteTopTintArgb.length != p
                || paletteSideTintArgb == null || paletteSideTintArgb.length != p) {
                throw new IllegalArgumentException("Texture palette array length mismatch");
            }
        }
        validateRawInvariants(
            chunkQualityFlags, paletteTopArgb.length, minY, maxY,
            colOffsets, yTop, thicknessMinus1, shape, meta, flags, paletteIdx, light
        );
    }

    static void validateRawInvariants(
        final byte chunkQualityFlags,
        final int paletteSize,
        final short minY,
        final short maxY,
        final int[] colOffsets,
        final short[] yTop,
        final byte[] thicknessMinus1,
        final byte[] shape,
        final short[] meta,
        final byte[] flags,
        final short[] paletteIdx,
        final byte[] light
    ) {
        if ((chunkQualityFlags & CHUNK_FLAG_RESERVED_MASK) != 0) {
            throw new IllegalArgumentException("Reserved chunkQualityFlags bits set");
        }
        QualityTier.byCode(chunkQualityFlags & CHUNK_FLAG_TIER_MASK);
        if (paletteSize < 0 || paletteSize > MAX_PALETTE_PER_CHUNK) {
            throw new IllegalArgumentException("Invalid palette size: " + paletteSize);
        }
        if (colOffsets.length != COLUMNS + 1 || colOffsets[0] != 0) {
            throw new IllegalArgumentException("Invalid colOffsets array");
        }
        final int n = colOffsets[COLUMNS];
        if (n < 0 || n > MAX_NODES_PER_CHUNK) {
            throw new IllegalArgumentException("Invalid total node count: " + n);
        }
        if (yTop.length != n || thicknessMinus1.length != n || shape.length != n
            || meta.length != n || flags.length != n || paletteIdx.length != n || light.length != n) {
            throw new IllegalArgumentException("Node SoA array length mismatch");
        }
        if (n == 0) {
            if (paletteSize != 0 || minY != ChunkSnapshot.NO_SURFACE || maxY != ChunkSnapshot.NO_SURFACE) {
                throw new IllegalArgumentException("Authoritative empty chunk must have empty palette and NO_SURFACE Y bounds");
            }
            for (int c = 0; c <= COLUMNS; c++) {
                if (colOffsets[c] != 0) {
                    throw new IllegalArgumentException("Empty chunk colOffsets must be zero");
                }
            }
            return;
        }
        if (minY > maxY) {
            throw new IllegalArgumentException("minY > maxY: " + minY + " > " + maxY);
        }
        for (int c = 0; c < COLUMNS; c++) {
            final int start = colOffsets[c];
            final int end = colOffsets[c + 1];
            final int count = end - start;
            if (count < 0 || count > MAX_LAYERS_PER_COL_WIRE) {
                throw new IllegalArgumentException("Invalid layer count " + count + " in column " + c);
            }
            int prevBottom = Integer.MAX_VALUE;
            for (int i = start; i < end; i++) {
                final int tm1 = thicknessMinus1[i] & 0xFF;
                if (tm1 == 255) {
                    throw new IllegalArgumentException("Illegal thicknessMinus1 sentinel 255 at node " + i);
                }
                final int thickness = tm1 + 1;
                final int top = yTop[i];
                final int bot = top - thickness + 1;
                if (bot < minY || top > maxY) {
                    throw new IllegalArgumentException("Node [" + bot + ".." + top + "] outside chunk [" + minY + ".." + maxY + "]");
                }
                if (i > start && top >= prevBottom) {
                    throw new IllegalArgumentException("Column " + c + " nodes not strictly descending/disjoint");
                }
                final int s = shape[i] & 0xFF;
                if (s > ShellShape.MAX_ORDINAL) {
                    throw new IllegalArgumentException("Invalid shape id: " + s);
                }
                if ((flags[i] & FLAG_RESERVED_MASK) != 0) {
                    throw new IllegalArgumentException("Reserved node flag bits set at node " + i);
                }
                final int pIdx = paletteIdx[i] & 0xFFFF;
                if (pIdx >= paletteSize) {
                    throw new IllegalArgumentException("paletteIdx out of range: " + pIdx);
                }
                prevBottom = bot;
            }
        }
    }

    private long computeContentHash() {
        long h = 0x9E3779B97F4A7C15L;
        h = mix(h, chunkQualityFlags);
        h = mix(h, chunkWaterArgb);
        h = mix(h, minY);
        h = mix(h, maxY);
        h = mix(h, paletteTopArgb.length);
        for (int i = 0; i < paletteTopArgb.length; i++) {
            h = mix(h, paletteTopArgb[i]);
            h = mix(h, paletteSideArgb[i]);
            if (paletteTopTexSlot != null) {
                h = mix(h, paletteTopTexSlot[i]);
                h = mix(h, paletteSideTexSlot[i]);
                h = mix(h, paletteTopTintArgb[i]);
                h = mix(h, paletteSideTintArgb[i]);
            }
        }
        for (int c = 0; c <= COLUMNS; c++) {
            h = mix(h, colOffsets[c]);
        }
        for (int i = 0; i < yTop.length; i++) {
            h = mix(h, yTop[i]);
            h = mix(h, ((thicknessMinus1[i] & 0xFF) << 24)
                | ((shape[i] & 0xFF) << 16)
                | (meta[i] & 0xFFFF));
            h = mix(h, ((flags[i] & 0xFF) << 24)
                | ((paletteIdx[i] & 0xFFFF) << 8)
                | (light[i] & 0xFF));
        }
        return h;
    }

    private static long mix(long h, final long v) {
        h ^= v + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    private int computeEstimatedBytes() {
        // Object header + fields (~96B) + 10..14 array headers + payloads
        final int objectAndHeaders = 96 + (paletteTopTexSlot != null ? 14 : 10) * 16;
        final int paletteBytes = paletteTopArgb.length * (paletteTopTexSlot != null ? 24 : 8);
        final int offsetBytes = colOffsets.length * 4;
        final int nodeBytes = yTop.length * 10;
        return objectAndHeaders + paletteBytes + offsetBytes + nodeBytes;
    }

    public byte chunkQualityFlags() { return chunkQualityFlags; }
    public QualityTier qualityTier() { return QualityTier.byCode(chunkQualityFlags & CHUNK_FLAG_TIER_MASK); }
    public boolean isProvisionalBorder() { return (chunkQualityFlags & CHUNK_FLAG_PROVISIONAL_BORDER) != 0; }
    public boolean hasLayerTruncation() { return (chunkQualityFlags & CHUNK_FLAG_HAS_LAYER_TRUNCATION) != 0; }
    public boolean hasDepthTruncation() { return (chunkQualityFlags & CHUNK_FLAG_HAS_DEPTH_TRUNCATION) != 0; }
    public boolean hasTextures() { return paletteTopTexSlot != null; }
    public SampleSource shellSource() { return shellSource; }
    public long shellRevision() { return shellRevision; }
    public int chunkWaterArgb() { return chunkWaterArgb; }
    public short minY() { return minY; }
    public short maxY() { return maxY; }
    public int paletteSize() { return paletteTopArgb.length; }
    public int nodeCount() { return yTop.length; }
    public boolean isEmpty() { return yTop.length == 0; }
    public long contentHash() { return contentHash; }
    public int estimatedBytes() { return estimatedBytes; }

    public int paletteTopArgb(final int idx) { return paletteTopArgb[idx]; }
    public int paletteSideArgb(final int idx) { return paletteSideArgb[idx]; }
    public int paletteTopTexSlot(final int idx) { return paletteTopTexSlot == null ? 0 : paletteTopTexSlot[idx]; }
    public int paletteSideTexSlot(final int idx) { return paletteSideTexSlot == null ? 0 : paletteSideTexSlot[idx]; }
    public int paletteTopTintArgb(final int idx) { return paletteTopTintArgb == null ? 0xFFFFFFFF : paletteTopTintArgb[idx]; }
    public int paletteSideTintArgb(final int idx) { return paletteSideTintArgb == null ? 0xFFFFFFFF : paletteSideTintArgb[idx]; }

    public static int colIndex(final int localX, final int localZ) {
        return (localZ << 4) | localX;
    }

    public int columnStart(final int colIdx) { return colOffsets[colIdx]; }
    public int columnEnd(final int colIdx) { return colOffsets[colIdx + 1]; }
    public int columnLayerCount(final int colIdx) { return colOffsets[colIdx + 1] - colOffsets[colIdx]; }

    public short nodeYTop(final int i) { return yTop[i]; }
    public int nodeThickness(final int i) { return (thicknessMinus1[i] & 0xFF) + 1; }
    public byte nodeThicknessMinus1(final int i) { return thicknessMinus1[i]; }
    public int nodeYBottom(final int i) { return yTop[i] - (thicknessMinus1[i] & 0xFF); }
    public ShellShape nodeShape(final int i) { return ShellShape.byId(shape[i] & 0xFF); }
    public byte nodeShapeId(final int i) { return shape[i]; }
    public int nodeMeta(final int i) { return meta[i] & 0xFFFF; }
    public short nodeMetaRaw(final int i) { return meta[i]; }
    public byte nodeFlags(final int i) { return flags[i]; }
    public int nodePaletteIndex(final int i) { return paletteIdx[i] & 0xFFFF; }
    public short nodePaletteIndexRaw(final int i) { return paletteIdx[i]; }
    public int nodeTopArgb(final int i) { return paletteTopArgb[paletteIdx[i] & 0xFFFF]; }
    public int nodeSideArgb(final int i) { return paletteSideArgb[paletteIdx[i] & 0xFFFF]; }
    public int nodeTopTexSlot(final int i) { return paletteTopTexSlot == null ? 0 : paletteTopTexSlot[paletteIdx[i] & 0xFFFF]; }
    public int nodeSideTexSlot(final int i) { return paletteSideTexSlot == null ? 0 : paletteSideTexSlot[paletteIdx[i] & 0xFFFF]; }
    public int nodeTopTintArgb(final int i) { return paletteTopTintArgb == null ? 0xFFFFFFFF : paletteTopTintArgb[paletteIdx[i] & 0xFFFF]; }
    public int nodeSideTintArgb(final int i) { return paletteSideTintArgb == null ? 0xFFFFFFFF : paletteSideTintArgb[paletteIdx[i] & 0xFFFF]; }
    public byte nodeLightRaw(final int i) { return light[i]; }
    public int nodeBlockLight(final int i) { return light[i] & 0xF; }
    public int nodeSkyLight(final int i) { return (light[i] >>> 4) & 0xF; }

    // Package-private read-only array views for zero-overhead codec serialization/trimming
    int[] rawPaletteTop() { return paletteTopArgb; }
    int[] rawPaletteSide() { return paletteSideArgb; }
    int[] rawPaletteTopTexSlot() { return paletteTopTexSlot; }
    int[] rawPaletteSideTexSlot() { return paletteSideTexSlot; }
    int[] rawPaletteTopTintArgb() { return paletteTopTintArgb; }
    int[] rawPaletteSideTintArgb() { return paletteSideTintArgb; }
    int[] rawColOffsets() { return colOffsets; }
    short[] rawYTop() { return yTop; }
    byte[] rawThicknessMinus1() { return thicknessMinus1; }
    byte[] rawShape() { return shape; }
    short[] rawMeta() { return meta; }
    byte[] rawFlags() { return flags; }
    short[] rawPaletteIdx() { return paletteIdx; }
    byte[] rawLight() { return light; }

    public static byte packLight(final int skyLight, final int blockLight) {
        return (byte) (((Math.max(0, Math.min(15, skyLight)) & 0xF) << 4)
            | (Math.max(0, Math.min(15, blockLight)) & 0xF));
    }

    /** Exact raw wire byte size of this chunk entry inside Frame 2 {@code SurfaceShellSection}. */
    public int wireByteSize() {
        // chunkIndex(1) + flags(1) + sourceOrdinal(1) + rev(8) + waterArgb(4) + minY(2) + maxY(2)
        // + paletteSize(2) + palette(8*P) + [optional texture palette] + colLayerCounts(256) + nodes(10*N)
        int bytes = 277 + paletteTopArgb.length * 8 + yTop.length * 10;
        if (paletteTopTexSlot != null) {
            bytes += SurfaceShellCodec.texturePaletteWireBytes(
                paletteTopTexSlot, paletteSideTexSlot, paletteTopArgb.length
            );
        }
        return bytes;
    }

    public boolean contentEquals(final ChunkShell other) {
        if (this == other) return true;
        if (other == null || this.contentHash != other.contentHash) return false;
        return chunkQualityFlags == other.chunkQualityFlags
            && chunkWaterArgb == other.chunkWaterArgb
            && minY == other.minY
            && maxY == other.maxY
            && Arrays.equals(paletteTopArgb, other.paletteTopArgb)
            && Arrays.equals(paletteSideArgb, other.paletteSideArgb)
            && Arrays.equals(paletteTopTexSlot, other.paletteTopTexSlot)
            && Arrays.equals(paletteSideTexSlot, other.paletteSideTexSlot)
            && Arrays.equals(paletteTopTintArgb, other.paletteTopTintArgb)
            && Arrays.equals(paletteSideTintArgb, other.paletteSideTintArgb)
            && Arrays.equals(colOffsets, other.colOffsets)
            && Arrays.equals(yTop, other.yTop)
            && Arrays.equals(thicknessMinus1, other.thicknessMinus1)
            && Arrays.equals(shape, other.shape)
            && Arrays.equals(meta, other.meta)
            && Arrays.equals(flags, other.flags)
            && Arrays.equals(paletteIdx, other.paletteIdx)
            && Arrays.equals(light, other.light);
    }

    /**
     * Raw candidate vertical node before per-column deterministic layer selection.
     * Used by both {@link Builder} and Section 2.4 two-phase fair trimming.
     */
    public record CandidateNode(
        short yTop,
        int thickness,
        ShellShape shape,
        short meta,
        byte flags,
        int topArgb,
        int sideArgb,
        int skyLight,
        int blockLight,
        int airGapAbove,
        int topTexSlot,
        int sideTexSlot,
        int topTintArgb,
        int sideTintArgb
    ) {
        public CandidateNode(
            final short yTop,
            final int thickness,
            final ShellShape shape,
            final short meta,
            final byte flags,
            final int topArgb,
            final int sideArgb,
            final int skyLight,
            final int blockLight,
            final int airGapAbove
        ) {
            this(yTop, thickness, shape, meta, flags, topArgb, sideArgb, skyLight, blockLight,
                airGapAbove, 0, 0, 0xFFFFFFFF, 0xFFFFFFFF);
        }

        public int yBottom() {
            return yTop - thickness + 1;
        }
    }

    /**
     * Deterministic column layer selector (Section 2.3):
     * <ol>
     *   <li>Deduped {@code pinned} set by {@code yTop} (size {@code 0..4}):
     *       highest visible node, highest {@code FLUID_SURFACE}, immediate seafloor node
     *       beneath that highest fluid, and (when none of the above is already an opaque
     *       solid full cube) the highest opaque solid ground node so dense forest canopies
     *       never evict the forest floor under {@code maxLayers} pressure.</li>
     *   <li>Remaining {@code maxLayers - pinned.size()} chosen from unpinned nodes ordered
     *       strictly by {@code (airGapAbove DESC, yTop DESC)}.</li>
     *   <li>Merged and re-sorted by {@code yTop DESC}.</li>
     * </ol>
     * Caller guarantees {@code maxLayers >= 1}; for {@code maxLayers < 3}, pinned entries are
     * prioritized in order (highest visible, highest fluid, immediate seafloor, primary opaque
     * ground) so non-empty columns always retain at least {@code K >= 1}.
     */
    public static List<CandidateNode> selectDeterministicLayers(
        final List<CandidateNode> descendingCandidates,
        final int maxLayers
    ) {
        if (maxLayers < 1) {
            throw new IllegalArgumentException("maxLayers must be >= 1");
        }
        if (descendingCandidates.size() <= maxLayers) {
            return descendingCandidates;
        }
        final List<CandidateNode> pinned = new ArrayList<>(4);
        // 1. Highest visible non-air node
        final CandidateNode highest = descendingCandidates.get(0);
        pinned.add(highest);

        // 2. Highest FLUID_SURFACE (deduped by yTop)
        int topFluidIdx = -1;
        for (int i = 0; i < descendingCandidates.size(); i++) {
            if (descendingCandidates.get(i).shape() == ShellShape.FLUID_SURFACE) {
                topFluidIdx = i;
                break;
            }
        }
        if (topFluidIdx >= 0 && pinned.size() < maxLayers) {
            final CandidateNode fluid = descendingCandidates.get(topFluidIdx);
            if (fluid.yTop() != highest.yTop()) {
                pinned.add(fluid);
            }
            // 3. Immediate solid seafloor below highest FLUID_SURFACE
            if (pinned.size() < maxLayers) {
                for (int j = topFluidIdx + 1; j < descendingCandidates.size(); j++) {
                    final CandidateNode under = descendingCandidates.get(j);
                    if (under.shape() != ShellShape.FLUID_SURFACE
                        && (under.flags() & FLAG_FLUID) == 0) {
                        boolean dup = false;
                        for (final CandidateNode p : pinned) {
                            if (p.yTop() == under.yTop()) {
                                dup = true;
                                break;
                            }
                        }
                        if (!dup) {
                            pinned.add(under);
                        }
                        break;
                    }
                }
            }
        }

        // 4. Primary opaque solid ground layer (guards forest floors beneath multi-layer canopies).
        if (pinned.size() < maxLayers) {
            boolean hasOpaqueSolidPinned = false;
            for (final CandidateNode p : pinned) {
                if (isOpaqueSolidGroundCandidate(p)) {
                    hasOpaqueSolidPinned = true;
                    break;
                }
            }
            if (!hasOpaqueSolidPinned) {
                for (int i = 0; i < descendingCandidates.size(); i++) {
                    final CandidateNode candidate = descendingCandidates.get(i);
                    if (isOpaqueSolidGroundCandidate(candidate)) {
                        boolean dup = false;
                        for (final CandidateNode p : pinned) {
                            if (p.yTop() == candidate.yTop()) {
                                dup = true;
                                break;
                            }
                        }
                        if (!dup) {
                            pinned.add(candidate);
                        }
                        break;
                    }
                }
            }
        }

        final int remaining = maxLayers - pinned.size();
        final List<CandidateNode> result = new ArrayList<>(maxLayers);
        result.addAll(pinned);

        if (remaining > 0) {
            final List<CandidateNode> unpinned = new ArrayList<>(descendingCandidates.size() - pinned.size());
            for (final CandidateNode c : descendingCandidates) {
                boolean isPinned = false;
                for (final CandidateNode p : pinned) {
                    if (p.yTop() == c.yTop()) {
                        isPinned = true;
                        break;
                    }
                }
                if (!isPinned) {
                    unpinned.add(c);
                }
            }
            unpinned.sort(Comparator.comparingInt(CandidateNode::airGapAbove).reversed()
                .thenComparing(Comparator.comparingInt(CandidateNode::yTop).reversed()));
            final int take = Math.min(remaining, unpinned.size());
            for (int i = 0; i < take; i++) {
                result.add(unpinned.get(i));
            }
        }

        result.sort(Comparator.comparingInt(CandidateNode::yTop).reversed());
        return result;
    }

    private static boolean isOpaqueSolidGroundCandidate(final CandidateNode node) {
        return node.shape() == ShellShape.FULL_CUBE
            && (node.flags() & (FLAG_FLUID | FLAG_TRANSLUCENT | FLAG_CUTOUT)) == 0;
    }

    /**
     * Builder for one 16x16 {@link ChunkShell} enforcing >255-block vertical splitting,
     * 4-level light bucketing ({@code light >> 2}) with the Section 2.2 exception that
     * {@code FLUID_SURFACE} never splits on underwater light, deterministic layer selection,
     * and node/chunk truncation flag aggregation.
     */
    public static final class Builder {
        private final QualityTier tier;
        private final SampleSource source;
        private final long revision;
        private int chunkWaterArgb = 0xA83F76E4;
        private boolean provisionalBorder;
        private boolean chunkHasLayerTruncation;
        private boolean chunkHasDepthTruncation;

        @SuppressWarnings("unchecked")
        private final List<CandidateNode>[] columns = new List[COLUMNS];
        private final boolean[] colDepthTruncated = new boolean[COLUMNS];

        public Builder(final QualityTier tier, final SampleSource source, final long revision) {
            this.tier = Objects.requireNonNull(tier, "tier");
            this.source = Objects.requireNonNull(source, "source");
            this.revision = revision;
            for (int i = 0; i < COLUMNS; i++) {
                columns[i] = new ArrayList<>(4);
            }
        }

        public Builder chunkWaterArgb(final int argb) {
            this.chunkWaterArgb = argb;
            return this;
        }

        public Builder provisionalBorder(final boolean provisional) {
            this.provisionalBorder = provisional;
            return this;
        }

        public Builder markColumnDepthTruncated(final int localX, final int localZ) {
            colDepthTruncated[colIndex(localX, localZ)] = true;
            chunkHasDepthTruncation = true;
            return this;
        }

        /**
         * Adds a single-block or multi-block surface sample to column {@code (localX, localZ)}.
         * Samples must be added in strictly descending {@code yTop} order per column.
         * Automatically merges adjacent vertical homogeneous segments up to 255 blocks tall
         * and splits segments taller than 255 blocks.
         */
        public Builder addSegment(
            final int localX,
            final int localZ,
            final int yTop,
            final int thickness,
            final ShellShape shape,
            final short meta,
            final byte flags,
            final int topArgb,
            final int sideArgb,
            final int skyLight,
            final int blockLight,
            final int airGapAbove
        ) {
            return addSegment(
                localX, localZ, yTop, thickness, shape, meta, flags,
                topArgb, sideArgb, skyLight, blockLight, airGapAbove,
                0, 0, 0xFFFFFFFF, 0xFFFFFFFF
            );
        }

        public Builder addSegment(
            final int localX,
            final int localZ,
            final int yTop,
            final int thickness,
            final ShellShape shape,
            final short meta,
            final byte flags,
            final int topArgb,
            final int sideArgb,
            final int skyLight,
            final int blockLight,
            final int airGapAbove,
            final int topTexSlot,
            final int sideTexSlot,
            final int topTintArgb,
            final int sideTintArgb
        ) {
            final List<CandidateNode> col = columns[colIndex(localX, localZ)];
            int curTop = yTop;
            int rem = thickness;
            int curGap = airGapAbove;
            while (rem > 0) {
                final int seg = Math.min(MAX_THICKNESS, rem);
                // Try merging into previous segment if contiguous, homogeneous, and vertically extrudable.
                // Shapes whose geometry ignores yBottom (THIN_COVER, CROSS_PLANT, STAIRS, DECOR_SMALL,
                // SLAB_TOP) or waterlogged nodes must not merge across Y levels or lower blocks vanish.
                boolean merged = false;
                if (!col.isEmpty() && curGap == 0 && canMergeVertically(shape, flags)) {
                    final CandidateNode prev = col.get(col.size() - 1);
                    if (prev.yBottom() - 1 == curTop
                        && prev.thickness() + seg <= MAX_THICKNESS
                        && prev.shape() == shape
                        && prev.meta() == meta
                        && prev.flags() == flags
                        && prev.topArgb() == topArgb
                        && prev.sideArgb() == sideArgb
                        && prev.topTexSlot() == topTexSlot
                        && prev.sideTexSlot() == sideTexSlot
                        && prev.topTintArgb() == topTintArgb
                        && prev.sideTintArgb() == sideTintArgb
                        && canMergeLight(shape, prev.skyLight(), prev.blockLight(), skyLight, blockLight)) {
                        col.set(col.size() - 1, new CandidateNode(
                            prev.yTop(),
                            prev.thickness() + seg,
                            prev.shape(),
                            prev.meta(),
                            prev.flags(),
                            prev.topArgb(),
                            prev.sideArgb(),
                            prev.skyLight(),
                            prev.blockLight(),
                            prev.airGapAbove(),
                            prev.topTexSlot(),
                            prev.sideTexSlot(),
                            prev.topTintArgb(),
                            prev.sideTintArgb()
                        ));
                        merged = true;
                    }
                }
                if (!merged) {
                    col.add(new CandidateNode(
                        (short) curTop, seg, shape, meta, flags,
                        topArgb, sideArgb, skyLight, blockLight, curGap,
                        topTexSlot, sideTexSlot, topTintArgb, sideTintArgb
                    ));
                }
                curTop -= seg;
                rem -= seg;
                curGap = 0;
            }
            return this;
        }

        private static boolean canMergeVertically(final ShellShape shape, final byte flags) {
            if ((flags & FLAG_WATERLOGGED) != 0) {
                return false;
            }
            return shape == ShellShape.FULL_CUBE
                || shape == ShellShape.WALL
                || shape == ShellShape.FLUID_SURFACE
                || shape == ShellShape.FENCE_POST;
        }

        private static boolean canMergeLight(
            final ShellShape shape,
            final int prevSky, final int prevBlock,
            final int sky, final int block
        ) {
            // Section 2.2: FLUID_SURFACE never splits on underwater skyLight or blockLight
            if (shape == ShellShape.FLUID_SURFACE) {
                return true;
            }
            // Section 2.1: split only when 4-level light bucket (light >> 2) changes
            return (prevSky >> 2) == (sky >> 2) && (prevBlock >> 2) == (block >> 2);
        }

        private static final Comparator<CandidateNode> BY_YTOP_DESC =
            Comparator.comparingInt(CandidateNode::yTop).reversed();

        public ChunkShell build() {
            // Primitive open-addressed palette table: avoids Long/Integer boxing per node
            int palCap = 64;
            int palMask = palCap - 1;
            int[] palVals = new int[palCap];
            Arrays.fill(palVals, -1);
            int[] palTop = new int[64];
            int[] palSide = new int[64];
            int[] palTopTex = new int[64];
            int[] palSideTex = new int[64];
            int[] palTopTint = new int[64];
            int[] palSideTint = new int[64];
            int palSize = 0;
            boolean anyTextured = false;

            final int[] colOffsets = new int[COLUMNS + 1];
            @SuppressWarnings("unchecked")
            final List<CandidateNode>[] selected = new List[COLUMNS];
            int totalNodes = 0;
            int minY = Integer.MAX_VALUE;
            int maxY = Integer.MIN_VALUE;

            for (int c = 0; c < COLUMNS; c++) {
                final List<CandidateNode> raw = columns[c];
                final int rawSize = raw.size();
                if (rawSize > 1 && !isDescendingByYTop(raw)) {
                    raw.sort(BY_YTOP_DESC);
                }
                final boolean layerTruncated = rawSize > tier.maxLayers();
                if (layerTruncated) {
                    chunkHasLayerTruncation = true;
                }
                final List<CandidateNode> kept = selectDeterministicLayers(raw, tier.maxLayers());
                final int keptSize = kept.size();
                for (int i = 0; i < keptSize; i++) {
                    final CandidateNode node = kept.get(i);
                    minY = Math.min(minY, node.yBottom());
                    maxY = Math.max(maxY, node.yTop());
                }
                if (keptSize > 0 && (layerTruncated || colDepthTruncated[c])) {
                    final int lastIdx = keptSize - 1;
                    final CandidateNode last = kept.get(lastIdx);
                    byte f = last.flags();
                    if (layerTruncated) {
                        f |= FLAG_TRUNCATED_BY_LAYER_LIMIT;
                    }
                    if (colDepthTruncated[c]) {
                        f |= FLAG_TRUNCATED_BY_SCAN_DEPTH;
                    }
                    if (f != last.flags()) {
                        kept.set(lastIdx, new CandidateNode(
                            last.yTop(), last.thickness(), last.shape(), last.meta(), f,
                            last.topArgb(), last.sideArgb(), last.skyLight(), last.blockLight(),
                            last.airGapAbove(), last.topTexSlot(), last.sideTexSlot(),
                            last.topTintArgb(), last.sideTintArgb()
                        ));
                    }
                }
                selected[c] = kept;
                colOffsets[c] = totalNodes;
                totalNodes += keptSize;
            }
            colOffsets[COLUMNS] = totalNodes;

            final short[] yTopArr = new short[totalNodes];
            final byte[] thickArr = new byte[totalNodes];
            final byte[] shapeArr = new byte[totalNodes];
            final short[] metaArr = new short[totalNodes];
            final byte[] flagsArr = new byte[totalNodes];
            final short[] palIdxArr = new short[totalNodes];
            final byte[] lightArr = new byte[totalNodes];

            int cursor = 0;
            for (int c = 0; c < COLUMNS; c++) {
                final List<CandidateNode> col = selected[c];
                for (int i = 0, n = col.size(); i < n; i++) {
                    final CandidateNode node = col.get(i);
                    final int topArgb = node.topArgb();
                    final int sideArgb = node.sideArgb();
                    final int topTex = node.topTexSlot();
                    final int sideTex = node.sideTexSlot();
                    final int topTint = node.topTintArgb();
                    final int sideTint = node.sideTintArgb();
                    if (topTex != 0 || sideTex != 0) {
                        anyTextured = true;
                    }
                    int slot = paletteHash(topArgb, sideArgb, topTex, sideTex, topTint, sideTint) & palMask;
                    int pIdx;
                    while (true) {
                        final int existing = palVals[slot];
                        if (existing < 0) {
                            pIdx = palSize++;
                            if (pIdx == palTop.length) {
                                final int nextLen = palTop.length << 1;
                                palTop = Arrays.copyOf(palTop, nextLen);
                                palSide = Arrays.copyOf(palSide, nextLen);
                                palTopTex = Arrays.copyOf(palTopTex, nextLen);
                                palSideTex = Arrays.copyOf(palSideTex, nextLen);
                                palTopTint = Arrays.copyOf(palTopTint, nextLen);
                                palSideTint = Arrays.copyOf(palSideTint, nextLen);
                            }
                            palTop[pIdx] = topArgb;
                            palSide[pIdx] = sideArgb;
                            palTopTex[pIdx] = topTex;
                            palSideTex[pIdx] = sideTex;
                            palTopTint[pIdx] = topTint;
                            palSideTint[pIdx] = sideTint;
                            palVals[slot] = pIdx;
                            if ((palSize << 1) >= palCap) {
                                palCap <<= 1;
                                palMask = palCap - 1;
                                final int[] newVals = new int[palCap];
                                Arrays.fill(newVals, -1);
                                for (int k = 0; k < palVals.length; k++) {
                                    final int ev = palVals[k];
                                    if (ev >= 0) {
                                        int ns = paletteHash(
                                            palTop[ev], palSide[ev], palTopTex[ev],
                                            palSideTex[ev], palTopTint[ev], palSideTint[ev]
                                        ) & palMask;
                                        while (newVals[ns] >= 0) {
                                            ns = (ns + 1) & palMask;
                                        }
                                        newVals[ns] = ev;
                                    }
                                }
                                palVals = newVals;
                            }
                            break;
                        }
                        if (palTop[existing] == topArgb
                            && palSide[existing] == sideArgb
                            && palTopTex[existing] == topTex
                            && palSideTex[existing] == sideTex
                            && palTopTint[existing] == topTint
                            && palSideTint[existing] == sideTint) {
                            pIdx = existing;
                            break;
                        }
                        slot = (slot + 1) & palMask;
                    }
                    yTopArr[cursor] = node.yTop();
                    thickArr[cursor] = (byte) (node.thickness() - 1);
                    shapeArr[cursor] = node.shape().id();
                    metaArr[cursor] = node.meta();
                    flagsArr[cursor] = node.flags();
                    palIdxArr[cursor] = (short) pIdx;
                    lightArr[cursor] = packLight(node.skyLight(), node.blockLight());
                    cursor++;
                }
            }

            final int[] topPalette = Arrays.copyOf(palTop, palSize);
            final int[] sidePalette = Arrays.copyOf(palSide, palSize);
            final int[] topTexPalette = anyTextured ? Arrays.copyOf(palTopTex, palSize) : null;
            final int[] sideTexPalette = anyTextured ? Arrays.copyOf(palSideTex, palSize) : null;
            final int[] topTintPalette = anyTextured ? Arrays.copyOf(palTopTint, palSize) : null;
            final int[] sideTintPalette = anyTextured ? Arrays.copyOf(palSideTint, palSize) : null;

            byte qFlags = (byte) (tier.code() & CHUNK_FLAG_TIER_MASK);
            if (provisionalBorder) qFlags |= CHUNK_FLAG_PROVISIONAL_BORDER;
            if (chunkHasLayerTruncation) qFlags |= CHUNK_FLAG_HAS_LAYER_TRUNCATION;
            if (chunkHasDepthTruncation) qFlags |= CHUNK_FLAG_HAS_DEPTH_TRUNCATION;

            final short finalMinY = totalNodes == 0 ? ChunkSnapshot.NO_SURFACE : (short) minY;
            final short finalMaxY = totalNodes == 0 ? ChunkSnapshot.NO_SURFACE : (short) maxY;

            return new ChunkShell(
                qFlags, source, revision, chunkWaterArgb, finalMinY, finalMaxY,
                topPalette, sidePalette, topTexPalette, sideTexPalette, topTintPalette, sideTintPalette,
                colOffsets, yTopArr, thickArr, shapeArr, metaArr, flagsArr, palIdxArr, lightArr,
                false
            );
        }

        private static boolean isDescendingByYTop(final List<CandidateNode> list) {
            for (int i = 1, n = list.size(); i < n; i++) {
                if (list.get(i).yTop() > list.get(i - 1).yTop()) {
                    return false;
                }
            }
            return true;
        }

        private static int paletteHash(
            final int topArgb,
            final int sideArgb,
            final int topTex,
            final int sideTex,
            final int topTint,
            final int sideTint
        ) {
            int h = topArgb * 0x9E3779B9;
            h = (h ^ sideArgb) * 0x85EBCA6B;
            h = (h ^ topTex) * 0xC2B2AE35;
            h = (h ^ sideTex) * 0x27D4EB2F;
            h = (h ^ topTint) * 0x165667B1;
            h ^= sideTint;
            return h ^ (h >>> 16);
        }
    }
}
