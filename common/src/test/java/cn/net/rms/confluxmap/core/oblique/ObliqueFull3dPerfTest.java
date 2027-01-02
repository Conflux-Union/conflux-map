package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshCache;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshData;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher;
import cn.net.rms.confluxmap.core.oblique.mesh.MeshVertexFormat;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies correctness and throughput of the Full-3D streaming and meshing optimizations:
 * bulk primitive K=1 grid sampling, coarse macro-tile meshing (LOD 1..4), cross-LOD fallback
 * deduplication, macro-tile invalidation, and parallel async streaming throughput.
 */
final class ObliqueFull3dPerfTest {
    private static final long EPOCH = 42L;
    private static final int GRASS_BASE = 0xFF70A842;
    private static final int GRASS_TINT = 0xFF88C050;
    private static final int WATER_BASE = 0xFF3F76E4;
    private static final int SAND_BASE = 0xFFD9CE9A;
    private static final int LEAF_BASE = 0xFF3A7D28;
    private static final int ICE_BASE = 0xFF9AC8F5;

    private static MapWorld newWorld() {
        return new MapWorld(new SessionGuard.Session(1L, new WorldIdentity("local", "test-world"), DimensionId.OVERWORLD));
    }

    private static ChunkSnapshot syntheticSnapshot(final int chunkX, final int chunkZ) {
        final short[] surfaceY = new short[ChunkSnapshot.COLUMNS];
        final String[] biomeId = new String[ChunkSnapshot.COLUMNS];
        final byte[] fluidDepth = new byte[ChunkSnapshot.COLUMNS];
        final int[] baseArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] xaeroBaseArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] tintArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] overlayArgb = new int[ChunkSnapshot.COLUMNS];
        final int[] xaeroOverlayArgb = new int[ChunkSnapshot.COLUMNS];
        final byte[] kind = new byte[ChunkSnapshot.COLUMNS];
        final byte[] light = new byte[ChunkSnapshot.COLUMNS];
        Arrays.fill(biomeId, "minecraft:plains");
        for (int lz = 0; lz < 16; lz++) {
            final int wz = chunkZ * 16 + lz;
            for (int lx = 0; lx < 16; lx++) {
                final int wx = chunkX * 16 + lx;
                final int idx = lz * 16 + lx;
                final int h = 60 + ((wx * 5 + wz * 3) & 15);
                if (((wx + wz) & 31) < 6) {
                    surfaceY[idx] = 62;
                    kind[idx] = (byte) SurfaceKind.WATER.ordinal();
                    fluidDepth[idx] = 6;
                    baseArgb[idx] = WATER_BASE;
                    xaeroBaseArgb[idx] = WATER_BASE;
                    tintArgb[idx] = 0xFFFFFFFF;
                    overlayArgb[idx] = SAND_BASE;
                    xaeroOverlayArgb[idx] = SAND_BASE;
                    light[idx] = 0;
                } else if (((wx - wz) & 63) == 0) {
                    surfaceY[idx] = (short) h;
                    kind[idx] = (byte) SurfaceKind.ICE.ordinal();
                    fluidDepth[idx] = 4;
                    baseArgb[idx] = ICE_BASE;
                    xaeroBaseArgb[idx] = ICE_BASE;
                    tintArgb[idx] = 0xFFFFFFFF;
                    overlayArgb[idx] = SAND_BASE;
                    xaeroOverlayArgb[idx] = SAND_BASE;
                    light[idx] = 2;
                } else if (((wx * 3 ^ wz * 7) & 15) == 0) {
                    surfaceY[idx] = (short) (h + 4);
                    kind[idx] = (byte) SurfaceKind.FOLIAGE.ordinal();
                    baseArgb[idx] = LEAF_BASE;
                    xaeroBaseArgb[idx] = LEAF_BASE;
                    tintArgb[idx] = 0xFFFFFFFF;
                    overlayArgb[idx] = 0;
                    xaeroOverlayArgb[idx] = 0;
                    light[idx] = 0;
                } else {
                    surfaceY[idx] = (short) h;
                    kind[idx] = (byte) SurfaceKind.LAND.ordinal();
                    baseArgb[idx] = GRASS_BASE;
                    xaeroBaseArgb[idx] = GRASS_BASE;
                    tintArgb[idx] = GRASS_TINT;
                    overlayArgb[idx] = 0;
                    xaeroOverlayArgb[idx] = 0;
                    light[idx] = (byte) ((wx + wz) & 7);
                }
            }
        }
        return new ChunkSnapshot(
            chunkX, chunkZ, 1L, 1L,
            surfaceY, biomeId, fluidDepth,
            baseArgb, xaeroBaseArgb, tintArgb, overlayArgb, xaeroOverlayArgb,
            kind, light
        );
    }

    private static ChunkShell syntheticShell(final int chunkX, final int chunkZ) {
        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            final int wz = chunkZ * 16 + lz;
            for (int lx = 0; lx < 16; lx++) {
                final int wx = chunkX * 16 + lx;
                final int y = 62 + (((wx * 3 + wz * 5) & 7) - 3);
                if (y < 62) {
                    b.addSegment(
                        lx, lz, 62, 1, ShellShape.FLUID_SURFACE,
                        ShellShape.fluidSurfaceMeta(14, false, 4),
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                        0xA83F76E4, 0xA83F76E4, 15, 0, 16
                    );
                    b.addSegment(
                        lx, lz, y, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        SAND_BASE, 0xFFB8AE7A, 12, 0, 0
                    );
                } else {
                    b.addSegment(
                        lx, lz, y, 3, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        GRASS_BASE, 0xFF866043, 15, (wx + wz) & 7, 16
                    );
                }
            }
        }
        return b.build();
    }

    private static CompositeColumnView.PredictedSource syntheticPredicted() {
        return new CompositeColumnView.PredictedSource() {
            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                final int h = 64 + ((wx + wz) & 7);
                return new CompositeColumnView.K1Column(
                    true, false, (short) h, 0xFF669944, 0xFF775533, false, 0, h, 0xFF669944, 0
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
        };
    }

    @Test
    void bulkSampleK1GridMatchesSinglePointSampleAcrossNegativeRegionBorders() {
        final MapWorld world = newWorld();
        final ColumnStore store = world.store(MapLayer.SURFACE);
        // Populate chunks straddling all 4 regions around world origin (0, 0).
        for (int cz = -2; cz <= 1; cz++) {
            for (int cx = -2; cx <= 1; cx++) {
                if (cx == 1 && cz == 1) {
                    continue; // leave (1, 1) unexplored to exercise predicted fallback
                }
                if (cx == -2 && cz == 1) {
                    store.ensureRegionForDiskShells(-1, 0)
                        .putChunkShell(14, 1, syntheticShell(cx, cz), null);
                    continue;
                }
                world.put(MapLayer.SURFACE, syntheticSnapshot(cx, cz), SampleSource.REAL_LIVE);
            }
        }

        final WorldCompositeColumnView view = new WorldCompositeColumnView(
            store, MapLayer.Type.SURFACE, null, MapColorStyle.CONFLUX,
            syntheticPredicted(), false, -64, 320
        );
        final ObliqueColumnSource.K1GridBuffer buf = new ObliqueColumnSource.K1GridBuffer(18 * 18);

        for (final int step : new int[] { 1, 2, 4, 8, 16 }) {
            final int startWx = -17;
            final int startWz = -17;
            view.sampleK1Grid(startWx, startWz, step, 18, 18, 0, buf);
            int slot = 0;
            for (int gz = 0; gz < 18; gz++) {
                final int wz = startWz + gz * step;
                for (int gx = 0; gx < 18; gx++, slot++) {
                    final int wx = startWx + gx * step;
                    final CompositeColumnView.K1Column ref = view.sampleK1(wx, wz, 0);
                    final byte f = buf.flags[slot];
                    assertEquals(ref.valid(), (f & ObliqueColumnSource.K1GridBuffer.FLAG_VALID) != 0,
                        "valid mismatch at (" + wx + "," + wz + ") step=" + step);
                    assertEquals(ref.voidColumn(), (f & ObliqueColumnSource.K1GridBuffer.FLAG_VOID) != 0);
                    if (!ref.valid() || ref.voidColumn()) {
                        continue;
                    }
                    assertEquals(ref.water(), (f & ObliqueColumnSource.K1GridBuffer.FLAG_WATER) != 0);
                    assertEquals(ref.surfaceY(), buf.surfaceY[slot]);
                    assertEquals(ref.floorY(), buf.floorY[slot]);
                    assertEquals(ref.topArgb(), buf.topArgb[slot]);
                    assertEquals(ref.sideArgb(), buf.sideArgb[slot]);
                    assertEquals(ref.floorArgb(), buf.floorArgb[slot]);
                    assertEquals(ref.blockLight(), buf.blockLight[slot] & 0xF);
                }
            }
        }
    }

    @Test
    void coarseMacroTileMeshesAreValidAndReduceVisibleMeshCountUpTo256x() {
        final MapWorld world = newWorld();
        final ColumnStore store = world.store(MapLayer.SURFACE);
        // Populate an entire 16x16-chunk region (256 chunks = 256x256 blocks).
        for (int cz = 0; cz < 16; cz++) {
            for (int cx = 0; cx < 16; cx++) {
                world.put(MapLayer.SURFACE, syntheticSnapshot(cx, cz), SampleSource.REAL_LIVE);
            }
        }
        final WorldCompositeColumnView view = new WorldCompositeColumnView(
            store, MapLayer.Type.SURFACE, null, MapColorStyle.CONFLUX,
            null, false, -64, 320
        );

        // Verify each coarse LOD macro-tile builds cleanly without touching shells.
        final ObliqueColumnSource noShellView = new NoShellWrapper(view);
        for (int lod = 1; lod <= ChunkShellMesher.MAX_LOD; lod++) {
            final ChunkMeshData macro = ChunkShellMesher.meshCoarseMacro(noShellView, 0, 0, lod);
            assertFalse(macro.isEmpty(), "Macro mesh at LOD " + lod + " must be non-empty");
            assertEquals(lod, macro.lod());
            assertEquals(16 << lod, macro.spanBlocks());
            assertTrue(macro.shortIndices(), "16x16 coarse macro-tile must fit in uint16 indices");
            assertTrue(macro.solidOpaqueIndexCount() > 0);
            assertTrue(macro.translucentIndexCount() > 0, "Water cells must remain translucent");
            assertEquals(0, macro.cutoutIndexCount());
            assertValidWindingAndBounds(macro);
        }

        // Camera viewing the whole region (0..256, 0..256) from above.
        final FreeOrbitProjection regionProj = new FreeOrbitProjection(
            FreeOrbitCamera.of(128.0, 64.0, 128.0, 0.0, 89.0, 512.0, 512.0, 0.6)
        );
        final int[] expectedCounts = { 256, 64, 16, 4, 1 };
        for (int lod = 0; lod <= 4; lod++) {
            final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, new ChunkMeshCache(), 512);
            final List<ObliqueMeshFeed.MeshEntry> entries = new ArrayList<>();
            feed.collectVisible(
                DimensionId.OVERWORLD, MapLayer.Type.SURFACE, regionProj, lod, -64, 320, EPOCH,
                entries::add
            );
            assertEquals(expectedCounts[lod], entries.size(),
                "LOD " + lod + " must emit " + expectedCounts[lod] + " meshes for one 16x16 region");
            for (final ObliqueMeshFeed.MeshEntry entry : entries) {
                assertEquals(16 << lod, entry.data().spanBlocks());
            }
        }
    }

    @Test
    void macroTileCrossLodFallbackDeduplicatesAndInvalidatesCleanly() {
        final MapWorld world = newWorld();
        final ColumnStore store = world.store(MapLayer.SURFACE);
        for (int cz = 0; cz < 4; cz++) {
            for (int cx = 0; cx < 4; cx++) {
                world.put(MapLayer.SURFACE, syntheticSnapshot(cx, cz), SampleSource.REAL_LIVE);
            }
        }
        final WorldCompositeColumnView view = new WorldCompositeColumnView(
            store, MapLayer.Type.SURFACE, null, MapColorStyle.CONFLUX,
            null, false, -64, 320
        );
        final ChunkMeshCache cache = new ChunkMeshCache();
        final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(view, cache, 32);
        final FreeOrbitProjection proj = new FreeOrbitProjection(
            FreeOrbitCamera.of(32.0, 64.0, 32.0, 0.0, 89.0, 128.0, 128.0, 0.6)
        );

        // Prime LOD 2: 1 macro-tile covers all 4x4 = 16 chunks.
        final List<ObliqueMeshFeed.MeshEntry> lod2 = new ArrayList<>();
        feed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 2, -64, 320, EPOCH, lod2::add
        );
        assertEquals(1, lod2.size());
        assertEquals(64, lod2.get(0).data().spanBlocks());

        // Zoom to LOD 0 with sync budget = 0: the 16 missing LOD-0 chunks must share the single
        // cached LOD-2 macro-tile fallback emitted EXACTLY ONCE (no 16x overdraw!).
        feed.setMaxBuildsPerFrame(0);
        final List<ObliqueMeshFeed.MeshEntry> fallback = new ArrayList<>();
        feed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, -64, 320, EPOCH, fallback::add
        );
        assertEquals(1, fallback.size(), "Coarser macro-tile fallback must be deduplicated");
        assertEquals(2, fallback.get(0).key().lod());

        // Build 1 of 16 LOD-0 chunks -> overlapping LOD-2 macro-tile is held atomically until all
        // 16 visible children finish (zero Z-overlap and zero 15-chunk blank pop-out).
        feed.setMaxBuildsPerFrame(1);
        final List<ObliqueMeshFeed.MeshEntry> partial = new ArrayList<>();
        feed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, -64, 320, EPOCH, partial::add
        );
        assertEquals(1, partial.size());
        assertEquals(2, partial.get(0).key().lod());

        // Once the remaining 15 LOD-0 chunks build, the macro-tile swaps atomically to all 16 LOD-0 chunks.
        feed.setMaxBuildsPerFrame(32);
        final List<ObliqueMeshFeed.MeshEntry> complete = new ArrayList<>();
        feed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, -64, 320, EPOCH, complete::add
        );
        assertEquals(16, complete.size());
        assertEquals(0, complete.get(0).key().lod());

        // Chunk invalidation must also invalidate the containing LOD-2 macro-tile.
        feed.setMaxBuildsPerFrame(32);
        feed.invalidateChunks(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE,
            List.of(ChunkDelta.fullColumn(2, 2)), false
        );
        final List<ObliqueMeshFeed.MeshEntry> rebuilt = new ArrayList<>();
        feed.collectVisible(
            DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 2, -64, 320, EPOCH, rebuilt::add
        );
        assertEquals(1, rebuilt.size());
        assertTrue(rebuilt.get(0).revision() > lod2.get(0).revision(),
            "Invalidating a chunk must rebuild its containing coarse macro-tile");
    }

    @Test
    void parallelExecutorsScaleAndStreamFullRegionRapidly() throws Exception {
        final MapExecutors executors = new MapExecutors(8);
        try {
            assertEquals(8, executors.obliqueMeshThreads(),
                "obliqueMesh pool should scale beyond the old 4-thread cap when CPU headroom allows");

            final MapWorld world = newWorld();
            final ColumnStore store = world.store(MapLayer.SURFACE);
            for (int cz = 0; cz < 16; cz++) {
                for (int cx = 0; cx < 16; cx++) {
                    world.put(MapLayer.SURFACE, syntheticSnapshot(cx, cz), SampleSource.REAL_LIVE);
                    store.ensureRegionForDiskShells(0, 0)
                        .putChunkShell(cx, cz, syntheticShell(cx, cz), null);
                }
            }
            final WorldCompositeColumnView view = new WorldCompositeColumnView(
                store, MapLayer.Type.SURFACE, null, MapColorStyle.CONFLUX,
                null, false, -64, 320
            );

            // Warm up JIT briefly before measuring.
            for (int i = 0; i < 16; i++) {
                ChunkShellMesher.meshDetail(view, i & 15, i >> 4);
                ChunkShellMesher.meshCoarseMacro(view, 0, 0, 4);
            }

            final long t0 = System.nanoTime();
            final ObliqueM2MeshFeed feed = new ObliqueM2MeshFeed(
                view, new ChunkMeshCache(), 0, executors.obliqueMesh(), executors.obliqueMeshThreads()
            );
            final FreeOrbitProjection proj = new FreeOrbitProjection(
                FreeOrbitCamera.of(128.0, 64.0, 128.0, 0.0, 89.0, 512.0, 512.0, 0.6)
            );
            final List<ObliqueMeshFeed.MeshEntry> collected = new ArrayList<>();
            final long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                collected.clear();
                feed.collectVisible(
                    DimensionId.OVERWORLD, MapLayer.Type.SURFACE, proj, 0, -64, 320, EPOCH,
                    collected::add
                );
                if (collected.size() == 256) {
                    break;
                }
                Thread.sleep(2L);
            }
            final long lod0Ms = (System.nanoTime() - t0) / 1_000_000L;
            assertEquals(256, collected.size(), "All 256 LOD-0 shell chunks must stream cleanly");

            final Set<Long> uniqueOrigins = new HashSet<>();
            for (final ObliqueMeshFeed.MeshEntry e : collected) {
                uniqueOrigins.add((((long) e.data().originX()) << 32) ^ (e.data().originZ() & 0xFFFFFFFFL));
            }
            assertEquals(256, uniqueOrigins.size());

            // Benchmark LOD 4 macro-tile vs 256 per-chunk LOD 4 builds.
            final long tChunkStart = System.nanoTime();
            for (int cz = 0; cz < 16; cz++) {
                for (int cx = 0; cx < 16; cx++) {
                    ChunkShellMesher.meshCoarse(view, cx, cz, 4);
                }
            }
            final long perChunkLod4Nanos = System.nanoTime() - tChunkStart;

            final long tMacroStart = System.nanoTime();
            final ChunkMeshData macroLod4 = ChunkShellMesher.meshCoarseMacro(view, 0, 0, 4);
            final long macroLod4Nanos = System.nanoTime() - tMacroStart;
            assertFalse(macroLod4.isEmpty());
            assertTrue(macroLod4Nanos < perChunkLod4Nanos,
                "1 LOD-4 macro-tile must be strictly faster than 256 separate LOD-4 chunks ("
                    + macroLod4Nanos + "ns vs " + perChunkLod4Nanos + "ns)");

            System.out.println("[f8-perf] 256 LOD-0 shell chunks streamed async in " + lod0Ms
                + " ms; LOD-4 region: macro=" + (macroLod4Nanos / 1000) + "us vs per-chunk="
                + (perChunkLod4Nanos / 1000) + "us (speedup="
                + String.format(java.util.Locale.ROOT, "%.1fx", perChunkLod4Nanos / (double) Math.max(1L, macroLod4Nanos))
                + ")");
        } finally {
            executors.shutdown(2_000L);
        }
    }

    private static void assertValidWindingAndBounds(final ChunkMeshData mesh) {
        final int[] idx = mesh.copyIndices();
        assertTrue(idx.length % 6 == 0);
        for (int i = 0; i < idx.length; i += 3) {
            final int a = idx[i];
            final int b = idx[i + 1];
            final int c = idx[i + 2];
            final float e1x = mesh.vertexX(b) - mesh.vertexX(a);
            final float e1y = mesh.vertexY(b) - mesh.vertexY(a);
            final float e1z = mesh.vertexZ(b) - mesh.vertexZ(a);
            final float e2x = mesh.vertexX(c) - mesh.vertexX(a);
            final float e2y = mesh.vertexY(c) - mesh.vertexY(a);
            final float e2z = mesh.vertexZ(c) - mesh.vertexZ(a);
            final float nx = e1y * e2z - e1z * e2y;
            final float ny = e1z * e2x - e1x * e2z;
            final float nz = e1x * e2y - e1y * e2x;
            final float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            assertTrue(len > 1e-6f);
            final int dir = MeshVertexFormat.faceDir(mesh.vertexAttributes(a));
            final float dot = (nx * MeshVertexFormat.normalX(dir)
                + ny * MeshVertexFormat.normalY(dir)
                + nz * MeshVertexFormat.normalZ(dir)) / len;
            assertTrue(dot > 0.9f, "Triangle winding must match normal");
        }
    }

    private static final class NoShellWrapper implements ObliqueColumnSource {
        private final ObliqueColumnSource delegate;

        NoShellWrapper(final ObliqueColumnSource delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean regionYBounds(final int rx, final int rz, final int[] out) {
            return delegate.regionYBounds(rx, rz, out);
        }

        @Override
        public boolean chunkYBounds(final int cx, final int cz, final int[] out) {
            return delegate.chunkYBounds(cx, cz, out);
        }

        @Override
        public ChunkShell getShell(final int cx, final int cz) {
            throw new AssertionError("Coarse macro meshing must never access Frame 2 shells");
        }

        @Override
        public boolean isChunkExplored(final int cx, final int cz) {
            return delegate.isChunkExplored(cx, cz);
        }

        @Override
        public CompositeColumnView.K1Column sampleK1(final int wx, final int wz) {
            return delegate.sampleK1(wx, wz);
        }

        @Override
        public CompositeColumnView.K1Column sampleK1(final int wx, final int wz, final int lod) {
            return delegate.sampleK1(wx, wz, lod);
        }

        @Override
        public void sampleK1Grid(
            final int startWx, final int startWz, final int step,
            final int gridW, final int gridH, final int sampleLod, final K1GridBuffer out
        ) {
            delegate.sampleK1Grid(startWx, startWz, step, gridW, gridH, sampleLod, out);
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
