package cn.net.rms.confluxmap.core.pyramid;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;

import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.task.MapExecutors;

/**
 * The shared dispatch mechanism: capacity and upload back-pressure, the cheap channel,
 * and the teardown. Policy lives with the source ({@link AdmissionPolicy}); this class
 * owns the slots. One instance per pyramid, sharing the tile pool and the {@link UploadMailbox}.
 *
 * <p>Threads: dispatch decisions run under this monitor and never call back into the
 * source - the admission policy is cached at attach time, and {@code cheapFor} is read outside
 * every monitor, after the in-lock held-back gate (so a slot already served or in flight never
 * re-runs the probe, and the pyramid's commit calls {@code request} after its own critical
 * section). Composition runs on a worker outside every monitor; a caller thread never waits
 * on a worker. Composition results do not pass through the scheduler: the pyramid's compose
 * wrapper commits the result (and enqueues it into the mailbox) inside the compose call, so
 * the finish path touches only this monitor. The scheduler still takes the mailbox monitor
 * for the back-pressure read in {@code fits}; that monitor guards only its own queue and calls
 * back to nothing, so the reverse order cannot happen.
 */
public final class TileScheduler {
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
     * Guarded by {@code this}: compositions a session teardown abandoned. Their slots stop
     * counting against admission at the teardown itself, and their results drop when the workers
     * come home - the ending session can no longer tax the new session's dispatch. The set only
     * ever empties: an abandoned compose leaves here at its own finish.
     */
    private final Set<TileNode> abandoned = Collections.newSetFromMap(new IdentityHashMap<>());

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
     * own critical section). State that moved under the probe is re-checked when the node
     * queues: the earlier holder wins. A cheap node queues too, spared only the worker slot
     * (see {@code admit}). Returns false when the node is held back - it needs no work (I3
     * unsatisfied: usable texture); true means scheduled (queued, or already scheduled by an
     * earlier request).
     */
    public boolean request(final TileNode node) {
        final TileSource attached = source;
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
            node.cheapWork = cheap;
            node.work = TileNode.Work.QUEUED;
            queued.put(node.key, node);
        }
        pump();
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

    /** Cancels a queued node before dispatch; running work outlives the cancel (I2) and commits normally. */
    public void cancelIfQueued(final TileNode node) {
        synchronized (this) {
            if (node.work != TileNode.Work.QUEUED) {
                return;
            }
            queued.remove(node.key);
            node.work = TileNode.Work.IDLE;
        }
    }

    /**
     * Session teardown: abandons every in-flight composition - the ending session's slots
     * stop counting against admission at this call, so a session change releases the running
     * slots at once instead of taxing the new session's dispatch for the dead composes'
     * remaining runtime. The workers themselves are not touched here: a dead session's compose
     * settles as abandoned on its own precheck, and the freed capacity re-pumps what is
     * already queued.
     */
    public void abandonRunning() {
        synchronized (this) {
            abandoned.addAll(running);
            running.clear();
        }
        pump();
    }

    /** Freed upload room releases the back-pressure: the drain re-pumps. */
    public void onUploadDrained() {
        pump();
    }

    /**
     * Whether the scheduler is completely quiet: nothing queued for a slot and nothing
     * assigned to workers. The pyramid's own idle probe folds this in behind its in-flight set.
     */
    public boolean isQuiescent() {
        synchronized (this) {
            return queued.isEmpty() && running.isEmpty();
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
            // Submission only: a caller thread never waits on workers.
            dispatch.run();
        }
    }

    /**
     * Caller must hold the monitor. One admission step, always starting from the best queued
     * node. Nothing starts without upload room, whatever its channel; the best node then needs
     * a worker slot unless its work is cheap, and a node waiting for a slot does not hold back
     * a cheap one behind it.
     */
    private Runnable admit() {
        final SchedulerCapacity capacity =
            new SchedulerCapacity(executors.tileThreads(), uploads.pending());
        if (!capacity.uploadRoom(running.size())) {
            return null;
        }
        final TileNode best = bestQueued(node -> true);
        if (best == null) {
            return null;
        }
        if (best.cheapWork || capacity.workerRoom(running.size())) {
            return dispatchSingle(best);
        }
        final TileNode cheap = bestQueued(node -> node.cheapWork);
        return cheap == null ? null : dispatchSingle(cheap);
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

    /** Caller must hold the monitor. */
    private Runnable dispatchSingle(final TileNode node) {
        queued.remove(node.key);
        node.work = TileNode.Work.RUNNING;
        running.add(node);
        return () -> submitSingle(() -> runComposition(node), node);
    }

    private void submitSingle(final Runnable dispatch, final TileNode node) {
        try {
            executors.tiles().execute(dispatch);
        } catch (final RejectedExecutionException shuttingDown) {
            synchronized (this) {
                running.remove(node);
                node.work = TileNode.Work.IDLE;
            }
        }
    }

    /** Worker thread: compose outside every monitor, then finish. */
    private void runComposition(final TileNode node) {
        try {
            // The composed result never comes back through the scheduler: the pyramid's
            // attached source wrapper commits it - snapshot, staleness, mailbox enqueue -
            // inside the compose call, so compose's return value is dead here.
            source.compose(node);
        } finally {
            finish(node);
        }
    }

    /**
     * Completion path of every admission: release the slot. The input-version half of I4
     * (composedInputs snapshot, stale clear) and the mailbox enqueue belong to the pyramid's
     * commit; this class owns only the slot accounting. An abandoned composition (its session
     * ended mid-flight) releases nothing extra: its slot left the admission count at the
     * teardown, and its result was already dropped by the commit's node check.
     */
    private void finish(final TileNode node) {
        synchronized (this) {
            running.remove(node);
            abandoned.remove(node);
            node.work = TileNode.Work.IDLE;
        }
        pump();
    }
}
