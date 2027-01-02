package cn.net.rms.confluxmap.core.model;

import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SampleSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Prototype {@code .cfr} Schema v8 Frame 2 ({@code SurfaceShellSection}) codec + Section 2.4
 * two-phase fair trimming for benchmarking disk size, compression ratio, and 18.07 MiB worst-case
 * trimming latency (ABI not frozen until Step 1–2 validation completes).
 */
public final class SurfaceShellCodec {
    public static final int SHELL_FORMAT_VERSION = 1;
    public static final int MAX_SHELL_SECTION_RAW_BYTES = 16 * 1024 * 1024; // 16 MiB
    public static final int MAX_SHELL_COMPRESSED_BYTES = MAX_SHELL_SECTION_RAW_BYTES + 64 * 1024; // 16 MiB + 64 KiB

    private SurfaceShellCodec() {
    }

    public record EncodeResult(
        byte[] frameBytes,
        int rawBytes,
        int compressedBytes,
        int presentChunks,
        boolean trimmed,
        int trimmedChunks,
        long trimNanos
    ) {
    }

    /**
     * Encodes up to 256 {@link ChunkShell} slots into a length-prefixed Deflate Frame 2:
     * {@code u32 shellCompressedLen + u32 shellRawLen + Deflate(SurfaceShellSection)}.
     *
     * <p>Automatically runs Section 2.4 two-phase fair trimming if raw bytes exceed 16 MiB without
     * mutating the caller's {@code shells256} array or allocating transient {@link ChunkShell} copies.
     */
    public static EncodeResult encodeFrame(final ChunkShell[] shells256) throws IOException {
        if (shells256.length != 256) {
            throw new IllegalArgumentException("Expected 256 chunk slots");
        }
        int rawEstimate = 3; // u8 version + u16 presentChunkCount
        int present = 0;
        for (int i = 0; i < 256; i++) {
            if (shells256[i] != null) {
                present++;
                rawEstimate += shells256[i].wireByteSize();
            }
        }
        if (present == 0) {
            return new EncodeResult(new byte[0], 0, 0, 0, false, 0, 0L);
        }

        final int[] kCap = new int[256];
        final boolean[] layerTrimmed = new boolean[256];
        final boolean[] stripTextures = new boolean[256];
        boolean trimmed = false;
        int trimmedChunks = 0;
        long trimNanos = 0L;
        TrimScratch scratch = null;
        if (rawEstimate > MAX_SHELL_SECTION_RAW_BYTES) {
            final long t0 = System.nanoTime();
            trimmedChunks = computeWaterFillingCaps(shells256, kCap, layerTrimmed, stripTextures);
            trimNanos = System.nanoTime() - t0;
            trimmed = true;
            scratch = new TrimScratch();
        }

        final int rawCapacity = Math.min(rawEstimate, MAX_SHELL_SECTION_RAW_BYTES);
        final byte[] rawBuf = new byte[rawCapacity];
        final ByteCursor out = new ByteCursor(rawBuf);
        out.putByte(SHELL_FORMAT_VERSION);
        out.putShort(present);

        for (int cIdx = 0; cIdx < 256; cIdx++) {
            final ChunkShell s = shells256[cIdx];
            if (s == null) continue;
            final boolean keepTextures = !trimmed || !stripTextures[cIdx];
            if (trimmed && layerTrimmed[cIdx]) {
                final long tChunk = System.nanoTime();
                trimChunkIntoScratch(s, kCap[cIdx], scratch);
                trimNanos += System.nanoTime() - tChunk;
                writeTrimmedChunk(out, cIdx, s, scratch, keepTextures);
            } else {
                writeChunkDirect(out, cIdx, s, keepTextures);
            }
        }

        final int rawLen = out.pos;
        if (rawLen > MAX_SHELL_SECTION_RAW_BYTES) {
            throw new IllegalStateException("Raw shell section exceeded 16 MiB after trimming: " + rawLen);
        }

        final ByteArrayOutputStream compOut = new ByteArrayOutputStream(Math.max(256, rawLen / 4 + 72));
        // Reserve 8-byte frame header [compLen, rawLen] in-place to avoid a second full-array copy.
        compOut.write(0); compOut.write(0); compOut.write(0); compOut.write(0);
        compOut.write(0); compOut.write(0); compOut.write(0); compOut.write(0);
        final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try (DeflaterOutputStream defOut = new DeflaterOutputStream(compOut, deflater, 8192)) {
            defOut.write(rawBuf, 0, rawLen);
        } finally {
            deflater.end();
        }
        final byte[] framed = compOut.toByteArray();
        final int compBytesLen = framed.length - 8;
        if (compBytesLen > MAX_SHELL_COMPRESSED_BYTES) {
            throw new IOException("Compressed shell section exceeded limit: " + compBytesLen);
        }
        putIntBE(framed, 0, compBytesLen);
        putIntBE(framed, 4, rawLen);
        return new EncodeResult(
            framed, rawLen, compBytesLen, present,
            trimmed, trimmedChunks, trimNanos
        );
    }

    private static void writeChunkDirect(
        final ByteCursor out,
        final int cIdx,
        final ChunkShell s,
        final boolean includeTextures
    ) {
        final int[] palTop = s.rawPaletteTop();
        final int[] palSide = s.rawPaletteSide();
        final int palSize = palTop.length;
        final boolean writeTex = includeTextures && s.hasTextures() && palSize > 0;
        byte qf = s.chunkQualityFlags();
        if (!writeTex) {
            qf = (byte) (qf & ~ChunkShell.CHUNK_FLAG_HAS_TEXTURES);
        }
        out.putByte(cIdx);
        out.putByte(qf);
        out.putByte(s.shellSource().ordinal());
        out.putLong(s.shellRevision());
        out.putInt(s.chunkWaterArgb());
        out.putShort(s.minY());
        out.putShort(s.maxY());
        out.putShort(palSize);
        out.putInts(palTop, palSize);
        out.putInts(palSide, palSize);
        if (writeTex) {
            writeTexturePalette(
                out, s.rawPaletteTopTexSlot(), s.rawPaletteSideTexSlot(),
                s.rawPaletteTopTintArgb(), s.rawPaletteSideTintArgb(), palSize
            );
        }
        final int[] offsets = s.rawColOffsets();
        final byte[] buf = out.buf;
        int p = out.pos;
        for (int col = 0; col < ChunkShell.COLUMNS; col++) {
            buf[p++] = (byte) (offsets[col + 1] - offsets[col]);
        }
        out.pos = p;
        final int n = s.nodeCount();
        out.putShorts(s.rawYTop(), n);
        out.putBytes(s.rawThicknessMinus1(), n);
        out.putBytes(s.rawShape(), n);
        out.putShorts(s.rawMeta(), n);
        out.putBytes(s.rawFlags(), n);
        out.putShorts(s.rawPaletteIdx(), n);
        out.putBytes(s.rawLight(), n);
    }

    private static void writeTrimmedChunk(
        final ByteCursor out,
        final int cIdx,
        final ChunkShell src,
        final TrimScratch sc,
        final boolean includeTextures
    ) {
        final boolean hasTex = includeTextures && src.hasTextures() && sc.palCount > 0;
        byte qf = (byte) (src.chunkQualityFlags() | ChunkShell.CHUNK_FLAG_HAS_LAYER_TRUNCATION);
        if (!hasTex) {
            qf = (byte) (qf & ~ChunkShell.CHUNK_FLAG_HAS_TEXTURES);
        }
        out.putByte(cIdx);
        out.putByte(qf);
        out.putByte(src.shellSource().ordinal());
        out.putLong(src.shellRevision());
        out.putInt(src.chunkWaterArgb());
        out.putShort(sc.nodeCount == 0 ? ChunkSnapshot.NO_SURFACE : sc.minY);
        out.putShort(sc.nodeCount == 0 ? ChunkSnapshot.NO_SURFACE : sc.maxY);
        final int palSize = sc.palCount;
        out.putShort(palSize);
        out.putInts(sc.newPalTop, palSize);
        out.putInts(sc.newPalSide, palSize);
        if (hasTex) {
            writeTexturePalette(
                out, sc.newPalTopTex, sc.newPalSideTex,
                sc.newPalTopTint, sc.newPalSideTint, palSize
            );
        }
        final int[] offsets = sc.colOffsets;
        final byte[] buf = out.buf;
        int p = out.pos;
        for (int col = 0; col < ChunkShell.COLUMNS; col++) {
            buf[p++] = (byte) (offsets[col + 1] - offsets[col]);
        }
        out.pos = p;
        final int n = sc.nodeCount;
        out.putShorts(sc.yTop, n);
        out.putBytes(sc.thick, n);
        out.putBytes(sc.shape, n);
        out.putShorts(sc.meta, n);
        out.putBytes(sc.flags, n);
        out.putShorts(sc.palIdx, n);
        out.putBytes(sc.light, n);
    }

    static int texturePaletteWireBytes(
        final int[] topTex,
        final int[] sideTex,
        final int palSize
    ) {
        if (palSize <= 0) {
            return 0;
        }
        // topTint(4*P) + sideTint(4*P) + uniqueCount(2) + localSpriteTable + 4*u16 indices(8*P)
        int bytes = palSize * 16 + 2;
        final Map<Integer, Integer> seen = new HashMap<>(Math.max(16, palSize));
        for (int i = 0; i < palSize; i++) {
            bytes += spriteWireContribution(BlockTextureRegistry.baseTexId(topTex[i]), seen);
            bytes += spriteWireContribution(BlockTextureRegistry.overlayTexId(topTex[i]), seen);
            bytes += spriteWireContribution(BlockTextureRegistry.baseTexId(sideTex[i]), seen);
            bytes += spriteWireContribution(BlockTextureRegistry.overlayTexId(sideTex[i]), seen);
        }
        return bytes;
    }

    private static int spriteWireContribution(final int globalId, final Map<Integer, Integer> seen) {
        if (globalId == BlockTextureRegistry.UNTEXTURED || seen.containsKey(globalId)) {
            return 0;
        }
        final String s = BlockTextureRegistry.spriteId(globalId);
        if (s == null || s.isEmpty()) {
            return 0;
        }
        final int utf8Len = s.getBytes(StandardCharsets.UTF_8).length;
        if (utf8Len > BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES) {
            return 0;
        }
        seen.put(globalId, seen.size() + 1);
        return 2 + utf8Len;
    }

    private static void writeTexturePalette(
        final ByteCursor out,
        final int[] topTex,
        final int[] sideTex,
        final int[] topTint,
        final int[] sideTint,
        final int palSize
    ) {
        out.putInts(topTint, palSize);
        out.putInts(sideTint, palSize);
        final Map<Integer, Integer> localMap = new HashMap<>(Math.max(16, palSize));
        final List<byte[]> utf8Strings = new ArrayList<>(Math.max(16, palSize));
        for (int i = 0; i < palSize; i++) {
            collectLocalSprite(BlockTextureRegistry.baseTexId(topTex[i]), localMap, utf8Strings);
            collectLocalSprite(BlockTextureRegistry.overlayTexId(topTex[i]), localMap, utf8Strings);
            collectLocalSprite(BlockTextureRegistry.baseTexId(sideTex[i]), localMap, utf8Strings);
            collectLocalSprite(BlockTextureRegistry.overlayTexId(sideTex[i]), localMap, utf8Strings);
        }
        out.putShort(utf8Strings.size());
        for (int i = 0; i < utf8Strings.size(); i++) {
            final byte[] b = utf8Strings.get(i);
            out.putShort(b.length);
            out.putBytes(b, b.length);
        }
        for (int i = 0; i < palSize; i++) {
            out.putShort(localMap.getOrDefault(BlockTextureRegistry.baseTexId(topTex[i]), 0));
            out.putShort(localMap.getOrDefault(BlockTextureRegistry.overlayTexId(topTex[i]), 0));
            out.putShort(localMap.getOrDefault(BlockTextureRegistry.baseTexId(sideTex[i]), 0));
            out.putShort(localMap.getOrDefault(BlockTextureRegistry.overlayTexId(sideTex[i]), 0));
        }
    }

    private static void collectLocalSprite(
        final int globalId,
        final Map<Integer, Integer> localMap,
        final List<byte[]> utf8Strings
    ) {
        if (globalId == BlockTextureRegistry.UNTEXTURED || localMap.containsKey(globalId)) {
            return;
        }
        final String s = BlockTextureRegistry.spriteId(globalId);
        if (s == null || s.isEmpty()) {
            return;
        }
        final byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES) {
            return;
        }
        utf8Strings.add(utf8);
        localMap.put(globalId, utf8Strings.size());
    }

    private static void putIntBE(final byte[] buf, final int off, final int v) {
        buf[off] = (byte) (v >>> 24);
        buf[off + 1] = (byte) (v >>> 16);
        buf[off + 2] = (byte) (v >>> 8);
        buf[off + 3] = (byte) v;
    }

    private static final class ByteCursor {
        final byte[] buf;
        int pos;

        ByteCursor(final byte[] buf) {
            this.buf = buf;
        }

        void putByte(final int v) {
            buf[pos++] = (byte) v;
        }

        void putShort(final int v) {
            final int p = pos;
            buf[p] = (byte) (v >>> 8);
            buf[p + 1] = (byte) v;
            pos = p + 2;
        }

        void putInt(final int v) {
            final int p = pos;
            buf[p] = (byte) (v >>> 24);
            buf[p + 1] = (byte) (v >>> 16);
            buf[p + 2] = (byte) (v >>> 8);
            buf[p + 3] = (byte) v;
            pos = p + 4;
        }

        void putLong(final long v) {
            putInt((int) (v >>> 32));
            putInt((int) v);
        }

        void putBytes(final byte[] src, final int len) {
            System.arraycopy(src, 0, buf, pos, len);
            pos += len;
        }

        void putShorts(final short[] src, final int len) {
            final byte[] b = buf;
            int p = pos;
            for (int i = 0; i < len; i++) {
                final short v = src[i];
                b[p] = (byte) (v >>> 8);
                b[p + 1] = (byte) v;
                p += 2;
            }
            pos = p;
        }

        void putInts(final int[] src, final int len) {
            final byte[] b = buf;
            int p = pos;
            for (int i = 0; i < len; i++) {
                final int v = src[i];
                b[p] = (byte) (v >>> 24);
                b[p + 1] = (byte) (v >>> 16);
                b[p + 2] = (byte) (v >>> 8);
                b[p + 3] = (byte) v;
                p += 4;
            }
            pos = p;
        }
    }

    private static final class TrimScratch {
        final int[] palRemap = new int[ChunkShell.MAX_PALETTE_PER_CHUNK];
        final int[] newPalTop = new int[ChunkShell.MAX_PALETTE_PER_CHUNK];
        final int[] newPalSide = new int[ChunkShell.MAX_PALETTE_PER_CHUNK];
        final int[] newPalTopTex = new int[ChunkShell.MAX_PALETTE_PER_CHUNK];
        final int[] newPalSideTex = new int[ChunkShell.MAX_PALETTE_PER_CHUNK];
        final int[] newPalTopTint = new int[ChunkShell.MAX_PALETTE_PER_CHUNK];
        final int[] newPalSideTint = new int[ChunkShell.MAX_PALETTE_PER_CHUNK];
        final int[] colOffsets = new int[ChunkShell.COLUMNS + 1];
        final short[] yTop = new short[ChunkShell.MAX_NODES_PER_CHUNK];
        final byte[] thick = new byte[ChunkShell.MAX_NODES_PER_CHUNK];
        final byte[] shape = new byte[ChunkShell.MAX_NODES_PER_CHUNK];
        final short[] meta = new short[ChunkShell.MAX_NODES_PER_CHUNK];
        final byte[] flags = new byte[ChunkShell.MAX_NODES_PER_CHUNK];
        final short[] palIdx = new short[ChunkShell.MAX_NODES_PER_CHUNK];
        final byte[] light = new byte[ChunkShell.MAX_NODES_PER_CHUNK];
        final int[] gaps = new int[ChunkShell.MAX_LAYERS_PER_COL_WIRE];
        int palCount;
        int nodeCount;
        short minY;
        short maxY;
    }

    /** Typed format/invariant error for Frame 2 payloads, distinct from transient disk IO errors. */
    public static final class ShellFormatException extends IOException {
        public ShellFormatException(final String message) {
            super(message);
        }

        public ShellFormatException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Decodes a length-prefixed Frame 2 from a byte array with unsigned {@code u32} checks,
     * {@link BoundedInputStream} isolation, and strict end-of-frame contract validation (Section 2.4).
     */
    public static ChunkShell[] decodeFrame(final byte[] framedBytes) throws IOException {
        return decodeFrameStream(new ByteArrayInputStream(framedBytes), true);
    }

    /**
     * Decodes a length-prefixed Frame 2 directly from {@code rawIn} without consuming bytes beyond
     * the frame header+payload. When {@code requireEofAfterFrame} is true, verifies EOF immediately
     * after the compressed frame ends.
     */
    public static ChunkShell[] decodeFrameStream(
        final InputStream rawIn,
        final boolean requireEofAfterFrame
    ) throws IOException {
        final DataInputStream disHeader = new DataInputStream(rawIn);
        final long compLen;
        final long rawLen;
        try {
            compLen = Integer.toUnsignedLong(disHeader.readInt());
            rawLen = Integer.toUnsignedLong(disHeader.readInt());
        } catch (final java.io.EOFException e) {
            throw new ShellFormatException("Truncated Frame 2 length header", e);
        }
        if (compLen == 0 || compLen > MAX_SHELL_COMPRESSED_BYTES) {
            throw new ShellFormatException("shellCompressedLen out of range: " + compLen);
        }
        if (rawLen < 3 || rawLen > MAX_SHELL_SECTION_RAW_BYTES) {
            throw new ShellFormatException("shellRawLen out of range: " + rawLen);
        }

        final BoundedInputStream boundedComp = new BoundedInputStream(rawIn, compLen);
        final Inflater inflater = new Inflater();
        final InflaterInputStream infIn = new InflaterInputStream(boundedComp, inflater, 8192);
        final BoundedInputStream boundedRaw = new BoundedInputStream(infIn, rawLen);
        // Buffer reads from boundedRaw so DataInputStream does not invoke JNI Inflater.inflate
        // 1 byte at a time; boundedRaw caps reads at rawLen, preserving the exact frame boundary.
        final DataInputStream dis = new DataInputStream(new java.io.BufferedInputStream(boundedRaw, 8192));
        final int sampleSourceCount = SampleSource.values().length;
        final byte[] colCountsBuf = new byte[ChunkShell.COLUMNS];
        byte[] bulkBuf = new byte[8192];

        try {
            final int ver = dis.readUnsignedByte();
            if (ver != SHELL_FORMAT_VERSION) {
                throw new ShellFormatException("Unsupported shellFormatVersion: " + ver);
            }
            final int present = dis.readUnsignedShort();
            if (present < 1 || present > 256) {
                throw new ShellFormatException("Invalid presentChunkCount: " + present);
            }
            final ParsedChunk[] parsed = new ParsedChunk[present];
            final boolean[] seen = new boolean[256];
            for (int k = 0; k < present; k++) {
                final int chunkIndex = dis.readUnsignedByte();
                if (seen[chunkIndex]) {
                    throw new ShellFormatException("Duplicate chunkIndex: " + chunkIndex);
                }
                seen[chunkIndex] = true;
                final byte qFlags = dis.readByte();
                final int srcOrd = dis.readUnsignedByte();
                if (srcOrd >= sampleSourceCount) {
                    throw new ShellFormatException("Invalid shellSourceOrdinal: " + srcOrd);
                }
                final SampleSource source = SampleSource.byOrdinal(srcOrd);
                final long revision = dis.readLong();
                final int waterArgb = dis.readInt();
                final short minY = dis.readShort();
                final short maxY = dis.readShort();
                final int palSize = dis.readUnsignedShort();
                if (palSize > ChunkShell.MAX_PALETTE_PER_CHUNK) {
                    throw new ShellFormatException("paletteSize out of bounds: " + palSize);
                }
                final int palBytes = palSize * 4;
                if (palBytes > bulkBuf.length) {
                    bulkBuf = new byte[palBytes];
                }
                final int[] palTop = new int[palSize];
                final int[] palSide = new int[palSize];
                if (palSize > 0) {
                    dis.readFully(bulkBuf, 0, palBytes);
                    java.nio.ByteBuffer.wrap(bulkBuf, 0, palBytes).asIntBuffer().get(palTop);
                    dis.readFully(bulkBuf, 0, palBytes);
                    java.nio.ByteBuffer.wrap(bulkBuf, 0, palBytes).asIntBuffer().get(palSide);
                }
                int[] palTopTint = null;
                int[] palSideTint = null;
                String[] localSprites = null;
                int[] localTexIndices = null;
                if ((qFlags & ChunkShell.CHUNK_FLAG_HAS_TEXTURES) != 0 && palSize > 0) {
                    palTopTint = new int[palSize];
                    palSideTint = new int[palSize];
                    dis.readFully(bulkBuf, 0, palBytes);
                    java.nio.ByteBuffer.wrap(bulkBuf, 0, palBytes).asIntBuffer().get(palTopTint);
                    dis.readFully(bulkBuf, 0, palBytes);
                    java.nio.ByteBuffer.wrap(bulkBuf, 0, palBytes).asIntBuffer().get(palSideTint);
                    final int uniqueCount = dis.readUnsignedShort();
                    if (uniqueCount > ChunkShell.MAX_PALETTE_PER_CHUNK * 4) {
                        throw new ShellFormatException("Texture sprite table too large: " + uniqueCount);
                    }
                    localSprites = new String[uniqueCount];
                    for (int u = 0; u < uniqueCount; u++) {
                        final int strLen = dis.readUnsignedShort();
                        if (strLen > BlockTextureRegistry.MAX_SPRITE_ID_UTF8_BYTES) {
                            throw new ShellFormatException("Sprite ID too long: " + strLen);
                        }
                        if (strLen > bulkBuf.length) {
                            bulkBuf = new byte[strLen];
                        }
                        dis.readFully(bulkBuf, 0, strLen);
                        localSprites[u] = new String(bulkBuf, 0, strLen, StandardCharsets.UTF_8);
                    }
                    localTexIndices = new int[palSize * 4];
                    for (int pi = 0; pi < palSize; pi++) {
                        final int tb = dis.readUnsignedShort();
                        final int to = dis.readUnsignedShort();
                        final int sb = dis.readUnsignedShort();
                        final int so = dis.readUnsignedShort();
                        if (tb > uniqueCount || to > uniqueCount || sb > uniqueCount || so > uniqueCount) {
                            throw new ShellFormatException("Texture sprite index out of range");
                        }
                        final int base = pi * 4;
                        localTexIndices[base] = tb;
                        localTexIndices[base + 1] = to;
                        localTexIndices[base + 2] = sb;
                        localTexIndices[base + 3] = so;
                    }
                }

                dis.readFully(colCountsBuf);
                final int[] colOffsets = new int[ChunkShell.COLUMNS + 1];
                int totalNodes = 0;
                for (int c = 0; c < ChunkShell.COLUMNS; c++) {
                    final int cnt = colCountsBuf[c] & 0xFF;
                    if (cnt > ChunkShell.MAX_LAYERS_PER_COL_WIRE) {
                        throw new ShellFormatException("Layer count exceeds wire cap: " + cnt);
                    }
                    colOffsets[c] = totalNodes;
                    totalNodes += cnt;
                }
                colOffsets[ChunkShell.COLUMNS] = totalNodes;
                if (totalNodes > ChunkShell.MAX_NODES_PER_CHUNK) {
                    throw new ShellFormatException("Total chunk nodes exceed cap: " + totalNodes);
                }

                final short[] yTop = new short[totalNodes];
                final byte[] thick = new byte[totalNodes];
                final byte[] shape = new byte[totalNodes];
                final short[] meta = new short[totalNodes];
                final byte[] flags = new byte[totalNodes];
                final short[] palIdx = new short[totalNodes];
                final byte[] light = new byte[totalNodes];

                if (totalNodes > 0) {
                    final int shortBytes = totalNodes * 2;
                    if (shortBytes > bulkBuf.length) {
                        bulkBuf = new byte[shortBytes];
                    }
                    dis.readFully(bulkBuf, 0, shortBytes);
                    java.nio.ByteBuffer.wrap(bulkBuf, 0, shortBytes).asShortBuffer().get(yTop);
                    dis.readFully(thick);
                    dis.readFully(shape);
                    dis.readFully(bulkBuf, 0, shortBytes);
                    java.nio.ByteBuffer.wrap(bulkBuf, 0, shortBytes).asShortBuffer().get(meta);
                    dis.readFully(flags);
                    dis.readFully(bulkBuf, 0, shortBytes);
                    java.nio.ByteBuffer.wrap(bulkBuf, 0, shortBytes).asShortBuffer().get(palIdx);
                    dis.readFully(light);
                }

                final byte effectiveQFlags = localSprites != null
                    ? (byte) (qFlags | ChunkShell.CHUNK_FLAG_HAS_TEXTURES)
                    : (byte) (qFlags & ~ChunkShell.CHUNK_FLAG_HAS_TEXTURES);
                try {
                    ChunkShell.validateRawInvariants(
                        effectiveQFlags, palSize, minY, maxY,
                        colOffsets, yTop, thick, shape, meta, flags, palIdx, light
                    );
                } catch (final IllegalArgumentException e) {
                    throw new ShellFormatException("Invalid ChunkShell invariants at chunk " + chunkIndex + ": " + e.getMessage(), e);
                }
                parsed[k] = new ParsedChunk(
                    chunkIndex, effectiveQFlags, source, revision, waterArgb, minY, maxY,
                    palTop, palSide, palTopTint, palSideTint, localSprites, localTexIndices,
                    colOffsets, yTop, thick, shape, meta, flags, palIdx, light
                );
            }

            // Strict end-of-frame contract (Section 2.4): check dis.read() too because
            // BufferedInputStream may have eagerly buffered trailing bytes from boundedRaw.
            if (dis.read() != -1 || boundedRaw.remaining() != 0) {
                throw new ShellFormatException("Unconsumed raw bytes in Frame 2: " + boundedRaw.remaining());
            }
            if (infIn.read() != -1) {
                throw new ShellFormatException("Extra decompressed bytes beyond shellRawLen");
            }
            if (!inflater.finished() || boundedComp.remaining() != 0 || inflater.getRemaining() != 0) {
                throw new ShellFormatException("Deflate Frame 2 did not terminate cleanly");
            }
            if (requireEofAfterFrame && rawIn.read() != -1) {
                throw new ShellFormatException("Trailing bytes after Frame 2 EOF");
            }

            // Frame is fully validated: now commit sprite registrations into BlockTextureRegistry.
            final ChunkShell[] out = new ChunkShell[256];
            for (int k = 0; k < present; k++) {
                final ParsedChunk pc = parsed[k];
                int[] palTopTex = null;
                int[] palSideTex = null;
                if (pc.localSprites != null) {
                    final int uniqueCount = pc.localSprites.length;
                    final int[] localToGlobal = new int[uniqueCount + 1];
                    for (int u = 0; u < uniqueCount; u++) {
                        localToGlobal[u + 1] = BlockTextureRegistry.register(pc.localSprites[u]);
                    }
                    final int palSize = pc.palTop.length;
                    palTopTex = new int[palSize];
                    palSideTex = new int[palSize];
                    for (int pi = 0; pi < palSize; pi++) {
                        final int base = pi * 4;
                        palTopTex[pi] = BlockTextureRegistry.packTexSlot(
                            localToGlobal[pc.localTexIndices[base]],
                            localToGlobal[pc.localTexIndices[base + 1]]
                        );
                        palSideTex[pi] = BlockTextureRegistry.packTexSlot(
                            localToGlobal[pc.localTexIndices[base + 2]],
                            localToGlobal[pc.localTexIndices[base + 3]]
                        );
                    }
                }
                out[pc.chunkIndex] = new ChunkShell(
                    pc.qFlags, pc.source, pc.revision, pc.waterArgb, pc.minY, pc.maxY,
                    pc.palTop, pc.palSide, palTopTex, palSideTex, pc.palTopTint, pc.palSideTint,
                    pc.colOffsets, pc.yTop, pc.thick, pc.shape, pc.meta, pc.flags, pc.palIdx, pc.light,
                    true
                );
            }
            return out;
        } catch (final java.io.EOFException e) {
            throw new ShellFormatException("Truncated Frame 2 payload", e);
        } catch (final java.util.zip.ZipException e) {
            throw new ShellFormatException("Corrupt Deflate stream in Frame 2: " + e.getMessage(), e);
        } finally {
            inflater.end();
        }
    }

    private record ParsedChunk(
        int chunkIndex,
        byte qFlags,
        SampleSource source,
        long revision,
        int waterArgb,
        short minY,
        short maxY,
        int[] palTop,
        int[] palSide,
        int[] palTopTint,
        int[] palSideTint,
        String[] localSprites,
        int[] localTexIndices,
        int[] colOffsets,
        short[] yTop,
        byte[] thick,
        byte[] shape,
        short[] meta,
        byte[] flags,
        short[] palIdx,
        byte[] light
    ) {
    }

    /**
     * Exact Section 2.4 Two-Phase Fair Trimming on a mutable copy of {@code ChunkShell[256]}:
     * <ul>
     *   <li>Phase 1: water-filling reduction of {@code globalMaxK} by 1 across chunks ordered by
     *       {@code (estBytes DESC, chunkIndex ASC)} with zero palette rebuilds until
     *       {@code sum(estBytes) <= 16 MiB}, followed by Phase 1b optional texture palette stripping
     *       if the region still exceeds 16 MiB at {@code K = 1}.</li>
     *   <li>Phase 2: one-shot {@code O(nodes)} palette compaction & truncation flag propagation on
     *       trimmed chunks only, reusing a single scratch buffer across the entire region.</li>
     * </ul>
     */
    public static int fairTrimTo16MiB(final ChunkShell[] working) {
        final int[] kCap = new int[256];
        final boolean[] layerTrimmed = new boolean[256];
        final boolean[] stripTextures = new boolean[256];
        final int trimmedChunks = computeWaterFillingCaps(working, kCap, layerTrimmed, stripTextures);
        if (trimmedChunks == 0) {
            return 0;
        }
        final TrimScratch scratch = new TrimScratch();
        for (int c = 0; c < 256; c++) {
            final ChunkShell src = working[c];
            if (src == null || (!layerTrimmed[c] && !stripTextures[c])) continue;
            if (layerTrimmed[c]) {
                trimChunkIntoScratch(src, kCap[c], scratch);
                final int pCnt = scratch.palCount;
                final int nCnt = scratch.nodeCount;
                final boolean keepTex = !stripTextures[c] && src.hasTextures() && pCnt > 0;
                byte qFlags = (byte) (src.chunkQualityFlags() | ChunkShell.CHUNK_FLAG_HAS_LAYER_TRUNCATION);
                if (!keepTex) {
                    qFlags = (byte) (qFlags & ~ChunkShell.CHUNK_FLAG_HAS_TEXTURES);
                }
                working[c] = new ChunkShell(
                    qFlags, src.shellSource(), src.shellRevision(), src.chunkWaterArgb(),
                    nCnt == 0 ? ChunkSnapshot.NO_SURFACE : scratch.minY,
                    nCnt == 0 ? ChunkSnapshot.NO_SURFACE : scratch.maxY,
                    Arrays.copyOf(scratch.newPalTop, pCnt),
                    Arrays.copyOf(scratch.newPalSide, pCnt),
                    keepTex ? Arrays.copyOf(scratch.newPalTopTex, pCnt) : null,
                    keepTex ? Arrays.copyOf(scratch.newPalSideTex, pCnt) : null,
                    keepTex ? Arrays.copyOf(scratch.newPalTopTint, pCnt) : null,
                    keepTex ? Arrays.copyOf(scratch.newPalSideTint, pCnt) : null,
                    scratch.colOffsets.clone(),
                    Arrays.copyOf(scratch.yTop, nCnt),
                    Arrays.copyOf(scratch.thick, nCnt),
                    Arrays.copyOf(scratch.shape, nCnt),
                    Arrays.copyOf(scratch.meta, nCnt),
                    Arrays.copyOf(scratch.flags, nCnt),
                    Arrays.copyOf(scratch.palIdx, nCnt),
                    Arrays.copyOf(scratch.light, nCnt),
                    true
                );
            } else {
                // Phase 1b texture-only strip (layer geometry untouched).
                final byte qFlags = (byte) (src.chunkQualityFlags() & ~ChunkShell.CHUNK_FLAG_HAS_TEXTURES);
                working[c] = new ChunkShell(
                    qFlags, src.shellSource(), src.shellRevision(), src.chunkWaterArgb(),
                    src.minY(), src.maxY(),
                    src.rawPaletteTop(), src.rawPaletteSide(),
                    null, null, null, null,
                    src.rawColOffsets(), src.rawYTop(), src.rawThicknessMinus1(),
                    src.rawShape(), src.rawMeta(), src.rawFlags(), src.rawPaletteIdx(), src.rawLight(),
                    true
                );
            }
        }
        return trimmedChunks;
    }

    private static int computeWaterFillingCaps(
        final ChunkShell[] shells,
        final int[] kCap,
        final boolean[] layerTrimmed,
        final boolean[] stripTextures
    ) {
        final int[] estBytes = new int[256];
        final int[][] colCounts = new int[256][];

        long totalEst = 3;
        for (int c = 0; c < 256; c++) {
            final ChunkShell s = shells[c];
            if (s == null) continue;
            estBytes[c] = s.wireByteSize();
            totalEst += estBytes[c];
            final int[] cc = new int[256];
            int maxK = 0;
            for (int col = 0; col < 256; col++) {
                final int cnt = s.columnLayerCount(col);
                cc[col] = cnt;
                if (cnt > maxK) maxK = cnt;
            }
            colCounts[c] = cc;
            kCap[c] = maxK;
        }

        final int[] order = new int[256];
        for (int i = 0; i < 256; i++) order[i] = i;

        // Phase 1: Coarse water-filling (at most 15 rounds, zero palette rebuilds)
        while (totalEst > MAX_SHELL_SECTION_RAW_BYTES) {
            int globalMaxK = 0;
            for (int c = 0; c < 256; c++) {
                if (kCap[c] > globalMaxK) globalMaxK = kCap[c];
            }
            if (globalMaxK <= 1) {
                break;
            }
            final int targetK = globalMaxK - 1;
            sortChunkOrderDesc(order, estBytes);
            for (int oi = 0; oi < 256; oi++) {
                if (totalEst <= MAX_SHELL_SECTION_RAW_BYTES) break;
                final int c = order[oi];
                if (kCap[c] != globalMaxK) continue;
                int droppedNodes = 0;
                final int[] cc = colCounts[c];
                for (int col = 0; col < 256; col++) {
                    if (cc[col] > targetK) {
                        droppedNodes += cc[col] - targetK;
                        cc[col] = targetK;
                    }
                }
                kCap[c] = targetK;
                if (droppedNodes > 0) {
                    final int saved = droppedNodes * 10;
                    estBytes[c] -= saved;
                    totalEst -= saved;
                    layerTrimmed[c] = true;
                }
            }
        }

        // Phase 1b: If the region still exceeds 16 MiB at K=1 (e.g. large per-chunk texture palettes
        // with long sprite IDs), shed optional texture palettes from the largest chunks first so the
        // encoded payload is guaranteed to fit inside MAX_SHELL_SECTION_RAW_BYTES.
        if (totalEst > MAX_SHELL_SECTION_RAW_BYTES) {
            sortChunkOrderDesc(order, estBytes);
            for (int oi = 0; oi < 256 && totalEst > MAX_SHELL_SECTION_RAW_BYTES; oi++) {
                final int c = order[oi];
                final ChunkShell s = shells[c];
                if (s == null || !s.hasTextures() || stripTextures[c]) continue;
                final int texBytes = texturePaletteWireBytes(
                    s.rawPaletteTopTexSlot(), s.rawPaletteSideTexSlot(), s.paletteSize()
                );
                if (texBytes > 0) {
                    stripTextures[c] = true;
                    estBytes[c] -= texBytes;
                    totalEst -= texBytes;
                }
            }
        }

        int trimmedChunks = 0;
        for (int c = 0; c < 256; c++) {
            if ((layerTrimmed[c] || stripTextures[c]) && shells[c] != null) trimmedChunks++;
        }
        return trimmedChunks;
    }

    /** Primitive insertion sort by (estBytes DESC, chunkIndex ASC) with zero boxing. */
    private static void sortChunkOrderDesc(final int[] order, final int[] estBytes) {
        for (int i = 1; i < 256; i++) {
            final int key = order[i];
            final int keyEst = estBytes[key];
            int j = i - 1;
            while (j >= 0) {
                final int prev = order[j];
                final int prevEst = estBytes[prev];
                if (prevEst > keyEst || (prevEst == keyEst && prev < key)) {
                    break;
                }
                order[j + 1] = prev;
                j--;
            }
            order[j + 1] = key;
        }
    }

    private static void trimChunkIntoScratch(
        final ChunkShell src,
        final int maxK,
        final TrimScratch sc
    ) {
        final int[] srcPalTop = src.rawPaletteTop();
        final int[] srcPalSide = src.rawPaletteSide();
        final int[] srcPalTopTex = src.rawPaletteTopTexSlot();
        final int[] srcPalSideTex = src.rawPaletteSideTexSlot();
        final int[] srcPalTopTint = src.rawPaletteTopTintArgb();
        final int[] srcPalSideTint = src.rawPaletteSideTintArgb();
        final int[] srcColOffsets = src.rawColOffsets();
        final short[] srcYTop = src.rawYTop();
        final byte[] srcThick = src.rawThicknessMinus1();
        final byte[] srcShape = src.rawShape();
        final short[] srcMeta = src.rawMeta();
        final byte[] srcFlags = src.rawFlags();
        final short[] srcPalIdx = src.rawPaletteIdx();
        final byte[] srcLight = src.rawLight();

        final int[] palRemap = sc.palRemap;
        Arrays.fill(palRemap, 0, srcPalTop.length, -1);
        final int[] newPalTop = sc.newPalTop;
        final int[] newPalSide = sc.newPalSide;
        final int[] newPalTopTex = sc.newPalTopTex;
        final int[] newPalSideTex = sc.newPalSideTex;
        final int[] newPalTopTint = sc.newPalTopTint;
        final int[] newPalSideTint = sc.newPalSideTint;
        int newPalCount = 0;

        final int[] colOffsets = sc.colOffsets;
        final short[] yTop = sc.yTop;
        final byte[] thick = sc.thick;
        final byte[] shape = sc.shape;
        final short[] meta = sc.meta;
        final byte[] flags = sc.flags;
        final short[] palIdx = sc.palIdx;
        final byte[] light = sc.light;
        final int[] gaps = sc.gaps;

        int cursor = 0;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;

        for (int col = 0; col < 256; col++) {
            colOffsets[col] = cursor;
            final int start = srcColOffsets[col];
            final int end = srcColOffsets[col + 1];
            final int count = end - start;
            if (count == 0) continue;

            final boolean wasDepthTrunc = (srcFlags[end - 1] & ChunkShell.FLAG_TRUNCATED_BY_SCAN_DEPTH) != 0;
            final boolean wasTrimmed = count > maxK;
            int keepMask = (1 << count) - 1;

            if (wasTrimmed) {
                // Register-level bitmask selection (Section 2.3): zero sorting, preserves yTop DESC order!
                int pinMask = 1; // rel=0 (highest visible node) always pinned
                int pinCount = 1;
                int topFluidRel = -1;
                for (int rel = 0; rel < count; rel++) {
                    if (srcShape[start + rel] == 9) { // FLUID_SURFACE
                        topFluidRel = rel;
                        break;
                    }
                }
                if (topFluidRel >= 0 && pinCount < maxK) {
                    if ((pinMask & (1 << topFluidRel)) == 0) {
                        pinMask |= (1 << topFluidRel);
                        pinCount++;
                    }
                    if (pinCount < maxK) {
                        for (int rel = topFluidRel + 1; rel < count; rel++) {
                            final int idx = start + rel;
                            if (srcShape[idx] != 9 && (srcFlags[idx] & ChunkShell.FLAG_FLUID) == 0) {
                                if ((pinMask & (1 << rel)) == 0) {
                                    pinMask |= (1 << rel);
                                    pinCount++;
                                }
                                break;
                            }
                        }
                    }
                }

                // Precompute airGapAbove for unpinned candidates
                int availMask = keepMask & ~pinMask;
                for (int m = availMask; m != 0; m &= m - 1) {
                    final int rel = Integer.numberOfTrailingZeros(m);
                    final int i = start + rel;
                    final int prevBot = srcYTop[i - 1] - (srcThick[i - 1] & 0xFF);
                    final int g = prevBot - srcYTop[i] - 1;
                    gaps[rel] = g > 0 ? g : 0;
                }

                // Drop (count - maxK) unpinned nodes with smallest (airGapAbove ASC, yTop ASC = rel DESC)
                final int toDrop = count - maxK;
                for (int d = 0; d < toDrop; d++) {
                    int worstRel = -1;
                    int worstGap = Integer.MAX_VALUE;
                    for (int m = availMask; m != 0; m &= m - 1) {
                        final int rel = Integer.numberOfTrailingZeros(m);
                        final int g = gaps[rel];
                        if (g < worstGap || (g == worstGap && rel > worstRel)) {
                            worstGap = g;
                            worstRel = rel;
                        }
                    }
                    if (worstRel < 0) break;
                    final int bit = 1 << worstRel;
                    availMask &= ~bit;
                    keepMask &= ~bit;
                }
            }

            // Emit kept nodes in exact yTop DESC order via bitmask traversal + O(nodes) palette compaction
            for (int m = keepMask; m != 0; ) {
                final int rel = Integer.numberOfTrailingZeros(m);
                m &= m - 1;
                final int i = start + rel;
                final int oldP = srcPalIdx[i] & 0xFFFF;
                int newP = palRemap[oldP];
                if (newP < 0) {
                    newP = newPalCount++;
                    palRemap[oldP] = newP;
                    newPalTop[newP] = srcPalTop[oldP];
                    newPalSide[newP] = srcPalSide[oldP];
                    if (srcPalTopTex != null) {
                        newPalTopTex[newP] = srcPalTopTex[oldP];
                        newPalSideTex[newP] = srcPalSideTex[oldP];
                        newPalTopTint[newP] = srcPalTopTint[oldP];
                        newPalSideTint[newP] = srcPalSideTint[oldP];
                    }
                }
                final short topY = srcYTop[i];
                final byte th = srcThick[i];
                final int botY = topY - (th & 0xFF);
                if (botY < minY) minY = botY;
                if (topY > maxY) maxY = topY;

                byte f = srcFlags[i];
                if (m == 0) {
                    if (wasTrimmed) f |= ChunkShell.FLAG_TRUNCATED_BY_LAYER_LIMIT;
                    if (wasDepthTrunc) f |= ChunkShell.FLAG_TRUNCATED_BY_SCAN_DEPTH;
                }
                yTop[cursor] = topY;
                thick[cursor] = th;
                shape[cursor] = srcShape[i];
                meta[cursor] = srcMeta[i];
                flags[cursor] = f;
                palIdx[cursor] = (short) newP;
                light[cursor] = srcLight[i];
                cursor++;
            }
        }
        colOffsets[256] = cursor;
        sc.palCount = newPalCount;
        sc.nodeCount = cursor;
        sc.minY = (short) minY;
        sc.maxY = (short) maxY;
    }

    /** Strict byte-bounded input stream preventing InflaterInputStream read-ahead crossing frame headers. */
    public static final class BoundedInputStream extends FilterInputStream {
        private long remaining;

        public BoundedInputStream(final InputStream in, final long limit) {
            super(in);
            this.remaining = limit;
        }

        public long remaining() {
            return remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            final int b = in.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(final byte[] b, final int off, final int len) throws IOException {
            if (remaining <= 0) return -1;
            final int toRead = (int) Math.min(len, remaining);
            final int n = in.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public long skip(final long n) throws IOException {
            final long toSkip = Math.min(n, remaining);
            final long skipped = in.skip(toSkip);
            remaining -= skipped;
            return skipped;
        }
    }
}
