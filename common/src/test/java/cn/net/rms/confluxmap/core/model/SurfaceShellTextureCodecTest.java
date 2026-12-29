package cn.net.rms.confluxmap.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for textured {@link ChunkShell} serialization in {@link SurfaceShellCodec}:
 * {@code wireByteSize()} exactness, texture + {@code FLAG_CUTOUT} roundtrip, fair trimming
 * texture preservation, Phase 1b >16 MiB K=1 texture-stripping budget enforcement, and atomic
 * decode rollback preventing {@link BlockTextureRegistry} pollution on malformed frames.
 */
class SurfaceShellTextureCodecTest {

    @Test
    void texturedChunkWithCutoutRoundTripsAndMatchesWireByteSize() throws IOException {
        final int grassTop = BlockTextureRegistry.register("test:block/codec_grass_top");
        final int grassSide = BlockTextureRegistry.register("test:block/codec_grass_side");
        final int grassOverlay = BlockTextureRegistry.register("test:block/codec_grass_side_overlay");
        final int glassSprite = BlockTextureRegistry.register("test:block/codec_clear_glass");
        final int oakLeaves = BlockTextureRegistry.register("test:block/codec_oak_leaves");

        final int grassSidePacked = BlockTextureRegistry.packTexSlot(grassSide, grassOverlay);
        final int grassTint = 0xFF7CBD6B;

        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.STANDARD, SampleSource.REAL_LIVE, 42L
        );
        // Column (0,0): grass block with dual-layer side overlay + biome tint
        b.addSegment(
            0, 0, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            0xFF5B8C3A, 0xFF6B4A2E, 15, 0, 16,
            grassTop, grassSidePacked, grassTint, grassTint
        );
        // Column (1,0): clear cutout glass block (FLAG_CUTOUT)
        b.addSegment(
            1, 0, 65, 1, ShellShape.FULL_CUBE, (short) 0, ChunkShell.FLAG_CUTOUT,
            0xFFDCEBF5, 0xFFDCEBF5, 15, 0, 16,
            glassSprite, glassSprite, 0xFFFFFFFF, 0xFFFFFFFF
        );
        // Column (2,0): opaque-alpha Fast-style leaves (FLAG_TRANSLUCENT, alpha 255)
        b.addSegment(
            2, 0, 68, 2, ShellShape.FULL_CUBE, (short) 0, ChunkShell.FLAG_TRANSLUCENT,
            0xFF4CA832, 0xFF43962B, 15, 0, 16,
            oakLeaves, oakLeaves, 0xFF63A845, 0xFF63A845
        );
        // Column (3,0): untextured fluid surface
        b.addSegment(
            3, 0, 62, 3, ShellShape.FLUID_SURFACE, ShellShape.fluidSurfaceMeta(14, false, 3),
            (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
            0x803F76E4, 0x803566C9, 15, 0, 16
        );

        final ChunkShell shell = b.build();
        assertTrue(shell.hasTextures());

        final ChunkShell[] region = new ChunkShell[256];
        region[7] = shell;
        final SurfaceShellCodec.EncodeResult enc = SurfaceShellCodec.encodeFrame(region);
        assertEquals(3 + shell.wireByteSize(), enc.rawBytes(), "wireByteSize() must match encoded raw bytes");
        assertFalse(enc.trimmed());

        final ChunkShell[] decoded = SurfaceShellCodec.decodeFrame(enc.frameBytes());
        assertNotNull(decoded[7]);
        assertTrue(decoded[7].contentEquals(shell), "Decoded textured ChunkShell must be bit-identical");
        assertTrue(decoded[7].hasTextures());

        final int c0 = decoded[7].columnStart(0);
        assertEquals(grassTop, decoded[7].nodeTopTexSlot(c0));
        assertEquals(grassSidePacked, decoded[7].nodeSideTexSlot(c0));
        assertEquals(grassTint, decoded[7].nodeTopTintArgb(c0));
        assertEquals(grassTint, decoded[7].nodeSideTintArgb(c0));

        final int c1 = decoded[7].columnStart(1);
        assertEquals(ChunkShell.FLAG_CUTOUT, decoded[7].nodeFlags(c1));
        assertEquals(glassSprite, decoded[7].nodeTopTexSlot(c1));
        assertEquals(glassSprite, decoded[7].nodeSideTexSlot(c1));
    }

    @Test
    void fairTrimTo16MiBPreservesTexturePalettesOnLayerTrimmedChunks() {
        final int stone = BlockTextureRegistry.register("test:block/codec_trim_stone");
        final int moss = BlockTextureRegistry.register("test:block/codec_trim_moss");
        final int mossTint = 0xFF6AA84F;

        // Build a heavy multi-layer textured chunk (~45 KiB each; 256 chunks would be ~11.5 MiB).
        // Use 16 layers/col with 4096 nodes + palette of ~128 entries => > 66 KiB/chunk -> 256 * 66 KiB > 16 MiB.
        final ChunkShell heavy = buildMultiLayerTexturedChunk(stone, moss, mossTint);
        assertTrue(heavy.wireByteSize() > 66_000, "Expected >66 KiB per chunk, got " + heavy.wireByteSize());

        final ChunkShell[] working = new ChunkShell[256];
        Arrays.fill(working, heavy);

        final int trimmedCount = SurfaceShellCodec.fairTrimTo16MiB(working);
        assertTrue(trimmedCount > 0, "Region exceeding 16 MiB must be trimmed");

        long totalWire = 3;
        boolean sawTrimmedWithTextures = false;
        for (final ChunkShell s : working) {
            totalWire += s.wireByteSize();
            if ((s.chunkQualityFlags() & ChunkShell.CHUNK_FLAG_HAS_LAYER_TRUNCATION) != 0) {
                assertTrue(s.hasTextures(), "Layer-trimmed chunk must preserve texture palette");
                final int n0 = s.columnStart(0);
                assertTrue(
                    s.nodeTopTexSlot(n0) == stone || s.nodeTopTexSlot(n0) == moss,
                    "Preserved texture slot must match original registered sprites"
                );
                sawTrimmedWithTextures = true;
            }
        }
        assertTrue(sawTrimmedWithTextures, "Expected at least one layer-trimmed chunk preserving textures");
        assertTrue(totalWire <= SurfaceShellCodec.MAX_SHELL_SECTION_RAW_BYTES,
            "Trimmed region must fit in 16 MiB, got " + totalWire);
    }

    @Test
    void phase1bStripsTexturesWhenK1RegionExceeds16MiB() throws IOException {
        // 160 unique long sprite IDs (~420 bytes each) reused across 256 K=1 chunks:
        // each K=1 chunk is ~73 KiB with textures (256 * 73 KiB ~ 18.7 MiB > 16 MiB),
        // but only ~3.2 KiB without textures -> Phase 1b strips optional textures to fit cleanly.
        final int spriteCount = 160;
        final int[] spriteIds = new int[spriteCount];
        final String pad = "x".repeat(380);
        for (int i = 0; i < spriteCount; i++) {
            spriteIds[i] = BlockTextureRegistry.register("test:block/codec_phase1b_" + i + "_" + pad);
            assertTrue(spriteIds[i] > BlockTextureRegistry.UNTEXTURED);
        }

        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 99L
        );
        for (int col = 0; col < spriteCount; col++) {
            final int lx = col & 15;
            final int lz = col >>> 4;
            final int argb = 0xFF101010 | ((col * 17) << 8) | col;
            b.addSegment(
                lx, lz, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                argb, argb, 15, 0, 16,
                spriteIds[col], spriteIds[col], 0xFFFFFFFF, 0xFFFFFFFF
            );
        }
        final ChunkShell k1Heavy = b.build();
        assertTrue(k1Heavy.wireByteSize() > 68_000, "K=1 textured chunk must exceed 68 KiB, got " + k1Heavy.wireByteSize());

        final ChunkShell[] region = new ChunkShell[256];
        Arrays.fill(region, k1Heavy);

        // 1. encodeFrame must succeed strictly under 16 MiB and decode cleanly.
        final SurfaceShellCodec.EncodeResult enc = SurfaceShellCodec.encodeFrame(region);
        assertTrue(enc.trimmed());
        assertTrue(enc.trimmedChunks() > 0);
        assertTrue(enc.rawBytes() <= SurfaceShellCodec.MAX_SHELL_SECTION_RAW_BYTES,
            "Encoded raw bytes must fit in 16 MiB: " + enc.rawBytes());
        final ChunkShell[] decoded = SurfaceShellCodec.decodeFrame(enc.frameBytes());
        int stripped = 0;
        int kept = 0;
        for (int i = 0; i < 256; i++) {
            assertNotNull(decoded[i]);
            assertEquals(spriteCount, decoded[i].nodeCount(), "K=1 geometry must remain intact at chunk " + i);
            if (decoded[i].hasTextures()) {
                kept++;
            } else {
                stripped++;
            }
        }
        assertTrue(stripped > 0, "Phase 1b must strip textures from oversized K=1 chunks");
        assertTrue(kept > 0, "Phase 1b should keep textures on remaining chunks that fit inside budget");

        // 2. fairTrimTo16MiB must enforce the same 16 MiB budget on mutable ChunkShell[].
        final ChunkShell[] working = region.clone();
        final int fairTrimmed = SurfaceShellCodec.fairTrimTo16MiB(working);
        assertTrue(fairTrimmed > 0);
        long wireTotal = 3;
        for (final ChunkShell s : working) {
            wireTotal += s.wireByteSize();
        }
        assertTrue(wireTotal <= SurfaceShellCodec.MAX_SHELL_SECTION_RAW_BYTES);
    }

    @Test
    void malformedFrameDoesNotPolluteBlockTextureRegistry() throws IOException {
        // Encode a valid textured chunk with a known sprite, then build a frame containing an
        // unregistered sentinel sprite string with trailing garbage after the frame so EOF fails.
        final String sentinel = "test:block/codec_sentinel_must_not_register_9f3c7a";
        final int sentinelId = BlockTextureRegistry.register("test:block/codec_temp_source_9f3c7a");

        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.COMPACT, SampleSource.REAL_LIVE, 7L
        );
        b.addSegment(
            0, 0, 64, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
            0xFF888888, 0xFF777777, 15, 0, 16,
            sentinelId, sentinelId, 0xFFFFFFFF, 0xFFFFFFFF
        );
        final ChunkShell[] region = new ChunkShell[256];
        region[0] = b.build();
        final byte[] validFrame = SurfaceShellCodec.encodeFrame(region).frameBytes();

        // Re-compress the raw payload after replacing the sprite string bytes with our never-registered
        // sentinel (same byte length so rawLen stays exact!), then append 1 trailing garbage byte.
        final byte[] rawPayload = decompressFramePayload(validFrame);
        final byte[] oldBytes = "test:block/codec_temp_source_9f3c7a".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        final byte[] newBytes = "test:block/codec_never_added_9f3c7a".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(oldBytes.length, newBytes.length);
        final int matchIdx = indexOf(rawPayload, oldBytes);
        assertTrue(matchIdx >= 0, "Expected sprite string inside raw Frame 2 payload");
        System.arraycopy(newBytes, 0, rawPayload, matchIdx, newBytes.length);

        final byte[] recompressed = recompressAsFrame(rawPayload);
        final byte[] withTrailingGarbage = Arrays.copyOf(recompressed, recompressed.length + 1);
        withTrailingGarbage[withTrailingGarbage.length - 1] = 0x5A;

        final long revBefore = BlockTextureRegistry.revision();
        assertThrows(
            SurfaceShellCodec.ShellFormatException.class,
            () -> SurfaceShellCodec.decodeFrame(withTrailingGarbage),
            "Frame with trailing garbage must fail decode"
        );
        assertEquals(revBefore, BlockTextureRegistry.revision(),
            "Failed Frame 2 decode must not commit sprite registrations into BlockTextureRegistry");
        for (final String s : BlockTextureRegistry.snapshotSprites()) {
            assertFalse("test:block/codec_never_added_9f3c7a".equals(s),
                "Sentinel sprite must not leak into BlockTextureRegistry on failed decode");
            assertFalse(sentinel.equals(s));
        }

        // Also verify a truncated frame (header intact, compressed payload cut short) does not pollute.
        final byte[] truncated = Arrays.copyOf(recompressed, Math.max(9, recompressed.length - 4));
        assertThrows(
            SurfaceShellCodec.ShellFormatException.class,
            () -> SurfaceShellCodec.decodeFrame(truncated)
        );
        assertEquals(revBefore, BlockTextureRegistry.revision());
    }

    private static ChunkShell buildMultiLayerTexturedChunk(
        final int stoneTex,
        final int mossTex,
        final int mossTint
    ) {
        final ChunkShell.Builder b = new ChunkShell.Builder(
            ChunkShell.QualityTier.DEEP, SampleSource.REAL_LIVE, 1L
        );
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                for (int layer = 0; layer < 16; layer++) {
                    final int yTop = 200 - layer * 6;
                    final int colTint = (layer & 1) == 0 ? 0xFFFFFFFF : mossTint;
                    final int tex = (layer & 1) == 0 ? stoneTex : mossTex;
                    // Distinct ARGB per (lz, layer, lx&7) -> 2048 palette entries -> ~90 KiB wire size.
                    final int argb = 0xFF000000 | ((lz * 15) << 16) | ((layer * 15) << 8) | ((lx & 7) * 31);
                    b.addSegment(
                        lx, lz, yTop, 1, ShellShape.FULL_CUBE, (short) 0, (byte) 0,
                        argb, argb, 15, 0, 4,
                        tex, tex, colTint, colTint
                    );
                }
            }
        }
        return b.build();
    }

    private static byte[] decompressFramePayload(final byte[] framed) throws IOException {
        final java.io.ByteArrayInputStream bais = new java.io.ByteArrayInputStream(framed, 8, framed.length - 8);
        try (java.util.zip.InflaterInputStream iis = new java.util.zip.InflaterInputStream(bais)) {
            return iis.readAllBytes();
        }
    }

    private static byte[] recompressAsFrame(final byte[] raw) throws IOException {
        final java.io.ByteArrayOutputStream comp = new java.io.ByteArrayOutputStream();
        try (java.util.zip.DeflaterOutputStream dos = new java.util.zip.DeflaterOutputStream(comp)) {
            dos.write(raw);
        }
        final byte[] compBytes = comp.toByteArray();
        final byte[] framed = new byte[8 + compBytes.length];
        framed[0] = (byte) (compBytes.length >>> 24);
        framed[1] = (byte) (compBytes.length >>> 16);
        framed[2] = (byte) (compBytes.length >>> 8);
        framed[3] = (byte) compBytes.length;
        framed[4] = (byte) (raw.length >>> 24);
        framed[5] = (byte) (raw.length >>> 16);
        framed[6] = (byte) (raw.length >>> 8);
        framed[7] = (byte) raw.length;
        System.arraycopy(compBytes, 0, framed, 8, compBytes.length);
        return framed;
    }

    private static int indexOf(final byte[] haystack, final byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
