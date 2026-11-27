package cn.net.rms.confluxmap.core.predict;

import java.util.Arrays;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Executes one admitted wave of same-lod/layer Overworld tiles through {@link LodSampling}'s
 * staged skeleton. One worker thread per member calls {@link #runMember(int)}; stages advance
 * across a {@link Phaser} with a fixed party count, so a member only ever waits for wave-mates
 * that admission already reserved composition slots for. The wait is not blind: one barrier
 * wait is capped at {@link #DEFAULT_BARRIER_TIMEOUT_NANOS}, and a wait that outlives the cap
 * dissolves the wave so its members retry as singles - the one shape admission cannot prevent
 * is a member whose compose was delayed past the wave's staged registration (a queued task
 * behind a non-compose job) and then ran outside the wave, leaving the arrived members waiting
 * for a party that can never assemble (the gated-gametest viewport-load stall). The cap is an
 * order of magnitude above the slowest observed whole compose, so only a dead party trips it.
 * Every barrier first asks {@code expired} (the service's generation and session token) and
 * dissolves the whole wave on mismatch before any further dispatch; a member whose stage throws
 * dissolves the wave so its mates observe termination at their next barrier instead of waiting. Batchable
 * stages ({@link OverworldStages.OverworldStage#H_LATTICE}, {@link
 * OverworldStages.OverworldStage#ANCHOR_BIOMES}) dispatch once through {@link BatchDispatch} when
 * construction provides the seam, per tile otherwise - a null seam (CPU backend, or an engine
 * the admission gate found unavailable or refusal-latched) keeps every stage per tile on every
 * member; a batch bitmap failure or whole-batch refusal re-runs that stage for the affected
 * members through the plain per-tile path. The leader
 * re-validates the wave's identity (shared generation via {@code expired}, and its context's
 * seed/mc via {@link BatchDispatch#batchContextMatches}) immediately before every batch call and
 * dissolves the wave on mismatch - a batch would borrow the wrong generator, so there is no
 * per-tile fallback for that case.
 */
public final class WaveComposer {
    private static final Logger LOGGER = LogManager.getLogger("ConfluxMap/PredictionTiles");

    /** Spec cap on one wave's size. */
    public static final int WAVE_CAP = 8;

    /**
     * Cap on one barrier wait, and the point of the wave's only timeout: a healthy wait is
     * bounded by the slowest wave-mate's single remaining stage - the staged composes the e2e
     * measures run 94 ms to 3 s whole, so thirty seconds is an order of magnitude above the
     * slowest observed barrier gap and still leaves slow machines several multiples of slack -
     * while a party that can never assemble releases within it: the acceptance gate's
     * viewport-load window is 1200 ticks (60 s), so a group that dies at thirty seconds leaves
     * its workers free to run the demand that window is waiting on.
     */
    static final long DEFAULT_BARRIER_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30L);

    /**
     * Batch dispatch seam matching the shim's entries: {@code 0} = attempted (set the
     * {@code failMask} bit of every failed tile), nonzero = refused, dispatch per tile instead.
     * The voronoi-sha probe of the native entry stays inside the implementation, which owns its
     * seed.
     */
    interface BatchDispatch {
        int overviewHeightsCoarseBatch(
            int[] blockX, int[] blockZ, int[] w, int[] h, int[] stride, int n,
            int[] outTerrainY, int[] failMask
        );

        int surfaceBiomesBatch(
            int[] blockX, int[] blockZ, int[] w, int[] h, int[] stride, int[] terrainY, int n,
            int[] outBiomeIds, int[] failMask
        );

        /**
         * Whether the calling thread's batch context still serves {@code (seed, mcVersion)} - the
         * wave's admission identity. The real implementation guarantees this by construction: it
         * resolves the calling thread's context for its own fixed identity inside the batch
         * entries. Fakes model a mutable context so the coordinator's pre-dispatch re-validation
         * is observable.
         */
        boolean batchContextMatches(long seed, int mcVersion);
    }

    /** Member 0 leads every batch stage; it is a full party like any other member. */
    private static final int LEADER = 0;

    private final BooleanSupplier expired;
    private final BaselineSampler sampler;
    private final BatchDispatch batch;
    /** The admission identity the leader re-validates against before every batch call. */
    private final long seed;
    private final int mcVersion;
    /**
     * Per-member accounting wrappers over the shared sampler (debug timing only); null when
     * timing is off. One wrapper per member keeps {@link CountingSampler}'s single-worker
     * contract: a member's wrapper is touched on its own thread and, between barriers, by the
     * leader applying batch credits or per-tile repairs for it.
     */
    private final CountingSampler[] accounting;
    /** Per-member wall nanos per {@link OverworldStages.OverworldStage} (debug timing only). */
    private final long[][] overworldStages;
    private final OverworldStages.OverworldStageState[] members;
    private final Phaser barriers;
    /** The cap one barrier wait may run before the wave dissolves as unassembleable. */
    private final long barrierTimeoutNanos;
    /** Members whose tile is already decided (stage failure or precheck bypass); they still attend barriers. */
    private final boolean[] dropped;
    private volatile boolean dissolved;
    /** Announced once per composer, from the first barrier timeout: the dissolution notice. */
    private final AtomicBoolean barrierTimeoutAnnounced = new AtomicBoolean();
    /** Set before the members run; invoked once when a barrier wait times out. */
    private volatile Runnable dissolutionNotice;
    /** Result of the retained single-shot path for a degenerate one-member wave. */
    private BaselineGrid legacyGrid;

    WaveComposer(
        final int waveSize,
        final BooleanSupplier expired,
        final BaselineSampler sampler,
        final long seed,
        final int mcVersion,
        final boolean timing,
        final int lod,
        final int[] tileOriginX,
        final int[] tileOriginZ,
        final BatchDispatch batch
    ) {
        this(waveSize, expired, sampler, seed, mcVersion, timing, lod, tileOriginX, tileOriginZ,
            batch, DEFAULT_BARRIER_TIMEOUT_NANOS);
    }

    WaveComposer(
        final int waveSize,
        final BooleanSupplier expired,
        final BaselineSampler sampler,
        final long seed,
        final int mcVersion,
        final boolean timing,
        final int lod,
        final int[] tileOriginX,
        final int[] tileOriginZ,
        final BatchDispatch batch,
        final long barrierTimeoutNanos
    ) {
        this.expired = expired;
        this.sampler = sampler;
        this.seed = seed;
        this.mcVersion = mcVersion;
        this.batch = batch;
        this.barrierTimeoutNanos = barrierTimeoutNanos;
        this.accounting = timing ? new CountingSampler[waveSize] : null;
        if (accounting != null) {
            for (int index = 0; index < waveSize; index++) {
                accounting[index] = new CountingSampler(sampler);
            }
        }
        this.overworldStages = timing ? new long[waveSize][OverworldStages.OVERWORLD_STAGE_COUNT] : null;
        this.barriers = new Phaser(waveSize);
        this.dropped = new boolean[waveSize];
        this.members = new OverworldStages.OverworldStageState[waveSize];
        for (int index = 0; index < waveSize; index++) {
            members[index] = new OverworldStages.OverworldStageState(
                lod, tileOriginX[index], tileOriginZ[index],
                OverworldStages.newOverworldGrid(lod, tileOriginX[index], tileOriginZ[index])
            );
        }
    }

    /**
     * Worker entry: blocks through all stages for member {@code index}. Returns false when the
     * wave dissolved (expired or a member failed) or the member's own tile was dropped, true
     * when {@link #grid(int)} holds the fully staged result.
     */
    public boolean runMember(final int index) {
        if (members.length == 1) {
            return runSingleMember();
        }
        try {
            for (final OverworldStages.OverworldStage stage : OverworldStages.OverworldStage.values()) {
                if (!reunite(index)) {
                    return false;
                }
                if (batch != null && stage == OverworldStages.OverworldStage.H_LATTICE) {
                    if (index == LEADER) {
                        dispatchBatchStage(stage);
                    }
                } else if (batch != null && stage == OverworldStages.OverworldStage.ANCHOR_BIOMES) {
                    if (index == LEADER) {
                        dispatchBatchStage(stage);
                    }
                } else if (!dropped[index] && !runTimedStage(index, stage)) {
                    dropped[index] = true;
                }
            }
            return !dropped[index];
        } catch (final Throwable fault) {
            LOGGER.warn(
                "wave member {} (tile {},{} seed {} mc {} lod {}) failed in a stage; wave dissolved",
                index,
                members[index].tileOriginX, members[index].tileOriginZ,
                seed, mcVersion, members[index].lod,
                fault
            );
            dissolve();
            return false;
        }
    }

    /** The member's accounted sampled cells when the wave was built with timing on; 0 otherwise. */
    public long sampledPoints(final int index) {
        return accounting != null ? accounting[index].points() : 0L;
    }

    /**
     * The member's accounted per-stage nanos when the wave was built with timing on; null
     * otherwise. Quiescent once {@link #runMember} returned: the last writes for a member (its
     * own stages, or the leader's batch credits/repairs for it) all precede a barrier it
     * advanced past.
     */
    public long[] stageNanos(final int index) {
        return accounting != null ? accounting[index].stageNanos() : null;
    }

    /**
     * The member's wall nanos per {@link OverworldStages.OverworldStage} when the wave was built
     * with timing on; null otherwise. Same quiescence contract as {@link #stageNanos(int)}.
     * Batched stages carry an even share of the batch's wall per member; a member whose stage
     * was repaired per tile carries its own repair wall instead.
     */
    public long[] overworldStageNanos(final int index) {
        return overworldStages != null ? overworldStages[index] : null;
    }

    private boolean runTimedStage(final int index, final OverworldStages.OverworldStage stage) {
        final long start = overworldStages != null ? System.nanoTime() : 0L;
        final boolean ok = OverworldStages.runOverworldStage(stage, members[index], samplerFor(index));
        if (overworldStages != null) {
            overworldStages[index][stage.ordinal()] += System.nanoTime() - start;
        }
        return ok;
    }

    /** The member's accounting wrapper when timing is on; the shared sampler otherwise. */
    private BaselineSampler samplerFor(final int index) {
        return accounting != null ? accounting[index] : sampler;
    }

    /** The member's composed grid once {@link #runMember} returned true. */
    public BaselineGrid grid(final int index) {
        return index == LEADER && legacyGrid != null ? legacyGrid : members[index].grid;
    }

    /**
     * Observes the safety net's one dissolution of this composer. Set before the members run;
     * invoked at most once, from the member whose barrier wait outlived the cap - not from the
     * expiry, fault, or cancel dissolves, which are ordinary wave endings.
     */
    public void onDissolve(final Runnable notice) {
        dissolutionNotice = notice;
    }

    /** Marks a member's tile decided before its stages (a precheck bypass); it still attends barriers. */
    public void bypassMember(final int index) {
        dropped[index] = true;
    }

    /** Dissolves the wave from outside the stage loop (a member task rejected or failed around it). */
    void dissolve() {
        dissolved = true;
        barriers.forceTermination();
    }

    boolean terminated() {
        return barriers.isTerminated();
    }

    /**
     * One stage barrier: reunites all members, then drops the wave whole when the session moved
     * on. The wait itself is capped: a party that cannot assemble - a mate whose compose ran
     * outside the wave after the staged registration cleared - never advances the phase, and an
     * uncapped wait parked the arrived members forever (the viewport-load stall). On timeout the
     * wave dissolves and every arrived member leaves; its slot releases and the tile's next
     * demand composes it as a single.
     */
    private boolean reunite(final int index) {
        if (dissolved) {
            return false;
        }
        final int phase = barriers.arrive();
        if (phase < 0) {
            return false;
        }
        final int next;
        try {
            next = barriers.awaitAdvanceInterruptibly(phase, barrierTimeoutNanos, TimeUnit.NANOSECONDS);
        } catch (final TimeoutException stalled) {
            LOGGER.warn(
                "wave barrier timed out after {} ms (party {}, member {}); dissolving so the"
                    + " arrived members can retry as singles",
                TimeUnit.NANOSECONDS.toMillis(barrierTimeoutNanos), members.length, index
            );
            dissolve();
            announceBarrierTimeout();
            return false;
        } catch (final InterruptedException tornDown) {
            Thread.currentThread().interrupt();
            // This member has already arrived; leaving without dissolving would strand its mates
            // on a party that now includes a member that will never arrive again.
            dissolve();
            return false;
        }
        if (next < 0) {
            return false;
        }
        if (dissolved || expired.getAsBoolean()) {
            dissolve();
            return false;
        }
        return true;
    }

    /** The safety net's single announcement: one timeout dissolves the composer once. */
    private void announceBarrierTimeout() {
        if (barrierTimeoutAnnounced.compareAndSet(false, true)) {
            final Runnable notice = dissolutionNotice;
            if (notice != null) {
                notice.run();
            }
        }
    }

    private boolean runSingleMember() {
        final OverworldStages.OverworldStageState member = members[LEADER];
        try {
            legacyGrid = LodSampling.sample(
                samplerFor(LEADER), false, member.lod, member.tileOriginX, member.tileOriginZ,
                overworldStages != null ? overworldStages[LEADER] : null
            );
        } catch (final Throwable fault) {
            LOGGER.warn(
                "single-member wave (tile {},{} seed {} mc {} lod {}) failed; tile dropped",
                member.tileOriginX, member.tileOriginZ, seed, mcVersion, member.lod, fault
            );
            dissolve();
        }
        return legacyGrid != null;
    }

    /**
     * Leader-only batch stage: builds the parallel arrays from the members that still need the
     * stage, dispatches once, and applies the results (re-running failed tiles per tile). An
     * expiry observed after dispatch discards the results at distribution instead of applying
     * them.
     */
    private void dispatchBatchStage(final OverworldStages.OverworldStage stage) {
        if (expired.getAsBoolean() || dissolved) {
            dissolve();
            return;
        }
        final int size = members.length;
        final OverworldStages.StageQuery[] queries = new OverworldStages.StageQuery[size];
        final int[] eligible = new int[size];
        int count = 0;
        for (int index = 0; index < size; index++) {
            if (dropped[index]) {
                continue;
            }
            final OverworldStages.StageQuery query = stage == OverworldStages.OverworldStage.H_LATTICE
                ? OverworldStages.planLatticeQuery(members[index], sampler)
                : OverworldStages.planAnchorBiomeQuery(members[index]);
            if (query != null) {
                eligible[count] = index;
                queries[count] = query;
                count++;
            }
        }
        if (count == 0) {
            return;
        }
        final int[] blockX = new int[count];
        final int[] blockZ = new int[count];
        final int[] w = new int[count];
        final int[] h = new int[count];
        final int[] stride = new int[count];
        int totalCells = 0;
        for (int k = 0; k < count; k++) {
            blockX[k] = queries[k].blockX;
            blockZ[k] = queries[k].blockZ;
            w[k] = queries[k].w;
            h[k] = queries[k].h;
            stride[k] = queries[k].stride;
            totalCells += w[k] * h[k];
        }
        final int[] packedTerrain = new int[totalCells];
        final int[] out = new int[totalCells];
        if (stage == OverworldStages.OverworldStage.ANCHOR_BIOMES) {
            int offset = 0;
            for (int k = 0; k < count; k++) {
                System.arraycopy(queries[k].terrainY, 0, packedTerrain, offset, queries[k].w * queries[k].h);
                offset += queries[k].w * queries[k].h;
            }
        }
        final int[] failMask = new int[1];
        if (!batch.batchContextMatches(seed, mcVersion)) {
            // The leader's context drifted from admission: batch results would mix generators,
            // so the wave drops whole instead of falling back to per-tile dispatch.
            dissolve();
            return;
        }
        final long batchStartNanos = accounting != null ? System.nanoTime() : 0L;
        final int attempted = stage == OverworldStages.OverworldStage.H_LATTICE
            ? batch.overviewHeightsCoarseBatch(blockX, blockZ, w, h, stride, count, out, failMask)
            : batch.surfaceBiomesBatch(blockX, blockZ, w, h, stride, packedTerrain, count, out, failMask);
        final long batchNanos = accounting != null ? System.nanoTime() - batchStartNanos : 0L;
        if (expired.getAsBoolean() || dissolved) {
            dissolve();
            return;
        }
        if (attempted != 0) {
            for (int k = 0; k < count; k++) {
                runPerTileStage(stage, eligible[k]);
            }
            return;
        }
        int offset = 0;
        for (int k = 0; k < count; k++) {
            final int cells = queries[k].w * queries[k].h;
            final int member = eligible[k];
            if ((failMask[0] >>> k & 1) != 0) {
                runPerTileStage(stage, member);
            } else if (stage == OverworldStages.OverworldStage.H_LATTICE) {
                OverworldStages.applyLatticeQuery(
                    members[member], sampler, Arrays.copyOfRange(out, offset, offset + cells)
                );
                if (accounting != null) {
                    // Dense-plane members batched alongside lattice ones land in the H bucket.
                    accounting[member].credit(
                        cells, batchNanos / count,
                        members[member].lattice != null ? SampleStage.ANCH : SampleStage.H
                    );
                }
                if (overworldStages != null) {
                    overworldStages[member][stage.ordinal()] += batchNanos / count;
                }
            } else {
                OverworldStages.applyAnchorBiomeQuery(
                    members[member], Arrays.copyOfRange(out, offset, offset + cells)
                );
                if (accounting != null) {
                    accounting[member].credit(cells, batchNanos / count, SampleStage.B);
                }
                if (overworldStages != null) {
                    overworldStages[member][stage.ordinal()] += batchNanos / count;
                }
            }
            offset += cells;
        }
    }

    private void runPerTileStage(final OverworldStages.OverworldStage stage, final int member) {
        if (!runTimedStage(member, stage)) {
            dropped[member] = true;
        }
    }
}
