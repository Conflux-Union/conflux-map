package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.model.TileKey;

/**
 * The single owner of one tile's scheduling state: demand, work, freshness, and the
 * upload handoff all live here instead of being scattered across per-service collections.
 * {@code work} transitions only inside the pyramid/scheduler monitor; {@code stale},
 * {@code gpu}, and {@code uploadQueued} are volatile for lock-free planner reads.
 */
public final class TileNode {
    public enum Work { IDLE, QUEUED, RUNNING }

    public final TileKey key;
    /** DemandLevel bitmask unioned over consumers; see {@link DemandRegistry}. */
    public int demand;
    public Work work;
    /** Set as the node queues: cheap work needs upload room but books no worker slot. */
    public boolean cheapWork;
    public volatile boolean stale;
    public volatile boolean gpu;
    public volatile boolean uploadQueued;
    /** Input-domain version snapshot at the last compose; set by the pyramid's commit. */
    public long[] composedInputs;
    /** Source-specific composition payload (real: the incremental region set). */
    public Object pendingWork;

    public TileNode(final TileKey key) {
        this.key = key;
        this.work = Work.IDLE;
    }
}
