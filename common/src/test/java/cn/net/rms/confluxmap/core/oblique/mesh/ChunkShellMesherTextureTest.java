package cn.net.rms.confluxmap.core.oblique.mesh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.BlockTextureRegistry;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.oblique.CompositeColumnView;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for textured meshing, {@link ChunkShell#FLAG_CUTOUT} clear-glass bucketing,
 * untextured small-decor/chain/fluid/LOD-1+ invariants, and live atlas unavailability fallback in
 * {@link ChunkShellMesher}.
 */
class ChunkShellMesherTextureTest {

    @AfterEach
    void restoreAtlasAvailability() {
        BlockTextureRegistry.resetAtlasAvailability();
    }

    private static CompositeColumnView singleChunkView(final ChunkShell shell) {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(0, 0, shell);
        return view;
    }

    @Test
    void solidTexturedCubeRoutesTopToPosYAndSideToHorizontalAndNegY() {
        final int topId = BlockTextureRegistry.register("test:block/mesh_grass_top");
        final int sideBaseId = BlockTextureRegistry.register("test:block/mesh_grass_side");
        final int sideOverlayId = BlockTextureRegistry.register("test:block/mesh_grass_overlay");
        final int sidePacked = BlockTextureRegistry.packTexSlot(sideBaseId, sideOverlayId);
        final int topTint = 0xFF7CBD6B;
        final int sideTint = 0xFF6EA85F;

        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        b.addSegment(
            4, 4, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            0xFF558833, 0xFF6B4A2E, 15, 0, 16,
            topId, sidePacked, topTint, sideTint
        );

        final ChunkMeshData mesh = ChunkShellMesher.meshDetail(singleChunkView(b.build()), 0, 0);
        assertEquals(6 * 6, mesh.solidOpaqueIndexCount(), "Isolated cube must emit all 6 faces");
        assertEquals(0, mesh.cutoutIndexCount());
        assertEquals(0, mesh.translucentIndexCount());

        final Set<Integer> seenDirs = new HashSet<>();
        for (int i = 0; i < mesh.indexCount(); i += 6) {
            final int v0 = mesh.index(i);
            final int dir = MeshVertexFormat.faceDir(mesh.vertexAttributes(v0));
            seenDirs.add(dir);
            final int texSlot = mesh.vertexTexSlot(v0);
            final int color = mesh.vertexColor(v0);
            if (dir == MeshVertexFormat.FACE_POS_Y) {
                assertEquals(topId, texSlot, "Top face must use topTexSlot");
                assertEquals(MeshVertexFormat.shadeArgbForFace(topTint, dir), color);
            } else {
                assertEquals(sidePacked, texSlot, "Horizontal and bottom faces must use sideTexSlot (dir=" + dir + ")");
                assertEquals(MeshVertexFormat.shadeArgbForFace(sideTint, dir), color);
            }
        }
        assertEquals(6, seenDirs.size());
        assertTrue(seenDirs.contains(MeshVertexFormat.FACE_NEG_Y), "Bottom face must be emitted and checked");
    }

    @Test
    void cutoutFullCubeRoutesToCutoutBucketAndDoesNotOccludeOpaqueNeighbor() {
        final int glassTex = BlockTextureRegistry.register("test:block/mesh_clear_glass");
        final int stoneTex = BlockTextureRegistry.register("test:block/mesh_stone");

        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        // Two adjacent identical clear glass blocks at (4,64,4) and (5,64,4),
        // plus an opaque stone block immediately behind at (6,64,4).
        b.addSegment(
            4, 4, 64, 1, ShellShape.FULL_CUBE, (short) 0, ChunkShell.FLAG_CUTOUT,
            0xFFDCEBF5, 0xFFDCEBF5, 15, 0, 16,
            glassTex, glassTex, 0xFFFFFFFF, 0xFFFFFFFF
        );
        b.addSegment(
            5, 4, 64, 1, ShellShape.FULL_CUBE, (short) 0, ChunkShell.FLAG_CUTOUT,
            0xFFDCEBF5, 0xFFDCEBF5, 15, 0, 16,
            glassTex, glassTex, 0xFFFFFFFF, 0xFFFFFFFF
        );
        b.addSegment(
            6, 4, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            0xFF888888, 0xFF777777, 15, 0, 16,
            stoneTex, stoneTex, 0xFFFFFFFF, 0xFFFFFFFF
        );

        final ChunkMeshData mesh = ChunkShellMesher.meshDetail(singleChunkView(b.build()), 0, 0);
        // Stone block must emit all 6 faces (cutout glass at x=5 does NOT occlude stone's -X face).
        assertEquals(6 * 6, mesh.solidOpaqueIndexCount(), "Opaque stone behind cutout glass must keep all 6 faces");
        // Two adjacent identical glass blocks share 1 internal face (culled) and glass at x=5 touches
        // opaque stone at x=6 (its +X face is culled by opaque neighbor): total cutout area = 5 + 4 = 9,
        // coalesced into 5 cutout quads (+Y, -Y, +Z, -Z merged 2x1 plus -X 1x1).
        assertEquals(5 * 6, mesh.cutoutIndexCount(),
            "Adjacent identical cutout cubes cull internal/opaque-backed faces and coalesce coplanar faces");
        assertEquals(0, mesh.translucentIndexCount(), "FLAG_CUTOUT glass must not go to translucent pass");

        float cutoutArea = 0f;
        for (int i = mesh.solidOpaqueIndexCount(); i < mesh.opaqueIndexCount(); i += 6) {
            final int v0 = mesh.index(i);
            final int v1 = mesh.index(i + 1);
            final int v2 = mesh.index(i + 2);
            final int attrs = mesh.vertexAttributes(v0);
            assertTrue(MeshVertexFormat.isCutout(attrs), "Cutout bucket vertices must set ATTR_CUTOUT");
            assertEquals(MeshVertexFormat.MAT_DEFAULT, MeshVertexFormat.matClass(attrs),
                "Clear cutout glass must use MAT_DEFAULT (not MAT_FOLIAGE)");
            assertEquals(glassTex, mesh.vertexTexSlot(v0));
            final float e1x = mesh.vertexX(v1) - mesh.vertexX(v0);
            final float e1y = mesh.vertexY(v1) - mesh.vertexY(v0);
            final float e1z = mesh.vertexZ(v1) - mesh.vertexZ(v0);
            final float e2x = mesh.vertexX(v2) - mesh.vertexX(v0);
            final float e2y = mesh.vertexY(v2) - mesh.vertexY(v0);
            final float e2z = mesh.vertexZ(v2) - mesh.vertexZ(v0);
            final float cx = e1y * e2z - e1z * e2y;
            final float cy = e1z * e2x - e1x * e2z;
            final float cz = e1x * e2y - e1y * e2x;
            cutoutArea += (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
        }
        assertEquals(9.0f, cutoutArea, 1e-3f, "Total cutout surface area must equal 9 block faces");
    }

    @Test
    void decorSmallChainFluidK1AndCoarseLodRemainUntextured() {
        final int torchTex = BlockTextureRegistry.register("test:block/mesh_torch");
        final int chainTex = BlockTextureRegistry.register("test:block/mesh_chain");
        final int woodTex = BlockTextureRegistry.register("test:block/mesh_oak_planks");
        final int waterTex = BlockTextureRegistry.register("test:block/mesh_water_still");

        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        // DECOR_SMALL (torch): must be untextured even when palette has texSlot
        b.addSegment(
            2, 2, 65, 1, ShellShape.DECOR_SMALL,
            ShellShape.decorSmallMeta(ShellShape.DECOR_TORCH, false, 0, 10),
            ChunkShell.FLAG_EMISSIVE, 0xFFFFD866, 0xFF9A7B4F, 15, 14, 16,
            torchTex, torchTex, 0xFFFFFFFF, 0xFFFFFFFF
        );
        // FENCE_POST with FENCE_CHAIN subtype: must be untextured
        b.addSegment(
            4, 2, 65, 1, ShellShape.FENCE_POST,
            ShellShape.fenceMeta(false, false, false, false, ShellShape.FENCE_CHAIN),
            (byte) 0, 0xFF424854, 0xFF3A404B, 15, 0, 16,
            chainTex, chainTex, 0xFFFFFFFF, 0xFFFFFFFF
        );
        // FENCE_POST with FENCE_WOOD subtype: SHOULD keep its wood texture
        b.addSegment(
            6, 2, 65, 1, ShellShape.FENCE_POST,
            ShellShape.fenceMeta(false, false, false, false, ShellShape.FENCE_WOOD),
            (byte) 0, 0xFF9C7E4C, 0xFF8C7042, 15, 0, 16,
            woodTex, woodTex, 0xFFFFFFFF, 0xFFFFFFFF
        );
        // FLUID_SURFACE: must be untextured
        b.addSegment(
            8, 2, 64, 2, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(14, false, 2),
            (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
            0x803F76E4, 0x803566C9, 15, 0, 16,
            waterTex, waterTex, 0xFFFFFFFF, 0xFFFFFFFF
        );

        final ChunkMeshData mesh = ChunkShellMesher.meshDetail(singleChunkView(b.build()), 0, 0);
        assertTrue(mesh.vertexCount() > 0);
        boolean sawTorch = false;
        boolean sawChain = false;
        boolean sawWoodFence = false;
        boolean sawWater = false;
        for (int v = 0; v < mesh.vertexCount(); v++) {
            final float x = mesh.vertexX(v);
            final int tex = mesh.vertexTexSlot(v);
            if (x >= 2.0f && x <= 3.0f) {
                sawTorch = true;
                assertEquals(0, tex, "DECOR_SMALL must emit texSlot == 0");
            } else if (x >= 4.0f && x <= 5.0f) {
                sawChain = true;
                assertEquals(0, tex, "FENCE_CHAIN must emit texSlot == 0");
            } else if (x >= 6.0f && x <= 7.0f) {
                sawWoodFence = true;
                assertEquals(woodTex, tex, "Wooden FENCE_POST should retain its texture slot");
            } else if (x >= 8.0f && x <= 9.0f) {
                sawWater = true;
                assertEquals(0, tex, "FLUID_SURFACE must emit texSlot == 0");
            }
        }
        assertTrue(sawTorch && sawChain && sawWoodFence && sawWater);

        // K=1 fallback (no shell) and coarse LOD 1 must always emit texSlot == 0.
        final CompositeColumnView k1View = new CompositeColumnView();
        final CompositeColumnView.K1Column[] k1Cols = new CompositeColumnView.K1Column[256];
        java.util.Arrays.fill(
            k1Cols,
            new CompositeColumnView.K1Column(
                true, false, (short) 64, 0xFF5B8C3A, 0xFF6B4A2E, false, 0, 64, 0xFF5B8C3A, 0
            )
        );
        k1View.putK1Chunk(0, 0, k1Cols);
        final ChunkMeshData k1Mesh = ChunkShellMesher.meshDetail(k1View, 0, 0);
        assertTrue(k1Mesh.vertexCount() > 0);
        for (int v = 0; v < k1Mesh.vertexCount(); v++) {
            assertEquals(0, k1Mesh.vertexTexSlot(v), "K=1 fallback mesh must be untextured");
        }
        final ChunkMeshData lod1Mesh = ChunkShellMesher.meshCoarse(k1View, 0, 0, 1);
        assertTrue(lod1Mesh.vertexCount() > 0);
        for (int v = 0; v < lod1Mesh.vertexCount(); v++) {
            assertEquals(0, lod1Mesh.vertexTexSlot(v), "Coarse LOD 1 mesh must be untextured");
        }
    }

    @Test
    void unavailableBaseFallsBackToVertexColorAndMissingOverlayResetsTintToWhite() {
        final int availBase = BlockTextureRegistry.register("test:block/mesh_avail_dirt");
        final int missingOverlay = BlockTextureRegistry.register("test:block/mesh_missing_overlay");
        final int missingBase = BlockTextureRegistry.register("test:block/mesh_missing_modded");

        final int limit = BlockTextureRegistry.count() + 1;
        final boolean[] mask = new boolean[limit];
        for (int i = 1; i < limit; i++) {
            mask[i] = true;
        }
        mask[missingOverlay] = false;
        mask[missingBase] = false;
        BlockTextureRegistry.updateAtlasAvailability(mask);

        final int fallbackTopArgb = 0xFFC05020;
        final int fallbackSideArgb = 0xFF904018;
        final int greenTint = 0xFF40C040;
        final int dualSideSlot = BlockTextureRegistry.packTexSlot(availBase, missingOverlay);

        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        // Cube A at x=2: base sprite missing from live atlas -> must fall back to texSlot=0 + topArgb/sideArgb
        b.addSegment(
            2, 2, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            fallbackTopArgb, fallbackSideArgb, 15, 0, 16,
            missingBase, missingBase, greenTint, greenTint
        );
        // Cube B at x=6: base sprite available, overlay missing -> must keep availBase, drop overlay,
        // and reset tint to white (0xFFFFFFFF) instead of tinting dirt green!
        b.addSegment(
            6, 2, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            0xFF558833, 0xFF6B4A2E, 15, 0, 16,
            availBase, dualSideSlot, greenTint, greenTint
        );

        final ChunkMeshData mesh = ChunkShellMesher.meshDetail(singleChunkView(b.build()), 0, 0);
        boolean sawCubeATop = false;
        boolean sawCubeBSide = false;
        boolean sawCubeBTop = false;
        for (int i = 0; i < mesh.indexCount(); i += 6) {
            final int v0 = mesh.index(i);
            final float x = mesh.vertexX(v0);
            final int dir = MeshVertexFormat.faceDir(mesh.vertexAttributes(v0));
            final int tex = mesh.vertexTexSlot(v0);
            final int color = mesh.vertexColor(v0);
            if (x >= 2.0f && x <= 3.0f) {
                assertEquals(0, tex, "Missing base sprite must fall back to texSlot == 0");
                final int expectedBase = (dir == MeshVertexFormat.FACE_POS_Y) ? fallbackTopArgb : fallbackSideArgb;
                assertEquals(MeshVertexFormat.shadeArgbForFace(expectedBase, dir), color,
                    "Missing base sprite must fall back to saved topArgb/sideArgb, not tint");
                if (dir == MeshVertexFormat.FACE_POS_Y) {
                    sawCubeATop = true;
                }
            } else if (x >= 6.0f && x <= 7.0f) {
                if (dir == MeshVertexFormat.FACE_POS_Y) {
                    sawCubeBTop = true;
                    assertEquals(availBase, tex);
                    assertEquals(MeshVertexFormat.shadeArgbForFace(greenTint, dir), color);
                } else {
                    sawCubeBSide = true;
                    assertEquals(availBase, tex, "Missing overlay must be stripped while keeping baseTexId");
                    assertEquals(MeshVertexFormat.shadeArgbForFace(0xFFFFFFFF, dir), color,
                        "Missing overlay must reset tint to white so base sprite is not mis-tinted");
                }
            }
        }
        assertTrue(sawCubeATop && sawCubeBTop && sawCubeBSide);
    }
}
