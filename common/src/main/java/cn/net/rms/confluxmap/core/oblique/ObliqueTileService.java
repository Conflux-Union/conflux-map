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
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import cn.net.rms.confluxmap.core.pyramid.TileNode;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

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
    private static final Logger LOGGER = LogManager.getLogger(ObliqueTileService.class);

    /**
     * Per-tile RAM shadow entry held for resident {@code LOD 0–MAX_SHADOW_LOD} tiles
     * (10,565 B 5-slot bitset + 229,376 B {@code 128x128} hit buffer ≈ 234.3 KiB).
     */
    public static final class ShadowTileState {
        final ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer;
        final ObliqueShadowCache.TileShadowSlots slots = new ObliqueShadowCache.TileShadowSlots();
        final AtomicLong revision = new AtomicLong(1L);
        final AtomicInteger failedMask = new AtomicInteger();

        ShadowTileState(final ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer, final long initialRevision) {
            this.hitBuffer = hitBuffer;
            this.revision.set(initialRevision);
        }

        public boolean isSlotComputed(final int slot) {
            return slots.isSlotComputed(slot);
        }

        boolean isSlotFailed(final int slot) {
            return (failedMask.get() & (1 << slot)) != 0;
        }

        boolean markSlotFailed(final int slot) {
            final int bit = 1 << slot;
            return (failedMask.getAndUpdate(mask -> mask | bit) & bit) == 0;
        }

        void clearFailedSlots() {
            failedMask.set(0);
        }

        public int computedMask() {
            return slots.computedMask();
        }

        public long revision() {
            return revision.get();
        }
    }

    private record StagedShadowHit(
        ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer,
        long sessionEpoch,
        long shadowEpoch
    ) {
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
    private final Map<TileNode<ObliqueTileKey>, StagedShadowHit> stagedShadowHits = new ConcurrentHashMap<>();
    private final TickAccelerationLock tickAccelerationLock = new TickAccelerationLock();
    private final AtomicBoolean shadowWorkerScheduled = new AtomicBoolean(false);
    private final AtomicLong sessionEpoch = new AtomicLong(1L);
    private final AtomicLong shadowEpoch = new AtomicLong(1L);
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
            admission,
            this::createColumnView,
            new ObliqueTileSource.HitBufferLifecycle() {
                @Override
                public void stage(
                    final TileNode<ObliqueTileKey> node,
                    final ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer,
                    final long startSessionEpoch,
                    final long startShadowEpoch
                ) {
                    stageShadowHit(node, hitBuffer, startSessionEpoch, startShadowEpoch);
                }

                @Override
                public void onCommitAccepted(final TileNode<ObliqueTileKey> node) {
                    onBaseTileCommitted(node);
                }

                @Override
                public void onCommitDropped(final TileNode<ObliqueTileKey> node) {
                    stagedShadowHits.remove(node);
                }

                @Override
                public void afterCommitAccepted(final TileNode<ObliqueTileKey> node) {
                    afterBaseTileCommitted(node);
                }
            },
            sessionEpoch::get,
            shadowEpoch::get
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
        final ObliqueTileKey obliqueKey = (ObliqueTileKey) key;
        shadowStates.remove(obliqueKey);
        final MapWorld world = mapWorlds.current();
        if (world == null
            || !key.world().equals(world.session().world())
            || !key.dimension().equals(world.session().dimension())) {
            // A session change already invalidated the tile; the teardown dropped its uploads.
            return;
        }
        // Force-rework: the demanded stale-eligible node recomposes; an undemanded key parks
        // until its demand returns (the pyramid's I3 re-check).
        pyramid.requestTile(obliqueKey);
    }

    @Override
    public void onTileEvicted(final TileCacheKey key) {
        if (!owns(key)) {
            return;
        }
        final ObliqueTileKey obliqueKey = (ObliqueTileKey) key;
        final boolean stillQueued = pyramid.textureEvicted(obliqueKey);
        if (!stillQueued) {
            shadowStates.remove(obliqueKey);
        }
    }

    @Override
    public void onChunksChanged(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<ChunkDelta> chunks
    ) {
        if (isStaleSession(sessionToken) || chunks == null || chunks.isEmpty()) {
            return;
        }
        invalidateChunkBatch(dimension, layer.type(), chunks);
    }

    /**
     * Same reach as column updates ({@code LOD 0–6}): the coarse path reads resident chunk shells,
     * so a tile composed before a shell landed no longer matches its inputs.
     */
    @Override
    public void onShellsChanged(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<ChunkDelta> chunks
    ) {
        onChunksChanged(sessionToken, dimension, layer, chunks);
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
        if (isStaleSession(sessionToken) || regions == null || regions.isEmpty()) {
            return;
        }
        invalidateRegionBatch(dimension, layer.type(), regions);
    }

    private volatile long activeSessionToken = -1L;

    private boolean isStaleSession(final long sessionToken) {
        final long current = activeSessionToken;
        return current != -1L && sessionToken != current;
    }

    /** Frame 2 shell hydration: same footprint as {@link #onRegionsLoaded}, same {@code LOD 0–6} reach. */
    @Override
    public void onRegionShellsHydrated(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
        if (isStaleSession(sessionToken)) {
            return;
        }
        final double minWx = regionX << 8;
        final double minWz = regionZ << 8;
        invalidateWorldBoxByLayerType(
            dimension, layerType,
            minWx, CompositeColumnView.DEFAULT_MIN_Y, minWz,
            minWx + 256.0, 384.0, minWz + 256.0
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
        final boolean prev = this.shadowsEnabled;
        this.shadowsEnabled = enabled;
        if (enabled && !prev) {
            scheduleShadowWorker();
        }
    }

    public TickAccelerationLock tickAccelerationLock() {
        return tickAccelerationLock;
    }

    /** Main thread: clear all oblique nodes, RAM shadows, and predicted caches on session change. */
    public void onSessionChanged(final SessionGuard.Session session) {
        activeSessionToken = session != null ? session.token() : -1L;
        sessionEpoch.incrementAndGet();
        shadowEpoch.incrementAndGet();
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
        stagedShadowHits.clear();
        visibleDetailKeys = List.of();
        synchronized (this) {
            cachedPredictedKey = null;
            cachedPredictedProvider = null;
        }
        tickAccelerationLock.reset();
        viewportPins.unpin(DemandRegistry.OBLIQUE_FULLSCREEN);
    }

    /** Marks all resident/demanded oblique base tiles stale (e.g. map color style or diff mode changed). */
    public void invalidateAllBaseTiles() {
        shadowEpoch.incrementAndGet();
        epochs.bump(InputEpochs.Input.MAP_COLOR_STYLE);
        shadowStates.clear();
        stagedShadowHits.clear();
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

    /**
     * Requests a 2.5D base tile only when missing, evicted, stale, or non-current, without
     * disrupting an already-queued upload ({@code uploadQueued && !stale}), in-flight compose,
     * or healthy resident texture.
     */
    public void requestTileIfNeeded(final ObliqueTileKey key) {
        if (key == null) {
            return;
        }
        pyramid.requestTileIfNeeded(key);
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
        return unpackShadowOverlay(key, atmospherePreset, displaySlot, null);
    }

    public int[] unpackShadowOverlay(
        final ObliqueTileKey key,
        final DaylightAtmosphere.HourPreset atmospherePreset,
        final int displaySlot,
        final int[] outRgba
    ) {
        if (key == null || key.lod() > ObliqueShadowCache.MAX_SHADOW_LOD) {
            return null;
        }
        final ShadowTileState state = shadowStates.get(key);
        if (state == null || !state.isSlotComputed(displaySlot)) {
            return null;
        }
        final ObliqueColumnSource view = createColumnView(key, true);
        if (view == null) {
            return null;
        }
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
        return ObliqueShadowCache.unpackRgba8Overlay(state.slots, effectivePreset, state.hitBuffer, view, outRgba);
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
        final int loY = knownBounds
            ? Math.max(CompositeColumnView.DEFAULT_MIN_Y, minY - ObliqueTileRasterizer.MAX_K1_SKIRT_DEPTH)
            : CompositeColumnView.DEFAULT_MIN_Y;
        final int hiY = knownBounds ? maxY : CompositeColumnView.DEFAULT_MAX_Y;
        invalidateWorldBox(layer, minWx, loY, minWz, maxWx + 1, hiY + 1, maxWz + 1);
    }

    /**
     * Called when lazy Frame 2 shell hydration finishes for a region (Section 3.2.2) or when
     * Frame 1 columns finish loading from disk.
     */
    public void onRegionHydrated(
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
        final int minWx = regionX << 8;
        final int maxWx = minWx + 256;
        final int minWz = regionZ << 8;
        final int maxWz = minWz + 256;
        invalidateWorldBoxByLayerType(
            layerType,
            minWx, CompositeColumnView.DEFAULT_MIN_Y, minWz,
            maxWx, 384, maxWz
        );
    }

    /** Convenience hook matching Frame 2 shell hydration events. */
    public void onShellHydrated(final MapLayer.Type layerType, final int regionX, final int regionZ) {
        onRegionHydrated(layerType, regionX, regionZ);
    }

    /** Exact block pick at oblique coordinates {@code (u, v)} on the active live world view. */
    public ObliqueProjection.PickHit pickBlock(
        final MapLayer layer,
        final CardinalYaw yaw,
        final float u,
        final float v
    ) {
        return pickBlock(layer, yaw, (double) u, (double) v);
    }

    /** Double-precision exact block pick at oblique coordinates {@code (u, v)} on the active live world view. */
    public ObliqueProjection.PickHit pickBlock(
        final MapLayer layer,
        final CardinalYaw yaw,
        final double u,
        final double v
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

    /**
     * Seed-predicted biome id at one world column for the 2.5D view's oblique tile LOD, read from
     * the same cached {@link PredictedColumnProvider} tiles the rasterizer consumed. Render-thread
     * safe: it only reads already sampled tiles and never triggers native sampling. Applies the
     * rendered prediction gates ({@code predictionEnabled}, {@code obliqueShowPrediction}, server
     * policy, supported layer/dimension); returns empty when prediction is off, out of scope, or
     * the containing tile has not composed yet.
     */
    public OptionalInt predictedBiomeAt(
        final MapLayer layer,
        final int obliqueLod,
        final int blockX,
        final int blockZ
    ) {
        final MapWorld world = mapWorlds.current();
        if (world == null || !predictionGateOpen(layer)) {
            return OptionalInt.empty();
        }
        final CompositeColumnView.PredictedSource source =
            resolvePredictedSource(world.session().dimension(), layer);
        if (source == null) {
            return OptionalInt.empty();
        }
        return source.cachedBiomeAtOrCoarser(
            blockX, blockZ, predictedSampleLod(obliqueLod)
        );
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
        final int sampleLod = predictedSampleLod(key.lod());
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

    /**
     * Total RAM bytes currently consumed by the 5-slot 1-bit shadow arrays only (10,565 B/tile).
     * Each resident {@link ShadowTileState} also retains a {@code 128x128}
     * {@link ObliqueTileRasterizer.SurfaceHitBuffer} (229,376 B raw arrays; ~234.3 KiB/tile combined).
     */
    public long shadowSlotRamBytes() {
        return (long) shadowStates.size() * ObliqueShadowCache.TOTAL_RAM_BYTES_PER_TILE;
    }

    public int residentShadowTileCount() {
        return shadowStates.size();
    }

    public boolean isIdleForTest() {
        return pyramid.isIdleForTest() && !shadowWorkerScheduled.get();
    }

    private void stageShadowHit(
        final TileNode<ObliqueTileKey> node,
        final ObliqueTileRasterizer.SurfaceHitBuffer hitBuffer,
        final long startSessionEpoch,
        final long startShadowEpoch
    ) {
        if (startSessionEpoch != sessionEpoch.get() || startShadowEpoch != shadowEpoch.get()) {
            return;
        }
        final StagedShadowHit staged = new StagedShadowHit(hitBuffer, startSessionEpoch, startShadowEpoch);
        stagedShadowHits.put(node, staged);
        if (startSessionEpoch != sessionEpoch.get() || startShadowEpoch != shadowEpoch.get()) {
            stagedShadowHits.remove(node, staged);
        }
    }

    private void onBaseTileCommitted(final TileNode<ObliqueTileKey> node) {
        final StagedShadowHit staged = stagedShadowHits.remove(node);
        if (staged == null) {
            return;
        }
        if (staged.sessionEpoch() != sessionEpoch.get() || staged.shadowEpoch() != shadowEpoch.get()) {
            return;
        }
        final MapWorld world = mapWorlds.current();
        final ObliqueTileKey key = node.key;
        if (world == null
            || !key.world().equals(world.session().world())
            || !key.dimension().equals(world.session().dimension())) {
            return;
        }
        final ShadowTileState state = new ShadowTileState(staged.hitBuffer(), nextShadowRevision.getAndIncrement());
        shadowStates.put(key, state);
        if (staged.sessionEpoch() != sessionEpoch.get() || staged.shadowEpoch() != shadowEpoch.get()) {
            shadowStates.remove(key, state);
        }
    }

    private void afterBaseTileCommitted(final TileNode<ObliqueTileKey> node) {
        if (shadowsEnabled && node.key.lod() <= ObliqueShadowCache.MAX_SHADOW_LOD) {
            scheduleShadowWorker();
        }
    }

    private void invalidateWorldBox(
        final MapLayer layer,
        final double minWx, final double minY, final double minWz,
        final double maxWx, final double maxY, final double maxWz
    ) {
        invalidateWorldBoxByLayerType(null, layer.type(), minWx, minY, minWz, maxWx, maxY, maxWz);
    }

    private void invalidateWorldBoxByLayerType(
        final MapLayer.Type layerType,
        final double minWx, final double minY, final double minWz,
        final double maxWx, final double maxY, final double maxWz
    ) {
        invalidateWorldBoxByLayerType(null, layerType, minWx, minY, minWz, maxWx, maxY, maxWz);
    }

    private void invalidateWorldBoxByLayerType(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final double minWx, final double minY, final double minWz,
        final double maxWx, final double maxY, final double maxWz
    ) {
        final double vScale = ObliqueProjection.STEP3_SCALE;

        pyramid.markStaleMatching(key -> {
            if (key.baseLayer().type() != layerType) {
                return false;
            }
            if (dimension != null && !dimension.equals(key.dimension())) {
                return false;
            }
            return tileIntersectsWorldBox(key, minWx, minY, minWz, maxWx, maxY, maxWz, vScale, 0.0);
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
            final double stepScale = key.lod() <= 1 ? 1.0 : (double) (1 << (key.lod() - 1));
            final double shadowPad = ObliqueShadowCache.MAX_SHADOW_STEPS * stepScale + 4.0;
            if (tileIntersectsWorldBox(key, minWx, minY, minWz, maxWx, maxY, maxWz, vScale, shadowPad)) {
                entry.getValue().slots.invalidateAll();
                entry.getValue().clearFailedSlots();
                entry.getValue().revision.set(nextShadowRevision.getAndIncrement());
                anyCleared = true;
            }
        }
        if (anyCleared && shadowsEnabled) {
            scheduleShadowWorker();
        }
    }

    private static double chunkMinY(final ChunkDelta chunk) {
        if (!chunk.hasVerticalBounds()) {
            return CompositeColumnView.DEFAULT_MIN_Y;
        }
        return Math.max(CompositeColumnView.DEFAULT_MIN_Y, chunk.minY() - ObliqueTileRasterizer.MAX_K1_SKIRT_DEPTH);
    }

    private static double chunkMaxYExclusive(final ChunkDelta chunk) {
        return (double) (chunk.hasVerticalBounds() ? chunk.maxY() : CompositeColumnView.DEFAULT_MAX_Y) + 1.0;
    }

    /** Single-pass batch invalidation for chunk deltas using a union AABB pre-reject. */
    private void invalidateChunkBatch(
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final List<ChunkDelta> chunks
    ) {
        if (chunks.size() == 1) {
            final ChunkDelta c = chunks.get(0);
            final double minWx = c.chunkX() << 4;
            final double minWz = c.chunkZ() << 4;
            invalidateWorldBoxByLayerType(
                dimension, layerType,
                minWx, chunkMinY(c), minWz,
                minWx + 16.0, chunkMaxYExclusive(c), minWz + 16.0
            );
            return;
        }
        double uMinWx = Double.POSITIVE_INFINITY, uMaxWx = Double.NEGATIVE_INFINITY;
        double uMinY = Double.POSITIVE_INFINITY, uMaxY = Double.NEGATIVE_INFINITY;
        double uMinWz = Double.POSITIVE_INFINITY, uMaxWz = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < chunks.size(); i++) {
            final ChunkDelta c = chunks.get(i);
            final double wx = c.chunkX() << 4;
            final double wz = c.chunkZ() << 4;
            final double loY = chunkMinY(c);
            final double hiY = chunkMaxYExclusive(c);
            if (wx < uMinWx) uMinWx = wx;
            if (wx + 16.0 > uMaxWx) uMaxWx = wx + 16.0;
            if (loY < uMinY) uMinY = loY;
            if (hiY > uMaxY) uMaxY = hiY;
            if (wz < uMinWz) uMinWz = wz;
            if (wz + 16.0 > uMaxWz) uMaxWz = wz + 16.0;
        }
        final double fMinWx = uMinWx, fMaxWx = uMaxWx, fMinY = uMinY, fMaxY = uMaxY, fMinWz = uMinWz, fMaxWz = uMaxWz;
        final double vScale = ObliqueProjection.STEP3_SCALE;

        pyramid.markStaleMatching(key -> {
            if (key.baseLayer().type() != layerType) return false;
            if (dimension != null && !dimension.equals(key.dimension())) return false;
            if (!tileIntersectsWorldBox(key, fMinWx, fMinY, fMinWz, fMaxWx, fMaxY, fMaxWz, vScale, 0.0)) {
                return false;
            }
            for (int i = 0; i < chunks.size(); i++) {
                final ChunkDelta c = chunks.get(i);
                final double wx = c.chunkX() << 4;
                final double wz = c.chunkZ() << 4;
                if (tileIntersectsWorldBox(key, wx, chunkMinY(c), wz, wx + 16.0, chunkMaxYExclusive(c), wz + 16.0, vScale, 0.0)) {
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
            final double stepScale = key.lod() <= 1 ? 1.0 : (double) (1 << (key.lod() - 1));
            final double shadowPad = ObliqueShadowCache.MAX_SHADOW_STEPS * stepScale + 4.0;
            if (!tileIntersectsWorldBox(key, fMinWx, fMinY, fMinWz, fMaxWx, fMaxY, fMaxWz, vScale, shadowPad)) {
                continue;
            }
            for (int i = 0; i < chunks.size(); i++) {
                final ChunkDelta c = chunks.get(i);
                final double wx = c.chunkX() << 4;
                final double wz = c.chunkZ() << 4;
                if (tileIntersectsWorldBox(key, wx, chunkMinY(c), wz, wx + 16.0, chunkMaxYExclusive(c), wz + 16.0, vScale, shadowPad)) {
                    entry.getValue().slots.invalidateAll();
                    entry.getValue().clearFailedSlots();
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
        final List<RegionCoord> regions
    ) {
        if (regions.size() == 1) {
            final RegionCoord r = regions.get(0);
            final double minWx = r.regionX() << 8;
            final double minWz = r.regionZ() << 8;
            invalidateWorldBoxByLayerType(
                dimension, layerType, minWx, CompositeColumnView.DEFAULT_MIN_Y, minWz,
                minWx + 256.0, 384.0, minWz + 256.0
            );
            return;
        }
        double uMinWx = Double.POSITIVE_INFINITY, uMaxWx = Double.NEGATIVE_INFINITY;
        double uMinWz = Double.POSITIVE_INFINITY, uMaxWz = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < regions.size(); i++) {
            final RegionCoord r = regions.get(i);
            final double wx = r.regionX() << 8;
            final double wz = r.regionZ() << 8;
            if (wx < uMinWx) uMinWx = wx;
            if (wx + 256.0 > uMaxWx) uMaxWx = wx + 256.0;
            if (wz < uMinWz) uMinWz = wz;
            if (wz + 256.0 > uMaxWz) uMaxWz = wz + 256.0;
        }
        final double fMinWx = uMinWx, fMaxWx = uMaxWx, fMinWz = uMinWz, fMaxWz = uMaxWz;
        final double minY = CompositeColumnView.DEFAULT_MIN_Y;
        final double maxY = 384.0;
        final double vScale = ObliqueProjection.STEP3_SCALE;

        pyramid.markStaleMatching(key -> {
            if (key.baseLayer().type() != layerType) return false;
            if (dimension != null && !dimension.equals(key.dimension())) return false;
            if (!tileIntersectsWorldBox(key, fMinWx, minY, fMinWz, fMaxWx, maxY, fMaxWz, vScale, 0.0)) {
                return false;
            }
            for (int i = 0; i < regions.size(); i++) {
                final RegionCoord r = regions.get(i);
                final double wx = r.regionX() << 8;
                final double wz = r.regionZ() << 8;
                if (tileIntersectsWorldBox(key, wx, minY, wz, wx + 256.0, maxY, wz + 256.0, vScale, 0.0)) {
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
            final double stepScale = key.lod() <= 1 ? 1.0 : (double) (1 << (key.lod() - 1));
            final double shadowPad = ObliqueShadowCache.MAX_SHADOW_STEPS * stepScale + 4.0;
            if (!tileIntersectsWorldBox(key, fMinWx, minY, fMinWz, fMaxWx, maxY, fMaxWz, vScale, shadowPad)) {
                continue;
            }
            for (int i = 0; i < regions.size(); i++) {
                final RegionCoord r = regions.get(i);
                final double wx = r.regionX() << 8;
                final double wz = r.regionZ() << 8;
                if (tileIntersectsWorldBox(key, wx, minY, wz, wx + 256.0, maxY, wz + 256.0, vScale, shadowPad)) {
                    entry.getValue().slots.invalidateAll();
                    entry.getValue().clearFailedSlots();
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
        final double minWx, final double minY, final double minWz,
        final double maxWx, final double maxY, final double maxWz,
        final double vScale,
        final double padUnits
    ) {
        final CardinalYaw yaw = key.yaw();
        final double rxA = yaw.worldToRx(minWx, minWz);
        final double rxB = yaw.worldToRx(maxWx, maxWz);
        final double tileU0 = key.originU();
        final double uLo = Math.min(rxA, rxB) - padUnits - tileU0;
        final double uHi = Math.max(rxA, rxB) + padUnits - tileU0;
        final double span = key.spanUnits();
        if (uHi <= 0.0 || uLo >= span) {
            return false;
        }
        final double rzA = yaw.worldToRz(minWx, minWz);
        final double rzB = yaw.worldToRz(maxWx, maxWz);
        final double rzLo = Math.min(rzA, rzB) - padUnits;
        final double rzHi = Math.max(rzA, rzB) + padUnits;
        final double tileV0 = key.originV();
        final double vLo = (rzLo - maxY) * vScale - padUnits * vScale - tileV0;
        final double vHi = (rzHi - minY) * vScale + padUnits * vScale - tileV0;
        return vHi > 0.0 && vLo < span;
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
     *   <li>Tier 1: visible {@code LOD 0–MAX_SHADOW_LOD} tiles missing {@code targetShadowSlot}.</li>
     *   <li>Tier 2: visible {@code LOD 0–MAX_SHADOW_LOD} tiles missing the next clockwise shadow slot
     *       {@code (targetShadowSlot + 1) % 5}.</li>
     *   <li>Off-screen ring tiles are NEVER pre-computed.</li>
     * </ul>
     */
    private void runShadowBackfillLoop(final long epoch) {
        boolean abortedOnNullView = false;
        boolean failed = false;
        ShadowJob next = null;
        int nextSlotGen = 0;
        try {
            while (epoch == sessionEpoch.get() && shadowsEnabled) {
                next = pickNextShadowJob();
                if (next == null) {
                    return;
                }
                nextSlotGen = next.state.slots.generation();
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
                next = null;
            }
        } catch (final Throwable t) {
            failed = true;
            if (next != null) {
                if (next.state.slots.generation() == nextSlotGen && next.state.markSlotFailed(next.slot)) {
                    LOGGER.error("Failed to compute oblique shadow slot {} for {}", next.slot, next.key, t);
                }
            } else {
                LOGGER.error("Oblique shadow backfill loop aborted", t);
            }
            if (t instanceof VirtualMachineError vmError) {
                throw vmError;
            }
        } finally {
            shadowWorkerScheduled.set(false);
            // Re-check once after releasing flag to close any wake-up race, unless aborted on null view or failure
            if (!abortedOnNullView && !failed && epoch == sessionEpoch.get() && shadowsEnabled
                && pickNextShadowJob() != null) {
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
            if (st != null && !st.isSlotComputed(tier1Slot) && !st.isSlotFailed(tier1Slot)) {
                return new ShadowJob(key, st, tier1Slot);
            }
        }
        // Tier 2: visible tiles missing next clockwise slot
        for (final ObliqueTileKey key : visible) {
            if (key.lod() > ObliqueShadowCache.MAX_SHADOW_LOD) {
                continue;
            }
            final ShadowTileState st = shadowStates.get(key);
            if (st != null && !st.isSlotComputed(tier2Slot) && !st.isSlotFailed(tier2Slot)) {
                return new ShadowJob(key, st, tier2Slot);
            }
        }
        return null;
    }

    /**
     * Settings, server-policy and layer gates shared by the oblique prediction renderer and the
     * cursor biome lookup. Seed availability is checked separately by {@link #resolvePredictedSource}.
     */
    private boolean predictionGateOpen(final MapLayer layer) {
        return predictionState != null
            && config.predictionEnabled
            && config.obliqueShowPrediction
            && serverAllowsPrediction.getAsBoolean()
            && layer != null
            && (layer.type() == MapLayer.Type.SURFACE || layer.type() == MapLayer.Type.END_SURFACE);
    }

    /** Oblique tile LOD to predicted sample LOD used by both column view composition and cursor reads. */
    private static int predictedSampleLod(final int obliqueLod) {
        final int clamped = Math.max(0, obliqueLod);
        return clamped >= 2
            ? Math.min(CompositeColumnView.PredictedSource.MAX_SAMPLE_LOD, clamped - 1)
            : 0;
    }

    private CompositeColumnView.PredictedSource resolvePredictedSource(
        final DimensionId dimension,
        final MapLayer layer
    ) {
        if (overridePredictedSource != null) {
            return overridePredictedSource;
        }
        if (!predictionGateOpen(layer)) {
            return null;
        }
        if (!predictionState.cubiomesBacked(dimension)) {
            return null;
        }
        final long startEpoch = sessionEpoch.get();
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
        final PredictedKey cachedKey = cachedPredictedKey;
        final PredictedColumnProvider cachedProvider = cachedPredictedProvider;
        if (pKey.equals(cachedKey) && cachedProvider != null) {
            return cachedProvider;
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
            if (sessionEpoch.get() != startEpoch) {
                return null;
            }
            cachedPredictedKey = pKey;
            cachedPredictedProvider = provider;
            return provider;
        }
    }
}
