package cn.net.rms.confluxmap.core.oblique.mesh;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Immutable, GPU-ready mesh payload for one chunk or coarse tile.
 *
 * <p>Vertex data uses the tightly interleaved 24-byte layout described in
 * {@link MeshVertexFormat}, and index data is a tightly packed little-endian stream using
 * {@code uint16} whenever {@link #vertexCount()} fits in 16 bits (50% memory/VRAM savings) and
 * {@code uint32} otherwise. Both buffers are read-only and ready for direct {@code glBufferData} /
 * RenderPearl upload without per-vertex reformatting.
 *
 * <p>Indices are ordered in three contiguous segments so backends can bind a dedicated Early-Z
 * no-{@code discard} opaque shader, a cutout shader, and a translucent water shader against the
 * same vertex/index buffer:
 * <ol>
 *   <li>{@code [0, solidOpaqueIndexCount())} — pure opaque solid terrain (Early-Z safe)</li>
 *   <li>{@code [solidOpaqueIndexCount(), opaqueIndexCount())} — alpha-tested cutout foliage</li>
 *   <li>{@code [opaqueIndexCount(), indexCount())} — translucent water / glass</li>
 * </ol>
 *
 * <p>Vertex positions are stored relative to {@link #originX()}/{@link #originY()}/
 * {@link #originZ()}; add the origin to recover world coordinates.
 */
public final class ChunkMeshData {
    /** Estimated fixed object/header overhead included in {@link #estimatedHeapBytes()}. */
    public static final int OBJECT_OVERHEAD_BYTES = 168;

    private static final ByteBuffer EMPTY_BUFFER =
        ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN).asReadOnlyBuffer();

    private final int originX;
    private final int originY;
    private final int originZ;
    private final int lod;
    private final int spanBlocks;
    private final int minY;
    private final int maxY;
    private final int vertexCount;
    private final int indexCount;
    private final int solidOpaqueIndexCount;
    private final int opaqueIndexCount;
    private final boolean shortIndices;
    private final ByteBuffer vertexBuffer;
    private final ByteBuffer indexBuffer;
    private final int estimatedHeapBytes;

    private ChunkMeshData(
        final int originX,
        final int originY,
        final int originZ,
        final int lod,
        final int spanBlocks,
        final int minY,
        final int maxY,
        final int vertexCount,
        final int indexCount,
        final int solidOpaqueIndexCount,
        final int opaqueIndexCount,
        final boolean shortIndices,
        final ByteBuffer vertexBuffer,
        final ByteBuffer indexBuffer
    ) {
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
        this.lod = lod;
        this.spanBlocks = spanBlocks;
        this.minY = minY;
        this.maxY = maxY;
        this.vertexCount = vertexCount;
        this.indexCount = indexCount;
        this.solidOpaqueIndexCount = solidOpaqueIndexCount;
        this.opaqueIndexCount = opaqueIndexCount;
        this.shortIndices = shortIndices;
        this.vertexBuffer = vertexBuffer;
        this.indexBuffer = indexBuffer;
        this.estimatedHeapBytes = OBJECT_OVERHEAD_BYTES
            + vertexBuffer.capacity()
            + indexBuffer.capacity();
    }

    /** Returns an empty mesh (zero vertices, zero indices) for the given origin and LOD. */
    public static ChunkMeshData empty(
        final int originX,
        final int originY,
        final int originZ,
        final int lod
    ) {
        return empty(originX, originY, originZ, lod, 16);
    }

    /** Returns an empty mesh with explicit horizontal world span in blocks. */
    public static ChunkMeshData empty(
        final int originX,
        final int originY,
        final int originZ,
        final int lod,
        final int spanBlocks
    ) {
        return new ChunkMeshData(
            originX, originY, originZ, lod, Math.max(16, spanBlocks),
            0, 0, 0, 0, 0, 0, true, EMPTY_BUFFER, EMPTY_BUFFER
        );
    }

    /** Backward-compatible 2-bucket builder (treats all opaque indices as solid opaque). */
    static ChunkMeshData build(
        final int originX,
        final int originY,
        final int originZ,
        final int lod,
        final int[] vertexInts,
        final int vertexCount,
        final int[] opaqueIndices,
        final int opaqueIndexCount,
        final int[] translucentIndices,
        final int translucentIndexCount
    ) {
        return build(
            originX, originY, originZ, lod,
            vertexInts, vertexCount,
            opaqueIndices, opaqueIndexCount,
            null, 0,
            translucentIndices, translucentIndexCount,
            Float.NaN, Float.NaN
        );
    }

    /**
     * Builds an immutable mesh from scratch-array storage with three index buckets
     * (solid opaque -> cutout -> translucent) and optional precomputed relative Y bounds.
     */
    static ChunkMeshData build(
        final int originX,
        final int originY,
        final int originZ,
        final int lod,
        final int[] vertexInts,
        final int vertexCount,
        final int[] solidOpaqueIndices,
        final int solidOpaqueIndexCount,
        final int[] cutoutIndices,
        final int cutoutIndexCount,
        final int[] translucentIndices,
        final int translucentIndexCount,
        final float precomputedMinRelY,
        final float precomputedMaxRelY
    ) {
        return build(
            originX, originY, originZ, lod, 16,
            vertexInts, vertexCount,
            solidOpaqueIndices, solidOpaqueIndexCount,
            cutoutIndices, cutoutIndexCount,
            translucentIndices, translucentIndexCount,
            precomputedMinRelY, precomputedMaxRelY,
            null
        );
    }

    static ChunkMeshData build(
        final int originX,
        final int originY,
        final int originZ,
        final int lod,
        final int spanBlocks,
        final int[] vertexInts,
        final int vertexCount,
        final int[] solidOpaqueIndices,
        final int solidOpaqueIndexCount,
        final int[] cutoutIndices,
        final int cutoutIndexCount,
        final int[] translucentIndices,
        final int translucentIndexCount,
        final float precomputedMinRelY,
        final float precomputedMaxRelY,
        final short[] shortIndexScratch
    ) {
        if (vertexCount < 0
            || solidOpaqueIndexCount < 0
            || cutoutIndexCount < 0
            || translucentIndexCount < 0) {
            throw new IllegalArgumentException("Negative mesh count");
        }
        final int opaqueIndexCount = solidOpaqueIndexCount + cutoutIndexCount;
        final int indexCount = opaqueIndexCount + translucentIndexCount;
        if (vertexCount == 0 || indexCount == 0) {
            return empty(originX, originY, originZ, lod, spanBlocks);
        }

        final int expectedVertsInts = vertexCount * MeshVertexFormat.VERTEX_INTS;
        if (vertexInts == null || vertexInts.length < expectedVertsInts) {
            throw new IllegalArgumentException("Vertex storage too small");
        }
        if (solidOpaqueIndexCount > 0
            && (solidOpaqueIndices == null || solidOpaqueIndices.length < solidOpaqueIndexCount)) {
            throw new IllegalArgumentException("Solid opaque index storage too small");
        }
        if (cutoutIndexCount > 0
            && (cutoutIndices == null || cutoutIndices.length < cutoutIndexCount)) {
            throw new IllegalArgumentException("Cutout index storage too small");
        }
        if (translucentIndexCount > 0
            && (translucentIndices == null || translucentIndices.length < translucentIndexCount)) {
            throw new IllegalArgumentException("Translucent index storage too small");
        }

        final int vertexBytes = vertexCount * MeshVertexFormat.VERTEX_BYTES;
        final ByteBuffer vb = ByteBuffer.allocate(vertexBytes).order(ByteOrder.LITTLE_ENDIAN);
        vb.asIntBuffer().put(vertexInts, 0, expectedVertsInts);
        vb.position(0).limit(vertexBytes);
        final ByteBuffer readOnlyVb = vb.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);

        final boolean useShortIndices = vertexCount <= 65_535;
        final int indexBytes = indexCount
            * (useShortIndices ? MeshVertexFormat.SHORT_INDEX_BYTES : MeshVertexFormat.INDEX_BYTES);
        final ByteBuffer ib = ByteBuffer.allocate(indexBytes).order(ByteOrder.LITTLE_ENDIAN);
        if (useShortIndices) {
            final java.nio.ShortBuffer ibShorts = ib.asShortBuffer();
            if (shortIndexScratch != null && shortIndexScratch.length >= indexCount) {
                int dst = 0;
                for (int i = 0; i < solidOpaqueIndexCount; i++) {
                    shortIndexScratch[dst++] = (short) solidOpaqueIndices[i];
                }
                for (int i = 0; i < cutoutIndexCount; i++) {
                    shortIndexScratch[dst++] = (short) cutoutIndices[i];
                }
                for (int i = 0; i < translucentIndexCount; i++) {
                    shortIndexScratch[dst++] = (short) translucentIndices[i];
                }
                ibShorts.put(shortIndexScratch, 0, indexCount);
            } else {
                for (int i = 0; i < solidOpaqueIndexCount; i++) {
                    ibShorts.put((short) solidOpaqueIndices[i]);
                }
                for (int i = 0; i < cutoutIndexCount; i++) {
                    ibShorts.put((short) cutoutIndices[i]);
                }
                for (int i = 0; i < translucentIndexCount; i++) {
                    ibShorts.put((short) translucentIndices[i]);
                }
            }
        } else {
            final java.nio.IntBuffer ibInts = ib.asIntBuffer();
            if (solidOpaqueIndexCount > 0) {
                ibInts.put(solidOpaqueIndices, 0, solidOpaqueIndexCount);
            }
            if (cutoutIndexCount > 0) {
                ibInts.put(cutoutIndices, 0, cutoutIndexCount);
            }
            if (translucentIndexCount > 0) {
                ibInts.put(translucentIndices, 0, translucentIndexCount);
            }
        }
        ib.position(0).limit(indexBytes);
        final ByteBuffer readOnlyIb = ib.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);

        // World-space vertical bounds (fast path uses precomputed bounds from mesher Scratch).
        final float minWorldY;
        final float maxWorldY;
        if (Float.isFinite(precomputedMinRelY) && Float.isFinite(precomputedMaxRelY)) {
            minWorldY = precomputedMinRelY + originY;
            maxWorldY = precomputedMaxRelY + originY;
        } else {
            float lo = Float.POSITIVE_INFINITY;
            float hi = Float.NEGATIVE_INFINITY;
            for (int v = 0; v < vertexCount; v++) {
                final float worldY =
                    Float.intBitsToFloat(vertexInts[v * MeshVertexFormat.VERTEX_INTS + 1]) + originY;
                if (worldY < lo) lo = worldY;
                if (worldY > hi) hi = worldY;
            }
            minWorldY = lo;
            maxWorldY = hi;
        }
        final int minY = (int) Math.floor(minWorldY);
        final int maxY = (int) Math.ceil(maxWorldY);

        return new ChunkMeshData(
            originX, originY, originZ, lod, Math.max(16, spanBlocks), minY, maxY,
            vertexCount, indexCount, solidOpaqueIndexCount, opaqueIndexCount, useShortIndices,
            readOnlyVb, readOnlyIb
        );
    }

    public int originX() { return originX; }
    public int originY() { return originY; }
    public int originZ() { return originZ; }
    public int lod() { return lod; }
    /** Horizontal world footprint of this mesh in blocks (16 for chunk meshes, {@code 16 << lod} for macro-tiles). */
    public int spanBlocks() { return spanBlocks; }

    /** Minimum world-space Y covered by emitted vertices, floored. Zero for an empty mesh. */
    public int minY() { return minY; }

    /** Maximum world-space Y covered by emitted vertices, ceiled. Zero for an empty mesh. */
    public int maxY() { return maxY; }

    public int vertexCount() { return vertexCount; }

    /** Total number of indices (solid opaque + cutout + translucent). */
    public int indexCount() { return indexCount; }

    /** Number of pure solid opaque indices occupying {@code [0, solidOpaqueIndexCount())}. */
    public int solidOpaqueIndexCount() { return solidOpaqueIndexCount; }

    /** Number of cutout foliage indices occupying {@code [solidOpaqueIndexCount(), opaqueIndexCount())}. */
    public int cutoutIndexCount() { return opaqueIndexCount - solidOpaqueIndexCount; }

    /** Number of opaque + cutout indices occupying {@code [0, opaqueIndexCount())}. */
    public int opaqueIndexCount() { return opaqueIndexCount; }

    /** Number of translucent water/glass indices occupying {@code [opaqueIndexCount(), indexCount())}. */
    public int translucentIndexCount() { return indexCount - opaqueIndexCount; }

    /** Number of opaque + cutout triangle indices. */
    public int opaqueTriangleCount() { return opaqueIndexCount / 3; }

    /** Number of translucent water triangle indices. */
    public int translucentTriangleCount() { return translucentIndexCount() / 3; }

    /** True when indices are packed as unsigned 16-bit ({@code uint16}) instead of {@code uint32}. */
    public boolean shortIndices() { return shortIndices; }

    /** Byte size of one index element: {@code 2} for {@code uint16}, {@code 4} for {@code uint32}. */
    public int indexBytesPerElement() {
        return shortIndices ? MeshVertexFormat.SHORT_INDEX_BYTES : MeshVertexFormat.INDEX_BYTES;
    }

    public boolean isEmpty() { return vertexCount == 0 || indexCount == 0; }

    /** Read-only little-endian interleaved vertex buffer (24 bytes per vertex). */
    public ByteBuffer vertexBuffer() { return vertexBuffer; }

    /** Read-only little-endian index buffer ({@code uint16} when {@link #shortIndices()}, else {@code uint32}). */
    public ByteBuffer indexBuffer() { return indexBuffer; }

    /** Estimated resident heap footprint including buffer capacity and fixed object overhead. */
    public int estimatedHeapBytes() { return estimatedHeapBytes; }

    public int vertexStride() { return MeshVertexFormat.VERTEX_BYTES; }

    // ---- Convenience absolute readers (safe for concurrent readers) ---------------------

    public float vertexX(final int vertexIndex) {
        return vertexBuffer.getFloat(vertexIndex * MeshVertexFormat.VERTEX_BYTES + MeshVertexFormat.OFFSET_POSITION);
    }

    public float vertexY(final int vertexIndex) {
        return vertexBuffer.getFloat(vertexIndex * MeshVertexFormat.VERTEX_BYTES + MeshVertexFormat.OFFSET_POSITION + 4);
    }

    public float vertexZ(final int vertexIndex) {
        return vertexBuffer.getFloat(vertexIndex * MeshVertexFormat.VERTEX_BYTES + MeshVertexFormat.OFFSET_POSITION + 8);
    }

    public int vertexAttributes(final int vertexIndex) {
        return vertexBuffer.getInt(vertexIndex * MeshVertexFormat.VERTEX_BYTES + MeshVertexFormat.OFFSET_ATTRIBUTES);
    }

    /** Packed ARGB color ({@code 0xAARRGGBB}) of one vertex. */
    public int vertexColor(final int vertexIndex) {
        return vertexBuffer.getInt(vertexIndex * MeshVertexFormat.VERTEX_BYTES + MeshVertexFormat.OFFSET_COLOR);
    }

    /** Packed texture slot word ({@code baseTexId | (overlayTexId << 16)}) of one vertex. */
    public int vertexTexSlot(final int vertexIndex) {
        return vertexBuffer.getInt(vertexIndex * MeshVertexFormat.VERTEX_BYTES + MeshVertexFormat.OFFSET_TEX_SLOT);
    }

    public int index(final int indexOffset) {
        if (shortIndices) {
            return indexBuffer.getShort(indexOffset * MeshVertexFormat.SHORT_INDEX_BYTES) & 0xFFFF;
        }
        return indexBuffer.getInt(indexOffset * MeshVertexFormat.INDEX_BYTES);
    }

    /** Copies raw vertex ints (for diagnostics/tests). */
    public int[] copyVertexInts() {
        final int[] out = new int[vertexCount * MeshVertexFormat.VERTEX_INTS];
        final ByteBuffer dup = vertexBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        dup.position(0);
        dup.asIntBuffer().get(out);
        return out;
    }

    /** Copies all indices in draw order (solid opaque -> cutout -> translucent). */
    public int[] copyIndices() {
        final int[] out = new int[indexCount];
        final ByteBuffer dup = indexBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        dup.position(0);
        if (shortIndices) {
            final java.nio.ShortBuffer sb = dup.asShortBuffer();
            for (int i = 0; i < indexCount; i++) {
                out[i] = sb.get() & 0xFFFF;
            }
        } else {
            dup.asIntBuffer().get(out);
        }
        return out;
    }

    @Override
    public String toString() {
        return "ChunkMeshData{origin=(" + originX + "," + originY + "," + originZ + ")"
            + ", lod=" + lod + ", verts=" + vertexCount + ", indices=" + indexCount
            + ", solidIdx=" + solidOpaqueIndexCount + ", cutoutIdx=" + cutoutIndexCount()
            + ", translucentIdx=" + translucentIndexCount()
            + ", idxBits=" + (shortIndices ? 16 : 32)
            + ", y=[" + minY + ".." + maxY + "], bytes=" + estimatedHeapBytes + "}";
    }
}
