package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Binary format for {@code r.<rx>.<rz>.cfr} region cache files (see the plan's
 * disk-cache decision and S6). A file is three back-to-back sections written to the
 * same stream, uncompressed header/table followed by a compressed body:
 *
 * <pre>
 * [0, HEADER_SIZE)                                    32B fixed header, raw
 * [HEADER_SIZE, HEADER_SIZE + CHUNK_TABLE_SIZE)        256-entry chunk table, raw
 * [HEADER_SIZE + CHUNK_TABLE_SIZE, EOF)                Deflate stream of 65536 column records
 * </pre>
 *
 * <p>The compressed body starts with a UTF biome-identifier dictionary, followed by fixed-width
 * column records: {@code i16 surfaceY, u8 fluidDepth, u8 kind, u16 biomeIdx, i32 baseArgb,
 * i32 xaeroBaseArgb, i32 biomeTint, i32 overlayArgb, i32 xaeroOverlayArgb, u8 light}.
 * Biome index 0 means unknown; other values are
 * one-based dictionary indexes. Schema 3 introduced this stable identity plane; schema 4 adds
 * each chunk's world source revision to the uncompressed table. Schema 5 retains the raw texture
 * average needed by Xaero rendering. Schema 6 separates Xaero-filtered overlays so decorative
 * plants hidden by Xaero do not inherit Conflux detail noise. Schema 7 renumbers the source
 * ordinals to make room for {@link SampleSource#IMPORTED} between PREDICTED and REAL_CACHED;
 * schemas 3-6 store the old numbering and are remapped on decode. Older schemas remain readable;
 * schemas 3/4 fall back to baseArgb and schemas 3-5 start with an empty Xaero overlay plane.
 *
 * <p>All multi-byte integers are big-endian (plain {@link DataOutputStream}/
 * {@link DataInputStream} semantics). This class only encodes/decodes streams; file
 * placement, atomic writes and corruption quarantine are {@link RegionDiskCache}'s job.
 */
public final class RegionFileCodec {
    public static final byte[] MAGIC = {'C', 'F', 'R', 'M'};
    public static final int FORMAT_VERSION = 1;
    public static final int SCHEMA_VERSION = 7;
    private static final int MIN_SUPPORTED_SCHEMA_VERSION = 3;
    /** Discriminates the on-disk record family; 0 = the fixed-width column layout described above. */
    public static final int SOURCE_CLASS = 0;

    public static final int HEADER_SIZE = 32;
    private static final int HEADER_PAYLOAD_SIZE = MAGIC.length + 4 + 4 + 4 + 8; // magic + 4x u8 + rx + rz + epochMs
    private static final int HEADER_RESERVED_SIZE = HEADER_SIZE - HEADER_PAYLOAD_SIZE;

    public static final int CHUNK_TABLE_ENTRIES = RegionColumns.CHUNKS * RegionColumns.CHUNKS;
    private static final int CHUNK_TABLE_ENTRY_SIZE = 1 + 4 + 8;
    public static final int CHUNK_TABLE_SIZE = CHUNK_TABLE_ENTRIES * CHUNK_TABLE_ENTRY_SIZE;

    public static final int COLUMN_COUNT = RegionColumns.SIZE * RegionColumns.SIZE;
    public static final int COLUMN_RECORD_SIZE = 2 + 1 + 1 + 2 + 4 + 4 + 4 + 4 + 4 + 1;
    private static final int MAX_BIOME_PALETTE_SIZE = 0xFFFF;

    private RegionFileCodec() {
    }

    /** Copies one 16x16 chunk's table entry and all 10 column planes from {@code source} into {@code target}. */
    public static void copyChunkColumns(
        final RegionData source,
        final RegionData target,
        final int chunkLocalX,
        final int chunkLocalZ
    ) {
        final int chunkIndex = chunkLocalZ * RegionColumns.CHUNKS + chunkLocalX;
        target.chunkSourceOrdinal()[chunkIndex] = source.chunkSourceOrdinal()[chunkIndex];
        target.chunkUpdateEpochSeconds()[chunkIndex] = source.chunkUpdateEpochSeconds()[chunkIndex];
        target.chunkSourceRevision()[chunkIndex] = source.chunkSourceRevision()[chunkIndex];
        final int baseX = chunkLocalX * 16;
        final int baseZ = chunkLocalZ * 16;
        for (int z = 0; z < 16; z++) {
            final int row = (baseZ + z) * RegionColumns.SIZE + baseX;
            System.arraycopy(source.surfaceY(), row, target.surfaceY(), row, 16);
            System.arraycopy(source.biomeId(), row, target.biomeId(), row, 16);
            System.arraycopy(source.fluidDepth(), row, target.fluidDepth(), row, 16);
            System.arraycopy(source.kind(), row, target.kind(), row, 16);
            System.arraycopy(source.baseArgb(), row, target.baseArgb(), row, 16);
            System.arraycopy(source.xaeroBaseArgb(), row, target.xaeroBaseArgb(), row, 16);
            System.arraycopy(source.biomeTint(), row, target.biomeTint(), row, 16);
            System.arraycopy(source.overlayArgb(), row, target.overlayArgb(), row, 16);
            System.arraycopy(source.xaeroOverlayArgb(), row, target.xaeroOverlayArgb(), row, 16);
            System.arraycopy(source.light(), row, target.light(), row, 16);
        }
    }

    /** Corrupt, foreign, or version/coordinate-mismatched region file. Callers should quarantine and treat as empty. */
    public static final class RegionFileException extends Exception {
        public RegionFileException(final String message) {
            super(message);
        }
    }

    /**
     * Plain data carrier for one region's worth of decoded/to-be-encoded columns. Deliberately
     * not {@link RegionColumns} itself, so the codec has no locking/threading concerns and is
     * trivial to unit test with hand-built arrays.
     */
    public record RegionData(
        int rx,
        int rz,
        long lastWriteEpochMs,
        byte[] chunkSourceOrdinal,
        int[] chunkUpdateEpochSeconds,
        long[] chunkSourceRevision,
        short[] surfaceY,
        byte[] fluidDepth,
        byte[] kind,
        String[] biomeId,
        int[] baseArgb,
        int[] xaeroBaseArgb,
        int[] biomeTint,
        int[] overlayArgb,
        int[] xaeroOverlayArgb,
        byte[] light
    ) {
        public RegionData {
            requireLength("chunkSourceOrdinal", chunkSourceOrdinal.length, CHUNK_TABLE_ENTRIES);
            requireLength("chunkUpdateEpochSeconds", chunkUpdateEpochSeconds.length, CHUNK_TABLE_ENTRIES);
            requireLength("chunkSourceRevision", chunkSourceRevision.length, CHUNK_TABLE_ENTRIES);
            requireLength("surfaceY", surfaceY.length, COLUMN_COUNT);
            requireLength("fluidDepth", fluidDepth.length, COLUMN_COUNT);
            requireLength("kind", kind.length, COLUMN_COUNT);
            requireLength("biomeId", biomeId.length, COLUMN_COUNT);
            requireLength("baseArgb", baseArgb.length, COLUMN_COUNT);
            requireLength("xaeroBaseArgb", xaeroBaseArgb.length, COLUMN_COUNT);
            requireLength("biomeTint", biomeTint.length, COLUMN_COUNT);
            requireLength("overlayArgb", overlayArgb.length, COLUMN_COUNT);
            requireLength("xaeroOverlayArgb", xaeroOverlayArgb.length, COLUMN_COUNT);
            requireLength("light", light.length, COLUMN_COUNT);
        }

        public RegionData(
            final int rx,
            final int rz,
            final long lastWriteEpochMs,
            final byte[] chunkSourceOrdinal,
            final int[] chunkUpdateEpochSeconds,
            final long[] chunkSourceRevision,
            final short[] surfaceY,
            final byte[] fluidDepth,
            final byte[] kind,
            final String[] biomeId,
            final int[] baseArgb,
            final int[] biomeTint,
            final int[] overlayArgb,
            final byte[] light
        ) {
            this(
                rx, rz, lastWriteEpochMs, chunkSourceOrdinal, chunkUpdateEpochSeconds,
                chunkSourceRevision, surfaceY, fluidDepth, kind, biomeId,
                baseArgb, baseArgb, biomeTint, overlayArgb, overlayArgb, light
            );
        }

        public RegionData(
            final int rx,
            final int rz,
            final long lastWriteEpochMs,
            final byte[] chunkSourceOrdinal,
            final int[] chunkUpdateEpochSeconds,
            final short[] surfaceY,
            final byte[] fluidDepth,
            final byte[] kind,
            final String[] biomeId,
            final int[] baseArgb,
            final int[] biomeTint,
            final int[] overlayArgb,
            final byte[] light
        ) {
            this(
                rx, rz, lastWriteEpochMs, chunkSourceOrdinal, chunkUpdateEpochSeconds,
                unknownRevisions(), surfaceY, fluidDepth, kind, biomeId,
                baseArgb, baseArgb, biomeTint, overlayArgb, overlayArgb, light
            );
        }

        /** Returns a deep array copy with {@code newLastWriteEpochMs} ready for in-place chunk merges. */
        public RegionData copy(final long newLastWriteEpochMs) {
            return new RegionData(
                rx, rz, newLastWriteEpochMs,
                chunkSourceOrdinal.clone(), chunkUpdateEpochSeconds.clone(), chunkSourceRevision.clone(),
                surfaceY.clone(), fluidDepth.clone(), kind.clone(), biomeId.clone(),
                baseArgb.clone(), xaeroBaseArgb.clone(), biomeTint.clone(),
                overlayArgb.clone(), xaeroOverlayArgb.clone(), light.clone()
            );
        }

        private static void requireLength(final String name, final int actual, final int expected) {
            if (actual != expected) {
                throw new IllegalArgumentException(name + " must have " + expected + " entries, got " + actual);
            }
        }
    }

    /**
     * Writes header + chunk table (raw) then the Deflate-compressed column body to {@code rawOut}.
     * Does not close {@code rawOut} - the caller (which owns the tmp-file/force/atomic-move dance)
     * keeps control of the stream's lifecycle.
     */
    public static void encode(final OutputStream rawOut, final int layerOrdinal, final RegionData data) throws IOException {
        final DataOutputStream header = new DataOutputStream(rawOut);
        header.write(MAGIC);
        header.writeByte(FORMAT_VERSION);
        header.writeByte(SCHEMA_VERSION);
        header.writeByte(SOURCE_CLASS);
        header.writeByte(layerOrdinal);
        header.writeInt(data.rx());
        header.writeInt(data.rz());
        header.writeLong(data.lastWriteEpochMs());
        header.write(new byte[HEADER_RESERVED_SIZE]);

        for (int i = 0; i < CHUNK_TABLE_ENTRIES; i++) {
            header.writeByte(data.chunkSourceOrdinal()[i]);
            header.writeInt(data.chunkUpdateEpochSeconds()[i]);
            header.writeLong(data.chunkSourceRevision()[i]);
        }
        header.flush();

        final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            // finish() flushes the compressed tail without closing rawOut, so the caller can
            // still fsync/close it afterward as part of the atomic-write sequence.
            final DeflaterOutputStream compressed = new DeflaterOutputStream(rawOut, deflater, 8192);
            final DataOutputStream columns = new DataOutputStream(compressed);
            final Map<String, Integer> biomePalette = biomePalette(data.biomeId());
            columns.writeInt(biomePalette.size());
            for (final String biomeId : biomePalette.keySet()) {
                columns.writeUTF(biomeId);
            }
            for (int i = 0; i < COLUMN_COUNT; i++) {
                columns.writeShort(data.surfaceY()[i]);
                columns.writeByte(data.fluidDepth()[i]);
                columns.writeByte(data.kind()[i]);
                columns.writeShort(data.biomeId()[i] == null ? 0 : biomePalette.get(data.biomeId()[i]));
                columns.writeInt(data.baseArgb()[i]);
                columns.writeInt(data.xaeroBaseArgb()[i]);
                columns.writeInt(data.biomeTint()[i]);
                columns.writeInt(data.overlayArgb()[i]);
                columns.writeInt(data.xaeroOverlayArgb()[i]);
                columns.writeByte(data.light()[i]);
            }
            columns.flush();
            compressed.finish();
        } finally {
            deflater.end();
        }
    }

    private static Map<String, Integer> biomePalette(final String[] biomeIds) throws IOException {
        final Map<String, Integer> palette = new LinkedHashMap<>();
        for (final String biomeId : biomeIds) {
            if (biomeId == null) {
                continue;
            }
            if (biomeId.isEmpty()) {
                throw new IOException("empty biome identifier");
            }
            if (!palette.containsKey(biomeId)) {
                if (palette.size() == MAX_BIOME_PALETTE_SIZE) {
                    throw new IOException("biome palette exceeds " + MAX_BIOME_PALETTE_SIZE + " entries");
                }
                palette.put(biomeId, palette.size() + 1);
            }
        }
        return palette;
    }

    /**
     * Reads and validates a region file from {@code rawIn}, throwing {@link RegionFileException}
     * if the magic, format/schema version, source class, or region coordinates don't match what
     * the caller expected. Truncated/otherwise malformed streams surface as a plain {@link IOException}
     * (typically {@link java.io.EOFException}); callers already treat both the same way (quarantine
     * and continue empty), so this only wraps validation-logic mismatches in the typed exception.
     */
    public static RegionData decode(
        final InputStream rawIn,
        final int expectedRx,
        final int expectedRz,
        final int expectedLayerOrdinal
    ) throws IOException, RegionFileException {
        final DataInputStream header = new DataInputStream(rawIn);
        final byte[] magic = new byte[MAGIC.length];
        header.readFully(magic);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new RegionFileException("bad magic: " + Arrays.toString(magic));
        }
        final int formatVersion = header.readUnsignedByte();
        if (formatVersion != FORMAT_VERSION) {
            throw new RegionFileException("unsupported format version " + formatVersion);
        }
        final int schemaVersion = header.readUnsignedByte();
        if (schemaVersion < MIN_SUPPORTED_SCHEMA_VERSION || schemaVersion > SCHEMA_VERSION) {
            throw new RegionFileException("unsupported schema version " + schemaVersion);
        }
        final int sourceClass = header.readUnsignedByte();
        if (sourceClass != SOURCE_CLASS) {
            throw new RegionFileException("unsupported source class " + sourceClass);
        }
        final int layerOrdinal = header.readUnsignedByte();
        if (layerOrdinal != expectedLayerOrdinal) {
            throw new RegionFileException("layer mismatch: file has " + layerOrdinal + ", expected " + expectedLayerOrdinal);
        }
        final int rx = header.readInt();
        final int rz = header.readInt();
        if (rx != expectedRx || rz != expectedRz) {
            throw new RegionFileException(
                "region coordinate mismatch: file has r." + rx + "." + rz + ", expected r." + expectedRx + "." + expectedRz
            );
        }
        final long lastWriteEpochMs = header.readLong();
        header.readFully(new byte[HEADER_RESERVED_SIZE]);

        final byte[] chunkSourceOrdinal = new byte[CHUNK_TABLE_ENTRIES];
        final int[] chunkUpdateEpochSeconds = new int[CHUNK_TABLE_ENTRIES];
        final long[] chunkSourceRevision = unknownRevisions();
        for (int i = 0; i < CHUNK_TABLE_ENTRIES; i++) {
            chunkSourceOrdinal[i] = header.readByte();
            chunkUpdateEpochSeconds[i] = header.readInt();
            if (schemaVersion >= 4) {
                chunkSourceRevision[i] = header.readLong();
            }
            if (schemaVersion < 7) {
                // Schemas 3-6 predate SampleSource.IMPORTED: 2 was REAL_CACHED, 3 was REAL_LIVE.
                chunkSourceOrdinal[i] = remapLegacySourceOrdinal(chunkSourceOrdinal[i]);
            }
        }

        final short[] surfaceY = new short[COLUMN_COUNT];
        final byte[] fluidDepth = new byte[COLUMN_COUNT];
        final byte[] kind = new byte[COLUMN_COUNT];
        final String[] biomeId = new String[COLUMN_COUNT];
        final int[] baseArgb = new int[COLUMN_COUNT];
        final int[] xaeroBaseArgb = new int[COLUMN_COUNT];
        final int[] biomeTint = new int[COLUMN_COUNT];
        final int[] overlayArgb = new int[COLUMN_COUNT];
        final int[] xaeroOverlayArgb = new int[COLUMN_COUNT];
        final byte[] light = new byte[COLUMN_COUNT];
        final Inflater inflater = new Inflater();
        try {
            final DataInputStream columns = new DataInputStream(new InflaterInputStream(rawIn, inflater, 8192));
            final int biomePaletteSize = columns.readInt();
            if (biomePaletteSize < 0 || biomePaletteSize > MAX_BIOME_PALETTE_SIZE) {
                throw new RegionFileException("invalid biome palette size " + biomePaletteSize);
            }
            final String[] biomePalette = new String[biomePaletteSize + 1];
            for (int i = 1; i <= biomePaletteSize; i++) {
                biomePalette[i] = columns.readUTF();
                if (biomePalette[i].isEmpty()) {
                    throw new RegionFileException("empty biome identifier at palette index " + i);
                }
            }
            // Bulk-inflate then parse by offset: per-field stream reads cost ~91 ms/region vs ~3 ms for the inflate.
            int cursor = 2 + 1 + 1 + 2; // surfaceY, fluidDepth, kind, biomeIndex
            final int baseArgbOff = cursor;
            cursor += 4;
            final boolean hasXaeroBase = schemaVersion >= 5;
            final int xaeroBaseArgbOff = hasXaeroBase ? cursor : -1;
            if (hasXaeroBase) {
                cursor += 4;
            }
            final int biomeTintOff = cursor;
            cursor += 4;
            final int overlayArgbOff = cursor;
            cursor += 4;
            final boolean hasXaeroOverlay = schemaVersion >= 6;
            final int xaeroOverlayArgbOff = hasXaeroOverlay ? cursor : -1;
            if (hasXaeroOverlay) {
                cursor += 4;
            }
            final int lightOff = cursor;
            final int recordSize = lightOff + 1;
            final byte[] records = new byte[COLUMN_COUNT * recordSize];
            columns.readFully(records);
            // ByteBuffer is big-endian by default, matching the on-disk field order.
            final ByteBuffer recordBuffer = ByteBuffer.wrap(records);
            for (int i = 0, off = 0; i < COLUMN_COUNT; i++, off += recordSize) {
                surfaceY[i] = recordBuffer.getShort(off);
                fluidDepth[i] = records[off + 2];
                kind[i] = records[off + 3];
                final int biomeIndex = recordBuffer.getShort(off + 4) & 0xFFFF;
                if (biomeIndex > biomePaletteSize) {
                    throw new RegionFileException(
                        "biome index " + biomeIndex + " exceeds palette size " + biomePaletteSize
                    );
                }
                biomeId[i] = biomePalette[biomeIndex];
                baseArgb[i] = recordBuffer.getInt(off + baseArgbOff);
                xaeroBaseArgb[i] = hasXaeroBase ? recordBuffer.getInt(off + xaeroBaseArgbOff) : baseArgb[i];
                biomeTint[i] = recordBuffer.getInt(off + biomeTintOff);
                overlayArgb[i] = recordBuffer.getInt(off + overlayArgbOff);
                xaeroOverlayArgb[i] = hasXaeroOverlay ? recordBuffer.getInt(off + xaeroOverlayArgbOff) : 0;
                light[i] = records[off + lightOff];
            }
        } finally {
            inflater.end();
        }

        return new RegionData(
            rx, rz, lastWriteEpochMs, chunkSourceOrdinal, chunkUpdateEpochSeconds, chunkSourceRevision,
            surfaceY, fluidDepth, kind, biomeId, baseArgb, xaeroBaseArgb,
            biomeTint, overlayArgb, xaeroOverlayArgb, light
        );
    }

    /**
     * Legacy chunk tables store the pre-IMPORTED enum numbering; shift cached/live
     * sources up so ordinal decoding matches the current enum.
     */
    private static byte remapLegacySourceOrdinal(final byte stored) {
        return switch (stored) {
            case 2 -> (byte) SampleSource.REAL_CACHED.ordinal();
            case 3 -> (byte) SampleSource.REAL_LIVE.ordinal();
            default -> stored;
        };
    }

    private static long[] unknownRevisions() {
        final long[] revisions = new long[CHUNK_TABLE_ENTRIES];
        Arrays.fill(revisions, Long.MIN_VALUE);
        return revisions;
    }
}
