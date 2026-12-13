package cn.net.rms.confluxmap.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import java.util.List;
import org.junit.jupiter.api.Test;

final class ChunkTimingServiceTest {
    @Test
    void combinesWorkPerTickAndFiltersEachViewersSnapshot() {
        final var samples = new ChunkTimingService.Samples();
        samples.record(-1, -2, 15_000);
        samples.record(-1, -2, 5_000);
        samples.record(-2, -1, 7_000);
        final var first = new LoadStateSubscribeC2S(1, 0, true, -1, -2, -1, -2);
        final var second = new LoadStateSubscribeC2S(2, 0, true, -2, -1, -2, -1);
        assertEquals(new TimingSnapshotS2C(1, List.of(new TimingSnapshotS2C.Entry(-1, -2, 1000))),
            samples.snapshot(first));
        assertEquals(new TimingSnapshotS2C(2, List.of(new TimingSnapshotS2C.Entry(-2, -1, 350))),
            samples.snapshot(second));
    }
}
