package cn.net.rms.confluxmap.mc.oblique.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.BlockTextureRegistry;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java unit tests for {@link BlockAtlasUvTable}: 256x128 2-texel-per-slot layout across row
 * boundaries, inward 16-bit quantization matching GLSL {@code fetchSpriteRect}, RGBA/ARGB parity,
 * out-of-range guards, and zero clearing.
 */
class BlockAtlasUvTableTest {

    private static float[] decodeShaderRect(final ByteBuffer rgba, final int slotId) {
        final int row = slotId >> 7;
        final int col = (slotId & 127) << 1;
        final int off0 = (row * BlockAtlasUvTable.WIDTH + col) * 4;
        final int off1 = (row * BlockAtlasUvTable.WIDTH + col + 1) * 4;
        final int r0 = rgba.get(off0) & 0xFF;
        final int g0 = rgba.get(off0 + 1) & 0xFF;
        final int b0 = rgba.get(off0 + 2) & 0xFF;
        final int a0 = rgba.get(off0 + 3) & 0xFF;
        final int r1 = rgba.get(off1) & 0xFF;
        final int g1 = rgba.get(off1 + 1) & 0xFF;
        final int b1 = rgba.get(off1 + 2) & 0xFF;
        final int a1 = rgba.get(off1 + 3) & 0xFF;
        final float u0 = (r0 * 256.0f + g0) / 65535.0f;
        final float v0 = (b0 * 256.0f + a0) / 65535.0f;
        final float du = (r1 * 256.0f + g1) / 65535.0f;
        final float dv = (b1 * 256.0f + a1) / 65535.0f;
        return new float[] { u0, v0, du, dv };
    }

    @Test
    void writeSlotPacksInwardQuantizedUvsAcrossRowBoundariesWithBufferParity() {
        final BlockAtlasUvTable table = new BlockAtlasUvTable();
        assertEquals(256, BlockAtlasUvTable.WIDTH);
        assertEquals(128, BlockAtlasUvTable.HEIGHT);
        assertEquals(16383, BlockTextureRegistry.MAX_SLOTS);

        final int[] testSlots = { 1, 127, 128, 4096, BlockTextureRegistry.MAX_SLOTS };
        final float[][] rects = {
            { 1.0f / 1024.0f, 3.0f / 512.0f, 16.0f / 1024.0f, 16.0f / 512.0f },
            { 0.123456f, 0.234567f, 0.03125f, 0.0625f },
            { 0.500001f, 0.749999f, 16.0f / 2048.0f, 16.0f / 2048.0f },
            { 0.0f, 0.0f, 1.0f, 1.0f },
            { 0.9375f, 0.875f, 0.0625f, 0.125f }
        };

        for (int i = 0; i < testSlots.length; i++) {
            table.writeSlot(testSlots[i], rects[i][0], rects[i][1], rects[i][2], rects[i][3]);
        }

        final ByteBuffer rgba = table.rgbaBytes();
        final int[] argb = table.argbPixels();
        assertEquals(BlockAtlasUvTable.RGBA_BYTES, rgba.remaining());
        assertEquals(BlockAtlasUvTable.WIDTH * BlockAtlasUvTable.HEIGHT, argb.length);

        final float tol = 2.0f / 65535.0f;
        for (int i = 0; i < testSlots.length; i++) {
            final float u0 = rects[i][0];
            final float v0 = rects[i][1];
            final float du = rects[i][2];
            final float dv = rects[i][3];
            final float[] decoded = decodeShaderRect(rgba, testSlots[i]);
            // Inward quantization must never round outside [u0, u0+du] x [v0, v0+dv].
            assertTrue(decoded[0] >= u0 - 1e-7f, "u0 must round inward at slot " + testSlots[i]);
            assertTrue(decoded[1] >= v0 - 1e-7f, "v0 must round inward at slot " + testSlots[i]);
            assertTrue(decoded[0] + decoded[2] <= u0 + du + 1e-7f, "u1 must round inward at slot " + testSlots[i]);
            assertTrue(decoded[1] + decoded[3] <= v0 + dv + 1e-7f, "v1 must round inward at slot " + testSlots[i]);
            assertEquals(u0, decoded[0], tol, "u0 precision at slot " + testSlots[i]);
            assertEquals(v0, decoded[1], tol, "v0 precision at slot " + testSlots[i]);
            assertEquals(du, decoded[2], tol, "du precision at slot " + testSlots[i]);
            assertEquals(dv, decoded[3], tol, "dv precision at slot " + testSlots[i]);
        }

        // Verify exact byte-for-byte parity between RGBA8 ByteBuffer and ARGB int[] view.
        for (int px = 0; px < argb.length; px++) {
            final int packed = argb[px];
            final int off = px << 2;
            assertEquals((packed >>> 16) & 0xFF, rgba.get(off) & 0xFF, "R parity at pixel " + px);
            assertEquals((packed >>> 8) & 0xFF, rgba.get(off + 1) & 0xFF, "G parity at pixel " + px);
            assertEquals(packed & 0xFF, rgba.get(off + 2) & 0xFF, "B parity at pixel " + px);
            assertEquals((packed >>> 24) & 0xFF, rgba.get(off + 3) & 0xFF, "A parity at pixel " + px);
        }
    }

    @Test
    void writeSlotIgnoresOutOfRangeIdsAndClearToZeroResetsTable() {
        final BlockAtlasUvTable table = new BlockAtlasUvTable();
        assertFalse(table.clearToZero(), "Empty table clearToZero should report no upload needed");

        table.writeSlot(0, 0.1f, 0.1f, 0.1f, 0.1f);
        table.writeSlot(-1, 0.1f, 0.1f, 0.1f, 0.1f);
        table.writeSlot(BlockTextureRegistry.MAX_SLOTS + 1, 0.1f, 0.1f, 0.1f, 0.1f);
        for (final int px : table.argbPixels()) {
            assertEquals(0, px, "Out-of-range writeSlot calls must not modify table");
        }
        assertFalse(table.clearToZero());

        table.writeSlot(42, 0.25f, 0.5f, 0.125f, 0.125f);
        assertTrue(table.clearToZero(), "Populated table clearToZero must report upload needed");
        final ByteBuffer rgba = table.rgbaBytes();
        for (int i = 0; i < BlockAtlasUvTable.RGBA_BYTES; i++) {
            assertEquals(0, rgba.get(i), "RGBA byte must be zeroed at " + i);
        }
        for (final int px : table.argbPixels()) {
            assertEquals(0, px, "ARGB pixel must be zeroed");
        }
        assertFalse(table.clearToZero(), "Second clearToZero should be a no-op");
    }
}
