package cn.net.rms.confluxmap.core.oblique;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * Verifies the exact std140 little-endian byte offsets of the 288-byte {@code ObliqueFrame}
 * UBO and 16-byte {@code ObliqueDraw} UBO against the shared Wave A/B layout contract.
 */
class ObliqueUniformsTest {
    private static float leFloat(final byte[] raw, final int byteOffset) {
        return ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getFloat(byteOffset);
    }

    private static float[] matrix(final float base) {
        final float[] m = new float[16];
        for (int i = 0; i < 16; i++) {
            m[i] = base + i * 0.25f;
        }
        return m;
    }

    @Test
    void packFrameWritesExactStd140OffsetsInLittleEndian() {
        final float[] viewProj = matrix(1.0f);
        final float[] lightViewProj = matrix(-10.0f);
        final ContinuousSun.State sun = ContinuousSun.atHour(7.25);
        final float shadowBias = 0.0125f;
        final float fogDensity = 0.35f;
        final float fogStartDist = 64.5f;
        final float fogEndDist = 512.25f;
        final float camX = -123.5f;
        final float camY = 71.25f;
        final float camZ = 456.75f;
        final float pitchRad = 0.7853982f;
        final int shadowSize = 2048;
        final float timeSeconds = 42.5f;
        final float seaLevelY = 63.0f;
        final float blocksPerPixel = 1.5f;

        // Deliberately use a default BIG_ENDIAN buffer prefilled with garbage; the packer must
        // still write little-endian and overwrite the whole 288-byte block.
        final ByteBuffer dst = ByteBuffer.allocate(ObliqueUniforms.FRAME_UBO_BYTES);
        final byte[] fill = new byte[ObliqueUniforms.FRAME_UBO_BYTES];
        java.util.Arrays.fill(fill, (byte) 0x5A);
        dst.put(fill);
        dst.position(0);
        assertEquals(ByteOrder.BIG_ENDIAN, dst.order());

        ObliqueUniforms.packFrame(
            dst, viewProj, lightViewProj, sun,
            shadowBias, fogDensity, fogStartDist, fogEndDist,
            camX, camY, camZ, pitchRad,
            true, shadowSize, true,
            timeSeconds, seaLevelY, blocksPerPixel
        );
        // Caller buffer byte order and position must not be mutated.
        assertEquals(ByteOrder.BIG_ENDIAN, dst.order());
        assertEquals(0, dst.position());

        final byte[] raw = new byte[ObliqueUniforms.FRAME_UBO_BYTES];
        dst.duplicate().order(ByteOrder.LITTLE_ENDIAN).get(raw);

        assertEquals(288, ObliqueUniforms.FRAME_UBO_BYTES);
        assertEquals(16, ObliqueUniforms.DRAW_UBO_BYTES);

        // [0..63] mat4 uViewProj
        for (int i = 0; i < 16; i++) {
            assertEquals(viewProj[i], leFloat(raw, 0 + i * 4), 0.0f, "uViewProj[" + i + "]");
        }
        // [64..127] mat4 uLightViewProj
        for (int i = 0; i < 16; i++) {
            assertEquals(lightViewProj[i], leFloat(raw, 64 + i * 4), 0.0f, "uLightViewProj[" + i + "]");
        }
        // [128..143] vec4 uSunDirStrength (pre-normalized unit vector)
        assertEquals(sun.dirX(), leFloat(raw, 128), 1e-5f, "uSunDirStrength.x");
        assertEquals(sun.dirY(), leFloat(raw, 132), 1e-5f, "uSunDirStrength.y");
        assertEquals(sun.dirZ(), leFloat(raw, 136), 1e-5f, "uSunDirStrength.z");
        assertEquals(sun.shadowStrength(), leFloat(raw, 140), 0.0f, "uSunDirStrength.w");
        // [144..159] vec4 uSunColor (rgb, shadowBias)
        assertEquals(sun.sunR(), leFloat(raw, 144), 0.0f, "uSunColor.r");
        assertEquals(sun.sunG(), leFloat(raw, 148), 0.0f, "uSunColor.g");
        assertEquals(sun.sunB(), leFloat(raw, 152), 0.0f, "uSunColor.b");
        assertEquals(shadowBias, leFloat(raw, 156), 0.0f, "uSunColor.w");
        // [160..175] vec4 uAmbientColor (rgb, nightFactor)
        assertEquals(sun.ambientR(), leFloat(raw, 160), 0.0f, "uAmbientColor.r");
        assertEquals(sun.ambientG(), leFloat(raw, 164), 0.0f, "uAmbientColor.g");
        assertEquals(sun.ambientB(), leFloat(raw, 168), 0.0f, "uAmbientColor.b");
        assertEquals(sun.nightFactor(), leFloat(raw, 172), 0.0f, "uAmbientColor.w");
        // [176..191] vec4 uFogColorDensity (rgb, fogDensity)
        assertEquals(sun.fogR(), leFloat(raw, 176), 0.0f, "uFogColorDensity.r");
        assertEquals(sun.fogG(), leFloat(raw, 180), 0.0f, "uFogColorDensity.g");
        assertEquals(sun.fogB(), leFloat(raw, 184), 0.0f, "uFogColorDensity.b");
        assertEquals(fogDensity, leFloat(raw, 188), 0.0f, "uFogColorDensity.w");
        // [192..207] vec4 uCameraPosPitch
        assertEquals(camX, leFloat(raw, 192), 0.0f, "uCameraPosPitch.x");
        assertEquals(camY, leFloat(raw, 196), 0.0f, "uCameraPosPitch.y");
        assertEquals(camZ, leFloat(raw, 200), 0.0f, "uCameraPosPitch.z");
        assertEquals(pitchRad, leFloat(raw, 204), 0.0f, "uCameraPosPitch.w");
        // [208..223] vec4 uClipParams
        assertEquals(1.0f, leFloat(raw, 208), 0.0f, "uClipParams.x (isZZeroToOne=true)");
        assertEquals(1.0f / 2048.0f, leFloat(raw, 212), 0.0f, "uClipParams.y (1/shadowSize)");
        assertEquals(1.0f, leFloat(raw, 216), 0.0f, "uClipParams.z (shadowsEnabled=true)");
        assertEquals(fogStartDist, leFloat(raw, 220), 0.0f, "uClipParams.w (fogStartDist)");
        // [224..239] vec4 uGlowFogEnd
        assertEquals(sun.glowR(), leFloat(raw, 224), 0.0f, "uGlowFogEnd.r");
        assertEquals(sun.glowG(), leFloat(raw, 228), 0.0f, "uGlowFogEnd.g");
        assertEquals(sun.glowB(), leFloat(raw, 232), 0.0f, "uGlowFogEnd.b");
        assertEquals(fogEndDist, leFloat(raw, 236), 0.0f, "uGlowFogEnd.w (fogEndDist)");
        // [240..255] vec4 uAtmosParams
        assertEquals(timeSeconds, leFloat(raw, 240), 0.0f, "uAtmosParams.x (timeSeconds)");
        assertEquals(seaLevelY, leFloat(raw, 244), 0.0f, "uAtmosParams.y (seaLevelY)");
        assertEquals(sun.warmFactor(), leFloat(raw, 248), 0.0f, "uAtmosParams.z (warmFactor)");
        assertEquals(blocksPerPixel, leFloat(raw, 252), 0.0f, "uAtmosParams.w (blocksPerPixel)");
        // [256..271] vec4 uSkyZenithExposure
        assertEquals(sun.zenithR(), leFloat(raw, 256), 0.0f, "uSkyZenithExposure.r");
        assertEquals(sun.zenithG(), leFloat(raw, 260), 0.0f, "uSkyZenithExposure.g");
        assertEquals(sun.zenithB(), leFloat(raw, 264), 0.0f, "uSkyZenithExposure.b");
        assertEquals(sun.exposure(), leFloat(raw, 268), 0.0f, "uSkyZenithExposure.w");
        // [272..287] vec4 uShadowTintGround
        assertEquals(sun.shadowTintR(), leFloat(raw, 272), 0.0f, "uShadowTintGround.r");
        assertEquals(sun.shadowTintG(), leFloat(raw, 276), 0.0f, "uShadowTintGround.g");
        assertEquals(sun.shadowTintB(), leFloat(raw, 280), 0.0f, "uShadowTintGround.b");
        assertEquals(sun.groundBounceScale(), leFloat(raw, 284), 0.0f, "uShadowTintGround.w");

        // Big-endian sanity: 1.0f must actually be stored little-endian (00 00 80 3F).
        assertEquals(0x00, raw[208] & 0xFF);
        assertEquals(0x00, raw[209] & 0xFF);
        assertEquals(0x80, raw[210] & 0xFF);
        assertEquals(0x3F, raw[211] & 0xFF);
    }

    @Test
    void packFrameBooleanAndDepthFlagsPackAsZeroOrOne() {
        final ContinuousSun.State sun = ContinuousSun.atHour(0.0);
        final float[] view = matrix(0.0f);
        final float[] light = matrix(0.0f);
        final ByteBuffer dst = ObliqueUniforms.newFrameBuffer();
        ObliqueUniforms.packFrame(
            dst, view, light, sun,
            0.25f, 0.1f, 12.0f, 300.0f,
            1f, 2f, 3f, -0.5f,
            false, 1024, false
        );
        final byte[] raw = new byte[ObliqueUniforms.FRAME_UBO_BYTES];
        dst.duplicate().order(ByteOrder.LITTLE_ENDIAN).get(raw);
        assertEquals(0.0f, leFloat(raw, 208), 0.0f, "isZZeroToOne=false -> 0.0");
        assertEquals(1.0f / 1024.0f, leFloat(raw, 212), 0.0f, "1/shadowSize");
        assertEquals(0.0f, leFloat(raw, 216), 0.0f, "shadowsEnabled=false -> 0.0");
        assertEquals(sun.nightFactor(), leFloat(raw, 172), 0.0f);
        assertEquals(12.0f, leFloat(raw, 220), 0.0f);
        assertEquals(300.0f, leFloat(raw, 236), 0.0f);
        assertEquals(0.0f, leFloat(raw, 240), 0.0f, "default timeSeconds");
        assertEquals(63.0f, leFloat(raw, 244), 0.0f, "default seaLevelY");
        assertEquals(1.0f, leFloat(raw, 252), 0.0f, "default blocksPerPixel");
    }

    @Test
    void packDrawWritesExact16ByteLayout() {
        final ByteBuffer dst = ByteBuffer.allocate(ObliqueUniforms.DRAW_UBO_BYTES);
        final byte[] fill = new byte[ObliqueUniforms.DRAW_UBO_BYTES];
        java.util.Arrays.fill(fill, (byte) 0x33);
        dst.put(fill);
        dst.position(0);

        ObliqueUniforms.packDraw(dst, -32.5f, 64.0f, 112.25f);

        assertEquals(ByteOrder.BIG_ENDIAN, dst.order(), "packer must not mutate dst order");
        assertEquals(0, dst.position(), "packer must not mutate dst position");
        final byte[] raw = new byte[ObliqueUniforms.DRAW_UBO_BYTES];
        dst.duplicate().order(ByteOrder.LITTLE_ENDIAN).get(raw);
        assertEquals(-32.5f, leFloat(raw, 0), 0.0f, "uChunkOrigin.x");
        assertEquals(64.0f, leFloat(raw, 4), 0.0f, "uChunkOrigin.y");
        assertEquals(112.25f, leFloat(raw, 8), 0.0f, "uChunkOrigin.z");
        assertEquals(0.0f, leFloat(raw, 12), 0.0f, "uChunkOrigin.w must be 0");

        // Little-endian byte pattern for 1.0f in raw bytes at offset 4.
        ObliqueUniforms.packDraw(dst, 0.0f, 1.0f, 0.0f);
        dst.duplicate().order(ByteOrder.LITTLE_ENDIAN).get(raw);
        assertEquals(0x00, raw[4] & 0xFF);
        assertEquals(0x00, raw[5] & 0xFF);
        assertEquals(0x80, raw[6] & 0xFF);
        assertEquals(0x3F, raw[7] & 0xFF);
    }

    @Test
    void invalidArgumentsAreRejected() {
        final ContinuousSun.State sun = ContinuousSun.atHour(12.0);
        final float[] m = new float[16];
        final ByteBuffer big = ByteBuffer.allocate(ObliqueUniforms.FRAME_UBO_BYTES);
        assertThrows(NullPointerException.class, () -> ObliqueUniforms.packFrame(
            null, m, m, sun, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, false, 2048, true));
        assertThrows(NullPointerException.class, () -> ObliqueUniforms.packFrame(
            big, m, m, null, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, false, 2048, true));
        assertThrows(IllegalArgumentException.class, () -> ObliqueUniforms.packFrame(
            big, new float[15], m, sun, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, false, 2048, true));
        assertThrows(IllegalArgumentException.class, () -> ObliqueUniforms.packFrame(
            big, m, new float[10], sun, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, false, 2048, true));
        assertThrows(IllegalArgumentException.class, () -> ObliqueUniforms.packFrame(
            big, m, m, sun, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, false, 0, true));
        assertThrows(IllegalArgumentException.class, () -> ObliqueUniforms.packFrame(
            ByteBuffer.allocate(ObliqueUniforms.FRAME_UBO_BYTES - 1), m, m, sun,
            0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, false, 2048, true));
        assertThrows(NullPointerException.class, () -> ObliqueUniforms.packDraw(null, 0f, 0f, 0f));
        assertThrows(IllegalArgumentException.class,
            () -> ObliqueUniforms.packDraw(ByteBuffer.allocate(15), 0f, 0f, 0f));
    }
}
