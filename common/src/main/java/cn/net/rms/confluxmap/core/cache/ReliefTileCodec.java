package cn.net.rms.confluxmap.core.cache;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * OMT1 tile stream from Diorama's TileStore by Dara Adedeji (MIT, see META-INF/licenses/diorama.txt).
 * All renderers store square ABGR pixels first. Only the detailed renderer uses optional data.
 */
public final class ReliefTileCodec {
    public static final int MAGIC = 0x4F4D5431;
    public static final int SPOTS_MAGIC = 0x53505431;
    public static final int CHUNKS_MAGIC = 0x43484B31;
    public static final int LIGHT_MAGIC = 0x4C495431;

    private ReliefTileCodec() {}

    /** Bytes read or written at a time: a tile file goes through this, not a copy of itself. */
    public static final int IO_BUFFER = 1 << 16;

    /** Fills {@code out} with little-endian ints from {@code in}, through {@code buffer}; false if the stream ends first. */
    public static boolean readInts(InputStream in, ByteBuffer buffer, int[] out) throws IOException {
        int perRead = buffer.capacity() / 4;
        for (int at = 0; at < out.length; at += perRead) {
            int n = Math.min(perRead, out.length - at);
            if (in.readNBytes(buffer.array(), 0, n * 4) != n * 4) {
                return false;
            }
            buffer.asIntBuffer().get(out, at, n);
        }
        return true;
    }

    /** A little-endian int from {@code in}, or 0 if the stream ends first; no magic number is 0. */
    public static int readInt(InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(4);
        return bytes.length == 4 ? ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt() : 0;
    }

    /** Writes {@code ints} little-endian to {@code out}, through {@code buffer}. */
    private static void writeInts(OutputStream out, ByteBuffer buffer, int[] ints) throws IOException {
        int perWrite = buffer.capacity() / 4;
        for (int at = 0; at < ints.length; at += perWrite) {
            int n = Math.min(perWrite, ints.length - at);
            buffer.clear();
            buffer.asIntBuffer().put(ints, at, n);
            out.write(buffer.array(), 0, n * 4);
        }
    }

    /** Read a pixel-only tile, validating the size before allocating and the compressed stream at EOF. */
    public static int[] pixels(DataInputStream data, int edge) throws IOException {
        if (data.readInt() != MAGIC || data.readInt() != edge) throw new IOException("Invalid OMT tile header");
        int[] pixels = new int[Math.multiplyExact(edge, edge)];
        try (var in = new InflaterInputStream(data)) {
            ByteBuffer buffer = ByteBuffer.allocate(IO_BUFFER).order(ByteOrder.LITTLE_ENDIAN);
            if (!readInts(in, buffer, pixels) || in.read() != -1) throw new IOException("Invalid OMT pixel data");
        }
        return pixels;
    }

    public static void encode(DataOutputStream data, int edge, int[] pixels, int[] spots, byte[] chunks, byte[] light) throws IOException {
        if (pixels.length != Math.multiplyExact(edge, edge)) throw new IOException("Wrong OMT pixel count");
        ByteBuffer buffer = ByteBuffer.allocate(IO_BUFFER).order(ByteOrder.LITTLE_ENDIAN);
        data.writeInt(MAGIC);
        data.writeInt(edge);
        try (OutputStream deflate = new DeflaterOutputStream(data)) {
            writeInts(deflate, buffer, pixels);
            if (spots != null) {
                writeInts(deflate, buffer, new int[] {SPOTS_MAGIC});
                writeInts(deflate, buffer, spots);
            } else if (chunks != null) {
                writeInts(deflate, buffer, new int[] {CHUNKS_MAGIC});
                deflate.write(chunks);
            }
            if (light != null) {
                writeInts(deflate, buffer, new int[] {LIGHT_MAGIC});
                deflate.write(light);
            }
        }
    }
}
