package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

final class ObliqueHeightfieldFieldTest {
    @Test
    void buildsAccurateHeightsAndExactMaxHeightMipmapPyramid() {
        final CompositeColumnView view = new CompositeColumnView();
        view.setPredictedSource(new CompositeColumnView.PredictedSource() {
            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                final short y = (short) (64 + Math.floorMod(wx * 3 + wz * 5, 40));
                return new CompositeColumnView.K1Column(
                    true, false, y, 0xFF44AA33, 0xFF338822, false, 0, y, 0, 7
                );
            }

            @Override
            public int defaultMinY() {
                return -64;
            }

            @Override
            public int defaultMaxY() {
                return 320;
            }
        });

        final FreeOrbitCamera cam = FreeOrbitCamera.of(0.0, 80.0, 0.0, 0.0, 45.0, 1280.0, 720.0, 2.0);
        final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
        final ObliqueHeightfieldField field = new ObliqueHeightfieldField();

        // Populate all 16x16 = 256 tiles in one pass.
        final int built = field.update(view, proj, -64, 320, 256);
        assertEquals(256, built);
        assertTrue(field.hasValidData());
        assertTrue(field.needsGpuUpload());

        // Verify mip 1..8 every texel equals exact max of its 2x2 children in mip-1.
        final int[] atlas = field.heightAtlasArgb();
        for (int mip = 1; mip <= ObliqueHeightfieldField.MAX_MIP; mip++) {
            final int size = ObliqueHeightfieldField.GRID_SIZE >> mip;
            final int dstOx = ObliqueHeightfieldField.mipOriginX(mip);
            final int dstOy = ObliqueHeightfieldField.mipOriginY(mip);
            final int srcOx = ObliqueHeightfieldField.mipOriginX(mip - 1);
            final int srcOy = ObliqueHeightfieldField.mipOriginY(mip - 1);
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    final int p = atlas[(dstOy + y) * ObliqueHeightfieldField.GRID_SIZE + dstOx + x];
                    assertTrue((p & (ObliqueHeightfieldField.FLAG_VALID << 24)) != 0);
                    final int gotH16 = (p >>> 8) & 0xFFFF;
                    int expectedMax = 0;
                    for (int dy = 0; dy < 2; dy++) {
                        for (int dx = 0; dx < 2; dx++) {
                            final int c = atlas[(srcOy + y * 2 + dy) * ObliqueHeightfieldField.GRID_SIZE
                                + srcOx + x * 2 + dx];
                            expectedMax = Math.max(expectedMax, (c >>> 8) & 0xFFFF);
                        }
                    }
                    assertEquals(expectedMax, gotH16, "Exact max invariant at mip=" + mip);
                }
            }
        }

        // Verify packUniforms std140 layout including near-field exclusion box.
        final ByteBuffer ubo = ByteBuffer.allocateDirect(ObliqueHeightfieldField.UNIFORM_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
        field.packUniforms(ubo, cam, 0.0004f, 128.0f, -64.0f, 256.0f);
        assertEquals((float) field.gridOriginX(), ubo.getFloat(64), 1e-4f);
        assertEquals((float) field.gridOriginZ(), ubo.getFloat(68), 1e-4f);
        assertEquals((float) field.strideBlocks(), ubo.getFloat(72), 1e-4f);
        assertEquals((float) ObliqueHeightfieldField.GRID_SIZE, ubo.getFloat(76), 1e-4f);
        assertEquals(-64.0f, ubo.getFloat(80), 1e-4f);
        assertEquals(384.0f, ubo.getFloat(84), 1e-4f);
        assertEquals(0.0004f, ubo.getFloat(88), 1e-6f);
        assertEquals(1.0f, ubo.getFloat(92), 1e-6f);
        assertEquals(128.0f, ubo.getFloat(96), 1e-4f);
        assertEquals(-64.0f, ubo.getFloat(100), 1e-4f);
        assertEquals(256.0f, ubo.getFloat(104), 1e-4f);
    }

    @Test
    void scrollingReusesTilesFreezeStridePreventsWipeAndInvalidateRefreshesRegion() {
        final CompositeColumnView view = new CompositeColumnView();
        view.setPredictedSource(new CompositeColumnView.PredictedSource() {
            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                return new CompositeColumnView.K1Column(
                    true, false, (short) 70, 0xFF669944, 0xFF558833, false, 0, 70, 0, 0
                );
            }

            @Override
            public int defaultMinY() {
                return -64;
            }

            @Override
            public int defaultMaxY() {
                return 320;
            }
        });

        final FreeOrbitCamera cam = FreeOrbitCamera.of(0.0, 70.0, 0.0, 0.0, 25.0, 1280.0, 720.0, 2.0);
        final ObliqueHeightfieldField field = new ObliqueHeightfieldField();
        field.update(view, new FreeOrbitProjection(cam), -64, 320, 256);
        field.markGpuUploaded();
        assertFalse(field.needsGpuUpload());

        final int initialStride = field.strideBlocks();
        final int tileSpan = ObliqueHeightfieldField.TILE_SIZE * initialStride;

        // Pan by 1 tile along +X: only 16 border tiles should be rebuilt (not all 256).
        final FreeOrbitCamera panned = cam.withCenter(tileSpan, 70.0, 0.0);
        final int rebuiltOnPan = field.update(view, new FreeOrbitProjection(panned), -64, 320, 256);
        assertEquals(ObliqueHeightfieldField.TILES_PER_AXIS, rebuiltOnPan,
            "Scrolling by 1 tile should only populate the single newly exposed strip");
        assertTrue(field.needsGpuUpload());
        field.markGpuUploaded();

        // Tilting pitch toward 89° with freezeStride=true must NOT reset stride or wipe ready tiles.
        final FreeOrbitCamera tilted = panned.withPitchDeg(80.0);
        final int rebuiltFrozen = field.update(view, new FreeOrbitProjection(tilted), -64, 320, 256, true);
        assertEquals(initialStride, field.strideBlocks(), "freezeStride must keep current stride");
        assertEquals(0, rebuiltFrozen, "freezeStride must not wipe cached tiles mid-crossfade");

        // Region invalidation marks only overlapping tiles dirty for re-sampling.
        field.invalidateRegion(0, 0);
        final int rebuiltAfterInvalidate = field.update(view, new FreeOrbitProjection(tilted), -64, 320, 256, true);
        assertTrue(rebuiltAfterInvalidate > 0 && rebuiltAfterInvalidate < 256);
        assertFalse(field.requiresFullGpuUpload(), "Incremental invalidation should use subrect upload");
        assertTrue(field.dirtyMinTileX() <= field.dirtyMaxTileX());
        assertTrue(field.dirtyMinTileZ() <= field.dirtyMaxTileZ());
    }

    @Test
    void strideChangeResamplesExistingAtlasWithoutBlankFlashAndPacksWaterAndAo() {
        final CompositeColumnView view = new CompositeColumnView();
        view.setPredictedSource(new CompositeColumnView.PredictedSource() {
            @Override
            public CompositeColumnView.K1Column sampleColumn(final int wx, final int wz) {
                final boolean isWater = wx < 0;
                final short topY = isWater ? (short) 62 : (short) (64 + Math.max(0, Math.min(20, wx)));
                final int waterDepth = isWater ? Math.min(24, -wx) : 0;
                return new CompositeColumnView.K1Column(
                    true, false, topY,
                    isWater ? 0xFF3F76E4 : 0xFF5B8C3A,
                    0xFF4A6B2E,
                    isWater,
                    waterDepth,
                    isWater ? topY - waterDepth : topY,
                    0,
                    0
                );
            }

            @Override
            public int defaultMinY() {
                return -64;
            }

            @Override
            public int defaultMaxY() {
                return 320;
            }
        });

        final FreeOrbitCamera camNear = FreeOrbitCamera.of(0.0, 66.0, 0.0, 0.0, 40.0, 1280.0, 720.0, 2.0);
        final ObliqueHeightfieldField field = new ObliqueHeightfieldField();
        field.update(view, new FreeOrbitProjection(camNear), -64, 320, 256);
        assertTrue(field.hasValidData());
        assertTrue(field.atlasMaxY() >= 64, "atlasMaxY should track actual sampled maximum height");
        final int nearStride = field.strideBlocks();
        field.markGpuUploaded();

        // Pack uniforms and check uAtlasBounds.x carries atlasMaxY.
        final ByteBuffer ubo = ByteBuffer.allocateDirect(ObliqueHeightfieldField.UNIFORM_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
        field.packUniforms(ubo, camNear, 0.0f, 0.0f, 0.0f, 0.0f);
        assertEquals((float) field.atlasMaxY(), ubo.getFloat(112), 1e-4f, "uAtlasBounds.x = atlasMaxY");

        // Zoom out enough to increase stride; with budget=0, resampled atlas must still be valid (P1-3).
        final FreeOrbitCamera camFar = FreeOrbitCamera.of(0.0, 66.0, 0.0, 0.0, 40.0, 1280.0, 720.0, 10.0);
        field.update(view, new FreeOrbitProjection(camFar), -64, 320, 0);
        assertTrue(field.strideBlocks() > nearStride, "Zooming out should increase grid stride");
        assertTrue(field.hasValidData(), "Resampled atlas must remain valid with zero blank flash");
        assertTrue(field.requiresFullGpuUpload(), "Stride change triggers full texture upload");

        // Check that water texels carry FLAG_WATER and encoded Beer-Lambert depth in ColorTex.a.
        final int[] hAtlas = field.heightAtlasArgb();
        final int[] cAtlas = field.colorAtlasArgb();
        int waterCount = 0;
        int deepWaterAlphaSeen = 0;
        for (int i = 0; i < ObliqueHeightfieldField.GRID_SIZE * ObliqueHeightfieldField.GRID_SIZE; i++) {
            final int flags = (hAtlas[i] >>> 24) & 0xFF;
            if ((flags & ObliqueHeightfieldField.FLAG_VALID) != 0
                && (flags & ObliqueHeightfieldField.FLAG_WATER) != 0) {
                waterCount++;
                final int a = (cAtlas[i] >>> 24) & 0xFF;
                if (a > 10) {
                    deepWaterAlphaSeen++;
                }
            }
        }
        assertTrue(waterCount > 0, "Expected water texels in resampled atlas");
        assertTrue(deepWaterAlphaSeen > 0, "Water texels should encode positive water depth in ColorTex.a");
    }
}
