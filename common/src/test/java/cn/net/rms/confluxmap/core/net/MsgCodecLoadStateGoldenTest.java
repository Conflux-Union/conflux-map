package cn.net.rms.confluxmap.core.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Golden wire vectors for the chunk load-state and chunk timing messages, recorded from
 * {@link MsgCodec} at commit {@code be68f346}, before their codec bodies moved into
 * {@link LoadStateCodec}. The bytes on the wire must not change across that move.
 *
 * <p>Every vector is checked in both directions: the encoder must reproduce the recorded
 * bytes exactly and the decoder must rebuild the original message from them. The rejection
 * cases pin which rule fires first, because the timing rules and the shared viewport rules
 * now live in different methods and must keep their relative order.
 */
class MsgCodecLoadStateGoldenTest {
    @Test
    void loadStateSubscribeIsStable() throws ProtoException {
        assertGolden(
            "08 01 02 03 04 02 01 ff ff ff fb 00 00 00 07 00 00 00 0a 00 00 00 09",
            new LoadStateSubscribeC2S(0x01020304, 2, true, -5, 7, 10, 9)
        );
    }

    @Test
    void loadStateCancelIsStable() throws ProtoException {
        // type, subscription id, dimension, inactive flag, then four zeroed bounds.
        assertGolden(
            "08 00 00 00 09 00 00"
                + " 00 00 00 00 00 00 00 00"
                + " 00 00 00 00 00 00 00 00",
            LoadStateSubscribeC2S.cancel(9)
        );
    }

    @Test
    void loadStateDeltaIsStable() throws ProtoException {
        assertGolden(
            "09 00 00 00 07 01 00 03"
                + " ff ff ff ff 00 00 00 02 1f 03"
                + " 00 00 00 03 ff ff ff fc ff 00"
                + " 00 00 01 2c 00 00 01 2d 21 01",
            new LoadStateDeltaS2C(7, true, false, List.of(
                new LoadStateDeltaS2C.Entry(-1, 2, 31, ChunkLoadBand.ENTITY_TICKING),
                new LoadStateDeltaS2C.Entry(3, -4, Proto.LOAD_STATE_UNLOADED_LEVEL, ChunkLoadBand.UNLOADED),
                new LoadStateDeltaS2C.Entry(300, 301, 33, ChunkLoadBand.BORDER)
            ))
        );
    }

    @Test
    void timingSubscribeIsStable() throws ProtoException {
        // The largest viewport timing accepts: 63 chunks per axis, one short of MAX_SIDE.
        assertGolden(
            "1a ff ff ff ff 00 01 00 00 00 00 00 00 00 00 00 00 00 3f 00 00 00 3f",
            new TimingSubscribeC2S(new LoadStateSubscribeC2S(-1, 0, true, 0, 0, 63, 63))
        );
    }

    @Test
    void timingSnapshotIsStable() throws ProtoException {
        assertGolden(
            "1b 0a 0b 0c 0d 00 03"
                + " 00 00 00 01 ff ff ff fe 00 00 00 00"
                + " ff ff ff fd 00 00 00 04 00 16 e3 60"
                + " 7f ff ff ff 00 00 00 00 07 5b cd 15",
            new TimingSnapshotS2C(0x0A0B0C0D, List.of(
                new TimingSnapshotS2C.Entry(1, -2, 0),
                new TimingSnapshotS2C.Entry(-3, 4, 1_500_000),
                new TimingSnapshotS2C.Entry(Integer.MAX_VALUE, 0, 123_456_789)
            ))
        );
    }

    @Test
    void timingViewportRulePrecedesTheSharedViewportRulesOnEncode() {
        // Oversized for timing and an impossible dimension: the timing rule reports first.
        assertEquals("timing viewport too large", reject(new TimingSubscribeC2S(
            new LoadStateSubscribeC2S(1, -1, true, 0, 0, TimingSubscribeC2S.MAX_SIDE, 0)
        )));
        // Within the timing limit, the shared encoder's own dimension rule still fires.
        assertEquals("load-state dim index out of range: -1", reject(new TimingSubscribeC2S(
            new LoadStateSubscribeC2S(1, -1, true, 0, 0, TimingSubscribeC2S.MAX_SIDE - 1, 0)
        )));
    }

    @Test
    void sharedViewportRulePrecedesTheTimingRuleOnDecode() {
        // Inverted on X and 100 wide on Z: the decoder reports the load-state inversion, not
        // the timing width, because the shared body is validated before the timing overlay.
        // The encoder rejects the same viewport the other way round (see the test above).
        assertEquals("load-state viewport bounds are inverted", reject(hex(
            "1a 00 00 00 01 00 01 00 00 00 05 00 00 00 00 00 00 00 04 00 00 00 64"
        )));
        assertEquals("timing viewport too large", reject(new TimingSubscribeC2S(
            new LoadStateSubscribeC2S(1, 0, true, 5, 0, 4, 100)
        )));
    }

    @Test
    void timingCountRulePrecedesThePerEntryRule() {
        // One entry too many and the first entry negative: the count is reported, not the entry.
        final List<TimingSnapshotS2C.Entry> tooMany = new ArrayList<>();
        tooMany.add(new TimingSnapshotS2C.Entry(0, 0, -1));
        for (int i = 1; i <= TimingSubscribeC2S.MAX_SIDE * TimingSubscribeC2S.MAX_SIDE; i++) {
            tooMany.add(new TimingSnapshotS2C.Entry(i, 0, 1));
        }
        assertEquals("too many chunk timings", reject(new TimingSnapshotS2C(1, tooMany)));
        // The decoder rejects the count before reading any entry, so the payload may be short.
        assertEquals("too many chunk timings", reject(hex("1b 00 00 00 01 10 01")));
        assertEquals("negative chunk timing", reject(new TimingSnapshotS2C(1, List.of(
            new TimingSnapshotS2C.Entry(1, 1, -5)
        ))));
    }

    private static void assertGolden(final String expectedHex, final Message message) throws ProtoException {
        final byte[] expected = hex(expectedHex);
        final String type = message.getClass().getSimpleName();
        assertArrayEquals(expected, MsgCodec.encode(message), "wire form of " + type);
        assertEquals(message, MsgCodec.decode(expected), "decoded form of " + type);
    }

    private static String reject(final Message message) {
        return assertThrows(ProtoException.class, () -> MsgCodec.encode(message)).getMessage();
    }

    private static String reject(final byte[] payload) {
        return assertThrows(ProtoException.class, () -> MsgCodec.decode(payload)).getMessage();
    }

    private static byte[] hex(final String hex) {
        final String[] tokens = hex.split(" ");
        final byte[] bytes = new byte[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            bytes[i] = (byte) Integer.parseInt(tokens[i], 16);
        }
        return bytes;
    }
}
