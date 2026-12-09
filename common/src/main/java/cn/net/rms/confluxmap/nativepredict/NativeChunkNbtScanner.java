package cn.net.rms.confluxmap.nativepredict;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Allocation-light native parser for the centered columns used by coarse Anvil scans. */
public final class NativeChunkNbtScanner {
    private static final int NUMERIC_HEADER = 1;
    private static final int NUMERIC_FIELDS = 4;
    private static final int STRING_FIELDS = 4;
    private static volatile Boolean supports264ChunkFormat;

    public record Sample(
        int biomeId,
        String biomeName,
        int surfaceY,
        int fluidKind,
        int fluidDepth,
        int blockLight,
        String surfaceBlock,
        String floorBlock,
        String overlayBlock
    ) {
    }

    public record Chunk(boolean generated, long revision, int sampleStride, Sample[] samples) {
        public Chunk {
            samples = samples.clone();
        }
    }

    private NativeChunkNbtScanner() {
    }

    /**
     * Probes once whether the loaded native library decodes Minecraft 26.4's serialized chunk
     * format (lowercase {@code status} key and 16x16x16 per-block {@code biomes} container).
     * Older prebuilt binaries return false so 26.4 servers cleanly fall back to the Java NBT
     * reader until {@code buildNativesAll} refreshes the bundled libraries.
     */
    public static boolean supports264ChunkFormat() {
        if (!NativeLib.available()) {
            return false;
        }
        final Boolean cached = supports264ChunkFormat;
        if (cached != null) {
            return cached;
        }
        final Chunk probed = scan(build264ProbeChunk(), 4);
        final boolean supported = probed != null
            && probed.generated()
            && probed.samples().length == 1
            && "minecraft:desert".equals(probed.samples()[0].biomeName());
        supports264ChunkFormat = supported;
        return supported;
    }

    /**
     * Minimal 26.4 chunk with lowercase {@code status} and a 16x16x16 biome array where only
     * block {@code (8, 0, 8)} (index {@code 136}, the LOD-4 centered sample) is desert; an older
     * 4x4x4-quart scanner reads index {@code 10} (ocean) or drops the chunk as ungenerated.
     */
    private static byte[] build264ProbeChunk() {
        try {
            final ByteArrayOutputStream raw = new ByteArrayOutputStream(768);
            try (DataOutputStream out = new DataOutputStream(raw)) {
                out.writeByte(10);
                out.writeUTF("");
                out.writeByte(8);
                out.writeUTF("status");
                out.writeUTF("minecraft:full");
                out.writeByte(4);
                out.writeUTF("LastUpdate");
                out.writeLong(1L);
                out.writeByte(3);
                out.writeUTF("yPos");
                out.writeInt(0);
                out.writeByte(10);
                out.writeUTF("Heightmaps");
                out.writeByte(12);
                out.writeUTF("MOTION_BLOCKING");
                out.writeInt(37);
                long packedHeight = 0L;
                for (int i = 0; i < 7; i++) {
                    packedHeight |= 1L << (i * 9);
                }
                for (int i = 0; i < 37; i++) {
                    out.writeLong(packedHeight);
                }
                out.writeByte(0);
                out.writeByte(9);
                out.writeUTF("sections");
                out.writeByte(10);
                out.writeInt(1);
                out.writeByte(1);
                out.writeUTF("Y");
                out.writeByte(0);
                out.writeByte(10);
                out.writeUTF("block_states");
                out.writeByte(9);
                out.writeUTF("palette");
                out.writeByte(8);
                out.writeInt(1);
                out.writeUTF("minecraft:stone");
                out.writeByte(0);
                out.writeByte(10);
                out.writeUTF("biomes");
                out.writeByte(9);
                out.writeUTF("palette");
                out.writeByte(8);
                out.writeInt(2);
                out.writeUTF("minecraft:ocean");
                out.writeUTF("minecraft:desert");
                out.writeByte(12);
                out.writeUTF("data");
                out.writeInt(64);
                for (int word = 0; word < 64; word++) {
                    out.writeLong(word == 2 ? (1L << (136 - 128)) : 0L);
                }
                out.writeByte(0);
                out.writeByte(0);
                out.writeByte(0);
            }
            return raw.toByteArray();
        } catch (final IOException e) {
            throw new IllegalStateException("In-memory NBT serialization cannot fail", e);
        }
    }

    /** Returns {@code null} when native parsing is unavailable or the chunk NBT is malformed. */
    public static Chunk scan(final byte[] nbt, final int lod) {
        return scan(nbt, nbt == null ? 0 : nbt.length, lod);
    }

    /** Buffer-length variant used by the Anvil reader to avoid copying a growable input buffer. */
    public static Chunk scan(final byte[] nbt, final int nbtLength, final int lod) {
        if (!NativeLib.available() || nbt == null || nbtLength < 0 || nbtLength > nbt.length
            || lod < 0 || lod > 4) {
            return null;
        }
        final int sampleStride = 1 << lod;
        final int samplesPerSide = 16 / sampleStride;
        final int sampleCount = samplesPerSide * samplesPerSide;
        final long[] revision = new long[1];
        final int lightOffset = NUMERIC_HEADER + sampleCount * NUMERIC_FIELDS;
        final int[] numeric = new int[lightOffset + sampleCount];
        final String[] strings = new String[sampleCount * STRING_FIELDS];
        final int status;
        try {
            status = CubiomesNative.cfxScanChunkNbt(
                nbt, nbtLength, lod, revision, numeric, strings
            );
        } catch (final RuntimeException | UnsatisfiedLinkError e) {
            return null;
        }
        if (status != 0) {
            return null;
        }
        if (numeric[0] == 0) {
            return new Chunk(false, 0L, sampleStride, new Sample[0]);
        }
        final Sample[] samples = new Sample[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            final int n = NUMERIC_HEADER + i * NUMERIC_FIELDS;
            final int s = i * STRING_FIELDS;
            samples[i] = new Sample(
                numeric[n],
                strings[s],
                numeric[n + 1],
                numeric[n + 2],
                numeric[n + 3],
                numeric[lightOffset + i],
                strings[s + 1],
                strings[s + 2],
                strings[s + 3]
            );
        }
        return new Chunk(true, revision[0], sampleStride, samples);
    }
}
