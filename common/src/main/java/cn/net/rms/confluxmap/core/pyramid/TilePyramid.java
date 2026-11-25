package cn.net.rms.confluxmap.core.pyramid;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.tile.TileUpdate;

/**
 * The demand-driven node table of one plane (§3.1/§3.2): every rendering surface is a
 * consumer publishing its viewport, nodes exist only for served slots of a published
 * window, and invalidation is a version comparison - bumping an epoch never walks this
 * table. One instance per plane; {@code PredictionTileService} delegates here from 2.9.
 *
 * <p>Invariants (§3.1). I1 - a node without a resident texture accepts only full compose
 * results; an incremental one is dropped and refetched as full. I2 - a QUEUED node always
 * has demand; RUNNING work may outlive demand and still commits. I3 - a demanded node
 * needs work exactly when it has no usable texture ({@code gpu} and not stale), is idle,
 * and has no upload queued. I4 - {@link #commit} snapshots the input epochs, settles
 * staleness and enqueues the upload in one critical section; an input that went stale
 * during the compose uploads the result anyway, keeps the node stale, and requeues
 * immediately - before the upload queues, so the refresh is not blocked by its own
 * {@code uploadQueued} flag. I5 is a placeholder here: the real-plane coverage mask lands
 * with the real plane in Step 3. I6 belongs to the reduce path (2.10). I7 - events never
 * create nodes, and a node whose demand ended while it is idle and textureless is removed
 * at once; a node with an upload in flight or a resident texture survives until that
 * clears.
 *
 * <p>Identity versus presentation (§3.3). The dispatch snapshot written when a compose
 * begins is compared against the live epochs in {@link #commit}: a mismatch means the
 * inputs moved under a running compose (an ended session bumps every domain), and the
 * result is discarded - currency stays false until the next demand refresh recomposes.
 * A single-domain bump is presentation: currency flips from the version comparison alone
 * with no sweep, and the same refresh recomposes.
 *
 * <p>Threads (§3.11). Every decision runs under this monitor; the source is only ever
 * called outside it - {@code serves} probing happens before the lock, compose on workers.
 * Callers never wait on workers. The monitor order is pyramid → scheduler → mailbox, and
 * the attached source is wrapped so a finished compose hands its result to {@link #commit}
 * while the worker still runs; commit then owns the I4 enqueue and the scheduler's own
 * submit cannot double-fire. Because that I4 requeue can dispatch a node's next compose
 * before the previous one's scheduler finish runs (the finish then writes {@code work =
 * IDLE} over the fresh RUNNING), in-flight-ness is tracked in the pyramid's own
 * {@code composing} set rather than read off {@code work}; the requeued node stays held by
 * its {@code uploadQueued} flag, so the crossed-over state cannot double-dispatch.
 *
 * <p>R13 ownership. The sticky stand-in state the FramePlanner accumulates per visited
 * slot is keyed off demand lifetime from here on: {@link #demanded(TileKey)} is the
 * pyramid-provided lifetime key the planner consumes (2.9 reroute) instead of keeping
 * entries for slots no consumer draws anymore.
 */
public final class TilePyramid {

    private final TileScheduler scheduler;
    private final InputEpochs epochs;
    private final DemandRegistry demands = new DemandRegistry();
    /** Guarded by {@code this}: the live node table; node identity is checked on commit. */
    private final Map<TileKey, TileNode> nodes = new HashMap<>();
    /**
     * Guarded by {@code this}: keys with a compose in flight, from {@code beginCompose} to
     * the commit (or the wrapper's finally). The I4 requeue can dispatch a node's next
     * composition before the previous one's scheduler finish runs, and that finish then
     * writes {@code work = IDLE} over the fresh RUNNING - so in-flight-ness is tracked
     * here, not read off {@code work}.
     */
    private final Set<TileKey> composing = new HashSet<>();
    private volatile UploadMailbox uploads;
    private volatile TileSource source;
    private volatile PlaneKeys plane =
        new PlaneKeys(WorldIdentity.NONE, DimensionId.OVERWORLD, "");

    /** The TileKey identity every created node carries; one plane per pyramid. */
    private record PlaneKeys(WorldIdentity world, DimensionId dimension, String layerId) { }

    private static final InputEpochs.Input[] INPUTS = InputEpochs.Input.values();

    public TilePyramid(final TileScheduler scheduler, final InputEpochs epochs) {
        this.scheduler = scheduler;
        this.epochs = epochs;
    }

    /**
     * Binds the shared upload queue commit enqueues into. Must precede
     * {@link #attachSource}: without it no compose can be dispatched, and the I4 enqueue
     * lives in commit rather than the scheduler's finish (one critical section).
     */
    public void bindUploads(final UploadMailbox bound) {
        this.uploads = bound;
    }

    /**
     * Binds the TileKey identity created nodes carry: a {@link ViewportRect} names only
     * the tile-space window, so the world, dimension and layer come from the plane owner.
     * Re-bound on session change.
     */
    public void bindPlane(final WorldIdentity world, final DimensionId dimension, final String layerId) {
        plane = new PlaneKeys(world, dimension, layerId);
    }

    /**
     * Registers the plane's source with the scheduler, wrapped so a finished compose is
     * committed by the composing worker itself. The wrapper returns null to the scheduler:
     * commit already enqueued the accepted results, so the scheduler's finish must not
     * submit them again.
     */
    public void attachSource(final TileSource attached) {
        source = attached;
        scheduler.attachSource(new TileSource() {
            @Override
            public boolean serves(final TileKey key) {
                return attached.serves(key);
            }

            @Override
            public boolean isCurrent(final TileNode node) {
                return attached.isCurrent(node);
            }

            @Override
            public TileUpdate compose(final TileNode node) {
                beginCompose(node);
                try {
                    final TileUpdate result = attached.compose(node);
                    commit(node, result, node.pendingWork != null);
                    return null;
                } finally {
                    endCompose(node);
                }
            }

            @Override
            public boolean cheapFor(final TileNode node) {
                return attached.cheapFor(node);
            }

            @Override
            public AdmissionPolicy admission() {
                return attached.admission();
            }
        });
    }

    /**
     * §3.2; re-evaluates I3 for in-viewport nodes every call, even for an unchanged rect -
     * a late upload eviction or a manual reload therefore self-heals.
     */
    public void setDemand(final String consumerId, final ViewportRect rect) {
        final List<TileKey> served = servedSlots(rect);
        synchronized (this) {
            demands.setDemand(consumerId, rect);
            refreshLocked(served);
        }
    }

    public void clearDemand(final String consumerId) {
        synchronized (this) {
            demands.clearDemand(consumerId);
            refreshLocked(List.of());
        }
    }

    /**
     * Marks stale; never creates nodes (P2/I7). Source events funnel here. A running
     * composition only takes the flag - commit keeps it and requeues; an idle demanded
     * node requeues right away.
     */
    public void markStale(final TileKey key) {
        synchronized (this) {
            final TileNode node = nodes.get(key);
            if (node == null) {
                return;
            }
            node.stale = true;
            if (node.demand != 0 && node.work == TileNode.Work.IDLE && !node.uploadQueued
                    && !composing.contains(key)) {
                requestNodeLocked(node);
            }
        }
    }

    /** Bump only; no sweep (§3.3): every stale discovery is a version comparison. */
    public void invalidateAll(final InputEpochs.Input input) {
        epochs.bump(input);
    }

    /**
     * I4 commit: input snapshot, staleness settled, work idle, mailbox enqueue - one
     * critical section. Called by the compose wrapper on the worker; order matters inside:
     * the I4 requeue runs before the enqueue, because a queued upload would otherwise
     * hide the refresh from I3.
     */
    public void commit(final TileNode node, final TileUpdate result, final boolean incremental) {
        synchronized (this) {
            if (nodes.get(node.key) != node) {
                return;   // forgotten or re-created while composing: the result is dropped
            }
            node.work = TileNode.Work.IDLE;
            if (result == null) {
                return;   // abandoned compose: the slot release is the scheduler's half
            }
            if (incremental) {
                node.pendingWork = null;
                if (!node.gpu) {
                    requestNodeLocked(node);   // I1: drop it, refetch as full
                    return;
                }
            }
            if (!inputsMatchLocked(node.composedInputs)) {
                return;   // identity inputs moved mid-compose (§3.3): discard, stay non-current
            }
            if (node.stale) {
                requestNodeLocked(node);   // I4: stale moved under the compose - refresh at once
            }
            node.composedInputs = snapshotLocked();
            uploads.submit(result);
            node.uploadQueued = true;
        }
    }

    /**
     * Replaces the {@code compositionCurrent} reads (PTS:1107-1111 semantics, node-backed):
     * the last submitted composition still matches the state it was composed under. A
     * compose in flight reads false - the resident texture is the one about to be replaced,
     * so the planner draws it below real data. Currency stays true after eviction (the
     * pixels were composed under matching inputs); consumers query it only for resident
     * tiles, parity with the reads this replaces.
     */
    public boolean current(final TileKey key) {
        synchronized (this) {
            final TileNode node = nodes.get(key);
            return node != null
                && !composing.contains(key)
                && !node.stale
                && inputsMatchLocked(node.composedInputs);
        }
    }

    /**
     * R13 surface: whether any consumer's viewport still covers the slot - the demand
     * lifetime the planner keys its sticky stand-in entries on. The RING band schedules
     * work but draws nothing, so it does not keep an entry alive.
     */
    public boolean demanded(final TileKey slot) {
        synchronized (this) {
            return (demands.demandLevel(slot) & DemandRegistry.VIEWPORT) != 0;
        }
    }

    public Set<TileKey> viewportKeysForTest() {
        synchronized (this) {
            return Set.copyOf(nodes.keySet());
        }
    }

    public TileNode nodeForTest(final TileKey key) {
        synchronized (this) {
            return nodes.get(key);
        }
    }

    /**
     * Test seam: quiescent including composes still in flight. The scheduler's own idle
     * check can read true while an I4-requeued composition is still running - the previous
     * compose's finish already emptied the scheduler's tables - so the pyramid adds its
     * own in-flight set.
     */
    public boolean isIdleForTest() {
        synchronized (this) {
            return composing.isEmpty() && scheduler.isIdleForTest();
        }
    }

    /** The served slots of one window (viewport plus its one-tile ring), probed outside the lock. */
    private List<TileKey> servedSlots(final ViewportRect rect) {
        final PlaneKeys keys = plane;
        final TileSource attached = source;
        final List<TileKey> served = new ArrayList<>();
        for (int x = rect.minTileX() - 1; x <= rect.maxTileX() + 1; x++) {
            for (int z = rect.minTileZ() - 1; z <= rect.maxTileZ() + 1; z++) {
                final TileKey key = new TileKey(
                    keys.world(), keys.dimension(), keys.layerId(), rect.lod(), x, z);
                if (attached != null && attached.serves(key)) {
                    served.add(key);
                }
            }
        }
        return served;
    }

    /** Caller must hold the monitor: the demand diff plus the I3 re-check over every node. */
    private void refreshLocked(final List<TileKey> servedSlots) {
        final Iterator<TileNode> it = nodes.values().iterator();
        while (it.hasNext()) {
            final TileNode node = it.next();
            node.demand = demands.demandLevel(node.key);
            if (node.demand == 0) {
                if (node.work == TileNode.Work.QUEUED) {
                    scheduler.cancelIfQueued(node);   // I2: QUEUED implies demand
                }
                if (node.work == TileNode.Work.IDLE && !node.gpu && !node.uploadQueued) {
                    it.remove();   // I7: demand gone, nothing in flight, nothing resident
                }
            } else if (needsWorkLocked(node)) {
                requestNodeLocked(node);
            }
        }
        for (final TileKey key : servedSlots) {
            if (nodes.containsKey(key)) {
                continue;
            }
            final TileNode node = new TileNode(key);
            node.demand = demands.demandLevel(key);
            nodes.put(key, node);
            requestNodeLocked(node);
        }
    }

    /** Caller must hold the monitor: I3 with the epoch comparison folded into staleness. */
    private boolean needsWorkLocked(final TileNode node) {
        if (node.demand == 0 || node.work != TileNode.Work.IDLE || node.uploadQueued
                || composing.contains(node.key)) {
            return false;
        }
        return !node.gpu || node.stale || !inputsMatchLocked(node.composedInputs);
    }

    /**
     * Caller must hold the monitor. Folds an epoch mismatch into the stale flag before the
     * scheduler sees the node: the scheduler's own usable-texture check reads only the
     * flag, so a presentation bump must reach it through {@code node.stale}.
     */
    private void requestNodeLocked(final TileNode node) {
        if (!node.stale && !inputsMatchLocked(node.composedInputs)) {
            node.stale = true;
        }
        scheduler.request(node);
    }

    /**
     * Worker thread, before the source runs: the dispatch snapshot and the stale clearing
     * both live at compose start. An event that landed while the node was only queued is
     * absorbed here - the compose reads current inputs anyway; an event landing after this
     * point survives into commit and triggers the I4 refresh.
     */
    private void beginCompose(final TileNode node) {
        synchronized (this) {
            if (nodes.get(node.key) != node) {
                return;   // forgotten while queued: compose runs, commit drops the result
            }
            composing.add(node.key);
            node.stale = false;
            node.composedInputs = snapshotLocked();
        }
    }

    /** Worker thread, always runs: in-flight ends even when compose threw. */
    private void endCompose(final TileNode node) {
        synchronized (this) {
            composing.remove(node.key);
        }
    }

    /** Caller must hold the monitor: whether the snapshot matches the live input epochs. */
    private boolean inputsMatchLocked(final long[] snapshot) {
        if (snapshot == null || snapshot.length != INPUTS.length) {
            return false;
        }
        for (int i = 0; i < INPUTS.length; i++) {
            if (snapshot[i] != epochs.epoch(INPUTS[i])) {
                return false;
            }
        }
        return true;
    }

    /** Caller must hold the monitor: the versions the current compose runs under. */
    private long[] snapshotLocked() {
        final long[] snapshot = new long[INPUTS.length];
        for (int i = 0; i < INPUTS.length; i++) {
            snapshot[i] = epochs.epoch(INPUTS[i]);
        }
        return snapshot;
    }
}
