package cn.net.rms.confluxmap.core.pyramid;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;

import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The shared dispatch mechanism of §3.7: capacity and upload back-pressure, the wave ledger,
 * and the cheap channel. Policy lives with the source ({@link AdmissionPolicy}); this class
 * owns the slots. One instance per pyramid, sharing the worker pool and the {@link UploadMailbox}.
 *
 * <p>Threads (§3.11): dispatch decisions run under this monitor and never call back into the
 * source - the admission policy is cached at attach time and {@code cheapFor} is read before
 * the monitor. Composition runs on a worker outside every monitor; a caller thread never waits
 * on a worker. The finish path takes the mailbox monitor while holding this one; the mailbox
 * monitor guards only its own queue and fires {@code onEvicted} after releasing it, so the
 * reverse order cannot happen (same one-way order as TileService → UploadMailbox).
 */
public final class TileScheduler {
    /**
     * Spec cap on one wave's size; parity with WaveComposer.WAVE_CAP, package-private in core.predict.
     * The assemblers must slice to {@link #waveCapacity()} instead: {@code fits} admits a wave
     * only when its party fits the worker pool, so a slice larger than the pool starves forever.
     */
    static final int WAVE_CAP = 8;

    /**
     * The wave size this scheduler can actually admit: the spec cap bounded by the worker pool
     * (§3.7 - {@code fits} requires {@code running + party - 1 < maxWorkers}, so a party at or
     * above the pool size can never clear that check). Parity with the legacy pump, which cut
     * each dispatch to the free slots it had.
     */
    public int waveCapacity() {
        return Math.min(WAVE_CAP, executors.workerCount());
    }

    private final MapExecutors executors;
    private final UploadMailbox uploads;
    private volatile TileSource source;
    private volatile AdmissionPolicy policy;

    /** Guarded by {@code this}: nodes waiting for a dispatch slot. */
    private final Map<TileKey, TileNode> queued = new HashMap<>();
    /** Guarded by {@code this}: compositions currently assigned to workers. */
    private final Set<TileKey> running = new HashSet<>();
    /** Guarded by {@code this}: group → {remaining, held}; a row exists only for a dispatched wave. */
    private final Map<WaveGroup, int[]> waveLedger = new IdentityHashMap<>();
    /** Guarded by {@code this}: node → its staged group, while the group waits for dispatch. */
    private final Map<TileKey, WaveGroup> waveMemberOf = new HashMap<>();

    /** A staged group: members dispatched as one barrier whose slots stay reserved until the last member finishes. */
    private static final class WaveGroup {
        final List<TileNode> members = new ArrayList<>();
    }

    public TileScheduler(final MapExecutors executors, final UploadMailbox uploads) {
        this.executors = executors;
        this.uploads = uploads;
    }

    /** Registers the plane's source; its policy is cached so admission never calls into the source under the monitor. */
    public void attachSource(final TileSource attached) {
        policy = attached.admission();
        source = attached;
    }

    /**
     * Queues the node for composition. The cheap channel is dispatched immediately, past the
     * capacity check: cheap work books no wave slot and must not starve behind a full wave
     * ledger (§3.7). Returns false when the node is held back - it needs no work (I3
     * unsatisfied: usable texture or upload already queued); true means scheduled (queued for
     * a slot, cheap-dispatched, or already scheduled by an earlier request).
     */
    public boolean request(final TileNode node) {
        final TileSource attached = source;
        final boolean cheap = attached != null && attached.cheapFor(node);
        Runnable cheapDispatch = null;
        synchronized (this) {
            if (node.work == TileNode.Work.QUEUED || node.work == TileNode.Work.RUNNING
                || node.uploadQueued) {
                return true;
            }
            if (node.gpu && !node.stale) {
                return false;
            }
            if (cheap) {
                node.work = TileNode.Work.RUNNING;
                running.add(node.key);
                cheapDispatch = () -> runComposition(node, null);
            } else {
                node.work = TileNode.Work.QUEUED;
                queued.put(node.key, node);
            }
        }
        if (cheapDispatch != null) {
            submitSingle(cheapDispatch, node);
        } else {
            pump();
        }
        return true;
    }

    /**
     * Submits a staged group as one wave: from dispatch until its LAST member finishes, the
     * whole group's slots stay reserved by one ledger row, so a staggered finish cannot admit
     * singletons into the wave's capacity (PTS:153 semantics; a group that wants per-member
     * release instead goes through {@link #request} one member at a time). All members must
     * want work (I3) or nothing changes. Members may still be cancelled individually before
     * dispatch; the wave dispatches with the survivors' slots.
     */
    public boolean requestWave(final List<TileNode> members) {
        if (members.isEmpty() || members.size() > WAVE_CAP) {
            return false;
        }
        final WaveGroup group = new WaveGroup();
        synchronized (this) {
            for (final TileNode node : members) {
                if (node.work == TileNode.Work.QUEUED || node.work == TileNode.Work.RUNNING
                    || node.uploadQueued || (node.gpu && !node.stale)) {
                    return false;
                }
            }
            for (final TileNode node : members) {
                node.work = TileNode.Work.QUEUED;
                queued.put(node.key, node);
                group.members.add(node);
                waveMemberOf.put(node.key, group);
            }
        }
        pump();
        return true;
    }

    /** Cancels a queued node before dispatch; running work outlives the cancel (I2) and commits normally. */
    public void cancelIfQueued(final TileNode node) {
        synchronized (this) {
            if (node.work != TileNode.Work.QUEUED) {
                return;
            }
            queued.remove(node.key);
            final WaveGroup group = waveMemberOf.remove(node.key);
            if (group != null) {
                group.members.remove(node);
            }
            node.work = TileNode.Work.IDLE;
        }
    }

    /**
     * Session teardown: drops every wave ledger row and detaches queued members from their
     * groups, so a session change releases the wave capacity at once instead of waiting for
     * members whose planes will discard their results anyway. Running members release their
     * own slots on the way out (their finish finds no row and no group); parity with the
     * legacy facade's ledger reset on session change.
     */
    public void clearWaves() {
        synchronized (this) {
            waveLedger.clear();
            waveMemberOf.clear();
        }
    }

    /** Freed upload room releases the back-pressure: the drain re-pumps (TS:1646-1649 analog). */
    public void onUploadDrained() {
        pump();
    }

    /** Whether nothing is queued and nothing is running. */
    public boolean isIdle() {
        synchronized (this) {
            return queued.isEmpty() && running.isEmpty();
        }
    }

    /** Test seam: quiescent including the wave ledger; parity with PTS's isIdleForTest, 0 when quiescent. */
    public boolean isIdleForTest() {
        synchronized (this) {
            return queued.isEmpty() && running.isEmpty() && waveLedger.isEmpty();
        }
    }

    /** Slots pinned by members that finished but whose wave has not; parity with PTS:2944. */
    public int reservedWaveSlots() {
        synchronized (this) {
            return heldSlots();
        }
    }

    /**
     * Test seam for the wave reservation ledger: composition slots currently reserved by waves
     * that have not fully finished. Every live wave pins its whole size - its unfinished
     * members count through {@code running}, its finished members through the ledger - so an
     * eight-member wave reads 8 from dispatch until its last member releases all of them;
     * parity with PTS:2959.
     */
    public int reservedWaveSlotsForTest() {
        synchronized (this) {
            int reserved = 0;
            for (final int[] row : waveLedger.values()) {
                reserved += row[0] + row[1];
            }
            return reserved;
        }
    }

    /** Dispatches queued work while capacity holds; decisions under the monitor, submission off it. */
    private void pump() {
        while (true) {
            final Runnable dispatch;
            synchronized (this) {
                dispatch = admit();
                if (dispatch == null) {
                    return;
                }
            }
            // Submission only: a caller thread never waits on workers, wave-mates included.
            dispatch.run();
        }
    }

    /** Caller must hold the monitor. One admission step, always starting from the best queued node. */
    private Runnable admit() {
        final TileNode best = bestQueued(node -> true);
        if (best == null) {
            return null;
        }
        final WaveGroup group = waveMemberOf.get(best.key);
        if (group != null) {
            final List<TileNode> survivors = liveMembers(group);
            if (survivors.size() > 1) {
                if (fits(survivors.size())) {
                    return dispatchWave(group, survivors);
                }
                // The wave waits whole for room and must not block a single: fall through to
                // the best queued node that heads no wave.
            } else {
                // A lone survivor is a degenerate wave: keep the single-shot path (PTS parity).
                dissolveGroup(group);
            }
        }
        if (fits(1)) {
            if (group == null) {
                return dispatchSingle(best);
            }
            final TileNode single = bestQueued(node -> !waveMemberOf.containsKey(node.key));
            if (single != null) {
                return dispatchSingle(single);
            }
        }
        return null;
    }

    /** Caller must hold the monitor: §3.7 capacity for {@code additional} more running compositions. */
    private boolean fits(final int additional) {
        final SchedulerCapacity capacity = new SchedulerCapacity(
            executors.workerCount() - heldSlots(), uploads.pending());
        return capacity.admits(running.size() + additional - 1);
    }

    /** Caller must hold the monitor: slots pinned by finished members whose wave has not closed. */
    private int heldSlots() {
        int held = 0;
        for (final int[] row : waveLedger.values()) {
            held += row[1];
        }
        return held;
    }

    /** Caller must hold the monitor: the queued node the source's policy admits first. */
    private TileNode bestQueued(final Predicate<TileNode> filter) {
        final AdmissionPolicy admission = policy;
        if (admission == null) {
            return null;
        }
        TileNode best = null;
        for (final TileNode node : queued.values()) {
            if (!filter.test(node)) {
                continue;
            }
            if (best == null || beats(node, best, admission)) {
                best = node;
            }
        }
        return best;
    }

    private static boolean beats(
        final TileNode candidate, final TileNode incumbent, final AdmissionPolicy admission
    ) {
        final int tiers = Integer.compare(admission.tier(candidate), admission.tier(incumbent));
        return tiers < 0 || (tiers == 0 && admission.compare(candidate, incumbent) < 0);
    }

    /** Caller must hold the monitor: group members still queued; a cancelled member left the group. */
    private List<TileNode> liveMembers(final WaveGroup group) {
        final List<TileNode> survivors = new ArrayList<>(group.members.size());
        for (final TileNode member : group.members) {
            if (queued.containsKey(member.key)) {
                survivors.add(member);
            }
        }
        return survivors;
    }

    /** Caller must hold the monitor: drops a group that can no longer dispatch as a wave. */
    private void dissolveGroup(final WaveGroup group) {
        for (final TileNode member : group.members) {
            waveMemberOf.remove(member.key);
        }
    }

    /** Caller must hold the monitor. */
    private Runnable dispatchSingle(final TileNode node) {
        queued.remove(node.key);
        node.work = TileNode.Work.RUNNING;
        running.add(node.key);
        return () -> submitSingle(() -> runComposition(node, null), node);
    }

    /** Caller must hold the monitor: the wave's slots reserve as one ledger row at dispatch. */
    private Runnable dispatchWave(final WaveGroup group, final List<TileNode> members) {
        final int[] row = {members.size(), 0};
        waveLedger.put(group, row);
        for (final TileNode member : members) {
            queued.remove(member.key);
            waveMemberOf.remove(member.key);
            member.work = TileNode.Work.RUNNING;
            running.add(member.key);
        }
        return () -> submitWave(group, members, row);
    }

    private void submitSingle(final Runnable dispatch, final TileNode node) {
        try {
            executors.workers().execute(dispatch);
        } catch (final RejectedExecutionException shuttingDown) {
            synchronized (this) {
                running.remove(node.key);
                node.work = TileNode.Work.IDLE;
            }
        }
    }

    private void submitWave(final WaveGroup group, final List<TileNode> members, final int[] row) {
        int submitted = 0;
        try {
            for (final TileNode member : members) {
                executors.workers().execute(() -> runComposition(member, group));
                submitted++;
            }
        } catch (final RejectedExecutionException shuttingDown) {
            // Free the members the pool refused; submitted members release their own slots on
            // the way out. The record now owes exactly the accepted submissions (PTS parity).
            synchronized (this) {
                for (int i = submitted; i < members.size(); i++) {
                    final TileNode member = members.get(i);
                    running.remove(member.key);
                    member.work = TileNode.Work.IDLE;
                }
                if (submitted == 0) {
                    waveLedger.remove(group);
                } else {
                    row[0] = submitted;
                }
            }
            pump();
        }
    }

    /** Worker thread: compose outside every monitor, then finish. Null result = abandon. */
    private void runComposition(final TileNode node, final WaveGroup wave) {
        TileUpdate result = null;
        try {
            result = source.compose(node);
        } finally {
            finish(node, wave, result);
        }
    }

    /**
     * Shared completion path of both admission shapes: release the slot, settle the wave
     * ledger, queue the upload. The input-version half of I4 (composedInputs snapshot, stale
     * clear) belongs to the pyramid's commit; the scheduler owns this slot-and-mailbox half.
     */
    private void finish(final TileNode node, final WaveGroup wave, final TileUpdate result) {
        synchronized (this) {
            running.remove(node.key);
            node.work = TileNode.Work.IDLE;
            final int[] row = wave == null ? null : waveLedger.get(wave);
            if (row != null) {
                // releaseWaveMemberSlot parity (PTS:1345-1355): the finished member's slot moves
                // remaining→held; the row leaves only at remaining==0, so a staggered finish
                // never admits singletons into the wave's capacity.
                row[0]--;
                row[1]++;
                if (row[0] == 0) {
                    waveLedger.remove(wave);
                }
            }
            if (result != null) {
                uploads.submit(result);
                node.uploadQueued = true;
            }
        }
        pump();
    }
}
