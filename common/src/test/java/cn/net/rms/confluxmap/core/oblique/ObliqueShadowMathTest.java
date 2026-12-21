package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Verifies the tight orthographic light-space projection used for Full Mode 3D shadows:
 * every AABB corner lands inside {@code [-1, 1]^3}, bounds are covered tightly, the matrix is
 * column-major with an affine bottom row, and sub-texel camera pans keep the matrix stable via
 * texel-grid snapping.
 */
class ObliqueShadowMathTest {
    private static double[] clip(final float[] m, final double x, final double y, final double z) {
        return new double[] {
            m[0] * x + m[4] * y + m[8] * z + m[12],
            m[1] * x + m[5] * y + m[9] * z + m[13],
            m[2] * x + m[6] * y + m[10] * z + m[14],
            m[3] * x + m[7] * y + m[11] * z + m[15]
        };
    }

    private static void assertAllCornersInside(
        final float[] m,
        final FreeOrbitProjection.WorldBounds bounds,
        final String msg
    ) {
        for (int i = 0; i < 16; i++) {
            assertTrue(Float.isFinite(m[i]), msg + ": non-finite matrix entry " + i);
        }
        // Affine orthographic matrix: bottom row (0, 0, 0, 1), clip w = 1.
        assertEquals(0.0f, m[3], 0.0f, msg);
        assertEquals(0.0f, m[7], 0.0f, msg);
        assertEquals(0.0f, m[11], 0.0f, msg);
        assertEquals(1.0f, m[15], 0.0f, msg);
        for (int ci = 0; ci < 8; ci++) {
            final double px = ((ci & 1) == 0) ? bounds.minX() : bounds.maxX();
            final double py = ((ci & 2) == 0) ? bounds.minY() : bounds.maxY();
            final double pz = ((ci & 4) == 0) ? bounds.minZ() : bounds.maxZ();
            final double[] c = clip(m, px, py, pz);
            final String cornerMsg = msg + " corner " + ci + " ndc=(" + c[0] + "," + c[1] + "," + c[2] + ")";
            assertEquals(1.0, c[3], 1e-6, cornerMsg + " w");
            assertTrue(c[0] >= -1.0001 && c[0] <= 1.0001, cornerMsg + " x");
            assertTrue(c[1] >= -1.0001 && c[1] <= 1.0001, cornerMsg + " y");
            assertTrue(c[2] >= -1.0001 && c[2] <= 1.0001, cornerMsg + " z");
        }
    }

    @Test
    void allAabbCornersProjectInsideClipCubeAcrossDirectionsAndSizes() {
        final FreeOrbitProjection.WorldBounds[] boundsCases = {
            new FreeOrbitProjection.WorldBounds(-32, 48, 40, 96, -64, -8),
            new FreeOrbitProjection.WorldBounds(-200, -150, -64, 320, 100, 190),
            new FreeOrbitProjection.WorldBounds(0, 16, 0, 1, 0, 16),
            new FreeOrbitProjection.WorldBounds(-4096, 4096, -64, 384, -4096, 4096)
        };
        final float[][] sunDirs = {
            { 0.84f, 0.49f, 0.23f },     // morning
            { 0.00f, 0.98f, 0.20f },     // noon
            { -0.48f, 0.85f, 0.22f },    // afternoon
            { 0.0f, 1.0f, 0.0f },        // straight down (basis fallback)
            { 0.0f, -1.0f, 0.0f },       // straight up
            { 1.0f, 0.0f, 0.0f },        // horizontal
            { 0.9f, 0.05f, 0.1f },       // grazing low sun
            { 0.3f, 0.6f, -0.7f }        // oblique, not normalized
        };
        final int[] sizes = { 512, 1024, 2048, 4096 };

        for (final FreeOrbitProjection.WorldBounds bounds : boundsCases) {
            for (final float[] dir : sunDirs) {
                for (final int size : sizes) {
                    final float[] m = ObliqueShadowMath.computeLightViewProj(
                        bounds, dir[0], dir[1], dir[2], size
                    );
                    final String msg = "bounds=" + bounds + " dir=" + dir[0] + "," + dir[1]
                        + "," + dir[2] + " size=" + size;
                    assertAllCornersInside(m, bounds, msg);
                    // Tight fit: at least one corner nearly touches the clip cube.
                    final double maxAbs = ObliqueShadowMath.maxAbsNdc(m, bounds);
                    assertTrue(maxAbs <= 1.0001, msg + " maxAbs=" + maxAbs);
                    assertTrue(maxAbs > 0.97, msg + " matrix should tightly fit bounds, maxAbs=" + maxAbs);
                }
            }
        }
    }

    @Test
    void depthOrderingIsMonotonicAlongLightDirection() {
        // Looking from a fixed direction, a point further along the light travel (-sunDir)
        // must have a larger ndcZ (nearer to +1 far plane) than a point closer to the light.
        final float sx = 0.6f;
        final float sy = 0.7f;
        final float sz = 0.3f;
        final FreeOrbitProjection.WorldBounds bounds =
            new FreeOrbitProjection.WorldBounds(0, 32, 64, 96, 0, 32);
        final float[] m = ObliqueShadowMath.computeLightViewProj(bounds, sx, sy, sz, 2048);
        final double len = Math.sqrt(sx * sx + sy * sy + sz * sz);
        final double[] sunDir = { sx / len, sy / len, sz / len };
        final double baseX = 16.0, baseY = 80.0, baseZ = 16.0;
        final double[] nearPoint = clip(m, baseX, baseY, baseZ);
        final double[] farPoint = clip(
            m,
            baseX - sunDir[0] * 10.0,
            baseY - sunDir[1] * 10.0,
            baseZ - sunDir[2] * 10.0
        );
        assertTrue(farPoint[2] > nearPoint[2],
            "moving away from light must increase ndcZ: near=" + nearPoint[2]
                + " far=" + farPoint[2]);
        assertEquals(1.0, nearPoint[3], 0.0);
    }

    @Test
    void texelSnappingKeepsMatrixStableUnderSmallPan() {
        final FreeOrbitProjection.WorldBounds base =
            new FreeOrbitProjection.WorldBounds(-20, 20, 50, 80, -30, 10);
        final int size = 2048;
        final float sx = 0.5f, sy = 0.7f, sz = 0.3f;
        final float[] m0 = ObliqueShadowMath.computeLightViewProj(base, sx, sy, sz, size);

        // Pan by a sub-texel world offset (texel ~= 0.035 blocks for a ~70-block extent / 2048).
        final double panX = 0.002;
        final double panZ = -0.003;
        final FreeOrbitProjection.WorldBounds panned = new FreeOrbitProjection.WorldBounds(
            base.minX() + panX, base.maxX() + panX,
            base.minY(), base.maxY(),
            base.minZ() + panZ, base.maxZ() + panZ
        );
        final float[] m1 = ObliqueShadowMath.computeLightViewProj(panned, sx, sy, sz, size);
        for (int i = 0; i < 16; i++) {
            assertEquals(m0[i], m1[i], 1e-5f, "matrix entry " + i + " must be stable under sub-texel pan");
        }

        // A second tiny pan in the opposite direction also stays snapped to the same texel grid.
        final FreeOrbitProjection.WorldBounds panned2 = new FreeOrbitProjection.WorldBounds(
            base.minX() - 0.0015, base.maxX() - 0.0015,
            base.minY(), base.maxY(),
            base.minZ() + 0.001, base.maxZ() + 0.001
        );
        final float[] m2 = ObliqueShadowMath.computeLightViewProj(panned2, sx, sy, sz, size);
        for (int i = 0; i < 16; i++) {
            assertEquals(m0[i], m2[i], 1e-5f, "matrix entry " + i + " stable for reverse tiny pan");
        }
        // Panned bounds still fully inside the (unchanged) clip cube.
        assertAllCornersInside(m0, panned, "panned bounds with base matrix");
        assertAllCornersInside(m2, panned2, "panned bounds with panned matrix");

        // A large pan (many texels) must update the projection.
        final FreeOrbitProjection.WorldBounds far = new FreeOrbitProjection.WorldBounds(
            base.minX() + 12.0, base.maxX() + 12.0,
            base.minY(), base.maxY(),
            base.minZ() + 9.0, base.maxZ() + 9.0
        );
        final float[] mFar = ObliqueShadowMath.computeLightViewProj(far, sx, sy, sz, size);
        boolean differs = false;
        for (int i = 0; i < 16; i++) {
            if (Math.abs(m0[i] - mFar[i]) > 1e-4f) {
                differs = true;
                break;
            }
        }
        assertTrue(differs, "large pan must change the light-space matrix");
        assertAllCornersInside(mFar, far, "far panned bounds");
    }

    @Test
    void overloadsAndNormalizationAgree() {
        final FreeOrbitProjection.WorldBounds bounds =
            new FreeOrbitProjection.WorldBounds(-16, 32, 0, 64, -48, 16);
        final float sx = 0.4f, sy = 0.8f, sz = -0.2f;
        final float[] viaRecord = ObliqueShadowMath.computeLightViewProj(bounds, sx, sy, sz, 2048);
        final float[] viaArray = ObliqueShadowMath.computeLightViewProj(
            new double[] { -16, 32, 0, 64, -48, 16 }, sx, sy, sz, 2048
        );
        final float[] viaScalars = ObliqueShadowMath.computeLightViewProj(
            -16, 32, 0, 64, -48, 16, sx, sy, sz, 2048
        );
        assertArrayEquals(viaRecord, viaArray, 0.0f);
        assertArrayEquals(viaRecord, viaScalars, 0.0f);
        assertArrayEquals(viaRecord, ObliqueShadowMath.lightViewProj(bounds, sx, sy, sz, 2048), 0.0f);
        assertArrayEquals(viaRecord, ObliqueShadowMath.lightViewProj(
            new double[] { -16, 32, 0, 64, -48, 16 }, sx, sy, sz, 2048), 0.0f);

        // Scaling the sun direction must not change the matrix (normalized internally).
        final float[] scaled = ObliqueShadowMath.computeLightViewProj(bounds, sx * 7.5f, sy * 7.5f, sz * 7.5f, 2048);
        assertArrayEquals(viaRecord, scaled, 1e-5f);
        final float[] viaDoubleDir = ObliqueShadowMath.computeLightViewProj(
            bounds, new double[] { -0.4, -0.8, 0.2 }, 2048
        );
        // Opposite direction uses the other basis orientation but still covers bounds inside clip cube.
        assertAllCornersInside(viaDoubleDir, bounds, "double[] opposite direction");

        // WorldBounds normalizes reversed extents and array factories.
        final FreeOrbitProjection.WorldBounds reversed =
            new FreeOrbitProjection.WorldBounds(32, -16, 64, 0, 16, -48);
        assertEquals(bounds, reversed);
        assertEquals(bounds, FreeOrbitProjection.WorldBounds.of(bounds.toArray()));
    }

    @Test
    void invalidArgumentsAreRejected() {
        final FreeOrbitProjection.WorldBounds bounds =
            new FreeOrbitProjection.WorldBounds(0, 1, 0, 1, 0, 1);
        assertThrows(IllegalArgumentException.class,
            () -> ObliqueShadowMath.computeLightViewProj(bounds, 0f, 1f, 0f, 1));
        assertThrows(IllegalArgumentException.class,
            () -> ObliqueShadowMath.computeLightViewProj(bounds, 0f, 0f, 0f, 2048));
        assertThrows(IllegalArgumentException.class,
            () -> ObliqueShadowMath.computeLightViewProj(bounds, Float.NaN, 1f, 0f, 2048));
        assertThrows(IllegalArgumentException.class,
            () -> ObliqueShadowMath.computeLightViewProj((FreeOrbitProjection.WorldBounds) null, 0f, 1f, 0f, 2048));
        assertThrows(IllegalArgumentException.class,
            () -> ObliqueShadowMath.computeLightViewProj(new double[] { 0, 1 }, 0f, 1f, 0f, 2048));
        assertThrows(IllegalArgumentException.class,
            () -> new FreeOrbitProjection.WorldBounds(0, Double.NaN, 0, 1, 0, 1));
    }
}
