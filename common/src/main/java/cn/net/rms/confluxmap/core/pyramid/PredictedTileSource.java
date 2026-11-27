package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.color.XaeroMapStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.net.ChunkPatchCodec;
import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.MapSyncCompatibility;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.predict.BaselineDeriver;
import cn.net.rms.confluxmap.core.predict.BaselineGrid;
import cn.net.rms.confluxmap.core.predict.BaselineSampler;
import cn.net.rms.confluxmap.core.predict.CanopyStylizer;
import cn.net.rms.confluxmap.core.predict.CorrectionStore;
import cn.net.rms.confluxmap.core.predict.CorrectionTile;
import cn.net.rms.confluxmap.core.predict.CountingSampler;
import cn.net.rms.confluxmap.core.predict.DerivedGrid;
import cn.net.rms.confluxmap.core.predict.FlatBaseline;
import cn.net.rms.confluxmap.core.predict.LodSampling;
import cn.net.rms.confluxmap.core.predict.NativeBaselineSampler;
import cn.net.rms.confluxmap.core.predict.OverworldStages;
import cn.net.rms.confluxmap.core.predict.PackedSurfacePlane;
import cn.net.rms.confluxmap.core.predict.PredictedBiomeComposer;
import cn.net.rms.confluxmap.core.predict.PredictedTileComposer;
import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
import cn.net.rms.confluxmap.core.predict.PredictionBaselineCache;
import cn.net.rms.confluxmap.core.predict.PredictionDimensions;
import cn.net.rms.confluxmap.core.predict.PredictionMipCache;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.predict.PredictionTileService;
import cn.net.rms.confluxmap.core.predict.PredictionTileShading;
import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
import cn.net.rms.confluxmap.core.predict.QuadrantLayout;
import cn.net.rms.confluxmap.core.predict.SyncedMaterialPalette;
import cn.net.rms.confluxmap.core.predict.WaveComposer;
import cn.net.rms.confluxmap.core.predict.WorldPreset;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.BiomeTileKeys;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.nativepredict.PredictorVersion;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The predicted plane's {@link TileSource}: it owns the compose machinery -
 * composeTile/precheckTile/shade, cubiomes sampling, staged wave membership and its assembly
 * seam, lower-LOD reduce, correction ingest, and the cursor metadata plane.
 * The scheduling state lives in {@link TilePyramid} and
 * {@link TileScheduler}: the facade {@code PredictionTileService} publishes demand into the
 * pyramid, and this source answers the scheduler's inquiries ({@code serves}, {@code cheapFor},
 * {@code stageable}, {@link #admission()}) and composes the nodes it is handed.
 *
 * <p>Lock order: {@code PredictionTileService}'s monitor first, this instance's second - this
 * class never calls back into the host while holding its own monitor. Correction ingest hands
 * work back to the pyramid through {@link Host} strictly outside its critical sections.
 */
public final class PredictedTileSource implements TileSource {
    private static final Logger LOGGER = LogManager.getLogger("ConfluxMap/PredictionTiles");
    /**
     * Construction default only - the client applies the MapQuality tier at startup, so this
     * survives for tests: 64 entries' worth of bytes on each plane (16,989,184 B sample /
     * 21,703,168 B derived), enough for one ordinary fullscreen viewport plus its next mip.
     */
    private static final long REUSABLE_SAMPLE_BUDGET_BYTES =
        64L * PredictionBaselineCache.SAMPLE_ENTRY_BYTES;
    private static final long REUSABLE_DERIVED_BUDGET_BYTES =
        64L * PredictionMipCache.DERIVED_ENTRY_BYTES;

    /** Wave members' sampler factory signature, mirroring {@link NativeBaselineSampler}'s constructor. */
    public interface WaveSamplerFactory {
        BaselineSampler create(int mcVersion, long seed, int nativeDim, int flags);
    }

    /**
     * The scheduling host this source composes for: the stale-event entry points correction
     * ingest and reduce need, the reload generation the baseline cache key carries, the
     * composition lifecycle callbacks the facade's debug timing and
     * requested-tile tracking ride on, and the wave-fault dissolve seam (WaveComposer's
     * dissolve is package-private to core.predict, so a member fault around the stages hands
     * the composer back to the host instead of dissolving it here).
     */
    public interface Host {
        void markDirty(TileKey key);

        void markBiomeDirtyIfRequested(TileKey key);

        long reloadGeneration();

        /** Worker thread, at the start of one composition: the dispatch-to-compose callback. */
        void compositionStarted(TileKey key);

        /**
         * Worker thread, at the end of one composition: {@code composition} is the settled
         * result when it composed under inputs that still hold (the host may upload-track it),
         * null when the composition was abandoned or its identity moved underneath it.
         */
        void compositionSettled(TileKey key, Composition composition, long composeNanos);

        /** Worker thread: a wave member faulted around its stages; the host dissolves the wave. */
        void waveMemberFaulted(WaveComposer composer);

        /**
         * Host-side wave construction: the registered group's exact size, the
         * building member's identity snapshot, and the members' origins go in, the composer
         * comes out. The batch-dispatch seam it resolves is package-private to core.predict,
         * so the sampler and batch resolution stay with the facade, which already owns the
         * test-injected factory and the engine gate.
         */
        WaveComposer buildWave(
            int size,
            BooleanSupplier expired,
            int lod,
            int[] tileOriginX,
            int[] tileOriginZ
        );

        /**
         * Test-only observation, recorded at staging time: one wave group's member count. A
         * negative value reports the group's barrier-timeout dissolution (the wave's safety net),
         * one entry per dissolved group.
         */
        void noteWaveAdmissionForTest(int size);
    }

    /** One finished composition's generation cost: identity, sampled workload, backend, stage split, wall time. */
    public record Composition(
        TileUpdate update,
        TileMetadata metadata,
        PredictionMipCache.Tile tile,
        long sampledPoints,
        long stageGpuDelta,
        long[] stageNanos,
        long[] overworldStageNanos
    ) {
    }

    public record TileMetadata(byte[] biomes, short[] surfaces) {
        /**
         * Int-domain surface height, or {@link BaselineGrid#NO_SURFACE}. Keeping this as the only
         * read seam means callers never compare against the packed short sentinel.
         */
        public int surfaceYAt(final int pixel) {
            final short packed = surfaces[pixel];
            return packed == BaselineGrid.NO_SURFACE_SHORT ? BaselineGrid.NO_SURFACE : packed;
        }
    }

    /**
     * The compose context the facade stages on a {@link TileNode#pendingWork} so the generic
     * {@link #compose(TileNode)} entry carries the same inputs the explicit
     * {@link #composeTile(TileKey, long, PredictionViewMode, int)} shape does.
     */
    public record ComposeRequest(
        long token,
        PredictionViewMode requestedMode,
        int currentNetherY
    ) {
    }

    private final SessionGuard sessionGuard;
    private final PredictionState state;
    private final MapExecutors executors;
    private final LongSupplier millisClock;
    private final RealCoverageMask pixelMask;
    private final Host host;
    private final Supplier<WaveSamplerFactory> waveSamplerFactory;
    private final Supplier<IntSupplier> servingEngineOverride;

    private volatile CorrectionStore correctionStore;
    private volatile DaylightModel daylightModel;
    private volatile PredictionViewMode viewMode = PredictionViewMode.EVERYWHERE;
    private volatile BooleanSupplier serverPolicyAllowsPrediction = () -> true;
    private volatile MapColorStyle mapColorStyle = MapColorStyle.CONFLUX;
    private volatile ConfluxConfig.VoidColumnColor voidColumnColor = ConfluxConfig.VoidColumnColor.OFF;
    private final SyncedMaterialPalette syncedMaterials = new SyncedMaterialPalette();

    /** Guarded by {@code this}: output-pixel metadata retained for fullscreen cursor/actions. */
    private final Map<TileKey, TileMetadata> metadataTiles = new HashMap<>();
    /** Tracked textures whose local real-map coverage changed while they were off-screen. */
    private final Set<TileKey> staleRealCoverageTiles = new HashSet<>();
    /**
     * Tiles this session composed but could not planar-cache (a synced flat baseline declared
     * biome ids outside a byte). They can never enter the mip cache, so request dedup that
     * consults the cache must consult this set instead or it re-enqueues them every frame.
     */
    private final Set<TileKey> nonCacheableTiles = new HashSet<>();
    /** Recent CPU results used to build a coarser tile without resampling. */
    private final PredictionMipCache mipCache = new PredictionMipCache(REUSABLE_DERIVED_BUDGET_BYTES);
    /**
     * Directly sampled baseline planes, keyed independently of corrections, styling, and view
     * mode. Sits behind the mip cache: a mip hit serves finished planes, a baseline hit serves
     * the sampled inputs for a fresh shade instead of paying the sampler again.
     */
    private final PredictionBaselineCache baselineCache =
        new PredictionBaselineCache(REUSABLE_SAMPLE_BUDGET_BYTES);
    /** Parent tiles waiting for one bounded disk-backed lower-LOD reduction. */
    private final LinkedHashMap<TileKey, Long> lowerCoverageQueue = new LinkedHashMap<>();
    private final Set<TileKey> lowerCoverageInFlight = new HashSet<>();
    private final Set<TileKey> missingLowerCoverage = new HashSet<>();
    private long lowerCoverageGeneration;
    /** The admission policy the pyramid's scheduler dispatches this plane through. */
    private volatile PredictedAdmission admission;
    /** The owning pyramid, bound at wiring time; staging-table recycling reads its node table. */
    private volatile TilePyramid pyramid;
    /**
     * Guarded by {@code this}: the wave groups the pyramid's assembly pass registered,
     * until every member finished composing. The first member to compose builds
     * the exact-size composer from the registered group; a registration whose members all sit
     * idle without a composer (a refused or cancelled wave) is recycled by the next
     * {@link #stageWave}, and a session change clears the table.
     */
    private final List<StagedWave> stagedWaves = new ArrayList<>();

    /** One registered wave group: ordered member keys, the lazily built composer, finishing members. */
    private static final class StagedWave {
        final List<TileKey> members;
        /** Guarded by the source: the members whose seat a compose has already taken. */
        private final boolean[] seated;
        WaveComposer composer;
        int remaining;

        StagedWave(final List<TileKey> members) {
            this.members = members;
            this.seated = new boolean[members.size()];
            this.remaining = members.size();
        }
    }
    /** Live Nether current-layer biome plane height, with the generation that invalidates it. */
    private volatile int netherBiomeY = PredictionDimensions.NETHER_ROOF_Y;
    /** Guarded by {@code this}: rejects current-layer compositions started at an older pivot Y. */
    private long netherBiomeGeneration;

    /**
     * The shared dependencies live with the facade (one session, one state); {@code pixelMask}
     * is the facade's upload service's mask instance, so the local-authority viewport the
     * capture side publishes governs these compositions too. The upload queue itself stays
     * facade-side: this source never enqueues updates - the pyramid's commit does (I6).
     */
    public PredictedTileSource(
        final SessionGuard sessionGuard,
        final PredictionState state,
        final MapExecutors executors,
        final LongSupplier millisClock,
        final RealCoverageMask pixelMask,
        final Host host,
        final Supplier<WaveSamplerFactory> waveSamplerFactory,
        final Supplier<IntSupplier> servingEngineOverride
    ) {
        this.sessionGuard = sessionGuard;
        this.state = state;
        this.executors = executors;
        this.millisClock = millisClock;
        this.pixelMask = pixelMask;
        this.host = host;
        this.waveSamplerFactory = waveSamplerFactory;
        this.servingEngineOverride = servingEngineOverride;
    }

    /**
     * Whether the composition last uploaded for {@code key} still matches the state it was
     * composed under. A predicted tile's pixels are transparent exactly where real data won at
     * compose time; once real coverage changes under it, that mask overstates prediction until
     * a recompose lands - and only the current viewport's LOD recomposes, so out-of-viewport
     * tiles keep their stale mark here while their nodes stay fresh. View-mode staleness is not
     * tracked here: it is the presentation epoch the pyramid's node comparison carries. The
     * frame planner consults this to order the planes: a current tile draws above the real one,
     * a stale one below it, so real data always wins where it exists.
     */
    public boolean compositionCurrent(final TileKey key) {
        synchronized (this) {
            return !staleRealCoverageTiles.contains(key);
        }
    }

    @Override
    public boolean isCurrent(final TileNode node) {
        return compositionCurrent(node.key);
    }

    @Override
    public boolean serves(final TileKey key) {
        return PredictedTileKeys.isPredicted(key)
            && PredictionDimensions.layer(key.dimension()) != null
            && state.predictable(key.dimension());
    }

    @Override
    public TileUpdate compose(final TileNode node) {
        final TileKey key = node.key;
        final boolean timing = PredictionTileService.debugTimingEnabled();
        final long composeStartNanos = timing ? System.nanoTime() : 0L;
        StagedWave staged = locateStaged(key);
        final TilePyramid owner = pyramid;
        if (staged != null && owner != null
                && owner.sameWaveInFlight(staged.members) != staged.members.size()) {
            // The registration's party can never assemble: a refused requestWave fell back to
            // per-member requests, so a member is composing outside the wave - or settled
            // before the registration existed - and the exact-size barrier would wait forever.
            // Dissolve, then compose single-shot.
            host.waveMemberFaulted(staged.composer);
            LOGGER.debug("staged wave party mismatch; composing {} solo", key);
            staged = null;
        }
        final int index = staged == null ? -1 : staged.members.indexOf(key);
        // The compose context is read once, here, as one snapshot, and never
        // re-read mid-compose - the composition runs under the values as of compose start,
        // not as of request time.
        final long token = sessionGuard.current().token();
        final long generation = host.reloadGeneration();
        final long netherGeneration = netherBiomeGeneration();
        final PredictionViewMode requestedMode = effectiveViewMode();
        final int netherY = netherBiomeY;
        host.compositionStarted(key);
        Composition composition;
        StagedWave seated = null;
        try {
            // The later of two composes of one member finds its seat taken and composes solo.
            seated = staged == null ? null : seat(staged, index, key.lod(), generation, token);
            if (seated == null) {
                composition = composeTile(key, token, requestedMode, netherY);
            } else {
                composition = composeStagedMember(
                    seated.composer, index, key, token, requestedMode, netherY
                );
            }
        } catch (final Throwable fault) {
            // Anything failing around a member's stages must free its wave-mates; the dissolve
            // entry is package-private to core.predict, so the host does it.
            if (seated != null) {
                host.waveMemberFaulted(seated.composer);
            }
            composition = null;
        } finally {
            if (seated != null) {
                stagedFinished(seated);
            }
        }
        // Identity gate: a composition
        // whose reload generation or Nether pivot moved underneath it is dropped - nothing is
        // committed, cached, or uploaded, and the node's next demand refresh recomposes it.
        final boolean identityHolds = composition != null
            && generation == host.reloadGeneration()
            && (!isCurrentNetherBiomeKey(key) || netherGeneration == netherBiomeGeneration());
        if (!identityHolds) {
            composition = null;
        } else {
            // The cache-side products land while the worker still runs, before the pyramid's
            // commit enqueues the update.
            commitComposition(key, composition);
        }
        host.compositionSettled(key, composition, timing && composeStartNanos != 0L
            ? System.nanoTime() - composeStartNanos : 0L);
        return composition == null ? null : composition.update();
    }

    /**
     * A mip/baseline hit needs only shade and mask. The decision runs the same
     * cache-plane lookup the compose itself will run, under the same live snapshot the compose
     * would read, so a hit admitted through the cheap channel is the same hit the composition
     * would land. None of the lookup's materialisation runs here: the probe only reads the
     * caches. Consulted by the scheduler's cheap channel on every request, on the calling thread.
     */
    @Override
    public boolean cheapFor(final TileNode node) {
        final long token = sessionGuard.current().token();
        final PrecheckLookup lookup = precheckLookup(
            node.key, token, effectiveViewMode(), netherBiomeY
        );
        return lookup != null && lookup.cacheServed();
    }

    /**
     * The staged skeleton serves seeded, non-superflat Overworld terrain tiles of
     * one layer and LOD. Everything else (biome view, Nether, End, superflat, unseeded) keeps
     * the single-shot path; the per-member precheck re-validates all of this at compose time.
     */
    @Override
    public boolean stageable(final TileNode node) {
        final TileKey key = node.key;
        if (!key.dimension().equals(DimensionId.OVERWORLD) || BiomeTileKeys.isBiome(key)) {
            return false;
        }
        if (isSuperflat(key.dimension()) || !state.predictable(key.dimension())) {
            return false;
        }
        final MapLayer requestedLayer;
        try {
            requestedLayer = MapLayer.parse(BiomeTileKeys.baseLayerId(key));
        } catch (final IllegalArgumentException e) {
            return false;
        }
        return requestedLayer.equals(PredictionDimensions.layer(key.dimension()));
    }

    /**
     * Registers one formed group's size and members. Recorded before the wave is
     * requested (the request pumps, and a worker can reach the first member's compose before
     * the pyramid's assembly call returns); a refused or cancelled wave leaves the entry until
     * the next staging pass recycles it.
     */
    @Override
    public void stageWave(final List<TileNode> members) {
        synchronized (this) {
            recycleStagedWaves();
            final List<TileKey> keys = new ArrayList<>(members.size());
            for (final TileNode member : members) {
                keys.add(member.key);
            }
            stagedWaves.add(new StagedWave(keys));
        }
        host.noteWaveAdmissionForTest(members.size());
    }

    /**
     * The admission order is the pyramid-side PredictedAdmission; the plane owner binds it
     * before {@code attachSource} so the scheduler caches the real policy.
     */
    @Override
    public AdmissionPolicy admission() {
        return admission;
    }

    /** Binds the admission policy the pyramid's scheduler dispatches this plane through. */
    public void bindAdmission(final PredictedAdmission bound) {
        this.admission = bound;
    }

    /** Binds the owning pyramid; staging-table recycling reads its node table. */
    public void bindPyramid(final TilePyramid bound) {
        this.pyramid = bound;
    }

    /** Caller holds the source monitor: drops registrations whose members all sit idle. */
    private void recycleStagedWaves() {
        final Iterator<StagedWave> it = stagedWaves.iterator();
        while (it.hasNext()) {
            final StagedWave staged = it.next();
            if (staged.composer != null) {
                continue;   // composing or about to: its members finish the registration
            }
            boolean allIdle = true;
            for (final TileKey key : staged.members) {
                final TileNode node = nodeFor(key);
                if (node != null && (node.work != TileNode.Work.IDLE || node.uploadQueued)) {
                    allIdle = false;
                    break;
                }
            }
            if (allIdle) {
                it.remove();
            }
        }
    }

    /** The pyramid's node for {@code key}, or null; registration recycling's only pyramid read. */
    private TileNode nodeFor(final TileKey key) {
        final TilePyramid owner = pyramid;
        return owner == null ? null : owner.node(key);
    }

    private synchronized StagedWave locateStaged(final TileKey key) {
        for (final StagedWave staged : stagedWaves) {
            if (staged.members.contains(key)) {
                return staged;
            }
        }
        return null;
    }

    /**
     * Takes member {@code index}'s seat in the registered group and returns the group with its
     * composer, built by the first seated member - the exact party count the batch seam and the
     * barrier protocol need. Null when the seat is taken. A node can reach one registration
     * twice: a refresh requeues it while an earlier compose of the same node is still queued,
     * the scheduler then reads the node idle again, and a later wave takes it as a member. The
     * later thread would arrive twice at every barrier and the party would never assemble again,
     * so it composes solo and leaves the registration's member count to the seated one. The
     * expiry supplier carries the building member's identity snapshot, read on the composing
     * thread like every other compose input, not captured at admission time on the dispatching
     * thread. The sampler and batch resolution live host-side: the batch-dispatch seam is
     * package-private to core.predict.
     */
    private synchronized StagedWave seat(
        final StagedWave staged,
        final int index,
        final int lod,
        final long generation,
        final long token
    ) {
        if (staged.seated[index]) {
            return null;
        }
        staged.seated[index] = true;
        if (staged.composer == null) {
            final int size = staged.members.size();
            final int[] originX = new int[size];
            final int[] originZ = new int[size];
            for (int i = 0; i < size; i++) {
                final TileKey member = staged.members.get(i);
                originX[i] = member.originBlockX();
                originZ[i] = member.originBlockZ();
            }
            staged.composer = host.buildWave(
                size, () -> !isCompositionCurrent(generation, token), lod, originX, originZ
            );
            // The safety net's dissolution reports the group's negated size onto the observation
            // list, so a test can watch the group die beside its staging.
            staged.composer.onDissolve(() -> host.noteWaveAdmissionForTest(-size));
        }
        return staged;
    }

    /** Whether a composition started at {@code generation}/{@code token} may still land. */
    private boolean isCompositionCurrent(final long generation, final long token) {
        if (generation != host.reloadGeneration()) {
            return false;
        }
        return sessionGuard.isCurrent(token);
    }

    /** One member finished composing; the registration leaves when the whole group has. */
    private void stagedFinished(final StagedWave staged) {
        synchronized (this) {
            staged.remaining--;
            if (staged.remaining == 0) {
                stagedWaves.remove(staged);
            }
        }
    }

    /**
     * Whether {@code key} is a live Nether current-layer biome plane tile: the one key family
     * whose compositions additionally reject on a Nether pivot change (the identity gate in
     * {@link #compose}). Shared with the facade, which gates its pivot refresh on it too.
     */
    public static boolean isCurrentNetherBiomeKey(final TileKey key) {
        if (!key.dimension().equals(DimensionId.NETHER) || !BiomeTileKeys.isBiome(key)) {
            return false;
        }
        try {
            return MapLayer.parse(BiomeTileKeys.baseLayerId(key)).type()
                == MapLayer.Type.NETHER_CURRENT;
        } catch (final IllegalArgumentException e) {
            return false;
        }
    }


    public PredictionViewMode viewMode() {
        return viewMode;
    }

    /**
     * Writes the mode; returns false when it did not change, in which case the caller does
     * nothing. The staleness itself travels through the presentation epoch the caller bumps -
     * no stale set is walked for a view-mode switch.
     */
    public boolean beginViewModeChange(final PredictionViewMode nextMode) {
        if (nextMode == viewMode) {
            return false;
        }
        viewMode = nextMode;
        return true;
    }

    /** A snapshot of the tiles marked stale because the real coverage under them changed. */
    public List<TileKey> realCoverageStaleSnapshot() {
        synchronized (this) {
            return new ArrayList<>(staleRealCoverageTiles);
        }
    }

    /** Marks one tracked tile stale because the real coverage under it changed. */
    public void markRealCoverageStale(final TileKey key) {
        synchronized (this) {
            staleRealCoverageTiles.add(key);
        }
    }

    /**
     * Server feature gate for the prediction underlay. When the companion forbids prediction,
     * every composition and cache read resolves to {@link PredictionViewMode#VISITED_ONLY}, which
     * emits no predicted pixels: the underlay vanishes while the locally captured REAL layer and
     * the upload queue keep working. The supplier stays {@code () -> true} on the common side;
     * only the client wires the companion policy in.
     */
    public void setServerPolicyAllowsPrediction(final BooleanSupplier allowed) {
        serverPolicyAllowsPrediction = allowed == null ? () -> true : allowed;
    }

    /**
     * Writes the style; returns true when it changed. The caller bumps the style's
     * presentation epoch on a change - the caches stay, only shading requeues.
     */
    public boolean setMapColorStyle(final MapColorStyle style) {
        final MapColorStyle next = style == null ? MapColorStyle.CONFLUX : style;
        if (next == mapColorStyle) {
            return false;
        }
        mapColorStyle = next;
        return true;
    }

    /** As {@link #setMapColorStyle} for the void-column color's own presentation epoch. */
    public boolean setVoidColumnColor(final ConfluxConfig.VoidColumnColor color) {
        final ConfluxConfig.VoidColumnColor next =
            color == null ? ConfluxConfig.VoidColumnColor.OFF : color;
        if (next == voidColumnColor) {
            return false;
        }
        voidColumnColor = next;
        return true;
    }

    public void bindDaylightModel(final DaylightModel model) {
        this.daylightModel = model;
    }

    public SyncedMaterialPalette syncedMaterials() {
        return syncedMaterials;
    }

    public void bindCorrectionStore(final CorrectionStore store) {
        this.correctionStore = store;
    }

    /** The effective view mode: the composing mode, clamped by the companion policy gate. */
    public PredictionViewMode effectiveViewMode() {
        return serverPolicyAllowsPrediction.getAsBoolean()
            ? viewMode
            : PredictionViewMode.VISITED_ONLY;
    }

    /**
     * Applies a MapQuality tier: the tier's tile count stays the input and translates 1:1 into
     * per-entry byte budgets sized on the measured per-entry cost - the sample worst case and
     * the uncorrected derived entry, separate per plane. No entry-count clamp narrows the
     * budgets, so the 512/1024 tiers pass through unscaled.
     */
    public void setCacheLimit(final int limit) {
        mipCache.setBudget((long) limit * PredictionMipCache.DERIVED_ENTRY_BYTES);
        baselineCache.setBudget((long) limit * PredictionBaselineCache.SAMPLE_ENTRY_BYTES);
    }

    /** Test-support only: the derived plane's byte budget. */
    public long cacheBudgetForTest() {
        return mipCache.budgetForTest();
    }

    /** Test-support only: how many baseline plane sets the reuse cache currently holds. */
    public int baselineCacheSizeForTest() {
        return baselineCache.size();
    }

    /** Test-support only: the derived-plane entry one tile holds, or null. */
    public PredictionMipCache.Tile mipEntryForTest(final TileKey key) {
        return mipCache.exact(key);
    }


    /** The metadata slot one tile published, or null before it composed. */
    public TileMetadata metadata(final TileKey key) {
        synchronized (this) {
            return metadataTiles.get(key);
        }
    }

    public void pruneMetadata(final Predicate<TileKey> retain) {
        synchronized (this) {
            metadataTiles.keySet().removeIf(key -> !retain.test(key));
        }
    }

    public void clearMetadata() {
        synchronized (this) {
            metadataTiles.clear();
        }
    }

    /** Whether the planar caches have anything for one tile: an exact mip entry or a known non-cacheable result. */
    public boolean planarCacheCovers(final TileKey key) {
        synchronized (this) {
            return mipCache.exact(key) != null || nonCacheableTiles.contains(key);
        }
    }

    /** Whether the mip plane holds a lower-coverage record for one tile (the reload resweep gate). */
    public boolean hasLowerCoverageEntry(final TileKey key) {
        synchronized (this) {
            return mipCache.lowerCoverageValidatedAt(key) != PredictionMipCache.MISSING;
        }
    }

    /** The persisted correction tile for one position, or null when no store is bound. */
    public CorrectionTile storedCorrections(
        final DimensionId dimension, final int lod, final int tileX, final int tileZ
    ) {
        final CorrectionStore store = state.manualSeed() ? null : correctionStore;
        return store == null ? null : store.get(dimension, lod, tileX, tileZ);
    }

    /** Received server terrain only. The seed baseline has no evaluated coverage bits. */
    public byte[] synchronizedCoverage(final TileKey key) {
        final CorrectionStore corrections = correctionStore;
        if (corrections == null || state.manualSeed()) {
            return null;
        }
        return corrections.loadedCoverage(key.world(), key.dimension(), key.lod(), key.tileX(), key.tileZ());
    }

    /**
     * Drops the composed state a session end (or a manual reload) must not leak: stale marks,
     * the metadata plane, both caches, and the reduce queues. In-flight reductions release their
     * own queue slots on the way out; the reload generation itself belongs to the host.
     */
    public void clearCachedState() {
        final List<WaveComposer> dissolve;
        synchronized (this) {
            nonCacheableTiles.clear();
            staleRealCoverageTiles.clear();
            metadataTiles.clear();
            mipCache.clear();
            baselineCache.clear();
            lowerCoverageQueue.clear();
            missingLowerCoverage.clear();
            // Dissolve every live wave composer before the registration table clears.
            // The reclaim releases the dead session's slots, but a composer left standing
            // parks its arrived members on the barrier until the safety net's cap fires.
            // dissolve is idempotent; the mates leave through
            // the ordinary null-settle path, and a member task still queued past this point
            // runs solo off the vanished registration. The host calls themselves run outside
            // the monitor (this class's own lock rule): the composers are snapshotted here
            // and dissolved right after the block.
            dissolve = new ArrayList<>();
            for (final StagedWave staged : stagedWaves) {
                if (staged.composer != null) {
                    dissolve.add(staged.composer);
                }
            }
            stagedWaves.clear();
        }
        for (final WaveComposer composer : dissolve) {
            host.waveMemberFaulted(composer);
        }
    }

    /** Commits one finished composition's cache-side products (the host submits the upload). */
    public void commitComposition(final TileKey key, final Composition composition) {
        synchronized (this) {
            metadataTiles.put(metadataKey(key), composition.metadata());
            // A null tile means "not planar-cacheable" (see planarTile): it still
            // composed and uploads, it just never enters the mip cache. Recording the
            // key lets per-frame request dedup skip it without a cache to consult.
            if (composition.tile() != null) {
                mipCache.put(key, composition.tile());
            } else {
                nonCacheableTiles.add(key);
            }
            staleRealCoverageTiles.remove(key);
        }
    }

    /** Removes one tile's planar-cache entry (the mip plane). */
    public void invalidateCachedTile(final TileKey key) {
        mipCache.remove(key);
    }

    /** Removes one tile's planar-cache entry and every ancestor's up the LOD chain. */
    public void invalidateCachedTileAndAncestors(final TileKey key) {
        mipCache.remove(key);
        TileKey ancestor = key;
        while (ancestor.lod() < TileMath.MAX_LOD) {
            ancestor = new TileKey(
                ancestor.world(), ancestor.dimension(), ancestor.layerId(), ancestor.lod() + 1,
                Math.floorDiv(ancestor.tileX(), 2), Math.floorDiv(ancestor.tileZ(), 2)
            );
            mipCache.remove(ancestor);
        }
    }


    /** The debounced pivot Y the live Nether current-layer biome plane composes at. */
    public int netherBiomeY() {
        return netherBiomeY;
    }

    /** The generation that rejects current-layer compositions started at an older pivot Y. */
    public long netherBiomeGeneration() {
        synchronized (this) {
            return netherBiomeGeneration;
        }
    }

    /**
     * Applies a new pivot Y: writes it and bumps the invalidation generation in one critical
     * section. Returns false when the pivot did not change, in which case the caller does nothing.
     */
    public boolean updateNetherBiomeY(final int blockY) {
        synchronized (this) {
            if (netherBiomeY == blockY) {
                return false;
            }
            netherBiomeY = blockY;
            netherBiomeGeneration++;
            return true;
        }
    }


    public Composition composeTile(final TileKey key, final long token) {
        return composeTile(key, token, effectiveViewMode(), netherBiomeY);
    }

    public Composition composeTile(
        final TileKey key,
        final long token,
        final PredictionViewMode requestedMode,
        final int currentNetherY
    ) {
        final CompositionPlan plan = precheckTile(key, token, requestedMode, currentNetherY);
        if (plan == null) {
            return null;
        }
        if (plan.cached() != null) {
            return plan.cached();
        }
        if (plan.servedGrid() != null) {
            return composeSampledTile(
                plan, plan.servedGrid(), plan.servedDerived(), plan.servedQuadrantMask(),
                0L, 0L, null, null
            );
        }
        final BaselineGrid grid;
        final DerivedGrid derived;
        final QuadrantLayout quadrants = state.quadrantLayout(key.dimension());
        final QuadrantLayout.Mask quadrantMask;
        final boolean timing = PredictionTileService.debugTimingEnabled();
        CountingSampler counting = null;
        long[] overworldStageSink = null;
        long stageGpuDelta = 0L;
        if (plan.lowerNetherBiome()) {
            final BaselineSampler injected = testInjectedSampler(plan);
            final NativeBaselineSampler nativeSampler = injected == null
                ? new NativeBaselineSampler(
                    state.mcVersion(), plan.seed(), plan.nativeDim(),
                    state.cubiomesFlags(key.dimension())
                )
                : null;
            final BaselineSampler sampler;
            if (injected != null) {
                sampler = injected;
            } else if (timing) {
                counting = new CountingSampler(nativeSampler);
                sampler = counting;
            } else {
                sampler = nativeSampler;
            }
            final long stagesBefore = timing && nativeSampler != null ? nativeSampler.gpuStageStats() : 0L;
            grid = LodSampling.sampleNetherBiomesAtY(
                sampler, plan.lod(), plan.tileOriginX(), plan.tileOriginZ(), plan.netherY()
            );
            if (timing && nativeSampler != null) {
                stageGpuDelta = nativeSampler.gpuStageStats() - stagesBefore;
            }
            if (grid == null) {
                return null;
            }
            // Only flat quadrants carry a configured uniform biome; cleared quadrants keep the
            // real sampled biomes quadra-gen preserved.
            if (quadrants != null) {
                quadrants.applyBiomes(grid);
            }
            derived = BaselineDeriver.derive(grid);
            quadrantMask = null;
        } else {
            final FlatBaseline flat = state.flatBaseline(key.dimension());
            if (isSuperflat(key.dimension())) {
                // Superflat: every column is the same known surface - no seed, no native sampling.
                grid = flat.toBaselineGrid();
                derived = flat.toDerivedGrid();
                quadrantMask = flatQuadrantMask(key.dimension());
            } else {
                final BaselineSampler injected = testInjectedSampler(plan);
                final NativeBaselineSampler nativeSampler = injected == null
                    ? new NativeBaselineSampler(
                        state.mcVersion(), plan.seed(), plan.nativeDim(),
                        state.cubiomesFlags(key.dimension())
                    )
                    : null;
                final BaselineSampler sampler;
                if (injected != null) {
                    sampler = injected;
                } else if (timing) {
                    counting = new CountingSampler(nativeSampler);
                    sampler = counting;
                } else {
                    sampler = nativeSampler;
                }
                final boolean overworldBiomeView = BiomeTileKeys.isBiome(key)
                    && key.dimension().equals(DimensionId.OVERWORLD);
                final long stagesBefore = timing && nativeSampler != null
                    ? nativeSampler.gpuStageStats() : 0L;
                if (overworldBiomeView) {
                    // The biome-identity view never reads terrain: biomes come from the
                    // terrain-free sampler path, and the canopy (a terrain-map color pass) is
                    // dead work for the flat-color composer.
                    grid = LodSampling.sampleOverworldBiomes(
                        sampler, plan.lod(), plan.tileOriginX(), plan.tileOriginZ()
                    );
                    if (timing && nativeSampler != null) {
                        stageGpuDelta = nativeSampler.gpuStageStats() - stagesBefore;
                    }
                    if (grid == null) {
                        return null;
                    }
                    if (quadrants != null) {
                        quadrants.applyBiomes(grid);
                    }
                    derived = BaselineDeriver.derive(grid);
                    quadrantMask = null;
                } else {
                    final long[] overworldStageNanos = timing
                        ? new long[OverworldStages.OVERWORLD_STAGE_COUNT] : null;
                    grid = key.dimension().equals(DimensionId.NETHER)
                        ? LodSampling.sampleNetherRoof(
                            sampler, plan.lod(), plan.tileOriginX(), plan.tileOriginZ()
                        )
                        : LodSampling.sample(
                            sampler, plan.end(), plan.lod(),
                            plan.tileOriginX(), plan.tileOriginZ(), overworldStageNanos
                        );
                    if (timing && nativeSampler != null) {
                        stageGpuDelta = nativeSampler.gpuStageStats() - stagesBefore;
                    }
                    if (grid == null) {
                        return null;
                    }
                    final OverworldSampled sampled = finishOverworldSample(plan, grid);
                    derived = sampled.derived();
                    quadrantMask = sampled.quadrantMask();
                    overworldStageSink = overworldStageNanos;
                }
            }
        }
        return composeSampledTile(
            plan, grid, derived, quadrantMask,
            counting == null ? 0L : counting.points(), stageGpuDelta,
            counting == null ? null : counting.stageNanos(), overworldStageSink
        );
    }

    /**
     * One wave member's composition: the shared precheck (a cache-served member bypasses the
     * stages but still attends every barrier), the staged sampling, then the same overworld
     * post-sampling steps and tail as the single-shot path.
     */
    public Composition composeStagedMember(
        final WaveComposer wave,
        final int index,
        final TileKey key,
        final long token,
        final PredictionViewMode requestedMode,
        final int currentNetherY
    ) {
        final CompositionPlan plan = precheckTile(key, token, requestedMode, currentNetherY);
        if (plan == null || plan.cached() != null) {
            wave.bypassMember(index);
            wave.runMember(index);
            return plan == null ? null : plan.cached();
        }
        if (plan.servedGrid() != null) {
            // Same bypass protocol as a mip-served member: decided before the stages, but it
            // still attends every barrier and releases its reservation through runMember.
            wave.bypassMember(index);
            wave.runMember(index);
            return composeSampledTile(
                plan, plan.servedGrid(), plan.servedDerived(), plan.servedQuadrantMask(),
                0L, 0L, null, null
            );
        }
        if (!wave.runMember(index)) {
            return null;
        }
        final OverworldSampled sampled = finishOverworldSample(plan, wave.grid(index));
        // Wave members account per-tile sampling plus their batch shares; stageGpuDelta stays 0 -
        // the GPU stage counters are per-context and the batch lands on the leader's context.
        return composeSampledTile(
            plan, wave.grid(index), sampled.derived(), sampled.quadrantMask(),
            wave.sampledPoints(index), 0L, wave.stageNanos(index),
            wave.overworldStageNanos(index)
        );
    }

    /** Post-sampling overworld terrain steps shared by the single-shot path and wave members. */
    private OverworldSampled finishOverworldSample(final CompositionPlan plan, final BaselineGrid grid) {
        final DerivedGrid derived = BaselineDeriver.derive(grid);
        if (!BiomeTileKeys.isBiome(plan.key())) {
            CanopyStylizer.apply(
                derived, grid, plan.seed(), plan.lod(), plan.tileOriginX(), plan.tileOriginZ()
            );
        }
        final QuadrantLayout quadrants = state.quadrantLayout(plan.key().dimension());
        // Quadrant layouts (quadra-gen) overwrite their columns after derivation and canopy, so
        // synthetic trees cannot survive in a cleared or flat quadrant. The companion's
        // PatchBuilder masks its residual baseline with the same code.
        return new OverworldSampled(derived, quadrants == null ? null : quadrants.apply(grid, derived));
    }

    /** The fresh-sampled tail both composition shapes share: shade, sync planes, masking, upload. */
    private Composition composeSampledTile(
        final CompositionPlan plan,
        final BaselineGrid grid,
        final DerivedGrid derived,
        final QuadrantLayout.Mask quadrantMask,
        final long sampledPoints,
        final long stageGpuDelta,
        final long[] stageNanos,
        final long[] overworldStageNanos
    ) {
        final TileKey key = plan.key();
        final CorrectionTile directCorrections = plan.directCorrections();
        final int[] pixels = shade(
            key, derived, grid, directCorrections, plan.compositionMode(), quadrantMask
        );
        final byte[] syncEvaluated = directCorrections == null
            ? new byte[PatchCodec.MASK_BYTES] : directCorrections.copyEvaluated();
        // No server differential means no column can be an evaluated sync pixel, so the
        // chunk-granular revision plane is left unallocated instead of being filled with
        // Long.MIN_VALUE.
        final long[] syncChunkSourceRevisions = directCorrections == null
            ? null : directCorrections.copyChunkSourceRevisions();
        final byte[] blockLight = directCorrections == null
            ? new byte[PatchCodec.PIXELS] : directCorrections.copyBlockLight();
        pixelMask.maskPredictedPixels(
            realKey(key), pixels, syncEvaluated, syncChunkSourceRevisions,
            directCorrections == null
                ? CorrectionProfile.LEGACY_V1 : directCorrections.correctionProfile()
        );
        final PredictionTileShading.AppliedLighting appliedLighting =
            PredictionTileShading.applyLayerLighting(
                key, pixels, blockLight, plan.style(), daylightModel
            );
        final PredictionMipCache.Tile planar = planarTile(
            key, grid, derived, blockLight, syncEvaluated, syncChunkSourceRevisions,
            plan.directHasServerState(), plan.directValidatedAt(),
            directCorrections == null
                ? CorrectionProfile.LEGACY_V1 : directCorrections.correctionProfile()
        );
        publishBaseline(plan, grid, planar);
        return new Composition(
            PredictionTileShading.tileUpdate(
                key, pixels, blockLight, appliedLighting.daylight(), appliedLighting.gamma(),
                plan.style()
            ),
            new TileMetadata(
                biomeIds(grid, directCorrections, grid),
                surfaceYs(derived, directCorrections, derived)
            ),
            planar,
            sampledPoints,
            stageGpuDelta,
            stageNanos,
            overworldStageNanos
        );
    }

    /**
     * Publishes the directly sampled planes behind this composition. Only a baseline-eligible
     * miss publishes: a hit already owns its entry, supersampled grids cannot round-trip their
     * sub-samples, and a tile whose identity (token, generation, serving engine) changed between
     * lookup and publication belongs to a state this cache no longer serves - a late composition
     * must never refill a reloaded session's entries.
     */
    private void publishBaseline(
        final CompositionPlan plan, final BaselineGrid grid, final PredictionMipCache.Tile planar
    ) {
        final PredictionBaselineCache.Key key = plan.baselineKey();
        if (key == null || planar == null || plan.servedBaseline() != null || grid.supersampled()) {
            return;
        }
        final int baselineNetherY = plan.lowerNetherBiome() ? plan.netherY() : 0;
        if (!key.equals(baselineCacheKey(
            plan.key(), plan.token(), baselineNetherY, servingEngineSnapshot()
        ))) {
            return;
        }
        baselineCache.put(key, planar);
    }

    /** The composition's sampler: the test-injected fake (same seam as the wave factory) wins. */
    private BaselineSampler testInjectedSampler(final CompositionPlan plan) {
        final WaveSamplerFactory factory = waveSamplerFactory.get();
        return factory == null
            ? null
            : factory.create(
                state.mcVersion(), plan.seed(), plan.nativeDim(),
                state.cubiomesFlags(plan.key().dimension())
            );
    }

    /**
     * The effective backend identity this session's planes are being produced under: the engine
     * mode alone cannot separate results (GPU auto silently serves the exact CPU reference when
     * no OpenCL device survives), so the probed device and the engine's death latch decide. A
     * dead engine keeps its mode and device name while serving the CPU loops, so without the
     * latch check a GPU-death fallback would keep reading and writing the GPU identity. Mixed
     * or unknown states read as {@link PredictionBaselineCache#ENGINE_NONE}, which still keys
     * entries consistently - only identity *changes* between lookup and publication reject an
     * entry.
     */
    private int servingEngineSnapshot() {
        final IntSupplier override = servingEngineOverride.get();
        if (override != null) {
            return override.getAsInt();
        }
        return servingEngine(GpuBackend.stats());
    }

    /**
     * Pure mapping from one stats snapshot to the baseline-cache engine identity: OFF and a
     * dead or device-less engine all serve the CPU reference, everything else with a probed
     * device is the GPU.
     */
    public static int servingEngine(final GpuBackend.GpuStats stats) {
        if (stats == null) {
            return PredictionBaselineCache.ENGINE_NONE;
        }
        if (GpuBackend.modeOff(stats.engineMode()) || stats.engineDead()) {
            return PredictionBaselineCache.ENGINE_CPU;
        }
        final String device = stats.device();
        return device == null || device.isEmpty()
            ? PredictionBaselineCache.ENGINE_CPU
            : PredictionBaselineCache.ENGINE_GPU;
    }

    private PredictionBaselineCache.Key baselineCacheKey(
        final TileKey key, final long token, final int netherY, final int servingEngine
    ) {
        final PredictionState state = this.state;
        return new PredictionBaselineCache.Key(
            key, token, host.reloadGeneration(), state.seed(), state.mcVersion(),
            state.preset(key.dimension()), state.flatBaseline(key.dimension()),
            state.quadrantLayout(key.dimension()), netherY, servingEngine
        );
    }

    /**
     * The pre-sampling section of every composition: the shared cache-plane lookup ({@link
     * #precheckLookup}) plus, only when a composition is actually requested, the materialisation
     * of whatever the lookup found - a mip hit rebuilds its grids and re-shades into a complete
     * composition, a baseline hit reconstructs its served grids. Returns null when the tile must
     * not compose at all, and otherwise the plan the sampling branches and the fresh tail consume.
     */
    private CompositionPlan precheckTile(
        final TileKey key,
        final long token,
        final PredictionViewMode requestedMode,
        final int currentNetherY
    ) {
        final PrecheckLookup lookup = precheckLookup(key, token, requestedMode, currentNetherY);
        if (lookup == null) {
            return null;
        }
        if (lookup.reusable() != null) {
            return cachedTilePlan(lookup);
        }
        if (lookup.baseline() != null) {
            return servedBaselinePlan(lookup);
        }
        return new CompositionPlan(lookup, null, null, null, null, null);
    }

    /** A mip-plane hit, materialised into the composition the plan carries. */
    private CompositionPlan cachedTilePlan(final PrecheckLookup lookup) {
        final PredictionMipCache.Tile reusable = lookup.reusable();
        final TileKey key = lookup.key();
        final CorrectionTile directCorrections = lookup.directCorrections();
        final MapColorStyle style = lookup.style();
        // The cached tile carries derived planes, not pixels: rebuild the grids it encodes
        // and re-run the fresh path's own composer seam (shade), so the hit is bit-identical
        // to a fresh composition and tracks the live styling instead of the composing-time
        // one.
        final DerivedGrid cachedDerived = new DerivedGrid();
        final BaselineGrid cachedGrid =
            new BaselineGrid(lookup.lod(), lookup.tileOriginX(), lookup.tileOriginZ());
        reconstructGrids(reusable, cachedGrid, cachedDerived);
        final QuadrantLayout.Mask quadrantMask = reapplyCachedLayering(key, cachedGrid, cachedDerived);
        final int[] pixels = shade(
            key, cachedDerived, cachedGrid, directCorrections, lookup.compositionMode(), quadrantMask
        );
        // Live corrections win; the cached planes are the no-corrections fallback - the same
        // expressions the fresh path derives these planes with.
        final byte[] syncEvaluated = directCorrections == null
            ? reusable.syncEvaluated() : directCorrections.copyEvaluated();
        final long[] syncChunkSourceRevisions = directCorrections == null
            ? reusable.syncChunkSourceRevisions() : directCorrections.copyChunkSourceRevisions();
        final byte[] blockLight = directCorrections == null
            ? reusable.blockLight() : directCorrections.copyBlockLight();
        pixelMask.maskPredictedPixels(
            realKey(key), pixels, syncEvaluated, syncChunkSourceRevisions,
            directCorrections == null
                ? reusable.correctionProfile() : directCorrections.correctionProfile()
        );
        final PredictionTileShading.AppliedLighting appliedLighting =
            PredictionTileShading.applyLayerLighting(
                key, pixels, blockLight, style, daylightModel
            );
        return new CompositionPlan(
            lookup,
            new Composition(
                PredictionTileShading.tileUpdate(
                    key, pixels, blockLight, appliedLighting.daylight(), appliedLighting.gamma(),
                    style
                ),
                new TileMetadata(
                    biomeIds(cachedGrid, directCorrections, cachedGrid),
                    surfaceYs(cachedDerived, directCorrections, cachedDerived)
                ),
                reusable,
                0L,
                0L,
                null,
                null
            ),
            null, null, null, null
        );
    }

    /**
     * A baseline hit, reconstructed into the grids the fresh tail consumes; the plan keeps the
     * hit's planes so {@code publishBaseline} sees the entry as already owned.
     */
    private CompositionPlan servedBaselinePlan(final PrecheckLookup lookup) {
        final BaselineGrid servedGrid =
            new BaselineGrid(lookup.lod(), lookup.tileOriginX(), lookup.tileOriginZ());
        final DerivedGrid servedDerived = new DerivedGrid();
        lookup.baseline().reconstruct(servedGrid, servedDerived);
        final QuadrantLayout.Mask servedQuadrantMask =
            reapplyCachedLayering(lookup.key(), servedGrid, servedDerived);
        return new CompositionPlan(
            lookup, null, servedGrid, servedDerived, servedQuadrantMask, lookup.baseline()
        );
    }

    /**
     * The lookup part of {@link #precheckTile}, shared by the scheduler's cheap-channel probe
     * ({@link #cheapFor}) and by every composition: the session/layer gates, the reusable
     * derived-tile decision over both mip planes, and the sampled-baseline lookup. It only reads
     * the caches - no grid reconstruction, shading, masking, or pixel allocation - so the probe's
     * answer costs two cache reads instead of a composition. Returns null when the tile must not
     * compose at all.
     */
    private PrecheckLookup precheckLookup(
        final TileKey key,
        final long token,
        final PredictionViewMode requestedMode,
        final int currentNetherY
    ) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!sessionGuard.isCurrent(token) || !session.active()
            || !key.world().equals(session.world()) || !key.dimension().equals(session.dimension())
            || !state.predictable(key.dimension())) {
            return null;
        }
        final int nativeDim = PredictionDimensions.nativeDim(key.dimension());
        if (nativeDim == Integer.MIN_VALUE) {
            return null;
        }
        final MapLayer expectedLayer = PredictionDimensions.layer(key.dimension());
        final MapLayer requestedLayer;
        try {
            requestedLayer = MapLayer.parse(BiomeTileKeys.baseLayerId(key));
        } catch (final IllegalArgumentException e) {
            return null;
        }
        final boolean lowerNetherBiome = BiomeTileKeys.isBiome(key)
            && isLowerNetherLayer(key.dimension(), requestedLayer);
        if (!requestedLayer.equals(expectedLayer) && !lowerNetherBiome) {
            return null;
        }
        final int netherY = requestedLayer.type() == MapLayer.Type.NETHER_SLICE
            ? requestedLayer.param()
            : currentNetherY;

        final int lod = key.lod();
        final int tileOriginX = key.originBlockX();
        final int tileOriginZ = key.originBlockZ();
        // Clamped here so every entry path (setViewMode, snapshotTile, background composition)
        // lands on the same shading mode.
        final PredictionViewMode compositionMode = serverPolicyAllowsPrediction.getAsBoolean()
            ? requestedMode == null ? PredictionViewMode.EVERYWHERE : requestedMode
            : PredictionViewMode.VISITED_ONLY;

        // Two cache planes are checked in cost order: this tile's own last composition (identical
        // pixels, nothing to aggregate) and then the four children aggregated to this LOD. Both
        // let the tile skip native sampling, canopy styling and colouring entirely, which is what
        // keeps a re-requested (re-evicted texture, view-mode re-entry, LOD return) tile cheap.
        final PredictionMipCache.Tile exact = mipCache.exact(key);
        final PredictionMipCache.Tile lower = exact != null
            ? null : mipCache.lowerTile(key);
        final CorrectionStore store = lowerNetherBiome || state.manualSeed()
            ? null : correctionStore;
        final CorrectionTile storedCorrections = store == null
            ? null
            : store.get(key.dimension(), lod, key.tileX(), key.tileZ());
        final CorrectionTile directCorrections = supportsCorrectionBaseline(
            storedCorrections, PredictorVersion.full()
        ) ? storedCorrections : null;
        final boolean directHasServerState = directCorrections != null
            && directCorrections.hasCommittedState();
        final long directValidatedAt = directCorrections == null
            ? 0L
            : directCorrections.reusableValidatedAtMillis();
        final long nowMillis = millisClock.getAsLong();
        final MapColorStyle style = mapColorStyle;
        final PredictionMipCache.Tile reusable = reusableCacheTile(
            exact, lower, nowMillis, directHasServerState, directValidatedAt
        );
        if (reusable != null) {
            return new PrecheckLookup(
                key, token, compositionMode, style, lowerNetherBiome, netherY, lod, tileOriginX,
                tileOriginZ, state.seed(), nativeDim, directCorrections, directHasServerState,
                directValidatedAt, reusable, null, null
            );
        }
        // Third cache plane, behind the mip tiles: directly sampled baselines. Independent of
        // corrections and styling, so it serves exactly where the mip planes cannot - an
        // expired correction window or a mip eviction would otherwise re-pay the sampler for
        // inputs nothing but the sampler can produce. Superflat grids carry their own fixed
        // texture origin and never sample, so they neither read nor publish entries.
        final int baselineNetherY = lowerNetherBiome ? netherY : 0;
        final PredictionBaselineCache.Key baselineKey = isSuperflat(key.dimension())
            ? null
            : baselineCacheKey(key, token, baselineNetherY, servingEngineSnapshot());
        final PredictionBaselineCache.Planes baseline = baselineKey == null
            ? null
            : baselineCache.get(baselineKey);
        return new PrecheckLookup(
            key, token, compositionMode, style, lowerNetherBiome, netherY, lod, tileOriginX,
            tileOriginZ, state.seed(), nativeDim, directCorrections, directHasServerState,
            directValidatedAt, null, baseline, baselineKey
        );
    }

    /**
     * The single composer invocation both composition paths run: the fresh path right after
     * sampling and canopy, the cache-hit path after rebuilding the grids from a cached tile's
     * planes. Sharing this seam is what makes a cache hit bit-identical to a fresh composition by
     * construction rather than by luck; styling inputs (palette, map-color style, ambient tint)
     * are read live here, so a re-shade tracks the current settings instead of stale ones.
     */
    private int[] shade(
        final TileKey key,
        final DerivedGrid derived,
        final BaselineGrid grid,
        final CorrectionTile directCorrections,
        final PredictionViewMode compositionMode,
        final QuadrantLayout.Mask quadrantMask
    ) {
        if (BiomeTileKeys.isBiome(key)) {
            return PredictedBiomeComposer.compose(
                derived, grid, directCorrections, compositionMode, key.lod(), derived, grid,
                voidColumnColor.argb()
            );
        }
        final MapColorStyle style = mapColorStyle;
        final int baselineMapColorId = baselineMapColorId(key);
        return PredictedTileComposer.compose(
            derived, grid, state.palette(), directCorrections, compositionMode, key.lod(),
            baselineMapColorId, derived, grid, baselineMapColorId,
            !key.dimension().equals(DimensionId.NETHER),
            PredictionTileShading.ambientLightTint(key, style),
            syncedMaterials, style, XaeroMapStyle.shadowFor(key.dimension()),
            quadrantMask == null ? null : quadrantMask.mapColorOverrides(),
            quadrantMask == null ? null : quadrantMask.topMaterials(),
            voidColumnColor.argb()
        );
    }

    /**
     * The compose-wide vanilla map colour non-corrected baseline pixels paint: a superflat's
     * actual top block, the fixed Nether roof plane, or the biome palette. Purely a function of
     * the tile's identity and live state, so both composition paths derive the same value.
     */
    private int baselineMapColorId(final TileKey key) {
        if (isSuperflat(key.dimension())) {
            return state.flatBaseline(key.dimension()).mapColorId();
        }
        // Terrain mode owns the roof material, while the separate biome composer owns
        // biome identity. Treat the fixed Nether plane like a uniform bedrock superflat.
        return key.dimension().equals(DimensionId.NETHER)
            ? PredictionDimensions.NETHER_ROOF_MAP_COLOR_ID
            : Proto.MAP_COLOR_NONE;
    }

    /** Whether the dimension composes from a uniform flat baseline instead of sampled terrain. */
    public boolean isSuperflat(final DimensionId dimension) {
        return state.preset(dimension) == WorldPreset.FLAT && state.flatBaseline(dimension) != null;
    }

    /** A whole-dimension flat surface declares the same top material in every quadrant. */
    private QuadrantLayout.Mask flatQuadrantMask(final DimensionId dimension) {
        final String topMaterialId = state.flatBaseline(dimension).topMaterialId();
        return topMaterialId.isEmpty() ? null
            : new QuadrantLayout.Mask(null, uniformFlatMaterials(topMaterialId));
    }

    private static String[] uniformFlatMaterials(final String topMaterialId) {
        return new String[] {topMaterialId, topMaterialId, topMaterialId, topMaterialId};
    }

    private boolean lowerNetherBiomeView(final TileKey key) {
        if (!BiomeTileKeys.isBiome(key)) {
            return false;
        }
        try {
            return isLowerNetherLayer(
                key.dimension(), MapLayer.parse(BiomeTileKeys.baseLayerId(key))
            );
        } catch (final IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Re-applies the quadrant/flat layering a fresh composition applied before its planes were
     * snapshotted, so the composer arguments (the {@link QuadrantLayout.Mask} in particular)
     * come out identical on a cache hit. Every apply overwrites its columns with constants, so
     * re-running it on reconstructed grids is idempotent.
     */
    private QuadrantLayout.Mask reapplyCachedLayering(
        final TileKey key,
        final BaselineGrid grid,
        final DerivedGrid derived
    ) {
        final QuadrantLayout quadrants = state.quadrantLayout(key.dimension());
        if (lowerNetherBiomeView(key)) {
            if (quadrants != null) {
                quadrants.applyBiomes(grid);
            }
            return null;
        }
        if (isSuperflat(key.dimension())) {
            return flatQuadrantMask(key.dimension());
        }
        if (BiomeTileKeys.isBiome(key)) {
            if (quadrants != null) {
                quadrants.applyBiomes(grid);
            }
            return null;
        }
        return quadrants == null ? null : quadrants.apply(grid, derived);
    }

    /**
     * Rebuilds the sampled grids a cached tile's planes encode: the packed plane unpacks to the
     * full margin-inclusive derived arrays (void cells back to {@link BaselineGrid#NO_SURFACE})
     * and the biome plane fills the inner cells; margin biome cells stay zero because the
     * composer and the metadata helpers only ever read inner indices. Public so the plane parity
     * test round-trips through the exact seam the hit path uses.
     */
    public static void reconstructGrids(
        final PredictionMipCache.Tile tile,
        final BaselineGrid grid,
        final DerivedGrid derived
    ) {
        reconstructGrids(tile.packedSurfaceKind(), tile.fluidDepth(), tile.biomes(), grid, derived);
    }

    private static void reconstructGrids(
        final short[] surfaceKind, final byte[] fluidDepth, final byte[] biomes,
        final BaselineGrid grid, final DerivedGrid derived
    ) {
        PackedSurfacePlane.unpackPlane(surfaceKind, derived.surfaceY, derived.kind);
        for (int i = 0; i < PackedSurfacePlane.CELLS; i++) {
            derived.fluidDepth[i] = fluidDepth[i] & 0xFF;
        }
        for (int z = 0; z < BaselineGrid.PIXELS; z++) {
            for (int x = 0; x < BaselineGrid.PIXELS; x++) {
                grid.biomeId[BaselineGrid.index(x, z)] = biomes[z * BaselineGrid.PIXELS + x] & 0xFF;
            }
        }
    }

    /**
     * Compacts the freshly derived planes into a cache tile, or returns null when the tile
     * cannot round-trip: the biome plane is byte-wide, and a server-synced flat baseline can
     * declare biome ids beyond it. A null result still composes and uploads; the tile just never
     * enters the mip cache.
     */
    private static PredictionMipCache.Tile planarTile(
        final TileKey key,
        final BaselineGrid grid,
        final DerivedGrid derived,
        final byte[] blockLight,
        final byte[] syncEvaluated,
        final long[] syncChunkSourceRevisions,
        final boolean directHasServerState,
        final long directValidatedAt,
        final CorrectionProfile correctionProfile
    ) {
        final short[] packedSurfaceKind = PackedSurfacePlane.packPlane(derived.surfaceY, derived.kind);
        // Fluid depths are already 0-255, so the narrowing byte is the plane's own storage form.
        final byte[] fluidDepth = new byte[PackedSurfacePlane.CELLS];
        for (int i = 0; i < PackedSurfacePlane.CELLS; i++) {
            fluidDepth[i] = (byte) derived.fluidDepth[i];
        }
        final byte[] biomes = new byte[BaselineGrid.PIXELS * BaselineGrid.PIXELS];
        for (int pixel = 0; pixel < biomes.length; pixel++) {
            final int biomeId = grid.biomeId[BaselineGrid.index(pixel & 255, pixel >>> 8)];
            if (biomeId < 0 || biomeId > 0xFF) {
                return null;
            }
            biomes[pixel] = (byte) biomeId;
        }
        return new PredictionMipCache.Tile(
            key.lod(),
            packedSurfaceKind,
            fluidDepth,
            biomes,
            blockLight,
            syncEvaluated,
            syncChunkSourceRevisions,
            directHasServerState,
            directValidatedAt,
            directHasServerState ? directValidatedAt : 0L,
            correctionProfile
        );
    }

    /**
     * Picks the cheapest cache source that is still allowed to stand in for a fresh composition,
     * preferring the tile's own previous result over an aggregated parent. A hit must be inside the
     * correction reuse window and must not be older than the committed server state already waiting
     * for this tile - otherwise the cached (possibly predicted-only) pixels would outrank newer
     * authoritative data on screen.
     */
    private static PredictionMipCache.Tile reusableCacheTile(
        final PredictionMipCache.Tile exact,
        final PredictionMipCache.Tile lower,
        final long nowMillis,
        final boolean directHasServerState,
        final long directValidatedAt
    ) {
        if (isReusable(exact, nowMillis, directHasServerState, directValidatedAt)) {
            return exact;
        }
        return isReusable(lower, nowMillis, directHasServerState, directValidatedAt) ? lower : null;
    }

    private static boolean isReusable(
        final PredictionMipCache.Tile tile,
        final long nowMillis,
        final boolean directHasServerState,
        final long directValidatedAt
    ) {
        return tile != null
            && tile.isVisuallyReusableAt(nowMillis, PredictionTileService.CORRECTION_REUSE_TTL_MS)
            && (!directHasServerState
                || directValidatedAt == 0L
                || tile.freshnessValidatedAtMillis() >= directValidatedAt);
    }

    private static TileKey realKey(final TileKey predictedKey) {
        return new TileKey(
            predictedKey.world(), predictedKey.dimension(),
            PredictedTileKeys.realLayerId(predictedKey.layerId()),
            predictedKey.lod(), predictedKey.tileX(), predictedKey.tileZ()
        );
    }

    public static boolean supportsCorrectionBaseline(
        final CorrectionTile corrections,
        final String currentBaselineProfile
    ) {
        return corrections == null
            || corrections.patchMode() == Proto.PATCH_MODE_ABSOLUTE
            || corrections.baselineProfile().equals(currentBaselineProfile);
    }


    /** Applies a server patch and queues the affected predicted tile for recomposition. */
    public boolean applyCorrection(
        final CorrectionStore.Key key, final long revision, final byte[] presence,
        final PatchCodec.Patch patch
    ) {
        return applyCorrection(key, revision, presence, patch, System.currentTimeMillis());
    }

    public boolean applyRegionCorrection(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final ChunkPatchCodec.Patch patch,
        final long validatedAtMillis
    ) {
        return applyRegionCorrection(
            dimension, lod, slice, patch,
            Proto.PATCH_MODE_RESIDUAL,
            MapSyncCompatibility.STABLE_PREDICTOR,
            validatedAtMillis
        );
    }

    public boolean applyRegionCorrection(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final ChunkPatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis
    ) {
        return applyRegionCorrection(
            dimension, lod, slice, patch, patchMode, baselineProfile, validatedAtMillis,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean applyRegionCorrection(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final ChunkPatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        final CorrectionStore store = state.manualSeed() ? null : correctionStore;
        if (store == null || !store.applyRegionSlice(
            dimension, lod, slice, patch, patchMode, baselineProfile, validatedAtMillis,
            correctionProfile
        )) {
            return false;
        }
        markCorrectionDirty(regionKey(dimension, lod, slice));
        return true;
    }

    public boolean validateRegionCorrection(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long revision,
        final long validatedAtMillis
    ) {
        return validateRegionCorrection(
            dimension, lod, slice, revision, validatedAtMillis,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean validateRegionCorrection(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long revision,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        final CorrectionStore store = state.manualSeed() ? null : correctionStore;
        if (store == null || !store.validateRegionSlice(
            dimension, lod, slice, revision, validatedAtMillis, correctionProfile
        )) {
            return false;
        }
        markCorrectionDirty(regionKey(dimension, lod, slice));
        return true;
    }

    public boolean invalidateRegionCorrection(
        final String dimension, final int lod, final ChunkRegionSlice slice
    ) {
        final CorrectionStore store = state.manualSeed() ? null : correctionStore;
        if (store == null || !store.invalidateRegionSlice(dimension, lod, slice)) {
            return false;
        }
        final CorrectionStore.Key key = regionKey(dimension, lod, slice);
        final SessionGuard.Session session = sessionGuard.current();
        final TileKey tile = correctionTile(session, key);
        if (tile == null) {
            return true;
        }
        synchronized (this) {
            lowerCoverageGeneration++;
            missingLowerCoverage.clear();
            mipCache.removeCoverage(tile);
        }
        return true;
    }

    public boolean applyCorrection(
        final CorrectionStore.Key key,
        final long revision,
        final byte[] presence,
        final PatchCodec.Patch patch,
        final long validatedAtMillis
    ) {
        return applyCorrection(
            key, revision, presence, patch,
            Proto.PATCH_MODE_RESIDUAL,
            MapSyncCompatibility.STABLE_PREDICTOR,
            validatedAtMillis
        );
    }

    public boolean applyCorrection(
        final CorrectionStore.Key key,
        final long revision,
        final byte[] presence,
        final PatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis
    ) {
        return applyCorrection(
            key, revision, presence, patch, patchMode, baselineProfile, validatedAtMillis,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean applyCorrection(
        final CorrectionStore.Key key,
        final long revision,
        final byte[] presence,
        final PatchCodec.Patch patch,
        final int patchMode,
        final String baselineProfile,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        final CorrectionStore store = state.manualSeed() ? null : correctionStore;
        if (store == null || !store.apply(
            key, revision, presence, patch, patchMode, baselineProfile, validatedAtMillis,
            correctionProfile
        )) {
            return false;
        }
        markCorrectionDirty(key);
        return true;
    }

    /** Validates an unchanged committed correction snapshot. */
    public boolean validateCorrection(
        final CorrectionStore.Key key,
        final long revision,
        final byte[] presence,
        final long validatedAtMillis
    ) {
        return validateCorrection(
            key, revision, presence, validatedAtMillis,
            CorrectionProfile.SOURCE_LIGHT_V2
        );
    }

    public boolean validateCorrection(
        final CorrectionStore.Key key,
        final long revision,
        final byte[] presence,
        final long validatedAtMillis,
        final CorrectionProfile correctionProfile
    ) {
        final CorrectionStore store = correctionStore;
        if (store == null || !store.validate(
            key, revision, presence, validatedAtMillis, correctionProfile
        )) {
            return false;
        }
        markCorrectionDirty(key);
        return true;
    }

    /** Records uncommitted scan progress without replacing or recomposing the drawable snapshot. */
    public boolean applyPartialCorrection(
        final CorrectionStore.Key key,
        final byte[] presence,
        final PatchCodec.Patch patch
    ) {
        final CorrectionStore store = correctionStore;
        if (store == null || !store.applyPartial(key, presence, patch)) {
            return false;
        }
        final SessionGuard.Session session = sessionGuard.current();
        final TileKey tile = correctionTile(session, key);
        if (tile == null) {
            return true;
        }
        synchronized (this) {
            mipCache.removeCoverage(tile);
            // The biome twin reads the same patch, and an exact cache hit would otherwise keep
            // serving the pixels of the correction this call just replaced.
            mipCache.removeCoverage(BiomeTileKeys.toBiome(tile));
        }
        return true;
    }

    /** Invalidates correction freshness and every derived mip while keeping the uploaded tile visible. */
    public boolean invalidateCorrectionValidation(final CorrectionStore.Key key) {
        return invalidateCorrectionValidations(List.of(key));
    }

    /** Applies one server invalidation batch without rewriting the persistent journal per tile. */
    public boolean invalidateCorrectionValidations(final Collection<CorrectionStore.Key> keys) {
        final CorrectionStore store = correctionStore;
        if (store == null || keys == null || keys.isEmpty()) {
            return false;
        }
        final boolean changed = store.invalidateCoverages(keys);
        final SessionGuard.Session session = sessionGuard.current();
        synchronized (this) {
            lowerCoverageGeneration++;
            missingLowerCoverage.clear();
            for (final CorrectionStore.Key key : keys) {
                if (key == null) {
                    continue;
                }
                final TileKey tile = correctionTile(session, key);
                if (tile == null) {
                    continue;
                }
                mipCache.removeCoverage(tile);
                // Same reason as applyPartialCorrection: the biome twin carries the coverage too.
                mipCache.removeCoverage(BiomeTileKeys.toBiome(tile));
            }
        }
        return changed;
    }

    private void markCorrectionDirty(final CorrectionStore.Key key) {
        final SessionGuard.Session session = sessionGuard.current();
        final TileKey tile = correctionTile(session, key);
        if (tile == null) {
            return;
        }
        synchronized (this) {
            lowerCoverageGeneration++;
            missingLowerCoverage.clear();
            invalidateCachedTileAndAncestors(tile);
            // The biome twin composes from the same patch, so its cached pixels are stale for the
            // same reason. Dropping them here is what stops an exact cache hit from resurrecting a
            // correction the store has already replaced or cleared.
            invalidateCachedTileAndAncestors(BiomeTileKeys.toBiome(tile));
        }
        host.markDirty(tile);
        host.markBiomeDirtyIfRequested(BiomeTileKeys.toBiome(tile));
    }

    private static CorrectionStore.Key regionKey(
        final String dimension, final int lod, final ChunkRegionSlice slice
    ) {
        final int chunksPerTile = 16 << lod;
        return new CorrectionStore.Key(
            dimension,
            lod,
            Math.floorDiv(slice.minChunkX(), chunksPerTile),
            Math.floorDiv(slice.minChunkZ(), chunksPerTile)
        );
    }

    private static TileKey correctionTile(
        final SessionGuard.Session session, final CorrectionStore.Key key
    ) {
        final DimensionId dimension = DimensionId.parse(key.dimension());
        final MapLayer layer = PredictionDimensions.layer(dimension);
        if (!session.active() || layer == null || !dimension.equals(session.dimension())) {
            return null;
        }
        return new TileKey(
            session.world(), dimension, layer.cacheId() + PredictedTileKeys.SUFFIX,
            key.lod(), key.tileX(), key.tileZ()
        );
    }


    /**
     * One atomic prepare step over the reduce state: fresh-check, missing-check, and queue
     * admission share one critical section. The host translates the outcome into its own
     * lower-coverage state vocabulary.
     */
    public enum LowerCoverageOutcome { FRESH, MISSING, QUEUED }

    public LowerCoverageOutcome prepareLowerCoverage(
        final TileKey parent,
        final long nowMillis,
        final long token
    ) {
        synchronized (this) {
            if (freshLowerCoverageAt(parent, nowMillis)) {
                return LowerCoverageOutcome.FRESH;
            }
            if (missingLowerCoverage.contains(parent)) {
                return LowerCoverageOutcome.MISSING;
            }
            if (!lowerCoverageInFlight.contains(parent)) {
                lowerCoverageQueue.putIfAbsent(parent, token);
            }
        }
        pumpLowerCoverage();
        return LowerCoverageOutcome.QUEUED;
    }

    private boolean freshLowerCoverageAt(final TileKey parent, final long nowMillis) {
        final PredictionMipCache.Tile exact = mipCache.exact(parent);
        final long validatedAt = exact != null && exact.serverCoverageValidatedAtMillis() > 0L
            ? exact.serverCoverageValidatedAtMillis()
            : mipCache.lowerCoverageValidatedAt(parent);
        return validatedAt > 0L
            && nowMillis >= validatedAt
            && nowMillis - validatedAt <= PredictionTileService.CORRECTION_REUSE_TTL_MS;
    }

    /** Whether the parent can be reconstructed entirely from newer, committed lower-LOD results. */
    public boolean hasFreshLowerCoverage(final TileKey parent, final long nowMillis) {
        return freshLowerCoverageAt(parent, nowMillis);
    }

    /** Test-support only: whether the reduce queues have drained. */
    public boolean lowerCoverageIdleForTest() {
        synchronized (this) {
            return lowerCoverageQueue.isEmpty() && lowerCoverageInFlight.isEmpty();
        }
    }

    private void pumpLowerCoverage() {
        final TileKey key;
        final long token;
        final long generation;
        synchronized (this) {
            if (executors.workers().isShutdown()) {
                lowerCoverageQueue.clear();
                lowerCoverageInFlight.clear();
                return;
            }
            if (!lowerCoverageInFlight.isEmpty() || lowerCoverageQueue.isEmpty()) {
                return;
            }
            final Map.Entry<TileKey, Long> next = lowerCoverageQueue.entrySet().iterator().next();
            key = next.getKey();
            token = next.getValue();
            lowerCoverageQueue.remove(key);
            lowerCoverageInFlight.add(key);
            generation = lowerCoverageGeneration;
        }
        try {
            executors.workers().execute(() -> reduceLowerCoverageAndFinish(key, token, generation));
        } catch (final RejectedExecutionException e) {
            synchronized (this) {
                lowerCoverageInFlight.remove(key);
                lowerCoverageQueue.clear();
            }
        }
    }

    private void reduceLowerCoverageAndFinish(
        final TileKey parent,
        final long token,
        final long generation
    ) {
        PredictionMipCache.Tile reduced = null;
        TileMetadata reducedMetadata = null;
        boolean reducedCommitted = false;
        try {
            final long nowMillis = millisClock.getAsLong();
            if (hasFreshPersistedChildren(parent, token, nowMillis)) {
                reduced = reduceFreshChildren(parent, token, nowMillis);
            }
            if (reduced != null) {
                // I6: the reduce writes the derived plane only. The parent's GPU texture
                // comes from the pyramid scheduling a compose, which re-shades through the same
                // reconstructGrids -> reapplyCachedLayering -> shade seam a cache hit uses. The
                // metadata goes down now so the cursor readouts work without waiting for that
                // compose.
                final DerivedGrid cachedDerived = new DerivedGrid();
                final BaselineGrid cachedGrid = new BaselineGrid(
                    parent.lod(), parent.originBlockX(), parent.originBlockZ()
                );
                reconstructGrids(reduced, cachedGrid, cachedDerived);
                reducedMetadata = new TileMetadata(
                    biomeIds(cachedGrid, null, cachedGrid),
                    surfaceYs(cachedDerived, null, cachedDerived)
                );
            }
        } finally {
            synchronized (this) {
                if (generation == lowerCoverageGeneration && sessionGuard.isCurrent(token)) {
                    if (reduced == null) {
                        missingLowerCoverage.add(parent);
                    } else {
                        mipCache.put(parent, reduced);
                        metadataTiles.put(metadataKey(parent), reducedMetadata);
                        reducedCommitted = true;
                    }
                }
                lowerCoverageInFlight.remove(parent);
            }
            if (reducedCommitted) {
                // Outside the monitor - the markCorrectionDirty order. The pyramid schedules
                // the parent compose from the derived plane just written; the cheap channel
                // admits it as the cache hit it is.
                host.markDirty(parent);
            }
            pumpLowerCoverage();
        }
    }

    /** Checks the complete persisted coverage before spending native work composing any child. */
    private boolean hasFreshPersistedChildren(
        final TileKey parent,
        final long token,
        final long nowMillis
    ) {
        if (parent.lod() <= 0 || !sessionGuard.isCurrent(token)) {
            return false;
        }
        final CorrectionStore store = correctionStore;
        if (store == null) {
            return false;
        }
        for (int childZ = 0; childZ < 2; childZ++) {
            for (int childX = 0; childX < 2; childX++) {
                final TileKey childKey = new TileKey(
                    parent.world(), parent.dimension(), parent.layerId(), parent.lod() - 1,
                    parent.tileX() * 2 + childX, parent.tileZ() * 2 + childZ
                );
                final CorrectionTile correction = store.get(
                    childKey.dimension(), childKey.lod(), childKey.tileX(), childKey.tileZ()
                );
                if (!correction.hasCommittedState()
                    || !correction.isFreshAt(nowMillis, PredictionTileService.CORRECTION_REUSE_TTL_MS)) {
                    if (!hasFreshPersistedChildren(childKey, token, nowMillis)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private PredictionMipCache.Tile reduceFreshChildren(
        final TileKey parent,
        final long token,
        final long nowMillis
    ) {
        if (parent.lod() <= 0 || !sessionGuard.isCurrent(token)) {
            return null;
        }
        final PredictionMipCache.Tile[] children = new PredictionMipCache.Tile[4];
        for (int childZ = 0; childZ < 2; childZ++) {
            for (int childX = 0; childX < 2; childX++) {
                final TileKey childKey = new TileKey(
                    parent.world(), parent.dimension(), parent.layerId(), parent.lod() - 1,
                    parent.tileX() * 2 + childX, parent.tileZ() * 2 + childZ
                );
                final CorrectionStore store = correctionStore;
                final CorrectionTile correction = store == null ? null : store.get(
                    childKey.dimension(), childKey.lod(), childKey.tileX(), childKey.tileZ()
                );
                final PredictionMipCache.Tile child;
                if (correction != null && correction.hasCommittedState()
                    && correction.isFreshAt(nowMillis, PredictionTileService.CORRECTION_REUSE_TTL_MS)) {
                    final Composition composition = composeTile(childKey, token);
                    child = composition == null ? null : composition.tile();
                } else {
                    child = reduceFreshChildren(childKey, token, nowMillis);
                }
                if (child == null) {
                    return null;
                }
                children[childZ * 2 + childX] = child;
            }
        }
        return PredictionMipCache.aggregate(children, parent.lod());
    }


    private static byte[] biomeIds(
        final BaselineGrid grid,
        final CorrectionTile corrections,
        final BaselineGrid correctionGrid
    ) {
        final byte[] biomes = new byte[BaselineGrid.PIXELS * BaselineGrid.PIXELS];
        for (int z = 0; z < BaselineGrid.PIXELS; z++) {
            for (int x = 0; x < BaselineGrid.PIXELS; x++) {
                biomes[z * BaselineGrid.PIXELS + x] = (byte) grid.biomeId[BaselineGrid.index(x, z)];
            }
        }
        if (corrections != null) {
            final PatchCodec.Patch correctionPatch = corrections.copyPatch();
            if (corrections.patchMode() == Proto.PATCH_MODE_RESIDUAL) {
                final byte[] evaluated = correctionPatch.evaluated();
                for (int pixel = 0; pixel < biomes.length; pixel++) {
                    if ((evaluated[pixel >>> 3] & (1 << (pixel & 7))) != 0) {
                        biomes[pixel] = (byte) correctionGrid.biomeId[
                            BaselineGrid.index(pixel & 255, pixel >>> 8)
                        ];
                    }
                }
            }
            for (final PatchCodec.Sample sample : correctionPatch.samples()) {
                if (SurfaceKind.byOrdinal(sample.kind()) == SurfaceKind.UNKNOWN) {
                    final int pixel = sample.pixelIndex();
                    biomes[pixel] = (byte) grid.biomeId[
                        BaselineGrid.index(pixel & 255, pixel >>> 8)
                    ];
                } else {
                    biomes[sample.pixelIndex()] = (byte) sample.biomeId();
                }
            }
        }
        return biomes;
    }

    private static short[] surfaceYs(
        final DerivedGrid derived,
        final CorrectionTile corrections,
        final DerivedGrid correctionDerived
    ) {
        final short[] surfaces = new short[BaselineGrid.PIXELS * BaselineGrid.PIXELS];
        for (int z = 0; z < BaselineGrid.PIXELS; z++) {
            for (int x = 0; x < BaselineGrid.PIXELS; x++) {
                surfaces[z * BaselineGrid.PIXELS + x] =
                    packedSurfaceY(derived.surfaceY[BaselineGrid.index(x, z)]);
            }
        }
        if (corrections != null) {
            final PatchCodec.Patch correctionPatch = corrections.copyPatch();
            if (corrections.patchMode() == Proto.PATCH_MODE_RESIDUAL) {
                final byte[] evaluated = correctionPatch.evaluated();
                for (int pixel = 0; pixel < surfaces.length; pixel++) {
                    if ((evaluated[pixel >>> 3] & (1 << (pixel & 7))) != 0) {
                        surfaces[pixel] = packedSurfaceY(correctionDerived.surfaceY[
                            BaselineGrid.index(pixel & 255, pixel >>> 8)
                        ]);
                    }
                }
            }
            for (final PatchCodec.Sample sample : correctionPatch.samples()) {
                final SurfaceKind sampleKind = SurfaceKind.byOrdinal(sample.kind());
                final int pixel = sample.pixelIndex();
                if (sampleKind == SurfaceKind.UNKNOWN) {
                    surfaces[pixel] = packedSurfaceY(derived.surfaceY[
                        BaselineGrid.index(pixel & 255, pixel >>> 8)
                    ]);
                } else if (sampleKind == SurfaceKind.VOID) {
                    // The wire carries a short-domain sentinel here; the lookup reads back
                    // against BaselineGrid.NO_SURFACE, and a synchronized void column must
                    // surface as "known, no surface" to teleport staging.
                    surfaces[pixel] = BaselineGrid.NO_SURFACE_SHORT;
                } else {
                    surfaces[pixel] = packedSurfaceY(sample.surfaceY());
                }
            }
        }
        return surfaces;
    }

    /**
     * Maps the int-domain surface height onto the packed short plane. {@code (short) NO_SURFACE}
     * is {@code 0} - a perfectly valid Y - so the sentinel is translated, never narrowed.
     */
    private static short packedSurfaceY(final int surfaceY) {
        if (surfaceY == BaselineGrid.NO_SURFACE) {
            return BaselineGrid.NO_SURFACE_SHORT;
        }
        if (surfaceY < Short.MIN_VALUE + 1 || surfaceY > Short.MAX_VALUE) {
            // Only a corrupt/unknown-domain sample can land here; keep it "no surface" rather
            // than wrap it into a plausible-looking height.
            return BaselineGrid.NO_SURFACE_SHORT;
        }
        return (short) surfaceY;
    }

    /**
     * Metadata slot a composition publishes under: the tile's own layer, prediction suffix
     * stripped but the biome-identity suffix kept. Biome tiles therefore own a separate slot
     * from terrain tiles of the same base layer - their terrain-free surfaces would otherwise
     * masquerade as teleport heights whenever they compose last.
     */
    private static TileKey metadataKey(final TileKey key) {
        final String layer = PredictedTileKeys.isPredicted(key)
            ? PredictedTileKeys.realLayerId(key.layerId())
            : key.layerId();
        return new TileKey(
            key.world(), key.dimension(), layer + PredictedTileKeys.SUFFIX,
            key.lod(), key.tileX(), key.tileZ()
        );
    }

    /** Whether the requested layer is a lower-Nether slice plane (the biome-only view). */
    public static boolean isLowerNetherLayer(
        final DimensionId dimension,
        final MapLayer layer
    ) {
        return dimension.equals(DimensionId.NETHER)
            && layer.type().isNetherFloor();
    }


    /**
     * The cache-plane lookup {@link #precheckLookup} returns: everything the sampling branches
     * and the fresh tail need from the pre-sampling section, plus which cache plane - if any -
     * would serve the tile. {@link #cheapFor} reads only {@code cacheServed()}; {@link
     * #precheckTile} wraps the lookup in a {@link CompositionPlan} and materialises the hit.
     */
    private record PrecheckLookup(
        TileKey key,
        long token,
        PredictionViewMode compositionMode,
        MapColorStyle style,
        boolean lowerNetherBiome,
        int netherY,
        int lod,
        int tileOriginX,
        int tileOriginZ,
        long seed,
        int nativeDim,
        CorrectionTile directCorrections,
        boolean directHasServerState,
        long directValidatedAt,
        PredictionMipCache.Tile reusable,
        PredictionBaselineCache.Planes baseline,
        PredictionBaselineCache.Key baselineKey
    ) {
        /** Whether a composition of this tile would be served by a cache plane. */
        boolean cacheServed() {
            return reusable != null || baseline != null;
        }
    }

    /**
     * What one composition runs on: the {@link PrecheckLookup} plus what {@link #precheckTile}
     * materialised from the cache plane it found. A mip hit fills {@link #cached()} with the
     * already complete composition; a baseline hit instead fills the {@code served*} grids
     * (reconstructed planes plus the re-applied quadrant layering) and leaves {@code cached()}
     * null, so both composition shapes run the same fresh tail. {@code baselineKey} stays set
     * on every baseline-eligible tile (hit or miss) and drives publication.
     */
    private record CompositionPlan(
        PrecheckLookup lookup,
        Composition cached,
        BaselineGrid servedGrid,
        DerivedGrid servedDerived,
        QuadrantLayout.Mask servedQuadrantMask,
        PredictionBaselineCache.Planes servedBaseline
    ) {
        TileKey key() {
            return lookup.key();
        }

        long token() {
            return lookup.token();
        }

        PredictionViewMode compositionMode() {
            return lookup.compositionMode();
        }

        MapColorStyle style() {
            return lookup.style();
        }

        boolean lowerNetherBiome() {
            return lookup.lowerNetherBiome();
        }

        int netherY() {
            return lookup.netherY();
        }

        int lod() {
            return lookup.lod();
        }

        int tileOriginX() {
            return lookup.tileOriginX();
        }

        int tileOriginZ() {
            return lookup.tileOriginZ();
        }

        long seed() {
            return lookup.seed();
        }

        int nativeDim() {
            return lookup.nativeDim();
        }

        CorrectionTile directCorrections() {
            return lookup.directCorrections();
        }

        boolean directHasServerState() {
            return lookup.directHasServerState();
        }

        long directValidatedAt() {
            return lookup.directValidatedAt();
        }

        PredictionBaselineCache.Key baselineKey() {
            return lookup.baselineKey();
        }

        boolean end() {
            return PredictionDimensions.isEnd(key().dimension());
        }
    }

    /** Post-sampling overworld products handed to the fresh composition tail. */
    private record OverworldSampled(DerivedGrid derived, QuadrantLayout.Mask quadrantMask) {
    }
}
