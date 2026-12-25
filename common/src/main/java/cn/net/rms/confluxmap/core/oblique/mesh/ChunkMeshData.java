package cn.net.rms.confluxmap.core.oblique.mesh;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Immutable, GPU-ready mesh payload for one chunk or coarse tile.
 *
 * <p>Vertex data uses the tightly interleaved 20-byte layout described in
 * {@link MeshVertexFormat}, and index data is a tightly packed little-endian {@code uint32}
 * stream. Both buffers are read-only and ready for direct {@code glBufferData} / RenderPearl
 * upload without per-vertex reformatting.
 *
 * <p>Opaque and cutout geometry is rendered first; translucent fluid geometry second. Indices are
 * ordered so {@code [0, opaqueIndexCount())} selects opaque + cutout triangles and
 * {@code [opaqueIndexCount(), indexCount())} selects translucent water triangles. Backends can
 * therefore issue two {@code glDrawElements} calls with the same vertex buffer (offsetting the
 * translucent call by {@code opaqueIndexCount() * 4} bytes).
 *
 * <p>Vertex positions are stored relative to {@link #originX()}/{@link #originY()}/
 * {@link #originZ()}; add the origin to recover world coordinates.
 */
public final class ChunkMeshData {
    /** Estimated fixed object/header overhead included in {@link #estimatedHeapBytes()}. */
    public static final int OBJECT_OVERHEAD_BYTES = 160;

    private static final ByteBuffer EMPTY_BUFFER =
        ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN).asReadOnlyBuffer();

    private final int originX;
    private final int originY;
    private final int originZ;
    private final int lod;
    private final int minY;
    private final int maxY;
    private final int vertexCount;
    private final int indexCount;
    private final int opaqueIndexCount;
    private final ByteBuffer vertexBuffer;
    private final ByteBuffer indexBuffer;
    private final int estimatedHeapBytes;

    private ChunkMeshData(
        final int originX,
        final int originY,
        final int originZ,
        final int lod,
        final int minY,
        final int maxY,
        final int vertexCount,
        final int indexCount,
        final int opaqueIndexCount,
        final ByteBuffer vertexBuffer,
        final ByteBuffer indexBuffer
    ) {
        this.originX = originX;
        this.originY = originY;
        this.originZ = originZ;
        this.lod = lod;
        this.minY = minY;
        this.maxY = maxY;
        this.vertexCount = vertexCount;
        this.indexCount = indexCount;
        this.opaqueIndexCount = opaqueIndexCount;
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
        return new ChunkMeshData(
            originX, originY, originZ, lod, 0, 0, 0, 0, 0, EMPTY_BUFFER, EMPTY_BUFFER
        );
    }

    /**
     * Builds an immutable mesh from scratch-array storage. Vertex integers follow
     * {@link MeshVertexFormat#VERTEX_INTS}: three raw float bit patterns, packed attributes,
     * ARGB. Indices are concatenated as opaque+cutout first, then translucent.
     */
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
        if (vertexCount < 0 || opaqueIndexCount < 0 || translucentIndexCount < 0) {
            throw new IllegalArgumentException("Negative mesh count");
        }
        final int indexCount = opaqueIndexCount + translucentIndexCount;
        if (vertexCount == 0 || indexCount == 0) {
            return empty(originX, originY, originZ, lod);
        }

        final int expectedVertsInts = vertexCount * MeshVertexFormat.VERTEX_INTS;
        if (vertexInts == null || vertexInts.length < expectedVertsInts) {
            throw new IllegalArgumentException("Vertex storage too small");
        }
        if (opaqueIndexCount > 0 && (opaqueIndices == null || opaqueIndices.length < opaqueIndexCount)) {
            throw new IllegalArgumentException("Opaque index storage too small");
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

        final int indexBytes = indexCount * MeshVertexFormat.INDEX_BYTES;
        final ByteBuffer ib = ByteBuffer.allocate(indexBytes).order(ByteOrder.LITTLE_ENDIAN);
        final java.nio.IntBuffer ibInts = ib.asIntBuffer();
        if (opaqueIndexCount > 0) {
            ibInts.put(opaqueIndices, 0, opaqueIndexCount);
        }
        if (translucentIndexCount > 0) {
            ibInts.put(translucentIndices, 0, translucentIndexCount);
        }
        ib.position(0).limit(indexBytes);
        final ByteBuffer readOnlyIb = ib.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);

        // World-space vertical bounds derived from the emitted vertices.
        float minWorldY = Float.POSITIVE_INFINITY;
        float maxWorldY = Float.NEGATIVE_INFINITY;
        for (int v = 0; v < vertexCount; v++) {
            final float relY = Float.intBitsToFloat(vertexInts[v * MeshVertexFormat.VERTEX_INTS + 1]);
            final float worldY = relY + originY;
            if (worldY < minWorldY) minWorldY = worldY;
            if (worldY > maxWorldY) maxWorldY = worldY;
        }
        final int minY = (int) Math.floor(minWorldY);
        final int maxY = (int) Math.ceil(maxWorldY);

        return new ChunkMeshData(
            originX, originY, originZ, lod, minY, maxY,
            vertexCount, indexCount, opaqueIndexCount,
            readOnlyVb, readOnlyIb
        );
    }

    public int originX() { return originX; }
    public int originY() { return originY; }
    public int originZ() { return originZ; }
    public int lod() { return lod; }

    /** Minimum world-space Y covered by emitted vertices, floored. Zero for an empty mesh. */
    public int minY() { return minY; }

    /** Maximum world-space Y covered by emitted vertices, ceiled. Zero for an empty mesh. */
    public int maxY() { return maxY; }

    public int vertexCount() { return vertexCount; }

    /** Total number of indices (opaque + cutout + translucent). */
    public int indexCount() { return indexCount; }

    /** Number of opaque + cutout indices occupying the first index range. */
    public int opaqueIndexCount() { return opaqueIndexCount; }

    /** Number of translucent water indices occupying the trailing index range. */
    public int translucentIndexCount() { return indexCount - opaqueIndexCount; }

    /** Number of opaque + cutout triangle indices. */
    public int opaqueTriangleCount() { return opaqueIndexCount / 3; }

    /** Number of translucent water triangle indices. */
    public int translucentTriangleCount() { return translucentIndexCount() / 3; }

    public boolean isEmpty() { return vertexCount == 0 || indexCount == 0; }

    /** Read-only little-endian interleaved vertex buffer (20 bytes per vertex). */
    public ByteBuffer vertexBuffer() { return vertexBuffer; }

    /** Read-only little-endian uint32 index buffer (opaque range first, translucent range last). */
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

    public int index(final int indexOffset) {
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

    /** Copies all indices in draw order (opaque first, then translucent). */
    public int[] copyIndices() {
        final int[] out = new int[indexCount];
        final ByteBuffer dup = indexBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        dup.position(0);
        dup.asIntBuffer().get(out);
        return out;
    }

    @Override
    public String toString() {
        return "ChunkMeshData{origin=(" + originX + "," + originY + "," + originZ + ")"
            + ", lod=" + lod + ", verts=" + vertexCount + ", indices=" + indexCount
            + ", opaqueIdx=" + opaqueIndexCount + ", translucentIdx=" + translucentIndexCount()
            + ", y=[" + minY + ".." + maxY + "], bytes=" + estimatedHeapBytes + "}";
    }
}
