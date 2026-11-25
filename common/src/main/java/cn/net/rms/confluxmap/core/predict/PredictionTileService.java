package cn.net.rms.confluxmap.core.predict;

import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.net.ChunkPatchCodec;
import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.net.MapSyncCompatibility;
import cn.net.rms.confluxmap.core.net.PatchCodec;
import cn.net.rms.confluxmap.core.net.Proto;
import cn.net.rms.confluxmap.core.predict.CorrectionStore;
import cn.net.rms.confluxmap.core.predict.CorrectionTile;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.BiomeTileKeys;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.nativepredict.CubiomesContexts;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.core.pyramid.PredictedTileSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Predicted-underlay twin of {@code core.tile.TileService}: a synchronized dirty-tile queue
 * bounded by an in-flight cap of one composition per worker (tiles inside a visible viewport
 * are still picked outward from the viewport center, and user-waited menu-target tiles
 * always first), session-token guarded - same discipline,
 * entirely separate data. Predictions never enter {@code ColumnStore}/{@code
 * RegionDiskCache}; the compose machinery itself (sampling via {@link NativeBaselineSampler},
 * the two plane caches, correction ingest, lower-LOD reduce, and the metadata plane) lives in
 * {@link PredictedTileSource}, which this facade schedules, and results reach the renderer
 * through {@code TileService}'s upload queue via {@link TileService#submitUpload}. Native
 * availability, a known seed, and a supported dimension all gate every request - see {@link
 * PredictionState#predictable} - so a missing seed or a native-load failure degrades to a silent
 * no-op rather than an error anywhere in this class.
 */
public final class PredictionTileService {
    private static final Logger LOGGER = LogManager.getLogger("ConfluxMap/PredictionTiles");

    public enum LowerCoverageState {
        READY,
        PENDING,
        MISSING_OR_STALE
    }

    /** What the e2e gametest asserts about the last closed viewport load (debug timing only). */
    public record ViewportLoadResult(boolean complete, int lod, int tiles, long wallNanos) {
    }

    /** Re-entry freshness window for corrections; expiry never schedules background polling. */
    public static final long CORRECTION_REUSE_TTL_MS = 30L * 60L * 1_000L;
    private final SessionGuard sessionGuard;
    private final PredictionState state;
    private final MapExecutors executors;
    private final TileService uploads;
    private final int maxConcurrentCompositions;
    /** The compose machinery this facade schedules; see the class javadoc for the split. */
    private final PredictedTileSource source;
    /** Debug-gated viewport cold-load aggregation; consulted only while the timing flag is on. */
    private final ViewportLoadTiming viewportTiming = new ViewportLoadTiming();
    /**
     * Debug-gated enqueue timestamps feeding the scheduling-delay stat; only ever populated
     * while the timing flag is on, and pruned alongside the dirty queue.
     */
    private final Map<TileKey, Long> queuedAtNanos = new HashMap<>();
    /** Debug-gated first-visible marker state: the marker logs once per open window. */
    private boolean firstVisibleLogged;
    /** Debug-gated outcome of the last closed viewport load; the e2e gametest asserts on it. */
    private volatile ViewportLoadResult lastViewportLoadForTest;
    /** Finished tiles' six-stage wall vectors (debug timing only); benchmark harness seam. */
    private final Map<TileKey, long[]> tileOverworldStageNanosForTest = new HashMap<>();

    /**
     * Test-only override of the factory {@link #admitWave} builds members' sampler through; null
     * in production. Package-private so PredictionTileServiceTest can pin wave formation against
     * a recording fake - the batch seam is otherwise unobservable from the service's public surface.
     * The predicted source reads the same factory (through a supplier) for its own compositions,
     * so one assignment covers both dispatch and compose.
     */
    volatile PredictedTileSource.WaveSamplerFactory waveSamplerFactoryForTest;

    /**
     * Test-only observation of staged wave admission shape: the member count of every staged wave
     * admitted this session, in admission order, CPU waves included. A lone staged candidate keeps
     * the retained single-shot path and records {@code 1}. Recorded only while a wave sampler
     * factory is installed (tests do; production never does, so the list stays empty there).
     * Cleared on session change.
     */
    final List<Integer> admittedWaveSizesForTest = new ArrayList<>();

    /** Appends to {@link #admittedWaveSizesForTest} only when the test wave sampler is installed. */
    private void noteWaveAdmissionForTest(final int size) {
        if (waveSamplerFactoryForTest != null) {
            admittedWaveSizesForTest.add(size);
        }
    }

    /** Dispatch tiers, lowest first: user-waited, visible viewport, padded ring, background. */
    private static final int TIER_URGENT = 0;
    private static final int TIER_VISIBLE = 1;
    private static final int TIER_RING = 2;
    private static final int TIER_BACKGROUND = 3;

    /** Guarded by {@code this}: tiles waiting to be composed, with the session token that requested them. */
    private final Map<TileKey, Long> dirty = new HashMap<>();
    /** Guarded by {@code this}: tiles currently being composed on a worker. */
    private final Set<TileKey> inFlight = new HashSet<>();
    /**
     * Guarded by {@code this}: per-wave capacity reservations, keyed by wave identity. A GPU wave
     * holds its whole slot group until its LAST member finishes, so staggered completions cannot
     * trickle singleton admissions into the wave's capacity. The array is {remaining, held}:
     * members still expected to reach {@code finishAndReport}, and members already finished whose
     * slot stays reserved until the record releases.
     */
    private final Map<WaveComposer, int[]> waveReservations = new IdentityHashMap<>();
    /**
     * Guarded by {@code this}: queued tiles a map action is actively waiting on (a right-click
     * menu target). Dispatched before the viewport center-out order; the flag is consumed by
     * the composition that finishes the tile.
     */
    private final Set<TileKey> urgent = new HashSet<>();
    /** Prediction variants requested or uploaded at least once this session. */
    private final Set<TileKey> requestedTiles = new HashSet<>();
    /**
     * Test-only override of the effective serving-engine snapshot; null in production. Package-
     * private so the baseline-identity tests can flip the backend the way a device loss would.
     * The predicted source reads the same override (through a supplier) when it keys entries.
     */
    volatile IntSupplier servingEngineForTest;
    /** Guarded by {@code this}: invalidates compositions started before a manual/session reload. */
    private volatile long reloadGeneration;
    /**
     * Guarded by {@code this}: a reload dropped every cache, so the next viewport change must
     * schedule its tiles regardless of reduction-cache state; consumed by the first sweep.
     */
    private boolean reloadAwaitingViewport;

    /** Latest fullscreen viewport; visible predictions are scheduled outward from its center. */
    private ViewportRect viewport;

    private volatile int viewpointX;
    private volatile int viewpointZ;

    public PredictionTileService(
        final SessionGuard sessionGuard,
        final PredictionState state,
        final MapExecutors executors,
        final TileService uploads
    ) {
        this(sessionGuard, state, executors, uploads, System::currentTimeMillis);
    }

    public PredictionTileService(
        final SessionGuard sessionGuard,
        final PredictionState state,
        final MapExecutors executors,
        final TileService uploads,
        final LongSupplier millisClock
    ) {
        this.sessionGuard = sessionGuard;
        this.state = state;
        this.executors = executors;
        this.uploads = uploads;
        this.maxConcurrentCompositions = Math.max(1, executors.workerCount());
        this.source = new PredictedTileSource(
            sessionGuard, state, executors, uploads, millisClock,
            uploads.realCoverageMask(),
            new PredictedTileSource.Host() {
                @Override
                public void markDirty(final TileKey key, final long token) {
                    PredictionTileService.this.markDirty(key, token);
                }

                @Override
                public void markBiomeDirtyIfRequested(final TileKey key, final long token) {
                    PredictionTileService.this.markBiomeDirtyIfRequested(key, token);
                }

                @Override
                public long reloadGeneration() {
                    return reloadGeneration;
                }
            },
            () -> waveSamplerFactoryForTest,
            () -> servingEngineForTest
        );
        uploads.bindRealCoverageListener(this::onRealCoverageChanged);
        uploads.bindPredictedUploadReloader(this::requestTile);
    }

    private void onRealCoverageChanged(final TileKey realKey) {
        final SessionGuard.Session session = sessionGuard.current();
        final MapLayer layer;
        try {
            layer = MapLayer.parse(BiomeTileKeys.realLayerId(realKey.layerId()));
        } catch (final IllegalArgumentException e) {
            return;
        }
        if (!session.active()
            || !realKey.world().equals(session.world())
            || !realKey.dimension().equals(session.dimension())) {
            return;
        }
        boolean queued = false;
        synchronized (this) {
            if (PredictedTileSource.isLowerNetherLayer(realKey.dimension(), layer)) {
                queueRealCoverageRefresh(
                    PredictedTileKeys.toPredicted(BiomeTileKeys.toBiome(realKey)),
                    session.token()
                );
                queued = true;
            } else if (layer.equals(PredictionDimensions.layer(session.dimension()))) {
                queueRealCoverageRefresh(PredictedTileKeys.toPredicted(realKey), session.token());
                queueRealCoverageRefresh(
                    PredictedTileKeys.toPredicted(BiomeTileKeys.toBiome(realKey)), session.token()
                );
                queued = true;
            }
        }
        if (queued) {
            pump();
        }
    }

    /** Caller must hold the monitor. */
    private void queueRealCoverageRefresh(final TileKey key, final long token) {
        source.invalidateCachedTileAndAncestors(key);
        if (requestedTiles.contains(key)) {
            source.markRealCoverageStale(key);
            if (viewport != null && viewport.contains(key)) {
                dirtyPut(key, token);
            }
        }
    }

    public void bindCorrectionStore(final CorrectionStore store) {
        source.bindCorrectionStore(store);
    }

    public void bindDaylightModel(final DaylightModel model) {
        source.bindDaylightModel(model);
    }

    public void setMapColorStyle(final MapColorStyle style) {
        source.setMapColorStyle(style);
    }

    public void setVoidColumnColor(final ConfluxConfig.VoidColumnColor color) {
        source.setVoidColumnColor(color);
    }

    public SyncedMaterialPalette syncedMaterials() {
        return source.syncedMaterials();
    }

    public void setViewMode(final PredictionViewMode mode) {
        final PredictionViewMode nextMode = mode == null ? PredictionViewMode.EVERYWHERE : mode;
        final SessionGuard.Session session = sessionGuard.current();
        synchronized (this) {
            if (!source.beginViewModeChange(nextMode, requestedTiles)) {
                return;
            }
            if (viewport != null && session.active()
                && viewport.dimension().equals(session.dimension())) {
                for (final TileKey key : source.viewModeStaleSnapshot()) {
                    if (viewport.contains(key)) {
                        dirtyPut(key, session.token());
                    }
                }
            }
        }
        pump();
    }

    /**
     * Server feature gate for the prediction underlay. When the companion forbids prediction,
     * every composition and cache read resolves to {@link PredictionViewMode#VISITED_ONLY}, which
     * emits no predicted pixels: the underlay vanishes while the locally captured REAL layer and
     * the upload queue keep working. The supplier stays {@code () -> true} on the common side;
     * only the client wires the companion policy in.
     */
    public void setServerPolicyAllowsPrediction(final BooleanSupplier allowed) {
        source.setServerPolicyAllowsPrediction(allowed);
    }

    public void setMapQuality(final ConfluxConfig.MapQuality quality) {
        if (quality != null) {
            setCacheLimit(quality.predictionTileCacheLimit());
        }
    }

    /**
     * Applies a MapQuality tier: the tier's tile count stays the input and translates 1:1 into
     * per-entry byte budgets sized on the measured per-entry cost - the sample worst case and
     * the uncorrected derived entry, separate per plane (Decision 1 + 2, Deviation 7). The
     * legacy 256-entry sample clamp is gone, so the 512/1024 tiers pass through unscaled.
     */
    public void setCacheLimit(final int limit) {
        source.setCacheLimit(limit);
    }

    long cacheLimitForTest() {
        return source.cacheBudgetForTest();
    }

    public PredictionViewMode viewMode() {
        return source.viewMode();
    }

    /**
     * Composes one immutable CPU tile under an explicit view mode without mutating the visible
     * viewport, GPU upload queue, metadata cache, or the globally selected prediction mode.
     */
    public CompletableFuture<int[]> snapshotTile(
        final TileKey key,
        final PredictionViewMode mode
    ) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!session.active()
            || !key.world().equals(session.world())
            || !key.dimension().equals(session.dimension())) {
            return CompletableFuture.failedFuture(new CancellationException("Map session changed"));
        }
        return CompletableFuture.supplyAsync(() -> {
            final PredictedTileSource.Composition composition = source.composeTile(
                key, session.token(), mode, source.netherBiomeY()
            );
            if (composition == null) {
                return null;
            }
            return composition.update().argbPixels();
        }, executors.workers());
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
        return source.applyRegionCorrection(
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
        return source.applyRegionCorrection(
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
        return source.applyRegionCorrection(
            dimension, lod, slice, patch, patchMode, baselineProfile, validatedAtMillis,
            correctionProfile
        );
    }

    public boolean validateRegionCorrection(
        final String dimension,
        final int lod,
        final ChunkRegionSlice slice,
        final long revision,
        final long validatedAtMillis
    ) {
        return source.validateRegionCorrection(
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
        return source.validateRegionCorrection(
            dimension, lod, slice, revision, validatedAtMillis, correctionProfile
        );
    }

    public boolean invalidateRegionCorrection(
        final String dimension, final int lod, final ChunkRegionSlice slice
    ) {
        return source.invalidateRegionCorrection(dimension, lod, slice);
    }

    public boolean applyCorrection(
        final CorrectionStore.Key key,
        final long revision,
        final byte[] presence,
        final PatchCodec.Patch patch,
        final long validatedAtMillis
    ) {
        return source.applyCorrection(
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
        return source.applyCorrection(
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
        return source.applyCorrection(
            key, revision, presence, patch, patchMode, baselineProfile, validatedAtMillis,
            correctionProfile
        );
    }

    /** Validates an unchanged committed correction snapshot. */
    public boolean validateCorrection(
        final CorrectionStore.Key key,
        final long revision,
        final byte[] presence,
        final long validatedAtMillis
    ) {
        return source.validateCorrection(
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
        return source.validateCorrection(
            key, revision, presence, validatedAtMillis, correctionProfile
        );
    }

    /** Records uncommitted scan progress without replacing or recomposing the drawable snapshot. */
    public boolean applyPartialCorrection(
        final CorrectionStore.Key key,
        final byte[] presence,
        final PatchCodec.Patch patch
    ) {
        return source.applyPartialCorrection(key, presence, patch);
    }

    /** Invalidates correction freshness and every derived mip while keeping the uploaded tile visible. */
    public boolean invalidateCorrectionValidation(final CorrectionStore.Key key) {
        return source.invalidateCorrectionValidation(key);
    }

    /** Applies one server invalidation batch without rewriting the persistent journal per tile. */
    public boolean invalidateCorrectionValidations(final Collection<CorrectionStore.Key> keys) {
        return source.invalidateCorrectionValidations(keys);
    }

    /** Main thread, from the session tracker: forget every queued/in-flight predicted tile, and invalidate cached native contexts. */
    public void onSessionChanged(final SessionGuard.Session session) {
        synchronized (this) {
            reloadGeneration++;
            // The ending session's armed reload resweep must not leak into the new world's
            // first viewport: that sweep belongs to the session that requested it.
            reloadAwaitingViewport = false;
            dirty.clear();
            queuedAtNanos.clear();
            urgent.clear();
            requestedTiles.clear();
            source.clearCachedState();
            // A stale record would pin capacity for waves whose members may never matter again;
            // their in-flight members still release their own slots on the way out.
            waveReservations.clear();
            admittedWaveSizesForTest.clear();
        }
        CubiomesContexts.bumpEpoch();
    }

    /**
     * Drops every queued/uploaded prediction and invalidates native contexts. Visible tiles are
     * requested again by the next map render, making this a clean diagnostic reload without
     * touching real-map tiles or persisted server corrections.
     */
    public void reloadAll() {
        final SessionGuard.Session session = sessionGuard.current();
        synchronized (this) {
            reloadGeneration++;
            // Reload drops every reduction cache; resident-texture tiles then get neither a
            // cache entry nor a missing-texture retry - only the next viewport sweep
            // reschedules them.
            reloadAwaitingViewport = true;
            dirty.clear();
            queuedAtNanos.clear();
            urgent.clear();
            source.clearCachedState();
            // Same ledger reset as onSessionChanged: reloadAll purges the queue, so held wave
            // reservations must not outlive the work they were reserved for.
            waveReservations.clear();
            admittedWaveSizesForTest.clear();
            if (session.active()) {
                for (final TileKey key : inFlight) {
                    if (key.world().equals(session.world()) && key.dimension().equals(session.dimension())) {
                        dirtyPut(key, session.token());
                    }
                }
            }
        }
        uploads.discardUploads(PredictedTileKeys::isPredicted);
        CubiomesContexts.bumpEpoch();
        pump();
    }

    /** Where the viewer currently is, for dirty-tile composition priority (mirrors {@code TileService#setViewpoint}). */
    public void setViewpoint(final int blockX, final int blockZ) {
        viewpointX = blockX;
        viewpointZ = blockZ;
    }

    /** Updates the debounced Y used by the live Nether current-layer biome plane. */
    public void setNetherBiomeY(final int blockY) {
        final SessionGuard.Session session = sessionGuard.current();
        synchronized (this) {
            if (!source.updateNetherBiomeY(blockY)) {
                return;
            }
            for (final TileKey key : requestedTiles) {
                if (isCurrentNetherBiomeKey(key)) {
                    source.invalidateCachedTileAndAncestors(key);
                    dirtyPut(key, session.token());
                }
            }
        }
        pump();
    }

    /** Recompose selected-source tiles after the player's local-authority boundary moves. */
    public void refreshLiveCoverage() {
        final SessionGuard.Session session = sessionGuard.current();
        if (!session.active()) {
            return;
        }
        synchronized (this) {
            for (final TileKey key : requestedTiles) {
                if (key.world().equals(session.world())
                    && key.dimension().equals(session.dimension())) {
                    queueRealCoverageRefresh(key, session.token());
                }
            }
        }
        pump();
    }

    /**
     * Called once per frame by the fullscreen map with the exact range of predicted tiles it's
     * about to draw; prunes any queued request outside that rect (a 1-tile pad beyond it is kept,
     * so a tile that's about to be scrolled into view isn't discarded and immediately
     * re-requested) or at a different LOD/dimension - e.g. after a zoom change, stale requests
     * for the previous LOD are dropped rather than wastefully composed.
     */
    public void setViewport(
        final DimensionId dimension, final int lod, final int minTileX, final int maxTileX, final int minTileZ, final int maxTileZ
    ) {
        final ViewportRect rect = new ViewportRect(dimension, lod, minTileX, maxTileX, minTileZ, maxTileZ);
        final SessionGuard.Session session = sessionGuard.current();
        ViewportLoadTiming.Summary closedViewportLoad = null;
        synchronized (this) {
            final boolean changed = !rect.equals(viewport);
            viewport = rect;
            dirty.keySet().removeIf(key -> {
                if (rect.containsPadded(key)) {
                    return false;
                }
                urgent.remove(key);
                return true;
            });
            source.pruneMetadata(key -> rect.containsPadded(key));
            if (!queuedAtNanos.isEmpty()) {
                queuedAtNanos.keySet().removeIf(key ->
                    !dirty.containsKey(key) && !inFlight.contains(key));
            }
            if (debugTimingEnabled() && viewportTiming.active()) {
                // A viewport move can leave the open window with nothing pending (its tiles
                // pruned, none in flight) and no later finish to run the close check.
                closedViewportLoad = viewportTiming.closeIfIdle(
                    viewportTimingIdle(viewportTiming.windowRect()), System.nanoTime()
                );
            }
            if (changed && session.active() && dimension.equals(session.dimension()) && lod > 0) {
                final MapLayer predictedLayer = PredictionDimensions.layer(dimension);
                if (predictedLayer == null) {
                    return;
                }
                // A reload armed a resweep: its reduction caches are gone, so the cache
                // gate below would leave resident-texture tiles unscheduled forever.
                final boolean fullResweep = reloadAwaitingViewport;
                reloadAwaitingViewport = false;
                final String layer = predictedLayer.cacheId();
                for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
                    for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
                        final TileKey key = new TileKey(
                            session.world(), dimension, layer + PredictedTileKeys.SUFFIX,
                            lod, tileX, tileZ
                        );
                        if (fullResweep || source.hasLowerCoverageEntry(key)) {
                            dirtyPut(key, session.token());
                        }
                    }
                }
            }
            if (changed && session.active() && dimension.equals(session.dimension())) {
                for (final TileKey key : source.viewModeStaleSnapshot()) {
                    if (rect.contains(key)) {
                        dirtyPut(key, session.token());
                    }
                }
                for (final TileKey key : source.realCoverageStaleSnapshot()) {
                    if (rect.contains(key)) {
                        dirtyPut(key, session.token());
                    }
                }
            }
        }
        logViewportLoad(closedViewportLoad);
        pump();
    }

    /**
     * Schedules low-priority preloading for the 1-tile outer ring around the current visible viewport.
     * Safe to call after visible tiles are bound/requested.
     */
    public void preloadViewportPaddedRing() {
        preloadViewportPaddedRing(null);
    }

    /**
     * Schedules low-priority preloading for the 1-tile outer ring around the current visible viewport,
     * targeting the specified layer namespace (or the dimension's default predicted layer when null).
     */
    public void preloadViewportPaddedRing(final String targetLayerId) {
        final SessionGuard.Session session = sessionGuard.current();
        final ViewportRect rect;
        synchronized (this) {
            rect = viewport;
            if (rect == null || !session.active() || !rect.dimension().equals(session.dimension())
                || !state.predictable(rect.dimension())) {
                return;
            }
            final String layer;
            if (targetLayerId != null && !targetLayerId.isEmpty()) {
                layer = targetLayerId;
            } else {
                final MapLayer predictedLayer = PredictionDimensions.layer(rect.dimension());
                if (predictedLayer == null) {
                    return;
                }
                layer = predictedLayer.cacheId();
            }
            final String predictedLayerId = layer.endsWith(PredictedTileKeys.SUFFIX)
                ? layer
                : layer + PredictedTileKeys.SUFFIX;
            for (int tileZ = rect.minTileZ() - 1; tileZ <= rect.maxTileZ() + 1; tileZ++) {
                for (int tileX = rect.minTileX() - 1; tileX <= rect.maxTileX() + 1; tileX++) {
                    if (rect.contains(tileX, tileZ)) {
                        continue;
                    }
                    final TileKey key = new TileKey(
                        session.world(), rect.dimension(), predictedLayerId,
                        rect.lod(), tileX, tileZ
                    );
                    // Called every frame: a ring tile that already composed at this LOD has
                    // nothing left to prefetch. Without this check the whole ring would be
                    // recomposed (and re-uploaded) once per frame, which is exactly the kind of
                    // background load that starves the visible tiles.
                    if (dirty.containsKey(key) || inFlight.contains(key)
                        || source.planarCacheCovers(key)) {
                        continue;
                    }
                    dirtyPut(key, session.token());
                }
            }
        }
        pump();
    }

    /** Clears fullscreen ordering after the screen closes. */
    public void clearViewport() {
        synchronized (this) {
            viewport = null;
            source.clearMetadata();
        }
        pump();
    }

    /**
     * Predicted biome at one visible fullscreen-map pixel, using the same LOD sample that produced
     * the rendered tile. Returns empty until that tile has composed, when prediction is hidden at
     * the pixel, or when the requested dimension is not the active predictable session.
     */
    public OptionalInt predictedBiomeAt(
        final DimensionId dimension,
        final int lod,
        final int blockX,
        final int blockZ
    ) {
        return predictedBiomeAt(
            dimension, PredictionDimensions.layer(dimension), lod, blockX, blockZ
        );
    }

    /**
     * Predicted biome on the requested fullscreen layer, including Nether height planes. The
     * answer prefers the layer's own metadata slot and falls back to the biome-identity tile's
     * slot, so a cursor readout works in the biome view even though only its cheap biome tiles
     * (never the terrain twins) composed there.
     */
    /** Received server terrain only. The seed baseline has no evaluated coverage bits. */
    public byte[] synchronizedCoverage(final TileKey key) {
        return source.synchronizedCoverage(key);
    }

    public OptionalInt predictedBiomeAt(
        final DimensionId dimension,
        final MapLayer layer,
        final int lod,
        final int blockX,
        final int blockZ
    ) {
        final PixelLookup lookup = visiblePixelLookup(
            dimension, layer, lod, blockX, blockZ
        );
        if (lookup == null) {
            return OptionalInt.empty();
        }
        final PredictedTileSource.TileMetadata metadata;
        synchronized (this) {
            final PredictedTileSource.TileMetadata own = source.metadata(lookup.key());
            metadata = own != null
                ? own
                : source.metadata(BiomeTileKeys.toBiome(lookup.key()));
        }
        if (metadata == null) {
            // GPU textures can outlive viewport metadata. Rehydrate the biome tile lazily when
            // the cursor returns to it; its composition is the cheap terrain-free one, and
            // requestTile is idempotent while a composition is queued/running.
            requestTile(BiomeTileKeys.toBiome(lookup.requestKey()));
            return OptionalInt.empty();
        }
        return OptionalInt.of(Byte.toUnsignedInt(metadata.biomes()[lookup.pixel()]));
    }

    /** Predicted highest surface block at the same visible pixel used by the underlay. */
    public OptionalInt predictedSurfaceYAt(
        final DimensionId dimension,
        final int lod,
        final int blockX,
        final int blockZ
    ) {
        return surfaceLookupAt(dimension, lod, blockX, blockZ, false).surfaceY();
    }

    /**
     * Predicted ground at one visible fullscreen-map pixel, distinguishing a composed void
     * column ({@code known} with no surface Y) from a tile that has not composed yet. A
     * missing tile is queued ahead of the viewport order, because a map action is waiting on
     * it.
     */
    public ColumnStore.SurfaceLookup predictedSurfaceAt(
        final DimensionId dimension,
        final int lod,
        final int blockX,
        final int blockZ
    ) {
        return surfaceLookupAt(dimension, lod, blockX, blockZ, true);
    }

    private ColumnStore.SurfaceLookup surfaceLookupAt(
        final DimensionId dimension,
        final int lod,
        final int blockX,
        final int blockZ,
        final boolean urgentRequest
    ) {
        final PixelLookup lookup = visiblePixelLookup(dimension, lod, blockX, blockZ);
        if (lookup == null) {
            return ColumnStore.SurfaceLookup.UNKNOWN;
        }
        final PredictedTileSource.TileMetadata metadata;
        synchronized (this) {
            metadata = source.metadata(lookup.key());
        }
        if (metadata == null) {
            if (urgentRequest) {
                requestTileUrgently(lookup.key());
            } else {
                requestTile(lookup.key());
            }
            return ColumnStore.SurfaceLookup.UNKNOWN;
        }
        final int surfaceY = metadata.surfaceYAt(lookup.pixel());
        return surfaceY == BaselineGrid.NO_SURFACE
            ? new ColumnStore.SurfaceLookup(true, OptionalInt.empty())
            : new ColumnStore.SurfaceLookup(true, OptionalInt.of(surfaceY));
    }

    /**
     * For a predicted tile that's visible but has never been composed. The authoritative
     * availability gate (native library loaded, seed known, dimension supported) lives in {@link
     * #composeTile} rather than here - {@link cn.net.rms.confluxmap.mc.render.TileTextureManager}
     * only ever routes here for a key {@code FullscreenMapScreen} already decided prediction is
     * active for, and keeping this method's own check to just the session match makes the
     * dirty-queue/viewport-pruning behavior independently testable without a loaded native
     * library (see {@code PredictionTileServiceTest}).
     */
    public void requestTile(final TileKey key) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!key.world().equals(session.world()) || !key.dimension().equals(session.dimension())) {
            return;
        }
        synchronized (this) {
            requestedTiles.add(key);
            // The renderer retries a missing texture every frame. Keep that retry idempotent so
            // one slow native composition cannot continuously requeue itself.
            if (dirty.containsKey(key) || inFlight.contains(key)) {
                return;
            }
            dirtyPut(key, session.token());
        }
        pump();
    }

    /**
     * Queues one tile a map action is actively waiting on - a right-click menu target whose
     * surface height gates teleport - ahead of the viewport and background order. Idempotent
     * while queued or in flight, exactly like {@link #requestTile}; the urgent flag is consumed
     * by the composition that finishes the tile.
     */
    public void requestTileUrgently(final TileKey key) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!key.world().equals(session.world()) || !key.dimension().equals(session.dimension())) {
            return;
        }
        synchronized (this) {
            requestedTiles.add(key);
            urgent.add(key);
            if (dirty.containsKey(key) || inFlight.contains(key)) {
                return;
            }
            dirtyPut(key, session.token());
        }
        pump();
    }

    /**
     * Whether the composition last uploaded for {@code key} still matches the state it was
     * composed under. A predicted tile's pixels are transparent exactly where real data won at
     * compose time; once real coverage (or the view mode) changes under it, that mask overstates
     * prediction until a recompose lands - and only the current viewport's LOD recomposes. The
     * frame planner consults this to order the planes: a current tile draws above the real one,
     * a stale one below it, so real data always wins where it exists.
     */
    public boolean compositionCurrent(final TileKey key) {
        return source.compositionCurrent(key);
    }

    private void markBiomeDirtyIfRequested(final TileKey key, final long token) {
        synchronized (this) {
            if (!requestedTiles.contains(key)) {
                return;
            }
        }
        markDirty(key, token);
    }

    private void markDirty(final TileKey key, final long token) {
        synchronized (this) {
            dirtyPut(key, token);
            if (inFlight.contains(key)) {
                return;
            }
        }
        pump();
    }

    /**
     * Caller must hold the monitor. Every enqueue into the dirty queue goes through here so
     * the debug scheduling-delay stat can stamp the enqueue time in one place; without the
     * timing flag the map stays empty and dispatches report no scheduling delay.
     */
    private void dirtyPut(final TileKey key, final long token) {
        dirty.put(key, token);
        if (debugTimingEnabled()) {
            queuedAtNanos.put(key, System.nanoTime());
        }
    }

    private void pump() {
        final boolean timing = debugTimingEnabled();
        while (true) {
            final Runnable dispatch;
            synchronized (this) {
                // The ledger holds back only slots whose member already finished; the wave's
                // unfinished members still count through inFlight. Summing the whole reservation
                // here would double-count them and pin slots no wave owns.
                final int capacity = maxConcurrentCompositions - inFlight.size() - reservedWaveSlots();
                if (capacity <= 0 || dirty.isEmpty()) {
                    return;
                }
                dispatch = admit(capacity, timing);
                if (dispatch == null) {
                    return;
                }
            }
            // Submission only: a caller thread never waits on workers, wave-mates included.
            dispatch.run();
        }
    }

    /**
     * Caller must hold the monitor and pass the free composition slots. One admission step,
     * always starting from the globally best queued tile so dispatch priority is unchanged: a
     * whole wave when that tile is staged-eligible and same-group tiles fit the room, otherwise
     * one legacy tile. Wave admission never splits a wave - whatever fits the room now IS the
     * wave, the rest waits for the next pump as a future wave.
     */
    private Runnable admit(final int capacity, final boolean timing) {
        final TileKey best = nearestDirty();
        if (best == null) {
            return null;
        }
        if (stagedWaveCandidate(best)) {
            final int room = Math.min(capacity, WaveComposer.WAVE_CAP);
            final int lod = best.lod();
            final String layerId = best.layerId();
            final List<TileKey> group = new ArrayList<>(room);
            group.add(best);
            while (group.size() < room) {
                // Keys leave dirty only at admission below; without the exclusion nearestDirty re-picks the seed.
                final TileKey member = nearestDirty(
                    key -> !group.contains(key) && stagedWaveCandidate(key)
                        && key.lod() == lod && key.layerId().equals(layerId)
                );
                if (member == null) {
                    break;
                }
                group.add(member);
            }
            if (group.size() > 1) {
                return admitWave(group, timing);
            }
            // A lone staged candidate is a degenerate wave: keep the retained single-shot path.
            noteWaveAdmissionForTest(1);
        }
        return admitSingle(best, timing);
    }

    /** Caller must hold the monitor; {@code key} is still queued in {@code dirty}. */
    private Runnable admitSingle(final TileKey key, final boolean timing) {
        final long token = dirty.remove(key);
        final long generation = reloadGeneration;
        final long netherGeneration = source.netherBiomeGeneration();
        final int netherY = source.netherBiomeY();
        inFlight.add(key);
        if (timing) {
            noteTimingDispatch(key);
        }
        return () -> submitSingle(key, token, generation, netherGeneration, netherY);
    }

    /** Caller must hold the monitor; every key is still queued in {@code dirty}. */
    private Runnable admitWave(final List<TileKey> group, final boolean timing) {
        final int size = group.size();
        final long generation = reloadGeneration;
        final long netherGeneration = source.netherBiomeGeneration();
        final int netherY = source.netherBiomeY();
        final long token = sessionGuard.current().token();
        final long[] memberTokens = new long[size];
        final int[] originX = new int[size];
        final int[] originZ = new int[size];
        for (int i = 0; i < size; i++) {
            final TileKey key = group.get(i);
            memberTokens[i] = dirty.remove(key);
            originX[i] = key.originBlockX();
            originZ[i] = key.originBlockZ();
            inFlight.add(key);
            if (timing) {
                noteTimingDispatch(key);
            }
        }
        final TileKey any = group.get(0);
        final PredictedTileSource.WaveSamplerFactory waveSamplerFactory = waveSamplerFactoryForTest;
        final BaselineSampler sampler = waveSamplerFactory != null
            ? waveSamplerFactory.create(
                state.mcVersion(), state.seed(), PredictionDimensions.nativeDim(any.dimension()),
                state.cubiomesFlags(any.dimension())
            )
            : new NativeBaselineSampler(
                state.mcVersion(), state.seed(), PredictionDimensions.nativeDim(any.dimension()),
                state.cubiomesFlags(any.dimension())
            );
        final WaveComposer.BatchDispatch batch;
        if (waveSamplerFactory != null) {
            batch = sampler instanceof WaveComposer.BatchDispatch dispatch ? dispatch : null;
        } else {
            // CPU backend or an unavailable/refusal-latched engine admits a null seam: a live
            // one would serialize refusal repairs onto the leader thread.
            batch = GpuBackend.batchDispatchAvailable()
                ? (WaveComposer.BatchDispatch) sampler
                : null;
        }
        final WaveComposer wave = new WaveComposer(
            size,
            () -> !isCompositionCurrent(generation, token),
            sampler,
            state.seed(),
            state.mcVersion(),
            timing,
            any.lod(),
            originX,
            originZ,
            batch
        );
        final List<TileKey> keys = List.copyOf(group);
        noteWaveAdmissionForTest(size);
        if (batch != null) {
            // GPU wave: hold the whole group's slots against mid-wave singleton admissions until
            // the last member finishes. CPU waves keep today's per-member release behavior.
            waveReservations.put(wave, new int[] {size, 0});
        }
        return () -> submitWave(wave, keys, memberTokens, generation, netherGeneration, netherY);
    }

    private void submitSingle(
        final TileKey key, final long token, final long generation, final long netherGeneration, final int netherY
    ) {
        try {
            executors.workers().execute(
                () -> composeAndFinish(key, token, generation, netherGeneration, netherY)
            );
        } catch (final RejectedExecutionException shuttingDown) {
            synchronized (this) {
                inFlight.remove(key);
            }
        }
    }

    private void submitWave(
        final WaveComposer wave,
        final List<TileKey> keys,
        final long[] memberTokens,
        final long generation,
        final long netherGeneration,
        final int netherY
    ) {
        int submitted = 0;
        try {
            for (int i = 0; i < keys.size(); i++) {
                final int index = i;
                final TileKey key = keys.get(i);
                final long token = memberTokens[index];
                executors.workers().execute(
                    () -> composeWaveMemberAndFinish(
                        wave, index, key, token, generation, netherGeneration, netherY
                    )
                );
                submitted++;
            }
        } catch (final RejectedExecutionException shuttingDown) {
            // Free the members already queued on the wave's barriers, then drop the tiles that
            // never got a worker; submitted members release their own slots on the way out.
            wave.dissolve();
            synchronized (this) {
                for (int i = submitted; i < keys.size(); i++) {
                    inFlight.remove(keys.get(i));
                }
                final int[] reservation = waveReservations.get(wave);
                if (reservation != null) {
                    // The never-submitted members held their slots through inFlight, freed by the
                    // removals above; the record now owes exactly the submissions the pool
                    // accepted, which is none on a shut-down pool - drop the record outright.
                    if (submitted == 0) {
                        waveReservations.remove(wave);
                    } else {
                        reservation[0] = submitted;
                    }
                }
            }
        }
    }

    /**
     * Caller must hold the monitor: one wave member finished, so its composition slot moves from
     * {@code inFlight} into the wave's reservation. The slot only returns to the free pool when
     * the LAST member finishes - a staggered finish must not admit a singleton into the wave's
     * capacity. A missing record (CPU wave, or a session change already dropped the ledger) has
     * nothing to hold.
     */
    private void releaseWaveMemberSlot(final WaveComposer wave) {
        final int[] reservation = waveReservations.get(wave);
        if (reservation == null) {
            return;
        }
        reservation[0]--;
        reservation[1]++;
        if (reservation[0] == 0) {
            waveReservations.remove(wave);
        }
    }

    /**
     * Whether a dirty tile belongs to a staged overworld wave: the six-stage skeleton only
     * serves seeded, non-superflat Overworld terrain tiles of one layer and LOD. Everything
     * else (biome view, Nether, End, superflat, unseeded) keeps the legacy single-shot path;
     * the per-member precheck re-validates all of this at compose time.
     */
    private boolean stagedWaveCandidate(final TileKey key) {
        if (!key.dimension().equals(DimensionId.OVERWORLD) || BiomeTileKeys.isBiome(key)) {
            return false;
        }
        if (source.isSuperflat(key.dimension()) || !state.predictable(key.dimension())) {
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

    /** Whether a composition admitted at {@code generation}/{@code token} may still sample and upload. */
    private boolean isCompositionCurrent(final long generation, final long token) {
        synchronized (this) {
            if (generation != reloadGeneration) {
                return false;
            }
        }
        return sessionGuard.isCurrent(token);
    }

    /**
     * Tier of one queued tile; caller must hold the monitor. Only the visible viewport earns
     * worker slots ahead of everything else - the ring and background tiers are prefetch.
     */
    private int dispatchTier(final TileKey key) {
        if (urgent.contains(key)) {
            return TIER_URGENT;
        }
        final ViewportRect activeViewport = viewport;
        if (activeViewport == null) {
            return TIER_BACKGROUND;
        }
        if (activeViewport.contains(key)) {
            return TIER_VISIBLE;
        }
        return activeViewport.containsPadded(key) ? TIER_RING : TIER_BACKGROUND;
    }

    /**
     * Caller must hold the monitor. Dispatch tiers stay strict - 0 = user-waited (menu
     * target), 1 = visible viewport, 2 = padded ring around visible viewport,
     * 3 = background - and each tier keeps its own order: menu targets row-major,
     * viewport and ring tiles outward from the viewport center, background tiles
     * viewpoint-nearest first. Row-major breaks equal-distance ties so the pick never
     * depends on {@code dirty}'s hash iteration order.
     */
    private TileKey nearestDirty() {
        return nearestDirty(null);
    }

    /** As {@link #nearestDirty()}, restricted to keys the predicate accepts (null accepts all). */
    private TileKey nearestDirty(final Predicate<TileKey> eligible) {
        final int vx = viewpointX;
        final int vz = viewpointZ;
        final ViewportRect activeViewport = viewport;
        TileKey best = null;
        int bestTier = Integer.MAX_VALUE;
        long bestDist = Long.MAX_VALUE;
        for (final TileKey key : dirty.keySet()) {
            if (inFlight.contains(key) || (eligible != null && !eligible.test(key))) {
                continue;
            }
            final int tier = dispatchTier(key);
            if (tier > bestTier) {
                continue;
            }
            final long dist = tierOrderDistance(key, tier, activeViewport, vx, vz);
            if (tier < bestTier || dist < bestDist
                || (dist == bestDist && rowMajorBefore(key, best))) {
                best = key;
                bestTier = tier;
                bestDist = dist;
            }
        }
        return best;
    }

    /** Ordering key inside one dispatch tier; menu targets keep their plain row-major order. */
    private static long tierOrderDistance(
        final TileKey key,
        final int tier,
        final ViewportRect viewport,
        final int vx,
        final int vz
    ) {
        if (tier == 1 || tier == 2) {
            return viewport.centerDistanceSq(key);
        }
        return tier == 3 ? distanceToViewpoint(key, vx, vz) : 0L;
    }

    private static long distanceToViewpoint(final TileKey key, final int vx, final int vz) {
        final long half = 128L << key.lod();
        final long dx = key.originBlockX() + half - vx;
        final long dz = key.originBlockZ() + half - vz;
        return dx * dx + dz * dz;
    }

    private static boolean rowMajorBefore(final TileKey candidate, final TileKey current) {
        return candidate.tileZ() < current.tileZ()
            || (candidate.tileZ() == current.tileZ() && candidate.tileX() < current.tileX());
    }

    private void composeAndFinish(
        final TileKey key,
        final long token,
        final long generation,
        final long netherGeneration,
        final int netherY
    ) {
        // The mode this composition runs under: composeTile reads the same field, so comparing
        // it against the live field inside the monitor is the same staleness check comparing the
        // composition's mode used to be.
        final PredictionViewMode requestedMode = source.viewMode();
        final boolean timing = debugTimingEnabled();
        final long composeStartNanos = timing ? System.nanoTime() : 0L;
        PredictedTileSource.Composition composition = null;
        try {
            composition = source.composeTile(key, token, requestedMode, netherY);
        } finally {
            finishAndReport(key, null, composition, token, generation, netherGeneration, requestedMode,
                composeStartNanos, timing);
        }
    }

    private void composeWaveMemberAndFinish(
        final WaveComposer wave,
        final int index,
        final TileKey key,
        final long token,
        final long generation,
        final long netherGeneration,
        final int netherY
    ) {
        final PredictionViewMode requestedMode = source.viewMode();
        final boolean timing = debugTimingEnabled();
        final long composeStartNanos = timing ? System.nanoTime() : 0L;
        PredictedTileSource.Composition composition = null;
        try {
            try {
                composition = source.composeStagedMember(wave, index, key, token, requestedMode, netherY);
            } catch (final Throwable fault) {
                // Anything failing around the member's stages must free its wave-mates.
                LOGGER.warn("Predicted wave member {} failed around its stages", index, fault);
                wave.dissolve();
            }
        } finally {
            finishAndReport(key, wave, composition, token, generation, netherGeneration, requestedMode,
                composeStartNanos, timing);
        }
    }

    /** Shared completion path of both admission shapes: commit-or-drop, release the slot, pump, log. */
    private void finishAndReport(
        final TileKey key,
        final WaveComposer wave,
        final PredictedTileSource.Composition composition,
        final long token,
        final long generation,
        final long netherGeneration,
        final PredictionViewMode requestedMode,
        final long composeStartNanos,
        final boolean timing
    ) {
        final long composeNanos = composeStartNanos != 0L ? System.nanoTime() - composeStartNanos : 0L;
        boolean submittedUpload = false;
        ViewportLoadTiming.Summary closedViewportLoad = null;
        synchronized (this) {
            if (composition != null && generation == reloadGeneration
                && (!isCurrentNetherBiomeKey(key)
                    || netherGeneration == source.netherBiomeGeneration())
                && requestedMode == source.viewMode()) {
                requestedTiles.add(key);
                source.commitComposition(key, composition);
                invalidateCachedAncestorsAndQueueVisible(key, token);
                uploads.submitUpload(composition.update());
                submittedUpload = true;
            }
            inFlight.remove(key);
            urgent.remove(key);
            if (wave != null) {
                releaseWaveMemberSlot(wave);
            }
            if (timing) {
                // Arguments evaluate before the call: the idle check reads the window the
                // finish is about to accumulate into (and possibly close).
                closedViewportLoad = viewportTiming.finished(
                    key, composeNanos,
                    composition == null ? null : composition.stageNanos(),
                    composition == null ? null : composition.overworldStageNanos(),
                    composition == null ? 0L : composition.sampledPoints(),
                    submittedUpload,
                    viewportTimingIdle(viewportTiming.windowRect()),
                    System.nanoTime()
                );
                if (composition != null && composition.overworldStageNanos() != null) {
                    tileOverworldStageNanosForTest.put(key, composition.overworldStageNanos());
                }
            }
        }
        pump();
        if (timing) {
            if (closedViewportLoad != null) {
                logViewportLoad(closedViewportLoad);
            }
            if (composition != null) {
                logTileTiming(
                    key, composition.sampledPoints(), composition.stageGpuDelta(),
                    composition.stageNanos(), composeNanos
                );
            }
        }
    }

    /**
     * Prediction tile-timing diagnostics switch: {@code -Dconfluxmap.debugPredictionTiming=true}
     * or {@code CONFLUXMAP_DEBUG_TIMING=1} (Gradle launches inherit env vars, not -D flags).
     * Public so the Fabric render side can gate its upload-completion reports without paying
     * for them when timing is off.
     */
    public static boolean debugTimingEnabled() {
        return Boolean.getBoolean("confluxmap.debugPredictionTiming")
            || "1".equals(System.getenv("CONFLUXMAP_DEBUG_TIMING"));
    }

    /** Caller must hold the monitor and the debug-timing gate. */
    private void noteTimingDispatch(final TileKey key) {
        final ViewportRect rect = viewport;
        if (rect == null || dispatchTier(key) != TIER_VISIBLE) {
            return;
        }
        final Long queuedAt = queuedAtNanos.remove(key);
        final long now = System.nanoTime();
        final long schedNanos = queuedAt == null ? 0L : now - queuedAt;
        final boolean windowWasActive = viewportTiming.active();
        final ViewportLoadTiming.Summary superseded =
            viewportTiming.dispatched(timingRect(rect), key, schedNanos, now);
        if (superseded != null || !windowWasActive) {
            firstVisibleLogged = false;
        }
        logViewportLoad(superseded);
    }

    /** Caller must hold the monitor and the debug-timing gate. */
    private boolean viewportTimingIdle(final ViewportLoadTiming.Rect rect) {
        if (rect == null) {
            return true;
        }
        for (final TileKey key : dirty.keySet()) {
            if (rect.contains(key)) {
                return false;
            }
        }
        for (final TileKey key : inFlight) {
            if (rect.contains(key)) {
                return false;
            }
        }
        return true;
    }

    private static ViewportLoadTiming.Rect timingRect(final ViewportRect rect) {
        return new ViewportLoadTiming.Rect(
            rect.dimension(), rect.lod(),
            rect.minTileX(), rect.maxTileX(), rect.minTileZ(), rect.maxTileZ()
        );
    }

    /**
     * Debug log label for a packed stage-stats delta: {@code gpu} when every tracked stage call
     * was GPU-served, {@code cpu} when none was, {@code mixed} when the GPU served only some
     * (e.g. a dispatch refused mid-tile), and {@code none} when no tracked stage ran at all
     * (cache hit, superflat, non-Overworld, stale library) or the context was rebuilt mid-tile.
     */
    static String backendLabel(final long stageGpuDelta) {
        if (stageGpuDelta <= 0L) {
            return "none";
        }
        final long gpu = stageGpuDelta >>> 32;
        final long total = stageGpuDelta & 0xffffffffL;
        if (gpu == 0L) {
            return "cpu";
        }
        return gpu == total ? "gpu" : "mixed";
    }

    /** One finished composition's generation cost: identity, sampled workload, backend, stage split, wall time. */
    private void logTileTiming(
        final TileKey key,
        final long points,
        final long stageGpuDelta,
        final long[] stageNanos,
        final long composeNanos
    ) {
        LOGGER.info(String.format(Locale.ROOT,
            "[predict-timing] tile dim=%s layer=%s lod=%d tile=(%d,%d) points=%d backend=%s"
                + " gen=%.1fms%s ms=%.1f",
            key.dimension().path(), key.layerId(), key.lod(),
            key.tileX(), key.tileZ(), points, backendLabel(stageGpuDelta),
            SampleStage.total(stageNanos) / 1.0e6,
            formatStageBreakdown(stageNanos),
            composeNanos / 1.0e6
        ));
    }

    /**
     * One viewport load's end-to-end aggregate: dispatch-to-display for the whole visible
     * rect, with the generation stage split, composition total, scheduling delay, upload-queue
     * wait, texture upload time, first-visible latency and wall clock. {@code complete=false}
     * marks a window the viewport left behind; {@code attempts} appears when compositions
     * finished inside the rect without their upload landing (stale or superseded).
     */
    private void logViewportLoad(final ViewportLoadTiming.Summary summary) {
        if (summary == null) {
            return;
        }
        logBackendSnapshot();
        lastViewportLoadForTest = new ViewportLoadResult(
            summary.complete(), summary.lod(), summary.tiles(), summary.wallNanos()
        );
        final long[] stageNanos = summary.stageNanos();
        LOGGER.info(String.format(Locale.ROOT,
            "[predict-e2e] %s dim=%s lod=%d rect=[%d..%d,%d..%d] tiles=%d%s pts=%d"
                + " gen=%.1fms%s stages6=%s compose=%.1fms sched=%.1fms uploadWait=%.1fms upload=%.1fms"
                + " first=%.1fms wall=%.1fms",
            summary.complete() ? "done" : "abandoned",
            summary.dimension().path(), summary.lod(),
            summary.minTileX(), summary.maxTileX(), summary.minTileZ(), summary.maxTileZ(),
            summary.tiles(),
            summary.attempts() == summary.tiles()
                ? "" : String.format(Locale.ROOT, " attempts=%d", summary.attempts()),
            summary.points(),
            SampleStage.total(stageNanos) / 1.0e6,
            formatStageBreakdown(stageNanos),
            formatOverworldStageBreakdown(summary.overworldStageNanos()),
            summary.composeNanos() / 1.0e6,
            summary.schedNanos() / 1.0e6,
            summary.uploadWaitNanos() / 1.0e6,
            summary.uploadNanos() / 1.0e6,
            Math.max(0L, summary.firstUploadWallNanos()) / 1.0e6,
            summary.wallNanos() / 1.0e6
        ));
    }

    /**
     * Nonzero sampler stages of a stage array as {@code (h=1.2 b=3.4)}, fixed enum order;
     * empty when nothing was sampled natively (cache hits, superflat, non-counting paths).
     */
    private static String formatStageBreakdown(final long[] stageNanos) {
        if (SampleStage.total(stageNanos) <= 0L) {
            return "";
        }
        final StringBuilder stages = new StringBuilder("(");
        for (final SampleStage stage : SampleStage.values()) {
            final long nanos = stageNanos[stage.ordinal()];
            if (nanos > 0L) {
                if (stages.length() > 1) {
                    stages.append(' ');
                }
                stages.append(stage.name().toLowerCase(Locale.ROOT))
                    .append('=')
                    .append(String.format(Locale.ROOT, "%.1f", nanos / 1.0e6));
            }
        }
        return stages.append(')').toString();
    }

    /**
     * Nonzero {@link OverworldStages.OverworldStage} stages of a six-slot wall array as
     * {@code (h_lattice=1.2 cells=3.4)}, fixed enum order; empty when the tile never ran the
     * staged skeleton (cache hits, superflat, non-Overworld).
     */
    static String formatOverworldStageBreakdown(final long[] stageNanos) {
        long total = 0L;
        for (final long nanos : stageNanos) {
            total += nanos;
        }
        if (total <= 0L) {
            return "";
        }
        final StringBuilder stages = new StringBuilder("(");
        for (final OverworldStages.OverworldStage stage : OverworldStages.OverworldStage.values()) {
            final long nanos = stageNanos[stage.ordinal()];
            if (nanos > 0L) {
                if (stages.length() > 1) {
                    stages.append(' ');
                }
                stages.append(stage.name().toLowerCase(Locale.ROOT))
                    .append('=')
                    .append(String.format(Locale.ROOT, "%.1f", nanos / 1.0e6));
            }
        }
        return stages.append(')').toString();
    }

    /**
     * Render thread, from the texture manager: a predicted tile's texture upload completed, so
     * it is now displayed. Completes the tile's entry in the open window's upload set and may
     * close the window; the first completion inside a window logs the first-visible marker.
     */
    public void onPredictedUploaded(final TileKey key, final long uploadNanos) {
        if (!debugTimingEnabled()) {
            return;
        }
        final ViewportLoadTiming.Summary closedWindow;
        final long firstWallNanos;
        final TileKey firstTile;
        synchronized (this) {
            closedWindow = viewportTiming.uploaded(
                key, uploadNanos,
                viewportTimingIdle(viewportTiming.windowRect()), System.nanoTime()
            );
            firstWallNanos = viewportTiming.firstUploadWallNanos();
            firstTile = viewportTiming.firstUploadedTile();
        }
        if (closedWindow != null) {
            logViewportLoad(closedWindow);
            return;
        }
        if (!firstVisibleLogged && firstWallNanos >= 0L && firstTile != null) {
            firstVisibleLogged = true;
            LOGGER.info(String.format(Locale.ROOT,
                "[predict-e2e] first dim=%s lod=%d tile=(%d,%d) wall=%.1fms",
                firstTile.dimension().path(), firstTile.lod(),
                firstTile.tileX(), firstTile.tileZ(), firstWallNanos / 1.0e6
            ));
        }
    }

    /**
     * Engine-side GPU state beside a viewport aggregate: the engine's own mode, the probed OpenCL
     * device and its successful dispatch count (surface-biome + height dispatches). Across two
     * loads, a growing count is the GPU engaging; a flat count under {@code mode=auto} is the
     * AUTO fallback quietly serving the CPU.
     */
    private void logBackendSnapshot() {
        final GpuBackend.GpuStats stats = GpuBackend.stats();
        if (stats == null) {
            LOGGER.info(
                "[predict-backend] mode=unknown device='' dispatches=-1"
                    + " (native library missing or predates the stats export)"
            );
            return;
        }
        LOGGER.info(String.format(Locale.ROOT,
            "[predict-backend] mode=%s device='%s' dispatches=%d",
            GpuBackend.engineModeLabel(stats.engineMode()), stats.device(),
            stats.dispatches() + stats.heightDispatches()
        ));
    }

    /**
     * Pure mapping from one stats snapshot to the baseline-cache engine identity: OFF and a
     * dead or device-less engine all serve the CPU reference, everything else with a probed
     * device is the GPU.
     */
    static int servingEngine(final GpuBackend.GpuStats stats) {
        return PredictedTileSource.servingEngine(stats);
    }

    /**
     * Rebuilds the sampled grids a cached tile's planes encode: the packed plane unpacks to the
     * full margin-inclusive derived arrays (void cells back to {@link BaselineGrid#NO_SURFACE})
     * and the biome plane fills the inner cells; margin biome cells stay zero because the
     * composer and the metadata helpers only ever read inner indices. Package-visible so the
     * plane parity test round-trips through the exact seam the hit path uses.
     */
    static void reconstructGrids(
        final PredictionMipCache.Tile tile,
        final BaselineGrid grid,
        final DerivedGrid derived
    ) {
        PredictedTileSource.reconstructGrids(tile, grid, derived);
    }

    /**
     * Whether the parent can be reconstructed entirely from newer, committed lower-LOD results
     * (tests only). The live network-sync admission decision runs through {@code
     * prepareFreshLowerCoverage}, which also drives the parent patch requests.
     */
    public synchronized boolean hasFreshLowerCoverage(
        final DimensionId dimension,
        final int lod,
        final int tileX,
        final int tileZ,
        final long nowMillis
    ) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!session.active() || lod <= 0 || lod > TileMath.MAX_LOD
            || !dimension.equals(session.dimension())) {
            return false;
        }
        final MapLayer predictedLayer = PredictionDimensions.layer(dimension);
        if (predictedLayer == null) {
            return false;
        }
        final String layer = predictedLayer.cacheId();
        final TileKey parent = new TileKey(
            session.world(), dimension, layer + PredictedTileKeys.SUFFIX, lod, tileX, tileZ
        );
        return source.hasFreshLowerCoverage(parent, nowMillis);
    }

    /**
     * Resolves complete lower-LOD correction coverage without blocking the render thread on disk
     * or native prediction work. The reducer prefers the nearest fresh child LOD and recursively
     * falls back to finer persisted tiles only where needed.
     */
    public LowerCoverageState prepareFreshLowerCoverage(
        final DimensionId dimension,
        final int lod,
        final int tileX,
        final int tileZ,
        final long nowMillis
    ) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!session.active() || lod <= 0 || lod > TileMath.MAX_LOD
            || !dimension.equals(session.dimension())) {
            return LowerCoverageState.MISSING_OR_STALE;
        }
        final MapLayer predictedLayer = PredictionDimensions.layer(dimension);
        if (predictedLayer == null) {
            return LowerCoverageState.MISSING_OR_STALE;
        }
        final String layer = predictedLayer.cacheId();
        final TileKey parent = new TileKey(
            session.world(), dimension, layer + PredictedTileKeys.SUFFIX, lod, tileX, tileZ
        );
        final PredictedTileSource.LowerCoverageOutcome outcome =
            source.prepareLowerCoverage(parent, nowMillis, session.token());
        return switch (outcome) {
            case FRESH -> LowerCoverageState.READY;
            case MISSING -> LowerCoverageState.MISSING_OR_STALE;
            case QUEUED -> LowerCoverageState.PENDING;
        };
    }

    /** Caller must hold the monitor. */
    private void invalidateCachedAncestorsAndQueueVisible(final TileKey key, final long token) {
        TileKey ancestor = key;
        while (ancestor.lod() < TileMath.MAX_LOD) {
            ancestor = new TileKey(
                ancestor.world(), ancestor.dimension(), ancestor.layerId(), ancestor.lod() + 1,
                Math.floorDiv(ancestor.tileX(), 2), Math.floorDiv(ancestor.tileZ(), 2)
            );
            source.invalidateCachedTile(ancestor);
            if (viewport != null && viewport.contains(ancestor)) {
                dirtyPut(ancestor, token);
            }
        }
    }

    static boolean supportsCorrectionBaseline(
        final CorrectionTile corrections,
        final String currentBaselineProfile
    ) {
        return PredictedTileSource.supportsCorrectionBaseline(corrections, currentBaselineProfile);
    }

    public synchronized Set<TileKey> queuedOrInFlightKeysForTest() {
        final Set<TileKey> keys = new HashSet<>(dirty.keySet());
        keys.addAll(inFlight);
        return keys;
    }

    /** Test-support only: how many baseline plane sets the reuse cache currently holds. */
    synchronized int baselineCacheSizeForTest() {
        return source.baselineCacheSizeForTest();
    }

    /** Test-support only: a snapshot of currently-queued (not yet in-flight) predicted tile keys. */
    public synchronized Set<TileKey> pendingKeysForTest() {
        return new HashSet<>(dirty.keySet());
    }

    /** Caller must hold the monitor: slots pinned by members that finished but whose wave has not. */
    private int reservedWaveSlots() {
        int held = 0;
        for (final int[] reservation : waveReservations.values()) {
            held += reservation[1];
        }
        return held;
    }

    /**
     * Test seam for the wave reservation ledger: composition slots currently pinned by waves that
     * have not fully finished. Every live wave pins its whole size - its unfinished members count
     * through {@code inFlight}, its finished members through the ledger - so an eight-member wave
     * reads 8 from admission until its last member releases all of them; 0 when quiescent. Same
     * debug-seam category as {@link #tileOverworldStageNanosForTest()}.
     */
    int reservedWaveSlotsForTest() {
        synchronized (this) {
            int reserved = 0;
            for (final int[] reservation : waveReservations.values()) {
                reserved += reservation[0] + reservation[1];
            }
            return reserved;
        }
    }

    /** Test-support only: whether every queued/in-flight tile has drained. */
    public synchronized boolean isIdleForTest() {
        return dirty.isEmpty() && inFlight.isEmpty() && source.lowerCoverageIdleForTest();
    }

    /**
     * Test-support only: the outcome of the last closed viewport load, or null while none has
     * closed yet. Debug-timing data only - populated when the aggregate logs, so a null says
     * "the window is still open", e.g. generation still settling.
     */
    public ViewportLoadResult lastViewportLoadForTest() {
        return lastViewportLoadForTest;
    }

    /**
     * Every finished composition's six-stage wall vector, keyed by tile. Package-private
     * benchmark seam: the load window only tracks tiles inside the viewport rect, while the
     * ring-only staging topology composes tiles outside it - the harness aggregates this map
     * itself. A missing entry means the tile did not run the staged sampler.
     */
    Map<TileKey, long[]> tileOverworldStageNanosForTest() {
        synchronized (this) {
            return new HashMap<>(tileOverworldStageNanosForTest);
        }
    }

    /**
     * Test-support only: the fullscreen viewport's predicted tile keys - the set the map screen
     * binds every frame - empty when no viewport is set or the dimension has no predicted layer.
     */
    public synchronized Set<TileKey> viewportTilesForTest() {
        final ViewportRect rect = viewport;
        final SessionGuard.Session session = sessionGuard.current();
        if (rect == null || !session.active()) {
            return Set.of();
        }
        final MapLayer predictedLayer = PredictionDimensions.layer(rect.dimension());
        if (predictedLayer == null) {
            return Set.of();
        }
        final String layer = predictedLayer.cacheId() + PredictedTileKeys.SUFFIX;
        final Set<TileKey> keys = new HashSet<>();
        for (int tileZ = rect.minTileZ(); tileZ <= rect.maxTileZ(); tileZ++) {
            for (int tileX = rect.minTileX(); tileX <= rect.maxTileX(); tileX++) {
                keys.add(new TileKey(session.world(), rect.dimension(), layer, rect.lod(), tileX, tileZ));
            }
        }
        return keys;
    }

    private PixelLookup visiblePixelLookup(
        final DimensionId dimension,
        final int lod,
        final int blockX,
        final int blockZ
    ) {
        return visiblePixelLookup(
            dimension, PredictionDimensions.layer(dimension), lod, blockX, blockZ
        );
    }

    private PixelLookup visiblePixelLookup(
        final DimensionId dimension,
        final MapLayer layer,
        final int lod,
        final int blockX,
        final int blockZ
    ) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!session.active() || layer == null
            || !dimension.equals(session.dimension()) || !state.predictable(dimension)) {
            return null;
        }
        final int tileX = TileMath.blockToTile(blockX, lod);
        final int tileZ = TileMath.blockToTile(blockZ, lod);
        final int pixelX = TileMath.blockToPixelInTile(blockX, lod);
        final int pixelZ = TileMath.blockToPixelInTile(blockZ, lod);
        final int pixel = pixelZ * TileMath.TILE_SIZE + pixelX;
        final CorrectionTile corrections =
            source.storedCorrections(dimension, lod, tileX, tileZ);
        if (!source.effectiveViewMode().showsPredictedPixels(corrections, pixel, lod)) {
            return null;
        }
        if (!layer.equals(PredictionDimensions.layer(dimension))
            && !PredictedTileSource.isLowerNetherLayer(dimension, layer)) {
            return null;
        }
        final TileKey metadataKey = new TileKey(
            session.world(), dimension, layer.cacheId() + PredictedTileKeys.SUFFIX,
            lod, tileX, tileZ
        );
        final TileKey requestKey = PredictedTileSource.isLowerNetherLayer(dimension, layer)
            ? BiomeTileKeys.toBiome(metadataKey)
            : metadataKey;
        return new PixelLookup(metadataKey, requestKey, pixel);
    }

    private record PixelLookup(TileKey key, TileKey requestKey, int pixel) {
    }

    private static boolean isCurrentNetherBiomeKey(final TileKey key) {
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

    private record ViewportRect(DimensionId dimension, int lod, int minTileX, int maxTileX, int minTileZ, int maxTileZ) {
        boolean contains(final TileKey key) {
            if (!dimension.equals(key.dimension()) || lod != key.lod()) {
                return false;
            }
            return contains(key.tileX(), key.tileZ());
        }

        boolean contains(final int tileX, final int tileZ) {
            return tileX >= minTileX && tileX <= maxTileX
                && tileZ >= minTileZ && tileZ <= maxTileZ;
        }

        boolean containsPadded(final TileKey key) {
            return containsPadded(key, 1);
        }

        boolean containsPadded(final TileKey key, final int pad) {
            if (!dimension.equals(key.dimension()) || lod != key.lod()) {
                return false;
            }
            return key.tileX() >= minTileX - pad && key.tileX() <= maxTileX + pad
                && key.tileZ() >= minTileZ - pad && key.tileZ() <= maxTileZ + pad;
        }

        /**
         * Squared distance between the rect's center and a tile's center, measured on a doubled
         * tile grid so an odd tile count per axis keeps an exact integer center. Four times the
         * real squared distance in tile units - ordering only.
         */
        long centerDistanceSq(final TileKey key) {
            final long dx = 2L * key.tileX() - minTileX - maxTileX;
            final long dz = 2L * key.tileZ() - minTileZ - maxTileZ;
            return dx * dx + dz * dz;
        }
    }
}
