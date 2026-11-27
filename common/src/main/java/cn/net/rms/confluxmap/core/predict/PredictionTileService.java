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
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.nativepredict.CubiomesContexts;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.core.pyramid.DemandRegistry;
import cn.net.rms.confluxmap.core.pyramid.InputEpochs;
import cn.net.rms.confluxmap.core.pyramid.PredictedAdmission;
import cn.net.rms.confluxmap.core.pyramid.PredictedTileSource;
import cn.net.rms.confluxmap.core.pyramid.TilePyramid;
import cn.net.rms.confluxmap.core.pyramid.TileScheduler;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Predicted-underlay facade over the demand-driven scheduling pyramid (plan §3.2, Task 2.9):
 * the fullscreen viewport publishes demand into a per-plane {@link
 * cn.net.rms.confluxmap.core.pyramid.TilePyramid}, whose {@link
 * cn.net.rms.confluxmap.core.pyramid.TileScheduler} dispatches compositions through {@link
 * PredictedTileSource} - capacity, upload back-pressure, and the wave ledger live there, and
 * this facade keeps the public API, the session/layer gates, the correction ingest surface,
 * the debug-timing aggregation, and the cursor readouts. Results reach the renderer through
 * {@code TileService}'s upload queue via {@link TileService#submitUpload} - the same bounded,
 * key-deduped queue the pyramid's commit enqueues into. Native availability, a known seed, and
 * a supported dimension all gate every request - see {@link PredictionState#predictable} - so
 * a missing seed or a native-load failure degrades to a silent no-op rather than an error
 * anywhere in this class.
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
    /** The compose machinery the pyramid schedules; see the class javadoc for the split. */
    private final PredictedTileSource source;
    /** The demand-driven node table this facade publishes demand into (Task 2.9). */
    private final TilePyramid pyramid;
    /** The pyramid's dispatch mechanism; the drain callback releases its back-pressure term. */
    private final TileScheduler scheduler;
    /** The admission policy the pyramid's scheduler dispatches through; carries the comparator rect. */
    private final PredictedAdmission admission;
    /** The pyramid's input epochs; reload bumps them as identity (§3.3). */
    private final InputEpochs epochs = new InputEpochs();
    /** Debug-gated viewport cold-load aggregation; consulted only while the timing flag is on. */
    private final ViewportLoadTiming viewportTiming = new ViewportLoadTiming();
    /**
     * Debug-gated enqueue timestamps feeding the scheduling-delay stat; stamped at the per-slot
     * demand entries, consumed by the composition-start callback, and cleared on session change.
     */
    private final Map<TileKey, Long> queuedAtNanos = new HashMap<>();
    /** Debug-gated first-visible marker state: the marker logs once per open window. */
    private boolean firstVisibleLogged;
    /** Debug-gated outcome of the last closed viewport load; the e2e gametest asserts on it. */
    private volatile ViewportLoadResult lastViewportLoadForTest;
    /** Finished tiles' six-stage wall vectors (debug timing only); benchmark harness seam. */
    private final Map<TileKey, long[]> tileOverworldStageNanosForTest = new HashMap<>();

    /**
     * Test-only override of the factory {@link PredictedTileSource} builds wave members'
     * sampler through; null in production. Package-private so PredictionTileServiceTest can
     * pin wave formation against a recording fake - the batch seam is otherwise unobservable
     * from the service's public surface. The predicted source reads the same factory (through
     * a supplier) for its own wave builds, so one assignment covers both dispatch and compose.
     */
    volatile PredictedTileSource.WaveSamplerFactory waveSamplerFactoryForTest;

    /**
     * Test-only observation of staged wave admission shape: the member count of every staged
     * wave group the pyramid's assembly pass formed this session, in assembly order, CPU
     * waves included. Recorded only while a wave sampler factory is installed (tests do;
     * production never does, so the list stays empty). Cleared on session change.
     */
    final List<Integer> admittedWaveSizesForTest = new ArrayList<>();

    /**
     * Guarded by {@code this}: the reload generation this facade's viewport resweep last saw.
     * A reload bumps {@link #reloadGeneration}; the next viewport change then resweeps its
     * whole rect once (the cache-gate waiver the legacy {@code reloadAwaitingViewport} flag
     * provided), and the snapshot catches up so later moves stay cache-gated.
     */
    private long sweptGeneration;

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

    /** Latest fullscreen viewport; visible predictions are scheduled outward from its center. */
    private ViewportRect viewport;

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
        this.source = new PredictedTileSource(
            sessionGuard, state, executors, millisClock,
            uploads.realCoverageMask(),
            new PredictedTileSource.Host() {
                @Override
                public void markDirty(final TileKey key) {
                    PredictionTileService.this.markDirty(key);
                }

                @Override
                public void markBiomeDirtyIfRequested(final TileKey key) {
                    PredictionTileService.this.markBiomeDirtyIfRequested(key);
                }

                @Override
                public long reloadGeneration() {
                    return reloadGeneration;
                }

                @Override
                public void compositionStarted(final TileKey key) {
                    PredictionTileService.this.compositionStarted(key);
                }

                @Override
                public void compositionSettled(
                    final TileKey key,
                    final PredictedTileSource.Composition composition,
                    final long composeNanos
                ) {
                    PredictionTileService.this.compositionSettled(key, composition, composeNanos);
                }

                @Override
                public void waveMemberFaulted(final WaveComposer composer) {
                    PredictionTileService.this.waveMemberFaulted(composer);
                }

                @Override
                public WaveComposer buildWave(
                    final int size,
                    final BooleanSupplier expired,
                    final int lod,
                    final int[] tileOriginX,
                    final int[] tileOriginZ
                ) {
                    return PredictionTileService.this.buildWave(
                        size, expired, lod, tileOriginX, tileOriginZ
                    );
                }

                @Override
                public void noteWaveAdmissionForTest(final int size) {
                    PredictionTileService.this.noteWaveAdmissionForTest(size);
                }
            },
            () -> waveSamplerFactoryForTest,
            () -> servingEngineForTest
        );
        final PredictedAdmission bound = new PredictedAdmission();
        source.bindAdmission(bound);
        this.admission = bound;
        this.scheduler = new TileScheduler(executors, uploads.uploadQueue());
        this.pyramid = new TilePyramid(scheduler, epochs);
        pyramid.bindUploads(uploads.uploadQueue());
        pyramid.attachSource(source);
        source.bindPyramid(pyramid);
        uploads.bindRealCoverageListener(this::onRealCoverageChanged);
        uploads.bindPredictedUploadReloader(this::requestTile);
        uploads.bindPredictedDrainListener(this::onPredictedDrain);
        uploads.bindPredictedEvictionListener(this::onPredictedEvicted);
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
        final List<TileKey> rework = new ArrayList<>();
        synchronized (this) {
            if (PredictedTileSource.isLowerNetherLayer(realKey.dimension(), layer)) {
                queueRealCoverageRefresh(PredictedTileKeys.toPredicted(BiomeTileKeys.toBiome(realKey)), rework);
            } else if (layer.equals(PredictionDimensions.layer(session.dimension()))) {
                queueRealCoverageRefresh(PredictedTileKeys.toPredicted(realKey), rework);
                queueRealCoverageRefresh(
                    PredictedTileKeys.toPredicted(BiomeTileKeys.toBiome(realKey)), rework
                );
            }
        }
        // Outside this monitor: markStale dispatches through the pyramid, as in setViewMode.
        for (final TileKey key : rework) {
            pyramid.markStale(key);
        }
    }

    /**
     * Caller must hold the monitor. Marks stale only - a real-coverage event never deletes a
     * plane (§3.5); the recompose re-shades through the cached planes instead. A key inside the
     * viewport is appended to {@code rework} for the caller to {@code markStale} outside the
     * monitor.
     */
    private void queueRealCoverageRefresh(final TileKey key, final List<TileKey> rework) {
        if (!requestedTiles.contains(key)) {
            return;
        }
        source.markRealCoverageStale(key);
        if (viewport != null && viewport.contains(key)) {
            rework.add(key);
        }
    }

    public void bindCorrectionStore(final CorrectionStore store) {
        source.bindCorrectionStore(store);
    }

    public void bindDaylightModel(final DaylightModel model) {
        source.bindDaylightModel(model);
    }

    public void setMapColorStyle(final MapColorStyle style) {
        if (source.setMapColorStyle(style)) {
            pyramid.invalidateAll(InputEpochs.Input.MAP_COLOR_STYLE);
        }
    }

    public void setVoidColumnColor(final ConfluxConfig.VoidColumnColor color) {
        if (source.setVoidColumnColor(color)) {
            pyramid.invalidateAll(InputEpochs.Input.VOID_COLUMN_COLOR);
        }
    }

    /**
     * Bumps the LIGHTING epoch unconditionally - the gamma bucket's predicted-plane path (D7).
     * The captured plane's reload stays in the composition root.
     */
    public void bumpLighting() {
        pyramid.invalidateAll(InputEpochs.Input.LIGHTING);
    }

    /**
     * Bumps the MAP_COLOR_STYLE epoch unconditionally - the manual reload path, where the style
     * value itself may not have changed (Ruling R32). A re-shade, not an identity clear.
     */
    public void bumpMapColorStyle() {
        pyramid.invalidateAll(InputEpochs.Input.MAP_COLOR_STYLE);
    }

    public SyncedMaterialPalette syncedMaterials() {
        return source.syncedMaterials();
    }

    /**
     * A view-mode switch is a presentation change (D7/§3.4): no cache is touched - the epoch
     * bump flips every node's currency by version comparison alone - and the viewport's nodes
     * re-shade at once through the cheap channel, from the planes they already hold.
     */
    public void setViewMode(final PredictionViewMode mode) {
        final PredictionViewMode nextMode = mode == null ? PredictionViewMode.EVERYWHERE : mode;
        final SessionGuard.Session session = sessionGuard.current();
        final List<TileKey> refresh = new ArrayList<>();
        synchronized (this) {
            if (!source.beginViewModeChange(nextMode)) {
                return;
            }
            if (viewport != null && session.active()
                && viewport.dimension().equals(session.dimension())) {
                for (final TileKey key : requestedTiles) {
                    if (viewport.contains(key)) {
                        refresh.add(key);
                    }
                }
            }
        }
        // The epoch moves before the reworks: a dispatch released below snapshots the new
        // epochs at compose start, so its commit matches and the re-shade lands.
        pyramid.invalidateAll(InputEpochs.Input.VIEW_MODE);
        // Outside this monitor: the pyramid takes its own lock. A composing tile only takes
        // the stale flag (its commit requeues it); an idle demanded one recomposes at once -
        // the same immediacy the legacy dirtyPut loop provided.
        for (final TileKey key : refresh) {
            pyramid.markStale(key);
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
            // The new session's first viewport must not inherit the old session's resweep.
            sweptGeneration = reloadGeneration;
            queuedAtNanos.clear();
            requestedTiles.clear();
            source.clearCachedState();
            admittedWaveSizesForTest.clear();
        }
        // Demand ends with the session: the pyramid cancels queued work, drops idle nodes, and
        // discards in-flight results through the epoch bump (every domain is identity here).
        pyramid.clearDemand(DemandRegistry.FULLSCREEN);
        // The dead world's nodes stop existing (the teardown's demand half): a compose of
        // theirs can never land, so a surviving node would be re-dispatched on every demand
        // refresh and hold the plane's idle judgment open forever.
        pyramid.forgetWorldsOtherThan(session.world());
        // The wave ledger's capacity comes back at once (the legacy facade's ledger reset);
        // running members release their own slots on the way out.
        scheduler.clearWaves();
        bumpAllEpochs();
        CubiomesContexts.bumpEpoch();
    }

    /**
     * Drops every queued/uploaded prediction and invalidates native contexts. A seed-source
     * event (a session change or a local seed setting): presentation inputs bump their epochs
     * instead (D7). The bump is an identity bump (§3.4): in-flight results are discarded at
     * commit, every node's snapshot mismatches, and the next demand refresh recomposes what is
     * still demanded. Real-map tiles and persisted server corrections are untouched.
     */
    public void reloadAll() {
        synchronized (this) {
            reloadGeneration++;
            queuedAtNanos.clear();
            source.clearCachedState();
            admittedWaveSizesForTest.clear();
        }
        uploads.discardUploads(PredictedTileKeys::isPredicted);
        bumpAllEpochs();
        CubiomesContexts.bumpEpoch();
    }

    /** Bumps every input domain: the identity signal reload and session end both carry. */
    private void bumpAllEpochs() {
        for (final InputEpochs.Input input : InputEpochs.Input.values()) {
            pyramid.invalidateAll(input);
        }
    }

    /** Where the viewer currently is; dispatch ordering moved to the pyramid's admission policy. */
    public void setViewpoint(final int blockX, final int blockZ) {
        // Kept as a no-op: the facade no longer orders dispatches, the admission policy does.
    }

    /** Updates the debounced Y used by the live Nether current-layer biome plane. */
    public void setNetherBiomeY(final int blockY) {
        final List<TileKey> refresh = new ArrayList<>();
        synchronized (this) {
            if (!source.updateNetherBiomeY(blockY)) {
                return;
            }
            for (final TileKey key : requestedTiles) {
                if (PredictedTileSource.isCurrentNetherBiomeKey(key)) {
                    source.invalidateCachedTileAndAncestors(key);
                    refresh.add(key);
                }
            }
        }
        for (final TileKey key : refresh) {
            pyramid.markStale(key);
        }
    }

    /**
     * Recomposes the requested tiles holding server state after the player's local-authority
     * boundary moves (§3.4): an authority move only re-shades nodes with server state - a
     * serverless tile's pixels do not depend on the boundary. Stale-only: no plane is touched.
     */
    public void refreshLiveCoverage() {
        final SessionGuard.Session session = sessionGuard.current();
        if (!session.active()) {
            return;
        }
        final List<TileKey> refresh = new ArrayList<>();
        final List<TileKey> rework = new ArrayList<>();
        synchronized (this) {
            for (final TileKey key : requestedTiles) {
                if (key.world().equals(session.world())
                    && key.dimension().equals(session.dimension())) {
                    refresh.add(key);
                }
            }
            for (final TileKey key : refresh) {
                if (!hasServerState(key)) {
                    continue;
                }
                source.markRealCoverageStale(key);
                if (viewport != null && viewport.contains(key)) {
                    rework.add(key);
                }
            }
        }
        // Outside this monitor: markStale dispatches through the pyramid, as in setViewMode.
        for (final TileKey key : rework) {
            pyramid.markStale(key);
        }
    }

    /** Whether the persisted correction tile under {@code key} carries committed server state. */
    private boolean hasServerState(final TileKey key) {
        final CorrectionTile correction = source.storedCorrections(
            key.dimension(), key.lod(), key.tileX(), key.tileZ()
        );
        return correction != null && correction.hasCommittedState();
    }

    /**
     * Called once per frame by the fullscreen map with the exact range of predicted tiles it's
     * about to draw. The pyramid call is pure anchoring (Ruling R26): the rect records demand
     * geometry, releases what left it, and expires the per-slot entries - then this facade
     * republishes per-slot demand only for the population the legacy sweep queued (a reload
     * resweep, the lower-coverage resweep set, and the real-coverage stale set; view-mode
     * staleness rides the presentation epoch the anchoring's own re-check compares). Metadata
     * pruning rides along.
     */
    public void setViewport(
        final DimensionId dimension, final int lod, final int minTileX, final int maxTileX, final int minTileZ, final int maxTileZ
    ) {
        final ViewportRect rect = new ViewportRect(dimension, lod, minTileX, maxTileX, minTileZ, maxTileZ);
        final SessionGuard.Session session = sessionGuard.current();
        ViewportLoadTiming.Summary closedViewportLoad = null;
        final List<TileKey> publish = new ArrayList<>();
        synchronized (this) {
            final boolean changed = !rect.equals(viewport);
            viewport = rect;
            source.pruneMetadata(key -> rect.containsPadded(key));
            if (debugTimingEnabled() && viewportTiming.active()) {
                // A viewport move can leave the open window with nothing pending (its tiles
                // pruned, none in flight) and no later finish to run the close check.
                closedViewportLoad = viewportTiming.closeIfIdle(
                    viewportTimingIdle(viewportTiming.windowRect()), System.nanoTime()
                );
            }
            // The legacy sweep ran only when the viewport changed; an unchanged frame
            // republishes nothing and stays cache-gated.
            if (changed && session.active() && dimension.equals(session.dimension())) {
                for (final TileKey key : source.realCoverageStaleSnapshot()) {
                    if (rect.contains(key)) {
                        publish.add(key);
                    }
                }
                if (lod > 0) {
                    final MapLayer predictedLayer = PredictionDimensions.layer(dimension);
                    if (predictedLayer != null) {
                        final String layer = predictedLayer.cacheId();
                        // A reload dropped every cache: the whole rect resweeps once, regardless
                        // of reduction-cache state; later viewport moves stay cache-gated.
                        final boolean fullResweep = sweptGeneration != reloadGeneration;
                        sweptGeneration = reloadGeneration;
                        for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
                            for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
                                final TileKey key = new TileKey(
                                    session.world(), dimension, layer + PredictedTileKeys.SUFFIX,
                                    lod, tileX, tileZ
                                );
                                if (fullResweep || source.hasLowerCoverageEntry(key)) {
                                    publish.add(key);
                                }
                            }
                        }
                    }
                }
            }
        }
        final cn.net.rms.confluxmap.core.pyramid.ViewportRect anchoring =
            new cn.net.rms.confluxmap.core.pyramid.ViewportRect(
                rect.lod(), rect.minTileX(), rect.maxTileX(), rect.minTileZ(), rect.maxTileZ()
            );
        admission.setViewportRect(anchoring);
        pyramid.setDemand(DemandRegistry.FULLSCREEN, anchoring);
        pyramid.demandTiles(publish, DemandRegistry.VIEWPORT);
        // The resweep/stale population recomposes unconditionally (the legacy sweep queued
        // every key it listed, cache hit or not): rework each published node after its demand
        // landed. A composing node only takes the flag and refreshes at commit.
        for (final TileKey key : publish) {
            pyramid.markStale(key);
        }
        logViewportLoad(closedViewportLoad);
    }

    /** Clears fullscreen ordering after the screen closes. */
    public void clearViewport() {
        synchronized (this) {
            viewport = null;
            source.clearMetadata();
        }
        admission.setViewportRect(null);
        pyramid.clearDemand(DemandRegistry.FULLSCREEN);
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
        final List<TileKey> publish = new ArrayList<>();
        synchronized (this) {
            final ViewportRect rect = viewport;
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
                    // nothing left to prefetch, and one whose planar caches hold its planes
                    // would re-shade and re-upload identical pixels every frame - the eviction
                    // loop the skip prevents is exactly the background load that starves the
                    // visible tiles. Fresh nodes the pyramid already holds are idempotent.
                    if (source.planarCacheCovers(key)) {
                        continue;
                    }
                    publish.add(key);
                }
            }
        }
        pyramid.demandTiles(publish, DemandRegistry.RING);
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
     * The per-slot demand refresh for a predicted tile the renderer asked for: publishes the
     * VIEWPORT tier and reworks an idle node (the pyramid's {@code requestTile}, Ruling R29),
     * while the queued/in-flight cases stay idempotent. The authoritative availability gate
     * (native library loaded, seed known, dimension supported) lives in the composition
     * precheck rather than here - {@link cn.net.rms.confluxmap.mc.render.TileTextureManager}
     * only ever routes here for a key {@code FullscreenMapScreen} already decided prediction is
     * active for, and keeping this method's own check to just the session match makes the
     * demand-entry behavior independently testable without a loaded native library (see
     * {@code PredictionTileServiceTest}).
     */
    public void requestTile(final TileKey key) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!key.world().equals(session.world()) || !key.dimension().equals(session.dimension())) {
            return;
        }
        synchronized (this) {
            requestedTiles.add(key);
            if (debugTimingEnabled()) {
                queuedAtNanos.putIfAbsent(key, System.nanoTime());
            }
        }
        pyramid.requestTile(key);
    }

    /**
     * The URGENT per-slot entry for a tile a map action is actively waiting on - a right-click
     * menu target whose surface height gates teleport - ahead of the viewport and background
     * order. Idempotent while queued or in flight, exactly like {@link #requestTile}; the
     * pyramid reworks idle nodes (Ruling R29).
     */
    public void requestTileUrgently(final TileKey key) {
        final SessionGuard.Session session = sessionGuard.current();
        if (!key.world().equals(session.world()) || !key.dimension().equals(session.dimension())) {
            return;
        }
        synchronized (this) {
            requestedTiles.add(key);
            if (debugTimingEnabled()) {
                queuedAtNanos.putIfAbsent(key, System.nanoTime());
            }
        }
        pyramid.demandUrgent(List.of(key));
    }

    /**
     * Whether the composition last uploaded for {@code key} still matches the state it was
     * composed under - the pyramid's node-backed currency crossed with the source's tracked
     * stale sets. A predicted tile's pixels are transparent exactly where real data won at
     * compose time; once real coverage (or the view mode) changes under it, that mask
     * overstates prediction until a recompose lands - and only the current viewport's LOD
     * recomposes, so out-of-viewport tiles keep their stale mark in the source's sets while
     * their nodes stay fresh. The frame planner consults this to order the planes: a current
     * tile draws above the real one, a stale one below it, so real data always wins where it
     * exists.
     */
    public boolean compositionCurrent(final TileKey key) {
        return pyramid.current(key) && source.compositionCurrent(key);
    }

    private void markBiomeDirtyIfRequested(final TileKey key) {
        synchronized (this) {
            if (!requestedTiles.contains(key)) {
                return;
            }
        }
        markDirty(key);
    }

    /** A correction (or reduce) event is an explicit work request: rework the node for it. */
    private void markDirty(final TileKey key) {
        pyramid.requestTile(key);
    }

    /**
     * Worker thread, from the source's compose start: the dispatch-to-compose callback behind
     * the debug scheduling-delay stat. The tier gate is the viewport rect - only a visible
     * viewport tile opens or feeds a load window (the legacy dispatchTier Visible tier).
     */
    private void compositionStarted(final TileKey key) {
        if (!debugTimingEnabled()) {
            return;
        }
        synchronized (this) {
            noteTimingDispatch(key);
        }
    }

    /**
     * Worker thread, from the source's compose end: the legacy finish path - the cache products
     * already landed in the source (it commits them before this runs), the pyramid's commit
     * owns the upload enqueue, and this records the requested tile, refreshes the visible
     * ancestors, and feeds the debug-timing aggregation. {@code composition} is null when the
     * composition was abandoned or its identity moved underneath it - nothing uploaded.
     */
    private void compositionSettled(
        final TileKey key,
        final PredictedTileSource.Composition composition,
        final long composeNanos
    ) {
        final boolean timing = debugTimingEnabled();
        ViewportLoadTiming.Summary closedViewportLoad = null;
        synchronized (this) {
            if (composition != null) {
                requestedTiles.add(key);
                invalidateCachedAncestorsAndQueueVisible(key);
            }
            if (timing) {
                // Arguments evaluate before the call: the idle check reads the window the
                // finish is about to accumulate into (and possibly close).
                closedViewportLoad = viewportTiming.finished(
                    key, composeNanos,
                    composition == null ? null : composition.stageNanos(),
                    composition == null ? null : composition.overworldStageNanos(),
                    composition == null ? 0L : composition.sampledPoints(),
                    composition != null,
                    viewportTimingIdle(viewportTiming.windowRect()),
                    System.nanoTime()
                );
                if (composition != null && composition.overworldStageNanos() != null) {
                    tileOverworldStageNanosForTest.put(key, composition.overworldStageNanos());
                }
            }
        }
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
        // A finished composition is the wave-admission rhythm's second half: let the next
        // staged slice through.
        pyramid.flushPendingStaged();
    }

    /** Worker thread: a wave member faulted around its stages; dissolve so its mates free up. */
    private void waveMemberFaulted(final WaveComposer composer) {
        if (composer != null) {
            composer.dissolve();
        }
    }

    /**
     * Host-side wave construction (Ruling R28): the exact party count and the building member's
     * identity snapshot come from the source; the sampler factory, the batch-dispatch seam, and
     * the composer itself stay here - the seam type is package-private to core.predict.
     */
    private WaveComposer buildWave(
        final int size,
        final BooleanSupplier expired,
        final int lod,
        final int[] tileOriginX,
        final int[] tileOriginZ
    ) {
        // Overworld only: the pyramid's assembly pass asks the source's stageable inquiry,
        // which refuses every other dimension before a group can form.
        final PredictedTileSource.WaveSamplerFactory factory = waveSamplerFactoryForTest;
        final BaselineSampler sampler = factory != null
            ? factory.create(state.mcVersion(), state.seed(),
                PredictionDimensions.nativeDim(DimensionId.OVERWORLD),
                state.cubiomesFlags(DimensionId.OVERWORLD))
            : new NativeBaselineSampler(state.mcVersion(), state.seed(),
                PredictionDimensions.nativeDim(DimensionId.OVERWORLD),
                state.cubiomesFlags(DimensionId.OVERWORLD));
        final WaveComposer.BatchDispatch batch;
        if (factory != null) {
            batch = sampler instanceof WaveComposer.BatchDispatch dispatch ? dispatch : null;
        } else {
            // CPU backend or an unavailable/refusal-latched engine admits a null seam: a live
            // one would serialize refusal repairs onto the leader thread.
            batch = GpuBackend.batchDispatchAvailable()
                ? (WaveComposer.BatchDispatch) sampler
                : null;
        }
        return new WaveComposer(
            size,
            expired,
            sampler,
            state.seed(),
            state.mcVersion(),
            debugTimingEnabled(),
            lod,
            tileOriginX,
            tileOriginZ,
            batch
        );
    }

    /** Test-only observation: the pyramid's assembly pass formed one staged wave group. */
    private void noteWaveAdmissionForTest(final int size) {
        if (waveSamplerFactoryForTest != null) {
            admittedWaveSizesForTest.add(size);
        }
    }

    /**
     * Render thread, from the shared upload queue's drain: the drained updates leave for the
     * texture pool, so the pyramid learns each predicted key's texture landed, and the
     * scheduler learns freed upload room exists (Ruling R7 - the drain is the only frame entry).
     */
    private void onPredictedDrain(final List<TileUpdate> drained) {
        for (final TileUpdate update : drained) {
            final TileKey key = update.key();
            if (PredictedTileKeys.isPredicted(key)) {
                pyramid.uploadLanded(key);
            }
        }
        scheduler.onUploadDrained();
    }

    /** Render thread: a predicted texture was evicted; the pyramid drops its residency flag. */
    private void onPredictedEvicted(final TileKey key) {
        if (PredictedTileKeys.isPredicted(key)) {
            pyramid.textureEvicted(key);
        }
    }

    /** Caller must hold the monitor and the debug-timing gate. */
    private void noteTimingDispatch(final TileKey key) {
        final ViewportRect rect = viewport;
        if (rect == null || !rect.contains(key)) {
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
        for (final TileKey key : pyramid.workKeysForTest()) {
            if (rect.contains(key)) {
                return false;
            }
        }
        return true;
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

    /**
     * After a landed composition invalidates its ancestor mip entries, requeues the ancestors
     * the current viewport covers - a demanded stale ancestor recomposes through the pyramid's
     * markStale (a composing ancestor only takes the flag and refreshes at commit).
     */
    private void invalidateCachedAncestorsAndQueueVisible(final TileKey key) {
        TileKey ancestor = key;
        while (ancestor.lod() < TileMath.MAX_LOD) {
            ancestor = new TileKey(
                ancestor.world(), ancestor.dimension(), ancestor.layerId(), ancestor.lod() + 1,
                Math.floorDiv(ancestor.tileX(), 2), Math.floorDiv(ancestor.tileZ(), 2)
            );
            source.invalidateCachedTile(ancestor);
            if (viewport != null && viewport.contains(ancestor)) {
                pyramid.markStale(ancestor);
            }
        }
    }

    static boolean supportsCorrectionBaseline(
        final CorrectionTile corrections,
        final String currentBaselineProfile
    ) {
        return PredictedTileSource.supportsCorrectionBaseline(corrections, currentBaselineProfile);
    }

    /** Test-support only: queued plus in-flight predicted keys, remapped onto the pyramid (R2). */
    public synchronized Set<TileKey> queuedOrInFlightKeysForTest() {
        return pyramid.workKeysForTest();
    }

    /** Test-support only: how many baseline plane sets the reuse cache currently holds. */
    synchronized int baselineCacheSizeForTest() {
        return source.baselineCacheSizeForTest();
    }

    /** Test-support only: the derived-plane entry one tile holds, or null. */
    PredictionMipCache.Tile mipEntryForTest(final TileKey key) {
        return source.mipEntryForTest(key);
    }

    /** Test-support only: queued (not yet dispatched) predicted tile keys, remapped onto the pyramid. */
    public synchronized Set<TileKey> pendingKeysForTest() {
        return pyramid.queuedKeysForTest();
    }

    /** Test-support only: every tile with work in the pipeline, remapped onto the pyramid. */
    public synchronized Set<TileKey> workKeysForTest() {
        return pyramid.workKeysForTest();
    }

    /** Test-support only: every tracked node key, remapped onto the pyramid. */
    public synchronized Set<TileKey> trackedKeysForTest() {
        return pyramid.viewportKeysForTest();
    }

    /**
     * Test seam for the wave reservation ledger: composition slots currently pinned by waves that
     * have not fully finished. Every live wave pins its whole size - its unfinished members count
     * through the scheduler's running set, its finished members through the ledger - so an
     * eight-member wave reads 8 from dispatch until its last member releases all of them; 0 when
     * quiescent. Same debug-seam category as {@link #tileOverworldStageNanosForTest()}.
     */
    int reservedWaveSlotsForTest() {
        return scheduler.reservedWaveSlotsForTest();
    }

    /** Test-support only: whether every queued/in-flight tile has drained. */
    public synchronized boolean isIdleForTest() {
        return pyramid.isIdleForTest() && source.lowerCoverageIdleForTest();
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
    }
}
