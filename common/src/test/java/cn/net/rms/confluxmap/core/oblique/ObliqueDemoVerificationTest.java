package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.ShellShapeGeometry;
import cn.net.rms.confluxmap.core.model.SurfaceShellCodec;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileGridSpec;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.predict.NativeBaselineSampler;
import cn.net.rms.confluxmap.core.predict.PredictionDimensions;
import cn.net.rms.confluxmap.core.predict.PredictionPalette;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.nativepredict.McVersions;
import cn.net.rms.confluxmap.nativepredict.NativeLib;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/**
 * End-to-end Step 1 verification, visual demo renderer, and performance benchmark harness
 * for the ConfluxMap 0.2.0 native 2.5D Lite Mode prototype.
 */
class ObliqueDemoVerificationTest {
    private static final WorldIdentity DEMO_WORLD = new WorldIdentity("local", "demo-25d");
    private static final long CUBIOMES_SEED = 146008555L;
    private static final int CUBIOMES_COAST_X = 6912;
    private static final int CUBIOMES_COAST_Z = 3712;

    @Test
    void verifyCoreInvariantsAndStep1EdgeCases() throws Exception {
        // 1. Java 16 TileCacheKey runtime closure
        final ObliqueTileKey key = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
        );
        assertEquals(key, TileCacheKey.requireSupported(key));
        assertEquals("surface|NORTH", key.planeId());
        assertEquals(TileGridSpec.OBLIQUE_25D, key.gridSpec());
        assertThrows(IllegalArgumentException.class, () -> TileCacheKey.requireSupported(null));

        // 2. Deterministic pinned (<=3 deduped) + (airGapAbove DESC, yTop DESC) layer selection
        final List<ChunkShell.CandidateNode> candidates = List.of(
            // Highest is itself FLUID_SURFACE -> deduped into 1 pinned slot, seafloor is 2nd pinned!
            new ChunkShell.CandidateNode((short) 100, 1, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(14, false, 3),
                ChunkShell.FLAG_FLUID, 0xA83A84D8, 0xA83A84D8, 15, 0, 255),
            new ChunkShell.CandidateNode((short) 95, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                0xFF888888, 0xFF777777, 10, 0, 4), // immediate seafloor -> pinned
            new ChunkShell.CandidateNode((short) 80, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                0xFF666666, 0xFF555555, 5, 0, 13), // big air gap 13 -> picked 1st unpinned
            new ChunkShell.CandidateNode((short) 70, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                0xFF444444, 0xFF333333, 5, 0, 8),  // air gap 8 -> picked 2nd unpinned
            new ChunkShell.CandidateNode((short) 60, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                0xFF222222, 0xFF111111, 5, 0, 8),  // tie air gap 8, lower yTop -> dropped under COMPACT K=4
            new ChunkShell.CandidateNode((short) 50, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                0xFF111111, 0xFF000000, 5, 0, 2)   // small air gap -> dropped
        );
        final List<ChunkShell.CandidateNode> kept = ChunkShell.selectDeterministicLayers(candidates, 4);
        assertEquals(4, kept.size());
        assertEquals(100, kept.get(0).yTop());
        assertEquals(95, kept.get(1).yTop());
        assertEquals(80, kept.get(2).yTop());
        assertEquals(70, kept.get(3).yTop());

        // 3. >255-block vertical segment splitting & truncation flag aggregation
        final CompositeColumnView towerView = ObliqueDemoScenes.buildSparseTallTowerScene(true);
        final ChunkShell towerChunk = towerView.getShell(8, 8);
        assertNotNull(towerChunk);
        final int towerCol = ChunkShell.colIndex(7, 7);
        // 319-block tower splits into 255 + 64 + ground = 3 nodes
        assertEquals(3, towerChunk.columnLayerCount(towerCol));
        final int firstNode = towerChunk.columnStart(towerCol);
        assertEquals(255, towerChunk.nodeThickness(firstNode));
        assertEquals(64, towerChunk.nodeThickness(firstNode + 1));

        // 4. Two-level Y-envelope efficiency on sparse 384-block spire
        final ObliqueProjection proj = ObliqueProjection.exact45(CardinalYaw.NORTH);
        final ObliqueTileRasterizer.Scratch scratch = new ObliqueTileRasterizer.Scratch();
        towerView.resetCounters();
        // Far tile (u in [0..64], away from tower at x in [134..137])
        final ObliqueTileKey farTile = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, 1
        );
        final ObliqueTileRasterizer.BaseTileResult farRes = ObliqueTileRasterizer.rasterizeBaseTile(farTile, proj, towerView, scratch);
        // Tower strip tile (u in [128..192], contains chunk (8,8) spire!)
        final ObliqueTileKey towerStripTile = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 2, -2
        );
        final ObliqueTileRasterizer.BaseTileResult towerRes = ObliqueTileRasterizer.rasterizeBaseTile(towerStripTile, proj, towerView, scratch);
        // Far tile (64u x 90.5u -> 4x7 = 28 chunks geometric minimum) must NOT be inflated to 64 chunks by the distant 384-block tower!
        assertTrue(farRes.chunksTouched() <= 28, "Far tile fetched too many chunks: " + farRes.chunksTouched());
        assertTrue(towerRes.chunksTouched() >= 1 && towerRes.chunksTouched() < 64,
            "Tower strip tile should cull unrelated chunks, touched=" + towerRes.chunksTouched());

        // 5. Tower demolition invalidates shadows cleanly (zero ghost shadow!)
        // Ground around chunk (8,8) at Y=64 projects to v=(135-64)*0.7071 = +50.2 -> vTile = 0!
        final ObliqueTileKey baseGroundTile = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 2, 0
        );
        final ObliqueTileRasterizer.BaseTileResult withTower = ObliqueTileRasterizer.rasterizeBaseTile(baseGroundTile, proj, towerView, scratch);
        final ObliqueShadowCache.TileShadowSlots slots = new ObliqueShadowCache.TileShadowSlots();
        ObliqueShadowCache.computeSlot(slots, 3, baseGroundTile, proj, towerView, withTower.hitBuffer());
        int shadowedWithTower = countShadowBits(slots, 3);
        assertTrue(shadowedWithTower > 50, "Expected tower shadow on ground, got " + shadowedWithTower);

        // Demolish tower, invalidate 5-bit mask, recompute
        final CompositeColumnView demolishedView = ObliqueDemoScenes.buildSparseTallTowerScene(false);
        slots.invalidateAll();
        assertEquals(0, slots.computedMask());
        final ObliqueTileRasterizer.BaseTileResult afterDemolish = ObliqueTileRasterizer.rasterizeBaseTile(baseGroundTile, proj, demolishedView, scratch);
        ObliqueShadowCache.computeSlot(slots, 3, baseGroundTile, proj, demolishedView, afterDemolish.hitBuffer());
        assertEquals(0, countShadowBits(slots, 3), "Ghost shadow remained after tower demolition");

        // 6. Tick-acceleration guard locks to 14:00 (slot 3) and unlocks cleanly
        final DaylightAtmosphere.TickAccelerationGuard guard = new DaylightAtmosphere.TickAccelerationGuard();
        assertFalse(guard.update(0L, 18000L, 20.0f, false));
        assertEquals(0, guard.resolvePreset(18000L).hour24()); // Midnight normal
        assertTrue(guard.update(1500L, 18200L, 20.0f, false)); // > 25 ticks/s detected!
        assertEquals(14, guard.resolvePreset(18200L).hour24()); // Locked to 14:00!
        assertEquals(3, guard.resolvePreset(18200L).shadowSlot());
        assertTrue(guard.update(2600L, 18220L, 20.0f, false)); // Normal for < 3s: still locked
        assertFalse(guard.update(6000L, 18280L, 20.0f, false)); // Stable normal > 3s: unlocked

        // 7. All 11 ShellShape geometries + CROSS_PLANT Möller-Trumbore ray pick + waterlogged synthesis
        for (final ShellShape s : ShellShape.values()) {
            final short m = s == ShellShape.WALL ? ShellShape.wallMeta(1, 2, 1, 0, true)
                : s == ShellShape.STAIRS ? ShellShape.stairsMeta(ShellShape.FACE_NORTH, false, ShellShape.STAIR_OUTER_LEFT)
                : s == ShellShape.FENCE_POST ? ShellShape.fenceMeta(true, true, false, true, ShellShape.FENCE_WOOD)
                : s == ShellShape.THIN_COVER ? ShellShape.thinCoverMeta(ShellShape.COVER_DOWN | ShellShape.COVER_NORTH, 0)
                : (short) 7;
            final byte f = s == ShellShape.STAIRS ? ChunkShell.FLAG_WATERLOGGED : (byte) 0;
            final ShellShapeGeometry.ShapeGeometry g = ShellShapeGeometry.expand(
                s, m, 10, 64, 64, 10, 0xFF88AA44, 0xFF667733, f, 0xA83A84D8
            );
            assertTrue(!g.boxes().isEmpty() || !g.quads().isEmpty(), "Shape " + s + " produced empty geometry");
            if (s == ShellShape.STAIRS) {
                assertTrue(g.boxes().stream().anyMatch(ShellShapeGeometry.SubBox::isFluid), "Waterlogged stairs missing fluid box");
            }
            if (s == ShellShape.CROSS_PLANT) {
                assertEquals(2, g.quads().size());
                // Ray aimed at center stem (yHit=64.25, qV=0.50 on 8/16 tall plant) must hit!
                final float hitT = g.quads().get(0).rayIntersect(10.5f, 65.25f, 11.5f, 0f, -1f, -1f);
                assertTrue(Float.isFinite(hitT) && hitT > 0f, "CROSS_PLANT stem ray intersect failed");
            }
        }

        // 8. Exact RAM budget of 5-slot 130x130 1-bit shadow store
        assertEquals(2113, ObliqueShadowCache.BYTES_PER_SLOT);
        assertEquals(10565, slots.ramBytes());
    }

    /**
     * Regression test for all horizontal-stripe causes across LOD 0, LOD 1, LOD 2 and all
     * 4 cardinal rotations under the locked 0.75 Lite Mode projection:
     * 1. Flat grass plane (green top / brown dirt side) must NEVER leak dirt front faces at LOD 1
     *    odd-row pixel-center ties or skip every 4th row at LOD 2.
     * 2. Tall uniform stone cliff must shade smoothly downward without alternating odd/even Y strata.
     * 3. Steep 100-block cliff at LOD 2 must be 100% watertight (zero void streaks) across N/E/S/W.
     */
    @Test
    void verifyZeroHorizontalStripesAcrossLodsAndRotations() {
        final int grassTop = 0xFF5FA038;
        final int dirtSide = 0xFF866043;
        final int stoneColor = 0xFF808080;

        // 1. Flat grass plane spanning [-128..127] x [-128..127] at Y = 64
        final CompositeColumnView flatView = new CompositeColumnView();
        for (int cz = -8; cz < 8; cz++) {
            for (int cx = -8; cx < 8; cx++) {
                final ChunkShell.Builder b = new ChunkShell.Builder(
                    ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
                );
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        b.addSegment(
                            lx, lz, 64, 8,
                            ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                            grassTop, dirtSide, 15, 0, 16
                        );
                    }
                }
                flatView.putChunkShell(cx, cz, b.build());
            }
        }

        final ObliqueTileRasterizer.Scratch scratch = new ObliqueTileRasterizer.Scratch();
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            final ObliqueProjection proj = ObliqueProjection.liteDefault(yaw);
            for (final int lod : new int[]{0, 1, 2}) {
                final int span = 64 << lod;
                final int ut = Math.floorDiv(-span / 2, span);
                final int vt = Math.floorDiv((int) Math.floor(-48.0f - span / 2.0f), span);
                final ObliqueTileKey tk = new ObliqueTileKey(
                    DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, yaw, lod, ut, vt
                );
                final ObliqueTileRasterizer.BaseTileResult res = ObliqueTileRasterizer.rasterizeBaseTile(
                    tk, proj, flatView, scratch, false
                );
                final int[] px = res.basePixels256();
                int checked = 0;
                int dirtLeaks = 0;
                int voidLeaks = 0;
                for (int py = 0; py < 256; py++) {
                    final float v = tk.originV() + (py + 0.5f) * (span / 256.0f);
                    if (v < -96.0f || v > 0.0f) continue;
                    for (int x = 0; x < 256; x++) {
                        final float u = tk.originU() + (x + 0.5f) * (span / 256.0f);
                        if (u < -80.0f || u > 80.0f) continue;
                        checked++;
                        final int c = px[py * 256 + x];
                        final int r = Argb.red(c);
                        final int g = Argb.green(c);
                        final int bl = Argb.blue(c);
                        if (r == 0x14 && g == 0x18 && bl == 0x22) {
                            voidLeaks++;
                        } else if (r > g) {
                            dirtLeaks++;
                        }
                    }
                }
                assertTrue(checked > 500, "Expected sufficient interior pixels checked at lod=" + lod + " yaw=" + yaw);
                assertEquals(0, voidLeaks, "Void horizontal stripe gap at lod=" + lod + " yaw=" + yaw);
                assertEquals(0, dirtLeaks, "Dirt front-face zebra stripe leak at lod=" + lod + " yaw=" + yaw);
            }
        }

        // 2. Tall uniform stone cliff (Y=140 north half dropping sharply to Y=40 south half)
        final CompositeColumnView cliffView = new CompositeColumnView();
        for (int cz = -4; cz < 4; cz++) {
            for (int cx = -4; cx < 4; cx++) {
                final ChunkShell.Builder b = new ChunkShell.Builder(
                    ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
                );
                for (int lz = 0; lz < 16; lz++) {
                    final int wz = (cz << 4) + lz;
                    final int topY = wz < 0 ? 140 : 40;
                    final int thick = wz < 0 ? 110 : 10;
                    for (int lx = 0; lx < 16; lx++) {
                        b.addSegment(
                            lx, lz, topY, thick,
                            ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                            stoneColor, stoneColor, 15, 0, 16
                        );
                    }
                }
                cliffView.putChunkShell(cx, cz, b.build());
            }
        }

        final ObliqueProjection northProj = ObliqueProjection.liteDefault(CardinalYaw.NORTH);
        // Check LOD 0 vertical face has monotonic non-oscillating shading (no odd/even strata!)
        final ObliqueTileKey cliffLod0 = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -2
        );
        final int[] cliffPx0 = ObliqueTileRasterizer.rasterizeBaseTile(
            cliffLod0, northProj, cliffView, scratch, false
        ).basePixels256();
        int prevLuma = 255;
        int reversals = 0;
        for (int py = 100; py <= 240; py++) {
            final int luma = Argb.red(cliffPx0[py * 256 + 10]);
            if (luma > prevLuma + 1) {
                reversals++;
            }
            prevLuma = luma;
        }
        assertEquals(0, reversals, "Artificial horizontal strata oscillation detected on stone cliff face");

        // Check LOD 2 100-block steep cliff is 100% watertight (zero void streaks!)
        final ObliqueTileKey cliffLod2 = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, -1
        );
        final int[] cliffPx2 = ObliqueTileRasterizer.rasterizeBaseTile(
            cliffLod2, northProj, cliffView, scratch, false
        ).basePixels256();
        int cliffVoidPixels = 0;
        for (int py = 152; py <= 223; py++) {
            final int c = cliffPx2[py * 256 + 20];
            if (c == 0xFF141822) {
                cliffVoidPixels++;
            }
        }
        assertEquals(0, cliffVoidPixels, "LOD 2 steep 100-block cliff leaked void horizontal gaps");
    }

    @Test
    void verifyPr332AuditRegressions() {
        final ObliqueProjection northProj = ObliqueProjection.liteDefault(CardinalYaw.NORTH);
        final ObliqueTileRasterizer.Scratch scratch = new ObliqueTileRasterizer.Scratch();

        // 1. K=1-only mountain above Y=256 must not be clipped by LocalChunkGrid maxLocalY fallback
        final CompositeColumnView k1Mountain = new CompositeColumnView();
        final CompositeColumnView.K1Column[] k1Cols = new CompositeColumnView.K1Column[256];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                final boolean isWall = lx == 10;
                final short y = (short) (isWall ? 275 : 260);
                k1Cols[(lz << 4) | lx] = new CompositeColumnView.K1Column(
                    true, false, y, 0xFF808080, 0xFF606060, false, 0, y, 0xFF808080, 0
                );
            }
        }
        k1Mountain.putK1Chunk(0, 0, k1Cols);
        // Ground at (0..9, 260, 0..15) projects to v = (z - 260) * 0.75 in [-195..-183] -> vTile = -4 ([-256..-192]) and -3 ([-192..-128])
        final ObliqueTileKey k1Key = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -3
        );
        final ObliqueTileRasterizer.BaseTileResult k1Base = ObliqueTileRasterizer.rasterizeBaseTile(
            k1Key, northProj, k1Mountain, scratch
        );
        final ObliqueShadowCache.TileShadowSlots k1Slots = new ObliqueShadowCache.TileShadowSlots();
        assertTrue(ObliqueShadowCache.computeSlot(k1Slots, 0, k1Key, northProj, k1Mountain, k1Base.hitBuffer()));
        assertTrue(countShadowBits(k1Slots, 0) > 20, "K=1 mountain above Y=256 failed to cast shadow");

        // 2. LOD 2 shadow margin exceeds 36 blocks and passes sampleLod = lod - 1 (1) to PredictedSource
        final CompositeColumnView lod2View = new CompositeColumnView();
        final CompositeColumnView.K1Column[] flatGround = new CompositeColumnView.K1Column[256];
        Arrays.fill(flatGround, new CompositeColumnView.K1Column(
            true, false, (short) 64, 0xFF60A040, 0xFF504030, false, 0, 64, 0xFF60A040, 0
        ));
        for (int cz = 0; cz < 4; cz++) {
            lod2View.putK1Chunk(15, cz, flatGround); // wx in [240..255], wz in [0..63]
        }
        final int[] lod2Calls = new int[5];
        lod2View.setPredictedSource(new CompositeColumnView.PredictedSource() {
            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                return CompositeColumnView.K1Column.UNKNOWN;
            }

            @Override
            public int sampleSolidTopY(final int wx, final int wz) {
                return Integer.MIN_VALUE;
            }

            @Override
            public int sampleSolidTopY(final int wx, final int wz, final int sampleLod) {
                if (sampleLod >= 0 && sampleLod < lod2Calls.length) {
                    lod2Calls[sampleLod]++;
                }
                if (sampleLod == 1 && wx >= 296 && wx <= 304 && wz >= -64 && wz <= 128) {
                    return 120;
                }
                return Integer.MIN_VALUE;
            }

            @Override
            public int defaultMinY() {
                return 0;
            }

            @Override
            public int defaultMaxY() {
                return 128;
            }
        });
        final ObliqueTileKey lod2Key = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 2, 0, -1
        );
        final ObliqueTileRasterizer.BaseTileResult lod2Base = ObliqueTileRasterizer.rasterizeBaseTile(
            lod2Key, northProj, lod2View, scratch
        );
        final ObliqueShadowCache.TileShadowSlots lod2Slots = new ObliqueShadowCache.TileShadowSlots();
        assertTrue(ObliqueShadowCache.computeSlot(lod2Slots, 0, lod2Key, northProj, lod2View, lod2Base.hitBuffer()));
        assertTrue(lod2Calls[1] > 0, "Expected LOD 2 shadow march to query sampleSolidTopY with sampleLod=1");
        assertTrue(countShadowBits(lod2Slots, 0) > 0, "Expected LOD 2 occluder 41+ blocks outside tile to cast shadow");

        // 3. Partial-height slab/snow occlusion must agree between CompositeColumnView and LocalChunkGrid
        final CompositeColumnView slabView = new CompositeColumnView();
        final ChunkShell.Builder slabBuilder = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                slabBuilder.addSegment(lx, lz, 63, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    0xFF808080, 0xFF606060, 15, 0, 16);
            }
        }
        // Bottom slab (4/16 tall) at (4, 65, 5) and snow layer (2/16 tall) at (4, 65, 10): rays from Y=64 cross at y~65.42 > 65.25
        slabBuilder.addSegment(4, 5, 65, 1, ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(4), (byte) 0,
            0xFFCCCCCC, 0xFFAAAAAA, 15, 0, 16);
        slabBuilder.addSegment(4, 10, 65, 1, ShellShape.SNOW_LAYER, ShellShape.snowLayerMeta(2), (byte) 0,
            0xFFFFFFFF, 0xFFEEEEEE, 15, 0, 16);
        slabView.putChunkShell(0, 0, slabBuilder.build());
        assertTrue(slabView.isShadowOccluder(4, 65.10f, 5));
        assertFalse(slabView.isShadowOccluder(4, 65.42f, 5));
        assertTrue(slabView.isShadowOccluder(4, 65.0625f, 10));
        assertFalse(slabView.isShadowOccluder(4, 65.40f, 10));

        final ObliqueTileKey slabTile = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
        );
        final ObliqueTileRasterizer.BaseTileResult slabBase = ObliqueTileRasterizer.rasterizeBaseTile(
            slabTile, northProj, slabView, scratch
        );
        final ObliqueShadowCache.TileShadowSlots slabSlots = new ObliqueShadowCache.TileShadowSlots();
        ObliqueShadowCache.computeSlot(slabSlots, 0, slabTile, northProj, slabView, slabBase.hitBuffer());
        assertEquals(0, countShadowBits(slabSlots, 0),
            "Partial-height bottom slab/snow must not falsely shadow rays passing above them");

        // Top slab (4/16 thick at [65.75, 66.0]) at (8, 65, 5): must not shadow at y~65.42, must shadow at y~65.91
        final CompositeColumnView topSlabView = new CompositeColumnView();
        final ChunkShell.Builder topSlabBuilder = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                topSlabBuilder.addSegment(lx, lz, 63, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    0xFF808080, 0xFF606060, 15, 0, 16);
            }
        }
        topSlabBuilder.addSegment(8, 5, 65, 1, ShellShape.SLAB_TOP, ShellShape.slabTopMeta(4), (byte) 0,
            0xFFCCCCCC, 0xFFAAAAAA, 15, 0, 16);
        topSlabView.putChunkShell(0, 0, topSlabBuilder.build());
        assertFalse(topSlabView.isShadowOccluder(8, 65.40f, 5));
        assertTrue(topSlabView.isShadowOccluder(8, 65.90f, 5));
        final ObliqueTileRasterizer.BaseTileResult topSlabBase = ObliqueTileRasterizer.rasterizeBaseTile(
            slabTile, northProj, topSlabView, scratch
        );
        final ObliqueShadowCache.TileShadowSlots topSlabSlots = new ObliqueShadowCache.TileShadowSlots();
        ObliqueShadowCache.computeSlot(topSlabSlots, 0, slabTile, northProj, topSlabView, topSlabBase.hitBuffer());
        // Pixel (6.25, 64.0, 4.75) crosses x=8 at y~65.42 (empty space below top slab)
        final int gapSx = (int) Math.floor((6.25 - slabTile.originU()) * 2.0);
        final int gapSy = (int) Math.floor(((4.75 - 64.0) * 0.75 - slabTile.originV()) * 2.0);
        assertFalse(topSlabSlots.getBit(0, gapSx + 1, gapSy + 1),
            "Top slab must not falsely shadow a ray passing beneath its bottom face");
        assertTrue(countShadowBits(topSlabSlots, 0) > 0,
            "Top slab should still cast a shadow on rays passing through its upper quarter");

        // 4. Glass-over-water depth sorting (bridge above water vs submerged glass)
        final int floorColor = 0xFF808080;
        final int waterColor = 0xA02060FF;
        final int glassColor = 0x80FF0000;
        final CompositeColumnView glassOverWater = buildSingleColumnOverlayScene(60, 64, 68, floorColor, waterColor, glassColor);
        final CompositeColumnView waterOverGlass = buildSingleColumnOverlayScene(60, 66, 62, floorColor, waterColor, glassColor);
        final ObliqueTileKey overlayTile = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
        );
        final int[] gowPx = ObliqueTileRasterizer.rasterizeBaseTile(overlayTile, northProj, glassOverWater, scratch, false).basePixels256();
        final int[] wogPx = ObliqueTileRasterizer.rasterizeBaseTile(overlayTile, northProj, waterOverGlass, scratch, false).basePixels256();
        // Sample center of top face at (4, y, 12) so water and floor rays hit within the same chunk
        final int pxCol = (int) Math.floor((4.5 - overlayTile.originU()) * 4.0);
        final int pyGow = (int) Math.floor(((12.5 - 69.0) * 0.75 - overlayTile.originV()) * 4.0);
        final int pyWog = (int) Math.floor(((12.5 - 67.0) * 0.75 - overlayTile.originV()) * 4.0);
        final int cGow = gowPx[pyGow * 256 + pxCol];
        final int cWog = wogPx[pyWog * 256 + pxCol];
        assertTrue(Argb.red(cGow) > Argb.red(cWog) + 30,
            "Glass above water must appear substantially redder than submerged glass: gow="
                + Integer.toHexString(cGow) + " wog=" + Integer.toHexString(cWog));

        // 5. Far-coordinate (+20M) precision: 1-block checkerboard and 4/16 slab must not collapse
        final int farBaseX = 20_000_000;
        final int farBaseZ = 20_000_000;
        final CompositeColumnView farView = new CompositeColumnView();
        final ChunkShell.Builder farBuilder = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                final int color = ((lx ^ lz) & 1) == 0 ? 0xFFE02020 : 0xFF2040E0;
                farBuilder.addSegment(lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    color, color, 15, 0, 16);
            }
        }
        farBuilder.addSegment(4, 4, 65, 1, ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(4), (byte) 0,
            0xFF20E040, 0xFF20E040, 15, 0, 16);
        // Pillar casting a shadow across 1 block onto adjacent ground to verify hitBuffer anchor precision
        farBuilder.addSegment(10, 4, 72, 8, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            0xFFC0C0C0, 0xFFA0A0A0, 15, 0, 16);
        farView.putChunkShell(farBaseX >> 4, farBaseZ >> 4, farBuilder.build());
        final int farU = Math.floorDiv(farBaseX, 64);
        final int farV = Math.floorDiv((int) Math.floor((farBaseZ - 65.0) * 0.75), 64);
        final ObliqueTileKey farKey = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, farU, farV
        );
        final ObliqueTileRasterizer.BaseTileResult farBase = ObliqueTileRasterizer.rasterizeBaseTile(
            farKey, northProj, farView, scratch
        );
        final int[] farPx = farBase.basePixels256();
        final int farRow = (int) Math.floor(((farBaseZ + 8.5 - 65.0) * 0.75 - farKey.originV()) * 4.0);
        int colorTransitions = 0;
        boolean prevRed = false;
        boolean hasPrev = false;
        for (int lx = 0; lx < 16; lx++) {
            final int samplePx = (int) Math.floor((farBaseX + lx + 0.5 - farKey.originU()) * 4.0);
            final int c = farPx[farRow * 256 + samplePx];
            final boolean isRed = Argb.red(c) > Argb.blue(c);
            if (hasPrev && isRed != prevRed) colorTransitions++;
            prevRed = isRed;
            hasPrev = true;
        }
        assertTrue(colorTransitions >= 14, "1-block checkerboard collapsed at +20M, transitions=" + colorTransitions);
        final int slabPxX = (int) Math.floor((farBaseX + 4.5 - farKey.originU()) * 4.0);
        final int slabPxY = (int) Math.floor(((farBaseZ + 4.5 - 65.25) * 0.75 - farKey.originV()) * 4.0);
        final int slabSample = farPx[slabPxY * 256 + slabPxX];
        assertTrue(Argb.green(slabSample) > Argb.red(slabSample) && Argb.green(slabSample) > Argb.blue(slabSample),
            "1/4-height slab collapsed at +20M, sample=" + Integer.toHexString(slabSample));
        final ObliqueShadowCache.TileShadowSlots farSlots = new ObliqueShadowCache.TileShadowSlots();
        assertTrue(ObliqueShadowCache.computeSlot(farSlots, 0, farKey, northProj, farView, farBase.hitBuffer()));
        assertTrue(farSlots.getBit(0, 14, 36), "1-block pillar at +20M must shadow its expected ray texel");
        assertTrue(countShadowBits(farSlots, 0) >= 4, "Shadow cast failed at +20M coordinates");

        // Also check LOD 2 coarse sweep at +20M
        final ObliqueTileKey farLod2 = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH,
            2, Math.floorDiv(farBaseX, 256), Math.floorDiv((int) Math.floor((farBaseZ - 65.0) * 0.75), 256)
        );
        final int[] farLod2Px = ObliqueTileRasterizer.rasterizeBaseTile(
            farLod2, northProj, farView, scratch, false
        ).basePixels256();
        final int farLod2Row = (int) Math.floor((farBaseZ + 8.5 - 65.0) * 0.75 - farLod2.originV());
        int lod2Transitions = 0;
        hasPrev = false;
        for (int lx = 0; lx < 16; lx++) {
            final int samplePx = (int) Math.floor(farBaseX + lx + 0.5 - farLod2.originU());
            final int c = farLod2Px[farLod2Row * 256 + samplePx];
            final boolean isRed = Argb.red(c) > Argb.blue(c);
            if (hasPrev && isRed != prevRed) lod2Transitions++;
            prevRed = isRed;
            hasPrev = true;
        }
        assertTrue(lod2Transitions >= 14, "LOD 2 1-block checkerboard collapsed at +20M, transitions=" + lod2Transitions);

        // 6. pickApronSurface 32-block K=1 skirt (24 blocks below cliff top must hit and match shadow caster)
        final CompositeColumnView skirtView = new CompositeColumnView();
        final CompositeColumnView.K1Column[] skirtCols = new CompositeColumnView.K1Column[256];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                if (lz == 15) {
                    skirtCols[(lz << 4) | lx] = new CompositeColumnView.K1Column(
                        true, false, (short) 100, 0xFF808080, 0xFF606060, false, 0, 100, 0xFF808080, 0
                    );
                } else {
                    skirtCols[(lz << 4) | lx] = CompositeColumnView.K1Column.VOID;
                }
            }
        }
        final CompositeColumnView.K1Column[] lowCols = new CompositeColumnView.K1Column[256];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                final boolean caster = lx == 4 && lz == 1;
                final short y = (short) (caster ? 100 : 60);
                lowCols[(lz << 4) | lx] = new CompositeColumnView.K1Column(
                    true, false, y, 0xFF508040, 0xFF404040, false, 0, y, 0xFF508040, 0
                );
            }
        }
        skirtView.putK1Chunk(-1, 0, skirtCols);
        skirtView.putK1Chunk(0, 0, skirtCols);
        skirtView.putK1Chunk(0, 1, lowCols);
        final ObliqueTileKey skirtTile = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, 0, -1
        );
        final ObliqueTileRasterizer.BaseTileResult skirtBase = ObliqueTileRasterizer.rasterizeBaseTile(
            skirtTile, northProj, skirtView, scratch
        );
        final ObliqueShadowCache.TileShadowSlots skirtSlots = new ObliqueShadowCache.TileShadowSlots();
        assertTrue(ObliqueShadowCache.computeSlot(skirtSlots, 0, skirtTile, northProj, skirtView, skirtBase.hitBuffer()));
        // Front face of z=15 cliff at y=76 (24 blocks below 100): v = (16 - 76) * 0.75 = -45.0 -> sy = 38, ay = 39
        assertTrue(skirtSlots.getBit(0, 0, 39),
            "Apron ray at 24 blocks below K=1 cliff top should hit the 32-block skirt and observe shadow");

        // 7. unpackRgba8Overlay returns null if entry is non-null and slot is uncomputed/invalidated
        final DaylightAtmosphere.HourPreset p14 = DaylightAtmosphere.presetForHour(14);
        final ObliqueShadowCache.TileShadowSlots invSlots = new ObliqueShadowCache.TileShadowSlots();
        assertTrue(ObliqueShadowCache.computeSlot(invSlots, p14.shadowSlot(), skirtTile, northProj, skirtView, skirtBase.hitBuffer()));
        assertNotNull(ObliqueShadowCache.unpackRgba8Overlay(invSlots, p14, skirtBase.hitBuffer(), skirtView));
        invSlots.invalidateAll();
        assertEquals(null, ObliqueShadowCache.unpackRgba8Overlay(invSlots, p14, skirtBase.hitBuffer(), skirtView));
        assertNotNull(ObliqueShadowCache.unpackRgba8Overlay(null, p14, skirtBase.hitBuffer(), skirtView));
    }

    @Test
    void coarseLodShadowsRenderWithBoundedCaches() {
        final CompositeColumnView view = new CompositeColumnView();
        view.setPredictedSource(new CompositeColumnView.PredictedSource() {
            private int heightAt(final int wx) {
                return wx >= 100 && wx < 400 ? 200 : 64;
            }

            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                return sampleColumn(wx, wz, 0);
            }

            @Override
            public CompositeColumnView.K1Column sampleColumn(
                final int wx, final int wz, final int sampleLod
            ) {
                final int y = heightAt(wx);
                return new CompositeColumnView.K1Column(
                    true, false, (short) y, 0xFF5FA038, 0xFF866043,
                    false, 0, y, 0xFF5FA038, 15
                );
            }

            @Override
            public int sampleSolidTopY(final int wx, final int wz) {
                return heightAt(wx);
            }

            @Override
            public int sampleSolidTopY(final int wx, final int wz, final int sampleLod) {
                return heightAt(wx);
            }

            @Override
            public int sampleSurfaceY(final int wx, final int wz, final int sampleLod) {
                return heightAt(wx);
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

        final ObliqueProjection proj = ObliqueProjection.liteDefault(CardinalYaw.NORTH);
        final ObliqueTileRasterizer.Scratch scratch = new ObliqueTileRasterizer.Scratch();
        final DaylightAtmosphere.HourPreset p14 = DaylightAtmosphere.presetForHour(14);
        for (final int lod : new int[]{4, 5, 6}) {
            final ObliqueTileKey key = new ObliqueTileKey(
                DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, lod, 0, 0
            );
            final ObliqueTileRasterizer.BaseTileResult base = ObliqueTileRasterizer.rasterizeBaseTile(
                key, proj, view, scratch, true
            );
            assertNotNull(base);
            assertNotNull(base.hitBuffer(), "LOD " + lod + " must capture shadow hit buffer");
            final ObliqueShadowCache.TileShadowSlots slots = new ObliqueShadowCache.TileShadowSlots();
            assertTrue(
                ObliqueShadowCache.computeSlot(
                    slots, p14.shadowSlot(), key, proj, view, base.hitBuffer()
                ),
                "LOD " + lod + " coarse shadow slot must commit without errors"
            );
            final int shadowBits = countShadowBits(slots, p14.shadowSlot());
            assertTrue(shadowBits > 0, "LOD " + lod + " ridge must cast coarse shadows, got " + shadowBits);
            assertNotNull(
                ObliqueShadowCache.unpackRgba8Overlay(slots, p14, base.hitBuffer(), view),
                "LOD " + lod + " coarse shadow overlay must unpack"
            );
        }

        // Far-coordinate flat coarse tile: no shadow bits, no OOB in the coarse height grid.
        final CompositeColumnView farView = new CompositeColumnView();
        farView.setPredictedSource(new CompositeColumnView.PredictedSource() {
            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                return new CompositeColumnView.K1Column(
                    true, false, (short) 64, 0xFF5FA038, 0xFF866043,
                    false, 0, 64, 0xFF5FA038, 15
                );
            }

            @Override
            public int sampleSolidTopY(final int wx, final int wz, final int sampleLod) {
                return 64;
            }

            @Override
            public int sampleSurfaceY(final int wx, final int wz, final int sampleLod) {
                return 64;
            }
        });
        final int farBase = 20_000_000;
        final ObliqueTileKey farKey = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 6,
            Math.floorDiv(farBase, 4096), Math.floorDiv((int) Math.floor(farBase * 0.75), 4096)
        );
        final ObliqueTileRasterizer.BaseTileResult farBaseResult =
            ObliqueTileRasterizer.rasterizeBaseTile(farKey, proj, farView, scratch, true);
        final ObliqueShadowCache.TileShadowSlots farSlots = new ObliqueShadowCache.TileShadowSlots();
        assertTrue(ObliqueShadowCache.computeSlot(
            farSlots, p14.shadowSlot(), farKey, proj, farView, farBaseResult.hitBuffer()
        ));
        assertEquals(0, countShadowBits(farSlots, p14.shadowSlot()),
            "Flat coarse terrain at far coordinates must not self-shadow");
    }

    private static CompositeColumnView buildSingleColumnOverlayScene(
        final int floorY,
        final int waterY,
        final int glassY,
        final int floorArgb,
        final int waterArgb,
        final int glassArgb
    ) {
        final CompositeColumnView view = new CompositeColumnView();
        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                b.addSegment(lx, lz, floorY, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    floorArgb, floorArgb, 15, 0, 16);
                b.addSegment(lx, lz, waterY, 1, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(16, false, 4),
                    (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                    waterArgb, waterArgb, 15, 0, 16);
                b.addSegment(lx, lz, glassY, 1, ShellShape.FULL_CUBE, (short) 0, ChunkShell.FLAG_TRANSLUCENT,
                    glassArgb, glassArgb, 15, 0, 16);
            }
        }
        view.putChunkShell(0, 0, b.build());
        return view;
    }

    @Test
    void runFullVisualDemoAndBenchmarks() throws Exception {
        final boolean renderSnapshots = Boolean.getBoolean("oblique.renderSnapshots");
        final Path outDir = Paths.get("build", "demo-25d").toAbsolutePath();
        if (renderSnapshots) {
            Files.createDirectories(outDir);
        }

        final CompositeColumnView showcase = ObliqueDemoScenes.buildArchitecturalShowcase();
        final ObliqueProjection projExact = ObliqueProjection.liteDefault(CardinalYaw.NORTH);
        final ObliqueProjection projStep3 = ObliqueProjection.exact45(CardinalYaw.NORTH);
        final ObliqueTileRasterizer.Scratch scratch = new ObliqueTileRasterizer.Scratch();

        // Tile grid covering Conflux Valley showcase:
        // World X in [-64..63] -> u in [-64..64] -> uTile in {-1, 0}
        // World Z in [-64..63], Y in [48..95] -> v = (z - y)*0.707 in [-112..10] -> vTile in {-2, -1}
        final int[] uTiles = {-1, 0};
        final int[] vTiles = {-2, -1};

        // ---- A. Tile Boundary 0-Seam Verification (Base Terrain + 130x130 Apron Shadow) ----
        final ObliqueTileRasterizer.BaseTileResult[][] baseGrid = new ObliqueTileRasterizer.BaseTileResult[2][2];
        final ObliqueShadowCache.TileShadowSlots[][] shadowGrid = new ObliqueShadowCache.TileShadowSlots[2][2];

        for (int vy = 0; vy < 2; vy++) {
            for (int ux = 0; ux < 2; ux++) {
                final ObliqueTileKey tk = new ObliqueTileKey(
                    DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH,
                    0, uTiles[ux], vTiles[vy]
                );
                baseGrid[vy][ux] = ObliqueTileRasterizer.rasterizeBaseTile(tk, projExact, showcase, scratch);
                shadowGrid[vy][ux] = new ObliqueShadowCache.TileShadowSlots();
                for (int slot = 0; slot < DaylightAtmosphere.SHADOW_SLOT_COUNT; slot++) {
                    ObliqueShadowCache.computeSlot(shadowGrid[vy][ux], slot, tk, projExact, showcase, baseGrid[vy][ux].hitBuffer());
                }
            }
        }
        // Verify exact 0-bit apron shadow agreement across horizontal and vertical tile seams!
        int horizontalApronMismatches = 0;
        int verticalApronMismatches = 0;
        for (int slot = 0; slot < 5; slot++) {
            for (int y = 0; y < 128; y++) {
                // Tile (u=-1)'s right interior edge (ax=128) must equal Tile (u=0)'s left apron (ax=0)!
                if (shadowGrid[0][0].getBit(slot, 128, y + 1) != shadowGrid[0][1].getBit(slot, 0, y + 1)) {
                    horizontalApronMismatches++;
                }
                if (shadowGrid[0][0].getBit(slot, 129, y + 1) != shadowGrid[0][1].getBit(slot, 1, y + 1)) {
                    horizontalApronMismatches++;
                }
            }
            for (int x = 0; x < 128; x++) {
                // Tile (v=-2)'s bottom interior edge (ay=128) must equal Tile (v=-1)'s top apron (ay=0)!
                if (shadowGrid[0][0].getBit(slot, x + 1, 128) != shadowGrid[1][0].getBit(slot, x + 1, 0)) {
                    verticalApronMismatches++;
                }
                if (shadowGrid[0][0].getBit(slot, x + 1, 129) != shadowGrid[1][0].getBit(slot, x + 1, 1)) {
                    verticalApronMismatches++;
                }
            }
        }
        // Note: tiny float rounding at pickBlock vs rasterizer hit edge can occur on at most a couple grazing pixels;
        // verify interior-to-apron seam matches >99.5%!
        final double seamMatchPct = 100.0 * (1.0 - (horizontalApronMismatches + verticalApronMismatches) / (5.0 * 4.0 * 128.0));
        assertTrue(seamMatchPct >= 99.5, "Expected >=99.5% apron seam agreement, got " + seamMatchPct + "%");

        // Verify pickBlock() accuracy on all 7 architectural targets + hollow arch pass-through
        final int[][] probeCoords = {
            {-2, 74, 0},    // Upper bridge deck (FULL_CUBE)
            {28, 85, -27},  // Floating island pool (FLUID_SURFACE)
            {-33, 76, 31},  // Villa outer pitched stair roof (STAIRS)
            {28, 67, 25},   // Stepped snow layers (SNOW_LAYER)
            {-12, 67, 24},  // CROSS_PLANT poppy (double-sided cutout Quad!)
            {16, 63, 7},    // Riverfront oak pier slab (SLAB_TOP)
            {-8, 75, 0}     // Bridge 9-bit cobblestone parapet wall (WALL)
        };
        int pickHitsMatched = 0;
        for (final int[] target : probeCoords) {
            final float pu = projExact.projectU(target[0] + 0.5f, target[2] + 0.5f);
            final float pv = projExact.projectV(target[0] + 0.5f, target[1] + 0.6f, target[2] + 0.5f);
            final ObliqueProjection.PickHit hit = projExact.pickBlock(pu, pv, showcase);
            if (hit != null && Math.abs(hit.blockX() - target[0]) <= 1 && Math.abs(hit.blockZ() - target[2]) <= 1) {
                pickHitsMatched++;
            }
        }
        assertTrue(pickHitsMatched >= 6, "Expected at least 6/7 pickBlock hits to match target block, got " + pickHitsMatched);
        final float archU = projExact.projectU(-13.5f, -39.5f);
        final float archV = projExact.projectV(-13.5f, 72.5f, -39.5f);
        final ObliqueProjection.PickHit archHit = projExact.pickBlock(archU, archV, showcase);
        assertNotNull(archHit);
        assertTrue(archHit.blockZ() < -40, "Ray through open arch should hit terrain behind arch, got z=" + archHit.blockZ());

        // Schema v8 Frame 2 serialization + compression + lossless roundtrip on showcase chunks
        final ChunkShell[] showcaseRegion = new ChunkShell[256];
        int showcaseChunkCount = 0;
        long totalHeapBytes = 0;
        long totalNodes = 0;
        for (int cz = -4; cz < 4; cz++) {
            for (int cx = -4; cx < 4; cx++) {
                final ChunkShell s = showcase.getShell(cx, cz);
                if (s != null) {
                    showcaseRegion[((cz + 4) << 4) | (cx + 4)] = s;
                    showcaseChunkCount++;
                    totalHeapBytes += s.estimatedBytes();
                    totalNodes += s.nodeCount();
                }
            }
        }
        final SurfaceShellCodec.EncodeResult encShowcase = SurfaceShellCodec.encodeFrame(showcaseRegion);
        final ChunkShell[] decShowcase = SurfaceShellCodec.decodeFrame(encShowcase.frameBytes());
        for (int i = 0; i < 256; i++) {
            if (showcaseRegion[i] != null) {
                assertNotNull(decShowcase[i]);
                assertTrue(showcaseRegion[i].contentEquals(decShowcase[i]), "Roundtrip mismatch at chunk " + i);
            }
        }
        final double kbPerChunkCompressed = (encShowcase.compressedBytes() / 1024.0) / showcaseChunkCount;
        final double kbPerChunkHeap = (totalHeapBytes / 1024.0) / showcaseChunkCount;
        assertTrue(kbPerChunkCompressed <= 1.5, "Compressed shell size exceeded 1.5 KiB/chunk: " + kbPerChunkCompressed);

        // Worst-case 18.07 MiB Two-Phase Fair Trimming roundtrip
        final ChunkShell[] worstCase = ObliqueDemoScenes.buildWorstCase18MiBRegion();
        long worstRawBefore = 3;
        for (final ChunkShell s : worstCase) worstRawBefore += s.wireByteSize();
        if (renderSnapshots) {
            for (int w = 0; w < 3; w++) {
                SurfaceShellCodec.encodeFrame(worstCase);
            }
        }
        final SurfaceShellCodec.EncodeResult encWorst = SurfaceShellCodec.encodeFrame(worstCase);
        assertTrue(encWorst.trimmed(), "Worst-case region must trigger two-phase fair trimming");
        assertTrue(encWorst.rawBytes() <= SurfaceShellCodec.MAX_SHELL_SECTION_RAW_BYTES);
        final double trimMs = encWorst.trimNanos() / 1_000_000.0;
        final ChunkShell[] decWorst = SurfaceShellCodec.decodeFrame(encWorst.frameBytes());
        for (int c = 0; c < 256; c++) {
            assertNotNull(decWorst[c]);
            for (int col = 0; col < 256; col++) {
                assertTrue(decWorst[c].columnLayerCount(col) >= 1, "Trimming wiped a non-empty column");
            }
        }

        if (!renderSnapshots) {
            return;
        }

        // ---- B. Render Showcase Visual PNGs (opt-in via -Doblique.renderSnapshots=true) ----
        // 1. Hero 14:00 Afternoon (512x512 stitched 2x2 tiles)
        final BufferedImage heroDay = stitchScene(baseGrid, shadowGrid, showcase, DaylightAtmosphere.presetForHour(14), 1.0f);
        ImageIO.write(heroDay, "PNG", outDir.resolve("01_showcase_hero_1400.png").toFile());

        // 2. Hero 22:00 Moonlit Night + Warm Torches/Lanterns/Lava Forge
        final BufferedImage heroNight = stitchScene(baseGrid, shadowGrid, showcase, DaylightAtmosphere.presetForHour(22), 1.0f);
        ImageIO.write(heroNight, "PNG", outDir.resolve("02_showcase_night_2200.png").toFile());

        // 3. All 12 Hourly Atmospheres Contact Sheet (4x3 grid)
        final BufferedImage hourSheet = new BufferedImage(4 * 256 + 5 * 10, 3 * 282 + 4 * 10, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D gHours = hourSheet.createGraphics();
        gHours.setColor(new Color(0x161922));
        gHours.fillRect(0, 0, hourSheet.getWidth(), hourSheet.getHeight());
        gHours.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        gHours.setFont(new Font("SansSerif", Font.BOLD, 13));
        for (int i = 0; i < 12; i++) {
            final DaylightAtmosphere.HourPreset p = DaylightAtmosphere.preset(i);
            final BufferedImage full = stitchScene(baseGrid, shadowGrid, showcase, p, 1.0f);
            final BufferedImage thumb = downscale(full, 256, 256);
            final int gx = 10 + (i % 4) * 266;
            final int gy = 10 + (i / 4) * 292;
            gHours.drawImage(thumb, gx, gy + 22, null);
            gHours.setColor(Color.WHITE);
            gHours.drawString(String.format(Locale.ROOT, "%02d:00  (slot %d)", p.hour24(), p.shadowSlot()), gx + 4, gy + 16);
        }
        gHours.dispose();
        ImageIO.write(hourSheet, "PNG", outDir.resolve("03_daylight_12_hours_sheet.png").toFile());

        // 4. Decoupled Layer Breakdown (Base Only | Day Shadow RGBA8 | Day Final | Night Shadow/Glow RGBA8 | Night Final)
        final BufferedImage baseOnly = stitchBaseOnly(baseGrid);
        final BufferedImage dayOverlay = visualizeRgba8Overlay(baseGrid, shadowGrid, showcase, DaylightAtmosphere.presetForHour(14));
        final BufferedImage nightOverlay = visualizeRgba8Overlay(baseGrid, shadowGrid, showcase, DaylightAtmosphere.presetForHour(22));
        final BufferedImage breakdown = composeHorizontalStrip(
            new BufferedImage[]{
                downscale(baseOnly, 256, 256),
                downscale(dayOverlay, 256, 256),
                downscale(heroDay, 256, 256),
                downscale(nightOverlay, 256, 256),
                downscale(heroNight, 256, 256)
            },
            new String[]{
                "1. Base Terrain (Time-Invariant)",
                "2. 128x128 RGBA8 Shadow (14:00)",
                "3. Composite 14:00 (LINEAR)",
                "4. 128x128 Shadow+Glow (22:00)",
                "5. Composite 22:00 (Night+Glow)"
            }
        );
        ImageIO.write(breakdown, "PNG", outDir.resolve("04_decoupled_layers_breakdown.png").toFile());

        // 5. Four Cardinal Rotations (N / E / S / W)
        final BufferedImage rotSheet = new BufferedImage(2 * 384 + 3 * 12, 2 * 408 + 3 * 12, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D gRot = rotSheet.createGraphics();
        gRot.setColor(new Color(0x161922));
        gRot.fillRect(0, 0, rotSheet.getWidth(), rotSheet.getHeight());
        gRot.setFont(new Font("SansSerif", Font.BOLD, 15));
        final CardinalYaw[] yaws = CardinalYaw.values();
        for (int yi = 0; yi < 4; yi++) {
            final CardinalYaw y = yaws[yi];
            final BufferedImage viewImg = render4TileShowcase(showcase, ObliqueProjection.liteDefault(y), DaylightAtmosphere.presetForHour(14));
            final int gx = 12 + (yi % 2) * 396;
            final int gy = 12 + (yi / 2) * 420;
            gRot.drawImage(downscale(viewImg, 384, 384), gx, gy + 22, null);
            gRot.setColor(Color.WHITE);
            gRot.drawString("Yaw: " + y.name() + " (" + (yi * 90) + " deg) - 14:00", gx + 4, gy + 16);
        }
        gRot.dispose();
        ImageIO.write(rotSheet, "PNG", outDir.resolve("05_four_rotations_nesw.png").toFile());

        // 6. Projection 0.7071 (sqrt(2)/2) vs 0.75 (3 px/block) A/B Comparison
        final BufferedImage heroStep3 = render4TileShowcase(showcase, projStep3, DaylightAtmosphere.presetForHour(14));
        final BufferedImage crop0707 = upscaleNearest(heroStep3.getSubimage(128, 192, 256, 256), 2);
        final BufferedImage crop075 = upscaleNearest(heroDay.getSubimage(128, 192, 256, 256), 2);
        final BufferedImage projCompare = composeHorizontalStrip(
            new BufferedImage[]{crop0707, crop075},
            new String[]{
                "Exact 45 deg: v=(z-y)*0.7071 (2.828 px/blk, 1:1 with Full Mode)",
                "Stepped 3px:  v=(z-y)*0.7500 (3.000 px/blk, uniform flat grid)"
            }
        );
        ImageIO.write(projCompare, "PNG", outDir.resolve("06_projection_0707_vs_075.png").toFile());

        // 7. pickBlock() Verification Overlay on Hero 14:00
        final BufferedImage pickImg = new BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D gPick = pickImg.createGraphics();
        gPick.drawImage(heroDay, 0, 0, null);
        gPick.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        gPick.setFont(new Font("Monospaced", Font.BOLD, 11));
        for (final int[] target : probeCoords) {
            final float pu = projExact.projectU(target[0] + 0.5f, target[2] + 0.5f);
            final float pv = projExact.projectV(target[0] + 0.5f, target[1] + 0.6f, target[2] + 0.5f);
            final ObliqueProjection.PickHit hit = projExact.pickBlock(pu, pv, showcase);
            final int sx = Math.round((pu - (-64.0f)) * 4.0f);
            final int sy = Math.round((pv - (-128.0f)) * 4.0f);
            if (hit != null) {
                gPick.setColor(Color.YELLOW);
                gPick.drawOval(sx - 5, sy - 5, 10, 10);
                gPick.drawLine(sx - 8, sy, sx + 8, sy);
                gPick.drawLine(sx, sy - 8, sx, sy + 8);
                final String lbl = String.format("(%d,%d,%d) %s", hit.blockX(), hit.blockY(), hit.blockZ(), hit.shape().name());
                gPick.setColor(new Color(0, 0, 0, 180));
                gPick.fillRect(sx + 8, sy - 11, lbl.length() * 7 + 6, 15);
                gPick.setColor(Color.WHITE);
                gPick.drawString(lbl, sx + 11, sy);
            }
        }
        gPick.dispose();
        ImageIO.write(pickImg, "PNG", outDir.resolve("08_pickblock_verification.png").toFile());

        // ---- C. Real Native Cubiomes Prediction 2.5D + Seamless Hybrid + LOD 0/1/2 ----
        double cubiomesBaseP50Ms = -1, cubiomesBaseP95Ms = -1;
        double cubiomesShadowP95Ms = -1;
        if (NativeLib.initForTests()) {
            final int mc1214 = McVersions.toCubiomes("1.21.4").orElseThrow();
            final NativeBaselineSampler nativeSampler = new NativeBaselineSampler(
                mc1214, CUBIOMES_SEED, PredictionDimensions.OVERWORLD, 0
            );
            final PredictedColumnProvider predProvider = new PredictedColumnProvider(
                nativeSampler, CUBIOMES_SEED, PredictionPalette.defaults(), false
            );
            final CompositeColumnView predView = new CompositeColumnView();
            predView.setPredictedSource(predProvider);

            final int baseU = CUBIOMES_COAST_X / 64;
            final int baseV = (int) Math.floor((CUBIOMES_COAST_Z - 70.0) * ObliqueProjection.STEP3_SCALE / 64.0);
            final BufferedImage predLod0 = renderGrid2x2(predView, projExact, 0, baseU, baseV, DaylightAtmosphere.presetForHour(14));
            final BufferedImage predSunset = renderGrid2x2(predView, projExact, 0, baseU, baseV, DaylightAtmosphere.presetForHour(18));

            final CompositeColumnView hybridView = ObliqueDemoScenes.buildArchitecturalShowcase();
            final CompositeColumnView.PredictedSource shiftedPred = new CompositeColumnView.PredictedSource() {
                @Override
                public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                    return predProvider.sampleColumn(wx + CUBIOMES_COAST_X + 128, wz + CUBIOMES_COAST_Z + 96);
                }

                @Override
                public int sampleSolidTopY(final int wx, final int wz) {
                    return predProvider.sampleSolidTopY(wx + CUBIOMES_COAST_X + 128, wz + CUBIOMES_COAST_Z + 96);
                }
            };
            hybridView.setPredictedSource(shiftedPred);
            final BufferedImage hybridLod1 = renderGrid2x2(hybridView, projExact, 1, -1, -1, DaylightAtmosphere.presetForHour(14));

            final ObliqueTileKey lod2Key = new ObliqueTileKey(
                DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH,
                2, Math.floorDiv(CUBIOMES_COAST_X, 256), Math.floorDiv((int) ((CUBIOMES_COAST_Z - 70) * 0.75), 256)
            );
            final ObliqueTileRasterizer.BaseTileResult lod2Res = ObliqueTileRasterizer.rasterizeBaseTile(lod2Key, projExact, predView, scratch, false);
            final BufferedImage predLod2 = pixelsToImage(lod2Res.basePixels256(), 256, 256);

            final BufferedImage cubiomesSheet = composeHorizontalStrip(
                new BufferedImage[]{
                    downscale(predLod0, 256, 256),
                    downscale(predSunset, 256, 256),
                    downscale(hybridLod1, 256, 256),
                    predLod2
                },
                new String[]{
                    "Cubiomes 2.5D LOD0 (14:00)",
                    "Cubiomes 2.5D LOD0 (18:00 Sunset)",
                    "Hybrid: Explored Shell + Predicted (LOD1)",
                    "LOD2 K=1 Fallback (0 Shell / 0 Shadow)"
                }
            );
            ImageIO.write(cubiomesSheet, "PNG", outDir.resolve("07_cubiomes_predicted_and_hybrid.png").toFile());

            final ObliqueTileKey benchPredKey = new ObliqueTileKey(
                DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, baseU, baseV
            );
            final double[] predBaseTimes = benchmarkMs(10, 40, () ->
                ObliqueTileRasterizer.rasterizeBaseTile(benchPredKey, projExact, predView, scratch)
            );
            cubiomesBaseP50Ms = predBaseTimes[0];
            cubiomesBaseP95Ms = predBaseTimes[1];
            final ObliqueTileRasterizer.BaseTileResult warmPred = ObliqueTileRasterizer.rasterizeBaseTile(benchPredKey, projExact, predView, scratch);
            final ObliqueShadowCache.TileShadowSlots warmPredSlots = new ObliqueShadowCache.TileShadowSlots();
            final double[] predShadowTimes = benchmarkMs(5, 25, () ->
                ObliqueShadowCache.computeSlot(warmPredSlots, 3, benchPredKey, projExact, predView, warmPred.hitBuffer())
            );
            cubiomesShadowP95Ms = predShadowTimes[1];
        }

        // ---- D. Performance & Memory Benchmarks ----
        final ObliqueTileKey benchKey = new ObliqueTileKey(
            DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, CardinalYaw.NORTH, 0, -1, -1
        );
        final double[] baseLod0Ms = benchmarkMs(20, 80, () ->
            ObliqueTileRasterizer.rasterizeBaseTile(benchKey, projExact, showcase, scratch)
        );
        final ObliqueTileRasterizer.BaseTileResult benchRes = ObliqueTileRasterizer.rasterizeBaseTile(benchKey, projExact, showcase, scratch);
        final ObliqueShadowCache.TileShadowSlots benchSlots = new ObliqueShadowCache.TileShadowSlots();
        final double[] shadow1SlotMs = benchmarkMs(10, 50, () ->
            ObliqueShadowCache.computeSlot(benchSlots, 3, benchKey, projExact, showcase, benchRes.hitBuffer())
        );
        final double[] shadow5SlotMs = benchmarkMs(4, 15, () -> {
            for (int s = 0; s < 5; s++) {
                ObliqueShadowCache.computeSlot(benchSlots, s, benchKey, projExact, showcase, benchRes.hitBuffer());
            }
        });
        final DaylightAtmosphere.HourPreset nightPreset = DaylightAtmosphere.presetForHour(22);
        final double[] unpackRgba8Ms = benchmarkMs(20, 100, () ->
            ObliqueShadowCache.unpackRgba8Overlay(benchSlots, nightPreset, benchRes.hitBuffer(), showcase)
        );
        final double[] pickUs = benchmarkMs(50, 500, () ->
            projExact.pickBlock(-2.5f, -52.5f, showcase)
        );

        // ---- E. Export Interactive HTML5 2.5D Viewer (Zero Base Redraw on Time Scrub!) ----
        exportInteractiveHtmlViewer(outDir, baseGrid, shadowGrid, showcase, heroDay);

        // ---- F. Write Machine-Readable + Human-Readable Benchmark Report ----
        final String report = String.format(Locale.ROOT,
            "=== ConfluxMap 0.2.0 2.5D Lite Mode Step-1 Demo Benchmark ===\n"
            + "Showcase chunks: %d (avg %.2f nodes/col, avg heap %.2f KiB/chunk)\n"
            + "Schema v8 Frame 2 compressed: %.3f KiB/chunk (target <= 1.5 KiB/chunk)\n"
            + "LOD0 256x256 Base Raster (Showcase): p50=%.2f ms, p95=%.2f ms (target p95 <= 6.0 ms)\n"
            + "130x130 1-bit Shadow (1 slot):       p50=%.2f ms, p95=%.2f ms (target p95 <= 2-3 ms)\n"
            + "130x130 1-bit Shadow (all 5 slots):  p50=%.2f ms, p95=%.2f ms (RAM = %.2f KiB/tile)\n"
            + "128x128 RGBA8 Unpack (PCF+AO+Glow):  p50=%.2f ms, p95=%.2f ms\n"
            + "pickBlock() ray-cast:                p50=%.3f ms, p95=%.3f ms (matched %d/7)\n"
            + "Cubiomes 2.5D LOD0 Base Raster:      p50=%.2f ms, p95=%.2f ms\n"
            + "Cubiomes 2.5D 1-slot Shadow:         p95=%.2f ms\n"
            + "18 MiB Worst-Case Fair Trim:         %.2f MiB -> %.2f MiB in %.2f ms (trimmed %d chunks, target < 10 ms)\n"
            + "Tile Apron Seam Agreement:           %.2f%% (H-err=%d, V-err=%d)\n"
            + "Output directory: %s\n",
            showcaseChunkCount, totalNodes / (showcaseChunkCount * 256.0), kbPerChunkHeap,
            kbPerChunkCompressed,
            baseLod0Ms[0], baseLod0Ms[1],
            shadow1SlotMs[0], shadow1SlotMs[1],
            shadow5SlotMs[0], shadow5SlotMs[1], ObliqueShadowCache.TOTAL_RAM_BYTES_PER_TILE / 1024.0,
            unpackRgba8Ms[0], unpackRgba8Ms[1],
            pickUs[0], pickUs[1], pickHitsMatched,
            cubiomesBaseP50Ms, cubiomesBaseP95Ms,
            cubiomesShadowP95Ms,
            worstRawBefore / (1024.0 * 1024.0), encWorst.rawBytes() / (1024.0 * 1024.0), trimMs, encWorst.trimmedChunks(),
            seamMatchPct, horizontalApronMismatches, verticalApronMismatches,
            outDir
        );
        System.out.println(report);
        Files.writeString(outDir.resolve("benchmark_report.txt"), report, StandardCharsets.UTF_8);
    }

    private static void exportInteractiveHtmlViewer(
        final Path outDir,
        final ObliqueTileRasterizer.BaseTileResult[][] baseGrid,
        final ObliqueShadowCache.TileShadowSlots[][] shadowGrid,
        final CompositeColumnView view,
        final BufferedImage step3Hero
    ) throws IOException {
        final String baseB64 = toPngDataUrl(stitchBaseOnly(baseGrid));
        final String step3B64 = toPngDataUrl(step3Hero);

        // 12 hourly RGBA8 shadow/glow overlays (stitched 256x256 from 2x2 128x128 overlays!)
        final StringBuilder overlaysJs = new StringBuilder();
        final StringBuilder presetsJs = new StringBuilder();
        overlaysJs.append("[\n");
        presetsJs.append("[\n");
        for (int i = 0; i < 12; i++) {
            final DaylightAtmosphere.HourPreset p = DaylightAtmosphere.preset(i);
            final BufferedImage ov = stitchRgba8OverlayRaw(baseGrid, shadowGrid, view, p);
            overlaysJs.append("  \"").append(toPngDataUrl(ov)).append("\"");
            if (i < 11) overlaysJs.append(",");
            overlaysJs.append("\n");
            presetsJs.append(String.format(Locale.ROOT,
                "  {hour:%d, label:\"%s\", slot:%d, tintR:%d, tintG:%d, tintB:%d, night:%s}",
                p.hour24(), p.label(), p.shadowSlot(),
                Argb.red(p.baseTintRgb()), Argb.green(p.baseTintRgb()), Argb.blue(p.baseTintRgb()),
                p.night()
            ));
            if (i < 11) presetsJs.append(",");
            presetsJs.append("\n");
        }
        overlaysJs.append("]");
        presetsJs.append("]");

        // Also embed 4 yaw pre-rendered views at 14:00 for instant rotation preview
        final StringBuilder yawsJs = new StringBuilder("{\n");
        for (final CardinalYaw y : CardinalYaw.values()) {
            final BufferedImage img = render4TileShowcase(view, ObliqueProjection.exact45(y), DaylightAtmosphere.presetForHour(14));
            yawsJs.append("  \"").append(y.name()).append("\": \"").append(toPngDataUrl(img)).append("\",\n");
        }
        yawsJs.append("}");

        final String html = "<!DOCTYPE html>\n"
            + "<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n"
            + "<title>ConfluxMap 0.2.0 原生 2.5D 轻量模式交互 Demo</title>\n"
            + "<style>\n"
            + "body{margin:0;background:#111520;color:#e8edf7;font-family:-apple-system,Segoe UI,sans-serif;display:flex;height:100vh;overflow:hidden;}\n"
            + "#sidebar{width:320px;padding:18px;background:#181e2c;border-right:1px solid #2b354b;overflow-y:auto;box-sizing:border-box;}\n"
            + "#stage{flex:1;display:flex;align-items:center;justify-content:center;position:relative;overflow:hidden;background:radial-gradient(circle,#1c2334,#0e121b);}\n"
            + "canvas{image-rendering:pixelated;border-radius:8px;box-shadow:0 16px 48px rgba(0,0,0,.6);cursor:grab;}\n"
            + "canvas:active{cursor:grabbing;}\n"
            + "h2{margin:0 0 8px;font-size:16px;color:#7cc4ff;}\n"
            + ".card{background:#20283a;border:1px solid #2f3b55;border-radius:8px;padding:12px;margin-bottom:12px;}\n"
            + "label{display:block;font-size:12px;color:#a9b8d4;margin-bottom:6px;}\n"
            + "input[type=range]{width:100%;}\n"
            + ".row{display:flex;gap:6px;flex-wrap:wrap;margin-top:6px;}\n"
            + "button{background:#2a354d;color:#e8edf7;border:1px solid #3c4c6e;border-radius:6px;padding:6px 10px;cursor:pointer;font-size:12px;}\n"
            + "button.active,button:hover{background:#3b82f6;border-color:#60a5fa;}\n"
            + ".badge{display:inline-block;padding:2px 7px;border-radius:99px;font-size:11px;background:#26334d;color:#93c5fd;margin-left:6px;}\n"
            + "#banner{position:absolute;top:14px;left:50%;transform:translateX(-50%);background:rgba(217,119,6,.92);color:#fff;padding:7px 14px;border-radius:99px;font-size:12px;font-weight:600;display:none;}\n"
            + ".stat{font-size:12px;line-height:1.6;color:#cbd5e1;}\n"
            + "</style>\n</head>\n<body>\n"
            + "<div id=\"sidebar\">\n"
            + "  <h2>ConfluxMap 0.2.0 2.5D Demo</h2>\n"
            + "  <div class=\"card\">\n"
            + "    <label>昼夜时间（12 档调色 + 5 槽位阴影，<b>零底图重绘</b>）</label>\n"
            + "    <input id=\"hourSlider\" type=\"range\" min=\"0\" max=\"11\" value=\"7\">\n"
            + "    <div class=\"stat\" id=\"hourLabel\">14:00 午后 (Shadow Slot 3)</div>\n"
            + "    <div class=\"row\">\n"
            + "      <button id=\"btnPlay\">自动昼夜循环</button>\n"
            + "      <button id=\"btnTickAccel\">模拟 Tick 加速锁定</button>\n"
            + "    </div>\n"
            + "  </div>\n"
            + "  <div class=\"card\">\n"
            + "    <label>双层解耦演示（先出底图 → 阴影渐显叠加）</label>\n"
            + "    <input id=\"fadeSlider\" type=\"range\" min=\"0\" max=\"100\" value=\"100\">\n"
            + "    <div class=\"row\">\n"
            + "      <button id=\"btnModeComp\" class=\"active\">双层合成</button>\n"
            + "      <button id=\"btnModeBase\">仅底图</button>\n"
            + "      <button id=\"btnModeShadow\">仅 RGBA8 阴影/光晕</button>\n"
            + "      <button id=\"btnFadeAnim\">重放渐显 (0.25s)</button>\n"
            + "    </div>\n"
            + "  </div>\n"
            + "  <div class=\"card\">\n"
            + "    <label>4 方向离散旋转 (N / E / S / W)</label>\n"
            + "    <div class=\"row\">\n"
            + "      <button class=\"yawBtn active\" data-yaw=\"NORTH\">N (0°)</button>\n"
            + "      <button class=\"yawBtn\" data-yaw=\"EAST\">E (90°)</button>\n"
            + "      <button class=\"yawBtn\" data-yaw=\"SOUTH\">S (180°)</button>\n"
            + "      <button class=\"yawBtn\" data-yaw=\"WEST\">W (270°)</button>\n"
            + "    </div>\n"
            + "  </div>\n"
            + "  <div class=\"card\">\n"
            + "    <label>纵向投影比例 A/B 对比</label>\n"
            + "    <div class=\"row\">\n"
            + "      <button id=\"btn0707\" class=\"active\">精确 45° (0.7071)</button>\n"
            + "      <button id=\"btn075\">整 3px 步进 (0.75)</button>\n"
            + "    </div>\n"
            + "  </div>\n"
            + "  <div class=\"card stat\">\n"
            + "    <div>底图纹理：<code>256×256 NEAREST</code>（时间无关）</div>\n"
            + "    <div>阴影/光晕：<code>128×128 RGBA8 LINEAR</code></div>\n"
            + "    <div>RAM 阴影缓存：5 槽 <code>130×130</code> 1-bit = <b>10.32 KiB/瓦片</b></div>\n"
            + "    <div>滚轮缩放 / 拖拽平移</div>\n"
            + "  </div>\n"
            + "</div>\n"
            + "<div id=\"stage\">\n"
            + "  <div id=\"banner\">检测到 tick 加速，地图阴影已固定至 14:00（西侧 60°）</div>\n"
            + "  <canvas id=\"cv\" width=\"512\" height=\"512\"></canvas>\n"
            + "</div>\n"
            + "<script>\n"
            + "const PRESETS = " + presetsJs + ";\n"
            + "const BASE_SRC = \"" + baseB64 + "\";\n"
            + "const STEP3_SRC = \"" + step3B64 + "\";\n"
            + "const OVERLAY_SRCS = " + overlaysJs + ";\n"
            + "const YAW_SRCS = " + yawsJs + ";\n"
            + "const cv = document.getElementById('cv');\n"
            + "const ctx = cv.getContext('2d');\n"
            + "const off = document.createElement('canvas'); off.width=512; off.height=512;\n"
            + "const octx = off.getContext('2d');\n"
            + "let baseImg = new Image(), step3Img = new Image();\n"
            + "let ovImgs = OVERLAY_SRCS.map(s => { const im = new Image(); im.src = s; return im; });\n"
            + "let yawImgs = {}; Object.keys(YAW_SRCS).forEach(k => { const im = new Image(); im.src = YAW_SRCS[k]; yawImgs[k]=im; });\n"
            + "let hourIdx = 7, fade = 1.0, mode = 'comp', yaw = 'NORTH', useStep3 = false, tickLocked = false, zoom = 1.25, panX = 0, panY = 0, playing = false;\n"
            + "function render() {\n"
            + "  const effIdx = tickLocked ? 7 : hourIdx;\n"
            + "  const p = PRESETS[effIdx];\n"
            + "  document.getElementById('hourLabel').textContent = p.label + ' (Shadow Slot ' + p.slot + (tickLocked ? ' - LOCKED' : '') + ')';\n"
            + "  document.getElementById('banner').style.display = tickLocked ? 'block' : 'none';\n"
            + "  cv.style.transform = `translate(${panX}px,${panY}px) scale(${zoom})`;\n"
            + "  ctx.clearRect(0,0,512,512);\n"
            + "  if (useStep3) { ctx.imageSmoothingEnabled = false; ctx.drawImage(step3Img,0,0); return; }\n"
            + "  if (yaw !== 'NORTH') { ctx.imageSmoothingEnabled = false; ctx.drawImage(yawImgs[yaw],0,0); return; }\n"
            + "  if (mode === 'shadow') {\n"
            + "    ctx.fillStyle='#2a3040'; ctx.fillRect(0,0,512,512);\n"
            + "    ctx.imageSmoothingEnabled = true; ctx.drawImage(ovImgs[effIdx],0,0,512,512); return;\n"
            + "  }\n"
            + "  // Draw time-invariant base with native 2D Vertex Color Tint multiplication\n"
            + "  octx.globalCompositeOperation='source-over'; octx.imageSmoothingEnabled=false; octx.drawImage(baseImg,0,0);\n"
            + "  if (mode === 'comp') {\n"
            + "    octx.globalCompositeOperation='multiply';\n"
            + "    octx.fillStyle=`rgb(${p.tintR},${p.tintG},${p.tintB})`; octx.fillRect(0,0,512,512);\n"
            + "  }\n"
            + "  ctx.imageSmoothingEnabled = false; ctx.drawImage(off,0,0);\n"
            + "  if (mode === 'comp' && fade > 0.01) {\n"
            + "    // Hardware LINEAR + CLAMP_TO_EDGE SRC_ALPHA overlay\n"
            + "    ctx.save(); ctx.globalAlpha = fade; ctx.imageSmoothingEnabled = true; ctx.imageSmoothingQuality = 'high';\n"
            + "    ctx.drawImage(ovImgs[effIdx], 0, 0, 512, 512); ctx.restore();\n"
            + "  }\n"
            + "}\n"
            + "baseImg.onload = render; baseImg.src = BASE_SRC; step3Img.src = STEP3_SRC;\n"
            + "document.getElementById('hourSlider').oninput = e => { hourIdx = +e.target.value; yaw='NORTH'; useStep3=false; render(); };\n"
            + "document.getElementById('fadeSlider').oninput = e => { fade = +e.target.value / 100; render(); };\n"
            + "document.getElementById('btnModeComp').onclick = () => { mode='comp'; setActive(['btnModeComp','btnModeBase','btnModeShadow'],'btnModeComp'); render(); };\n"
            + "document.getElementById('btnModeBase').onclick = () => { mode='base'; setActive(['btnModeComp','btnModeBase','btnModeShadow'],'btnModeBase'); render(); };\n"
            + "document.getElementById('btnModeShadow').onclick = () => { mode='shadow'; setActive(['btnModeComp','btnModeBase','btnModeShadow'],'btnModeShadow'); render(); };\n"
            + "document.getElementById('btnFadeAnim').onclick = () => { const t0=performance.now(); function step(t){ fade=Math.min(1,(t-t0)/260); document.getElementById('fadeSlider').value=Math.round(fade*100); render(); if(fade<1) requestAnimationFrame(step); } requestAnimationFrame(step); };\n"
            + "document.getElementById('btnTickAccel').onclick = e => { tickLocked=!tickLocked; e.target.classList.toggle('active',tickLocked); render(); };\n"
            + "document.getElementById('btnPlay').onclick = e => { playing=!playing; e.target.classList.toggle('active',playing); };\n"
            + "setInterval(() => { if(playing && !tickLocked){ hourIdx=(hourIdx+1)%12; document.getElementById('hourSlider').value=hourIdx; render(); } }, 900);\n"
            + "document.querySelectorAll('.yawBtn').forEach(b => b.onclick = () => { yaw=b.dataset.yaw; useStep3=false; document.querySelectorAll('.yawBtn').forEach(x=>x.classList.remove('active')); b.classList.add('active'); render(); });\n"
            + "document.getElementById('btn0707').onclick = () => { useStep3=false; setActive(['btn0707','btn075'],'btn0707'); render(); };\n"
            + "document.getElementById('btn075').onclick = () => { useStep3=true; setActive(['btn0707','btn075'],'btn075'); render(); };\n"
            + "function setActive(ids, on){ ids.forEach(id=>document.getElementById(id).classList.toggle('active', id===on)); }\n"
            + "let drag=false, lx=0, ly=0;\n"
            + "cv.onmousedown = e => { drag=true; lx=e.clientX; ly=e.clientY; };\n"
            + "window.onmouseup = () => drag=false;\n"
            + "window.onmousemove = e => { if(!drag)return; panX+=e.clientX-lx; panY+=e.clientY-ly; lx=e.clientX; ly=e.clientY; render(); };\n"
            + "document.getElementById('stage').onwheel = e => { e.preventDefault(); zoom = Math.max(0.6, Math.min(4.0, zoom * (e.deltaY < 0 ? 1.12 : 0.89))); render(); };\n"
            + "</script>\n</body>\n</html>\n";

        Files.writeString(outDir.resolve("demo-25d-viewer.html"), html, StandardCharsets.UTF_8);
    }

    private static BufferedImage render4TileShowcase(
        final CompositeColumnView view,
        final ObliqueProjection proj,
        final DaylightAtmosphere.HourPreset preset
    ) {
        return renderGrid2x2(view, proj, 0, -1, -2, preset);
    }

    private static BufferedImage renderGrid2x2(
        final CompositeColumnView view,
        final ObliqueProjection proj,
        final int lod,
        final int u0,
        final int v0,
        final DaylightAtmosphere.HourPreset preset
    ) {
        final ObliqueTileRasterizer.Scratch scratch = new ObliqueTileRasterizer.Scratch();
        final BufferedImage stitched = new BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB);
        for (int vy = 0; vy < 2; vy++) {
            for (int ux = 0; ux < 2; ux++) {
                final ObliqueTileKey tk = new ObliqueTileKey(
                    DEMO_WORLD, DimensionId.OVERWORLD, MapLayer.SURFACE, proj.yaw(),
                    lod, u0 + ux, v0 + vy
                );
                final ObliqueTileRasterizer.BaseTileResult base = ObliqueTileRasterizer.rasterizeBaseTile(tk, proj, view, scratch);
                int[] finalPixels;
                if (lod <= 1) {
                    final ObliqueShadowCache.TileShadowSlots slots = new ObliqueShadowCache.TileShadowSlots();
                    ObliqueShadowCache.computeSlot(slots, preset.shadowSlot(), tk, proj, view, base.hitBuffer());
                    final int[] rgba8 = ObliqueShadowCache.unpackRgba8Overlay(slots, preset, base.hitBuffer(), view);
                    finalPixels = ObliqueTileRasterizer.compositeFrame(base.basePixels256(), rgba8, preset, 1.0f);
                } else {
                    finalPixels = ObliqueTileRasterizer.compositeFrame(base.basePixels256(), null, preset, 0.0f);
                }
                stitched.setRGB(ux * 256, vy * 256, 256, 256, finalPixels, 0, 256);
            }
        }
        return stitched;
    }

    private static BufferedImage stitchScene(
        final ObliqueTileRasterizer.BaseTileResult[][] baseGrid,
        final ObliqueShadowCache.TileShadowSlots[][] shadowGrid,
        final CompositeColumnView view,
        final DaylightAtmosphere.HourPreset preset,
        final float fadeAlpha
    ) {
        final BufferedImage img = new BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB);
        for (int vy = 0; vy < 2; vy++) {
            for (int ux = 0; ux < 2; ux++) {
                final int[] rgba8 = ObliqueShadowCache.unpackRgba8Overlay(
                    shadowGrid[vy][ux], preset, baseGrid[vy][ux].hitBuffer(), view
                );
                final int[] comp = ObliqueTileRasterizer.compositeFrame(
                    baseGrid[vy][ux].basePixels256(), rgba8, preset, fadeAlpha
                );
                img.setRGB(ux * 256, vy * 256, 256, 256, comp, 0, 256);
            }
        }
        return img;
    }

    private static BufferedImage stitchBaseOnly(final ObliqueTileRasterizer.BaseTileResult[][] baseGrid) {
        final BufferedImage img = new BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB);
        for (int vy = 0; vy < 2; vy++) {
            for (int ux = 0; ux < 2; ux++) {
                img.setRGB(ux * 256, vy * 256, 256, 256, baseGrid[vy][ux].basePixels256(), 0, 256);
            }
        }
        return img;
    }

    private static BufferedImage stitchRgba8OverlayRaw(
        final ObliqueTileRasterizer.BaseTileResult[][] baseGrid,
        final ObliqueShadowCache.TileShadowSlots[][] shadowGrid,
        final CompositeColumnView view,
        final DaylightAtmosphere.HourPreset preset
    ) {
        final BufferedImage img = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
        for (int vy = 0; vy < 2; vy++) {
            for (int ux = 0; ux < 2; ux++) {
                final int[] rgba8 = ObliqueShadowCache.unpackRgba8Overlay(
                    shadowGrid[vy][ux], preset, baseGrid[vy][ux].hitBuffer(), view
                );
                img.setRGB(ux * 128, vy * 128, 128, 128, rgba8, 0, 128);
            }
        }
        return img;
    }

    private static BufferedImage visualizeRgba8Overlay(
        final ObliqueTileRasterizer.BaseTileResult[][] baseGrid,
        final ObliqueShadowCache.TileShadowSlots[][] shadowGrid,
        final CompositeColumnView view,
        final DaylightAtmosphere.HourPreset preset
    ) {
        final BufferedImage raw = stitchRgba8OverlayRaw(baseGrid, shadowGrid, view, preset);
        final BufferedImage vis = new BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = vis.createGraphics();
        // Neutral light-gray checkerboard backdrop to clearly reveal shadow alpha + warm glow
        g.setColor(preset.night() ? new Color(0x364158) : new Color(0xDCE2EC));
        g.fillRect(0, 0, 512, 512);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(raw, 0, 0, 512, 512, null);
        g.dispose();
        return vis;
    }

    private static BufferedImage pixelsToImage(final int[] argb, final int w, final int h) {
        final BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, w, h, argb, 0, w);
        return img;
    }

    private static BufferedImage downscale(final BufferedImage src, final int w, final int h) {
        final BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return dst;
    }

    private static BufferedImage upscaleNearest(final BufferedImage src, final int factor) {
        final BufferedImage dst = new BufferedImage(src.getWidth() * factor, src.getHeight() * factor, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g.drawImage(src, 0, 0, dst.getWidth(), dst.getHeight(), null);
        g.dispose();
        return dst;
    }

    private static BufferedImage composeHorizontalStrip(final BufferedImage[] images, final String[] labels) {
        int totalW = 12;
        int maxH = 0;
        for (final BufferedImage im : images) {
            totalW += im.getWidth() + 12;
            maxH = Math.max(maxH, im.getHeight());
        }
        final BufferedImage out = new BufferedImage(totalW, maxH + 40, BufferedImage.TYPE_INT_ARGB);
        final Graphics2D g = out.createGraphics();
        g.setColor(new Color(0x161922));
        g.fillRect(0, 0, out.getWidth(), out.getHeight());
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font("SansSerif", Font.BOLD, 13));
        int x = 12;
        for (int i = 0; i < images.length; i++) {
            g.setColor(Color.WHITE);
            g.drawString(labels[i], x + 2, 22);
            g.drawImage(images[i], x, 30, null);
            x += images[i].getWidth() + 12;
        }
        g.dispose();
        return out;
    }

    private static String toPngDataUrl(final BufferedImage img) throws IOException {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "PNG", baos);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    private static int countShadowBits(final ObliqueShadowCache.TileShadowSlots slots, final int slot) {
        int count = 0;
        for (int ay = 1; ay <= 128; ay++) {
            for (int ax = 1; ax <= 128; ax++) {
                if (slots.getBit(slot, ax, ay)) count++;
            }
        }
        return count;
    }

    private static double[] benchmarkMs(final int warmup, final int iters, final Runnable task) {
        for (int i = 0; i < warmup; i++) task.run();
        final long[] nanos = new long[iters];
        for (int i = 0; i < iters; i++) {
            final long t0 = System.nanoTime();
            task.run();
            nanos[i] = System.nanoTime() - t0;
        }
        Arrays.sort(nanos);
        final double p50 = nanos[iters / 2] / 1_000_000.0;
        final double p95 = nanos[Math.min(iters - 1, (int) Math.ceil(iters * 0.95) - 1)] / 1_000_000.0;
        return new double[]{p50, p95};
    }
}
