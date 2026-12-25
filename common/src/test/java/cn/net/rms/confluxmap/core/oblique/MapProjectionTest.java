package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.predict.StructureIndex;
import java.util.List;
import org.junit.jupiter.api.Test;

final class MapProjectionTest {

    @Test
    void world2dMatchesClassicOrthographicFormula() {
        final MapProjection proj = MapProjection.world2d(100.0, -50.0, 800.0, 600.0, 2.0);
        final MapProjection.ScreenPoint p = proj.project(120.0, 80.0, -10.0);
        assertEquals(410.0f, p.x(), 1e-4f);
        assertEquals(320.0f, p.y(), 1e-4f);

        final MapProjection.WorldPoint back = proj.screenToWorldAtReferenceY(p.x(), p.y());
        assertEquals(120.0, back.x(), 1e-6);
        assertEquals(-10.0, back.z(), 1e-6);
    }

    @Test
    void oblique25dRoundTripsAcrossAllFourCardinalYaws() {
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            final MapProjection proj = MapProjection.oblique25d(256.0, 72.0, -128.0, yaw, 1280.0, 720.0, 0.5);
            // Center world point always projects exactly to viewport center regardless of yaw!
            final MapProjection.ScreenPoint centerPt = proj.project(256.0, 72.0, -128.0);
            assertEquals(640.0f, centerPt.x(), 1e-3f, "Center X must stay pinned for " + yaw);
            assertEquals(360.0f, centerPt.y(), 1e-3f, "Center Y must stay pinned for " + yaw);

            // Arbitrary 3D point at height Y=96 round-trips back at plane Y=96
            final MapProjection.ScreenPoint sp = proj.project(310.5, 96.0, -82.25);
            final MapProjection.WorldPoint wp = proj.screenToWorldAtY(sp.x(), sp.y(), 96.0);
            assertEquals(310.5, wp.x(), 1e-3, "Roundtrip X for " + yaw);
            assertEquals(-82.25, wp.z(), 1e-3, "Roundtrip Z for " + yaw);

            // Panning right (+20 px) and down (+30 px) moves screen center exactly by (-20, -30)
            final MapProjection.WorldPoint panDelta = proj.screenPanToWorldDelta(20.0, 30.0);
            final MapProjection panned = MapProjection.oblique25d(
                256.0 + panDelta.x(), 72.0, -128.0 + panDelta.z(), yaw, 1280.0, 720.0, 0.5
            );
            final MapProjection.ScreenPoint shiftedOldCenter = panned.project(256.0, 72.0, -128.0);
            assertEquals(620.0f, shiftedOldCenter.x(), 1e-2f, "Pan X tracking for " + yaw);
            assertEquals(330.0f, shiftedOldCenter.y(), 1e-2f, "Pan Y tracking for " + yaw);

            // Cursor-anchored zoom keeps point under cursor stationary
            final double cursorX = 812.0;
            final double cursorY = 245.0;
            final MapProjection.WorldPoint underBefore = proj.screenToWorldAtReferenceY(cursorX, cursorY);
            final MapProjection.WorldPoint newCenter = proj.zoomAnchoredCenter(cursorX, cursorY, 640.0, 360.0, 0.25);
            final MapProjection zoomed = MapProjection.oblique25d(
                newCenter.x(), 72.0, newCenter.z(), yaw, 1280.0, 720.0, 0.25
            );
            final MapProjection.ScreenPoint underAfter = zoomed.project(underBefore.x(), 72.0, underBefore.z());
            assertEquals(cursorX, underAfter.x(), 0.05, "Zoom anchor X for " + yaw);
            assertEquals(cursorY, underAfter.y(), 0.05, "Zoom anchor Y for " + yaw);
        }
    }

    @Test
    void snappedTileEdgesHaveZeroCracksAtFractionalZoom() {
        final MapProjection proj = MapProjection.oblique25d(13.7, 64.0, -41.3, CardinalYaw.NORTH, 1280.0, 720.0, 0.37123);
        for (int t = -5; t <= 5; t++) {
            final float xEnd = proj.snappedTileEdgeX((t + 1) * 64.0);
            final float nextStart = proj.snappedTileEdgeX((t + 1) * 64.0);
            assertEquals(xEnd, nextStart);
            final float yEnd = proj.snappedTileEdgeY((t + 1) * 64.0);
            final float nextYStart = proj.snappedTileEdgeY((t + 1) * 64.0);
            assertEquals(yEnd, nextYStart);
        }
    }

    @Test
    void groundSegmentSubdividesEveryEightBlocksAndFollowsTerrainHeight() {
        final MapProjection proj = MapProjection.oblique25d(0.0, 64.0, 0.0, CardinalYaw.NORTH, 800.0, 600.0, 1.0);
        // 32-block segment over a hill peak at x=16 (y=104 vs y=64 at endpoints)
        final List<MapProjection.ScreenPoint> pts = proj.projectGroundSegment(
            0.0, 0.0, 32.0, 0.0, 8.0,
            (wx, wz) -> 64.0 + Math.max(0.0, 40.0 - Math.abs(wx - 16.0) * 2.5)
        );
        assertEquals(5, pts.size(), "32 blocks / 8-block step = 4 segments (5 vertices)");
        // Middle vertex sits 40 blocks higher -> 40 * 0.75 = 30px higher (smaller screen Y!)
        assertEquals(pts.get(0).y() - 30.0f, pts.get(2).y(), 1e-3f);
    }

    @Test
    void structureDepthEstimatorSeparatesSubterraneanAndSurfaceStructures() {
        final var ancientCity = StructureDepthEstimator.estimate(StructureIndex.StructureType.ANCIENT_CITY);
        assertTrue(ancientCity.subterranean());
        assertEquals(StructureDepthEstimator.Confidence.ESTIMATED, ancientCity.confidence());
        assertTrue(ancientCity.typicalY() < 0);

        final var village = StructureDepthEstimator.estimate(StructureIndex.StructureType.VILLAGE);
        assertFalse(village.subterranean());
        assertEquals(StructureDepthEstimator.Confidence.SURFACE, village.confidence());
    }

    @Test
    void panZoomAndVisibleBoundsWorkAcrossNegativeCoordinates() {
        final MapProjection proj = MapProjection.world2d(-100.0, 50.0, 800.0, 600.0, 2.0);
        final MapProjection.WorldPoint delta = proj.screenPanToWorldDelta(-15.0, 20.0);
        assertEquals(-30.0, delta.x(), 1e-9);
        assertEquals(40.0, delta.z(), 1e-9);

        final MapProjection.WorldPoint before = proj.screenToWorldAtReferenceY(520.0, 210.0);
        final MapProjection.WorldPoint newCenter =
            proj.zoomAnchoredCenter(520.0, 210.0, 400.0, 300.0, 0.5);
        final MapProjection zoomed = MapProjection.world2d(
            newCenter.x(), newCenter.z(), 800.0, 600.0, 0.5
        );
        final MapProjection.ScreenPoint after = zoomed.projectAtReferenceY(before.x(), before.z());
        assertEquals(520.0f, after.x(), 1e-4f);
        assertEquals(210.0f, after.y(), 1e-4f);

        final MapProjection.WorldBlockBounds bounds = proj.visibleWorldBlockBounds(0.0, 0.0);
        assertEquals(-900, bounds.minX());
        assertEquals(700, bounds.maxX());
        assertEquals(-550, bounds.minZ());
        assertEquals(650, bounds.maxZ());
    }

    @Test
    void rejectsInvalidScaleAndViewportDimensions() {
        assertThrows(IllegalArgumentException.class, () -> MapProjection.world2d(0, 0, 100, 100, 0));
        assertThrows(IllegalArgumentException.class, () -> MapProjection.world2d(0, 0, 100, 100, -1));
        assertThrows(
            IllegalArgumentException.class,
            () -> MapProjection.world2d(0, 0, 100, 100, Double.NaN)
        );
        assertThrows(IllegalArgumentException.class, () -> MapProjection.world2d(0, 0, -1, 100, 1));
        final MapProjection valid = MapProjection.world2d(0, 0, 100, 100, 1);
        assertThrows(
            IllegalArgumentException.class,
            () -> valid.zoomAnchoredCenter(50, 50, 50, 50, 0)
        );
    }

    @Test
    void obliqueProjectionRejectsNonFiniteVerticalScale() {
        assertThrows(IllegalArgumentException.class, () -> new ObliqueProjection(CardinalYaw.NORTH, Float.NaN));
        assertThrows(
            IllegalArgumentException.class,
            () -> new ObliqueProjection(CardinalYaw.NORTH, Float.POSITIVE_INFINITY)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new ObliqueProjection(CardinalYaw.NORTH, Float.NEGATIVE_INFINITY)
        );
        assertThrows(IllegalArgumentException.class, () -> new ObliqueProjection(CardinalYaw.NORTH, 0.0f));
        assertThrows(IllegalArgumentException.class, () -> new ObliqueProjection(CardinalYaw.NORTH, -0.5f));
    }

    @Test
    void obliqueProjectionPickBlockMatches32BlockK1Skirt() {
        final ObliqueProjection proj = ObliqueProjection.liteDefault(CardinalYaw.NORTH);
        final int targetWx = 5;
        final int targetWz = 5;
        final int sy = 80;
        final ObliqueColumnSource k1View = new ObliqueColumnSource() {
            @Override
            public boolean regionYBounds(final int regionX, final int regionZ, final int[] outMinMax) {
                outMinMax[0] = 0;
                outMinMax[1] = 128;
                return regionX == 0 && regionZ == 0;
            }

            @Override
            public boolean chunkYBounds(final int chunkX, final int chunkZ, final int[] outMinMax) {
                outMinMax[0] = 0;
                outMinMax[1] = 128;
                return chunkX == 0 && chunkZ == 0;
            }

            @Override
            public cn.net.rms.confluxmap.core.model.ChunkShell getShell(final int chunkX, final int chunkZ) {
                return null;
            }

            @Override
            public boolean isChunkExplored(final int chunkX, final int chunkZ) {
                return chunkX == 0 && chunkZ == 0;
            }

            @Override
            public CompositeColumnView.K1Column sampleK1(final int wx, final int wz) {
                if (wx != targetWx || wz != targetWz) {
                    return CompositeColumnView.K1Column.UNKNOWN;
                }
                return new CompositeColumnView.K1Column(
                    true, false, (short) sy, 0xFF5FA83C, 0xFF447722, false, 0, sy, 0xFF5FA83C, 0
                );
            }

            @Override
            public boolean isShadowOccluder(final int wx, final float wy, final int wz) {
                return false;
            }

            @Override
            public int globalMinY() {
                return 0;
            }

            @Override
            public int globalMaxY() {
                return 128;
            }

            @Override
            public int neighborSurfaceY(final int wx, final int wz, final int refY) {
                return sy;
            }

            @Override
            public int overheadClearance(final int wx, final int wy, final int wz) {
                return Integer.MAX_VALUE;
            }

            @Override
            public CompositeColumnView.PredictedSource predictedSource() {
                return null;
            }
        };

        // 24 blocks below surfaceY sits inside the 32-block skirt (below the old 16-block limit).
        final float u = proj.projectU(targetWx + 0.5f, targetWz + 1.0f);
        final float vInsideSkirt = proj.projectV(targetWx + 0.5f, sy - 24.0f, targetWz + 1.0f);
        final ObliqueProjection.PickHit hit = proj.pickBlock(u, vInsideSkirt, k1View);
        assertTrue(hit != null, "Ray hitting K=1 skirt at sy - 24 must register a hit");
        assertEquals(targetWx, hit.blockX());
        assertEquals(targetWz, hit.blockZ());
        assertEquals(sy - 24, hit.blockY());

        // 33 blocks below surfaceY sits strictly outside the 32-block skirt.
        final float vBelowSkirt = proj.projectV(targetWx + 0.5f, sy - 33.0f, targetWz + 1.0f);
        assertEquals(null, proj.pickBlock(u, vBelowSkirt, k1View));
    }

    @Test
    void obliqueAdmissionPrefersFinerLodOnDistanceTie() {
        final ObliqueAdmission admission = new ObliqueAdmission();
        final cn.net.rms.confluxmap.core.model.WorldIdentity world =
            new cn.net.rms.confluxmap.core.model.WorldIdentity("local", "admission-test");
        final ObliqueTileKey lod0 = new ObliqueTileKey(
            world,
            cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD,
            cn.net.rms.confluxmap.core.model.MapLayer.SURFACE,
            CardinalYaw.NORTH,
            0, 0, 0
        );
        final ObliqueTileKey lod1 = new ObliqueTileKey(
            world,
            cn.net.rms.confluxmap.core.model.DimensionId.OVERWORLD,
            cn.net.rms.confluxmap.core.model.MapLayer.SURFACE,
            CardinalYaw.NORTH,
            1, 0, 0
        );
        final float c0u = lod0.originU() + lod0.spanUnits() * 0.5f;
        final float c0v = lod0.originV() + lod0.spanUnits() * 0.5f;
        final float c1u = lod1.originU() + lod1.spanUnits() * 0.5f;
        final float c1v = lod1.originV() + lod1.spanUnits() * 0.5f;
        admission.setViewportCenter((c0u + c1u) * 0.5f, (c0v + c1v) * 0.5f);

        final cn.net.rms.confluxmap.core.pyramid.TileNode<ObliqueTileKey> n0 =
            new cn.net.rms.confluxmap.core.pyramid.TileNode<>(lod0);
        final cn.net.rms.confluxmap.core.pyramid.TileNode<ObliqueTileKey> n1 =
            new cn.net.rms.confluxmap.core.pyramid.TileNode<>(lod1);
        n0.demand = cn.net.rms.confluxmap.core.pyramid.DemandRegistry.VIEWPORT;
        n1.demand = cn.net.rms.confluxmap.core.pyramid.DemandRegistry.VIEWPORT;

        assertTrue(admission.compare(n0, n1) < 0, "Finer LOD must sort before coarser LOD on distance tie");
    }
}
