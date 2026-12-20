package cn.net.rms.confluxmap.core.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Wire-level primitives shared by the message families of {@link MsgCodec}: length-capped UTF-8
 * strings, length-prefixed byte blobs, the payload-length check, the unsigned field range
 * checks, and the {@code (dim index, lod)} header check that the tile and region messages
 * have in common.
 *
 * <p>The bodies were moved here verbatim from {@link MsgCodec}: the wire format, the exception
 * type and every message text are unchanged. Package-private on purpose, because only codecs
 * in this package frame payloads; the hostile-input contract they follow is documented on
 * {@link MsgCodec}.
 */
final class WireIo {
    private static final ThreadLocal<CharsetDecoder> UTF8_DECODER = ThreadLocal.withInitial(() ->
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    );

    private WireIo() {
    }

    // ---- Low-level helpers (shared by encode and decode) ----

    /**
     * Writes a string as {@code u16 byteLength} + UTF-8 bytes. Refuses strings whose UTF-8 form
     * exceeds {@value Proto#MAX_UTF8_BYTES} bytes before touching the stream.
     */
    static void writeUtf(final DataOutputStream out, final String s) throws IOException, ProtoException {
        if (s == null) {
            throw new ProtoException("null utf-8 field");
        }
        final byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > Proto.MAX_UTF8_BYTES) {
            throw new ProtoException("utf-8 field too long: " + bytes.length + " bytes");
        }
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    /** Reads a string written by {@link #writeUtf}; caps at {@value Proto#MAX_UTF8_BYTES} bytes. */
    static String readUtf(final DataInputStream in) throws IOException, ProtoException {
        final int len = in.readUnsignedShort();
        if (len > Proto.MAX_UTF8_BYTES) {
            throw new ProtoException("utf-8 length " + len + " above cap " + Proto.MAX_UTF8_BYTES);
        }
        final byte[] bytes = new byte[len];
        in.readFully(bytes);
        try {
            return UTF8_DECODER.get().reset()
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (final CharacterCodingException e) {
            throw new ProtoException("invalid utf-8", e);
        }
    }

    /**
     * Writes a byte blob as {@code u32 length} + bytes. The cap is the caller's responsibility:
     * encode passes {@link Proto#MAX_S2C_PAYLOAD} (or a smaller per-message cap) as the hard ceiling.
     */
    static void writeBoundedBytes(final DataOutputStream out, final byte[] bytes, final int cap) throws IOException, ProtoException {
        if (bytes == null) {
            throw new ProtoException("null byte blob");
        }
        if (bytes.length > cap) {
            throw new ProtoException("byte blob too long: " + bytes.length + " bytes, cap " + cap);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    /** Reads a byte blob written by {@link #writeBoundedBytes}; caps allocation at {@code cap}. */
    static byte[] readBoundedBytes(final DataInputStream in, final int cap) throws IOException, ProtoException {
        final int len = in.readInt();
        if (len < 0 || len > cap) {
            throw new ProtoException("byte blob length " + len + " out of range [0, " + cap + "]");
        }
        final byte[] bytes = new byte[len];
        in.readFully(bytes);
        return bytes;
    }

    // ---- Range checks shared by more than one message family ----

    static void requireLen(final int payloadLen, final int cap) throws ProtoException {
        if (payloadLen > cap) {
            throw new ProtoException("payload of " + payloadLen + " bytes exceeds cap " + cap);
        }
    }

    static void requireUnsignedByte(final String field, final int value) throws ProtoException {
        if (value < 0 || value > 0xFF) {
            throw new ProtoException(field + " out of range: " + value);
        }
    }

    static void requireUnsignedShort(final String field, final int value) throws ProtoException {
        if (value < 0 || value > 0xFFFF) {
            throw new ProtoException(field + " out of range: " + value);
        }
    }

    /**
     * Range-checks the {@code (dim index, lod)} header shared by {@link MapViewReqC2S} and the
     * region page-request, patch and invalidation messages; {@code label} names the message in
     * the rejection text.
     */
    static void validateRegionHeader(
        final int dimIndex, final int lod, final String label
    ) throws ProtoException {
        if (dimIndex < 0 || dimIndex >= Proto.MAX_DIM_ENTRIES) {
            throw new ProtoException(label + " dimension out of range: " + dimIndex);
        }
        if (lod < 0 || lod > cn.net.rms.confluxmap.core.util.TileMath.MAX_LOD) {
            throw new ProtoException(label + " LOD out of range: " + lod);
        }
    }

    /** Checks that a tile expands to a region span representable by signed ints. */
    static void validateTileRegionRange(final int lod, final int tileX, final int tileZ) throws ProtoException {
        // The caller has already validated LOD. The signed-int range is aligned to this span.
        final int minTile = Integer.MIN_VALUE >> lod;
        final int maxTile = Integer.MAX_VALUE >> lod;
        if (tileX < minTile || tileX > maxTile || tileZ < minTile || tileZ > maxTile) {
            throw new ProtoException("requested tile is outside the region coordinate range");
        }
    }
}
