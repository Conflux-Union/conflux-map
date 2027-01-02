package cn.net.rms.confluxmap.core.oblique.mesh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.BlockTextureRegistry;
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

        float minX() {
            float m = Float.POSITIVE_INFINITY;
            for (final float x : vx) m = Math.min(m, x);
            return m;
        }

        float maxX() {
            float m = Float.NEGATIVE_INFINITY;
            for (final float x : vx) m = Math.max(m, x);
            return m;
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

        float minZ() {
            float m = Float.POSITIVE_INFINITY;
            for (final float z : vz) m = Math.min(m, z);
            return m;
        }

        float maxZ() {
            float m = Float.NEGATIVE_INFINITY;
            for (final float z : vz) m = Math.max(m, z);
            return m;
        }

        float area() {
            final float e1x = vx[1] - vx[0], e1y = vy[1] - vy[0], e1z = vz[1] - vz[0];
            final float e2x = vx[2] - vx[0], e2y = vy[2] - vy[0], e2z = vz[2] - vz[0];
            final float e3x = vx[3] - vx[0], e3y = vy[3] - vy[0], e3z = vz[3] - vz[0];
            final float c1x = e1y * e2z - e1z * e2y;
            final float c1y = e1z * e2x - e1x * e2z;
            final float c1z = e1x * e2y - e1y * e2x;
            final float c2x = e2y * e3z - e2z * e3y;
            final float c2y = e2z * e3x - e2x * e3z;
            final float c2z = e2x * e3y - e2y * e3x;
            return 0.5f * (float) (Math.sqrt(c1x * c1x + c1y * c1y + c1z * c1z)
                + Math.sqrt(c2x * c2x + c2y * c2y + c2z * c2z));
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
        float topArea = 0f, bottomArea = 0f, sideArea = 0f;
        for (final QuadInfo q : quads) {
            if (q.faceDir == MeshVertexFormat.FACE_POS_Y) {
                top++;
                topArea += q.area();
            } else if (q.faceDir == MeshVertexFormat.FACE_NEG_Y) {
                bottom++;
                bottomArea += q.area();
            } else {
                sides++;
                sideArea += q.area();
            }
        }
        assertEquals(256.0f, topArea, 1e-3f, "Flat 16x16 top surface area must be preserved");
        assertEquals(256.0f, bottomArea, 1e-3f, "Flat 16x16 underside area must be preserved");
        // Only the four chunk-boundary rings survive; all 2 * 16 * 15 internal vertical faces are culled.
        assertEquals(4 * 16.0f, sideArea, 1e-3f, "Interior side faces between adjacent solid columns must be culled");
        // 2D greedy meshing collapses the uniform flat slab into 1 top + 1 bottom + 4 perimeter side quads.
        assertEquals(1, top, "Uniform flat 16x16 top must coalesce into 1 quad");
        assertEquals(1, bottom, "Uniform flat 16x16 underside must coalesce into 1 quad");
        assertEquals(4, sides, "Uniform perimeter walls must coalesce into 4 quads");
        assertEquals(6 * 4, mesh.vertexCount());
        assertEquals(6 * 6, mesh.indexCount());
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
        float topArea = 0f, bottomArea = 0f, undersideArea = 0f, bridgeSideArea = 0f;
        for (final QuadInfo q : quads) {
            if (q.faceDir == MeshVertexFormat.FACE_POS_Y) {
                top++;
                topArea += q.area();
            } else if (q.faceDir == MeshVertexFormat.FACE_NEG_Y) {
                bottom++;
                bottomArea += q.area();
                if (Math.abs(q.maxY() - 5.0f) < 1e-4f && Math.abs(q.minY() - 5.0f) < 1e-4f) {
                    // Bridge underside at y=5 (air gap below keeps it exposed).
                    underside++;
                    undersideArea += q.area();
                }
            } else if (q.minY() >= 5.0f - 1e-4f) {
                bridgeSides++;
                bridgeSideArea += q.area();
            }
        }
        assertEquals(256.0f + 8 * 8, topArea, 1e-3f, "Ground + bridge top area");
        assertEquals(256.0f + 8 * 8, bottomArea, 1e-3f, "Ground underside + preserved bridge underside area");
        assertEquals(8 * 8.0f, undersideArea, 1e-3f, "Bridge underside area must be preserved");
        // Interior 8x8 bridge: all four edges exposed above air => 4 * 8 side area, merged into 4 quads.
        assertEquals(4 * 8.0f, bridgeSideArea, 1e-3f, "Exposed overhang side area must be preserved");
        assertEquals(2, top, "Flat ground top + flat bridge top coalesce to 2 quads");
        assertEquals(2, bottom, "Flat ground underside + flat bridge underside coalesce to 2 quads");
        assertEquals(1, underside, "Uniform 8x8 bridge underside coalesces to 1 quad");
        assertEquals(4, bridgeSides, "Four uniform 8x1 bridge sides coalesce to 4 quads");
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
                            ShellShape.crossPlantMeta(12, false), ChunkShell.FLAG_TRANSLUCENT,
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
        assertEquals(mesh.indexCount() * mesh.indexBytesPerElement(),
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
        // Explored K=1 chunk: varied plain terrain (floorY == surfaceY) + a 2-layer water patch.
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
                        false, 0, sy, 0, (lx + lz) & 0xF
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

        // Predicted-only unexplored chunk (plain solid terrain with floorY == surfaceY).
        final CompositeColumnView predictedView = new CompositeColumnView();
        predictedView.setPredictedSource(new CompositeColumnView.PredictedSource() {
            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                return new CompositeColumnView.K1Column(
                    true, false, (short) 30, GROUND_TOP, GROUND_SIDE,
                    false, 0, 30, 0, 0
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

        // Constant-height predicted terrain already coalesces to 1 top quad (4 vertices) at LOD 0;
        // coarse LOD 1..4 stay <= detail and never touch Frame 2 shells.
        assertEquals(4, predictedDetail.vertexCount(),
            "Flat constant-height predicted chunk should greedily coalesce to 1 top quad (4 verts)");
        final ObliqueColumnSource spy = new ShellForbiddenView(predictedView);
        int previousVerts = predictedDetail.vertexCount();
        for (int lod = 1; lod <= 4; lod++) {
            final ChunkMeshData coarse = ChunkShellMesher.meshChunk(spy, 5, -3, lod);
            assertValidMesh(coarse);
            assertFalse(coarse.isEmpty(), "Coarse LOD " + lod + " should still render terrain");
            assertEquals(lod, coarse.lod());
            assertTrue(coarse.vertexCount() <= previousVerts,
                "LOD " + lod + " vertices " + coarse.vertexCount()
                    + " must not exceed previous " + previousVerts);
            previousVerts = coarse.vertexCount();

            // Also check the K=1 view produces valid coarse meshes.
            final ChunkMeshData coarseK1 = ChunkShellMesher.meshChunk(k1View, 0, 0, lod);
            assertValidMesh(coarseK1);
        }
        // Varied K=1 terrain strictly reduces vertices across coarse LOD 1..4.
        final int k1DetailVerts = ChunkShellMesher.meshChunk(k1View, 0, 0, 0).vertexCount();
        int k1Prev = k1DetailVerts;
        for (int lod = 1; lod <= 4; lod++) {
            final int v = ChunkShellMesher.meshChunk(k1View, 0, 0, lod).vertexCount();
            assertTrue(v < k1Prev, "K=1 LOD " + lod + " must reduce vertices (" + v + " vs " + k1Prev + ")");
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

    @Test
    void fluidOceanAndWaterloggedSlabsCullInternalAndCoplanarFaces() {
        // Realistic extractor output: thickness=1 FLUID_SURFACE with depth bucket over seafloor at y=54.
        final ChunkShell.Builder oceanBuilder = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                oceanBuilder.addSegment(lx, lz, 62, 1, ShellShape.FLUID_SURFACE,
                    ShellShape.fluidSurfaceMeta(14, false, 8),
                    (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                    WATER_TOP, WATER_SIDE, 15, 0, 16);
                oceanBuilder.addSegment(lx, lz, 54, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 12, 0, 0);
            }
        }
        final ChunkShell oceanShell = oceanBuilder.build();
        final CompositeColumnView oceanView = new CompositeColumnView();
        oceanView.putChunkShell(0, 0, oceanShell);
        oceanView.putChunkShell(1, 0, oceanShell);

        final ChunkMeshData oceanMesh = ChunkShellMesher.meshChunk(oceanView, 0, 0, 0);
        assertValidMesh(oceanMesh);
        assertTrue(oceanMesh.opaqueIndexCount() > 0);
        assertTrue(oceanMesh.translucentIndexCount() > 0);

        int waterTop = 0;
        float waterTopArea = 0f;
        int waterBottom = 0;
        int waterPosXOnSharedBorder = 0;
        int waterOtherOuterBorder = 0;
        float waterOtherOuterArea = 0f;
        float minSideY = Float.POSITIVE_INFINITY;
        for (final QuadInfo q : decodeQuads(oceanMesh)) {
            if (!q.translucentRange) {
                continue;
            }
            if (q.faceDir == MeshVertexFormat.FACE_POS_Y) {
                waterTop++;
                waterTopArea += q.area();
            } else if (q.faceDir == MeshVertexFormat.FACE_NEG_Y) {
                waterBottom++;
            } else if (q.faceDir == MeshVertexFormat.FACE_POS_X) {
                waterPosXOnSharedBorder++;
            } else {
                waterOtherOuterBorder++;
                waterOtherOuterArea += q.area();
                minSideY = Math.min(minSideY, q.minY());
            }
        }
        assertEquals(256.0f, waterTopArea, 1e-3f, "Ocean top area must cover all 16x16 columns");
        assertEquals(1, waterTop, "Flat ocean surface must coalesce into 1 quad");
        assertEquals(0, waterBottom,
            "Seafloor-coplanar water -Y faces must be culled to prevent Z-fighting");
        assertEquals(0, waterPosXOnSharedBorder,
            "Internal and cross-chunk +X water curtains must be culled against neighbor ocean");
        assertEquals(3, waterOtherOuterBorder,
            "Only the three unbordered chunk edges (-X, +Z, -Z) emit coalesced water perimeter walls");
        assertEquals(3 * 16 * (62.875f - 55.0f), waterOtherOuterArea, 1e-2f,
            "Water perimeter wall area must match 3 edges x 16 blocks x fluid height");
        assertEquals(55.0f, minSideY, 1e-4f,
            "Thickness=1 FLUID_SURFACE must extend down to seafloor top (54 + 1 = 55)");

        // Adjacent semi-transparent glass (alpha < 250) culls shared interior faces and coalesces to 6 box faces.
        final ChunkShell.Builder glassBuilder = newBuilder();
        glassBuilder.addSegment(4, 4, 10, 1, ShellShape.FULL_CUBE, (short) 0,
            ChunkShell.FLAG_TRANSLUCENT, 0x8090C0FF, 0x8090C0FF, 15, 0, 0);
        glassBuilder.addSegment(5, 4, 10, 1, ShellShape.FULL_CUBE, (short) 0,
            ChunkShell.FLAG_TRANSLUCENT, 0x8090C0FF, 0x8090C0FF, 15, 0, 0);
        final ChunkMeshData glassMesh = ChunkShellMesher.meshChunk(
            singleChunkView(glassBuilder.build()), 0, 0, 0
        );
        assertValidMesh(glassMesh);
        assertEquals(0, glassMesh.opaqueIndexCount());
        // Two adjacent glass cubes form a 2x1x1 prism (total surface area 10) -> 6 merged translucent quads.
        assertEquals(6 * 6, glassMesh.translucentIndexCount(),
            "Adjacent semi-transparent glass blocks must cull interior faces and coalesce to 6 prism faces");
        float glassArea = 0f;
        for (final QuadInfo q : decodeQuads(glassMesh)) {
            glassArea += q.area();
        }
        assertEquals(10.0f, glassArea, 1e-3f);

        // Adjacent opaque-alpha leaves (FLAG_TRANSLUCENT with alpha=255) stay in opaque pass and cull interior faces.
        final ChunkShell.Builder leafBuilder = newBuilder();
        leafBuilder.addSegment(4, 4, 12, 1, ShellShape.FULL_CUBE, (short) 0,
            ChunkShell.FLAG_TRANSLUCENT, 0xFF3A7D28, 0xFF2E6620, 15, 0, 0);
        leafBuilder.addSegment(5, 4, 12, 1, ShellShape.FULL_CUBE, (short) 0,
            ChunkShell.FLAG_TRANSLUCENT, 0xFF3A7D28, 0xFF2E6620, 15, 0, 0);
        final ChunkMeshData leafMesh = ChunkShellMesher.meshChunk(
            singleChunkView(leafBuilder.build()), 0, 0, 0
        );
        assertValidMesh(leafMesh);
        assertEquals(0, leafMesh.translucentIndexCount(),
            "Opaque-alpha leaves must not enter the translucent depth-off pass");
        assertEquals(6 * 6, leafMesh.opaqueIndexCount(),
            "Adjacent leaves must cull interior faces and coalesce to 6 prism faces");
        float leafArea = 0f;
        for (final QuadInfo q : decodeQuads(leafMesh)) {
            leafArea += q.area();
        }
        assertEquals(10.0f, leafArea, 1e-3f);

        // Waterlogged FULL_CUBE (e.g. mangrove roots) must not emit coplanar water side/bottom faces.
        final ChunkShell.Builder rootBuilder = newBuilder();
        rootBuilder.addSegment(2, 2, 5, 1, ShellShape.FULL_CUBE, (short) 0,
            ChunkShell.FLAG_WATERLOGGED, 0xFF6B5030, 0xFF5A4024, 15, 0, 16);
        final ChunkMeshData rootMesh = ChunkShellMesher.meshChunk(
            singleChunkView(rootBuilder.build()), 0, 0, 0
        );
        assertValidMesh(rootMesh);
        for (final QuadInfo q : decodeQuads(rootMesh)) {
            if (q.translucentRange) {
                assertEquals(MeshVertexFormat.FACE_POS_Y, q.faceDir,
                    "Waterlogged FULL_CUBE must not emit coplanar side or bottom water faces");
            }
        }

        // Waterlogged bottom slabs (8/16 tall): water volume must sit strictly above slab top (y >= 0.5).
        final ChunkShell.Builder wlBuilder = newBuilder();
        for (int lz = 0; lz < 4; lz++) {
            for (int lx = 0; lx < 4; lx++) {
                wlBuilder.addSegment(lx, lz, 0, 1, ShellShape.SLAB_BOTTOM,
                    ShellShape.slabBottomMeta(8), ChunkShell.FLAG_WATERLOGGED,
                    BRIDGE_TOP, BRIDGE_SIDE, 15, 0, 16);
            }
        }
        final ChunkMeshData wlMesh = ChunkShellMesher.meshChunk(singleChunkView(wlBuilder.build()), 0, 0, 0);
        assertValidMesh(wlMesh);
        assertTrue(wlMesh.opaqueIndexCount() > 0);
        assertTrue(wlMesh.translucentIndexCount() > 0);
        for (final QuadInfo q : decodeQuads(wlMesh)) {
            if (q.translucentRange) {
                assertTrue(q.minY() >= 0.5f - 1e-4f,
                    "Waterlogged slab fluid faces must not overlap opaque slab half below y=0.5, minY=" + q.minY());
                assertTrue(q.faceDir != MeshVertexFormat.FACE_NEG_Y,
                    "Waterlogged bottom slab must cull its fluid -Y face coplanar with the host slab top");
            }
        }
    }

    @Test
    void crossPlantEncodesQuadCornerUvsAndSlabsCullSharedInteriorSides() {
        final ChunkShell.Builder slabTerrace = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                slabTerrace.addSegment(lx, lz, 10, 1, ShellShape.SLAB_BOTTOM,
                    ShellShape.slabBottomMeta(8), (byte) 0,
                    BRIDGE_TOP, BRIDGE_SIDE, 15, 0, 16);
            }
        }
        final ChunkMeshData slabMesh = ChunkShellMesher.meshChunk(singleChunkView(slabTerrace.build()), 0, 0, 0);
        assertValidMesh(slabMesh);
        int slabSides = 0;
        float slabSideArea = 0f;
        for (final QuadInfo q : decodeQuads(slabMesh)) {
            if (q.faceDir != MeshVertexFormat.FACE_POS_Y && q.faceDir != MeshVertexFormat.FACE_NEG_Y) {
                slabSides++;
                slabSideArea += q.area();
            }
        }
        assertEquals(4, slabSides,
            "Adjacent matching horizontal slabs must cull interior edges and coalesce 4 outer walls");
        assertEquals(4 * 16 * 0.5f, slabSideArea, 1e-3f,
            "Total outer slab side area must equal 4 edges x 16 blocks x 0.5 height");

        final ChunkShell.Builder plantBuilder = newBuilder();
        plantBuilder.addSegment(5, 5, 64, 1, ShellShape.CROSS_PLANT,
            ShellShape.crossPlantMeta(12, false), (byte) 0,
            0xFF3C8A2E, 0xFF2E6B22, 15, 0, 16);
        final ChunkMeshData plantMesh = ChunkShellMesher.meshChunk(singleChunkView(plantBuilder.build()), 0, 0, 0);
        assertValidMesh(plantMesh);
        assertEquals(4 * 6, plantMesh.opaqueIndexCount(), "2 double-sided cutout quads = 4 triangles pairs");
        for (int i = 0; i < plantMesh.indexCount(); i += 6) {
            final int[] vs = {
                plantMesh.index(i),
                plantMesh.index(i + 1),
                plantMesh.index(i + 2),
                plantMesh.index(i + 5)
            };
            int cornerMask = 0;
            for (final int v : vs) {
                final int attrs = plantMesh.vertexAttributes(v);
                assertTrue(MeshVertexFormat.isCutout(attrs));
                final int u = MeshVertexFormat.quadU(attrs);
                final int qv = MeshVertexFormat.quadV(attrs);
                cornerMask |= 1 << ((qv << 1) | u);
            }
            assertEquals(0b1111, cornerMask,
                "Every cutout quad must encode all 4 local (quadU, quadV) corners for shader silhouette discard");
        }
    }

    @Test
    void k1CliffNextToPredictedTreeAndCoarseWaterSeafloorStayWatertight() {
        // 1. K=1 cliff at surfaceY=70 next to a predicted tree column (floorY=64, surfaceY=72):
        //    cliff side wall from y=65..71 must NOT be culled by the floating tree canopy!
        final CompositeColumnView.K1Column[] treeCliffCols = new CompositeColumnView.K1Column[256];
        for (int i = 0; i < 256; i++) {
            treeCliffCols[i] = CompositeColumnView.K1Column.VOID;
        }
        treeCliffCols[0] = new CompositeColumnView.K1Column(
            true, false, (short) 70, WALL_TOP, WALL_SIDE, false, 0, 70, WALL_TOP, 0
        );
        treeCliffCols[1] = new CompositeColumnView.K1Column(
            true, false, (short) 72, GROUND_TOP, GROUND_SIDE, false, 0, 64, GROUND_SIDE, 0
        );
        final CompositeColumnView treeCliffView = new CompositeColumnView();
        treeCliffView.putK1Chunk(0, 0, treeCliffCols);
        final ChunkMeshData treeCliffMesh = ChunkShellMesher.meshChunk(treeCliffView, 0, 0, 0);
        assertValidMesh(treeCliffMesh);
        boolean sawExposedCliffWallUnderCanopy = false;
        for (final QuadInfo q : decodeQuads(treeCliffMesh)) {
            if (q.faceDir == MeshVertexFormat.FACE_POS_X
                && Math.abs(q.vx[0] - 1.0f) < 1e-4f
                && Math.abs(q.minY() - 65.0f) < 1e-4f
                && Math.abs(q.maxY() - 71.0f) < 1e-4f) {
                sawExposedCliffWallUnderCanopy = true;
            }
        }
        assertTrue(sawExposedCliffWallUnderCanopy,
            "Hillside cliff beside a predicted tree must emit its [floorY+1..cliffTop+1] side wall");

        // 2. Shell-to-K=1 chunk border culling: subterranean shell walls below neighbor K=1 ground cull cleanly.
        final ChunkShell.Builder borderShell = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            borderShell.addSegment(15, lz, 64, 32, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                GROUND_TOP, GROUND_SIDE, 15, 0, 16);
        }
        final CompositeColumnView.K1Column[] neighborK1 = new CompositeColumnView.K1Column[256];
        for (int i = 0; i < 256; i++) {
            neighborK1[i] = new CompositeColumnView.K1Column(
                true, false, (short) 64, GROUND_TOP, GROUND_SIDE, false, 0, 64, GROUND_TOP, 0
            );
        }
        final CompositeColumnView mixedBorderView = new CompositeColumnView();
        mixedBorderView.putChunkShell(0, 0, borderShell.build());
        mixedBorderView.putK1Chunk(1, 0, neighborK1);
        final ChunkMeshData mixedBorderMesh = ChunkShellMesher.meshChunk(mixedBorderView, 0, 0, 0);
        assertValidMesh(mixedBorderMesh);
        for (final QuadInfo q : decodeQuads(mixedBorderMesh)) {
            assertFalse(q.faceDir == MeshVertexFormat.FACE_POS_X && Math.abs(q.vx[0] - 16.0f) < 1e-4f,
                "Shell +X boundary wall completely covered by adjacent K=1 ground must be culled");
        }

        // 3. Coarse LOD 1..4 water chunks must emit both opaque seafloor and translucent water surface.
        final CompositeColumnView.K1Column[] oceanK1 = new CompositeColumnView.K1Column[256];
        for (int i = 0; i < 256; i++) {
            oceanK1[i] = new CompositeColumnView.K1Column(
                true, false, (short) 62, WATER_TOP, WATER_SIDE, true, 8, 54, BRIDGE_TOP, 0
            );
        }
        final CompositeColumnView coarseOceanView = new CompositeColumnView();
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 1; cx++) {
                coarseOceanView.putK1Chunk(cx, cz, oceanK1);
            }
        }
        for (int lod = 1; lod <= 4; lod++) {
            final ChunkMeshData coarseOcean = ChunkShellMesher.meshChunk(coarseOceanView, 0, 0, lod);
            assertValidMesh(coarseOcean);
            assertTrue(coarseOcean.opaqueIndexCount() > 0,
                "Coarse LOD " + lod + " ocean must emit opaque seafloor geometry");
            assertTrue(coarseOcean.translucentIndexCount() > 0,
                "Coarse LOD " + lod + " ocean must emit translucent water surface geometry");
            for (final QuadInfo q : decodeQuads(coarseOcean)) {
                if (q.translucentRange) {
                    assertEquals(MeshVertexFormat.FACE_POS_Y, q.faceDir,
                        "Interior coarse ocean chunk surrounded by ocean must cull all vertical water walls at LOD " + lod);
                }
            }
        }
    }

    @Test
    void flatSnowAndSlabsHaveUnoccludedAoAndThreeSegmentAdaptiveShortIndicesPackMaterialMeta() {
        final ChunkShell.Builder b = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                // Flat snow carpet at y=65 on top of full solid ground at y=64 (P1-1 regression test).
                b.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 15, 0, 16);
                if (lx < 8 && lz < 8) {
                    // 2-layer flat snow (height=4/16 -> meta=1).
                    b.addSegment(lx, lz, 65, 1, ShellShape.SNOW_LAYER, (short) 1, (byte) 0,
                        0xFFF5F8FF, 0xFFE8EEF8, 15, 0, 16);
                } else if (lx >= 8 && lz < 8) {
                    // Flat bottom slab (height=0.5).
                    b.addSegment(lx, lz, 65, 1, ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(8), (byte) 0,
                        WALL_TOP, WALL_SIDE, 15, 0, 16);
                } else if (lx == 2 && lz == 12) {
                    // Cross plant cutout (must land in cutoutIndexCount segment & carry MAT_FOLIAGE).
                    b.addSegment(lx, lz, 65, 1, ShellShape.CROSS_PLANT, (short) 0,
                        ChunkShell.FLAG_TRANSLUCENT, 0xFF4CA832, 0xFF4CA832, 15, 0, 16);
                } else if (lx >= 10 && lz >= 10) {
                    // Fluid surface with depth bucket encoded (must carry MAT_WATER & waterDepth > 0).
                    final short fluidMeta = ShellShape.fluidSurfaceMeta(14, false, 3);
                    b.addSegment(lx, lz, 65, 1, ShellShape.FLUID_SURFACE, fluidMeta,
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                        WATER_TOP, WATER_SIDE, 15, 0, 16);
                }
            }
        }
        final ChunkMeshData mesh = ChunkShellMesher.meshChunk(singleChunkView(b.build()), 0, 0, 0);
        assertValidMesh(mesh);
        assertTrue(mesh.shortIndices(), "Normal chunk (<65536 verts) must use 16-bit indices");
        assertEquals(MeshVertexFormat.SHORT_INDEX_BYTES, mesh.indexBytesPerElement());
        assertEquals(mesh.indexCount() * MeshVertexFormat.SHORT_INDEX_BYTES, mesh.indexBuffer().capacity());
        assertTrue(mesh.solidOpaqueIndexCount() > 0, "Solid terrain present");
        assertTrue(mesh.cutoutIndexCount() > 0, "Cutout cross plant must occupy dedicated cutout segment");
        assertEquals(mesh.solidOpaqueIndexCount() + mesh.cutoutIndexCount(), mesh.opaqueIndexCount());
        assertTrue(mesh.translucentIndexCount() > 0, "Fluid surface occupies translucent segment");

        boolean sawInteriorSnowTop = false;
        boolean sawInteriorSlabTop = false;
        boolean sawFoliageCutout = false;
        boolean sawWaterDepthMeta = false;
        for (int i = 0; i < mesh.indexCount(); i += 6) {
            final int v0 = mesh.index(i);
            final int attrs = mesh.vertexAttributes(v0);
            final int dir = MeshVertexFormat.faceDir(attrs);
            final int matClass = MeshVertexFormat.matClass(attrs);
            float qMinX = Float.POSITIVE_INFINITY, qMaxX = Float.NEGATIVE_INFINITY;
            float qMinZ = Float.POSITIVE_INFINITY, qMaxZ = Float.NEGATIVE_INFINITY;
            for (final int k : new int[] { 0, 1, 2, 5 }) {
                final int vk = mesh.index(i + k);
                qMinX = Math.min(qMinX, mesh.vertexX(vk));
                qMaxX = Math.max(qMaxX, mesh.vertexX(vk));
                qMinZ = Math.min(qMinZ, mesh.vertexZ(vk));
                qMaxZ = Math.max(qMaxZ, mesh.vertexZ(vk));
            }
            if (dir == MeshVertexFormat.FACE_POS_Y && matClass == MeshVertexFormat.MAT_SNOW_ICE
                && qMinX <= 3.0f && qMaxX >= 4.0f && qMinZ <= 3.0f && qMaxZ >= 4.0f) {
                sawInteriorSnowTop = true;
                for (int k : new int[] { 0, 1, 2, 5 }) {
                    assertEquals(3, MeshVertexFormat.ao(mesh.vertexAttributes(mesh.index(i + k))),
                        "Interior coplanar SNOW_LAYER must never self-occlude (AO == 3)");
                }
            }
            if (dir == MeshVertexFormat.FACE_POS_Y && Math.abs(mesh.vertexY(v0) - 65.5f) < 1e-3f
                && qMinX <= 11.0f && qMaxX >= 12.0f && qMinZ <= 3.0f && qMaxZ >= 4.0f) {
                sawInteriorSlabTop = true;
                for (int k : new int[] { 0, 1, 2, 5 }) {
                    assertEquals(3, MeshVertexFormat.ao(mesh.vertexAttributes(mesh.index(i + k))),
                        "Interior coplanar SLAB_BOTTOM must never self-occlude (AO == 3)");
                }
            }
            if (i >= mesh.solidOpaqueIndexCount() && i < mesh.opaqueIndexCount()) {
                assertTrue(MeshVertexFormat.isCutout(attrs), "Cutout range vertices must have ATTR_CUTOUT");
                if (matClass == MeshVertexFormat.MAT_FOLIAGE) {
                    sawFoliageCutout = true;
                }
            }
            if (i >= mesh.opaqueIndexCount() && MeshVertexFormat.isFluid(attrs)) {
                assertEquals(MeshVertexFormat.MAT_WATER, matClass);
                if (MeshVertexFormat.waterDepth(attrs) > 0) {
                    sawWaterDepthMeta = true;
                }
            }
        }
        assertTrue(sawInteriorSnowTop, "Expected interior snow top quads");
        assertTrue(sawInteriorSlabTop, "Expected interior slab top quads");
        assertTrue(sawFoliageCutout, "Expected MAT_FOLIAGE cutout quads");
        assertTrue(sawWaterDepthMeta, "Expected MAT_WATER quads with positive waterDepth");
    }

    @Test
    void mangroveSwampWaterCullsSubmergedSidesAgainstWaterloggedRootsAndTruncatedColumns() {
        final ChunkShell.Builder b = newBuilder();
        final short swampWaterMeta = ShellShape.fluidSurfaceMeta(14, false, 4);
        final byte fluidFlags = (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT);
        final int rootColor = 0xFF5A4024;

        // Center swamp water column at (4, 4): surface y=62 over mud seafloor y=58 -> fluid [59, 62.875].
        b.addSegment(4, 4, 62, 1, ShellShape.FLUID_SURFACE, swampWaterMeta, fluidFlags,
            WATER_TOP, WATER_SIDE, 15, 0, 16);
        b.addSegment(4, 4, 58, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            GROUND_TOP, GROUND_SIDE, 12, 0, 0);

        // +X (5, 4): waterlogged mangrove_roots at y=62 above mud seafloor at y=58 (submerged gap [59, 62]).
        b.addSegment(5, 4, 62, 1, ShellShape.FULL_CUBE, (short) 0,
            (byte) (ChunkShell.FLAG_WATERLOGGED | ChunkShell.FLAG_CUTOUT),
            rootColor, rootColor, 15, 0, 16);
        b.addSegment(5, 4, 58, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            GROUND_TOP, GROUND_SIDE, 12, 0, 0);

        // -X (3, 4): waterlogged mangrove_roots at y=62 truncated by QualityTier.maxLayers (no seafloor below).
        b.addSegment(3, 4, 62, 1, ShellShape.FULL_CUBE, (short) 0,
            (byte) (ChunkShell.FLAG_WATERLOGGED | ChunkShell.FLAG_CUTOUT | ChunkShell.FLAG_TRUNCATED_BY_LAYER_LIMIT),
            rootColor, rootColor, 15, 0, 16);

        // +Z (4, 5): non-waterlogged cutout mangrove_roots at y=62 truncated by layer limit.
        b.addSegment(4, 5, 62, 1, ShellShape.FULL_CUBE, (short) 0,
            (byte) (ChunkShell.FLAG_CUTOUT | ChunkShell.FLAG_TRUNCATED_BY_LAYER_LIMIT),
            rootColor, rootColor, 15, 0, 16);

        // -Z (4, 3): truncated FLUID_SURFACE at y=62 (depthBucket=0, no seafloor layer recorded below).
        b.addSegment(4, 3, 62, 1, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(14, false, 0),
            (byte) (fluidFlags | ChunkShell.FLAG_TRUNCATED_BY_LAYER_LIMIT),
            WATER_TOP, WATER_SIDE, 15, 0, 16);

        // Second swamp water column at (10, 4) bordering submerged waterlogged seagrass at (11, 4)
        // beneath a FLUID_SURFACE (verifies zero 2/16 sliver gap between fluid and submerged plant)
        // and a stepped shallower seafloor at (9, 4).
        b.addSegment(10, 4, 62, 1, ShellShape.FLUID_SURFACE, swampWaterMeta, fluidFlags,
            WATER_TOP, WATER_SIDE, 15, 0, 16);
        b.addSegment(10, 4, 58, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            GROUND_TOP, GROUND_SIDE, 12, 0, 0);

        b.addSegment(11, 4, 62, 1, ShellShape.FLUID_SURFACE, swampWaterMeta, fluidFlags,
            WATER_TOP, WATER_SIDE, 15, 0, 16);
        b.addSegment(11, 4, 60, 1, ShellShape.CROSS_PLANT, ShellShape.crossPlantMeta(12, false),
            (byte) (ChunkShell.FLAG_WATERLOGGED | ChunkShell.FLAG_CUTOUT),
            0xFF3C8A2E, 0xFF2E6B22, 12, 0, 0);
        b.addSegment(11, 4, 58, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            GROUND_TOP, GROUND_SIDE, 12, 0, 0);

        b.addSegment(9, 4, 62, 1, ShellShape.FLUID_SURFACE, swampWaterMeta, fluidFlags,
            WATER_TOP, WATER_SIDE, 15, 0, 16);
        b.addSegment(9, 4, 60, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            GROUND_TOP, GROUND_SIDE, 12, 0, 0);

        // Genuine waterfall at (4, 12): y=70 down to y=60 beside open air above ground at y=60 in (5, 12).
        b.addSegment(4, 12, 70, 1, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(14, true, 6), fluidFlags,
            WATER_TOP, WATER_SIDE, 15, 0, 16);
        b.addSegment(4, 12, 59, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            GROUND_TOP, GROUND_SIDE, 12, 0, 0);
        b.addSegment(5, 12, 59, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            GROUND_TOP, GROUND_SIDE, 15, 0, 16);

        final ChunkMeshData mesh = ChunkShellMesher.meshChunk(singleChunkView(b.build()), 0, 0, 0);
        assertValidMesh(mesh);

        int centerSwampSideFaces = 0;
        int submergedSeagrassSeamFaces = 0;
        boolean sawGenuineWaterfallSide = false;
        for (final QuadInfo q : decodeQuads(mesh)) {
            if (!q.translucentRange || !MeshVertexFormat.isFluid(q.attrs)) {
                continue;
            }
            if (q.faceDir == MeshVertexFormat.FACE_POS_Y || q.faceDir == MeshVertexFormat.FACE_NEG_Y) {
                continue;
            }
            final float cx = 0.25f * (q.vx[0] + q.vx[1] + q.vx[2] + q.vx[3]);
            final float cz = 0.25f * (q.vz[0] + q.vz[1] + q.vz[2] + q.vz[3]);
            // Any side face belonging to center swamp column (4..5, 4..5)
            final boolean onCenterCol =
                (q.faceDir == MeshVertexFormat.FACE_POS_X && Math.abs(cx - 5.0f) < 1e-3f && cz > 4.0f && cz < 5.0f)
                || (q.faceDir == MeshVertexFormat.FACE_NEG_X && Math.abs(cx - 4.0f) < 1e-3f && cz > 4.0f && cz < 5.0f)
                || (q.faceDir == MeshVertexFormat.FACE_POS_Z && Math.abs(cz - 5.0f) < 1e-3f && cx > 4.0f && cx < 5.0f)
                || (q.faceDir == MeshVertexFormat.FACE_NEG_Z && Math.abs(cz - 4.0f) < 1e-3f && cx > 4.0f && cx < 5.0f);
            if (onCenterCol) {
                centerSwampSideFaces++;
            }
            // +X / -X faces of column (10, 4) facing submerged seagrass (11, 4) and shallower shelf (9, 4)
            final boolean onSecondColX =
                (q.faceDir == MeshVertexFormat.FACE_POS_X && Math.abs(cx - 11.0f) < 1e-3f && cz > 4.0f && cz < 5.0f)
                || (q.faceDir == MeshVertexFormat.FACE_NEG_X && Math.abs(cx - 10.0f) < 1e-3f && cz > 4.0f && cz < 5.0f);
            if (onSecondColX) {
                submergedSeagrassSeamFaces++;
            }
            if (q.faceDir == MeshVertexFormat.FACE_POS_X
                && Math.abs(cx - 5.0f) < 1e-3f
                && cz > 12.0f && cz < 13.0f
                && q.minY() <= 60.0f + 1e-3f
                && q.maxY() >= 70.875f - 1e-3f) {
                sawGenuineWaterfallSide = true;
            }
        }
        assertEquals(0, centerSwampSideFaces,
            "Flat swamp water beside waterlogged roots, cutout roots, and truncated columns must emit zero vertical side faces");
        assertEquals(0, submergedSeagrassSeamFaces,
            "Swamp water beside submerged waterlogged seagrass and stepped seafloor must emit zero vertical side faces");
        assertTrue(sawGenuineWaterfallSide,
            "Genuine waterfall falling beside open air must still emit its full vertical side face");
    }

    @Test
    void greedyMeshingRespectsMaterialTextureLightAndOneDimensionalAoGradients() {
        final int texA = BlockTextureRegistry.register("test:block/greedy_stone_a");
        final int texB = BlockTextureRegistry.register("test:block/greedy_stone_b");

        // 1. Material / texture / blockLight isolation on a flat 16x16 floor:
        //    - (lx < 8, lz < 8): texA, light=0, GROUND_TOP
        //    - (lx >= 8, lz < 8): texB, light=0, GROUND_TOP (different texSlot -> must NOT merge!)
        //    - (lx < 8, lz >= 8): texA, light=10, GROUND_TOP (different blockLight -> must NOT merge!)
        //    - (lx >= 8, lz >= 8): texA, light=0, BRIDGE_TOP (different color/tint -> must NOT merge!)
        final ChunkShell.Builder matBuilder = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                final int topTex;
                final int light;
                final int tint;
                if (lx < 8 && lz < 8) {
                    topTex = texA;
                    light = 0;
                    tint = 0xFFFFFFFF;
                } else if (lx >= 8 && lz < 8) {
                    topTex = texB;
                    light = 0;
                    tint = 0xFFFFFFFF;
                } else if (lx < 8) {
                    topTex = texA;
                    light = 10;
                    tint = 0xFFFFFFFF;
                } else {
                    topTex = texA;
                    light = 0;
                    tint = 0xFF88CC66;
                }
                matBuilder.addSegment(
                    lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 15, light, 16,
                    topTex, topTex, tint, tint
                );
            }
        }
        final ChunkMeshData matMesh = ChunkShellMesher.meshChunk(singleChunkView(matBuilder.build()), 0, 0, 0);
        assertValidMesh(matMesh);
        int matTopQuads = 0;
        float matTopArea = 0f;
        for (final QuadInfo q : decodeQuads(matMesh)) {
            if (q.faceDir == MeshVertexFormat.FACE_POS_Y) {
                matTopQuads++;
                matTopArea += q.area();
                assertEquals(64.0f, q.area(), 1e-3f, "Each 8x8 quadrant must stay separate and fully coalesced");
            }
        }
        assertEquals(4, matTopQuads, "Four 8x8 quadrants differing in texSlot/light/color must yield exactly 4 top quads");
        assertEquals(256.0f, matTopArea, 1e-3f);

        // 2. 1D AO gradient preservation & Pass-2 V-merging on a straight wall + floor strip:
        //    Wall along x=0 (y=1..4) sitting on full 16x16 ground (y=0) in an isolated chunk.
        //    - Floor row x=1 has AO=2 at open chunk ends (z=0, z=16) and AO=1 in interior (z=1..15)
        //      along x=1, and AO=3 along x=2:
        //        * z=0..1 and z=15..16 vary in BOTH U and V -> stay unmerged (exact end-cap AO!).
        //        * z=1..15 is V-constant (AO=1 on x=1, AO=3 on x=2) -> Pass 2 merges all 14 cells into
        //          1 strip [1..2]x[1..15]!
        //    - Open floor x=2..15, z=0..15 has uniform AO=3 -> merges into 1 rectangle [2..16]x[0..16]!
        //    - Wall +X face at x=1, y=1..5: z=0..1 and z=15..16 have end-cap bottom AO=2, while
        //      interior z=1..15 has uniform bottom AO=1 and top AO=3 -> Pass 1 merges all 14 interior
        //      columns into 1 wide wall quad [1..15]x[1..5] while keeping end caps exact!
        final ChunkShell.Builder wallBuilder = newBuilder();
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                if (lx == 0) {
                    wallBuilder.addSegment(lx, lz, 4, 4, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        WALL_TOP, WALL_SIDE, 15, 0, 16);
                }
                wallBuilder.addSegment(lx, lz, 0, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GROUND_TOP, GROUND_SIDE, 15, 0, 0);
            }
        }
        final ChunkMeshData wallMesh = ChunkShellMesher.meshChunk(singleChunkView(wallBuilder.build()), 0, 0, 0);
        assertValidMesh(wallMesh);
        int floorTopQuads = 0;
        float floorTopArea = 0f;
        int wallPosXQuads = 0;
        boolean sawGradientWallStrip = false;
        boolean sawGradientFloorStrip = false;
        for (int i = 0; i < wallMesh.opaqueIndexCount(); i += 6) {
            final int[] vs = {
                wallMesh.index(i), wallMesh.index(i + 1), wallMesh.index(i + 2), wallMesh.index(i + 5)
            };
            final int dir = MeshVertexFormat.faceDir(wallMesh.vertexAttributes(vs[0]));
            float minX = Float.POSITIVE_INFINITY, maxX = Float.NEGATIVE_INFINITY;
            float minY = Float.POSITIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
            float minZ = Float.POSITIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
            int minAo = 3, maxAo = 0;
            for (final int v : vs) {
                minX = Math.min(minX, wallMesh.vertexX(v));
                maxX = Math.max(maxX, wallMesh.vertexX(v));
                minY = Math.min(minY, wallMesh.vertexY(v));
                maxY = Math.max(maxY, wallMesh.vertexY(v));
                minZ = Math.min(minZ, wallMesh.vertexZ(v));
                maxZ = Math.max(maxZ, wallMesh.vertexZ(v));
                final int ao = MeshVertexFormat.ao(wallMesh.vertexAttributes(v));
                minAo = Math.min(minAo, ao);
                maxAo = Math.max(maxAo, ao);
            }
            if (dir == MeshVertexFormat.FACE_POS_Y && Math.abs(maxY - 1.0f) < 1e-4f) {
                floorTopQuads++;
                floorTopArea += (maxX - minX) * (maxZ - minZ);
                if (Math.abs(minX - 1.0f) < 1e-4f && Math.abs(maxX - 2.0f) < 1e-4f
                    && Math.abs(minZ - 1.0f) < 1e-4f && Math.abs(maxZ - 15.0f) < 1e-4f
                    && minAo == 1 && maxAo == 3) {
                    sawGradientFloorStrip = true;
                }
            }
            if (dir == MeshVertexFormat.FACE_POS_X && Math.abs(minX - 1.0f) < 1e-4f
                && minY >= 1.0f - 1e-4f && maxY <= 5.0f + 1e-4f) {
                wallPosXQuads++;
                if (Math.abs(minZ - 1.0f) < 1e-4f && Math.abs(maxZ - 15.0f) < 1e-4f
                    && Math.abs(minY - 1.0f) < 1e-4f && Math.abs(maxY - 5.0f) < 1e-4f
                    && minAo == 1 && maxAo == 3) {
                    sawGradientWallStrip = true;
                }
            }
        }
        assertEquals(15 * 16.0f, floorTopArea, 1e-3f);
        assertEquals(4, floorTopQuads,
            "Floor beside straight wall should coalesce into 4 quads (2 end caps + 14-block AO strip + 1 open rect)");
        assertEquals(3, wallPosXQuads,
            "Wall +X face should coalesce into 3 quads (2 end caps + 14-block interior AO-gradient strip)");
        assertTrue(sawGradientFloorStrip, "Pass 2 must merge V-constant AO gradient floor strip along Z");
        assertTrue(sawGradientWallStrip, "Pass 1 must merge U-constant AO gradient wall strip along Z");

        // 3. Multi-layer vertical Pass-2 merge: two stacked identical stone layers in separate shell nodes
        //    (y=10..11 and y=11..12) across lx=0..15 must merge horizontally in Pass 1 and vertically in Pass 2!
        final ChunkShell.Builder stackBuilder = newBuilder();
        for (int lx = 0; lx < 16; lx++) {
            stackBuilder.addSegment(lx, 4, 11, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                WALL_TOP, WALL_SIDE, 15, 0, 16);
            stackBuilder.addSegment(lx, 4, 10, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                WALL_TOP, WALL_SIDE, 15, 0, 0);
        }
        final ChunkMeshData stackMesh = ChunkShellMesher.meshChunk(singleChunkView(stackBuilder.build()), 0, 0, 0);
        assertValidMesh(stackMesh);
        int posZQuads = 0;
        float posZArea = 0f;
        for (final QuadInfo q : decodeQuads(stackMesh)) {
            if (q.faceDir == MeshVertexFormat.FACE_POS_Z) {
                posZQuads++;
                posZArea += q.area();
            }
        }
        assertEquals(1, posZQuads, "Stacked identical wall layers must merge into 1 vertical+horizontal quad");
        assertEquals(32.0f, posZArea, 1e-3f);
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
