package cn.net.rms.confluxmap.core.net;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

final class ChunkTimingProtocolTest {
    @Test
    void timingsRequireExplicitServerSupportAndACurrentOffer() throws Exception {
        final HelloC2S hello = MapSyncProtocol.clientHello("test", "predictor");
        final var denied = MapSyncProtocol.acceptClient(hello, "test", "predictor").session();
        final var allowed = MapSyncProtocol.acceptClient(hello, "test", "predictor", true).session();
        assertFalse(denied.supports(MapSyncCapability.CHUNK_TIMINGS));
        assertTrue(allowed.supports(MapSyncCapability.CHUNK_TIMINGS));
        final var legacy = new HelloC2S("test", "predictor|sync:1|wire:4.0|patch:3|region:1");
        assertFalse(MapSyncProtocol.acceptClient(legacy, "test", "predictor", true).session()
            .supports(MapSyncCapability.CHUNK_TIMINGS));
        final var request = new TimingSubscribeC2S(new LoadStateSubscribeC2S(2, 1, true, -32, -32, 31, 31));
        final byte[] payload = MsgCodec.encode(request);
        assertEquals(request, allowed.decodeInbound(payload));
        assertThrows(ProtoException.class, () -> denied.decodeInbound(payload));
        final var data = new TimingSnapshotS2C(2, List.of(new TimingSnapshotS2C.Entry(-7, 1, 50_000)));
        assertEquals(data, MsgCodec.decode(allowed.encodeOutbound(data)));
        assertThrows(ProtoException.class, () -> allowed.decodeInbound(MsgCodec.encode(data)));
    }

    @Test
    void rejectsOversizedViewportsAndNegativeDurations() {
        assertThrows(ProtoException.class, () -> MsgCodec.encode(new TimingSubscribeC2S(
            new LoadStateSubscribeC2S(1, 0, true, -32, -32, 32, 31))));
        assertThrows(ProtoException.class, () -> MsgCodec.encode(new TimingSnapshotS2C(1,
            List.of(new TimingSnapshotS2C.Entry(1, 1, -5)))));
    }
}
