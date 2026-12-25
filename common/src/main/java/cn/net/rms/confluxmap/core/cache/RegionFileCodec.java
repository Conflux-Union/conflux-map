package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.SampleSource;
import cn.net.rms.confluxmap.core.model.SurfaceShellCodec;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UTFDataFormatException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * Binary format for {@code r.<rx>.<rz>.cfr} region cache files (Schema v3–v8).
 *
 * <p>Schema v8 layout (Section 2.4):
 * <pre>
 * [0, HEADER_SIZE)                                     32B fixed header (headerReserved[0] bit0 = HAS_SURFACE_SHELL)
 * [HEADER_SIZE, HEADER_SIZE + CHUNK_TABLE_SIZE)        256-entry chunk table, raw (13B/entry)
 * Frame 1: u32 v7CompressedLen + Deflate(biomeDict + 65536 * 27B column records)
 * Frame 2 (optional, iff HAS_SURFACE_SHELL set):
 *          u32 shellCompressedLen + u32 shellRawLen + Deflate(SurfaceShellSection)
 * </pre>
 *
 * <p>Schemas 3–7 remain losslessly readable (unframed single Deflate column body, {@code chunkShells = null}).
 * 2D consumers call {@link #decodeColumnsOnly} so Frame 2 is never decompressed or allocated until
 * 2.5D lazily requests {@link #decodeShellsOnly}.
 */
public final class RegionFileCodec {
    public static final byte[] MAGIC = {'C', 'F', 'R', 'M'};
    public static final int FORMAT_VERSION = 1;
    public static final int SCHEMA_VERSION = 8;
    private static final int MIN_SUPPORTED_SCHEMA_VERSION = 3;
    /** Discriminates the on-disk record family; 0 = the fixed-width column layout described above. */
    public static final int SOURCE_CLASS = 0;

    public static final int HEADER_SIZE = 32;
    private static final int HEADER_PAYLOAD_SIZE = MAGIC.length + 4 + 4 + 4 + 8; // magic + 4x u8 + rx + rz + epochMs
    private static final int HEADER_RESERVED_SIZE = HEADER_SIZE - HEADER_PAYLOAD_SIZE;
    /** Bit 0 of {@code headerReserved[0]} in Schema v8+: indicates Frame 2 {@code SurfaceShellSection} follows Frame 1. */
    public static final byte HEADER_FLAG_HAS_SURFACE_SHELL = 0x01;

    public static final int CHUNK_TABLE_ENTRIES = RegionColumns.CHUNKS * RegionColumns.CHUNKS;
    private static final int CHUNK_TABLE_ENTRY_SIZE = 1 + 4 + 8;
    public static final int CHUNK_TABLE_SIZE = CHUNK_TABLE_ENTRIES * CHUNK_TABLE_ENTRY_SIZE;

    public static final int COLUMN_COUNT = RegionColumns.SIZE * RegionColumns.SIZE;
    public static final int COLUMN_RECORD_SIZE = 2 + 1 + 1 + 2 + 4 + 4 + 4 + 4 + 4 + 1;
    private static final int MAX_BIOME_PALETTE_SIZE = 0xFFFF;

    /** Symmetric encode/decode limit on raw UTF biome dictionary bytes inside Frame 1 (1 MiB). */
    public static final int MAX_BIOME_DICTIONARY_RAW_BYTES = 1 * 1024 * 1024;
    /** Maximum Frame 1 compressed length (4 MiB, generous headroom over 2.69 MiB worst raw). */
    public static final int MAX_V7_COMPRESSED_BYTES = 4 * 1024 * 1024;
    /** Maximum Frame 2 raw byte budget (16 MiB). */
    public static final int MAX_SHELL_SECTION_RAW_BYTES = SurfaceShellCodec.MAX_SHELL_SECTION_RAW_BYTES;
    /** Maximum Frame 2 compressed length (16 MiB + 64 KiB, covers incompressible Deflate overhead). */
    public static final int MAX_SHELL_COMPRESSED_BYTES = SurfaceShellCodec.MAX_SHELL_COMPRESSED_BYTES;
    /** Bounds concurrent Frame 2 compression buffers during multi-region flushes (Section 2.4). */
    public static final int MAX_CONCURRENT_SHELL_ENCODES = 2;

    private static final Semaphore SHELL_ENCODE_SEMAPHORE = new Semaphore(MAX_CONCURRENT_SHELL_ENCODES);

    private RegionFileCodec() {
    }

    /** Copies one 16x16 chunk's table entry, all 10 column planes, and optional ChunkShell from {@code source} into {@code target}. */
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
        if (target.chunkShells() != null) {
            target.chunkShells()[chunkIndex] = source.chunkShells() != null
                ? source.chunkShells()[chunkIndex]
                : null;
        }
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

    /** Corrupt, foreign, or version/coordinate-mismatched region file. Callers should quarantine or isolate Frame 2. */
    public static final class RegionFileException extends Exception {
        public RegionFileException(final String message) {
            super(message);
        }

        public RegionFileException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    /** Result of 2D-only {@link #decodeColumnsOnly} (never decompresses or allocates Frame 2). */
    public record ColumnsDecodeResult(
        RegionData data,
        int schemaVersion,
        boolean hasSurfaceShell
    ) {
    }

    /** Result of full decode with Frame 2 corruption isolation (keeps valid Frame 1 if Frame 2 fails). */
    public record IsolatedDecodeResult(
        RegionData data,
        int schemaVersion,
        boolean hasSurfaceShell,
        boolean frame2Corrupt,
        String frame2Error
    ) {
    }

    /**
     * Plain data carrier for one region's worth of decoded/to-be-encoded columns plus optional
     * 256-slot {@link ChunkShell} array. Deliberately not {@link RegionColumns} itself, so the
     * codec has no locking/threading concerns and is trivial to unit test with hand-built arrays.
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
        byte[] light,
        ChunkShell[] chunkShells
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
            if (chunkShells != null) {
                requireLength("chunkShells", chunkShells.length, CHUNK_TABLE_ENTRIES);
            }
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
            final int[] xaeroBaseArgb,
            final int[] biomeTint,
            final int[] overlayArgb,
            final int[] xaeroOverlayArgb,
            final byte[] light
        ) {
            this(
                rx, rz, lastWriteEpochMs, chunkSourceOrdinal, chunkUpdateEpochSeconds,
                chunkSourceRevision, surfaceY, fluidDepth, kind, biomeId,
                baseArgb, xaeroBaseArgb, biomeTint, overlayArgb, xaeroOverlayArgb, light, null
            );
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
                baseArgb, baseArgb, biomeTint, overlayArgb, overlayArgb, light, null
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
                baseArgb, baseArgb, biomeTint, overlayArgb, overlayArgb, light, null
            );
        }

        /** Returns a deep array copy with {@code newLastWriteEpochMs} ready for in-place chunk merges. */
        public RegionData copy(final long newLastWriteEpochMs) {
            return new RegionData(
                rx, rz, newLastWriteEpochMs,
                chunkSourceOrdinal.clone(), chunkUpdateEpochSeconds.clone(), chunkSourceRevision.clone(),
                surfaceY.clone(), fluidDepth.clone(), kind.clone(), biomeId.clone(),
                baseArgb.clone(), xaeroBaseArgb.clone(), biomeTint.clone(),
                overlayArgb.clone(), xaeroOverlayArgb.clone(), light.clone(),
                chunkShells == null ? null : chunkShells.clone()
            );
        }

        public RegionData withChunkShells(final ChunkShell[] shells) {
            return new RegionData(
                rx, rz, lastWriteEpochMs, chunkSourceOrdinal, chunkUpdateEpochSeconds,
                chunkSourceRevision, surfaceY, fluidDepth, kind, biomeId,
                baseArgb, xaeroBaseArgb, biomeTint, overlayArgb, xaeroOverlayArgb, light, shells
            );
        }

        public boolean hasAnyShell() {
            return RegionFileCodec.hasAnyShell(chunkShells);
        }

        private static void requireLength(final String name, final int actual, final int expected) {
            if (actual != expected) {
                throw new IllegalArgumentException(name + " must have " + expected + " entries, got " + actual);
            }
        }
    }

    public static boolean hasAnyShell(final ChunkShell[] shells) {
        if (shells == null) {
            return false;
        }
        for (final ChunkShell s : shells) {
            if (s != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes Schema v8 header + chunk table (raw) + length-prefixed Frame 1 (Deflate v7 columns)
     * + optional length-prefixed Frame 2 (Deflate {@code SurfaceShellSection}) to {@code rawOut}.
     * Does not close {@code rawOut}.
     */
    public static void encode(final OutputStream rawOut, final int layerOrdinal, final RegionData data) throws IOException {
        final boolean hasShells = hasAnyShell(data.chunkShells());

        // Prepare Frame 1 compressed bytes up front so u32 v7CompressedLen is exact
        final byte[] v7Compressed = encodeFrame1(data);
        if (v7Compressed.length == 0 || v7Compressed.length > MAX_V7_COMPRESSED_BYTES) {
            throw new IOException("Frame 1 compressed size out of bounds: " + v7Compressed.length);
        }

        // Prepare Frame 2 under concurrency semaphore (max 2 concurrent 16 MiB buffers)
        byte[] frame2Bytes = null;
        if (hasShells) {
            SHELL_ENCODE_SEMAPHORE.acquireUninterruptibly();
            try {
                final SurfaceShellCodec.EncodeResult enc = SurfaceShellCodec.encodeFrame(data.chunkShells());
                frame2Bytes = enc.frameBytes();
            } finally {
                SHELL_ENCODE_SEMAPHORE.release();
            }
        }

        final DataOutputStream header = new DataOutputStream(rawOut);
        header.write(MAGIC);
        header.writeByte(FORMAT_VERSION);
        header.writeByte(SCHEMA_VERSION);
        header.writeByte(SOURCE_CLASS);
        header.writeByte(layerOrdinal);
        header.writeInt(data.rx());
        header.writeInt(data.rz());
        header.writeLong(data.lastWriteEpochMs());
        final byte[] reserved = new byte[HEADER_RESERVED_SIZE];
        if (hasShells) {
            reserved[0] = HEADER_FLAG_HAS_SURFACE_SHELL;
        }
        header.write(reserved);

        for (int i = 0; i < CHUNK_TABLE_ENTRIES; i++) {
            header.writeByte(data.chunkSourceOrdinal()[i]);
            header.writeInt(data.chunkUpdateEpochSeconds()[i]);
            header.writeLong(data.chunkSourceRevision()[i]);
        }

        // Frame 1: u32 v7CompressedLen + Deflate(biomeDict + columns)
        header.writeInt(v7Compressed.length);
        header.write(v7Compressed);

        // Frame 2 (iff HAS_SURFACE_SHELL): u32 shellCompressedLen + u32 shellRawLen + Deflate(SurfaceShellSection)
        if (frame2Bytes != null && frame2Bytes.length > 0) {
            header.write(frame2Bytes);
        }
        header.flush();
    }

    private static byte[] encodeFrame1(final RegionData data) throws IOException {
        final Map<String, Integer> biomePalette = biomePalette(data.biomeId());
        final ByteArrayOutputStream compOut = new ByteArrayOutputStream(32 * 1024);
        final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            final DeflaterOutputStream compressed = new DeflaterOutputStream(compOut, deflater, 8192);
            final DataOutputStream columns = new DataOutputStream(compressed);
            columns.writeInt(biomePalette.size());
            for (final String biomeId : biomePalette.keySet()) {
                columns.writeUTF(biomeId);
            }
            // Pack 65536 * 27B records into one big-endian buffer before bulk writing to Deflater
            final byte[] records = new byte[COLUMN_COUNT * COLUMN_RECORD_SIZE];
            final ByteBuffer buf = ByteBuffer.wrap(records);
            final short[] surfaceY = data.surfaceY();
            final byte[] fluidDepth = data.fluidDepth();
            final byte[] kind = data.kind();
            final String[] biomeIds = data.biomeId();
            final int[] baseArgb = data.baseArgb();
            final int[] xaeroBaseArgb = data.xaeroBaseArgb();
            final int[] biomeTint = data.biomeTint();
            final int[] overlayArgb = data.overlayArgb();
            final int[] xaeroOverlayArgb = data.xaeroOverlayArgb();
            final byte[] light = data.light();
            for (int i = 0, off = 0; i < COLUMN_COUNT; i++, off += COLUMN_RECORD_SIZE) {
                buf.putShort(off, surfaceY[i]);
                records[off + 2] = fluidDepth[i];
                records[off + 3] = kind[i];
                buf.putShort(off + 4, (short) (biomeIds[i] == null ? 0 : biomePalette.get(biomeIds[i])));
                buf.putInt(off + 6, baseArgb[i]);
                buf.putInt(off + 10, xaeroBaseArgb[i]);
                buf.putInt(off + 14, biomeTint[i]);
                buf.putInt(off + 18, overlayArgb[i]);
                buf.putInt(off + 22, xaeroOverlayArgb[i]);
                records[off + 26] = light[i];
            }
            columns.write(records);
            columns.flush();
            compressed.finish();
        } finally {
            deflater.end();
        }
        return compOut.toByteArray();
    }

    private static Map<String, Integer> biomePalette(final String[] biomeIds) throws IOException {
        final Map<String, Integer> palette = new LinkedHashMap<>();
        long dictBytes = 4L; // i32 count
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
                dictBytes += 2L + modifiedUtf8Length(biomeId);
                if (dictBytes > MAX_BIOME_DICTIONARY_RAW_BYTES) {
                    throw new IOException(
                        "biome dictionary exceeds " + MAX_BIOME_DICTIONARY_RAW_BYTES + " bytes"
                    );
                }
                palette.put(biomeId, palette.size() + 1);
            }
        }
        return palette;
    }

    private static int modifiedUtf8Length(final String s) {
        int len = 0;
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                len += 1;
            } else if (c > 0x07FF) {
                len += 3;
            } else {
                len += 2;
            }
        }
        return len;
    }

    private record ParsedHeader(
        int schemaVersion,
        int rx,
        int rz,
        long lastWriteEpochMs,
        boolean hasSurfaceShell
    ) {
    }

    private static ParsedHeader readAndValidateHeader(
        final DataInputStream header,
        final int expectedRx,
        final int expectedRz,
        final int expectedLayerOrdinal
    ) throws IOException, RegionFileException {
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
        final byte[] reserved = new byte[HEADER_RESERVED_SIZE];
        header.readFully(reserved);

        boolean hasSurfaceShell = false;
        if (schemaVersion >= 8) {
            if ((reserved[0] & ~HEADER_FLAG_HAS_SURFACE_SHELL) != 0) {
                throw new RegionFileException("unsupported v8 header flags: 0x" + Integer.toHexString(reserved[0] & 0xFF));
            }
            for (int i = 1; i < reserved.length; i++) {
                if (reserved[i] != 0) {
                    throw new RegionFileException("non-zero reserved header byte at index " + i);
                }
            }
            hasSurfaceShell = (reserved[0] & HEADER_FLAG_HAS_SURFACE_SHELL) != 0;
        }
        return new ParsedHeader(schemaVersion, rx, rz, lastWriteEpochMs, hasSurfaceShell);
    }

    /**
     * 2D-only decode (Section 2.4): decodes Header + ChunkTable + Frame 1 only and returns immediately
     * without reading, decompressing, or allocating Frame 2. Records {@code hasSurfaceShell} so 2.5D
     * can lazily hydrate Frame 2 on demand via {@link #decodeShellsOnly}.
     */
    public static ColumnsDecodeResult decodeColumnsOnly(
        final InputStream rawIn,
        final int expectedRx,
        final int expectedRz,
        final int expectedLayerOrdinal
    ) throws IOException, RegionFileException {
        final DataInputStream header = new DataInputStream(rawIn);
        final ParsedHeader hdr = readAndValidateHeader(header, expectedRx, expectedRz, expectedLayerOrdinal);
        final int schemaVersion = hdr.schemaVersion();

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
                chunkSourceOrdinal[i] = remapLegacySourceOrdinal(chunkSourceOrdinal[i]);
            }
        }

        final SurfaceShellCodec.BoundedInputStream boundedComp;
        final InputStream frame1Source;
        if (schemaVersion >= 8) {
            final long v7CompLen = Integer.toUnsignedLong(header.readInt());
            if (v7CompLen == 0 || v7CompLen > MAX_V7_COMPRESSED_BYTES) {
                throw new RegionFileException("invalid v7CompressedLen: " + v7CompLen);
            }
            boundedComp = new SurfaceShellCodec.BoundedInputStream(rawIn, v7CompLen);
            frame1Source = boundedComp;
        } else {
            boundedComp = null;
            frame1Source = rawIn;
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
            final InflaterInputStream infIn = new InflaterInputStream(frame1Source, inflater, 8192);
            final SurfaceShellCodec.BoundedInputStream dictBound =
                new SurfaceShellCodec.BoundedInputStream(infIn, MAX_BIOME_DICTIONARY_RAW_BYTES);
            final DataInputStream dictIn = new DataInputStream(dictBound);
            final int biomePaletteSize;
            final String[] biomePalette;
            try {
                biomePaletteSize = dictIn.readInt();
                if (biomePaletteSize < 0 || biomePaletteSize > MAX_BIOME_PALETTE_SIZE) {
                    throw new RegionFileException("invalid biome palette size " + biomePaletteSize);
                }
                biomePalette = new String[biomePaletteSize + 1];
                for (int i = 1; i <= biomePaletteSize; i++) {
                    biomePalette[i] = dictIn.readUTF();
                    if (biomePalette[i].isEmpty()) {
                        throw new RegionFileException("empty biome identifier at palette index " + i);
                    }
                }
            } catch (final EOFException e) {
                if (dictBound.remaining() == 0) {
                    throw new RegionFileException(
                        "biome dictionary exceeds " + MAX_BIOME_DICTIONARY_RAW_BYTES + " bytes", e
                    );
                }
                throw new RegionFileException("truncated Frame 1 biome dictionary: " + e.getMessage(), e);
            }

            final DataInputStream columns = new DataInputStream(infIn);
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

            if (schemaVersion >= 8) {
                // Strict Frame 1 end-of-frame contract (Section 2.4)
                if (infIn.read() != -1) {
                    throw new RegionFileException("extra decompressed bytes in Frame 1");
                }
                if (!inflater.finished() || boundedComp.remaining() != 0 || inflater.getRemaining() != 0) {
                    throw new RegionFileException("Frame 1 Deflate stream did not terminate cleanly");
                }
                if (!hdr.hasSurfaceShell() && rawIn.read() != -1) {
                    throw new RegionFileException("trailing bytes after Frame 1 EOF");
                }
            }
        } catch (final EOFException e) {
            throw new RegionFileException("truncated Frame 1 column body: " + e.getMessage(), e);
        } catch (final ZipException e) {
            throw new RegionFileException("corrupt Frame 1 Deflate stream: " + e.getMessage(), e);
        } catch (final UTFDataFormatException e) {
            throw new RegionFileException("corrupt Frame 1 biome UTF string: " + e.getMessage(), e);
        } finally {
            inflater.end();
        }

        final RegionData data = new RegionData(
            hdr.rx(), hdr.rz(), hdr.lastWriteEpochMs(),
            chunkSourceOrdinal, chunkUpdateEpochSeconds, chunkSourceRevision,
            surfaceY, fluidDepth, kind, biomeId, baseArgb, xaeroBaseArgb,
            biomeTint, overlayArgb, xaeroOverlayArgb, light, null
        );
        return new ColumnsDecodeResult(data, schemaVersion, hdr.hasSurfaceShell());
    }

    /**
     * Lazy Frame 2-only decode (Section 3.2.2): validates Header and {@code v7CompressedLen},
     * skips Frame 1 via {@link InputStream#skipNBytes(long)} without decompressing it, and decodes
     * Frame 2. Returns {@code null} for legacy v3–v7 files or v8 files without {@code HAS_SURFACE_SHELL}.
     */
    public static ChunkShell[] decodeShellsOnly(
        final InputStream rawIn,
        final int expectedRx,
        final int expectedRz,
        final int expectedLayerOrdinal
    ) throws IOException, RegionFileException {
        final DataInputStream header = new DataInputStream(rawIn);
        try {
            final ParsedHeader hdr = readAndValidateHeader(header, expectedRx, expectedRz, expectedLayerOrdinal);
            if (hdr.schemaVersion() < 8 || !hdr.hasSurfaceShell()) {
                return null;
            }
            rawIn.skipNBytes(CHUNK_TABLE_SIZE);
            final long v7CompLen = Integer.toUnsignedLong(header.readInt());
            if (v7CompLen == 0 || v7CompLen > MAX_V7_COMPRESSED_BYTES) {
                throw new RegionFileException("invalid v7CompressedLen while skipping Frame 1: " + v7CompLen);
            }
            rawIn.skipNBytes(v7CompLen);
            return SurfaceShellCodec.decodeFrameStream(rawIn, true);
        } catch (final java.io.EOFException e) {
            throw new RegionFileException("truncated Frame 2 SurfaceShellSection: " + e.getMessage(), e);
        } catch (final SurfaceShellCodec.ShellFormatException e) {
            throw new RegionFileException("corrupt Frame 2 SurfaceShellSection: " + e.getMessage(), e);
        }
    }

    /**
     * Full strict decode of Frame 1 + Frame 2 (if present). Any Frame 2 format or contract error
     * throws {@link RegionFileException}.
     */
    public static RegionData decode(
        final InputStream rawIn,
        final int expectedRx,
        final int expectedRz,
        final int expectedLayerOrdinal
    ) throws IOException, RegionFileException {
        final ColumnsDecodeResult cols = decodeColumnsOnly(rawIn, expectedRx, expectedRz, expectedLayerOrdinal);
        if (!cols.hasSurfaceShell()) {
            return cols.data();
        }
        try {
            final ChunkShell[] shells = SurfaceShellCodec.decodeFrameStream(rawIn, true);
            return cols.data().withChunkShells(shells);
        } catch (final SurfaceShellCodec.ShellFormatException e) {
            throw new RegionFileException("corrupt Frame 2 SurfaceShellSection: " + e.getMessage(), e);
        }
    }

    /**
     * Full decode with Frame 2 corruption isolation (Section 2.4): if Frame 1 succeeds and Frame 2
     * fails structural/Deflate validation, preserves the valid Frame 1 {@link RegionData} and flags
     * {@code frame2Corrupt = true} so the caller can enter {@code CORRUPT_FALLBACK} instead of
     * quarantining the whole region.
     */
    public static IsolatedDecodeResult decodeWithFrame2Isolation(
        final InputStream rawIn,
        final int expectedRx,
        final int expectedRz,
        final int expectedLayerOrdinal
    ) throws IOException, RegionFileException {
        final ColumnsDecodeResult cols = decodeColumnsOnly(rawIn, expectedRx, expectedRz, expectedLayerOrdinal);
        if (!cols.hasSurfaceShell()) {
            return new IsolatedDecodeResult(cols.data(), cols.schemaVersion(), false, false, null);
        }
        try {
            final ChunkShell[] shells = SurfaceShellCodec.decodeFrameStream(rawIn, true);
            return new IsolatedDecodeResult(
                cols.data().withChunkShells(shells), cols.schemaVersion(), true, false, null
            );
        } catch (final SurfaceShellCodec.ShellFormatException e) {
            return new IsolatedDecodeResult(
                cols.data(), cols.schemaVersion(), true, true, e.getMessage()
            );
        }
    }

    /**
     * Peeks the first 6 header bytes of an existing region file and returns its schema version
     * if it has valid {@link #MAGIC} and {@link #FORMAT_VERSION}, or {@code -1} otherwise.
     */
    public static int peekSchemaVersion(final InputStream in) throws IOException {
        final byte[] head = in.readNBytes(6);
        if (head.length < 6) {
            return -1;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (head[i] != MAGIC[i]) {
                return -1;
            }
        }
        if ((head[4] & 0xFF) != FORMAT_VERSION) {
            return -1;
        }
        return head[5] & 0xFF;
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
