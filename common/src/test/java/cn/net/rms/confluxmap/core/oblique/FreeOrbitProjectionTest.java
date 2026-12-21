package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.ShellShapeGeometry;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java verification of Full Mode M1 free-orbit camera/projection math:
 * project <-> matrix consistency, ray/unproject round-trips, visibility bounds, Lite conversion
 * continuity, and 3D ray-pick accuracy on multi-layer shells, overhangs, arches, stairs/slabs,
 * cutout plants, and K=1 fallback columns.
 */
final class FreeOrbitProjectionTest {
    private static final double[] TEST_YAWS = { 0.0, 37.0, 90.0, 143.0, 180.0, 270.0, 315.0 };
    private static final double[] TEST_PITCHES = { 15.0, 30.0, 45.0, 60.0, 89.0 };

    private static final double VIEW_W = 1280.0;
    private static final double VIEW_H = 720.0;
    private static final double BPP = 0.5;

    private static final int GROUND_TOP = 0xFF79B84C;
    private static final int GROUND_SIDE = 0xFF866043;
    private static final int ROOF_TOP = 0xFFB8945F;
    private static final int ROOF_SIDE = 0xFFA6834F;
    private static final int ARCH_TOP = 0xFF8F8F92;
    private static final int ARCH_SIDE = 0xFF7D7E82;
    private static final int DECK_TOP = 0xFF54545A;
    private static final int DECK_SIDE = 0xFF494950;
    private static final int STEP_TOP = 0xFFC0C0C0;
    private static final int STEP_SIDE = 0xFFA0A0A0;
    private static final int PLANT_TOP = 0xFF4B8E2E;
    private static final int PLANT_SIDE = 0xFF3A6E22;

    // ------------------------------------------------------------------
    // Matrix / projection consistency
    // ------------------------------------------------------------------

    @Test
    void projectMatchesViewProjectionMatrixAcrossYawAndPitch() {
        final double[] worldPoints = {
            123.5, 64.25, -87.75,
            0.0, 0.0, 0.0,
            -250.125, 310.0, 180.75,
            512.0, -32.5, 256.0
        };
        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(
                    123.5, 64.25, -87.75, yaw, pitch, VIEW_W, VIEW_H, BPP
                );
                final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
                final float[] m = cam.viewProjectionMatrix();
                final float[] inv = cam.inverseViewProjectionMatrix();

                // Center always maps exactly to viewport center at zero depth.
                final FreeOrbitProjection.ScreenPoint centerPt = proj.project(123.5, 64.25, -87.75);
                assertEquals(VIEW_W * 0.5, centerPt.x(), 1e-9, "centerX yaw=" + yaw + " pitch=" + pitch);
                assertEquals(VIEW_H * 0.5, centerPt.y(), 1e-9, "centerY yaw=" + yaw + " pitch=" + pitch);
                assertEquals(0.0, centerPt.depth(), 1e-9, "centerDepth yaw=" + yaw + " pitch=" + pitch);

                for (int i = 0; i < worldPoints.length; i += 3) {
                    final double wx = worldPoints[i];
                    final double wy = worldPoints[i + 1];
                    final double wz = worldPoints[i + 2];
                    final FreeOrbitProjection.ScreenPoint sp = proj.project(wx, wy, wz);
                    final double[] clip = mulMatVec(m, wx, wy, wz, 1.0);
                    final double ndcX = clip[0] / clip[3];
                    final double ndcY = clip[1] / clip[3];
                    final double ndcZ = clip[2] / clip[3];
                    final double mx = (ndcX * 0.5 + 0.5) * VIEW_W;
                    final double my = (1.0 - (ndcY * 0.5 + 0.5)) * VIEW_H;
                    final double mdepth = ndcZ * FreeOrbitCamera.DEPTH_HALF_EXTENT;
                    final String msg = "yaw=" + yaw + " pitch=" + pitch + " pt=" + i;
                    assertEquals(mx, sp.x(), 0.01, msg + " screenX");
                    assertEquals(my, sp.y(), 0.01, msg + " screenY");
                    assertEquals(mdepth, sp.depth(), 0.01, msg + " depth");

                    // Inverse matrix recovers the world point from clip-space coordinates.
                    final double[] back = mulMatVec(inv, ndcX, ndcY, ndcZ, 1.0);
                    assertEquals(wx, back[0], 0.01, msg + " inv X");
                    assertEquals(wy, back[1], 0.01, msg + " inv Y");
                    assertEquals(wz, back[2], 0.01, msg + " inv Z");
                }

                // M * inv(M) == I.
                final double[] product = mulMat4(m, inv);
                for (int col = 0; col < 4; col++) {
                    for (int row = 0; row < 4; row++) {
                        assertEquals(col == row ? 1.0 : 0.0, product[col * 4 + row], 3e-4,
                            "M*invM[" + col + "," + row + "]");
                    }
                }
            }
        }
    }

    private static double[] mulMatVec(final float[] m, final double x, final double y,
                                      final double z, final double w) {
        return new double[] {
            m[0] * x + m[4] * y + m[8] * z + m[12] * w,
            m[1] * x + m[5] * y + m[9] * z + m[13] * w,
            m[2] * x + m[6] * y + m[10] * z + m[14] * w,
            m[3] * x + m[7] * y + m[11] * z + m[15] * w
        };
    }

    private static double[] mulMat4(final float[] a, final float[] b) {
        final double[] out = new double[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                double sum = 0.0;
                for (int k = 0; k < 4; k++) {
                    sum += (double) a[k * 4 + row] * b[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
        return out;
    }

    @Test
    void cameraNormalizesYawClampsPitchAndHasOrthonormalBasis() {
        final FreeOrbitCamera a = FreeOrbitCamera.of(0, 64, 65, -38.0, 5.0, 800, 600, 0.5);
        assertEquals(322.0, a.yawDeg(), 1e-9);
        assertEquals(FreeOrbitCamera.MIN_PITCH_DEG, a.pitchDeg(), 0.0);
        assertEquals(0.0, FreeOrbitCamera.of(0, 0, 0, 720.0, 200.0, 10, 10, 1.0).yawDeg(), 0.0);
        assertEquals(FreeOrbitCamera.MAX_PITCH_DEG,
            FreeOrbitCamera.of(0, 0, 0, 0.0, 200.0, 10, 10, 1.0).pitchDeg(), 0.0);
        assertEquals(0.0, FreeOrbitCamera.of(0, 0, 0, -360.0, 45.0, 10, 10, 1.0).yawDeg(), 0.0);
        assertEquals(0.5, FreeOrbitCamera.of(0, 0, 0, 0, 45, 10, 10, 2.0).pixelsPerBlock(), 0.0);

        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(0, 0, 0, yaw, pitch, 800, 600, 0.5);
                final FreeOrbitCamera.Vec3 r = cam.right();
                final FreeOrbitCamera.Vec3 u = cam.up();
                final FreeOrbitCamera.Vec3 f = cam.forward();
                assertEquals(1.0, r.lengthSquared(), 1e-12);
                assertEquals(1.0, u.lengthSquared(), 1e-12);
                assertEquals(1.0, f.lengthSquared(), 1e-12);
                assertEquals(0.0, r.dot(u), 1e-12);
                assertEquals(0.0, r.dot(f), 1e-12);
                assertEquals(0.0, u.dot(f), 1e-12);
                // right x forward == up
                assertEquals(u.x(), r.y() * f.z() - r.z() * f.y(), 1e-12);
                assertEquals(u.y(), r.z() * f.x() - r.x() * f.z(), 1e-12);
                assertEquals(u.z(), r.x() * f.y() - r.y() * f.x(), 1e-12);
            }
        }

        assertThrows(IllegalArgumentException.class,
            () -> FreeOrbitCamera.of(0, 0, 0, Double.NaN, 45, 10, 10, 1));
        assertThrows(IllegalArgumentException.class,
            () -> FreeOrbitCamera.of(0, 0, 0, 0, 45, 0, 10, 1));
        assertThrows(IllegalArgumentException.class,
            () -> FreeOrbitCamera.of(0, 0, 0, 0, 45, 10, 10, 0));
    }

    // ------------------------------------------------------------------
    // Rays, unprojection, visibility
    // ------------------------------------------------------------------

    @Test
    void screenToRayMatchesInverseMatrixAndWorldAtYRoundTrips() {
        final double[] probes = { 0.0, 0.0, VIEW_W, 0.0, 0.0, VIEW_H,
            VIEW_W, VIEW_H, 812.5, 245.25, VIEW_W * 0.5, VIEW_H * 0.5 };
        final double[] worldPoints = {
            100.0, 64.0, -70.0,
            124.5, 96.25, -88.0,
            -40.0, 10.0, 200.0,
            123.5, 64.25, -87.75
        };
        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(
                    123.5, 64.25, -87.75, yaw, pitch, VIEW_W, VIEW_H, BPP
                );
                final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
                final float[] inv = cam.inverseViewProjectionMatrix();
                for (int i = 0; i < probes.length; i += 2) {
                    final double sx = probes[i];
                    final double sy = probes[i + 1];
                    final FreeOrbitProjection.Ray ray = proj.screenToRay(sx, sy);
                    final String msg = "yaw=" + yaw + " pitch=" + pitch + " px=" + sx + "," + sy;
                    final double ndcX = 2.0 * sx / VIEW_W - 1.0;
                    final double ndcY = 1.0 - 2.0 * sy / VIEW_H;
                    final double[] unproj = mulMatVec(inv, ndcX, ndcY, -1.0, 1.0);
                    assertEquals(unproj[0], ray.originX(), 1e-2, msg + " originX");
                    assertEquals(unproj[1], ray.originY(), 1e-2, msg + " originY");
                    assertEquals(unproj[2], ray.originZ(), 1e-2, msg + " originZ");
                    assertEquals(cam.forward().x(), ray.dirX(), 1e-12, msg + " dirX");
                    assertEquals(cam.forward().y(), ray.dirY(), 1e-12, msg + " dirY");
                    assertEquals(cam.forward().z(), ray.dirZ(), 1e-12, msg + " dirZ");

                    final FreeOrbitProjection.ScreenPoint back = proj.project(
                        ray.originX(), ray.originY(), ray.originZ()
                    );
                    assertEquals(sx, back.x(), 1e-6, msg + " origin screenX");
                    assertEquals(sy, back.y(), 1e-6, msg + " origin screenY");
                    assertEquals(-FreeOrbitCamera.DEPTH_HALF_EXTENT, back.depth(), 1e-6, msg + " near depth");
                }

                for (int i = 0; i < worldPoints.length; i += 3) {
                    final double wx = worldPoints[i];
                    final double wy = worldPoints[i + 1];
                    final double wz = worldPoints[i + 2];
                    final FreeOrbitProjection.ScreenPoint sp = proj.project(wx, wy, wz);
                    final FreeOrbitProjection.WorldXZ wp = proj.screenToWorldAtY(sp.x(), sp.y(), wy);
                    final String msg = "roundtrip yaw=" + yaw + " pitch=" + pitch + " pt=" + i;
                    assertEquals(wx, wp.x(), 1e-4, msg + " X");
                    assertEquals(wz, wp.z(), 1e-4, msg + " Z");
                }
            }
        }
    }

    @Test
    void visibleBoundsContainAllVisibleViewportPointsAndChunkRegionRanges() {
        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(
                    123.5, 64.25, -87.75, yaw, pitch, 800.0, 600.0, 0.75
                );
                final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
                final double minY = -64.0;
                final double maxY = 320.0;
                final FreeOrbitProjection.VisibleBounds vb = proj.visibleWorldBounds(minY, maxY);
                assertTrue(vb.minX() < vb.maxX());
                assertTrue(vb.minZ() < vb.maxZ());

                final double[] screenCoords = { 0.0, 400.0, 800.0 };
                final double[] screenYCoords = { 0.0, 300.0, 600.0 };
                final double[] depths = { -FreeOrbitCamera.DEPTH_HALF_EXTENT, -100.0, 0.0, 100.0,
                    FreeOrbitCamera.DEPTH_HALF_EXTENT };
                final double[] heights = { minY, 0.0, 64.25, maxY };
                for (final double sx : screenCoords) {
                    for (final double sy : screenYCoords) {
                        final FreeOrbitCamera.Vec3 r = cam.right();
                        final FreeOrbitCamera.Vec3 u = cam.up();
                        final FreeOrbitCamera.Vec3 f = cam.forward();
                        final double vx = (sx - cam.viewportWidth() * 0.5) * cam.blocksPerPixel();
                        final double vy = (cam.viewportHeight() * 0.5 - sy) * cam.blocksPerPixel();
                        for (final double d : depths) {
                            final double px = cam.centerX() + r.x() * vx + u.x() * vy + f.x() * d;
                            final double py = cam.centerY() + r.y() * vx + u.y() * vy + f.y() * d;
                            final double pz = cam.centerZ() + r.z() * vx + u.z() * vy + f.z() * d;
                            if (py >= minY - 1e-6 && py <= maxY + 1e-6) {
                                assertTrue(px >= vb.minX() - 1e-6 && px <= vb.maxX() + 1e-6,
                                    "X outside bounds yaw=" + yaw + " pitch=" + pitch);
                                assertTrue(pz >= vb.minZ() - 1e-6 && pz <= vb.maxZ() + 1e-6,
                                    "Z outside bounds yaw=" + yaw + " pitch=" + pitch);
                                final FreeOrbitProjection.ScreenPoint sp = proj.project(px, py, pz);
                                assertEquals(sx, sp.x(), 1e-6);
                                assertEquals(sy, sp.y(), 1e-6);
                            }
                        }
                        for (final double h : heights) {
                            final FreeOrbitProjection.WorldXZ wp = proj.screenToWorldAtY(sx, sy, h);
                            assertTrue(wp.x() >= vb.minX() - 1e-6 && wp.x() <= vb.maxX() + 1e-6,
                                "projected corner X outside bounds yaw=" + yaw + " pitch=" + pitch);
                            assertTrue(wp.z() >= vb.minZ() - 1e-6 && wp.z() <= vb.maxZ() + 1e-6,
                                "projected corner Z outside bounds yaw=" + yaw + " pitch=" + pitch);
                        }
                    }
                }

                assertEquals((int) Math.floor(vb.minX()), vb.minBlockX());
                assertEquals((int) Math.ceil(vb.maxX()), vb.maxBlockX());
                assertEquals(Math.floorDiv(vb.minBlockX(), 16), vb.minChunkX());
                assertEquals(Math.floorDiv(vb.maxBlockX(), 16), vb.maxChunkX());
                assertEquals(Math.floorDiv(vb.minChunkX(), 16), vb.minRegionX());
                assertEquals(Math.floorDiv(vb.maxChunkX(), 16), vb.maxRegionX());
                assertEquals(Math.floorDiv(vb.minBlockZ(), 16), vb.minChunkZ());
                assertEquals(Math.floorDiv(vb.maxChunkZ(), 16), vb.maxRegionZ());
            }
        }
        // Swapped slab arguments produce the same bounds; zero-height slab is valid.
        final FreeOrbitCamera cam = FreeOrbitCamera.of(123.5, 64.25, -87.75, 37, 30, 800, 600, 0.75);
        final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
        final FreeOrbitProjection.VisibleBounds a = proj.visibleWorldBounds(10, 200);
        final FreeOrbitProjection.VisibleBounds b = proj.visibleWorldBounds(200, 10);
        assertEquals(a, b);
        assertNotNull(proj.visibleWorldBounds(64, 64));
    }

    @Test
    void dynamicDepthHalfExtentCoversVisibleTerrainAtWideZoom() {
        final double minY = FreeOrbitCamera.DEFAULT_TERRAIN_MIN_Y;
        final double maxY = FreeOrbitCamera.DEFAULT_TERRAIN_MAX_Y;
        final double[] pitches = { 15.0, 30.0, 45.0, 60.0, 89.0 };
        final double[] screenXs = { 0.0, VIEW_W * 0.5, VIEW_W };
        final double[] screenYs = { 0.0, VIEW_H * 0.5, VIEW_H };
        for (final double bpp : new double[] { 16.0, 64.0 }) {
            for (final double pitch : pitches) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(
                    0.0, 64.0, 0.0, 37.0, pitch, VIEW_W, VIEW_H, bpp
                );
                final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
                final double depth = cam.depthHalfExtent();
                assertTrue(depth >= FreeOrbitCamera.MIN_DEPTH_HALF_EXTENT,
                    "depth floor bpp=" + bpp + " pitch=" + pitch);
                final float[] m = cam.viewProjectionMatrix();
                for (final double sx : screenXs) {
                    for (final double sy : screenYs) {
                        final FreeOrbitProjection.Ray ray = proj.screenToRay(sx, sy);
                        final FreeOrbitProjection.ScreenPoint origin = proj.project(
                            ray.originX(), ray.originY(), ray.originZ()
                        );
                        assertEquals(-depth, origin.depth(), 1e-4,
                            "near plane depth bpp=" + bpp + " pitch=" + pitch);
                        for (final double h : new double[] { minY, maxY }) {
                            final double t = (h - ray.originY()) / ray.dirY();
                            final double wx = ray.originX() + t * ray.dirX();
                            final double wy = ray.originY() + t * ray.dirY();
                            final double wz = ray.originZ() + t * ray.dirZ();
                            final FreeOrbitProjection.ScreenPoint sp = proj.project(wx, wy, wz);
                            assertTrue(Math.abs(sp.depth()) <= depth + 1e-4,
                                "ground point outside depth window bpp=" + bpp
                                    + " pitch=" + pitch + " depth=" + sp.depth());
                            final double[] clip = mulMatVec(m, wx, wy, wz, 1.0);
                            final double ndcZ = clip[2] / clip[3];
                            assertTrue(Math.abs(ndcZ) <= 1.0 + 1e-4,
                                "ground point clipped in ndcZ bpp=" + bpp
                                    + " pitch=" + pitch + " ndcZ=" + ndcZ);
                        }
                    }
                }
            }
            final FreeOrbitCamera wide = FreeOrbitCamera.of(
                0.0, 64.0, 0.0, 0.0, 45.0, VIEW_W, VIEW_H, bpp
            );
            assertTrue(wide.depthHalfExtent() > FreeOrbitCamera.MIN_DEPTH_HALF_EXTENT,
                "wide zoom bpp=" + bpp + " must grow the depth window");
        }
        final double depth16 = FreeOrbitCamera.of(
            0.0, 64.0, 0.0, 0.0, 15.0, VIEW_W, VIEW_H, 16.0
        ).depthHalfExtent();
        final double depth64 = FreeOrbitCamera.of(
            0.0, 64.0, 0.0, 0.0, 15.0, VIEW_W, VIEW_H, 64.0
        ).depthHalfExtent();
        assertTrue(depth64 > depth16, "depth window grows with zoom-out");
    }

    @Test
    void visibleWorldBoundsRemainBoundedAtLowPitchAndHighZoom() {
        final FreeOrbitCamera cam = FreeOrbitCamera.of(
            123.5, 64.25, -87.75, 37.0, 15.0, VIEW_W, VIEW_H, 64.0
        );
        final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
        final FreeOrbitProjection.VisibleBounds vb = proj.visibleWorldBounds(-64.0, 320.0);
        assertTrue(Double.isFinite(vb.minX()) && Double.isFinite(vb.maxX()));
        assertTrue(Double.isFinite(vb.minZ()) && Double.isFinite(vb.maxZ()));
        final double horizon = FreeOrbitProjection.MAX_VISIBLE_HORIZON_BLOCKS;
        assertTrue(vb.minX() >= cam.centerX() - horizon - 1e-6);
        assertTrue(vb.maxX() <= cam.centerX() + horizon + 1e-6);
        assertTrue(vb.minZ() >= cam.centerZ() - horizon - 1e-6);
        assertTrue(vb.maxZ() <= cam.centerZ() + horizon + 1e-6);
        final long chunksX = (long) vb.maxChunkX() - vb.minChunkX() + 1L;
        final long chunksZ = (long) vb.maxChunkZ() - vb.minChunkZ() + 1L;
        assertTrue(chunksX * chunksZ <= 1_000_000L,
            "visible chunk count must stay bounded, got " + chunksX * chunksZ);
    }

    // ------------------------------------------------------------------
    // Orbit drag / pan / zoom / Lite conversion / MapProjection wiring
    // ------------------------------------------------------------------

    @Test
    void rotatePanAndCursorZoomPreserveExpectedAnchors() {
        final FreeOrbitCamera base = FreeOrbitCamera.of(100.0, 70.0, -50.0, 350.0, 44.0, 1000.0, 700.0, 0.4);
        // Drag right increases yaw and wraps; drag down raises pitch.
        final FreeOrbitCamera rotated = base.rotateByScreenDelta(100.0, 10.0, 0.4);
        assertEquals((350.0 + 40.0) % 360.0, rotated.yawDeg(), 1e-9);
        assertEquals(48.0, rotated.pitchDeg(), 1e-9);
        assertEquals(89.0, base.withPitchDeg(88.0).rotateByScreenDelta(0.0, 1000.0).pitchDeg(), 0.0);
        assertEquals(15.0, base.withPitchDeg(16.0).rotateByScreenDelta(0.0, -1000.0).pitchDeg(), 0.0);
        assertEquals(FreeOrbitCamera.normalizeYawDeg(350.0 + 10.0 * FreeOrbitCamera.DEFAULT_ORBIT_DEGREES_PER_PIXEL),
            base.rotateByScreenDelta(10, 0).yawDeg(), 1e-6);
        assertEquals(10.0 * FreeOrbitCamera.DEFAULT_ORBIT_DEGREES_PER_PIXEL,
            FreeOrbitCamera.of(0, 0, 0, 0, 45, 100, 100, 1).rotateByScreenDelta(10, 0).yawDeg(), 1e-6);

        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(100.0, 70.0, -50.0, yaw, pitch, 1000, 700, 0.4);
                final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
                final double dx = 18.5;
                final double dy = -24.25;
                final FreeOrbitCamera panned = cam.panByScreenDelta(dx, dy);
                final FreeOrbitProjection pannedProj = new FreeOrbitProjection(panned);
                assertEquals(cam.centerY(), panned.centerY(), 0.0);
                final FreeOrbitProjection.ScreenPoint moved = pannedProj.project(cam.centerX(), cam.centerY(), cam.centerZ());
                assertEquals(500.0 - dx, moved.x(), 1e-6, "pan X yaw=" + yaw + " pitch=" + pitch);
                assertEquals(350.0 - dy, moved.y(), 1e-6, "pan Y yaw=" + yaw + " pitch=" + pitch);

                final double cursorX = 812.5;
                final double cursorY = 245.25;
                final FreeOrbitCamera.Vec3 r = cam.right();
                final FreeOrbitCamera.Vec3 u = cam.up();
                final FreeOrbitCamera.Vec3 f = cam.forward();
                final double vx = (cursorX - 500.0) * cam.blocksPerPixel();
                final double vy = (350.0 - cursorY) * cam.blocksPerPixel();
                final double ax = cam.centerX() + r.x() * vx + u.x() * vy;
                final double ay = cam.centerY() + r.y() * vx + u.y() * vy;
                final double az = cam.centerZ() + r.z() * vx + u.z() * vy;
                final FreeOrbitCamera zoomed = cam.zoomAtScreenPoint(cursorX, cursorY, 0.15);
                final FreeOrbitProjection zoomedProj = new FreeOrbitProjection(zoomed);
                final FreeOrbitProjection.ScreenPoint za = zoomedProj.project(ax, ay, az);
                assertEquals(cursorX, za.x(), 1e-6, "zoom anchor X yaw=" + yaw + " pitch=" + pitch);
                assertEquals(cursorY, za.y(), 1e-6, "zoom anchor Y yaw=" + yaw + " pitch=" + pitch);
                // Any point deeper on the same orthographic cursor ray stays pinned too.
                final FreeOrbitProjection.ScreenPoint zaDeep =
                    zoomedProj.project(ax + f.x() * 40.0, ay + f.y() * 40.0, az + f.z() * 40.0);
                assertEquals(cursorX, zaDeep.x(), 1e-6);
                assertEquals(cursorY, zaDeep.y(), 1e-6);
                assertEquals(0.15, zoomed.blocksPerPixel(), 0.0);
            }
        }
        assertThrows(IllegalArgumentException.class, () -> base.zoomAtScreenPoint(0, 0, 0.0));
        assertThrows(IllegalArgumentException.class, () -> base.zoomAtScreenPoint(0, 0, -1.0));
    }

    @Test
    void liteCardinalConversionPreservesContinuity() {
        for (final CardinalYaw yaw : CardinalYaw.values()) {
            final MapProjection lite = MapProjection.oblique25d(256.0, 72.0, -128.0, yaw, 1280.0, 720.0, 0.5);
            final FreeOrbitCamera cam = FreeOrbitCamera.fromLite(lite);
            assertEquals(yaw.screenRotationDegrees(), cam.yawDeg(), 0.0);
            assertEquals(45.0, cam.pitchDeg(), 0.0);
            assertEquals(256.0, cam.centerX(), 0.0);
            assertEquals(72.0, cam.centerY(), 0.0);
            assertEquals(-128.0, cam.centerZ(), 0.0);
            assertEquals(yaw, cam.toCardinalYaw());
            assertSame(cam, FreeOrbitCamera.fromLite(MapProjection.freeOrbit3d(cam)));

            final MapProjection round = cam.toLiteProjection();
            assertEquals(MapProjection.Mode.OBLIQUE_25D, round.mode());
            assertEquals(yaw, round.yaw());
            assertEquals(lite.centerX(), round.centerX(), 0.0);
            assertEquals(lite.centerY(), round.centerY(), 0.0);
            assertEquals(lite.centerZ(), round.centerZ(), 0.0);
            assertEquals(lite.viewportWidth(), round.viewportWidth(), 0.0);
            assertEquals(lite.viewportHeight(), round.viewportHeight(), 0.0);
            assertEquals(lite.blocksPerPixel(), round.blocksPerPixel(), 0.0);

            final FreeOrbitProjection fo = new FreeOrbitProjection(cam);
            final FreeOrbitProjection.ScreenPoint centerPt = fo.project(256.0, 72.0, -128.0);
            assertEquals(640.0, centerPt.x(), 1e-9);
            assertEquals(360.0, centerPt.y(), 1e-9);

            // Exact geometric continuity with Lite's exact45 ObliqueProjection at pitch 45.
            final ObliqueProjection exact = ObliqueProjection.exact45(yaw);
            final double centerU = yaw.worldToRx(256.0, -128.0);
            final double centerV = (yaw.worldToRz(256.0, -128.0) - 72.0) * ObliqueProjection.SQRT2_OVER_2;
            final double[][] pts = {
                { 310.5, 96.0, -82.25 }, { 200.0, 50.0, -150.0 }, { 256.0, 120.0, -64.0 }
            };
            for (final double[] p : pts) {
                final double u = exact.projectU((float) p[0], (float) p[2]);
                final double v = exact.projectV((float) p[0], (float) p[1], (float) p[2]);
                final double lx = 640.0 + (u - centerU) / 0.5;
                final double ly = 360.0 + (v - centerV) / 0.5;
                final FreeOrbitProjection.ScreenPoint sp = fo.project(p[0], p[1], p[2]);
                assertEquals(lx, sp.x(), 1e-2, "exact45 continuity X " + yaw);
                assertEquals(ly, sp.y(), 1e-2, "exact45 continuity Y " + yaw);
            }
        }

        assertEquals(CardinalYaw.NORTH, FreeOrbitCamera.of(0, 0, 0, 44.9, 45, 1, 1, 1).toCardinalYaw());
        assertEquals(CardinalYaw.EAST, FreeOrbitCamera.of(400, 0, 0, 45.1, 45, 1, 1, 1).toCardinalYaw());
        assertEquals(CardinalYaw.EAST, FreeOrbitCamera.of(0, 0, 0, 134.9, 45, 1, 1, 1).toCardinalYaw());
        assertEquals(CardinalYaw.SOUTH, FreeOrbitCamera.of(0, 0, 0, 135.1, 45, 1, 1, 1).toCardinalYaw());
        assertEquals(CardinalYaw.SOUTH, FreeOrbitCamera.of(0, 0, 0, 224.9, 45, 1, 1, 1).toCardinalYaw());
        assertEquals(CardinalYaw.WEST, FreeOrbitCamera.of(0, 0, 0, 225.1, 45, 1, 1, 1).toCardinalYaw());
        assertEquals(CardinalYaw.WEST, FreeOrbitCamera.of(0, 0, 0, 314.9, 45, 1, 1, 1).toCardinalYaw());
        assertEquals(CardinalYaw.NORTH, FreeOrbitCamera.of(0, 0, 0, 315.1, 45, 1, 1, 1).toCardinalYaw());
        assertEquals(CardinalYaw.NORTH, FreeOrbitCamera.of(0, 0, 0, 359.9, 45, 1, 1, 1).toCardinalYaw());

        final FreeOrbitCamera from2d = FreeOrbitCamera.fromLite(
            MapProjection.world2d(10.0, 20.0, 400.0, 300.0, 2.0)
        );
        assertEquals(0.0, from2d.yawDeg(), 0.0);
        assertEquals(45.0, from2d.pitchDeg(), 0.0);
        assertEquals(10.0, from2d.centerX(), 0.0);
        assertEquals(20.0, from2d.centerZ(), 0.0);
    }

    @Test
    void mapProjectionFreeOrbitModeDelegatesCleanly() {
        final FreeOrbitCamera cam = FreeOrbitCamera.of(100.0, 70.0, -50.0, 37.0, 55.0, 1000.0, 700.0, 0.4);
        final FreeOrbitProjection fo = new FreeOrbitProjection(cam);
        final MapProjection proj = MapProjection.freeOrbit3d(cam);
        assertEquals(MapProjection.Mode.FREE_ORBIT_3D, proj.mode());
        assertTrue(proj.isFreeOrbit3d());
        assertFalse(proj.isOblique());
        assertSame(cam, proj.freeOrbitCamera());
        assertSame(cam, proj.freeOrbitProjection().camera());
        assertEquals(100.0, proj.centerX(), 0.0);
        assertEquals(70.0, proj.centerY(), 0.0);
        assertEquals(-50.0, proj.centerZ(), 0.0);
        assertEquals(37.0, proj.yawDeg(), 0.0);
        assertEquals(55.0, proj.pitchDeg(), 0.0);
        assertEquals(37.0f, proj.yawOffsetDegrees(), 0.0f);
        assertEquals(Math.cos(Math.toRadians(55.0)), proj.verticalScale(), 1e-12);
        assertEquals(1000.0 / 2.0, proj.screenCenterX(), 0.0);
        assertEquals(700.0 / 2.0, proj.screenCenterY(), 0.0);

        final FreeOrbitProjection.ScreenPoint sp = fo.project(130.0, 90.0, -20.0);
        final MapProjection.ScreenPoint mp = proj.project(130.0, 90.0, -20.0);
        assertEquals((float) sp.x(), mp.x(), 1e-4f);
        assertEquals((float) sp.y(), mp.y(), 1e-4f);

        final FreeOrbitProjection.WorldXZ w = fo.screenToWorldAtY(812.5, 245.25, 70.0);
        final MapProjection.WorldPoint mw = proj.screenToWorldAtY(812.5, 245.25, 70.0);
        assertEquals(w.x(), mw.x(), 1e-9);
        assertEquals(w.z(), mw.z(), 1e-9);
        final MapProjection.WorldPoint mref = proj.screenToWorldAtReferenceY(812.5, 245.25);
        assertEquals(w.x(), mref.x(), 1e-6);
        assertEquals(w.z(), mref.z(), 1e-6);

        final FreeOrbitCamera panned = cam.panByScreenDelta(20.0, 30.0);
        final MapProjection.WorldPoint panDelta = proj.screenPanToWorldDelta(20.0, 30.0);
        assertEquals(panned.centerX() - cam.centerX(), panDelta.x(), 1e-9);
        assertEquals(panned.centerZ() - cam.centerZ(), panDelta.z(), 1e-9);

        // Cursor-anchored wheel zoom pins the reference-plane point and preserves centerY.
        final double cursorX = 812.0;
        final double cursorY = 245.0;
        final MapProjection.WorldPoint underBefore = proj.screenToWorldAtReferenceY(cursorX, cursorY);
        final MapProjection.WorldPoint newCenter = proj.zoomAnchoredCenter(cursorX, cursorY, 500.0, 350.0, 0.15);
        final MapProjection zoomed = MapProjection.freeOrbit3d(
            newCenter.x(), cam.centerY(), newCenter.z(), cam.yawDeg(), cam.pitchDeg(), 1000.0, 700.0, 0.15
        );
        final MapProjection.ScreenPoint underAfter = zoomed.projectAtReferenceY(underBefore.x(), underBefore.z());
        assertEquals(cursorX, underAfter.x(), 0.05);
        assertEquals(cursorY, underAfter.y(), 0.05);

        final FreeOrbitProjection.VisibleBounds vb = fo.visibleWorldBounds(-64.0, 320.0);
        final MapProjection.WorldBlockBounds wb = proj.visibleWorldBlockBounds(-64.0, 320.0);
        assertEquals(vb.minBlockX(), wb.minX());
        assertEquals(vb.maxBlockX(), wb.maxX());
        assertEquals(vb.minBlockZ(), wb.minZ());
        assertEquals(vb.maxBlockZ(), wb.maxZ());

        final List<MapProjection.ScreenPoint> draped = proj.projectGroundSegment(
            100.0, -50.0, 116.0, -50.0, 8.0, (wx, wz) -> 70.0 + (wx - 100.0)
        );
        assertEquals(3, draped.size());
        assertEquals(fo.project(100.0, 70.0, -50.0).x(), draped.get(0).x(), 1e-3);
        assertEquals(fo.project(108.0, 78.0, -50.0).y(), draped.get(1).y(), 1e-3);
        assertEquals(fo.project(116.0, 86.0, -50.0).x(), draped.get(2).x(), 1e-3);
        assertNotNull(MapProjection.freeOrbit3d(
            100.0, 70.0, -50.0, 37.0, 55.0, 1000.0, 700.0, 0.4
        ).freeOrbitCamera());
    }

    // ------------------------------------------------------------------
    // 3D ray picking: flat ground, overhangs, arches, stairs/slabs, K=1
    // ------------------------------------------------------------------

    private static ChunkShell.Builder newBuilder() {
        return new ChunkShell.Builder(ChunkShell.QualityTier.DEEP, SampleSource.REAL_LIVE, 1L);
    }

    private static void addNode(
        ChunkShell.Builder b, int lx, int lz, int yTop, int thickness,
        ShellShape shape, short meta, byte flags, int top, int side
    ) {
        b.addSegment(lx, lz, yTop, thickness, shape, meta, flags, top, side, 15, 0, 0);
    }

    private static void addGround(ChunkShell.Builder b) {
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                addNode(b, lx, lz, 63, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    GROUND_TOP, GROUND_SIDE);
            }
        }
    }

    private static CompositeColumnView viewWithShell(final ChunkShell shell) {
        final CompositeColumnView view = new CompositeColumnView();
        view.putChunkShell(0, 0, shell);
        return view;
    }

    private static FreeOrbitProjection.PickHit pickAtWorldPoint(
        final FreeOrbitCamera cam, final CompositeColumnView view,
        final double wx, final double wy, final double wz, final int minY, final int maxY
    ) {
        final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
        final FreeOrbitProjection.ScreenPoint sp = proj.project(wx, wy, wz);
        return proj.pickBlock(sp.x(), sp.y(), view, minY, maxY);
    }

    /** Sentinel meaning the targeted assertion does not care about the global shell node index. */
    private static final int ANY_NODE = Integer.MIN_VALUE;

    private static void assertHit(
        final FreeOrbitProjection.PickHit hit,
        final int blockX, final int blockY, final int blockZ,
        final int nodeIndex, final ShellShape shape, final boolean hitQuad,
        final double hitX, final double hitY, final double hitZ,
        final String msg
    ) {
        assertNotNull(hit, msg + " expected hit");
        assertEquals(blockX, hit.blockX(), msg + " blockX");
        assertEquals(blockY, hit.blockY(), msg + " blockY");
        assertEquals(blockZ, hit.blockZ(), msg + " blockZ");
        if (nodeIndex != ANY_NODE) {
            assertEquals(nodeIndex, hit.nodeIndex(), msg + " nodeIndex");
        }
        assertEquals(shape, hit.shape(), msg + " shape");
        assertEquals(hitQuad, hit.hitQuad(), msg + " hitQuad");
        assertEquals(hitX, hit.hitX(), 0.03, msg + " hitX");
        assertEquals(hitY, hit.hitY(), 0.03, msg + " hitY");
        assertEquals(hitZ, hit.hitZ(), 0.03, msg + " hitZ");
    }

    @Test
    void pickBlockOnFlatGroundAndOverhangRoof() {
        final ChunkShell flatShell = buildGroundOnly();
        final CompositeColumnView flat = viewWithShell(flatShell);
        final double[][] groundTargets = {
            { 0.5, 12.5 }, { 8.5, 8.5 }, { 14.7, 0.7 }, { 4.25, 6.75 }
        };
        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(8.0, 72.0, 8.0, yaw, pitch, 1000, 700, 0.1);
                for (final double[] t : groundTargets) {
                    final double wx = t[0];
                    final double wz = t[1];
                    final double wy = 64.0;
                    final FreeOrbitProjection.PickHit hit =
                        pickAtWorldPoint(cam, flat, wx, wy, wz, 40, 90);
                    assertHit(hit, (int) Math.floor(wx), 63, (int) Math.floor(wz),
                        ANY_NODE, ShellShape.FULL_CUBE, false, wx, wy, wz,
                        "ground yaw=" + yaw + " pitch=" + pitch);
                }
            }
        }

        // Overhang: floating roof at y=80 over columns lx 4..7, lz 4..7, air beneath.
        final ChunkShell.Builder ob = newBuilder();
        addGround(ob);
        for (int lz = 4; lz <= 7; lz++) {
            for (int lx = 4; lx <= 7; lx++) {
                addNode(ob, lx, lz, 80, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ROOF_TOP, ROOF_SIDE);
            }
        }
        final CompositeColumnView overhang = viewWithShell(ob.build());
        final double[][] roofTargets = { { 4.5, 4.5 }, { 5.5, 6.5 }, { 7.5, 7.5 }, { 6.25, 5.2 } };
        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(8.0, 72.0, 8.0, yaw, pitch, 1000, 700, 0.1);
                for (final double[] t : roofTargets) {
                    final double wx = t[0];
                    final double wz = t[1];
                    final double wy = 81.0;
                    final FreeOrbitProjection.PickHit hit =
                        pickAtWorldPoint(cam, overhang, wx, wy, wz, 40, 90);
                    assertHit(hit, (int) Math.floor(wx), 80, (int) Math.floor(wz),
                        ANY_NODE, ShellShape.FULL_CUBE, false, wx, wy, wz,
                        "overhang roof yaw=" + yaw + " pitch=" + pitch);
                }
            }
        }

        // Occlusion by overhang: from yaw 0 / pitch 75 the ray toward the ground point
        // (5.5, 64, 0.5) passes through the roof top face at y=81 around (5.5, 81, 5.055).
        final FreeOrbitCamera occ = FreeOrbitCamera.of(8.0, 72.0, 8.0, 0.0, 75.0, 1000, 700, 0.1);
        final FreeOrbitProjection.PickHit occHit =
            pickAtWorldPoint(occ, overhang, 5.5, 64.0, 0.5, 40, 90);
        assertNotNull(occHit);
        assertEquals(80, occHit.blockY());
        assertEquals(5, occHit.blockX());
        assertEquals(5, occHit.blockZ());
        assertEquals(81.0, occHit.hitY(), 0.03);
        assertEquals(5.5, occHit.hitX(), 0.03);
        assertEquals(0.5 + (81.0 - 64.0) * Math.cos(Math.toRadians(75.0))
            / Math.sin(Math.toRadians(75.0)), occHit.hitZ(), 0.05);
        // Without the roof the same ray hits the ground target block.
        final FreeOrbitProjection.PickHit flatHit =
            pickAtWorldPoint(occ, flat, 5.5, 64.0, 0.5, 40, 90);
        assertHit(flatHit, 5, 63, 0, ANY_NODE, ShellShape.FULL_CUBE, false,
            5.5, 64.0, 0.5, "flat contrast");
    }

    private static ChunkShell buildGroundOnly() {
        final ChunkShell.Builder b = newBuilder();
        addGround(b);
        return b.build();
    }

    @Test
    void pickBlockOnArchesAndHollowOpening() {
        final ChunkShell.Builder b = newBuilder();
        addGround(b);
        // Arch at z block 10: pillars at lx 10 and 14 (y 64..71), beam lx 10..14 (y 72..73).
        addNode(b, 10, 10, 71, 8, ShellShape.FULL_CUBE, (short) 0, (byte) 0, ARCH_TOP, ARCH_SIDE);
        addNode(b, 14, 10, 71, 8, ShellShape.FULL_CUBE, (short) 0, (byte) 0, ARCH_TOP, ARCH_SIDE);
        for (int lx = 10; lx <= 14; lx++) {
            addNode(b, lx, 10, 73, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                ARCH_TOP, ARCH_SIDE);
        }
        final CompositeColumnView archView = viewWithShell(b.build());

        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(8.0, 70.0, 8.0, yaw, pitch, 1000, 700, 0.1);
                final String tag = " yaw=" + yaw + " pitch=" + pitch;
                // Beam top face.
                final FreeOrbitProjection.PickHit beam = pickAtWorldPoint(
                    cam, archView, 12.5, 74.0, 10.5, 55, 85
                );
                assertHit(beam, 12, 73, 10, ANY_NODE, ShellShape.FULL_CUBE, false,
                    12.5, 74.0, 10.5, "arch beam top" + tag);

                // Outer pillar face facing the camera (guaranteed unobstructed).
                final FreeOrbitCamera.Vec3 r = cam.right();
                final double tx = -r.z();
                final double tz = r.x();
                double hitX, hitZ;
                int expectedBlockX;
                int expectedBlockZ;
                if (Math.abs(tz) >= Math.abs(tx)) {
                    hitX = 10.5;
                    hitZ = tz >= 0.0 ? 11.0 : 10.0;
                    expectedBlockX = 10;
                    expectedBlockZ = 10;
                } else {
                    hitX = tx >= 0.0 ? 15.0 : 10.0;
                    hitZ = 10.5;
                    expectedBlockX = tx >= 0.0 ? 14 : 10;
                    expectedBlockZ = 10;
                }
                final FreeOrbitProjection.PickHit face = pickAtWorldPoint(
                    cam, archView, hitX, 68.5, hitZ, 55, 85
                );
                assertHit(face, expectedBlockX, 68, expectedBlockZ, ANY_NODE, ShellShape.FULL_CUBE, false,
                    hitX, 68.5, hitZ, "arch outer pillar face" + tag);
            }
        }

        // Hollow arch pass-through: camera South (yaw 0, pitch 45) looks north through the
        // 3-block-wide, 8-block-tall opening between the pillars and hits ground at z=4.5.
        final FreeOrbitCamera passCam = FreeOrbitCamera.of(8.0, 70.0, 8.0, 0.0, 45.0, 1000, 700, 0.1);
        final FreeOrbitProjection.PickHit ground = pickAtWorldPoint(
            passCam, archView, 12.5, 64.0, 4.5, 55, 85
        );
        assertHit(ground, 12, 63, 4, ANY_NODE, ShellShape.FULL_CUBE, false,
            12.5, 64.0, 4.5, "arch hollow opening pass-through");
    }

    private static CompositeColumnView singleNodeView(
        final ShellShape shape, final short meta, final byte flags, final int top, final int side
    ) {
        final ChunkShell.Builder b = newBuilder();
        addNode(b, 2, 2, 64, 1, shape, meta, flags, top, side);
        return viewWithShell(b.build());
    }

    @Test
    void pickBlockOnStairsSlabsSnowAndCutoutPlants() {
        // One isolated node per view so no neighboring feature can occlude the target surface
        // at grazing pitch; the rich multi-layer scene is covered by the brute-force test below.
        final CompositeColumnView stairsView = singleNodeView(
            ShellShape.STAIRS,
            ShellShape.stairsMeta(ShellShape.FACE_NORTH, false, ShellShape.STAIR_STRAIGHT),
            (byte) 0, STEP_TOP, STEP_SIDE
        );
        final CompositeColumnView slabTopView = singleNodeView(
            ShellShape.SLAB_TOP, ShellShape.slabTopMeta(8), (byte) 0, STEP_TOP, STEP_SIDE
        );
        final CompositeColumnView slabBottomView = singleNodeView(
            ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(8), (byte) 0, STEP_TOP, STEP_SIDE
        );
        final CompositeColumnView snowView = singleNodeView(
            ShellShape.SNOW_LAYER, ShellShape.snowLayerMeta(4), (byte) 0, STEP_TOP, STEP_SIDE
        );
        final CompositeColumnView plantView = singleNodeView(
            ShellShape.CROSS_PLANT, ShellShape.crossPlantMeta(16, false),
            (byte) 0, PLANT_TOP, PLANT_SIDE
        );
        final CompositeColumnView fenceView = singleNodeView(
            ShellShape.FENCE_POST,
            ShellShape.fenceMeta(true, false, true, false, ShellShape.FENCE_WOOD),
            (byte) 0, STEP_TOP, STEP_SIDE
        );

        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(8.0, 70.0, 8.0, yaw, pitch, 1000, 700, 0.1);
                final String tag = " yaw=" + yaw + " pitch=" + pitch;
                final double cosYaw = cam.right().x();

                // Stairs high-step top.
                assertHit(pickAtWorldPoint(cam, stairsView, 2.5, 65.0, 2.25, 60, 70),
                    2, 64, 2, ANY_NODE, ShellShape.STAIRS, false, 2.5, 65.0, 2.25, "stairs high" + tag);
                // Stairs low-step top is only unoccluded when the camera is on the south side.
                if (cosYaw >= -1e-9) {
                    assertHit(pickAtWorldPoint(cam, stairsView, 2.5, 64.5, 2.75, 60, 70),
                        2, 64, 2, ANY_NODE, ShellShape.STAIRS, false, 2.5, 64.5, 2.75,
                        "stairs low" + tag);
                }
                // Stairs vertical riser facing south (visible from the south).
                if (cosYaw > 1e-9) {
                    assertHit(pickAtWorldPoint(cam, stairsView, 2.5, 64.75, 2.5, 60, 70),
                        2, 64, 2, ANY_NODE, ShellShape.STAIRS, false, 2.5, 64.75, 2.5,
                        "stairs riser" + tag);
                }
                // Top slab (thickness 8/16 => top at y=65).
                assertHit(pickAtWorldPoint(cam, slabTopView, 2.5, 65.0, 2.5, 60, 70),
                    2, 64, 2, ANY_NODE, ShellShape.SLAB_TOP, false,
                    2.5, 65.0, 2.5, "slab top" + tag);
                // Bottom slab (thickness 8/16 => top at y=64.5).
                assertHit(pickAtWorldPoint(cam, slabBottomView, 2.5, 64.5, 2.5, 60, 70),
                    2, 64, 2, ANY_NODE, ShellShape.SLAB_BOTTOM, false, 2.5, 64.5, 2.5,
                    "slab bottom" + tag);
                // Snow layer (4/16 height => top at y=64.25).
                assertHit(pickAtWorldPoint(cam, snowView, 2.5, 64.25, 2.5, 60, 70),
                    2, 64, 2, ANY_NODE, ShellShape.SNOW_LAYER, false, 2.5, 64.25, 2.5,
                    "snow layer" + tag);
                // Double-sided cutout CROSS_PLANT quad hit (off the shared triangle diagonal
                // where the opaque stem cutout is sampled).
                assertHit(pickAtWorldPoint(cam, plantView, 2.5, 64.3, 2.5, 60, 70),
                    2, 64, 2, ANY_NODE, ShellShape.CROSS_PLANT, true, 2.5, 64.3, 2.5,
                    "cross plant" + tag);
                // Fence post top.
                assertHit(pickAtWorldPoint(cam, fenceView, 2.5, 65.0, 2.5, 60, 70),
                    2, 64, 2, ANY_NODE, ShellShape.FENCE_POST, false, 2.5, 65.0, 2.5,
                    "fence post" + tag);
            }
        }
    }

    @Test
    void pickBlockFallsBackToK1ColumnsAndRespectsScanBounds() {
        final CompositeColumnView view = new CompositeColumnView();
        final CompositeColumnView.K1Column[] cols = new CompositeColumnView.K1Column[256];
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                cols[(lz << 4) | lx] = new CompositeColumnView.K1Column(
                    true, false, (short) 64, GROUND_TOP, GROUND_SIDE, false, 0, 0, 0, 0
                );
            }
        }
        cols[(5 << 4) | 5] = new CompositeColumnView.K1Column(
            true, false, (short) 64, ROOF_TOP, ROOF_SIDE, true, 2, 60, DECK_TOP, 0
        );
        view.putK1Chunk(0, 0, cols);

        for (final double yaw : TEST_YAWS) {
            for (final double pitch : TEST_PITCHES) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(8.0, 72.0, 8.0, yaw, pitch, 1000, 700, 0.1);
                final String tag = " yaw=" + yaw + " pitch=" + pitch;
                final FreeOrbitProjection.PickHit dry = pickAtWorldPoint(
                    cam, view, 2.5, 65.0, 2.5, 0, 100
                );
                assertHit(dry, 2, 64, 2, -1, ShellShape.FULL_CUBE, false,
                    2.5, 65.0, 2.5, "K1 dry" + tag);
                final FreeOrbitProjection.PickHit water = pickAtWorldPoint(
                    cam, view, 5.5, 64.0 + 14.0 / 16.0, 5.5, 0, 100
                );
                assertHit(water, 5, 64, 5, -1, ShellShape.FLUID_SURFACE, false,
                    5.5, 64.0 + 14.0 / 16.0, 5.5, "K1 water" + tag);
            }
        }

        // Authoritative void columns return null.
        final CompositeColumnView voidView = new CompositeColumnView();
        final CompositeColumnView.K1Column[] voidCols = new CompositeColumnView.K1Column[256];
        for (int i = 0; i < 256; i++) {
            voidCols[i] = CompositeColumnView.K1Column.VOID;
        }
        voidView.putK1Chunk(0, 0, voidCols);
        final FreeOrbitCamera cam = FreeOrbitCamera.of(8.0, 72.0, 8.0, 37.0, 45.0, 1000, 700, 0.1);
        assertNull(pickAtWorldPoint(cam, voidView, 8.5, 65.0, 8.5, 0, 100));

        // Scan range bounds and inverted range.
        assertNull(pickAtWorldPoint(cam, view, 2.5, 65.0, 2.5, 0, 40));
        assertNull(pickAtWorldPoint(cam, view, 2.5, 65.0, 2.5, 70, 100));
        final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
        final FreeOrbitProjection.ScreenPoint sp = proj.project(2.5, 65.0, 2.5);
        assertNull(proj.pickBlock(sp.x(), sp.y(), view, 80, 20));
    }

    // ------------------------------------------------------------------
    // DDA vs independent brute-force reference over a rich multi-layer scene
    // ------------------------------------------------------------------

    @Test
    void pickBlockMatchesBruteForceAcrossArbitraryYawAndPitch() {
        final ChunkShell.Builder b = newBuilder();
        addGround(b);
        // Overhang roof at y=80 over lx 2..5, lz 2..5 (two-layer columns with ground).
        for (int lz = 2; lz <= 5; lz++) {
            for (int lx = 2; lx <= 5; lx++) {
                addNode(b, lx, lz, 80, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    ROOF_TOP, ROOF_SIDE);
            }
        }
        // Twin-pillar arch with beam at z=11: pillars lx=10 and 14 (y 64..71), beam lx 10..14 y 72..73.
        addNode(b, 10, 11, 71, 8, ShellShape.FULL_CUBE, (short) 0, (byte) 0, ARCH_TOP, ARCH_SIDE);
        addNode(b, 14, 11, 71, 8, ShellShape.FULL_CUBE, (short) 0, (byte) 0, ARCH_TOP, ARCH_SIDE);
        for (int lx = 10; lx <= 14; lx++) {
            addNode(b, lx, 11, 73, 2, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                ARCH_TOP, ARCH_SIDE);
        }
        // Higher second deck at y=85 over lx 6..9, lz 6..9 (multi-level roofs/overhangs).
        for (int lz = 6; lz <= 9; lz++) {
            for (int lx = 6; lx <= 9; lx++) {
                addNode(b, lx, lz, 85, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                    DECK_TOP, DECK_SIDE);
            }
        }
        // Stairs, slabs, cutout plant, fence, and waterlogged slab in the north-east yard.
        addNode(b, 3, 10, 64, 1, ShellShape.STAIRS,
            ShellShape.stairsMeta(ShellShape.FACE_SOUTH, false, ShellShape.STAIR_STRAIGHT),
            (byte) 0, STEP_TOP, STEP_SIDE);
        addNode(b, 5, 10, 64, 1, ShellShape.SLAB_TOP, ShellShape.slabTopMeta(8),
            (byte) 0, STEP_TOP, STEP_SIDE);
        addNode(b, 7, 10, 64, 1, ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(8),
            (byte) 0, STEP_TOP, STEP_SIDE);
        addNode(b, 8, 10, 64, 1, ShellShape.CROSS_PLANT,
            ShellShape.crossPlantMeta(16, false), (byte) 0, PLANT_TOP, PLANT_SIDE);
        addNode(b, 9, 10, 64, 1, ShellShape.FENCE_POST,
            ShellShape.fenceMeta(true, false, true, false, ShellShape.FENCE_WOOD),
            (byte) 0, STEP_TOP, STEP_SIDE);
        addNode(b, 11, 13, 64, 1, ShellShape.SLAB_BOTTOM, ShellShape.slabBottomMeta(8),
            ChunkShell.FLAG_WATERLOGGED, STEP_TOP, STEP_SIDE);
        final ChunkShell shell = b.build();
        final CompositeColumnView view = viewWithShell(shell);

        final double[] yaws = { 0.0, 37.0, 143.0, 270.0, 315.0 };
        final double[] pitches = { 15.0, 45.0, 75.0, 89.0 };
        int compared = 0;
        int hits = 0;
        for (final double yaw : yaws) {
            for (final double pitch : pitches) {
                final FreeOrbitCamera cam = FreeOrbitCamera.of(8.0, 75.0, 8.0, yaw, pitch, 480, 400, 0.04);
                final FreeOrbitProjection proj = new FreeOrbitProjection(cam);
                for (int gx = 0; gx < 5; gx++) {
                    for (int gy = 0; gy < 4; gy++) {
                        final double sx = 62.37 + gx * 84.72;
                        final double sy = 57.61 + gy * 89.33;
                        final FreeOrbitProjection.PickHit dda = proj.pickBlock(sx, sy, view, 55, 90);
                        final FreeOrbitProjection.PickHit ref =
                            bruteForcePick00(cam, shell, sx, sy, 55, 90);
                        final String msg = "yaw=" + yaw + " pitch=" + pitch
                            + " px=(" + sx + "," + sy + ") dda=" + dda + " ref=" + ref;
                        if (ref == null) {
                            assertNull(dda, msg);
                        } else {
                            assertNotNull(dda, msg);
                            assertEquals(ref.blockX(), dda.blockX(), msg + " blockX");
                            assertEquals(ref.blockY(), dda.blockY(), msg + " blockY");
                            assertEquals(ref.blockZ(), dda.blockZ(), msg + " blockZ");
                            assertEquals(ref.shape(), dda.shape(), msg + " shape");
                            assertEquals(ref.nodeIndex(), dda.nodeIndex(), msg + " node");
                            assertEquals(ref.hitQuad(), dda.hitQuad(), msg + " quad");
                            final double dx = ref.hitX() - dda.hitX();
                            final double dy = ref.hitY() - dda.hitY();
                            final double dz = ref.hitZ() - dda.hitZ();
                            final double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                            assertTrue(dist < 0.05, msg + " hit dist=" + dist);
                            hits++;
                        }
                        compared++;
                    }
                }
            }
        }
        assertEquals(400, compared);
        assertTrue(hits > 100, "expected many surface hits, got " + hits);
    }

    /** Independent reference: intersect the ray against every node in chunk (0,0) with AABB prefilter. */
    private static FreeOrbitProjection.PickHit bruteForcePick00(
        final FreeOrbitCamera cam, final ChunkShell shell, final double sx, final double sy,
        final int minY, final int maxY
    ) {
        final FreeOrbitProjection.Ray ray = new FreeOrbitProjection(cam).screenToRay(sx, sy);
        final float ox = (float) ray.originX();
        final float oy = (float) ray.originY();
        final float oz = (float) ray.originZ();
        final float dx = (float) ray.dirX();
        final float dy = (float) ray.dirY();
        final float dz = (float) ray.dirZ();
        double bestT = Double.POSITIVE_INFINITY;
        FreeOrbitProjection.PickHit best = null;
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                final int start = shell.columnStart((lz << 4) | lx);
                final int end = shell.columnEnd((lz << 4) | lx);
                for (int i = start; i < end; i++) {
                    final int nTop = shell.nodeYTop(i);
                    final int nBot = shell.nodeYBottom(i);
                    if (nBot > maxY || nTop < minY) {
                        continue;
                    }
                    final float aabbT = rayAabb(ox, oy, oz, dx, dy, dz,
                        lx, nBot, lz, lx + 1.0f, nTop + 1.0f, lz + 1.0f);
                    if (aabbT == Float.POSITIVE_INFINITY) {
                        continue;
                    }
                    final byte sId = shell.nodeShapeId(i);
                    final byte flags = shell.nodeFlags(i);
                    if (sId == 0 && (flags & ChunkShell.FLAG_WATERLOGGED) == 0) {
                        final float t = aabbT;
                        if (t < bestT) {
                            bestT = t;
                            final float hx = ox + t * dx;
                            final float hy = oy + t * dy;
                            final float hz = oz + t * dz;
                            final int hitY = Math.max(nBot, Math.min(nTop, (int) Math.floor(hy - 1e-4f)));
                            best = new FreeOrbitProjection.PickHit(lx, hitY, lz, i,
                                ShellShape.FULL_CUBE, hx, hy, hz, false);
                        }
                        continue;
                    }
                    final ShellShape shape = ShellShape.byId(sId & 0xFF);
                    final ShellShapeGeometry.ShapeGeometry geom = ShellShapeGeometry.expand(
                        shape, shell.nodeMeta(i), lx, nBot, nTop, lz,
                        shell.nodeTopArgb(i), shell.nodeSideArgb(i), flags, shell.chunkWaterArgb()
                    );
                    for (final ShellShapeGeometry.SubBox box : geom.boxes()) {
                        final float t = box.rayIntersect(ox, oy, oz, dx, dy, dz);
                        if (t < bestT) {
                            bestT = t;
                            final float hx = ox + t * dx;
                            final float hy = oy + t * dy;
                            final float hz = oz + t * dz;
                            final int hitY = Math.max(nBot, Math.min(nTop, (int) Math.floor(hy - 1e-4f)));
                            best = new FreeOrbitProjection.PickHit(lx, hitY, lz, i, shape, hx, hy, hz, false);
                        }
                    }
                    for (final ShellShapeGeometry.Quad quad : geom.quads()) {
                        final float t = quad.rayIntersect(ox, oy, oz, dx, dy, dz);
                        if (t < bestT) {
                            bestT = t;
                            final float hx = ox + t * dx;
                            final float hy = oy + t * dy;
                            final float hz = oz + t * dz;
                            best = new FreeOrbitProjection.PickHit(lx, nTop, lz, i, shape, hx, hy, hz, true);
                        }
                    }
                }
            }
        }
        return best;
    }

    private static float rayAabb(
        final float ox, final float oy, final float oz,
        final float dx, final float dy, final float dz,
        final float x0, final float y0, final float z0,
        final float x1, final float y1, final float z1
    ) {
        float tMin = 0.0f;
        float tMax = Float.POSITIVE_INFINITY;
        if (Math.abs(dx) < 1e-7f) {
            if (ox < x0 || ox > x1) return Float.POSITIVE_INFINITY;
        } else {
            final float inv = 1.0f / dx;
            float t1 = (x0 - ox) * inv;
            float t2 = (x1 - ox) * inv;
            if (t1 > t2) { final float tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Float.POSITIVE_INFINITY;
        }
        if (Math.abs(dy) < 1e-7f) {
            if (oy < y0 || oy > y1) return Float.POSITIVE_INFINITY;
        } else {
            final float inv = 1.0f / dy;
            float t1 = (y0 - oy) * inv;
            float t2 = (y1 - oy) * inv;
            if (t1 > t2) { final float tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Float.POSITIVE_INFINITY;
        }
        if (Math.abs(dz) < 1e-7f) {
            if (oz < z0 || oz > z1) return Float.POSITIVE_INFINITY;
        } else {
            final float inv = 1.0f / dz;
            float t1 = (z0 - oz) * inv;
            float t2 = (z1 - oz) * inv;
            if (t1 > t2) { final float tmp = t1; t1 = t2; t2 = tmp; }
            if (t1 > tMin) tMin = t1;
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return Float.POSITIVE_INFINITY;
        }
        return tMin;
    }
}
