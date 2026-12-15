package cn.net.rms.confluxmap.core.pyramid;

import java.util.ArrayList;
import java.util.Collection;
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
 * The demand-driven node table of one plane: every rendering surface is a
 * consumer publishing its viewport, nodes exist only for served slots of a published
 * window, and invalidation is a version comparison - bumping an epoch never walks this
 * table. One instance per plane; {@code PredictionTileService} delegates here.
 *
 * <p>Invariants. I1 - a node without a resident texture accepts only full compose
 * results; an incremental one is dropped and refetched as full. I2 - a QUEUED node always
 * has demand; RUNNING work may outlive demand and still commits. I3 - a demanded node
 * needs work exactly when it has no usable texture ({@code gpu} and not stale), is idle,
 * and has no upload queued. I4 - {@link #commit} snapshots the input epochs, settles
 * staleness and enqueues the upload in one critical section; an input that went stale
 * during the compose uploads the result anyway, keeps the node stale, and requeues
 * immediately - before the upload queues, so the refresh is not blocked by its own
 * {@code uploadQueued} flag. I5 - a tile's data completeness is carried by its texture
 * entry's coverage mask ({@code RegionCoverageMask}); the planner draws a tile without a
 * stand-in only when that mask is complete. I6 belongs to the reduce path, whose
 * lower-LOD aggregate only writes the derived plane and never enqueues an upload.
 * I7 - events never create nodes, and a node whose demand ended while it is idle and
 * textureless is removed at once; a node with an upload in flight or a resident texture
 * survives until that clears.
 *
 * <p>Identity versus presentation. The dispatch snapshot written when a compose
 * begins is compared against the live epochs in {@link #commit}: a mismatch means the
 * inputs moved under a running compose (an ended session bumps every domain), and the
 * result is discarded - currency stays false until the next demand refresh recomposes.
 * A single-domain bump is presentation: currency flips from the version comparison alone
 * with no sweep, and the same refresh recomposes.
 *
 * <p>Threads. Every decision runs under this monitor; the source is only ever
 * called outside it - the commit requeue's {@code cheapFor} probe runs after the critical
 * section that collected its inputs, and compose runs on workers. Callers never wait on
 * workers. The monitor order is pyramid → scheduler → mailbox (a commit's eviction
 * callback, which re-enters the other plane's pyramid, runs after its section). The attached
 * source is wrapped so a finished compose hands its result to {@link #commit} while the worker
 * still runs; commit then owns the I4 enqueue and the scheduler's own submit cannot double-fire.
 * Because that I4 requeue can dispatch a node's next compose before the previous one's scheduler
 * finish runs (the finish then writes {@code work = IDLE} over the fresh RUNNING), in-flight-ness
 * is tracked in the pyramid's own {@code composing} count rather than read off {@code work}; the
 * requeued node stays held by its {@code uploadQueued} flag, so the crossed-over state cannot
 * double-dispatch.
 *
 * <p>Stand-in lifetime. The FramePlanner clears its sticky stand-in table whenever the
 * viewport LOD changes; entries for slots no consumer draws anymore are therefore not
 * reclaimed until that change. {@link #demanded(TileKey)} is a query seam over the demand
 * lifetime - today only tests read it.
 *
 * <p>Demand entry points. {@link #setDemand} is pure anchoring: it records the consumer's rect,
 * releases what left it, and creates no nodes and queues no work - the geometric window feeds only
 * {@link #demanded} and the RING band of {@link DemandRegistry#demandLevel}. Work is triggered by
 * the per-slot entries: they create nodes for their keys with no {@code serves()} gate (the
 * unseeded-state tests demand it), grant their tier bits by entry point ({@link #requestTile} and
 * the setViewport population → VIEWPORT, the preload ring → RING, {@link #demandUrgent} (the
 * FramePlan.misses channel) → URGENT), and expire with the next anchoring call, so I2/I7 pruning
 * stays geometry-driven. {@link #requestTile} and {@link #demandUrgent} additionally rework idle
 * nodes: the screen publishes demand per non-EXACT slot, so a re-published resident tile is a
 * deliberate rework request, not per-frame noise; queued and in-flight nodes see both entries as
 * idempotent.
 */
public final class TilePyramid {

    private final TileScheduler scheduler;
    private final InputEpochs epochs;
    private final DemandRegistry demands = new DemandRegistry();
    /**
     * Guarded by {@code this}: explicit per-slot demand bits from the tier-granting entry
     * points, unioned over the geometric levels. Anchored: every {@link #setDemand} or
     * {@link #clearDemand} clears the whole map, and the plane owner re-publishes its
     * population right after, so demand items expire when the viewport moves.
     */
    private final Map<TileKey, Integer> slotDemands = new HashMap<>();
    /** Guarded by {@code this}: the live node table; node identity is checked on commit. */
    private final Map<TileKey, TileNode> nodes = new HashMap<>();
    /**
     * Guarded by {@code this}: compositions in flight, counted per key, from
     * {@code beginCompose} to the commit (or the wrapper's finally). An I4 requeue can start the
     * node's next composition before the previous one's {@code endCompose} or scheduler finish
     * runs, and that finish then writes {@code work = IDLE} over the fresh RUNNING - so
     * in-flight-ness is tracked here, not read off {@code work}, and counted: the earlier exit
     * must leave the later flight marked.
     */
    private final Map<TileNode, Integer> composing = new java.util.IdentityHashMap<>();
    private volatile UploadMailbox uploads;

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
     * Registers the plane's source with the scheduler, wrapped so a finished compose is
     * committed by the composing worker itself. The wrapper returns null to the scheduler:
     * commit already enqueued the accepted results (snapshot, staleness settle, and mailbox
     * enqueue in one critical section), so the scheduler's completion path uploads nothing.
     */
    public void attachSource(final TileSource attached) {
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
     * Pure anchoring: records the consumer's rect, releases what left it, and creates no nodes and
     * queues no work. Also expires the per-slot demand entries - the plane owner re-publishes its
     * population right after. The I3 re-check over the surviving nodes still runs every call, even
     * for an unchanged rect - a late upload eviction or a manual reload therefore self-heals.
     */
    public void setDemand(final String consumerId, final ViewportRect rect) {
        final List<TileNode> requested;
        synchronized (this) {
            demands.setDemand(consumerId, rect);
            slotDemands.clear();
            requested = collectWorkLocked();
        }
        dispatchWork(requested);
    }

    public void clearDemand(final String consumerId) {
        final List<TileNode> requested;
        synchronized (this) {
            demands.clearDemand(consumerId);
            slotDemands.clear();
            requested = collectWorkLocked();
        }
        dispatchWork(requested);
    }

    /**
     * Full session teardown: cancels every queued tile, drops every tracked node, and clears
     * stale {@code uploadQueued} / {@code composing} flags even when the next session shares the
     * same {@link WorldIdentity} (for example switching timeline snapshots or dimensions).
     */
    public void clearAll() {
        synchronized (this) {
            for (final TileNode node : nodes.values()) {
                node.demand = 0;
                node.uploadQueued = false;
                scheduler.cancelIfQueued(node);
            }
            nodes.clear();
            composing.clear();
            slotDemands.clear();
        }
    }

    /**
     * Session teardown's demand half: drops every node of every world other than {@code current},
     * with its per-slot demand bits. A dead session's node must not survive as
     * tracked or demanded work: its composition can never land (the source's own session precheck
     * rejects the dead world's key), so I3's no-usable-texture judgment would re-dispatch it on
     * every demand refresh - a compose that can never serve, re-requested forever, holding the
     * plane's idle judgment (and the viewport-load window) open. Queued nodes are cancelled
     * through the scheduler; in-flight work is untouched, and its commit already drops results
     * whose node no longer sits in the table.
     */
    public void forgetWorldsOtherThan(final WorldIdentity current) {
        synchronized (this) {
            nodes.values().removeIf(node -> {
                if (node.key.world().equals(current)) {
                    return false;
                }
                node.demand = 0;
                scheduler.cancelIfQueued(node);
                return true;
            });
            composing.keySet().removeIf(node -> !node.key.world().equals(current));
            slotDemands.keySet().removeIf(key -> !key.world().equals(current));
        }
    }

    /**
     * Per-slot demand entry: creates nodes for the keys with no {@code serves()} gate, grants the
     * given {@link DemandRegistry} level bits, and anchors them to the next
     * {@link #setDemand}/{@link #clearDemand}. No rework: an idle node with a usable texture stays
     * untouched (I3); the tier bits land in {@link TileNode#demand} and expire with the anchoring.
     * The setViewport population and the preload ring publish through this, in one call.
     */
    public void demandTiles(final Collection<TileKey> keys, final int level) {
        if (keys.isEmpty()) {
            return;
        }
        final List<TileNode> requested;
        synchronized (this) {
            for (final TileKey key : keys) {
                slotDemands.merge(key, level, (have, given) -> have | given);
            }
            requested = new ArrayList<>(keys.size());
            for (final TileKey key : keys) {
                ensureNodeLocked(key, requested);
            }
            collectWorkLocked(requested);
        }
        dispatchWork(requested);
    }

    /**
     * The URGENT per-slot entry: the FramePlan.misses channel and the predicted facade's urgent
     * request land here. Creates the nodes with no {@code serves()} gate, grants the URGENT tier,
     * and reworks idle nodes - a miss whose texture just arrived is a no-op, everything else
     * recomposes; queued and in-flight nodes see it as idempotent.
     */
    public void demandUrgent(final Collection<TileKey> keys) {
        if (keys.isEmpty()) {
            return;
        }
        final List<TileNode> requested = new ArrayList<>(keys.size());
        synchronized (this) {
            for (final TileKey key : keys) {
                slotDemands.merge(key, DemandRegistry.URGENT, (have, given) -> have | given);
                final TileNode node = ensureNodeLocked(key, requested);
                node.demand = demandLevelLocked(node.key);
                if (node.work == TileNode.Work.IDLE && !composing.containsKey(node)) {
                    node.stale = true;
                    node.uploadQueued = false;
                    if (!requested.contains(node)) {
                        requested.add(node);
                    }
                }
            }
        }
        dispatchWork(requested);
    }

    /**
     * The VIEWPORT per-slot entry with the caller's rework authority: idle nodes
     * are demand-refreshed and stale-and-requeued even when they hold a fresh texture - the
     * renderer's per-frame retry of a requested tile means "recompose this", and the
     * queued/in-flight cases stay idempotent. The pyramid adds no resident gate of its own:
     * healthy resident slots are never re-published (the screen only publishes non-EXACT
     * slots), and the {@link #uploadLanded}/{@link #textureEvicted} notifications keep I3's
     * judgment honest.
     */
    public void requestTile(final TileKey key) {
        final List<TileNode> requested = new ArrayList<>(1);
        synchronized (this) {
            slotDemands.merge(key, DemandRegistry.VIEWPORT, (have, given) -> have | given);
            final TileNode node = ensureNodeLocked(key, requested);
            node.demand = demandLevelLocked(node.key);
            if (node.work == TileNode.Work.IDLE && !composing.containsKey(node)) {
                node.stale = true;
                node.uploadQueued = false;   // the rework supersedes the in-queue pixels
                if (!requested.contains(node)) {
                    requested.add(node);
                }
            }
            // queued or in flight: idempotent
        }
        dispatchWork(requested);
    }

    /**
     * Facade texture callback: a queued update for {@code key} was drained on
     * the render thread, so the texture is resident. Unblocks the node exactly once per
     * landing; the eviction counterpart keeps I3's {@code gpu} judgment honest.
     */
    public void uploadLanded(final TileKey key) {
        synchronized (this) {
            final TileNode node = nodes.get(key);
            if (node == null) {
                return;
            }
            node.gpu = true;
            node.uploadQueued = false;
        }
    }

    /**
     * Facade texture callback: the GPU texture for {@code key} is gone (LRU
     * eviction or a session release). Clears the residency flag; a demanded stale-eligible
     * node requeues on the next demand refresh (I3), not here - an extra requeue per eviction
     * would loop evicted RING tiles through compose and evict forever.
     */
    public void textureEvicted(final TileKey key) {
        synchronized (this) {
            final TileNode node = nodes.get(key);
            if (node == null) {
                return;
            }
            node.gpu = false;
        }
    }

    /**
     * Marks stale; never creates nodes (I7). Source events funnel here. A running
     * composition only takes the flag - commit keeps it and requeues; an idle demanded
     * node requeues right away.
     */
    public void markStale(final TileKey key) {
        final List<TileNode> requested = new ArrayList<>(1);
        synchronized (this) {
            final TileNode node = nodes.get(key);
            if (node == null) {
                return;
            }
            node.stale = true;
            if (node.demand != 0 && node.work == TileNode.Work.IDLE && !node.uploadQueued
                    && !composing.containsKey(node)) {
                requested.add(node);
            }
        }
        dispatchWork(requested);
    }

    /** Bump only; no sweep: every stale discovery is a version comparison. */
    public void invalidateAll(final InputEpochs.Input input) {
        epochs.bump(input);
    }

    /**
     * I4 commit: input snapshot, staleness settled, work idle, mailbox enqueue - one critical
     * section, with the capacity evictions and the refresh requeue handed on right after it:
     * the scheduler's {@code cheapFor} probe must not run under this monitor, and the shared
     * mailbox hands an evicted key back to the other plane's pyramid. Called by the compose
     * wrapper on the worker; order matters inside: the refresh's staleness fold runs before the
     * enqueue, because a queued upload would otherwise hide the refresh from I3. The requeue
     * still lands after {@code uploadQueued} was set - the scheduler's held-back gate reads a
     * queued upload as blocking only while the node is not stale.
     */
    public void commit(final TileNode node, final TileUpdate result, final boolean incremental) {
        final boolean requeue;
        List<TileKey> evicted = List.of();
        synchronized (this) {
            if (nodes.get(node.key) != node) {
                return;   // forgotten or re-created while composing: the result is dropped
            }
            node.work = TileNode.Work.IDLE;
            if (result == null) {
                return;   // abandoned compose: the slot release is the scheduler's half
            }
            boolean drop = false;
            if (incremental) {
                node.pendingWork = null;
                drop = !node.gpu;   // I1: drop it, refetch as full
            }
            if (drop) {
                requeue = true;
            } else {
                if (!inputsMatchLocked(node.composedInputs)) {
                    return;   // identity inputs moved mid-compose: discard, stay non-current
                }
                requeue = node.stale;   // I4: stale moved under the compose - refresh at once
                node.composedInputs = snapshotLocked();
                // The node's demand bits ride the enqueue as its tier: the mailbox drains the
                // visible band before ring-only entries.
                evicted = uploads.enqueue(result, node.demand);
                node.uploadQueued = true;
            }
            if (requeue) {
                foldEpochIntoStaleLocked(node);
            }
        }
        uploads.notifyEvicted(evicted);   // outside the pyramid's monitor
        if (requeue) {
            scheduler.request(node);   // outside the pyramid's monitor
        }
    }

    /**
     * Whether the last submitted composition still matches the state it was composed under.
     * A compose in flight reads false - the resident texture is the one about to be replaced,
     * so the planner draws it below real data. Currency stays true after eviction (the
     * pixels were composed under matching inputs); consumers query it only for resident
     * tiles.
     */
    public boolean current(final TileKey key) {
        synchronized (this) {
            final TileNode node = nodes.get(key);
            return node != null
                && !composing.containsKey(node)
                && !node.stale
                && inputsMatchLocked(node.composedInputs);
        }
    }

    /**
     * Whether any consumer's viewport still covers the slot: the VIEWPORT demand band. The
     * RING band schedules work but draws nothing, so it does not count. A query seam over
     * demand lifetime - today only tests read it.
     */
    public boolean demanded(final TileKey slot) {
        synchronized (this) {
            return (demands.demandLevel(slot) & DemandRegistry.VIEWPORT) != 0;
        }
    }

    /**
     * Whether a node exists for {@code key} - a surface has demanded this slot and it has not
     * been pruned. Source-side capture events gate their incremental payload on this: a key
     * with no node has no texture to keep fresh, so parking work for it would only leak -
     * {@code markStale} acts only on existing nodes, so a parked payload would never be
     * consumed.
     */
    public boolean hasNode(final TileKey key) {
        synchronized (this) {
            return nodes.containsKey(key);
        }
    }

    public Set<TileKey> viewportKeysForTest() {
        synchronized (this) {
            return Set.copyOf(nodes.keySet());
        }
    }

    /**
     * Test seam: the nodes currently queued for a dispatch slot - not yet running, not yet
     * committed.
     */
    public Set<TileKey> queuedKeysForTest() {
        synchronized (this) {
            final Set<TileKey> keys = new HashSet<>();
            for (final TileNode node : nodes.values()) {
                if (node.work == TileNode.Work.QUEUED) {
                    keys.add(node.key);
                }
            }
            return keys;
        }
    }

    /** Returns true when any tile has queued, composing, or pending-upload work. */
    public boolean hasPendingWork() {
        synchronized (this) {
            if (!composing.isEmpty()) {
                return true;
            }
            for (final TileNode node : nodes.values()) {
                if (node.work != TileNode.Work.IDLE || node.uploadQueued) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Whether the specified dimension/viewport range has any queued, composing or upload work. */
    public boolean hasPendingWorkIn(
        final DimensionId dimension,
        final ViewportRect rect
    ) {
        if (rect == null) {
            return false;
        }
        synchronized (this) {
            for (final TileNode node : nodes.values()) {
                if (node.key.dimension().equals(dimension) && rect.contains(node.key)
                    && (node.work != TileNode.Work.IDLE || node.uploadQueued
                        || composing.containsKey(node))) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Test seam: every node with work in the pipeline - queued, running, composing, or with an
     * upload still queued.
     */
    public Set<TileKey> workKeysForTest() {
        synchronized (this) {
            final Set<TileKey> keys = new HashSet<>();
            for (final TileNode node : nodes.values()) {
                if (node.work != TileNode.Work.IDLE || node.uploadQueued
                        || composing.containsKey(node)) {
                    keys.add(node.key);
                }
            }
            return keys;
        }
    }

    /**
     * The live node for {@code key}, or null when no surface has demanded the slot (or the
     * node was pruned). Tests read node fields to pin lifecycle transitions.
     */
    public TileNode node(final TileKey key) {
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
            return composing.isEmpty() && scheduler.isQuiescent();
        }
    }

    /**
     * The node for {@code key}, created on first demand; caller must hold the monitor. A
     * created node joins {@code requested} for the caller's out-of-lock dispatch - the
     * refresh pass's I3 re-check deliberately skips the RING band (an evicted ring tile must
     * not cycle compose-and-evict), so the entry's own candidate list is the band's one shot
     * at work.
     */
    private TileNode ensureNodeLocked(final TileKey key, final List<TileNode> requested) {
        TileNode node = nodes.get(key);
        if (node == null) {
            node = new TileNode(key);
            node.demand = demandLevelLocked(key);
            nodes.put(key, node);
            requested.add(node);
        }
        return node;
    }

    /** Caller must hold the monitor: geometric demand levels unioned with the per-slot entries. */
    private int demandLevelLocked(final TileKey key) {
        int level = demands.demandLevel(key);
        final Integer slot = slotDemands.get(key);
        return slot == null ? level : level | slot;
    }

    /**
     * Caller must hold the monitor: the demand diff plus the I3 re-check over every node.
     * Node creation is not part of the pass - only the per-slot entries create
     * nodes. Nodes that need work are collected into {@code requested} for the caller's
     * out-of-lock dispatch; nothing is requested here.
     */
    private void collectWorkLocked(final List<TileNode> requested) {
        final Iterator<TileNode> it = nodes.values().iterator();
        while (it.hasNext()) {
            final TileNode node = it.next();
            node.demand = demandLevelLocked(node.key);
            if (node.demand == 0) {
                if (node.work == TileNode.Work.QUEUED) {
                    scheduler.cancelIfQueued(node);   // I2: QUEUED implies demand
                }
                if (node.work == TileNode.Work.IDLE && !node.gpu && !node.uploadQueued) {
                    it.remove();   // I7: demand gone, nothing in flight, nothing resident
                }
            } else if (needsWorkLocked(node)) {
                // The scheduler's usable-texture check reads only the flag: fold an epoch
                // mismatch into staleness before the dispatch hands the node over.
                if (!node.stale && !inputsMatchLocked(node.composedInputs)) {
                    node.stale = true;
                }
                if (!requested.contains(node)) {
                    requested.add(node);
                }
            }
        }
    }

    /** Caller must hold the monitor: the demand diff plus the I3 re-check over every node. */
    private List<TileNode> collectWorkLocked() {
        final List<TileNode> requested = new ArrayList<>();
        collectWorkLocked(requested);
        return requested;
    }

    /** Outside every monitor: hands each candidate to the scheduler, which owns admission. */
    private void dispatchWork(final List<TileNode> candidates) {
        for (final TileNode node : candidates) {
            scheduler.request(node);
        }
    }

    /**
     * Caller must hold the monitor: I3 with the epoch comparison folded into staleness. The
     * self-healing requeue counts the URGENT and VIEWPORT tiers only - an evicted RING tile
     * would otherwise cycle through compose-and-evict on every refresh (the prefetch band
     * never draws, so eviction always falls on it); the ring requeues through its entry
     * point, a stale event, or a band promotion instead.
     */
    private boolean needsWorkLocked(final TileNode node) {
        if ((node.demand & (DemandRegistry.URGENT | DemandRegistry.VIEWPORT)) == 0
                || node.work != TileNode.Work.IDLE || node.uploadQueued
                || composing.containsKey(node)) {
            return false;
        }
        return !node.gpu || node.stale || !inputsMatchLocked(node.composedInputs);
    }

    /**
     * Caller must hold the monitor. Folds an epoch mismatch into the stale flag before the
     * scheduler sees the node: the scheduler's own usable-texture check reads only the
     * flag, so a presentation bump must reach it through {@code node.stale}. The caller
     * hands the node to {@link TileScheduler#request} itself, outside this monitor.
     */
    private void foldEpochIntoStaleLocked(final TileNode node) {
        if (!node.stale && !inputsMatchLocked(node.composedInputs)) {
            node.stale = true;
        }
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
            composing.merge(node, 1, Integer::sum);
            node.stale = false;
            node.composedInputs = snapshotLocked();
        }
    }

    /** Worker thread, always runs: in-flight ends even when compose threw. */
    private void endCompose(final TileNode node) {
        synchronized (this) {
            composing.computeIfPresent(node,
                (key, flights) -> flights == 1 ? null : flights - 1);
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
