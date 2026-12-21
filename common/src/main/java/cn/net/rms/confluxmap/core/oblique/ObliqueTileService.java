package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.cache.RegionLoadAccess;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.predict.BaselineSampler;
import cn.net.rms.confluxmap.core.predict.NativeBaselineSampler;
import cn.net.rms.confluxmap.core.predict.PredictionDimensions;
import cn.net.rms.confluxmap.core.predict.PredictionPalette;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.pyramid.DemandRegistry;
import cn.net.rms.confluxmap.core.pyramid.InputEpochs;
import cn.net.rms.confluxmap.core.pyramid.TilePlane;
import cn.net.rms.confluxmap.core.pyramid.TilePyramid;
import cn.net.rms.confluxmap.core.pyramid.TileScheduler;
import cn.net.rms.confluxmap.core.pyramid.TileUploadBus;
import cn.net.rms.confluxmap.core.pyramid.UploadMailbox;
import cn.net.rms.confluxmap.core.pyramid.ViewportRect;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationListener;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Facade owning the 2.5D Lite Mode oblique tile pyramid, 5-slot 1-bit RAM shadow cache,
 * 2-tier shadow backfill scheduler, whole-screen synchronized shadow-slot switching, and
 * tick-acceleration {@code 14:00} lock (Sections 5.1 & 5.2).
 *
 * <p>A standard {@link TilePlane} peer: it registers on the shared {@link TileUploadBus} and
 * drains/requests/evicts through that boundary only. World mutations arrive through
 * {@link cn.net.rms.confluxmap.core.store.WorldMutationBus}; the viewport's region eviction pin
 * lives in the shared {@link ViewportPinRegistry}. No reference to the 2D plane exists here.
 */
public final class ObliqueTileService implements TilePlane, WorldMutationListener {
    /** Per-tile RAM shadow entry held ONLY for resident {@code LOD 0–1} tiles (~10.32 KiB slots + hit buffer). */
    public static final class ShadowTileState {
        final ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer;
        final ObliqueShadowCache.TileShadowSlots slots = new ObliqueShadowCache.TileShadowSlots();
        final AtomicLong revision = new AtomicLong(1L);

        ShadowTileState(final ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer, final long initialRevision) {
            this.hitBuffer = hitBuffer;
            this.revision.set(initialRevision);
        }

        public boolean isSlotComputed(final int slot) {
            return slots.isSlotComputed(slot);
        }

        public int computedMask() {
            return slots.computedMask();
        }

        public long revision() {
            return revision.get();
        }
    }

    /** Factory hook allowing tests to inject synthetic {@link BaselineSampler}s without native libs. */
    @FunctionalInterface
    public interface SamplerFactory {
        BaselineSampler create(int mcVersion, long seed, int nativeDim, int flags);
    }

    private record PredictedKey(
        long seed, int mcVersion, DimensionId dimension, int flags, PredictionPalette palette
    ) {
    }

    private final MapWorldService mapWorlds;
    private final ConfluxConfig config;
    private final TileUploadBus uploadBus;
    private final UploadMailbox uploads;
    private final ViewportPinRegistry viewportPins;
    private final Supplier<? extends RegionLoadAccess> regionLoads;
    private final PredictionState predictionState;
    private final Executor shadowExecutor;
    private final SamplerFactory samplerFactory;
    private final BooleanSupplier serverAllowsPrediction;

    private final InputEpochs epochs = new InputEpochs();
    private final ObliqueAdmission admission = new ObliqueAdmission();
    private final TileScheduler<ObliqueTileKey> scheduler;
    private final TilePyramid<ObliqueTileKey> pyramid;

    private final Map<ObliqueTileKey, ShadowTileState> shadowStates = new ConcurrentHashMap<>();
    private final TickAccelerationLock tickAccelerationLock = new TickAccelerationLock();
    private final AtomicBoolean shadowWorkerScheduled = new AtomicBoolean(false);
    private final AtomicLong sessionEpoch = new AtomicLong(1L);
    private final AtomicLong nextShadowRevision = new AtomicLong(1L);

    private volatile CompositeColumnView.PredictedSource overridePredictedSource;
    private volatile PredictedKey cachedPredictedKey;
    private volatile PredictedColumnProvider cachedPredictedProvider;
    private volatile boolean terrainDiffMode;
    private volatile boolean shadowsEnabled = true;

    /** Latest visible {@code LOD 0–1} keys & target shadow slot published by the 2.5D viewport. */
    private volatile List<ObliqueTileKey> visibleDetailKeys = List.of();
    private volatile int targetShadowSlot = DaylightAtmosphere.LOCKED_SHADOW_SLOT;
    private volatile int displayShadowSlot = DaylightAtmosphere.LOCKED_SHADOW_SLOT;

    public ObliqueTileService(
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final ConfluxConfig config,
        final TileUploadBus uploadBus,
        final ViewportPinRegistry viewportPins,
        final Supplier<? extends RegionLoadAccess> regionLoads,
        final PredictionState predictionState,
        final BooleanSupplier serverAllowsPrediction
    ) {
        this(
            mapWorlds, executors, config, uploadBus, viewportPins, regionLoads, predictionState,
            executors.side(), NativeBaselineSampler::new, serverAllowsPrediction
        );
    }

    public ObliqueTileService(
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final ConfluxConfig config,
        final TileUploadBus uploadBus,
        final ViewportPinRegistry viewportPins,
        final Supplier<? extends RegionLoadAccess> regionLoads,
        final PredictionState predictionState,
        final Executor shadowExecutor,
        final SamplerFactory samplerFactory,
        final BooleanSupplier serverAllowsPrediction
    ) {
        this.mapWorlds = mapWorlds;
        this.config = config;
        this.uploadBus = uploadBus == null ? new TileUploadBus() : uploadBus;
        this.uploads = this.uploadBus.mailbox();
        this.viewportPins = viewportPins == null ? new ViewportPinRegistry() : viewportPins;
        this.regionLoads = regionLoads == null ? () -> null : regionLoads;
        this.predictionState = predictionState;
        this.shadowExecutor = shadowExecutor;
        this.samplerFactory = samplerFactory;
        this.serverAllowsPrediction = serverAllowsPrediction == null ? () -> true : serverAllowsPrediction;

        this.scheduler = new TileScheduler<>(executors, this.uploads);
        this.pyramid = new TilePyramid<>(scheduler, epochs);
        this.pyramid.bindUploads(this.uploads);
        this.pyramid.attachSource(new ObliqueTileSource(
            admission, this::createColumnView, this::onBaseTileHits, sessionEpoch::get
        ));
        this.uploadBus.registerPlane(this);
    }

    @Override
    public boolean owns(final TileCacheKey key) {
        return key != null && key.kind() == TileCacheKey.Kind.OBLIQUE_25D;
    }

    @Override
    public void requestTile(final TileCacheKey key) {
        if (key instanceof ObliqueTileKey) {
            requestTile((ObliqueTileKey) key);
        }
    }

    @Override
    public void onUploadsDrained(final List<TileUpdate> drained) {
        for (final TileUpdate update : drained) {
            final TileCacheKey key = update.key();
            if (owns(key)) {
                pyramid.uploadLanded((ObliqueTileKey) key);
            }
        }
        scheduler.onUploadDrained();
    }

    @Override
    public void onUploadCapacityFreed() {
        scheduler.onUploadDrained();
    }

    @Override
    public void onUploadDisplaced(final TileCacheKey key) {
        if (!owns(key)) {
            return;
        }
        final MapWorld world = mapWorlds.current();
        if (world == null
            || !key.world().equals(world.session().world())
            || !key.dimension().equals(world.session().dimension())) {
            // A session change already invalidated the tile; the teardown dropped its uploads.
            return;
        }
        // Force-rework: the demanded stale-eligible node recomposes; an undemanded key parks
        // until its demand returns (the pyramid's I3 re-check).
        pyramid.requestTile((ObliqueTileKey) key);
    }

    @Override
    public void onTileEvicted(final TileCacheKey key) {
        if (!owns(key)) {
            return;
        }
        final ObliqueTileKey obliqueKey = (ObliqueTileKey) key;
        pyramid.textureEvicted(obliqueKey);
        shadowStates.remove(obliqueKey);
    }

    @Override
    public void onChunksChanged(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<ChunkDelta> chunks
    ) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        invalidateChunkBatch(dimension, layer.type(), chunks, false);
    }

    @Override
    public void onShellsChanged(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<ChunkDelta> chunks
    ) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        invalidateChunkBatch(dimension, layer.type(), chunks, true);
    }

    /**
     * Disk cache or import populated regions (Frame 1): invalidates every 2.5D tile intersecting
     * each freshly loaded region, coarse {@code LOD 2–6} included.
     */
    @Override
    public void onRegionsLoaded(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<RegionCoord> regions
    ) {
        if (regions == null || regions.isEmpty()) {
            return;
        }
        invalidateRegionBatch(dimension, layer.type(), regions, false);
    }

    private volatile long activeSessionToken = -1L;

    @Override
    public void onRegionShellsHydrated(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
        final long current = activeSessionToken;
        if (current != -1L && sessionToken != current) {
            return;
        }
        final float minWx = regionX << 8;
        final float minWz = regionZ << 8;
        invalidateWorldBoxByLayerType(
            dimension, layerType,
            minWx, CompositeColumnView.DEFAULT_MIN_Y, minWz,
            minWx + 256.0f, 384.0f, minWz + 256.0f,
            true
        );
    }

    /** Test seam: inject a synthetic {@link CompositeColumnView.PredictedSource}. */
    public void setOverridePredictedSourceForTest(final CompositeColumnView.PredictedSource source) {
        this.overridePredictedSource = source;
    }

    public void setTerrainDiffMode(final boolean enabled) {
        if (this.terrainDiffMode != enabled) {
            this.terrainDiffMode = enabled;
            invalidateAllBaseTiles();
        }
    }

    public boolean isTerrainDiffMode() {
        return terrainDiffMode;
    }

    public void setShadowsEnabled(final boolean enabled) {
        this.shadowsEnabled = enabled;
    }

    public boolean isShadowsEnabled() {
        return shadowsEnabled;
    }

    public TickAccelerationLock tickAccelerationLock() {
        return tickAccelerationLock;
    }

    /** Main thread: clear all oblique nodes, RAM shadows, and predicted caches on session change. */
    public void onSessionChanged(final SessionGuard.Session session) {
        activeSessionToken = session != null ? session.token() : -1L;
        sessionEpoch.incrementAndGet();
        pyramid.clearDemand(DemandRegistry.OBLIQUE_FULLSCREEN);
        scheduler.abandonRunning();
        for (final InputEpochs.Input input : InputEpochs.Input.values()) {
            epochs.bump(input);
        }
        // Drop only this plane's queued uploads from the shared mailbox after epochs are bumped
        // and running work abandoned so no in-flight worker can enqueue a stale-session tile
        // behind this cleanup. Other planes' pending work survives and learns of freed capacity.
        pyramid.discardQueuedUploads(uploadBus, this::owns);
        pyramid.clearAll();
        shadowStates.clear();
        visibleDetailKeys = List.of();
        cachedPredictedKey = null;
        cachedPredictedProvider = null;
        tickAccelerationLock.reset();
        viewportPins.unpin(DemandRegistry.OBLIQUE_FULLSCREEN);
    }

    /** Marks all resident/demanded oblique base tiles stale (e.g. map color style or diff mode changed). */
    public void invalidateAllBaseTiles() {
        epochs.bump(InputEpochs.Input.MAP_COLOR_STYLE);
        shadowStates.clear();
    }

    /**
     * Publishes the active 2.5D viewport geometry, visible {@code LOD 0–1} keys, and eviction-pin
     * world region bounds to the shared {@link ViewportPinRegistry} (Section 3.2.5 & 5.2).
     */
    public void setViewport(
        final MapLayer layer,
        final CardinalYaw yaw,
        final int lod,
        final int minU,
        final int maxU,
        final int minV,
        final int maxV,
        final float centerU,
        final float centerV,
        final List<ObliqueTileKey> visibleDetail,
        final ViewportPinRegistry.RegionBounds regionBounds
    ) {
        admission.setViewportCenter(centerU, centerV);
        if (regionBounds != null) {
            viewportPins.pin(DemandRegistry.OBLIQUE_FULLSCREEN, regionBounds);
        }
        pyramid.setDemand(
            DemandRegistry.OBLIQUE_FULLSCREEN,
            new ViewportRect(lod, minU, maxU, minV, maxV)
        );
        this.visibleDetailKeys = visibleDetail == null ? List.of() : List.copyOf(visibleDetail);
        if (shadowsEnabled && !this.visibleDetailKeys.isEmpty()) {
            scheduleShadowWorker();
        }
    }

    /** Ends 2.5D viewport demand and releases the 2.5D region eviction pin. */
    public void clearViewport() {
        pyramid.clearDemand(DemandRegistry.OBLIQUE_FULLSCREEN);
        visibleDetailKeys = List.of();
        viewportPins.unpin(DemandRegistry.OBLIQUE_FULLSCREEN);
    }

    /** Requests a missing or stale 2.5D base tile for composition. */
    public void requestTile(final ObliqueTileKey key) {
        if (key == null) {
            return;
        }
        pyramid.requestTile(key);
    }

    /** Demands a batch of tiles (e.g., visible viewport or 1-tile ring). */
    public void demandTiles(final List<ObliqueTileKey> keys, final int tier) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        pyramid.demandTiles(keys, tier);
    }

    /** True when {@code key}'s current GPU base texture matches current inputs. */
    public boolean isTileCurrent(final ObliqueTileKey key) {
        return pyramid.current(key);
    }

    /**
     * Updates the target daylight hour/shadow slot and resolves the whole-screen synchronized
     * display shadow slot (Section 5.2: NEVER mix shadow angles across tiles on screen!).
     *
     * @return the shadow slot {@code 0..4} that EVERY visible {@code LOD 0–1} tile should display
     */
    public int resolveSynchronizedShadowSlot(final DaylightAtmosphere.HourPreset targetPreset) {
        final int target = targetPreset.shadowSlot();
        this.targetShadowSlot = target;
        final List<ObliqueTileKey> visible = this.visibleDetailKeys;
        if (visible.isEmpty()) {
            this.displayShadowSlot = target;
            return target;
        }

        boolean hasAnyReadyState = false;
        boolean allTargetReady = true;
        final int prevDisplay = this.displayShadowSlot;
        boolean allPrevReady = prevDisplay >= 0 && prevDisplay < DaylightAtmosphere.SHADOW_SLOT_COUNT;

        for (final ObliqueTileKey key : visible) {
            if (key.lod() > ObliqueShadowCache.MAX_SHADOW_LOD) {
                continue;
            }
            final ShadowTileState state = shadowStates.get(key);
            if (state == null || state.computedMask() == 0) {
                // Base tile hasn't finished rasterizing or has no shadow slot yet; don't abort a
                // synchronized transition across already-shaded tiles on screen.
                continue;
            }
            hasAnyReadyState = true;
            if (!state.isSlotComputed(target)) {
                allTargetReady = false;
            }
            if (allPrevReady && !state.isSlotComputed(prevDisplay)) {
                allPrevReady = false;
            }
        }

        if (!hasAnyReadyState) {
            this.displayShadowSlot = target;
            return target;
        }
        if (allTargetReady) {
            this.displayShadowSlot = target;
            return target;
        }
        if (allPrevReady) {
            // Keep the previous angle uniformly across the entire screen until target finishes
            scheduleShadowWorker();
            return prevDisplay;
        }
        // Fresh viewport after pan/zoom where prevDisplay isn't uniformly computed either:
        // adopt target uniformly so arriving shadows fade in at one coherent angle (never mixed!)
        this.displayShadowSlot = target;
        scheduleShadowWorker();
        return target;
    }

    /** Returns the RAM shadow state for {@code key}, or {@code null} if absent / LOD 2+. */
    public ShadowTileState shadowState(final ObliqueTileKey key) {
        return shadowStates.get(key);
    }

    /**
     * Unpacks the {@code 128x128 RGBA8} shadow + AO + warm-glow overlay for {@code key} at
     * {@code displaySlot} combined with {@code atmospherePreset}'s tint/glow parameters.
     * Returns {@code null} if {@code key} has no hit buffer yet or {@code displaySlot} isn't computed.
     */
    public int[] unpackShadowOverlay(
        final ObliqueTileKey key,
        final DaylightAtmosphere.HourPreset atmospherePreset,
        final int displaySlot
    ) {
        if (key == null || key.lod() > ObliqueShadowCache.MAX_SHADOW_LOD) {
            return null;
        }
        final ShadowTileState state = shadowStates.get(key);
        if (state == null || !state.isSlotComputed(displaySlot)) {
            return null;
        }
        final ObliqueColumnSource view = createColumnView(key, true);
        final DaylightAtmosphere.HourPreset effectivePreset =
            atmospherePreset.shadowSlot() == displaySlot
                ? atmospherePreset
                : new DaylightAtmosphere.HourPreset(
                    atmospherePreset.index(),
                    atmospherePreset.hour24(),
                    atmospherePreset.label(),
                    displaySlot,
                    atmospherePreset.baseTintRgb(),
                    atmospherePreset.shadowRgb(),
                    atmospherePreset.maxShadowAlpha(),
                    atmospherePreset.aoStrength(),
                    atmospherePreset.nightGlowStrength(),
                    atmospherePreset.night()
                );
        return ObliqueShadowCache.unpackRgba8Overlay(state.slots, effectivePreset, state.hitBuffer, view);
    }

    /**
     * Invalidates affected 2.5D base tiles AND shadow slots across {@code oldBounds ∪ newBounds}
     * (plus {@link ObliqueShadowCache#MAX_SHADOW_STEPS} margin for shadow neighbors) so built or
     * demolished structures never leave ghost shadows (Section 5.2).
     */
    public void onChunkUpdated(
        final MapLayer layer,
        final int chunkX,
        final int chunkZ,
        final int minY,
        final int maxY
    ) {
        final int minWx = chunkX << 4;
        final int maxWx = minWx + 15;
        final int minWz = chunkZ << 4;
        final int maxWz = minWz + 15;
        final boolean knownBounds = minY <= maxY;
        final int loY = knownBounds ? minY : CompositeColumnView.DEFAULT_MIN_Y;
        final int hiY = knownBounds ? maxY : CompositeColumnView.DEFAULT_MAX_Y;
        invalidateWorldBox(layer, minWx, loY, minWz, maxWx + 1, hiY + 1, maxWz + 1, false);
    }

    /**
     * Called when lazy Frame 2 shell hydration finishes for a region (Section 3.2.2) or when
     * Frame 1 columns finish loading from disk.
     */
    public void onRegionHydrated(
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ,
        final boolean detailOnly
    ) {
        final int minWx = regionX << 8;
        final int maxWx = minWx + 256;
        final int minWz = regionZ << 8;
        final int maxWz = minWz + 256;
        invalidateWorldBoxByLayerType(
            layerType,
            minWx, CompositeColumnView.DEFAULT_MIN_Y, minWz,
            maxWx, 384, maxWz,
            detailOnly
        );
    }

    /** Convenience hook matching Frame 2 shell hydration events. */
    public void onShellHydrated(final MapLayer.Type layerType, final int regionX, final int regionZ) {
        onRegionHydrated(layerType, regionX, regionZ, true);
    }

    /** Exact block pick at oblique coordinates {@code (u, v)} on the active live world view. */
    public ObliqueProjection.PickHit pickBlock(
        final MapLayer layer,
        final CardinalYaw yaw,
        final float u,
        final float v
    ) {
        final MapWorld world = mapWorlds.current();
        if (world == null) {
            return null;
        }
        final ObliqueTileKey probeKey = new ObliqueTileKey(
            world.session().world(), world.session().dimension(), layer, yaw, 0, 0, 0
        );
        final ObliqueColumnSource view = createColumnView(probeKey, true);
        if (view == null) {
            return null;
        }
        return ObliqueProjection.liteDefault(yaw).pickBlock(u, v, view);
    }

    /** Creates an {@link ObliqueColumnSource} snapshot for {@code key}, or null if session mismatch. */
    public ObliqueColumnSource createColumnView(final ObliqueTileKey key) {
        return createColumnView(key, false);
    }

    private ObliqueColumnSource createColumnView(
        final ObliqueTileKey key,
        final boolean cacheOnlyPredicted
    ) {
        final MapWorld world = mapWorlds.current();
        if (world == null
            || !key.world().equals(world.session().world())
            || !key.dimension().equals(world.session().dimension())) {
            return null;
        }
        final ColumnStore store = world.store(key.baseLayer());
        final RegionLoadAccess loads = cacheOnlyPredicted ? null : regionLoads.get();
        CompositeColumnView.PredictedSource pred = resolvePredictedSource(key.dimension(), key.baseLayer());
        if (cacheOnlyPredicted && pred instanceof PredictedColumnProvider provider) {
            pred = provider.cacheOnlyView();
        }
        final int sampleLod = key.lod() >= 2 ? Math.min(4, key.lod() - 1) : 0;
        return new WorldCompositeColumnView(
            store,
            key.baseLayer().type(),
            loads,
            config.mapColorStyle,
            pred,
            terrainDiffMode,
            sampleLod,
            CompositeColumnView.DEFAULT_MIN_Y,
            CompositeColumnView.DEFAULT_MAX_Y
        );
    }

    /** Total RAM bytes currently consumed by resident 5-slot 1-bit shadow buffers. */
    public long shadowSlotRamBytes() {
        return (long) shadowStates.size() * ObliqueShadowCache.TOTAL_RAM_BYTES_PER_TILE;
    }

    public int residentShadowTileCount() {
        return shadowStates.size();
    }

    public boolean isIdleForTest() {
        return pyramid.isIdleForTest() && !shadowWorkerScheduled.get();
    }

    private void onBaseTileHits(
        final ObliqueTileKey key,
        final ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer
    ) {
        final long epochBefore = sessionEpoch.get();
        final MapWorld world = mapWorlds.current();
        if (world == null
            || !key.world().equals(world.session().world())
            || !key.dimension().equals(world.session().dimension())) {
            return;
        }
        final ShadowTileState state = new ShadowTileState(hitBuffer, nextShadowRevision.getAndIncrement());
        shadowStates.put(key, state);
        if (sessionEpoch.get() != epochBefore) {
            shadowStates.remove(key, state);
            return;
        }
        if (shadowsEnabled) {
            scheduleShadowWorker();
        }
    }

    private void invalidateWorldBox(
        final MapLayer layer,
        final float minWx, final float minY, final float minWz,
        final float maxWx, final float maxY, final float maxWz,
        final boolean detailOnly
    ) {
        invalidateWorldBoxByLayerType(null, layer.type(), minWx, minY, minWz, maxWx, maxY, maxWz, detailOnly);
    }

    private void invalidateWorldBoxByLayerType(
        final MapLayer.Type layerType,
        final float minWx, final float minY, final float minWz,
        final float maxWx, final float maxY, final float maxWz,
        final boolean detailOnly
    ) {
        invalidateWorldBoxByLayerType(null, layerType, minWx, minY, minWz, maxWx, maxY, maxWz, detailOnly);
    }

    private void invalidateWorldBoxByLayerType(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final float minWx, final float minY, final float minWz,
        final float maxWx, final float maxY, final float maxWz,
        final boolean detailOnly
    ) {
        final float vScale = ObliqueProjection.STEP3_SCALE;

        pyramid.markStaleMatching(key -> {
            if (key.baseLayer().type() != layerType) {
                return false;
            }
            if (dimension != null && !dimension.equals(key.dimension())) {
                return false;
            }
            if (detailOnly && key.lod() > 1) {
                return false;
            }
            return tileIntersectsWorldBox(key, minWx, minY, minWz, maxWx, maxY, maxWz, vScale, 0.0f);
        });

        // Clear 5-bit computedMask across the LOD-scaled shadow-expanded footprint so no ghost shadow survives!
        boolean anyCleared = false;
        for (final Map.Entry<ObliqueTileKey, ShadowTileState> entry : shadowStates.entrySet()) {
            final ObliqueTileKey key = entry.getKey();
            if (key.baseLayer().type() != layerType) {
                continue;
            }
            if (dimension != null && !dimension.equals(key.dimension())) {
                continue;
            }
            final float stepScale = key.lod() <= 1 ? 1.0f : (float) (1 << (key.lod() - 1));
            final float shadowPad = ObliqueShadowCache.MAX_SHADOW_STEPS * stepScale + 4.0f;
            if (tileIntersectsWorldBox(key, minWx, minY, minWz, maxWx, maxY, maxWz, vScale, shadowPad)) {
                entry.getValue().slots.invalidateAll();
                entry.getValue().revision.set(nextShadowRevision.getAndIncrement());
                anyCleared = true;
            }
        }
        if (anyCleared && shadowsEnabled) {
            scheduleShadowWorker();
        }
    }

    /** Single-pass batch invalidation for chunk deltas using a union AABB pre-reject. */
    private void invalidateChunkBatch(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final List<ChunkDelta> chunks,
        final boolean detailOnly
    ) {
        if (chunks.size() == 1) {
            final ChunkDelta c = chunks.get(0);
            final float minWx = c.chunkX() << 4;
            final float minWz = c.chunkZ() << 4;
            invalidateWorldBoxByLayerType(
                dimension, layerType, minWx, c.minY(), minWz, minWx + 16.0f, c.maxY() + 1.0f, minWz + 16.0f, detailOnly
            );
            return;
        }
        float uMinWx = Float.POSITIVE_INFINITY, uMaxWx = Float.NEGATIVE_INFINITY;
        float uMinY = Float.POSITIVE_INFINITY, uMaxY = Float.NEGATIVE_INFINITY;
        float uMinWz = Float.POSITIVE_INFINITY, uMaxWz = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < chunks.size(); i++) {
            final ChunkDelta c = chunks.get(i);
            final float wx = c.chunkX() << 4;
            final float wz = c.chunkZ() << 4;
            if (wx < uMinWx) uMinWx = wx;
            if (wx + 16.0f > uMaxWx) uMaxWx = wx + 16.0f;
            if (c.minY() < uMinY) uMinY = c.minY();
            if (c.maxY() + 1.0f > uMaxY) uMaxY = c.maxY() + 1.0f;
            if (wz < uMinWz) uMinWz = wz;
            if (wz + 16.0f > uMaxWz) uMaxWz = wz + 16.0f;
        }
        final float fMinWx = uMinWx, fMaxWx = uMaxWx, fMinY = uMinY, fMaxY = uMaxY, fMinWz = uMinWz, fMaxWz = uMaxWz;
        final float vScale = ObliqueProjection.STEP3_SCALE;

        pyramid.markStaleMatching(key -> {
            if (key.baseLayer().type() != layerType) return false;
            if (dimension != null && !dimension.equals(key.dimension())) return false;
            if (detailOnly && key.lod() > 1) return false;
            if (!tileIntersectsWorldBox(key, fMinWx, fMinY, fMinWz, fMaxWx, fMaxY, fMaxWz, vScale, 0.0f)) {
                return false;
            }
            for (int i = 0; i < chunks.size(); i++) {
                final ChunkDelta c = chunks.get(i);
                final float wx = c.chunkX() << 4;
                final float wz = c.chunkZ() << 4;
                if (tileIntersectsWorldBox(key, wx, c.minY(), wz, wx + 16.0f, c.maxY() + 1.0f, wz + 16.0f, vScale, 0.0f)) {
                    return true;
                }
            }
            return false;
        });

        boolean anyCleared = false;
        for (final Map.Entry<ObliqueTileKey, ShadowTileState> entry : shadowStates.entrySet()) {
            final ObliqueTileKey key = entry.getKey();
            if (key.baseLayer().type() != layerType) continue;
            if (dimension != null && !dimension.equals(key.dimension())) continue;
            final float stepScale = key.lod() <= 1 ? 1.0f : (float) (1 << (key.lod() - 1));
            final float shadowPad = ObliqueShadowCache.MAX_SHADOW_STEPS * stepScale + 4.0f;
            if (!tileIntersectsWorldBox(key, fMinWx, fMinY, fMinWz, fMaxWx, fMaxY, fMaxWz, vScale, shadowPad)) {
                continue;
            }
            for (int i = 0; i < chunks.size(); i++) {
                final ChunkDelta c = chunks.get(i);
                final float wx = c.chunkX() << 4;
                final float wz = c.chunkZ() << 4;
                if (tileIntersectsWorldBox(key, wx, c.minY(), wz, wx + 16.0f, c.maxY() + 1.0f, wz + 16.0f, vScale, shadowPad)) {
                    entry.getValue().slots.invalidateAll();
                    entry.getValue().revision.set(nextShadowRevision.getAndIncrement());
                    anyCleared = true;
                    break;
                }
            }
        }
        if (anyCleared && shadowsEnabled) {
            scheduleShadowWorker();
        }
    }

    /** Single-pass batch invalidation for region loads using a union AABB pre-reject. */
    private void invalidateRegionBatch(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final List<RegionCoord> regions,
        final boolean detailOnly
    ) {
        if (regions.size() == 1) {
            final RegionCoord r = regions.get(0);
            final float minWx = r.regionX() << 8;
            final float minWz = r.regionZ() << 8;
            invalidateWorldBoxByLayerType(
                dimension, layerType, minWx, CompositeColumnView.DEFAULT_MIN_Y, minWz,
                minWx + 256.0f, 384.0f, minWz + 256.0f, detailOnly
            );
            return;
        }
        float uMinWx = Float.POSITIVE_INFINITY, uMaxWx = Float.NEGATIVE_INFINITY;
        float uMinWz = Float.POSITIVE_INFINITY, uMaxWz = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < regions.size(); i++) {
            final RegionCoord r = regions.get(i);
            final float wx = r.regionX() << 8;
            final float wz = r.regionZ() << 8;
            if (wx < uMinWx) uMinWx = wx;
            if (wx + 256.0f > uMaxWx) uMaxWx = wx + 256.0f;
            if (wz < uMinWz) uMinWz = wz;
            if (wz + 256.0f > uMaxWz) uMaxWz = wz + 256.0f;
        }
        final float fMinWx = uMinWx, fMaxWx = uMaxWx, fMinWz = uMinWz, fMaxWz = uMaxWz;
        final float minY = CompositeColumnView.DEFAULT_MIN_Y;
        final float maxY = 384.0f;
        final float vScale = ObliqueProjection.STEP3_SCALE;

        pyramid.markStaleMatching(key -> {
            if (key.baseLayer().type() != layerType) return false;
            if (dimension != null && !dimension.equals(key.dimension())) return false;
            if (detailOnly && key.lod() > 1) return false;
            if (!tileIntersectsWorldBox(key, fMinWx, minY, fMinWz, fMaxWx, maxY, fMaxWz, vScale, 0.0f)) {
                return false;
            }
            for (int i = 0; i < regions.size(); i++) {
                final RegionCoord r = regions.get(i);
                final float wx = r.regionX() << 8;
                final float wz = r.regionZ() << 8;
                if (tileIntersectsWorldBox(key, wx, minY, wz, wx + 256.0f, maxY, wz + 256.0f, vScale, 0.0f)) {
                    return true;
                }
            }
            return false;
        });

        boolean anyCleared = false;
        for (final Map.Entry<ObliqueTileKey, ShadowTileState> entry : shadowStates.entrySet()) {
            final ObliqueTileKey key = entry.getKey();
            if (key.baseLayer().type() != layerType) continue;
            if (dimension != null && !dimension.equals(key.dimension())) continue;
            final float stepScale = key.lod() <= 1 ? 1.0f : (float) (1 << (key.lod() - 1));
            final float shadowPad = ObliqueShadowCache.MAX_SHADOW_STEPS * stepScale + 4.0f;
            if (!tileIntersectsWorldBox(key, fMinWx, minY, fMinWz, fMaxWx, maxY, fMaxWz, vScale, shadowPad)) {
                continue;
            }
            for (int i = 0; i < regions.size(); i++) {
                final RegionCoord r = regions.get(i);
                final float wx = r.regionX() << 8;
                final float wz = r.regionZ() << 8;
                if (tileIntersectsWorldBox(key, wx, minY, wz, wx + 256.0f, maxY, wz + 256.0f, vScale, shadowPad)) {
                    entry.getValue().slots.invalidateAll();
                    entry.getValue().revision.set(nextShadowRevision.getAndIncrement());
                    anyCleared = true;
                    break;
                }
            }
        }
        if (anyCleared && shadowsEnabled) {
            scheduleShadowWorker();
        }
    }

    private static boolean tileIntersectsWorldBox(
        final ObliqueTileKey key,
        final float minWx, final float minY, final float minWz,
        final float maxWx, final float maxY, final float maxWz,
        final float vScale,
        final float padUnits
    ) {
        final CardinalYaw yaw = key.yaw();
        final float rxA = yaw.worldToRx(minWx, minWz);
        final float rxB = yaw.worldToRx(maxWx, maxWz);
        final float uLo = Math.min(rxA, rxB) - padUnits;
        final float uHi = Math.max(rxA, rxB) + padUnits;
        final float tileU0 = key.originU();
        final float tileU1 = tileU0 + key.spanUnits();
        if (uHi <= tileU0 || uLo >= tileU1) {
            return false;
        }
        final float rzA = yaw.worldToRz(minWx, minWz);
        final float rzB = yaw.worldToRz(maxWx, maxWz);
        final float rzLo = Math.min(rzA, rzB) - padUnits;
        final float rzHi = Math.max(rzA, rzB) + padUnits;
        final float vLo = (rzLo - maxY) * vScale - padUnits * vScale;
        final float vHi = (rzHi - minY) * vScale + padUnits * vScale;
        final float tileV0 = key.originV();
        final float tileV1 = tileV0 + key.spanUnits();
        return vHi > tileV0 && vLo < tileV1;
    }

    private void scheduleShadowWorker() {
        if (!shadowsEnabled || !shadowWorkerScheduled.compareAndSet(false, true)) {
            return;
        }
        final long epoch = sessionEpoch.get();
        try {
            shadowExecutor.execute(() -> runShadowBackfillLoop(epoch));
        } catch (final RejectedExecutionException ignored) {
            shadowWorkerScheduled.set(false);
        }
    }

    /**
     * 2-tier shadow backfill worker (Section 5.2):
     * <ul>
     *   <li>Tier 1: visible {@code LOD 0–1} tiles missing {@code targetShadowSlot}.</li>
     *   <li>Tier 2: visible {@code LOD 0–1} tiles missing the next clockwise shadow slot
     *       {@code (targetShadowSlot + 1) % 5}.</li>
     *   <li>Off-screen ring tiles are NEVER pre-computed.</li>
     * </ul>
     */
    private void runShadowBackfillLoop(final long epoch) {
        boolean abortedOnNullView = false;
        try {
            while (epoch == sessionEpoch.get() && shadowsEnabled) {
                final ShadowJob next = pickNextShadowJob();
                if (next == null) {
                    return;
                }
                final ObliqueColumnSource view = createColumnView(next.key);
                if (view == null) {
                    abortedOnNullView = true;
                    return;
                }
                if (!next.state.isSlotComputed(next.slot)) {
                    final boolean committed = ObliqueShadowCache.computeSlot(
                        next.state.slots,
                        next.slot,
                        next.key,
                        ObliqueProjection.liteDefault(next.key.yaw()),
                        view,
                        next.state.hitBuffer
                    );
                    if (committed) {
                        next.state.revision.set(nextShadowRevision.getAndIncrement());
                    }
                }
            }
        } finally {
            shadowWorkerScheduled.set(false);
            // Re-check once after releasing flag to close any wake-up race, unless aborted on null view
            if (!abortedOnNullView && epoch == sessionEpoch.get() && shadowsEnabled && pickNextShadowJob() != null) {
                scheduleShadowWorker();
            }
        }
    }

    private record ShadowJob(ObliqueTileKey key, ShadowTileState state, int slot) {
    }

    private ShadowJob pickNextShadowJob() {
        final List<ObliqueTileKey> visible = this.visibleDetailKeys;
        if (visible.isEmpty()) {
            return null;
        }
        final int tier1Slot = Math.max(0, Math.min(DaylightAtmosphere.SHADOW_SLOT_COUNT - 1, this.targetShadowSlot));
        final int tier2Slot = (tier1Slot + 1) % DaylightAtmosphere.SHADOW_SLOT_COUNT;

        // Tier 1: visible tiles missing current target slot
        for (final ObliqueTileKey key : visible) {
            if (key.lod() > ObliqueShadowCache.MAX_SHADOW_LOD) {
                continue;
            }
            final ShadowTileState st = shadowStates.get(key);
            if (st != null && !st.isSlotComputed(tier1Slot)) {
                return new ShadowJob(key, st, tier1Slot);
            }
        }
        // Tier 2: visible tiles missing next clockwise slot
        for (final ObliqueTileKey key : visible) {
            if (key.lod() > ObliqueShadowCache.MAX_SHADOW_LOD) {
                continue;
            }
            final ShadowTileState st = shadowStates.get(key);
            if (st != null && !st.isSlotComputed(tier2Slot)) {
                return new ShadowJob(key, st, tier2Slot);
            }
        }
        return null;
    }

    private CompositeColumnView.PredictedSource resolvePredictedSource(
        final DimensionId dimension,
        final MapLayer layer
    ) {
        if (overridePredictedSource != null) {
            return overridePredictedSource;
        }
        if (predictionState == null
            || !config.predictionEnabled
            || !config.obliqueShowPrediction
            || !serverAllowsPrediction.getAsBoolean()) {
            return null;
        }
        if (layer.type() != MapLayer.Type.SURFACE && layer.type() != MapLayer.Type.END_SURFACE) {
            return null;
        }
        if (!predictionState.cubiomesBacked(dimension)) {
            return null;
        }
        final boolean isEnd = PredictionDimensions.isEnd(dimension);
        final int nativeDim = PredictionDimensions.nativeDim(dimension);
        final int flags = predictionState.cubiomesFlags(dimension);
        final PredictedKey pKey = new PredictedKey(
            predictionState.seed(),
            predictionState.mcVersion(),
            dimension,
            flags,
            predictionState.palette()
        );
        if (pKey.equals(cachedPredictedKey) && cachedPredictedProvider != null) {
            return cachedPredictedProvider;
        }
        synchronized (this) {
            if (pKey.equals(cachedPredictedKey) && cachedPredictedProvider != null) {
                return cachedPredictedProvider;
            }
            final BaselineSampler sampler = samplerFactory.create(
                pKey.mcVersion(), pKey.seed(), nativeDim, pKey.flags()
            );
            final PredictedColumnProvider provider = new PredictedColumnProvider(
                sampler, pKey.seed(), pKey.palette(), isEnd
            );
            cachedPredictedKey = pKey;
            cachedPredictedProvider = provider;
            return provider;
        }
    }
}
