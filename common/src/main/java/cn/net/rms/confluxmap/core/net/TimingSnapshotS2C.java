package cn.net.rms.confluxmap.core.net;

import java.util.List;

/** Complete replacement for a timing window. Missing chunks have no samples. */
public record TimingSnapshotS2C(int subscriptionId, List<Entry> entries) implements Message {
    public record Entry(int chunkX, int chunkZ, int nanosPerTick) {
    }

    public TimingSnapshotS2C {
        entries = List.copyOf(entries);
    }

    @Override
    public int typeId() {
        return Proto.MSG_TIMING_SNAPSHOT_S2C;
    }
}
