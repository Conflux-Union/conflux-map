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

import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.task.MapExecutors;

/**
 * The shared dispatch mechanism: capacity and upload back-pressure, the cheap channel,
 * and the teardown. Policy lives with the source ({@link AdmissionPolicy}); this class
 * owns the slots. One instance per pyramid, sharing the tile pool and the {@link UploadMailbox}.
 *
 * <p>Threads: dispatch decisions run under this monitor and never call back into the
 * source - the admission policy is cached at attach time, and {@code cheapFor} is read outside
 * every monitor. The pyramid's commit calls {@code queueRefresh} outside its own critical
 * section. Composition runs on a worker outside every monitor; a caller thread never waits
 * on a worker. Composition results do not pass through the scheduler: the pyramid's compose
 * wrapper commits the result (and enqueues it into the mailbox) inside the compose call, so
 * the finish path touches only this monitor. The scheduler still takes the mailbox monitor
 * for the back-pressure read in {@code admit}; that monitor guards only its own queue and calls
 * back to nothing, so the reverse order cannot happen.
 */
public final class TileScheduler<K extends TileCacheKey> {
    private final MapExecutors executors;
    private final UploadMailbox uploads;
    private volatile TileSource<K> source;
    private volatile AdmissionPolicy<K> policy;

    /** Guarded by {@code this}: nodes waiting for a dispatch slot. */
    private final Map<K, TileNode<K>> queued = new HashMap<>();
    /**
     * Guarded by {@code this}: compositions currently assigned to workers, keyed by node
     * identity - a re-entered world's same key is a different node, so a stale finish can never
     * release the new session's slot.
     */
    private final Set<TileNode<K>> running = Collections.newSetFromMap(new IdentityHashMap<>());

    public TileScheduler(final MapExecutors executors, final UploadMailbox uploads) {
        this.executors = executors;
        this.uploads = uploads;
    }

    /** Registers the plane's source; its policy is cached so admission never calls into the source under the monitor. */
    public void attachSource(final TileSource<K> attached) {
        policy = attached.admission();
        source = attached;
    }

    /**
     * Queues the node for composition. The in-lock held-back gate runs first; the cheap
     * channel is probed outside every monitor, and only for a node that still needs work -
     * per-frame retries of already-served slots never re-run the probe, and the probe never
     * runs under the pyramid's dispatch lock. State that moved under the probe is re-checked when the node
     * queues: the earlier holder wins. A cheap node queues too, spared only the worker slot
     * (see {@code admit}). Returns false when the node is held back - it needs no work (I3
     * unsatisfied: usable texture); true means scheduled (queued, or already scheduled by an
     * earlier request).
     */
    public boolean request(final TileNode<K> node) {
        final TileSource<K> attached = source;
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
            queueLocked(node, cheap);
        }
        pump();
        return true;
    }

    /**
     * Batch counterpart to {@link #request(TileNode)}: probes {@code cheapFor} outside every
     * monitor and queues every eligible node in {@code nodes} before running {@link #pump()} once,
     * so the {@link AdmissionPolicy} ranks the entire visible viewport together (dispatching
     * URGENT center tiles to idle workers first instead of whichever corner was iterated first).
     */
    public void requestBatch(final Collection<TileNode<K>> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return;
        }
        if (nodes.size() == 1) {
            request(nodes.iterator().next());
            return;
        }
        final TileSource<K> attached = source;
        final List<TileNode<K>> candidates = new ArrayList<>(nodes.size());
        synchronized (this) {
            for (final TileNode<K> node : nodes) {
                if (node == null || heldBackLocked(node) || (node.gpu && !node.stale)) {
                    continue;
                }
                candidates.add(node);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        final boolean[] cheapFlags = new boolean[candidates.size()];
        if (attached != null) {
            for (int i = 0; i < candidates.size(); i++) {
                cheapFlags[i] = attached.cheapFor(candidates.get(i));
            }
        }
        boolean queuedAny = false;
        synchronized (this) {
            for (int i = 0; i < candidates.size(); i++) {
                final TileNode<K> node = candidates.get(i);
                if (heldBackLocked(node) || (node.gpu && !node.stale)) {
                    continue;
                }
                queueLocked(node, cheapFlags[i]);
                queuedAny = true;
            }
        }
        if (queuedAny) {
            pump();
        }
    }

    /**
     * A commit can request a refresh while its worker still owns the slot. Publish the
     * refresh for cancellation now, but only finish() may release it for dispatch.
     */
    void queueRefresh(final TileNode<K> node) {
        final boolean cheap = source.cheapFor(node);
        synchronized (this) {
            if (running.contains(node) && node.demand != 0) {
                queueLocked(node, cheap);
            }
        }
    }

    private void queueLocked(final TileNode<K> node, final boolean cheap) {
        node.cheapWork = cheap;
        node.work = TileNode.Work.QUEUED;
        queued.put(node.key, node);
    }

    /**
     * Caller must hold the monitor: whether the node already has work or a usable texture
     * arriving, so any request is idempotent. A queued upload counts as usable only while
     * the node is not stale - the refresh of a stale node must pass (its own result uploads
     * anyway, and the recompose is the only thing that can make the texture current).
     */
    private boolean heldBackLocked(final TileNode<K> node) {
        if (node.work == TileNode.Work.QUEUED || node.work == TileNode.Work.RUNNING) {
            return true;
        }
        return node.uploadQueued && !node.stale;
    }

    /** Cancels a queued node before dispatch; running work outlives the cancel (I2) and commits normally. */
    public void cancelIfQueued(final TileNode<K> node) {
        synchronized (this) {
            if (node.work != TileNode.Work.QUEUED) {
                return;
            }
            queued.remove(node.key, node);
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
            running.clear();
        }
        pump();
    }

    /** Freed upload room releases the back-pressure: the drain re-pumps. */
    public void onUploadDrained() {
        pump();
    }

    /** No queued work or workers assigned to the current session. */
    public boolean isQuiescent() {
        synchronized (this) {
            return queued.isEmpty() && running.isEmpty();
        }
    }

    /** Read-only probe: the keys currently assigned to workers (abandoned slots excluded). */
    public Set<K> runningKeysForTest() {
        synchronized (this) {
            final Set<K> keys = new HashSet<>(running.size());
            for (final TileNode<K> node : running) {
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
     * Caller must hold the monitor. Rank only eligible nodes. A refresh waits for the
     * previous composition's finish, even when a second worker is free.
     */
    private Runnable admit() {
        if (queued.isEmpty()) {
            return null;
        }
        final SchedulerCapacity capacity =
            new SchedulerCapacity(executors.tileThreads(), uploads.pending());
        if (!capacity.uploadRoom(running.size())) {
            return null;
        }
        final boolean workerRoom = capacity.workerRoom(running.size());
        final AdmissionPolicy<K> admission = policy;
        if (admission == null) {
            return null;
        }
        TileNode<K> best = null;
        for (final TileNode<K> node : queued.values()) {
            if ((!workerRoom && !node.cheapWork) || running.contains(node)) {
                continue;
            }
            if (best == null || beats(node, best, admission)) {
                best = node;
            }
        }
        return best == null ? null : dispatchSingle(best);
    }

    private static <K extends TileCacheKey> boolean beats(
        final TileNode<K> candidate, final TileNode<K> incumbent, final AdmissionPolicy<K> admission
    ) {
        final int tiers = Integer.compare(admission.tier(candidate), admission.tier(incumbent));
        return tiers < 0 || (tiers == 0 && admission.compare(candidate, incumbent) < 0);
    }

    /** Caller must hold the monitor. */
    private Runnable dispatchSingle(final TileNode<K> node) {
        queued.remove(node.key);
        node.work = TileNode.Work.RUNNING;
        running.add(node);
        return () -> submitSingle(() -> runComposition(node), node);
    }

    private void submitSingle(final Runnable dispatch, final TileNode<K> node) {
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
    private void runComposition(final TileNode<K> node) {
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
    private void finish(final TileNode<K> node) {
        synchronized (this) {
            running.remove(node);
            if (node.work == TileNode.Work.RUNNING) {
                node.work = TileNode.Work.IDLE;
            }
        }
        pump();
    }
}
