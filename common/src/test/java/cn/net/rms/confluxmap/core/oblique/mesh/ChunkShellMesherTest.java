package cn.net.rms.confluxmap.core.oblique.mesh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.oblique.CompositeColumnView;
import cn.net.rms.confluxmap.core.oblique.ObliqueColumnSource;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java verification of {@link ChunkShellMesher}: neighbor-aware culling, overhang/bridge
 * preservation, shape variety with opaque/translucent and cutout separation, deterministic AO,
 * K=1/predicted fallback, coarse LOD reduction, and empty chunks.
 */
class ChunkShellMesherTest {
    private static final int GROUND_TOP = 0xFF5B8C3A;
    private static final int GROUND_SIDE = 0xFF6B4A2E;
    private static final int BRIDGE_TOP = 0xFF8A7A66;
    private static final int BRIDGE_SIDE = 0xFF73614E;
    private static final int WATER_TOP = 0x803F76E4;
    private static final int WATER_SIDE = 0x803566C9;
    private static final int WALL_TOP = 0xFF9A9A9A;
    private static final int WALL_SIDE = 0xFF808080;

    private static ChunkShell.Builder newBuilder() {
        return new ChunkShell.Builder(ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L);
    }

    private static CompositeColumnView singleChunkView(final ChunkShell shell) {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(0, 0, shell);
        return view;
    }

    // ---- Mesh structural validation -----------------------------------------------------

    private static final class QuadInfo {
        final int faceDir;
        final int attrs;
        final int color;
        final boolean translucentRange;
        final float[] vx = new float[4];
        final float[] vy = new float[4];
        final float[] vz = new float[4];

        QuadInfo(final int faceDir, final int attrs, final int color, final boolean translucentRange) {
            this.faceDir = faceDir;
            this.attrs = attrs;
            this.color = color;
            this.translucentRange = translucentRange;
        }

        float minY() {
            float m = Float.POSITIVE_INFINITY;
            for (final float y : vy) m = Math.min(m, y);
            return m;
        }

        float maxY() {
            float m = Float.NEGATIVE_INFINITY;
            for (final float y : vy) m = Math.max(m, y);
            return m;
        }
    }

    private static List<QuadInfo> decodeQuads(final ChunkMeshData mesh) {
        final List<QuadInfo> out = new ArrayList<>();
        for (int i = 0; i < mesh.indexCount(); i += 6) {
            final int v0 = mesh.index(i);
            final int v1 = mesh.index(i + 1);
            final int v2 = mesh.index(i + 2);
            final int v3 = mesh.index(i + 5);
            final int attrs = mesh.vertexAttributes(v0);
            final int faceDir = MeshVertexFormat.faceDir(attrs);
            final QuadInfo q = new QuadInfo(
                faceDir,
                attrs,
                mesh.vertexColor(v0),
                i >= mesh.opaqueIndexCount()
            );
            final int[] vs = {v0, v1, v2, v3};
            for (int k = 0; k < 4; k++) {
                final int v = vs[k];
                assertEquals(faceDir, MeshVertexFormat.faceDir(mesh.vertexAttributes(v)),
                    "All vertices of a quad must share a face direction");
                q.vx[k] = mesh.vertexX(v) + mesh.originX();
                q.vy[k] = mesh.vertexY(v) + mesh.originY();
                q.vz[k] = mesh.vertexZ(v) + mesh.originZ();
            }
            out.add(q);
        }
        return out;
    }

    private static void assertValidMesh(final ChunkMeshData mesh) {
        assertNotNull(mesh);
        assertTrue(mesh.indexCount() % 6 == 0, "Quads must be emitted as 2 triangles");
        assertTrue(mesh.opaqueIndexCount() % 6 == 0);
        assertTrue(mesh.translucentIndexCount() % 6 == 0);
        if (mesh.isEmpty()) {
            assertEquals(0, mesh.vertexCount());
            assertEquals(0, mesh.indexCount());
            return;
        }
        assertTrue(mesh.estimatedHeapBytes() >= mesh.vertexCount() * MeshVertexFormat.VERTEX_BYTES);
        assertTrue(mesh.minY() <= mesh.maxY());

        for (int v = 0; v < mesh.vertexCount(); v++) {
            final float x = mesh.vertexX(v);
            final float y = mesh.vertexY(v);
            final float z = mesh.vertexZ(v);
            assertTrue(Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z),
                "Vertex coordinates must be finite");
            final int attrs = mesh.vertexAttributes(v);
            final int dir = MeshVertexFormat.faceDir(attrs);
            assertTrue(dir >= 0 && dir < MeshVertexFormat.FACE_DIR_COUNT, "Valid face direction");
            final int ao = MeshVertexFormat.ao(attrs);
            assertTrue(ao >= 0 && ao <= 3, "AO in 0..3");
            final int light = MeshVertexFormat.blockLight(attrs);
            assertTrue(light >= 0 && light <= 15, "Block light in 0..15");
            assertEquals(0, attrs & MeshVertexFormat.RESERVED_MASK, "Reserved bits zero");
            final float nx = MeshVertexFormat.normalX(dir);
            final float ny = MeshVertexFormat.normalY(dir);
            final float nz = MeshVertexFormat.normalZ(dir);
            assertEquals(1.0f, nx * nx + ny * ny + nz * nz, 1e-4f, "Normal must be unit length");
        }

        final int[] idx = mesh.copyIndices();
        for (int i = 0; i < idx.length; i++) {
            assertTrue(idx[i] >= 0 && idx[i] < mesh.vertexCount(), "Index bounds");
        }
        for (int i = 0; i < idx.length; i += 3) {
            final int a = idx[i];
            final int b = idx[i + 1];
            final int c = idx[i + 2];
            final float ax = mesh.vertexX(a), ay = mesh.vertexY(a), az = mesh.vertexZ(a);
            final float bx = mesh.vertexX(b), by = mesh.vertexY(b), bz = mesh.vertexZ(b);
            final float cx = mesh.vertexX(c), cy = mesh.vertexY(c), cz = mesh.vertexZ(c);
            final float e1x = bx - ax, e1y = by - ay, e1z = bz - az;
            final float e2x = cx - ax, e2y = cy - ay, e2z = cz - az;
            final float nx = e1y * e2z - e1z * e2y;
            final float ny = e1z * e2x - e1x * e2z;
            final float nz = e1x * e2y - e1y * e2x;
            final float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            assertTrue(len > 1e-6f, "Triangle must be non-degenerate");
            final int dir = MeshVertexFormat.faceDir(mesh.vertexAttributes(a));
            final float dot = (nx * MeshVertexFormat.normalX(dir)
                + ny * MeshVertexFormat.normalY(dir)
                + nz * MeshVertexFormat.normalZ(dir)) / len;
            assertTrue(dot > 0.9f, "Triangle winding must agree with packed normal, dot=" + dot);
        }

        // Translucent flag must agree with the index range it is drawn from.
        for (int i = 0; i < idx.length; i++) {
            final boolean translucent = (i >= mesh.opaqueIndexCount());
            final boolean vertexTranslucent =
                MeshVertexFormat.isTranslucent(mesh.vertexAttributes(idx[i]));
            assertEquals(translucent, vertexTranslucent,
                "Opaque/translucent index ranges must match vertex flags");
        }
    }

    // ---- Tests -------------------------------------------------------------------------

    @Test
    void flatOpaqueTerrainCullsHiddenInteriorSideFaces() {
        final ChunkShell.Builder b = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                b.addSegment(lx, lz, 0, 1, ShellShape.FULL_CUBE, (short) 9, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 15, 0, 16);
            }
        }
        final ChunkShell shell = b.build();
        final CompositeColumnView view = singleChunkView(shell);
        final ChunkMeshData mesh = ChunkShellMesher.meshChunk(view, 0, 0, 0);
        assertValidMesh(mesh);
        assertFalse(mesh.isEmpty());
        assertEquals(0, mesh.lod());
        assertEquals(0, mesh.originX());
        assertEquals(0, mesh.originZ());

        final List<QuadInfo> quads = decodeQuads(mesh);
        int top = 0, bottom = 0, sides = 0;
        for (final QuadInfo q : quads) {
            if (q.faceDir == MeshVertexFormat.FACE_POS_Y) top++;
            else if (q.faceDir == MeshVertexFormat.FACE_NEG_Y) bottom++;
            else sides++;
        }
        assertEquals(256, top, "One top face per column");
        assertEquals(256, bottom, "Exposed underside per column");
        // Only the four chunk-boundary rings survive; all 2 * 16 * 15 internal vertical faces are culled.
        assertEquals(4 * 16, sides, "Interior side faces between adjacent solid columns must be culled");
        assertEquals(576 * 4, mesh.vertexCount());
        assertEquals(576 * 6, mesh.indexCount());
        assertEquals(mesh.indexCount(), mesh.opaqueIndexCount());
        assertEquals(0, mesh.translucentIndexCount());
        assertEquals(0, mesh.minY());
        assertEquals(1, mesh.maxY());
    }

    @Test
    void overhangBridgePreservesUndersideAndExposedOverhangFaces() {
        final ChunkShell.Builder b = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                // Interior 8x8 bridge slab with a 4-block air gap above the ground.
                if (lx >= 4 && lx <= 11 && lz >= 4 && lz <= 11) {
                    b.addSegment(lx, lz, 5, 1, ShellShape.FULL_CUBE, (short) 9, (byte) 0,
                        BRIDGE_TOP, BRIDGE_SIDE, 15, 0, 4);
                }
                // Ground layer at y=[0,1].
                b.addSegment(lx, lz, 0, 1, ShellShape.FULL_CUBE, (short) 9, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 15, 0, 0);
            }
        }
        final ChunkShell shell = b.build();
        final CompositeColumnView view = singleChunkView(shell);
        final ChunkMeshData mesh = ChunkShellMesher.meshChunk(view, 0, 0, 0);
        assertValidMesh(mesh);
        assertFalse(mesh.isEmpty());

        final List<QuadInfo> quads = decodeQuads(mesh);
        int top = 0, bottom = 0, underside = 0, bridgeSides = 0;
        for (final QuadInfo q : quads) {
            if (q.faceDir == MeshVertexFormat.FACE_POS_Y) top++;
            else if (q.faceDir == MeshVertexFormat.FACE_NEG_Y) {
                bottom++;
                if (Math.abs(q.maxY() - 5.0f) < 1e-4f && Math.abs(q.minY() - 5.0f) < 1e-4f) {
                    // Bridge underside at y=5 (air gap below keeps it exposed).
                    underside++;
                }
            } else if (q.minY() >= 5.0f - 1e-4f) {
                bridgeSides++;
            }
        }
        assertEquals(256 + 8 * 8, top, "Ground + bridge top faces");
        assertEquals(256 + 8 * 8, bottom, "Ground underside + preserved bridge underside");
        assertEquals(8 * 8, underside, "Every bridge column keeps its underside face");
        // Interior 8x8 bridge: all four edges exposed above air => 4 * 8 side quads.
        assertEquals(4 * 8, bridgeSides, "Exposed overhang side faces must be preserved");
        assertEquals(0, mesh.minY());
        assertEquals(6, mesh.maxY());
    }

    @Test
    void shellShapeVarietySplitsOpaqueCutoutAndWaterWithValidNormals() {
        final ChunkShell.Builder b = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                if (lz <= 3) {
                    if (lx <= 3) {
                        b.addSegment(lx, lz, 0, 1, ShellShape.SLAB_BOTTOM,
                            ShellShape.slabBottomMeta(8), (byte) 0,
                            GROUND_TOP, GROUND_SIDE, 15, 0, 16);
                    } else if (lx <= 7) {
                        b.addSegment(lx, lz, 0, 1, ShellShape.STAIRS,
                            ShellShape.stairsMeta(ShellShape.FACE_NORTH, false, ShellShape.STAIR_STRAIGHT),
                            (byte) 0, GROUND_TOP, GROUND_SIDE, 15, 0, 16);
                    } else if (lx <= 11) {
                        b.addSegment(lx, lz, 0, 1, ShellShape.FENCE_POST,
                            ShellShape.fenceMeta(true, false, true, false, ShellShape.FENCE_WOOD),
                            (byte) 0, GROUND_TOP, GROUND_SIDE, 15, 0, 16);
                    } else {
                        b.addSegment(lx, lz, 0, 1, ShellShape.CROSS_PLANT,
                            ShellShape.crossPlantMeta(12, false), (byte) 0,
                            0xFF3C8A2E, 0xFF2E6B22, 15, 0, 16);
                    }
                } else if (lz <= 7) {
                    b.addSegment(lx, lz, 0, 1, ShellShape.FLUID_SURFACE,
                        ShellShape.fluidSurfaceMeta(14, false, 2),
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                        WATER_TOP, WATER_SIDE, 15, 0, 16);
                } else if (lx == 15 && lz == 15) {
                    b.addSegment(lx, lz, 0, 1, ShellShape.DECOR_SMALL,
                        ShellShape.decorSmallMeta(ShellShape.DECOR_TORCH, false, ShellShape.FACE_NORTH, 10),
                        ChunkShell.FLAG_EMISSIVE, 0xFFFFC040, 0xFFB08020, 15, 0, 16);
                } else {
                    b.addSegment(lx, lz, 0, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        GROUND_TOP, GROUND_SIDE, 15, 0, 16);
                }
            }
        }
        final ChunkShell shell = b.build();
        final ChunkMeshData mesh = ChunkShellMesher.meshChunk(singleChunkView(shell), 0, 0, 0);
        assertValidMesh(mesh);
        assertFalse(mesh.isEmpty());
        assertTrue(mesh.opaqueIndexCount() > 0, "Opaque geometry present");
        assertTrue(mesh.translucentIndexCount() > 0, "Water translucent geometry present");
        assertEquals(mesh.vertexCount() * MeshVertexFormat.VERTEX_BYTES,
            mesh.vertexBuffer().capacity());
        assertEquals(mesh.indexCount() * MeshVertexFormat.INDEX_BYTES,
            mesh.indexBuffer().capacity());

        int translucentQuads = 0, cutoutQuads = 0, doubleSidedCutoutQuads = 0, emissiveVerts = 0;
        for (final QuadInfo q : decodeQuads(mesh)) {
            if (q.translucentRange) {
                translucentQuads++;
                assertTrue(MeshVertexFormat.isTranslucent(q.attrs));
                assertTrue(MeshVertexFormat.isFluid(q.attrs));
                // Water only: no stairs/slabs/fences/plants in the translucent pass.
                assertTrue(q.faceDir >= MeshVertexFormat.FACE_POS_X
                    && q.faceDir <= MeshVertexFormat.FACE_NEG_Z);
            } else {
                assertFalse(MeshVertexFormat.isTranslucent(q.attrs));
            }
            if (MeshVertexFormat.isCutout(q.attrs)) {
                cutoutQuads++;
                assertTrue(q.faceDir >= MeshVertexFormat.FACE_DIAG_NEG_X_POS_Z,
                    "Cross-plant quads use diagonal normal slots");
                if (MeshVertexFormat.isDoubleSided(q.attrs)) {
                    doubleSidedCutoutQuads++;
                }
            }
        }
        assertTrue(translucentQuads > 0);
        assertTrue(cutoutQuads > 0);
        assertTrue(doubleSidedCutoutQuads > 0);
        // Each CROSS_PLANT node emits two double-sided quads => 4 quads, 16 plant columns.
        assertEquals(16 * 4, cutoutQuads);

        for (int v = 0; v < mesh.vertexCount(); v++) {
            final int attrs = mesh.vertexAttributes(v);
            if (MeshVertexFormat.isEmissive(attrs)) {
                emissiveVerts++;
                assertTrue(MeshVertexFormat.blockLight(attrs) >= 14,
                    "Emissive geometry carries warm block light");
            }
        }
        assertTrue(emissiveVerts > 0);
    }

    @Test
    void concaveCornerProducesAmbientOcclusionVariation() {
        final ChunkShell.Builder b = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                if (lx == 0 || lz == 0) {
                    // Wall from y=1..5 sitting directly on ground: forms a concave inside corner.
                    b.addSegment(lx, lz, 4, 4, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        WALL_TOP, WALL_SIDE, 15, 0, 0);
                }
                b.addSegment(lx, lz, 0, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 15, 0, 0);
            }
        }
        final ChunkShell shell = b.build();
        final ChunkMeshData mesh = ChunkShellMesher.meshChunk(singleChunkView(shell), 0, 0, 0);
        assertValidMesh(mesh);

        int minAo = 3, maxAo = 0;
        boolean sawCornerZero = false;
        for (final QuadInfo q : decodeQuads(mesh)) {
            if (q.faceDir != MeshVertexFormat.FACE_POS_Y) continue;
            if (Math.abs(q.maxY() - 1.0f) > 1e-4f) continue; // floor top faces only
            for (final float vy : q.vy) {
                assertEquals(1.0f, vy, 1e-4f);
            }
            final int ao = MeshVertexFormat.ao(q.attrs);
            minAo = Math.min(minAo, ao);
            maxAo = Math.max(maxAo, ao);
            if (ao == 0) sawCornerZero = true;
        }
        // Ground top faces of wall columns are culled, so floor top quads still cover x,z in [1..15].
        assertTrue(maxAo == 3, "Open floor vertices must be unoccluded");
        assertTrue(minAo < maxAo, "Concave corner must darken some vertices");
        assertTrue(sawCornerZero, "Inside corner where two walls meet must reach AO level 0");
    }

    @Test
    void k1FallbackAndPredictedColumnsMeshWithWaterAndCoarseLodReduction() {
        // Explored K=1 chunk: varied terrain + a 2-layer water patch with riverbed.
        final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                final int idx = (lz << 4) | lx;
                if (lx >= 8 && lz >= 8) {
                    cols[idx] = new CompositeColumnView.K1Column(
                        true, false, (short) 62, WATER_TOP, WATER_SIDE,
                        true, 6, 56, 0xFF7A6A4A, (lx + lz) & 0xF
                    );
                } else {
                    final short sy = (short) (20 + ((lx * 7 + lz * 3) % 9));
                    cols[idx] = new CompositeColumnView.K1Column(
                        true, false, sy, GROUND_TOP, GROUND_SIDE,
                        false, 0, 0, 0, (lx + lz) & 0xF
                    );
                }
            }
        }
        final CompositeColumnView k1View = new CompositeColumnView();
        k1View.putK1Chunk(0, 0, cols);
        final ChunkMeshData k1Mesh = ChunkShellMesher.meshChunk(k1View, 0, 0, 0);
        assertValidMesh(k1Mesh);
        assertFalse(k1Mesh.isEmpty());
        assertTrue(k1Mesh.opaqueIndexCount() > 0);
        assertTrue(k1Mesh.translucentIndexCount() > 0, "Water surface + riverbed 2-layer split");
        assertTrue(k1Mesh.maxY() >= 62, "Water surface reaches surfaceY");

        // Predicted-only unexplored chunk (no explored data at all).
        final CompositeColumnView predictedView = new CompositeColumnView();
        predictedView.setPredictedSource(new CompositeColumnView.PredictedSource() {
            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                return new CompositeColumnView.K1Column(
                    true, false, (short) 30, GROUND_TOP, GROUND_SIDE,
                    false, 0, 0, 0, 0
                );
            }

            @Override
            public int defaultMinY() {
                return 0;
            }

            @Override
            public int defaultMaxY() {
                return 255;
            }
        });
        final ChunkMeshData predictedDetail =
            ChunkShellMesher.meshChunk(predictedView, 5, -3, 0);
        assertValidMesh(predictedDetail);
        assertFalse(predictedDetail.isEmpty());
        assertEquals(5 * 16, predictedDetail.originX());
        assertEquals(-3 * 16, predictedDetail.originZ());
        assertEquals(0, predictedDetail.translucentIndexCount());

        // Coarse LOD 1..4 must strictly reduce vertex count and never touch Frame 2 shells.
        final ObliqueColumnSource spy = new ShellForbiddenView(predictedView);
        int previousVerts = predictedDetail.vertexCount();
        for (int lod = 1; lod <= 4; lod++) {
            final ChunkMeshData coarse = ChunkShellMesher.meshChunk(spy, 5, -3, lod);
            assertValidMesh(coarse);
            assertFalse(coarse.isEmpty(), "Coarse LOD " + lod + " should still render terrain");
            assertEquals(lod, coarse.lod());
            assertTrue(coarse.vertexCount() < previousVerts,
                "LOD " + lod + " vertices " + coarse.vertexCount()
                    + " must be fewer than previous " + previousVerts);
            previousVerts = coarse.vertexCount();

            // Also check the K=1 view produces monotonically decreasing coarse meshes.
            final ChunkMeshData coarseK1 = ChunkShellMesher.meshChunk(k1View, 0, 0, lod);
            assertValidMesh(coarseK1);
        }
        // Detail vertex count on constant-height predicted terrain is larger than all coarse LODs.
        final int k1DetailVerts = ChunkShellMesher.meshChunk(k1View, 0, 0, 0).vertexCount();
        int k1Prev = k1DetailVerts;
        for (int lod = 1; lod <= 4; lod++) {
            final int v = ChunkShellMesher.meshChunk(k1View, 0, 0, lod).vertexCount();
            assertTrue(v < k1Prev, "K=1 LOD " + lod + " must reduce vertices");
            k1Prev = v;
        }
    }

    @Test
    void emptyAndVoidChunksProduceEmptyMeshes() {
        // Authoritative empty ChunkShell.
        final ChunkShell emptyShell = newBuilder().build();
        assertTrue(emptyShell.isEmpty());
        final CompositeColumnView emptyShellView = singleChunkView(emptyShell);
        final ChunkMeshData shellMesh = ChunkShellMesher.meshChunk(emptyShellView, 0, 0, 0);
        assertEmpty(shellMesh, 0, 0);
        assertValidMesh(shellMesh);

        // All-void K=1 chunk.
        final CompositeColumnView.K1Column[] voids = new CompositeColumnView.K1Column[256];
        for (int i = 0; i < 256; i++) {
            voids[i] = CompositeColumnView.K1Column.VOID;
        }
        final CompositeColumnView voidView = new CompositeColumnView();
        voidView.putK1Chunk(1, 2, voids);
        final ChunkMeshData voidMesh = ChunkShellMesher.meshChunk(voidView, 1, 2, 0);
        assertEmpty(voidMesh, 1 * 16, 2 * 16);
        assertValidMesh(voidMesh);

        // Completely unknown chunk with no predicted source.
        final ChunkMeshData unknownMesh = ChunkShellMesher.meshChunk(new CompositeColumnView(), 0, 0, 0);
        assertEmpty(unknownMesh, 0, 0);
        assertValidMesh(unknownMesh);

        for (int lod = 1; lod <= 4; lod++) {
            final ChunkMeshData coarseVoid = ChunkShellMesher.meshChunk(voidView, 1, 2, lod);
            assertEmpty(coarseVoid, 1 * 16, 2 * 16);
            assertValidMesh(coarseVoid);
        }
    }

    private static void assertEmpty(final ChunkMeshData mesh, final int originX, final int originZ) {
        assertTrue(mesh.isEmpty());
        assertEquals(0, mesh.vertexCount());
        assertEquals(0, mesh.indexCount());
        assertEquals(0, mesh.opaqueIndexCount());
        assertEquals(0, mesh.translucentIndexCount());
        assertEquals(0, mesh.minY());
        assertEquals(0, mesh.maxY());
        assertEquals(originX, mesh.originX());
        assertEquals(originZ, mesh.originZ());
        assertEquals(0, mesh.vertexBuffer().capacity());
        assertEquals(0, mesh.indexBuffer().capacity());
        assertTrue(mesh.estimatedHeapBytes() > 0);
    }

    /** Spy wrapper that fails if coarse meshing ever queries Frame 2 shells. */
    private static final class ShellForbiddenView implements ObliqueColumnSource {
        private final ObliqueColumnSource delegate;

        ShellForbiddenView(final ObliqueColumnSource delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean regionYBounds(final int regionX, final int regionZ, final int[] outMinMax) {
            return delegate.regionYBounds(regionX, regionZ, outMinMax);
        }

        @Override
        public boolean chunkYBounds(final int chunkX, final int chunkZ, final int[] outMinMax) {
            return delegate.chunkYBounds(chunkX, chunkZ, outMinMax);
        }

        @Override
        public ChunkShell getShell(final int chunkX, final int chunkZ) {
            throw new AssertionError("Coarse LOD mesh must never touch Frame 2 shells");
        }

        @Override
        public boolean isChunkExplored(final int chunkX, final int chunkZ) {
            return delegate.isChunkExplored(chunkX, chunkZ);
        }

        @Override
        public CompositeColumnView.K1Column sampleK1(final int wx, final int wz) {
            return delegate.sampleK1(wx, wz);
        }

        @Override
        public boolean isShadowOccluder(final int wx, final float wy, final int wz) {
            return delegate.isShadowOccluder(wx, wy, wz);
        }

        @Override
        public int globalMinY() {
            return delegate.globalMinY();
        }

        @Override
        public int globalMaxY() {
            return delegate.globalMaxY();
        }

        @Override
        public int neighborSurfaceY(final int wx, final int wz, final int refY) {
            return delegate.neighborSurfaceY(wx, wz, refY);
        }

        @Override
        public int overheadClearance(final int wx, final int wy, final int wz) {
            return delegate.overheadClearance(wx, wy, wz);
        }

        @Override
        public CompositeColumnView.PredictedSource predictedSource() {
            return delegate.predictedSource();
        }
    }
}
