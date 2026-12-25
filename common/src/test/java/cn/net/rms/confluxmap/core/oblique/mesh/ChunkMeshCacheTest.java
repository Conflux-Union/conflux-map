package cn.net.rms.confluxmap.core.oblique.mesh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import org.junit.jupiter.api.Test;

/**
 * Verifies bounded LRU eviction, chunk/region/epoch invalidation, and session clear behavior of
 * {@link ChunkMeshCache}.
 */
class ChunkMeshCacheTest {
    private static ChunkMeshData syntheticMesh(final int quads) {
        final int vertexCount = quads * 4;
        final int[] verts = new int[vertexCount * MeshVertexFormat.VERTEX_INTS];
        final int[] indices = new int[quads * 6];
        for (int q = 0; q < quads; q++) {
            for (int k = 0; k < 4; k++) {
                final int v = q * 4 + k;
                final int base = v * MeshVertexFormat.VERTEX_INTS;
                verts[base] = Float.floatToRawIntBits(k * 0.5f);
                verts[base + 1] = Float.floatToRawIntBits(q);
                verts[base + 2] = 0;
                verts[base + 3] = MeshVertexFormat.packAttributes(MeshVertexFormat.FACE_POS_Y, 3, 0, 0);
                verts[base + 4] = 0xFF808080;
            }
            final int ib = q * 6;
            final int v0 = q * 4;
            indices[ib] = v0;
            indices[ib + 1] = v0 + 1;
            indices[ib + 2] = v0 + 2;
            indices[ib + 3] = v0;
            indices[ib + 4] = v0 + 2;
            indices[ib + 5] = v0 + 3;
        }
        return ChunkMeshData.build(
            0, 0, 0, 0,
            verts, vertexCount,
            indices, indices.length,
            new int[0], 0
        );
    }

    private static ChunkMeshKey key(
        final DimensionId dim,
        final MapLayer.Type layer,
        final int lod,
        final int cx,
        final int cz,
        final long epoch
    ) {
        return new ChunkMeshKey(dim, layer, lod, cx, cz, epoch);
    }

    @Test
    void lruEvictionRespectsByteBudget() {
        final ChunkMeshData mesh = syntheticMesh(2);
        final long entryBytes = mesh.estimatedHeapBytes();
        assertTrue(entryBytes > 0);
        final ChunkMeshCache cache = new ChunkMeshCache(entryBytes * 2);
        assertEquals(entryBytes * 2, cache.maxBytes());

        final DimensionId dim = DimensionId.OVERWORLD;
        final ChunkMeshKey k0 = key(dim, MapLayer.Type.SURFACE, 0, 0, 0, 1);
        final ChunkMeshKey k1 = key(dim, MapLayer.Type.SURFACE, 0, 1, 0, 1);
        final ChunkMeshKey k2 = key(dim, MapLayer.Type.SURFACE, 0, 2, 0, 1);
        final ChunkMeshKey k3 = key(dim, MapLayer.Type.SURFACE, 0, 3, 0, 1);

        cache.put(k0, mesh);
        cache.put(k1, mesh);
        assertEquals(2, cache.residentCount());
        assertEquals(entryBytes * 2, cache.residentBytes());
        assertEquals(0, cache.evictions());

        // Touch k0 so k1 becomes the least-recently-used entry.
        assertNotNull(cache.get(k0));
        assertEquals(1, cache.hits());

        cache.put(k2, mesh);
        assertEquals(2, cache.residentCount());
        assertEquals(entryBytes * 2, cache.residentBytes());
        assertEquals(1, cache.evictions());
        assertNotNull(cache.get(k0), "Recently used entry must survive");
        assertNull(cache.get(k1), "Least recently used entry must be evicted");
        assertNotNull(cache.get(k2));
        assertEquals(1, cache.misses());

        // Putting an oversized mesh never exceeds the budget and does not retain the entry.
        final ChunkMeshData oversized = syntheticMesh(200);
        assertTrue(oversized.estimatedHeapBytes() > cache.maxBytes());
        cache.put(k3, oversized);
        assertNull(cache.get(k3));
        assertTrue(cache.residentBytes() <= cache.maxBytes());
        assertEquals(2, cache.residentCount());

        // Replacing a resident key must not leak its old byte accounting.
        final ChunkMeshCache small = new ChunkMeshCache(entryBytes);
        small.put(k0, mesh);
        assertEquals(entryBytes, small.residentBytes());
        small.put(k0, mesh);
        assertEquals(1, small.residentCount());
        assertEquals(entryBytes, small.residentBytes());
        assertEquals(0, small.evictions());
    }

    @Test
    void invalidationRemovesTargetedChunksAndRegions() {
        final ChunkMeshCache cache = new ChunkMeshCache();
        final ChunkMeshData mesh = syntheticMesh(1);
        final DimensionId overworld = DimensionId.OVERWORLD;
        final DimensionId nether = DimensionId.NETHER;

        final ChunkMeshKey owChunk = key(overworld, MapLayer.Type.SURFACE, 0, 0, 0, 1);
        final ChunkMeshKey owChunkLod1 = key(overworld, MapLayer.Type.SURFACE, 1, 0, 0, 1);
        final ChunkMeshKey owCave = key(overworld, MapLayer.Type.CAVE_AUTO, 0, 0, 0, 1);
        final ChunkMeshKey owFar = key(overworld, MapLayer.Type.SURFACE, 0, 17, -2, 1);
        final ChunkMeshKey netherChunk = key(nether, MapLayer.Type.SURFACE, 0, 0, 0, 2);
        final ChunkMeshKey owNeighbor = key(overworld, MapLayer.Type.SURFACE, 0, 1, 0, 1);

        cache.put(owChunk, mesh);
        cache.put(owChunkLod1, mesh);
        cache.put(owCave, mesh);
        cache.put(owFar, mesh);
        cache.put(netherChunk, mesh);
        cache.put(owNeighbor, mesh);
        assertEquals(6, cache.residentCount());

        assertEquals(3, cache.invalidateChunk(overworld, 0, 0));
        assertEquals(3, cache.residentCount());
        assertNull(cache.get(owChunk));
        assertNull(cache.get(owChunkLod1));
        assertNull(cache.get(owCave));
        assertNotNull(cache.get(owNeighbor));
        assertNotNull(cache.get(owFar));
        assertNotNull(cache.get(netherChunk));

        // Region (1, -1) holds chunk (17, -2); floorDiv semantics for negative coordinates.
        assertEquals(1, cache.invalidateRegion(overworld, 1, -1));
        assertNull(cache.get(owFar));
        assertNotNull(cache.get(owNeighbor));
        assertNotNull(cache.get(netherChunk));
        assertEquals(2, cache.residentCount());

        // Dimension-scoped invalidation leaves other dimensions intact.
        assertEquals(1, cache.invalidateDimension(overworld));
        assertNull(cache.get(owNeighbor));
        assertNotNull(cache.get(netherChunk));

        // Stale epoch invalidation.
        final ChunkMeshKey oldEpoch = key(nether, MapLayer.Type.SURFACE, 0, 5, 5, 1);
        final ChunkMeshKey newEpoch = key(nether, MapLayer.Type.SURFACE, 0, 5, 5, 2);
        cache.put(oldEpoch, mesh);
        cache.put(newEpoch, mesh);
        assertEquals(1, cache.invalidateStaleEpoch(nether, 2));
        assertNull(cache.get(oldEpoch));
        assertNotNull(cache.get(newEpoch));
        assertNotNull(cache.get(netherChunk));

        // remove(key) deletes exactly one entry and updates byte accounting.
        final long before = cache.residentBytes();
        final long removedBytes = cache.remove(newEpoch).estimatedHeapBytes();
        assertEquals(before - removedBytes, cache.residentBytes());
        assertNull(cache.get(newEpoch));
    }

    @Test
    void sessionClearResetsBytesAndEvictionStats() {
        final ChunkMeshData mesh = syntheticMesh(2);
        final long entryBytes = mesh.estimatedHeapBytes();
        final ChunkMeshCache cache = new ChunkMeshCache(entryBytes);
        final DimensionId dim = DimensionId.OVERWORLD;
        final ChunkMeshKey k0 = key(dim, MapLayer.Type.SURFACE, 0, 0, 0, 1);
        final ChunkMeshKey k1 = key(dim, MapLayer.Type.SURFACE, 0, 1, 0, 1);

        cache.put(k0, mesh);
        cache.put(k1, mesh); // evicts k0
        assertEquals(1, cache.evictions());
        assertNotNull(cache.get(k1));
        assertNull(cache.get(k0));
        assertEquals(entryBytes, cache.residentBytes());

        cache.clear();
        assertEquals(0, cache.residentCount());
        assertEquals(0L, cache.residentBytes());
        assertEquals(0L, cache.evictions());
        assertEquals(0L, cache.hits());
        assertEquals(0L, cache.misses());
        assertNull(cache.get(k1));

        // Cache remains usable after a session clear.
        cache.put(k1, mesh);
        assertEquals(1, cache.residentCount());
        assertEquals(entryBytes, cache.residentBytes());
    }
}
