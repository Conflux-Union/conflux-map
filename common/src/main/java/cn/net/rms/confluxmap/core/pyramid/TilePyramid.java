package cn.net.rms.confluxmap.core.pyramid;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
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
 * while demand remains, even with an upload queued. I5 - a tile's data completeness is carried
 * by its texture entry's coverage mask ({@code RegionCoverageMask}); the planner draws a tile without a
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
 * The scheduler owns the work state and serializes successive compositions of the same node.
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
public final class TilePyramid<K extends TileCacheKey> {

    private final TileScheduler<K> scheduler;
    private final InputEpochs epochs;
    private final DemandRegistry demands = new DemandRegistry();
    /**
     * Guarded by {@code this}: explicit per-slot demand bits from the tier-granting entry
     * points, unioned over the geometric levels. Anchored: every {@link #setDemand} or
     * {@link #clearDemand} clears the whole map, and the plane owner re-publishes its
     * population right after, so demand items expire when the viewport moves.
     */
    private final Map<K, Integer> slotDemands = new HashMap<>();
    /** Guarded by {@code this}: the live node table; node identity is checked on commit. */
    private final Map<K, TileNode<K>> nodes = new HashMap<>();
    private volatile TileSource<K> source;
    private volatile UploadMailbox uploads;

    private static final InputEpochs.Input[] INPUTS = InputEpochs.Input.values();

    public TilePyramid(final TileScheduler<K> scheduler, final InputEpochs epochs) {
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
    public void attachSource(final TileSource<K> attached) {
        this.source = attached;
        scheduler.attachSource(new TileSource<K>() {
            @Override
            public boolean serves(final K key) {
                return attached.serves(key);
            }

            @Override
            public boolean isCurrent(final TileNode<K> node) {
                return attached.isCurrent(node);
            }

            @Override
            public TileUpdate compose(final TileNode<K> node) {
                beginCompose(node);
                final TileUpdate result;
                boolean completed = false;
                try {
                    result = attached.compose(node);
                    completed = true;
                } finally {
                    if (!completed) {
                        attached.onCommitDropped(node);
                    }
                }
                commit(node, result, node.pendingWork != null);
                return null;
            }

            @Override
            public boolean cheapFor(final TileNode<K> node) {
                return attached.cheapFor(node);
            }

            @Override
            public AdmissionPolicy<K> admission() {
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
        final List<TileNode<K>> requested;
        synchronized (this) {
            demands.setDemand(consumerId, rect);
            expireSlotDemandsForLocked(consumerId);
            requested = collectWorkLocked();
        }
        dispatchWork(requested);
    }

    public void clearDemand(final String consumerId) {
        final List<TileNode<K>> requested;
        synchronized (this) {
            demands.clearDemand(consumerId);
            expireSlotDemandsForLocked(consumerId);
            requested = collectWorkLocked();
        }
        dispatchWork(requested);
    }

    private void expireSlotDemandsForLocked(final String consumerId) {
        if (demands.hasOtherConsumer(consumerId)) {
            slotDemands.keySet().removeIf(k -> !demands.otherConsumerCovers(consumerId, k));
        } else {
            slotDemands.clear();
        }
    }

    /**
     * Full session teardown: cancels every queued tile, drops every tracked node, and clears
     * stale {@code uploadQueued} flags even when the next session shares the
     * same {@link WorldIdentity} (for example switching timeline snapshots or dimensions).
     */
    public void clearAll() {
        synchronized (this) {
            for (final TileNode<K> node : nodes.values()) {
                node.demand = 0;
                node.uploadQueued = false;
                scheduler.cancelIfQueued(node);
            }
            nodes.clear();
            slotDemands.clear();
        }
    }

    /**
     * Atomically discards matching queued uploads from {@code bus} and clears the matching nodes'
     * {@code uploadQueued} flags under this pyramid's monitor (preserving the {@code TilePyramid ->
     * UploadMailbox} lock order used by {@link #commit}). Any freed capacity is broadcast to
     * peer planes outside every monitor.
     */
    public List<TileCacheKey> discardQueuedUploads(
        final TileUploadBus bus,
        final java.util.function.Predicate<TileCacheKey> filter
    ) {
        final List<TileCacheKey> dropped;
        synchronized (this) {
            dropped = bus.discardForPlane(filter);
            for (final TileCacheKey key : dropped) {
                final TileNode<K> node = nodes.get(key);
                if (node != null) {
                    node.uploadQueued = false;
                }
            }
        }
        if (!dropped.isEmpty()) {
            bus.notifyUploadCapacityFreed();
        }
        return dropped;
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
    public void demandTiles(final Collection<K> keys, final int level) {
        if (keys.isEmpty()) {
            return;
        }
        final Collection<TileNode<K>> requested;
        synchronized (this) {
            for (final K key : keys) {
                slotDemands.merge(key, level, (have, given) -> have | given);
            }
            requested = new LinkedHashSet<>(keys.size());
            for (final K key : keys) {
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
    public void demandUrgent(final Collection<K> keys) {
        if (keys.isEmpty()) {
            return;
        }
        final Set<TileNode<K>> requested = new LinkedHashSet<>(keys.size());
        synchronized (this) {
            for (final K key : keys) {
                slotDemands.merge(key, DemandRegistry.URGENT, (have, given) -> have | given);
                final TileNode<K> node = ensureNodeLocked(key, requested);
                node.demand = demandLevelLocked(node.key);
                if (node.work == TileNode.Work.IDLE) {
                    node.stale = true;
                    node.uploadQueued = false;
                    requested.add(node);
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
    public void requestTile(final K key) {
        final TileNode<K> requested;
        synchronized (this) {
            slotDemands.merge(key, DemandRegistry.VIEWPORT, (have, given) -> have | given);
            TileNode<K> node = nodes.get(key);
            boolean shouldDispatch = false;
            if (node == null) {
                node = new TileNode<>(key);
                node.demand = demandLevelLocked(key);
                nodes.put(key, node);
                shouldDispatch = true;
            } else {
                node.demand = demandLevelLocked(node.key);
            }
            if (node.work == TileNode.Work.IDLE) {
                node.stale = true;
                node.uploadQueued = false;   // the rework supersedes the in-queue pixels
                shouldDispatch = true;
            }
            requested = shouldDispatch ? node : null;
            // queued or in flight: idempotent
        }
        if (requested != null) {
            scheduler.request(requested);
        }
    }

    /**
     * Batched counterpart to {@link #requestTile} + {@link #demandUrgent} for one frame's visible
     * viewport: grants {@code VIEWPORT} to {@code plainKeys} and {@code URGENT | VIEWPORT} to
     * {@code urgentKeys} under one monitor acquisition, then hands the combined candidate set to
     * {@link TileScheduler#requestBatch} so the admission policy dispatches center/urgent tiles
     * ahead of row-major corner tiles.
     */
    public void requestTiles(final Collection<K> plainKeys, final Collection<K> urgentKeys) {
        final boolean hasPlain = plainKeys != null && !plainKeys.isEmpty();
        final boolean hasUrgent = urgentKeys != null && !urgentKeys.isEmpty();
        if (!hasPlain && !hasUrgent) {
            return;
        }
        final int capacity = (hasPlain ? plainKeys.size() : 0) + (hasUrgent ? urgentKeys.size() : 0);
        final Set<TileNode<K>> requested = new LinkedHashSet<>(capacity);
        synchronized (this) {
            if (hasPlain) {
                for (final K key : plainKeys) {
                    slotDemands.merge(key, DemandRegistry.VIEWPORT, (have, given) -> have | given);
                    final TileNode<K> node = ensureReworkNodeLocked(key, requested);
                    node.demand = demandLevelLocked(node.key);
                }
            }
            if (hasUrgent) {
                for (final K key : urgentKeys) {
                    slotDemands.merge(
                        key, DemandRegistry.URGENT | DemandRegistry.VIEWPORT,
                        (have, given) -> have | given
                    );
                    final TileNode<K> node = ensureReworkNodeLocked(key, requested);
                    node.demand = demandLevelLocked(node.key);
                }
            }
        }
        dispatchWork(requested);
    }

    private TileNode<K> ensureReworkNodeLocked(final K key, final Collection<TileNode<K>> requested) {
        TileNode<K> node = nodes.get(key);
        if (node == null) {
            node = new TileNode<>(key);
            nodes.put(key, node);
            requested.add(node);
        }
        if (node.work == TileNode.Work.IDLE) {
            node.stale = true;
            node.uploadQueued = false;
            requested.add(node);
        }
        return node;
    }

    /**
     * Demand-refreshes {@code key} under the VIEWPORT tier and dispatches composition only when
     * the node actually needs work, without flipping {@code uploadQueued} or forcing {@code stale}
     * on a tile already waiting in the {@link UploadMailbox}.
     */
    public void requestTileIfNeeded(final K key) {
        final TileNode<K> requested;
        synchronized (this) {
            slotDemands.merge(key, DemandRegistry.VIEWPORT, (have, given) -> have | given);
            TileNode<K> node = nodes.get(key);
            if (node == null) {
                node = new TileNode<>(key);
                node.demand = demandLevelLocked(key);
                nodes.put(key, node);
                requested = node;
            } else {
                node.demand = demandLevelLocked(node.key);
                if (node.work != TileNode.Work.IDLE) {
                    requested = null;
                } else if (node.uploadQueued && !node.stale && inputsMatchLocked(node.composedInputs)) {
                    requested = null;
                } else if (!node.gpu || node.stale || !inputsMatchLocked(node.composedInputs)) {
                    foldEpochIntoStaleLocked(node);
                    requested = node;
                } else {
                    requested = null;
                }
            }
        }
        if (requested != null) {
            scheduler.request(requested);
        }
    }

    /**
     * Facade texture callback: a queued update for {@code key} was drained on
     * the render thread, so the texture is resident. Unblocks the node exactly once per
     * landing; the eviction counterpart keeps I3's {@code gpu} judgment honest.
     */
    public void uploadLanded(final K key) {
        synchronized (this) {
            final TileNode<K> node = nodes.get(key);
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
     *
     * @return {@code true} if a newer composed update is still queued for upload for {@code key}
     */
    public boolean textureEvicted(final K key) {
        synchronized (this) {
            final TileNode<K> node = nodes.get(key);
            if (node == null) {
                return false;
            }
            node.gpu = false;
            return node.uploadQueued;
        }
    }

    /**
     * Marks stale; never creates nodes (I7). Source events funnel here. A running
     * composition only takes the flag - commit keeps it and requeues; an idle demanded
     * node requeues right away.
     */
    public void markStale(final K key) {
        final TileNode<K> requested;
        synchronized (this) {
            final TileNode<K> node = nodes.get(key);
            if (node == null) {
                return;
            }
            node.stale = true;
            if (node.demand != 0 && node.work == TileNode.Work.IDLE && !node.uploadQueued) {
                requested = node;
            } else {
                requested = null;
            }
        }
        if (requested != null) {
            scheduler.request(requested);
        }
    }

    /** Marks all tracked nodes matching {@code predicate} stale without creating new nodes. */
    public void markStaleMatching(final java.util.function.Predicate<K> predicate) {
        final List<TileNode<K>> requested = new ArrayList<>();
        synchronized (this) {
            for (final TileNode<K> node : nodes.values()) {
                if (!predicate.test(node.key)) {
                    continue;
                }
                node.stale = true;
                if (node.demand != 0 && node.work == TileNode.Work.IDLE && !node.uploadQueued) {
                    requested.add(node);
                }
            }
        }
        dispatchWork(requested);
    }

    /** Bump only; no sweep: every stale discovery is a version comparison. */
    public void invalidateAll(final InputEpochs.Input input) {
        epochs.bump(input);
    }

    /**
     * I4 commit: input snapshot, staleness settled, mailbox enqueue - one critical
     * section, with the capacity evictions and the refresh requeue handed on right after it:
     * the scheduler's {@code cheapFor} probe must not run under this monitor, and the shared
     * mailbox hands an evicted key back to the other plane's pyramid. Called by the compose
     * wrapper on the worker. The scheduler retains the running slot until the worker exits,
     * including while the refresh is being queued.
     */
    public void commit(final TileNode<K> node, final TileUpdate result, final boolean incremental) {
        final boolean requeue;
        boolean accepted = false;
        final TileSource<K> attached = this.source;
        List<TileCacheKey> evicted = List.of();
        synchronized (this) {
            if (nodes.get(node.key) != node) {
                if (attached != null) {
                    attached.onCommitDropped(node);
                }
                return;   // forgotten or re-created while composing: the result is dropped
            }
            if (result == null) {
                if (attached != null) {
                    attached.onCommitDropped(node);
                }
                return;   // abandoned compose: the slot release is the scheduler's half
            }
            boolean drop = false;
            if (incremental) {
                node.pendingWork = null;
                drop = !node.gpu;   // I1: drop it, refetch as full
            }
            if (drop) {
                if (attached != null) {
                    attached.onCommitDropped(node);
                }
                requeue = true;
            } else {
                if (!inputsMatchLocked(node.composedInputs)) {
                    if (attached != null) {
                        attached.onCommitDropped(node);
                    }
                    return;   // identity inputs moved mid-compose: discard, stay non-current
                }
                requeue = node.stale;   // I4: stale moved under the compose - refresh at once
                node.composedInputs = snapshotLocked();
                // The node's demand bits ride the enqueue as its tier: the mailbox drains the
                // visible band before ring-only entries.
                evicted = uploads.enqueue(result, node.demand);
                node.uploadQueued = true;
                accepted = true;
                if (attached != null) {
                    attached.onCommitAccepted(node);
                }
            }
            if (requeue) {
                foldEpochIntoStaleLocked(node);
            }
        }
        if (accepted && attached != null) {
            attached.afterCommitAccepted(node);
        }
        uploads.notifyEvicted(evicted);   // outside the pyramid's monitor
        if (requeue) {
            scheduler.queueRefresh(node);   // outside the pyramid's monitor
        }
    }

    /**
     * Whether the last submitted composition still matches the state it was composed under.
     * A compose in flight reads false - the resident texture is the one about to be replaced,
     * so the planner draws it below real data. Currency stays true after eviction (the
     * pixels were composed under matching inputs); consumers query it only for resident
     * tiles.
     */
    public boolean current(final K key) {
        synchronized (this) {
            final TileNode<K> node = nodes.get(key);
            return node != null
                && node.work != TileNode.Work.RUNNING
                && !node.stale
                && inputsMatchLocked(node.composedInputs);
        }
    }

    /**
     * Whether any consumer's viewport still covers the slot: the VIEWPORT demand band. The
     * RING band schedules work but draws nothing, so it does not count. A query seam over
     * demand lifetime - today only tests read it.
     */
    public boolean demanded(final K slot) {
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
    public boolean hasNode(final K key) {
        synchronized (this) {
            return nodes.containsKey(key);
        }
    }

    public Set<K> viewportKeysForTest() {
        synchronized (this) {
            return Set.copyOf(nodes.keySet());
        }
    }

    /**
     * Test seam: the nodes currently queued for a dispatch slot - not yet running, not yet
     * committed.
     */
    public Set<K> queuedKeysForTest() {
        synchronized (this) {
            final Set<K> keys = new HashSet<>();
            for (final TileNode<K> node : nodes.values()) {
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
            for (final TileNode<K> node : nodes.values()) {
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
            for (final TileNode<K> node : nodes.values()) {
                if (node.key.dimension().equals(dimension) && rect.contains(node.key)
                    && (node.work != TileNode.Work.IDLE || node.uploadQueued)) {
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
    public Set<K> workKeysForTest() {
        synchronized (this) {
            final Set<K> keys = new HashSet<>();
            for (final TileNode<K> node : nodes.values()) {
                if (node.work != TileNode.Work.IDLE || node.uploadQueued) {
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
    public TileNode<K> node(final K key) {
        synchronized (this) {
            return nodes.get(key);
        }
    }

    /** Test seam: every queued and running composition has settled. */
    public boolean isIdleForTest() {
        return scheduler.isQuiescent();
    }

    /**
     * The node for {@code key}, created on first demand; caller must hold the monitor. A
     * created node joins {@code requested} for the caller's out-of-lock dispatch - the
     * refresh pass's I3 re-check deliberately skips the RING band (an evicted ring tile must
     * not cycle compose-and-evict), so the entry's own candidate list is the band's one shot
     * at work.
     */
    private TileNode<K> ensureNodeLocked(final K key, final Collection<TileNode<K>> requested) {
        TileNode<K> node = nodes.get(key);
        if (node == null) {
            node = new TileNode<>(key);
            node.demand = demandLevelLocked(key);
            nodes.put(key, node);
            requested.add(node);
        }
        return node;
    }

    /** Caller must hold the monitor: geometric demand levels unioned with the per-slot entries. */
    private int demandLevelLocked(final K key) {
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
    private void collectWorkLocked(final Collection<TileNode<K>> requested) {
        final Iterator<TileNode<K>> it = nodes.values().iterator();
        while (it.hasNext()) {
            final TileNode<K> node = it.next();
            node.demand = demandLevelLocked(node.key);
            if (node.demand == 0) {
                if (node.work != TileNode.Work.IDLE) {
                    // A running commit can be publishing a refresh under the scheduler lock.
                    scheduler.cancelIfQueued(node);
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
                requested.add(node);
            }
        }
    }

    /** Caller must hold the monitor: the demand diff plus the I3 re-check over every node. */
    private List<TileNode<K>> collectWorkLocked() {
        final List<TileNode<K>> requested = new ArrayList<>();
        collectWorkLocked(requested);
        return requested;
    }

    /** Outside every monitor: hands the full batch to the scheduler so admission ranks all candidates together. */
    private void dispatchWork(final Collection<TileNode<K>> candidates) {
        scheduler.requestBatch(candidates);
    }

    /**
     * Caller must hold the monitor: I3 with the epoch comparison folded into staleness. The
     * self-healing requeue counts the URGENT and VIEWPORT tiers only - an evicted RING tile
     * would otherwise cycle through compose-and-evict on every refresh (the prefetch band
     * never draws, so eviction always falls on it); the ring requeues through its entry
     * point, a stale event, or a band promotion instead.
     */
    private boolean needsWorkLocked(final TileNode<K> node) {
        if ((node.demand & (DemandRegistry.URGENT | DemandRegistry.VIEWPORT)) == 0
                || node.work != TileNode.Work.IDLE || node.uploadQueued) {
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
    private void foldEpochIntoStaleLocked(final TileNode<K> node) {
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
    private void beginCompose(final TileNode<K> node) {
        synchronized (this) {
            if (nodes.get(node.key) != node) {
                return;   // forgotten while queued: compose runs, commit drops the result
            }
            node.stale = false;
            node.composedInputs = snapshotLocked();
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
