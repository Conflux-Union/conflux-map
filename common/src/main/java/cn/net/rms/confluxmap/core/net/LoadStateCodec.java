package cn.net.rms.confluxmap.core.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Codec for the chunk load-state and chunk timing family of {@link MsgCodec}:
 * {@link LoadStateSubscribeC2S}, {@link LoadStateDeltaS2C}, {@link TimingSubscribeC2S} and
 * {@link TimingSnapshotS2C}. A timing subscription reuses the bounded viewport body of a
 * load-state subscription under its own type byte and with a tighter viewport limit.
 *
 * <p>Type dispatch, the per-direction payload cap and the trailing-bytes check stay in
 * {@link MsgCodec}; this class only writes and reads the message bodies and enforces the field
 * ranges of its own messages. The bodies were moved here verbatim, so the wire format, the
 * exception type, every message text and the order in which the rules fire are unchanged.
 */
final class LoadStateCodec {
    private LoadStateCodec() {
    }

    // ---- Encode ----

    static void encodeLoadStateSubscribeC2S(
        final DataOutputStream out,
        final LoadStateSubscribeC2S m
    ) throws IOException, ProtoException {
        if (m.dimIndex() < 0 || m.dimIndex() > 0xFF) {
            throw new ProtoException("load-state dim index out of range: " + m.dimIndex());
        }
        validateLoadStateBounds(m);
        out.writeInt(m.subscriptionId());
        out.writeByte(m.dimIndex());
        out.writeByte(m.active() ? 1 : 0);
        out.writeInt(m.minChunkX());
        out.writeInt(m.minChunkZ());
        out.writeInt(m.maxChunkX());
        out.writeInt(m.maxChunkZ());
    }

    /** A timing subscription is the load-state viewport body under its own type byte. */
    static void encodeTimingSubscribeC2S(final DataOutputStream out, final TimingSubscribeC2S m)
        throws IOException, ProtoException {
        validateTimingViewport(m.viewport());
        encodeLoadStateSubscribeC2S(out, m.viewport());
    }

    static void encodeTimingSnapshot(final DataOutputStream out, final TimingSnapshotS2C m)
        throws IOException, ProtoException {
        validateTimingCount(m.entries().size());
        out.writeInt(m.subscriptionId());
        out.writeShort(m.entries().size());
        for (final TimingSnapshotS2C.Entry entry : m.entries()) {
            out.writeInt(entry.chunkX());
            out.writeInt(entry.chunkZ());
            if (entry.nanosPerTick() < 0) throw new ProtoException("negative chunk timing");
            out.writeInt(entry.nanosPerTick());
        }
    }

    static void encodeLoadStateDeltaS2C(
        final DataOutputStream out,
        final LoadStateDeltaS2C m
    ) throws IOException, ProtoException {
        if (m.entries().size() > Proto.MAX_LOAD_STATE_ENTRIES) {
            throw new ProtoException("too many load-state entries: " + m.entries().size());
        }
        out.writeInt(m.subscriptionId());
        int flags = 0;
        if (m.reset()) {
            flags |= 1;
        }
        if (m.complete()) {
            flags |= 2;
        }
        out.writeByte(flags);
        out.writeShort(m.entries().size());
        for (final LoadStateDeltaS2C.Entry entry : m.entries()) {
            validateLoadStateEntry(entry);
            out.writeInt(entry.chunkX());
            out.writeInt(entry.chunkZ());
            out.writeByte(entry.level());
            out.writeByte(entry.band().wireId());
        }
    }

    // ---- Decode ----

    static TimingSubscribeC2S decodeTimingSubscribeC2S(final DataInputStream in)
        throws IOException, ProtoException {
        final LoadStateSubscribeC2S viewport = decodeLoadStateSubscribeC2S(in);
        validateTimingViewport(viewport);
        return new TimingSubscribeC2S(viewport);
    }

    static TimingSnapshotS2C decodeTimingSnapshot(final DataInputStream in)
        throws IOException, ProtoException {
        final int id = in.readInt();
        final int count = in.readUnsignedShort();
        validateTimingCount(count);
        final List<TimingSnapshotS2C.Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final TimingSnapshotS2C.Entry entry = new TimingSnapshotS2C.Entry(
                in.readInt(), in.readInt(), in.readInt()
            );
            if (entry.nanosPerTick() < 0) throw new ProtoException("negative chunk timing");
            entries.add(entry);
        }
        return new TimingSnapshotS2C(id, entries);
    }

    static LoadStateSubscribeC2S decodeLoadStateSubscribeC2S(
        final DataInputStream in
    ) throws IOException, ProtoException {
        final int subscriptionId = in.readInt();
        final int dimIndex = in.readUnsignedByte();
        final int activeByte = in.readUnsignedByte();
        if (activeByte > 1) {
            throw new ProtoException("invalid load-state active flag: " + activeByte);
        }
        final LoadStateSubscribeC2S message = new LoadStateSubscribeC2S(
            subscriptionId,
            dimIndex,
            activeByte == 1,
            in.readInt(),
            in.readInt(),
            in.readInt(),
            in.readInt()
        );
        validateLoadStateBounds(message);
        return message;
    }

    static LoadStateDeltaS2C decodeLoadStateDeltaS2C(
        final DataInputStream in
    ) throws IOException, ProtoException {
        final int subscriptionId = in.readInt();
        final int flags = in.readUnsignedByte();
        if ((flags & ~3) != 0) {
            throw new ProtoException("unknown load-state delta flags: " + flags);
        }
        final int count = in.readUnsignedShort();
        if (count > Proto.MAX_LOAD_STATE_ENTRIES) {
            throw new ProtoException("load-state entry count " + count + " above cap " + Proto.MAX_LOAD_STATE_ENTRIES);
        }
        final List<LoadStateDeltaS2C.Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final LoadStateDeltaS2C.Entry entry = new LoadStateDeltaS2C.Entry(
                in.readInt(),
                in.readInt(),
                in.readUnsignedByte(),
                ChunkLoadBand.fromWireId(in.readUnsignedByte())
            );
            validateLoadStateEntry(entry);
            entries.add(entry);
        }
        return new LoadStateDeltaS2C(
            subscriptionId,
            (flags & 1) != 0,
            (flags & 2) != 0,
            entries
        );
    }

    // ---- Validation ----

    private static void validateTimingViewport(final LoadStateSubscribeC2S viewport) throws ProtoException {
        if (!viewport.active()) {
            return;
        }
        if ((long) viewport.maxChunkX() - viewport.minChunkX() >= TimingSubscribeC2S.MAX_SIDE
            || (long) viewport.maxChunkZ() - viewport.minChunkZ() >= TimingSubscribeC2S.MAX_SIDE) {
            throw new ProtoException("timing viewport too large");
        }
    }

    private static void validateTimingCount(final int count) throws ProtoException {
        if (count > TimingSubscribeC2S.MAX_SIDE * TimingSubscribeC2S.MAX_SIDE) {
            throw new ProtoException("too many chunk timings");
        }
    }

    private static void validateLoadStateBounds(final LoadStateSubscribeC2S m) throws ProtoException {
        if (!m.active()) {
            return;
        }
        if (m.minChunkX() > m.maxChunkX() || m.minChunkZ() > m.maxChunkZ()) {
            throw new ProtoException("load-state viewport bounds are inverted");
        }
        final long width = (long) m.maxChunkX() - m.minChunkX() + 1L;
        final long height = (long) m.maxChunkZ() - m.minChunkZ() + 1L;
        if (width > Proto.MAX_LOAD_STATE_SPAN || height > Proto.MAX_LOAD_STATE_SPAN) {
            throw new ProtoException("load-state viewport exceeds " + Proto.MAX_LOAD_STATE_SPAN + " chunks per axis");
        }
    }

    private static void validateLoadStateEntry(final LoadStateDeltaS2C.Entry entry) throws ProtoException {
        if (entry.band() == null) {
            throw new ProtoException("null chunk load band");
        }
        if (entry.level() < 0 || entry.level() > 0xFF) {
            throw new ProtoException("chunk ticket level out of range: " + entry.level());
        }
        final boolean unloaded = entry.band() == ChunkLoadBand.UNLOADED;
        if (unloaded != (entry.level() == Proto.LOAD_STATE_UNLOADED_LEVEL)) {
            throw new ProtoException("unloaded band and level sentinel disagree");
        }
        if (!unloaded && ChunkLoadBand.fromTicketLevel(entry.level()) != entry.band()) {
            throw new ProtoException("chunk ticket level and load band disagree");
        }
    }
}
