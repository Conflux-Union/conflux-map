package cn.net.rms.confluxmap.core.pyramid;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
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

/**
 * The shared dispatch mechanism of §3.7: capacity and upload back-pressure, the wave ledger,
 * and the cheap channel. Policy lives with the source ({@link AdmissionPolicy}); this class
 * owns the slots. One instance per pyramid, sharing the worker pool and the {@link UploadMailbox}.
 *
 * <p>Threads (§3.11): dispatch decisions run under this monitor and never call back into the
 * source - the admission policy is cached at attach time, and {@code cheapFor} is read outside
 * every monitor, after the in-lock held-back gate (so a slot already served or in flight never
 * re-runs the probe, and the pyramid's commit calls {@code request} after its own critical
 * section). Composition runs on a worker outside every monitor; a caller thread never waits
 * on a worker. Composition results do not pass through the scheduler: the pyramid's compose
 * wrapper commits the result (and enqueues it into the mailbox) inside the compose call, so
 * the finish path touches only this monitor. The scheduler still takes the mailbox monitor
 * for the back-pressure read in {@code fits}; that monitor guards only its own queue and
 * fires {@code onEvicted} after releasing it, so the reverse order cannot happen.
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
    /**
     * Guarded by {@code this}: compositions currently assigned to workers, keyed by node
     * identity - a re-entered world's same key is a different node, so a stale finish can never
     * release the new session's slot.
     */
    private final Set<TileNode> running = Collections.newSetFromMap(new IdentityHashMap<>());
    /**
     * Guarded by {@code this}: compositions a session teardown abandoned (R36). Their slots stop
     * counting against admission at the teardown itself, and their results drop when the workers
     * come home - the ending session can no longer tax the new session's dispatch. The set only
     * ever empties: an abandoned compose leaves here at its own finish.
     */
    private final Set<TileNode> abandoned = Collections.newSetFromMap(new IdentityHashMap<>());
    /** Guarded by {@code this}: group → {remaining, held}; a row exists only for a dispatched wave. */
    private final Map<WaveGroup, int[]> waveLedger = new IdentityHashMap<>();
    /**
     * Guarded by {@code this}: tile key → a dispatched member and its staged group, from
     * requestWave acceptance until the member's finish. The entry carries the member's node so a
     * stale finish of an earlier session's same-key node leaves a newer session's entry alone.
     */
    private final Map<TileKey, Membership> waveMemberOf = new HashMap<>();

    /** A staged group: members dispatched as one barrier whose slots stay reserved until the last member finishes. */
    private static final class WaveGroup {
        final List<TileNode> members = new ArrayList<>();
    }

    /** One key's dispatched wave membership: the member node (by identity) and its group. */
    private static final class Membership {
        final TileNode node;
        final WaveGroup group;

        Membership(final TileNode node, final WaveGroup group) {
            this.node = node;
            this.group = group;
        }
    }

    /**
     * Caller must hold the monitor: drops the key's membership entry when it still belongs to
     * this node, returning the entry or null. An earlier session's same-key node must not
     * remove a newer session's entry at its own (stale) finish.
     */
    private Membership removeOwnedMembership(final TileKey key, final TileNode node) {
        final Membership membership = waveMemberOf.get(key);
        if (membership == null || membership.node != node) {
            return null;
        }
        waveMemberOf.remove(key);
        return membership;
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
     * Queues the node for composition. The in-lock held-back gate runs first; the cheap
     * channel is probed outside every monitor, and only for a node that still needs work -
     * per-frame retries of already-served slots never re-run the probe, and the probe never
     * runs under the pyramid's dispatch lock (the commit-time requeue calls this after its
     * own critical section). State that moved under the probe is re-checked at dispatch:
     * the earlier holder wins. Returns false when the node is held back - it needs no work
     * (I3 unsatisfied: usable texture); true means scheduled (queued for a slot,
     * cheap-dispatched, or already scheduled by an earlier request).
     */
    public boolean request(final TileNode node) {
        final TileSource attached = source;
        Runnable cheapDispatch = null;
        synchronized (this) {
            if (heldBackLocked(node)) {
                return true;
            }
            if (node.gpu && !node.stale) {
                return false;
            }
        }
        final boolean cheap = attached != null && attached.cheapFor(node);
        synchronized (this) {
            if (heldBackLocked(node)) {
                return true;   // state moved under the probe: the earlier holder wins
            }
            if (node.gpu && !node.stale) {
                return false;
            }
            if (cheap) {
                node.work = TileNode.Work.RUNNING;
                running.add(node);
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
     * Caller must hold the monitor: whether the node already has work or a usable texture
     * arriving, so any request is idempotent. A queued upload counts as usable only while
     * the node is not stale - the refresh of a stale node must pass (its own result uploads
     * anyway, and the recompose is the only thing that can make the texture current).
     */
    private boolean heldBackLocked(final TileNode node) {
        if (node.work == TileNode.Work.QUEUED || node.work == TileNode.Work.RUNNING) {
            return true;
        }
        return node.uploadQueued && !node.stale;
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
                waveMemberOf.put(node.key, new Membership(node, group));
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
            final Membership membership = removeOwnedMembership(node.key, node);
            if (membership != null) {
                membership.group.members.remove(node);
            }
            node.work = TileNode.Work.IDLE;
        }
    }

    /**
     * Session teardown (Ruling R36): drops every wave ledger row and detaches queued members
     * from their groups, and abandons every in-flight composition - the ending session's slots
     * stop counting against admission at this call, so a session change releases the wave
     * capacity and the running slots at once instead of taxing the new session's dispatch for
     * the dead composes' remaining runtime (parity with the legacy facade's ledger reset on
     * session change). The workers themselves are not touched here: the source dissolves the
     * dead session's composers in its own teardown step (R37), so their members settle at once
     * and the freed capacity re-pumps what is already queued. The net's cap stays the safety
     * net for a composer no teardown step reaches.
     */
    public void clearWaves() {
        synchronized (this) {
            waveLedger.clear();
            waveMemberOf.clear();
            abandoned.addAll(running);
            running.clear();
        }
        pump();
    }

    /** Freed upload room releases the back-pressure: the drain re-pumps (TS:1646-1649 analog). */
    public void onUploadDrained() {
        pump();
    }

    /**
     * Whether the scheduler is completely quiet: nothing queued for a slot, nothing assigned
     * to workers, and no wave ledger row reserving slots for members yet to finish. The
     * pyramid's staged flush reads this as its quiet condition - a lone staged candidate takes
     * the single-shot path instead of waiting for wave company that may never come - and the
     * pyramid's own idle probe folds it in behind its in-flight set.
     */
    public boolean isQuiescent() {
        synchronized (this) {
            return queued.isEmpty() && running.isEmpty() && waveLedger.isEmpty();
        }
    }

    /** Read-only probe: the keys currently assigned to workers (abandoned slots excluded). */
    public Set<TileKey> runningKeysForTest() {
        synchronized (this) {
            final Set<TileKey> keys = new HashSet<>(running.size());
            for (final TileNode node : running) {
                keys.add(node.key);
            }
            return keys;
        }
    }

    /**
     * How many of {@code keys} are currently dispatched members of ONE live wave. Keys outside
     * any group - singles, already finished, cancelled - are not counted; keys split across two
     * groups report -1. The staged composition's party guard compares this against a
     * registration's member count: a registration whose members are not all dispatched members
     * of the same wave can never assemble its exact-size barrier, because the missing members
     * are composing outside the wave - or already finished.
     */
    public int sameWaveInFlight(final Collection<TileKey> keys) {
        synchronized (this) {
            final Set<WaveGroup> groups = new HashSet<>();
            int count = 0;
            for (final TileKey key : keys) {
                final Membership membership = waveMemberOf.get(key);
                if (membership == null) {
                    continue;
                }
                groups.add(membership.group);
                count++;
            }
            return groups.size() > 1 ? -1 : count;
        }
    }

    /**
     * Test seam: composition slots pinned by wave members that have already finished while
     * their wave has not closed. This is the held half of the ledger only - unfinished members
     * count through the running set instead - so while a wave drains it is smaller than
     * {@link #reservedWaveSlotsForTest()} (remaining plus held); it reads 0 only once every
     * dispatched member has finished or the row is gone.
     */
    public int heldWaveSlotsForTest() {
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
        final Membership membership = waveMemberOf.get(best.key);
        final WaveGroup group = membership == null ? null : membership.group;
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
            removeOwnedMembership(member.key, member);
        }
    }

    /** Caller must hold the monitor. */
    private Runnable dispatchSingle(final TileNode node) {
        queued.remove(node.key);
        node.work = TileNode.Work.RUNNING;
        running.add(node);
        return () -> submitSingle(() -> runComposition(node, null), node);
    }

    /** Caller must hold the monitor: the wave's slots reserve as one ledger row at dispatch. */
    private Runnable dispatchWave(final WaveGroup group, final List<TileNode> members) {
        final int[] row = {members.size(), 0};
        waveLedger.put(group, row);
        for (final TileNode member : members) {
            queued.remove(member.key);
            // The waveMemberOf entry stays until the member's finish: the staged-composition
            // guard reads it to verify a registration's party is still fully dispatched.
            member.work = TileNode.Work.RUNNING;
            running.add(member);
        }
        return () -> submitWave(group, members, row);
    }

    private void submitSingle(final Runnable dispatch, final TileNode node) {
        try {
            executors.workers().execute(dispatch);
        } catch (final RejectedExecutionException shuttingDown) {
            synchronized (this) {
                running.remove(node);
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
                    running.remove(member);
                    removeOwnedMembership(member.key, member);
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

    /** Worker thread: compose outside every monitor, then finish. */
    private void runComposition(final TileNode node, final WaveGroup wave) {
        try {
            // The composed result never comes back through the scheduler: the pyramid's
            // attached source wrapper commits it - snapshot, staleness, mailbox enqueue -
            // inside the compose call, so compose's return value is dead here.
            source.compose(node);
        } finally {
            finish(node, wave);
        }
    }

    /**
     * Shared completion path of both admission shapes: release the slot, settle the wave
     * ledger. The input-version half of I4 (composedInputs snapshot, stale clear) and the
     * mailbox enqueue belong to the pyramid's commit; this class owns only the slot
     * accounting. An abandoned composition (its session ended mid-flight) releases nothing
     * extra: its slot left the admission count at the teardown, its membership was cleared
     * with the wave state, and its result was already dropped by the commit's node check.
     */
    private void finish(final TileNode node, final WaveGroup wave) {
        synchronized (this) {
            running.remove(node);
            abandoned.remove(node);
            node.work = TileNode.Work.IDLE;
            removeOwnedMembership(node.key, node);
            final int[] row = wave == null ? null : waveLedger.get(wave);
            if (row != null) {
                // The finished member's slot moves remaining→held; the row leaves only at
                // remaining==0, so a staggered finish never admits singletons into the wave's
                // capacity.
                row[0]--;
                row[1]++;
                if (row[0] == 0) {
                    waveLedger.remove(wave);
                }
            }
        }
        pump();
    }
}
