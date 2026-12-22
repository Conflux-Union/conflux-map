package cn.net.rms.confluxmap.core.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.net.rms.confluxmap.core.model.SampleSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

/** Round-trip and corruption-handling coverage for {@link RegionFileCodec}. */
class RegionFileCodecTest {

    private static RegionFileCodec.RegionData sampleData(final int rx, final int rz) {
        final byte[] chunkSourceOrdinal = new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final int[] chunkUpdateEpochSeconds = new int[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        final long[] chunkSourceRevision = new long[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        for (int i = 0; i < RegionFileCodec.CHUNK_TABLE_ENTRIES; i++) {
            chunkSourceOrdinal[i] = (byte) (i % 6);
            chunkUpdateEpochSeconds[i] = 1_700_000_000 + i;
            chunkSourceRevision[i] = 90_000L + i;
        }

        final short[] surfaceY = new short[RegionFileCodec.COLUMN_COUNT];
        final byte[] fluidDepth = new byte[RegionFileCodec.COLUMN_COUNT];
        final byte[] kind = new byte[RegionFileCodec.COLUMN_COUNT];
        final String[] biomeId = new String[RegionFileCodec.COLUMN_COUNT];
        final int[] baseArgb = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] xaeroBaseArgb = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] biomeTint = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] overlayArgb = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] xaeroOverlayArgb = new int[RegionFileCodec.COLUMN_COUNT];
        final byte[] light = new byte[RegionFileCodec.COLUMN_COUNT];
        for (int i = 0; i < RegionFileCodec.COLUMN_COUNT; i++) {
            surfaceY[i] = (short) (i % 400 - 64);
            fluidDepth[i] = (byte) (i % 17);
            kind[i] = (byte) (i % 9);
            biomeId[i] = switch (i % 4) {
                case 0 -> "minecraft:plains";
                case 1 -> "minecraft:forest";
                case 2 -> "example:crystal_fields";
                default -> null;
            };
            baseArgb[i] = 0xFF000000 | (int) ((i * 2654435761L) & 0x00FFFFFF);
            xaeroBaseArgb[i] = baseArgb[i] ^ 0x00010203;
            biomeTint[i] = 0xFF445566 + i;
            overlayArgb[i] = i % 5 == 0 ? 0 : 0x80112233 + i;
            xaeroOverlayArgb[i] = i % 7 == 0 ? 0 : 0x80445566 + i;
            light[i] = (byte) (i % 16);
        }

        return new RegionFileCodec.RegionData(
            rx, rz, 1_700_000_123_456L,
            chunkSourceOrdinal, chunkUpdateEpochSeconds, chunkSourceRevision,
            surfaceY, fluidDepth, kind, biomeId,
            baseArgb, xaeroBaseArgb, biomeTint, overlayArgb, xaeroOverlayArgb, light
        );
    }

    @Test
    void encodeThenDecodeReproducesEveryArray() throws IOException, RegionFileCodec.RegionFileException {
        final int rx = 7;
        final int rz = -3;
        final int layerOrdinal = 0;
        final RegionFileCodec.RegionData original = sampleData(rx, rz);

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, layerOrdinal, original);

        final RegionFileCodec.RegionData decoded = RegionFileCodec.decode(
            new ByteArrayInputStream(out.toByteArray()), rx, rz, layerOrdinal
        );

        assertEquals(original.rx(), decoded.rx());
        assertEquals(original.rz(), decoded.rz());
        assertEquals(original.lastWriteEpochMs(), decoded.lastWriteEpochMs());
        assertArrayEquals(original.chunkSourceOrdinal(), decoded.chunkSourceOrdinal());
        assertArrayEquals(original.chunkUpdateEpochSeconds(), decoded.chunkUpdateEpochSeconds());
        assertArrayEquals(original.chunkSourceRevision(), decoded.chunkSourceRevision());
        assertArrayEquals(original.surfaceY(), decoded.surfaceY());
        assertArrayEquals(original.fluidDepth(), decoded.fluidDepth());
        assertArrayEquals(original.kind(), decoded.kind());
        assertArrayEquals(original.biomeId(), decoded.biomeId());
        assertArrayEquals(original.baseArgb(), decoded.baseArgb());
        assertArrayEquals(original.xaeroBaseArgb(), decoded.xaeroBaseArgb());
        assertArrayEquals(original.biomeTint(), decoded.biomeTint());
        assertArrayEquals(original.overlayArgb(), decoded.overlayArgb());
        assertArrayEquals(original.xaeroOverlayArgb(), decoded.xaeroOverlayArgb());
        assertArrayEquals(original.light(), decoded.light());
    }

    /** Schema v8 preserves REAL_SCAN ordinal 5 and REAL_CACHED ordinal 3 losslessly. */
    @Test
    void schemaEightRoundTripsRealScanAndRealCachedOrdinals() throws IOException, RegionFileCodec.RegionFileException {
        assertEquals(8, RegionFileCodec.SCHEMA_VERSION);

        final RegionFileCodec.RegionData original = sampleData(2, 2);
        final byte[] ordinals = original.chunkSourceOrdinal();
        ordinals[0] = 5; // REAL_SCAN as persisted by the MCA backfill writer
        ordinals[1] = 3; // REAL_CACHED as persisted by older versions

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, 0, original);
        final RegionFileCodec.RegionData decoded = RegionFileCodec.decode(
            new ByteArrayInputStream(out.toByteArray()), 2, 2, 0
        );

        assertEquals(SampleSource.REAL_SCAN, SampleSource.byOrdinal(decoded.chunkSourceOrdinal()[0]));
        assertEquals(SampleSource.REAL_CACHED, SampleSource.byOrdinal(decoded.chunkSourceOrdinal()[1]));
    }

    @Test
    void decodeRejectsSchemaWithoutBiomeIdentityPlane() throws IOException {
        final int rx = 4;
        final int rz = -8;
        final int layerOrdinal = 0;
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, layerOrdinal, sampleData(rx, rz));
        final byte[] bytes = out.toByteArray();
        bytes[5] = 2;

        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decode(new ByteArrayInputStream(bytes), rx, rz, layerOrdinal)
        );
    }

    @Test
    void schemaThreeCacheLoadsWithUnknownSourceRevisions() throws Exception {
        final RegionFileCodec.RegionData original = sampleData(4, -8);
        final ByteArrayOutputStream legacyOut = new ByteArrayOutputStream();
        encodeLegacy(legacyOut, original, 3);

        final RegionFileCodec.RegionData decoded = RegionFileCodec.decode(
            new ByteArrayInputStream(legacyOut.toByteArray()), 4, -8, 0
        );

        final long[] unknown = new long[RegionFileCodec.CHUNK_TABLE_ENTRIES];
        java.util.Arrays.fill(unknown, Long.MIN_VALUE);
        assertArrayEquals(unknown, decoded.chunkSourceRevision());
        assertArrayEquals(original.surfaceY(), decoded.surfaceY());
        assertArrayEquals(original.baseArgb(), decoded.xaeroBaseArgb());
        assertArrayEquals(new int[RegionFileCodec.COLUMN_COUNT], decoded.xaeroOverlayArgb());
    }

    @Test
    void schemaFourCacheKeepsSourceRevisionsAndFallsBackToBaseColor() throws Exception {
        final RegionFileCodec.RegionData original = sampleData(4, -8);
        final ByteArrayOutputStream legacyOut = new ByteArrayOutputStream();
        encodeLegacy(legacyOut, original, 4);

        final RegionFileCodec.RegionData decoded = RegionFileCodec.decode(
            new ByteArrayInputStream(legacyOut.toByteArray()), 4, -8, 0
        );

        assertArrayEquals(original.chunkSourceRevision(), decoded.chunkSourceRevision());
        assertArrayEquals(original.baseArgb(), decoded.xaeroBaseArgb());
        assertArrayEquals(new int[RegionFileCodec.COLUMN_COUNT], decoded.xaeroOverlayArgb());
    }

    @Test
    void schemaFiveCacheKeepsXaeroBaseAndStartsWithEmptyXaeroOverlay() throws Exception {
        final RegionFileCodec.RegionData original = sampleData(4, -8);
        final ByteArrayOutputStream legacyOut = new ByteArrayOutputStream();
        encodeLegacy(legacyOut, original, 5);

        final RegionFileCodec.RegionData decoded = RegionFileCodec.decode(
            new ByteArrayInputStream(legacyOut.toByteArray()), 4, -8, 0
        );

        assertArrayEquals(original.xaeroBaseArgb(), decoded.xaeroBaseArgb());
        assertArrayEquals(original.overlayArgb(), decoded.overlayArgb());
        assertArrayEquals(new int[RegionFileCodec.COLUMN_COUNT], decoded.xaeroOverlayArgb());
    }

    @Test
    void decodeRoundTripsExtremeFieldValues() throws IOException, RegionFileCodec.RegionFileException {
        final int rx = 1;
        final int rz = 1;
        final int layerOrdinal = 0;
        final short[] surfaceY = new short[RegionFileCodec.COLUMN_COUNT];
        final byte[] fluidDepth = new byte[RegionFileCodec.COLUMN_COUNT];
        final byte[] kind = new byte[RegionFileCodec.COLUMN_COUNT];
        final String[] biomeId = new String[RegionFileCodec.COLUMN_COUNT];
        final int[] baseArgb = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] xaeroBaseArgb = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] biomeTint = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] overlayArgb = new int[RegionFileCodec.COLUMN_COUNT];
        final int[] xaeroOverlayArgb = new int[RegionFileCodec.COLUMN_COUNT];
        final byte[] light = new byte[RegionFileCodec.COLUMN_COUNT];
        for (int i = 0; i < RegionFileCodec.COLUMN_COUNT; i++) {
            surfaceY[i] = (i % 2 == 0) ? Short.MIN_VALUE : Short.MAX_VALUE;
            fluidDepth[i] = (i % 3 == 0) ? Byte.MIN_VALUE : (byte) (i % 7);
            kind[i] = (i % 5 == 0) ? -1 : (byte) (i % 11);
            biomeId[i] = (i % 6 == 0) ? null : "example:edge_biome_" + (i % 4);
            baseArgb[i] = (i % 4 == 0) ? Integer.MIN_VALUE : (i % 4 == 1 ? -1 : 0x7F123456);
            xaeroBaseArgb[i] = baseArgb[i] ^ -2;
            biomeTint[i] = (i % 4 == 2) ? Integer.MIN_VALUE + i : 0xFF00FF00;
            overlayArgb[i] = (i % 8 == 0) ? -1 : 0;
            xaeroOverlayArgb[i] = (i % 9 == 0) ? Integer.MIN_VALUE + i : 1;
            light[i] = (i % 2 == 0) ? 0 : (byte) 0xFF;
        }
        final RegionFileCodec.RegionData original = new RegionFileCodec.RegionData(
            rx, rz, -1L,
            new byte[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            new int[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            new long[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            surfaceY, fluidDepth, kind, biomeId,
            baseArgb, xaeroBaseArgb, biomeTint, overlayArgb, xaeroOverlayArgb, light
        );

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, layerOrdinal, original);

        final RegionFileCodec.RegionData decoded = RegionFileCodec.decode(
            new ByteArrayInputStream(out.toByteArray()), rx, rz, layerOrdinal
        );

        assertEquals(original.lastWriteEpochMs(), decoded.lastWriteEpochMs());
        assertArrayEquals(original.surfaceY(), decoded.surfaceY());
        assertArrayEquals(original.fluidDepth(), decoded.fluidDepth());
        assertArrayEquals(original.kind(), decoded.kind());
        assertArrayEquals(original.biomeId(), decoded.biomeId());
        assertArrayEquals(original.baseArgb(), decoded.baseArgb());
        assertArrayEquals(original.xaeroBaseArgb(), decoded.xaeroBaseArgb());
        assertArrayEquals(original.biomeTint(), decoded.biomeTint());
        assertArrayEquals(original.overlayArgb(), decoded.overlayArgb());
        assertArrayEquals(original.xaeroOverlayArgb(), decoded.xaeroOverlayArgb());
        assertArrayEquals(original.light(), decoded.light());
    }

    @Test
    void decodeRejectsBiomeIndexBeyondPalette() throws IOException {
        final byte[] bytes = handBuiltRegionWithBiomeIndex(5);

        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decode(new ByteArrayInputStream(bytes), 4, -8, 0)
        );
    }

    @Test
    void decodeSurfacesTruncatedColumnBodyAsRegionFileException() throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, 0, sampleData(4, -8));
        final int bodyStart = RegionFileCodec.HEADER_SIZE + RegionFileCodec.CHUNK_TABLE_SIZE;
        final byte[] truncated = java.util.Arrays.copyOf(out.toByteArray(), bodyStart + 60);

        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decode(new ByteArrayInputStream(truncated), 4, -8, 0)
        );
    }

    /** Schema-7 stream whose every column references palette index {@code biomeIdx}. */
    private static byte[] handBuiltRegionWithBiomeIndex(final int biomeIdx) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final DataOutputStream header = new DataOutputStream(out);
        header.write(RegionFileCodec.MAGIC);
        header.writeByte(RegionFileCodec.FORMAT_VERSION);
        header.writeByte(7); // Schema 7 unframed body
        header.writeByte(RegionFileCodec.SOURCE_CLASS);
        header.writeByte(0);
        header.writeInt(4);
        header.writeInt(-8);
        header.writeLong(1L);
        header.write(new byte[8]);
        for (int i = 0; i < RegionFileCodec.CHUNK_TABLE_ENTRIES; i++) {
            header.writeByte(0);
            header.writeInt(0);
            header.writeLong(0L);
        }
        header.flush();

        final DeflaterOutputStream compressed = new DeflaterOutputStream(out);
        final DataOutputStream body = new DataOutputStream(compressed);
        body.writeInt(1);
        body.writeUTF("minecraft:plains");
        for (int i = 0; i < RegionFileCodec.COLUMN_COUNT; i++) {
            body.writeShort(0);
            body.writeByte(0);
            body.writeByte(0);
            body.writeShort(biomeIdx);
            body.writeInt(0);
            body.writeInt(0);
            body.writeInt(0);
            body.writeInt(0);
            body.writeInt(0);
            body.writeByte(0);
        }
        body.flush();
        compressed.finish();
        return out.toByteArray();
    }

    @Test
    void decodeRejectsBadMagic() throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, 0, sampleData(1, 1));
        final byte[] bytes = out.toByteArray();
        bytes[0] = 'X'; // corrupt the first magic byte

        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decode(new ByteArrayInputStream(bytes), 1, 1, 0)
        );
    }

    @Test
    void decodeRejectsUnsupportedFormatVersion() throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, 0, sampleData(2, 2));
        final byte[] bytes = out.toByteArray();
        bytes[4] = 99; // formatVersion byte, right after the 4-byte magic

        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decode(new ByteArrayInputStream(bytes), 2, 2, 0)
        );
    }

    @Test
    void decodeRejectsRegionCoordinateMismatch() throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        RegionFileCodec.encode(out, 0, sampleData(5, 9));

        assertThrows(RegionFileCodec.RegionFileException.class, () ->
            RegionFileCodec.decode(new ByteArrayInputStream(out.toByteArray()), 5, 10, 0)
        );
    }

    @Test
    void regionDataRejectsWrongArrayLengths() {
        assertThrows(IllegalArgumentException.class, () -> new RegionFileCodec.RegionData(
            0, 0, 0L,
            new byte[1], new int[RegionFileCodec.CHUNK_TABLE_ENTRIES],
            new short[RegionFileCodec.COLUMN_COUNT], new byte[RegionFileCodec.COLUMN_COUNT],
            new byte[RegionFileCodec.COLUMN_COUNT], new String[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT],
            new int[RegionFileCodec.COLUMN_COUNT], new int[RegionFileCodec.COLUMN_COUNT],
            new byte[RegionFileCodec.COLUMN_COUNT]
        ));
    }

    private static void encodeLegacy(
        final ByteArrayOutputStream out,
        final RegionFileCodec.RegionData data,
        final int schemaVersion
    ) throws IOException {
        final DataOutputStream header = new DataOutputStream(out);
        header.write(RegionFileCodec.MAGIC);
        header.writeByte(RegionFileCodec.FORMAT_VERSION);
        header.writeByte(schemaVersion);
        header.writeByte(RegionFileCodec.SOURCE_CLASS);
        header.writeByte(0);
        header.writeInt(data.rx());
        header.writeInt(data.rz());
        header.writeLong(data.lastWriteEpochMs());
        header.write(new byte[8]);
        for (int i = 0; i < RegionFileCodec.CHUNK_TABLE_ENTRIES; i++) {
            header.writeByte(data.chunkSourceOrdinal()[i]);
            header.writeInt(data.chunkUpdateEpochSeconds()[i]);
            if (schemaVersion >= 4) {
                header.writeLong(data.chunkSourceRevision()[i]);
            }
        }
        header.flush();

        final DeflaterOutputStream compressed = new DeflaterOutputStream(out);
        final DataOutputStream columns = new DataOutputStream(compressed);
        columns.writeInt(0);
        for (int i = 0; i < RegionFileCodec.COLUMN_COUNT; i++) {
            columns.writeShort(data.surfaceY()[i]);
            columns.writeByte(data.fluidDepth()[i]);
            columns.writeByte(data.kind()[i]);
            columns.writeShort(0);
            columns.writeInt(data.baseArgb()[i]);
            if (schemaVersion >= 5) {
                columns.writeInt(data.xaeroBaseArgb()[i]);
            }
            columns.writeInt(data.biomeTint()[i]);
            columns.writeInt(data.overlayArgb()[i]);
            columns.writeByte(data.light()[i]);
        }
        columns.flush();
        compressed.finish();
    }
}
