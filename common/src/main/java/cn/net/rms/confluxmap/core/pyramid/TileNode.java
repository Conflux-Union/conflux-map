package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileCacheKey;

/**
 * The single owner of one tile's scheduling state: demand, work, freshness, and the
 * upload handoff all live here instead of being scattered across per-service collections.
 * The scheduler owns {@code work} and the pyramid owns {@code demand}. Each reads
 * the other's state under a different monitor, so both fields are volatile.
 */
public final class TileNode<K extends TileCacheKey> {
    public enum Work { IDLE, QUEUED, RUNNING }

    public final K key;
    /** DemandLevel bitmask unioned over consumers; see {@link DemandRegistry}. */
    public volatile int demand;
    public volatile Work work;
    /** Set as the node queues: cheap work needs upload room but books no worker slot. */
    public boolean cheapWork;
    public volatile boolean stale;
    public volatile boolean gpu;
    public volatile boolean uploadQueued;
    /** Input-domain version snapshot at the last compose; set by the pyramid's commit. */
    public long[] composedInputs;
    /** Source-specific composition payload (real: the incremental region set). */
    public Object pendingWork;

    public TileNode(final K key) {
        this.key = key;
        this.work = Work.IDLE;
    }
}
