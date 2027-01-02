package cn.net.rms.confluxmap.core.oblique.mesh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.backfill.McaChunkShellExtractor;
import cn.net.rms.confluxmap.core.backfill.McaColumnBaker;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.net.SummaryCodec;
import cn.net.rms.confluxmap.core.oblique.CompositeColumnView;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitCamera;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.server.DecodedChunkColumn;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Watertightness and regression guardrails for Full 3D oblique terrain:
 * verifies zero sky/background leaks across forest slopes, region borders, dense canopy layer
 * selection, shell-to-K=1 borders, opaque cutout guards, and ice-over-water translucent ordering.
 */
class ChunkShellWatertightnessTest {
    private static final int GRASS_TOP = 0xFF4CAF50;
    private static final int GRASS_SIDE = 0xFF8B5A2B;
    private static final int DIRT_ARGB = 0xFF7A5638;
    private static final int LEAVES_ARGB = 0xFF1D7006;
    private static final int WATER_ARGB = 0xA83F76E4;
    private static final int ICE_ARGB = 0x98A0D0FF;

    @Test
    void hillyForestFloorWithMissingSubsurfaceDirtHasZeroBackgroundLeaksFromAllObliqueAngles() {
        // Build a 3x3 chunk hilly forest where each column has a multi-layer leaf canopy AND only
        // a 1-block-thick grass_block ground layer (subsurface slope dirt deliberately absent,
        // reproducing truncation/border/dark-canopy shell gaps). Solid base closure must seal
        // every slope face so zero oblique rays pierce through the terrain to the sky background.
        final CompositeColumnView view = new CompositeColumnView();
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 1; cx++) {
                final ChunkShell.Builder b = new ChunkShell.Builder(
                    ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L
                );
                for (int lz = 0; lz < 16; lz++) {
                    final int wz = cz * 16 + lz;
                    for (int lx = 0; lx < 16; lx++) {
                        final int wx = cx * 16 + lx;
                        final int groundY = forestHillHeight(wx, wz);
                        // Canopy floating 12..18 blocks above the sloped forest floor.
                        if (((wx + wz) & 1) == 0) {
                            b.addSegment(lx, lz, groundY + 18, 3, ShellShape.FULL_CUBE, (short) 0,
                                ChunkShell.FLAG_TRANSLUCENT, LEAVES_ARGB, LEAVES_ARGB, 15, 0, 16);
                        }
                        // Only the 1-block-thick surface grass block (no subsurface dirt!).
                        b.addSegment(lx, lz, groundY, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                            GRASS_TOP, GRASS_SIDE, 0, 0, 12);
                    }
                }
                view.putChunkShell(cx, cz, b.build());
            }
        }

        final List<ChunkMeshData> meshes = new ArrayList<>(9);
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 1; cx++) {
                meshes.add(ChunkShellMesher.meshChunk(view, cx, cz, 0));
            }
        }

        // Rasterize the center chunk interior from 4 steep oblique yaw angles (pitch=28 deg) with
        // CCW back-face culling (matching OpenGL GL_CULL_FACE / GL_BACK / GL_CCW). Every pixel
        // covering the interior forest floor must hit solid opaque geometry (zero sky leaks).
        for (final double yaw : new double[] { 35.0, 125.0, 215.0, 305.0 }) {
            final FreeOrbitCamera cam = FreeOrbitCamera.of(
                8.0, 68.0, 8.0, yaw, 28.0, 128.0, 128.0, 0.14
            );
            final int leakedPixels = countUncoveredCenterPixels(cam, meshes, 24, 104, 24, 104);
            assertEquals(
                0, leakedPixels,
                "Hilly forest floor leaked " + leakedPixels + " background pixels at yaw=" + yaw
            );
        }
    }

    @Test
    void shellToK1ChunkBorderDropClosesWatertightWall() {
        final CompositeColumnView view = new CompositeColumnView();

        // High explored shell chunk (0, 0) at y=74 (thickness 1) bordering lower K=1 chunks at y=64.
        final ChunkShell.Builder high = new ChunkShell.Builder(
            ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                high.addSegment(lx, lz, 74, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GRASS_TOP, GRASS_SIDE, 15, 0, 16);
            }
        }
        view.putChunkShell(0, 0, high.build());

        final CompositeColumnView.K1Column[] lowCols = new CompositeColumnView.K1Column[256];
        for (int i = 0; i < 256; i++) {
            lowCols[i] = new CompositeColumnView.K1Column(
                true, false, (short) 64, GRASS_TOP, GRASS_SIDE, false, 0, 64, GRASS_TOP, 0
            );
        }
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 1; cx++) {
                if (cx == 0 && cz == 0) {
                    continue;
                }
                view.putK1Chunk(cx, cz, lowCols);
            }
        }

        final List<ChunkMeshData> meshes = new ArrayList<>(12);
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 2; cx++) {
                if (cx == 2) {
                    view.putK1Chunk(cx, cz, lowCols);
                }
                meshes.add(ChunkShellMesher.meshChunk(view, cx, cz, 0));
            }
        }

        // Verify the high shell chunk explicitly closes its +X cliff wall down to y=65.
        final ChunkMeshData highMesh = ChunkShellMesher.meshChunk(view, 0, 0, 0);
        boolean sawClosedCliffWall = false;
        for (int i = 0; i < highMesh.opaqueIndexCount(); i += 6) {
            final int v0 = highMesh.index(i);
            if (MeshVertexFormat.faceDir(highMesh.vertexAttributes(v0)) != MeshVertexFormat.FACE_POS_X) {
                continue;
            }
            if (Math.abs((highMesh.originX() + highMesh.vertexX(v0)) - 16.0f) > 1e-4f) {
                continue;
            }
            float lo = Float.POSITIVE_INFINITY;
            float hi = Float.NEGATIVE_INFINITY;
            for (final int k : new int[] { 0, 1, 2, 5 }) {
                final float vy = highMesh.originY() + highMesh.vertexY(highMesh.index(i + k));
                lo = Math.min(lo, vy);
                hi = Math.max(hi, vy);
            }
            if (lo <= 65.0f + 1e-4f && hi >= 75.0f - 1e-4f) {
                sawClosedCliffWall = true;
                break;
            }
        }
        assertTrue(sawClosedCliffWall, "Shell-to-K=1 +X cliff must extend from y=75 down to y=65");

        // Look directly at the east (+X) cliff face x=16 from the +X side (yaw=110 deg, pitch=30 deg)
        // and from the opposite angle (yaw=290 deg, pitch=30 deg).
        for (final double yaw : new double[] { 110.0, 290.0 }) {
            final FreeOrbitCamera cam = FreeOrbitCamera.of(
                16.0, 69.0, 8.0, yaw, 30.0, 128.0, 128.0, 0.12
            );
            final int leakedPixels = countUncoveredCenterPixels(cam, meshes, 24, 104, 24, 104);
            assertEquals(
                0, leakedPixels,
                "Shell-to-K=1 cliff border leaked " + leakedPixels + " background pixels at yaw=" + yaw
            );
        }
    }

    @Test
    void denseForestColumnPinsPrimaryOpaqueGroundUnderMaxLayersTruncation() {
        // 10-layer forest column: 8 non-opaque leaf/vine/plant layers above grass_block (y=68)
        // and dirt (y=67). STANDARD maxLayers=8 must pin and retain grass_block at y=68.
        final List<ChunkShell.CandidateNode> candidates = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            candidates.add(new ChunkShell.CandidateNode(
                (short) (86 - i * 2), 1, ShellShape.FULL_CUBE, (short) 0,
                ChunkShell.FLAG_TRANSLUCENT, LEAVES_ARGB, LEAVES_ARGB, 15 - i * 2, 0, 1
            ));
        }
        candidates.add(new ChunkShell.CandidateNode(
            (short) 70, 1, ShellShape.CROSS_PLANT, (short) 0,
            ChunkShell.FLAG_CUTOUT, GRASS_TOP, GRASS_TOP, 4, 0, 2
        ));
        candidates.add(new ChunkShell.CandidateNode(
            (short) 69, 1, ShellShape.CROSS_PLANT, (short) 0,
            ChunkShell.FLAG_CUTOUT, GRASS_TOP, GRASS_TOP, 2, 0, 1
        ));
        candidates.add(new ChunkShell.CandidateNode(
            (short) 68, 1, ShellShape.FULL_CUBE, (short) 0,
            (byte) 0, GRASS_TOP, GRASS_SIDE, 0, 0, 0
        ));
        candidates.add(new ChunkShell.CandidateNode(
            (short) 67, 1, ShellShape.FULL_CUBE, (short) 0,
            (byte) 0, DIRT_ARGB, DIRT_ARGB, 0, 0, 0
        ));

        final List<ChunkShell.CandidateNode> kept = ChunkShell.selectDeterministicLayers(candidates, 8);
        assertEquals(8, kept.size());
        assertTrue(
            kept.stream().anyMatch(n -> n.yTop() == 68),
            "Primary opaque forest floor (y=68) must be pinned and never evicted by canopy layers"
        );
    }

    @Test
    void mcaBorderForestTreeDoesNotSuppressGroundSlopeExposureAndStripsCutoutFromOpaqueBlocks() {
        // Palette: 0=air, 1=oak_leaves, 2=grass_block (opaque), 3=dirt (opaque, tests cutout strip)
        final String[] names = {
            "minecraft:air",
            "minecraft:oak_leaves",
            "minecraft:grass_block",
            "minecraft:dirt"
        };
        final SurfaceKind[] fluids = {
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN,
            SurfaceKind.UNKNOWN
        };
        // Section 0 covers y=0..15, Section 1 covers y=16..31.
        // Place canopy leaves at y=24..26 (16+ blocks above ground!) and solid ground at y=0..8
        // on border column (lx=15, lz=8). Without topOpaqueY decoupling, (26 - y) > 4 would skip
        // all border dirt at y=4..7.
        final int[] sec0 = new int[4096];
        final int[] sec1 = new int[4096];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y <= 7; y++) {
                    sec0[(y << 8) | (z << 4) | x] = 3;
                }
                sec0[(8 << 8) | (z << 4) | x] = 2;
            }
        }
        // Tall canopy over border column (15, 8) at y=24..26.
        for (int y = 24; y <= 26; y++) {
            sec1[((y - 16) << 8) | (8 << 4) | 15] = 1;
        }

        final McaColumnBaker baker = new McaColumnBaker() {
            @Override
            public Baked bake(
                final SummaryCodec.Column column, final int worldX, final int worldZ, final int cubiomesBiomeId
            ) {
                return Baked.empty();
            }

            @Override
            public ShellBlock bakeShellBlock(
                final String blockId, final SurfaceKind fluidKind, final int cubiomesBiomeId
            ) {
                return switch (blockId) {
                    case "minecraft:oak_leaves" -> new ShellBlock(
                        false, false, LEAVES_ARGB, LEAVES_ARGB, ShellShape.FULL_CUBE, (short) 0,
                        ChunkShell.FLAG_TRANSLUCENT, 0
                    );
                    case "minecraft:grass_block" -> new ShellBlock(
                        false, true, GRASS_TOP, GRASS_SIDE, ShellShape.FULL_CUBE, (short) 0,
                        (byte) 0, 0
                    );
                    case "minecraft:dirt" -> new ShellBlock(
                        false, true, DIRT_ARGB, DIRT_ARGB, ShellShape.FULL_CUBE, (short) 0,
                        // Deliberately set FLAG_CUTOUT on an opaque occluder to verify strip guard.
                        ChunkShell.FLAG_CUTOUT, 0
                    );
                    default -> ShellBlock.AIR;
                };
            }
        };

        final DecodedChunkColumn chunk = new DecodedChunkColumn(
            true, 1L, 0, new long[37], new long[0], new int[0],
            List.of(
                new DecodedChunkColumn.Section(0, names, fluids, pack4Bit(sec0), 4, new int[]{1}, new long[0], 1, new byte[0]),
                new DecodedChunkColumn.Section(1, names, fluids, pack4Bit(sec1), 4, new int[]{1}, new long[0], 1, new byte[0])
            )
        ) {
        };
        final ChunkShell shell = McaChunkShellExtractor.extractSingle(chunk, 1L, baker);
        assertNotNull(shell);

        final int borderCol = ChunkShell.colIndex(15, 8);
        int lowestGroundY = Integer.MAX_VALUE;
        for (int i = shell.columnStart(borderCol); i < shell.columnEnd(borderCol); i++) {
            final int bot = shell.nodeYBottom(i);
            if (shell.nodeTopArgb(i) == DIRT_ARGB || shell.nodeTopArgb(i) == GRASS_TOP) {
                lowestGroundY = Math.min(lowestGroundY, bot);
                assertEquals(
                    0, shell.nodeFlags(i) & ChunkShell.FLAG_CUTOUT,
                    "Opaque occluder must never retain FLAG_CUTOUT"
                );
            }
        }
        assertTrue(
            lowestGroundY <= 4,
            "Border forest column under canopy must still expose ground slope below y=8, got lowest=" + lowestGroundY
        );
    }

    @Test
    void translucentFluidsAreEmittedBeforeNonFluidIceAndGlassInSameChunk() {
        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L
        );
        // Frozen ocean column: semi-transparent ice at y=62 above water at y=61 above seafloor y=50.
        for (int lz = 0; lz < 4; lz++) {
            for (int lx = 0; lx < 4; lx++) {
                b.addSegment(lx, lz, 62, 1, ShellShape.FULL_CUBE, (short) 0,
                    ChunkShell.FLAG_TRANSLUCENT, ICE_ARGB, ICE_ARGB, 15, 0, 16);
                b.addSegment(lx, lz, 61, 1, ShellShape.FLUID_SURFACE,
                    ShellShape.fluidSurfaceMeta(14, false, 6),
                    (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                    WATER_ARGB, WATER_ARGB, 14, 0, 0);
                b.addSegment(lx, lz, 50, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    DIRT_ARGB, DIRT_ARGB, 4, 0, 0);
            }
        }
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(0, 0, b.build());
        final ChunkMeshData mesh = ChunkShellMesher.meshChunk(view, 0, 0, 0);
        assertFalse(mesh.isEmpty());
        assertTrue(mesh.translucentIndexCount() > 0);

        boolean sawNonFluidTranslucent = false;
        int fluidTriangles = 0;
        int nonFluidTranslucentTriangles = 0;
        for (int i = mesh.opaqueIndexCount(); i < mesh.indexCount(); i += 3) {
            final int attrs = mesh.vertexAttributes(mesh.index(i));
            assertTrue(MeshVertexFormat.isTranslucent(attrs));
            if (MeshVertexFormat.isFluid(attrs)) {
                assertFalse(
                    sawNonFluidTranslucent,
                    "All fluid triangles must precede ice/glass triangles so depth writes never cull water"
                );
                fluidTriangles++;
            } else {
                sawNonFluidTranslucent = true;
                nonFluidTranslucentTriangles++;
            }
        }
        assertTrue(fluidTriangles > 0, "Expected water triangles");
        assertTrue(nonFluidTranslucentTriangles > 0, "Expected ice triangles");
    }

    @Test
    void multiLayerTranslucentLayersAlwaysSortBottomToTopRegardlessOfGreedyMergeCorners() {
        final int redGlass = 0x80E04040;
        final int blueGlass = 0x804060E0;

        // Case A: Upper glass sheet covers (0..15, 0..15) at y=70 (earlier merge corner) while lower
        //         sheet covers (4..11, 4..11) at y=65.
        // Case B: Reversed footprints — lower sheet covers (0..15, 0..15) at y=65 while upper covers (4..11, 4..11) at y=70.
        // In BOTH cases, lower glass (y=65..66) must precede upper glass (y=70..71) so depth-writing
        // translucent passes blend both layers deterministically instead of depth-culling the lower sheet.
        for (final boolean upperCoversWholeChunk : new boolean[] { true, false }) {
            final ChunkShell.Builder b = new ChunkShell.Builder(
                ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L
            );
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    final boolean inInner = lx >= 4 && lx <= 11 && lz >= 4 && lz <= 11;
                    if (upperCoversWholeChunk || inInner) {
                        b.addSegment(lx, lz, 70, 1, ShellShape.FULL_CUBE, (short) 0,
                            ChunkShell.FLAG_TRANSLUCENT, redGlass, redGlass, 15, 0, 16);
                    }
                    if (!upperCoversWholeChunk || inInner) {
                        b.addSegment(lx, lz, 65, 1, ShellShape.FULL_CUBE, (short) 0,
                            ChunkShell.FLAG_TRANSLUCENT, blueGlass, blueGlass, 15, 0, 4);
                    }
                }
            }
            final CompositeColumnView view = new CompositeColumnView();
            view.putChunkShell(0, 0, b.build());
            final ChunkMeshData mesh = ChunkShellMesher.meshChunk(view, 0, 0, 0);
            assertTrue(mesh.translucentIndexCount() > 0);

            boolean sawUpperLayer = false;
            int lowerQuads = 0;
            int upperQuads = 0;
            for (int i = mesh.opaqueIndexCount(); i < mesh.indexCount(); i += 6) {
                float minY = Float.POSITIVE_INFINITY;
                for (final int k : new int[] { 0, 1, 2, 5 }) {
                    minY = Math.min(minY, mesh.originY() + mesh.vertexY(mesh.index(i + k)));
                }
                if (minY >= 69.5f) {
                    sawUpperLayer = true;
                    upperQuads++;
                } else {
                    assertFalse(
                        sawUpperLayer,
                        "Lower glass layer (y=65) must precede upper glass layer (y=70), upperCoversWholeChunk="
                            + upperCoversWholeChunk
                    );
                    lowerQuads++;
                }
            }
            assertTrue(lowerQuads > 0 && upperQuads > 0);
        }

        // Case C: Multi-layer fluids (river at y=62 + aqueduct at y=75) + >32 staggered glass tiles
        //         (exercises the heapsort branch) -> river before aqueduct, and all fluids before glass,
        //         with non-decreasing quad minY within each bucket.
        final ChunkShell.Builder c = new ChunkShell.Builder(
            ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                if (lx < 4 && lz < 4) {
                    c.addSegment(lx, lz, 75, 1, ShellShape.FLUID_SURFACE,
                        ShellShape.fluidSurfaceMeta(14, false, 1),
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                        WATER_ARGB, WATER_ARGB, 15, 0, 16);
                }
                if (lx < 8 && lz < 8) {
                    c.addSegment(lx, lz, 62, 1, ShellShape.FLUID_SURFACE,
                        ShellShape.fluidSurfaceMeta(14, false, 3),
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                        WATER_ARGB, WATER_ARGB, 14, 0, 8);
                }
                if ((lx & 1) == 0 && (lz & 1) == 0) {
                    final int glassY = 80 + ((lx + lz) & 7);
                    c.addSegment(lx, lz, glassY, 1, ShellShape.FULL_CUBE, (short) 0,
                        ChunkShell.FLAG_TRANSLUCENT, ICE_ARGB, ICE_ARGB, 15, 0, 16);
                }
            }
        }
        final CompositeColumnView viewC = new CompositeColumnView();
        viewC.putChunkShell(0, 0, c.build());
        final ChunkMeshData meshC = ChunkShellMesher.meshChunk(viewC, 0, 0, 0);
        assertTrue(meshC.translucentIndexCount() > 32 * 6, "Must exercise >32 translucent quad heapsort");

        boolean inNonFluid = false;
        float prevMinY = Float.NEGATIVE_INFINITY;
        for (int i = meshC.opaqueIndexCount(); i < meshC.indexCount(); i += 6) {
            final int attrs = meshC.vertexAttributes(meshC.index(i));
            final boolean isFluid = MeshVertexFormat.isFluid(attrs);
            if (!isFluid && !inNonFluid) {
                inNonFluid = true;
                prevMinY = Float.NEGATIVE_INFINITY;
            } else if (isFluid) {
                assertFalse(inNonFluid, "All fluid quads must precede non-fluid translucent quads");
            }
            float minY = Float.POSITIVE_INFINITY;
            for (final int k : new int[] { 0, 1, 2, 5 }) {
                minY = Math.min(minY, meshC.originY() + meshC.vertexY(meshC.index(i + k)));
            }
            assertTrue(
                minY >= prevMinY - 1e-4f,
                "Translucent quads within each bucket must be sorted bottom-to-top: " + minY + " < " + prevMinY
            );
            prevMinY = minY;
        }
    }

    // ---- Helpers ------------------------------------------------------------------------

    private static int forestHillHeight(final int wx, final int wz) {
        final double wave = Math.sin(wx * 0.24) * 3.5 + Math.cos(wz * 0.21) * 3.5;
        final int step = ((wx + wz) & 7) == 0 ? 2 : 0;
        return 68 + (int) Math.round(wave) + step;
    }

    private static long[] pack4Bit(final int[] indices4096) {
        final long[] words = new long[256];
        for (int i = 0; i < 4096; i++) {
            words[i >>> 4] |= ((long) (indices4096[i] & 0xF)) << ((i & 15) * 4);
        }
        return words;
    }

    /**
     * Exact CCW back-face-culled orthographic software rasterizer verifying that every pixel in
     * {@code [x0..x1) x [y0..y1)} is covered by at least one opaque triangle.
     */
    private static int countUncoveredCenterPixels(
        final FreeOrbitCamera camera,
        final List<ChunkMeshData> meshes,
        final int minPx,
        final int maxPx,
        final int minPy,
        final int maxPy
    ) {
        final int w = (int) camera.viewportWidth();
        final int h = (int) camera.viewportHeight();
        final boolean[] covered = new boolean[w * h];
        final FreeOrbitProjection proj = new FreeOrbitProjection(camera);

        for (final ChunkMeshData mesh : meshes) {
            if (mesh.isEmpty() || mesh.opaqueIndexCount() <= 0) {
                continue;
            }
            final float ox = mesh.originX();
            final float oy = mesh.originY();
            final float oz = mesh.originZ();
            for (int i = 0; i < mesh.opaqueIndexCount(); i += 3) {
                final int ia = mesh.index(i);
                final int ib = mesh.index(i + 1);
                final int ic = mesh.index(i + 2);
                final FreeOrbitProjection.ScreenPoint pa = proj.project(
                    ox + mesh.vertexX(ia), oy + mesh.vertexY(ia), oz + mesh.vertexZ(ia)
                );
                final FreeOrbitProjection.ScreenPoint pb = proj.project(
                    ox + mesh.vertexX(ib), oy + mesh.vertexY(ib), oz + mesh.vertexZ(ib)
                );
                final FreeOrbitProjection.ScreenPoint pc = proj.project(
                    ox + mesh.vertexX(ic), oy + mesh.vertexY(ic), oz + mesh.vertexZ(ic)
                );
                // Screen Y grows downward while OpenGL NDC Y grows upward, so CCW in NDC
                // corresponds to negative 2D signed area in top-left screen coordinates.
                final double area = edge(pa.x(), pa.y(), pb.x(), pb.y(), pc.x(), pc.y());
                if (area >= -1e-6) {
                    continue; // back-faced or degenerate
                }
                final int bx0 = Math.max(minPx, (int) Math.floor(Math.min(pa.x(), Math.min(pb.x(), pc.x()))));
                final int bx1 = Math.min(maxPx - 1, (int) Math.ceil(Math.max(pa.x(), Math.max(pb.x(), pc.x()))));
                final int by0 = Math.max(minPy, (int) Math.floor(Math.min(pa.y(), Math.min(pb.y(), pc.y()))));
                final int by1 = Math.min(maxPy - 1, (int) Math.ceil(Math.max(pa.y(), Math.max(pb.y(), pc.y()))));
                for (int py = by0; py <= by1; py++) {
                    final double sy = py + 0.5;
                    final int row = py * w;
                    for (int px = bx0; px <= bx1; px++) {
                        if (covered[row + px]) {
                            continue;
                        }
                        final double sx = px + 0.5;
                        final double e0 = edge(pa.x(), pa.y(), pb.x(), pb.y(), sx, sy);
                        final double e1 = edge(pb.x(), pb.y(), pc.x(), pc.y(), sx, sy);
                        final double e2 = edge(pc.x(), pc.y(), pa.x(), pa.y(), sx, sy);
                        if (e0 <= 1e-5 && e1 <= 1e-5 && e2 <= 1e-5) {
                            covered[row + px] = true;
                        }
                    }
                }
            }
        }

        int uncovered = 0;
        for (int py = minPy; py < maxPy; py++) {
            final int row = py * w;
            for (int px = minPx; px < maxPx; px++) {
                if (!covered[row + px]) {
                    uncovered++;
                }
            }
        }
        return uncovered;
    }

    private static double edge(
        final double ax, final double ay,
        final double bx, final double by,
        final double cx, final double cy
    ) {
        return (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
    }
}
