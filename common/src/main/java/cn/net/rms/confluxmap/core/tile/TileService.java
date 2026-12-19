package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.cache.RegionLoadAccess;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.net.CorrectionProfile;
import cn.net.rms.confluxmap.core.predict.CorrectionTile;
import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
import cn.net.rms.confluxmap.core.pyramid.DemandRegistry;
import cn.net.rms.confluxmap.core.pyramid.DirtyWork;
import cn.net.rms.confluxmap.core.pyramid.InputEpochs;
import cn.net.rms.confluxmap.core.pyramid.RealAdmission;
import cn.net.rms.confluxmap.core.pyramid.RealCoverageMask;
import cn.net.rms.confluxmap.core.pyramid.RealTileSource;
import cn.net.rms.confluxmap.core.pyramid.TilePlane;
import cn.net.rms.confluxmap.core.pyramid.TilePyramid;
import cn.net.rms.confluxmap.core.pyramid.TileScheduler;
import cn.net.rms.confluxmap.core.pyramid.TileUploadBus;
import cn.net.rms.confluxmap.core.pyramid.UploadMailbox;
import cn.net.rms.confluxmap.core.pyramid.ViewportRegionPrefetch;
import cn.net.rms.confluxmap.core.pyramid.ViewportRegionPrefetch.LayerViewportRect;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationListener;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.util.ChunkViewport;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The real plane's facade: capture events, viewport demand, texture notifications, and
 * the direct compose path of {@code PredictionTileService}'s sibling pyramid. Composition and
 * scheduling live in the shared machinery this class wires at construction - its own {@link
 * TilePyramid} + {@link TileScheduler} + {@link RealAdmission} + {@link RealTileSource}, the
 * shape the prediction facade uses - and this class only translates between the render
 * surface's vocabulary and the pyramid's. The per-frame render thread entry points are
 * {@link #drainUploads(int)} and the texture notifications.
 *
 * <p>{@link TileKey#layerId()} carries which {@link MapLayer} a tile belongs to ({@link
 * MapLayer#parse} recovers it); every layer shares this one composition path. Each rendering
 * surface is a demand consumer keyed by id ({@link #setViewport(String, MapLayer, int, int,
 * int, int, int)}): the fullscreen map and the minimap publish independently and the demand
 * registry unions their windows, so one surface's publish never evicts the other's.
 */
public final class TileService implements WorldMutationListener, TilePlane {

    private final MapWorldService mapWorlds;
    private final MapExecutors executors;
    private final DaylightModel daylightModel;
    private final ViewportPinRegistry viewportPins;

    /** Shared upload bus this plane registers with; routes drain, request and eviction callbacks. */
    private final TileUploadBus uploadBus;
    /** Bounded upload queue with partial updates merged per key; an eviction recomposes the key. */
    private final UploadMailbox uploads;

    /** The real plane's presentation-input epochs; session changes bump every domain (identity). */
    private final InputEpochs epochs;
    /** The admission order the scheduler dispatches this plane through. */
    private final RealAdmission admission;
    private final TileScheduler<TileKey> scheduler;
    private final TilePyramid<TileKey> pyramid;

    /**
     * Late-bound downward port to the disk cache, which completes after this facade exists;
     * the composition root binds it once after constructing both.
     */
    private volatile Supplier<? extends RegionLoadAccess> regionLoadAccess = () -> null;
    /**
     * The disk-preload cursor, owned by {@link ViewportRegionPrefetch}; this facade offers
     * each published viewport to it and clears it with the session state.
     */
    private final ViewportRegionPrefetch viewportRegionPrefetch;
    /**
     * The fullscreen map's last published viewport; the disk cache's sweep keeps the regions it
     * covers resident. Volatile: the sweep reads it from its I/O thread.
     */
    private volatile LayerViewportRect fullscreenViewport;
    private volatile Consumer<TileKey> realCoverageListener = ignored -> { };
    /** The predicted-pixel alpha mask and the local-authority viewport it reads. */
    private final RealCoverageMask realCoverageMask;
    /** The compose machinery this facade delegates composition and capture computation to. */
    private final RealTileSource source;

    public TileService(
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final ConfluxConfig config,
        final DaylightModel daylightModel
    ) {
        this(mapWorlds, executors, config, daylightModel, new ViewportPinRegistry(), new TileUploadBus());
    }

    /**
     * @param viewportPins shared with the session's disk cache so fullscreen viewports pin
     *     their covered regions against eviction
     */
    public TileService(
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final ConfluxConfig config,
        final DaylightModel daylightModel,
        final ViewportPinRegistry viewportPins
    ) {
        this(mapWorlds, executors, config, daylightModel, viewportPins, new TileUploadBus());
    }

    /**
     * @param uploadBus shared upload boundary; the prediction plane registers on the same bus.
     *     A null value builds a private bus.
     */
    public TileService(
        final MapWorldService mapWorlds,
        final MapExecutors executors,
        final ConfluxConfig config,
        final DaylightModel daylightModel,
        final ViewportPinRegistry viewportPins,
        final TileUploadBus uploadBus
    ) {
        this.mapWorlds = mapWorlds;
        this.executors = executors;
        this.daylightModel = daylightModel;
        this.viewportPins = viewportPins == null ? new ViewportPinRegistry() : viewportPins;
        this.uploadBus = uploadBus == null ? new TileUploadBus() : uploadBus;
        this.uploads = this.uploadBus.mailbox();
        this.realCoverageMask = new RealCoverageMask(
            mapWorlds::current, mapWorlds::localAuthorityViewport
        );
        this.viewportRegionPrefetch =
            new ViewportRegionPrefetch(() -> regionLoadAccess.get());
        // The facade's constructor signature is part of its public contract, so config stays a
        // parameter; the compose machinery reads it through RealTileSource.
        this.source = new RealTileSource(mapWorlds, config, daylightModel);
        this.epochs = new InputEpochs();
        this.admission = new RealAdmission();
        this.scheduler = new TileScheduler<>(executors, uploads);
        this.pyramid = new TilePyramid<>(scheduler, epochs);
        source.bindAdmission(admission);
        pyramid.bindUploads(uploads);
        pyramid.attachSource(source);
        this.uploadBus.registerPlane(this);
    }

    /** The shared upload boundary this plane is registered on. */
    public TileUploadBus uploadBus() {
        return uploadBus;
    }

    @Override
    public boolean owns(final TileCacheKey key) {
        if (!(key instanceof TileKey)) {
            return false;
        }
        final TileKey tileKey = (TileKey) key;
        return tileKey.kind() == TileCacheKey.Kind.WORLD_2D
            && !PredictedTileKeys.isPredicted(tileKey);
    }

    public void bindRegionCache(final RegionCacheService regionCache) {
        if (regionCache == null) {
            bindRegionLoadAccess(() -> null);
        } else {
            bindRegionLoadAccess(regionCache::current);
        }
    }

    /** Late-binds the narrow region-load port used by snapshot and prefetch paths. */
    public void bindRegionLoadAccess(final Supplier<? extends RegionLoadAccess> access) {
        regionLoadAccess = access == null ? () -> null : access;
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
        final List<RegionUnit> units = new ArrayList<>(chunks.size());
        for (final ChunkDelta chunk : chunks) {
            units.add(new RegionUnit(chunk.chunkX(), chunk.chunkZ()));
        }
        markChunksStored(sessionToken, dimension, layer, units);
    }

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
        final List<RegionUnit> units = new ArrayList<>(regions.size());
        for (final RegionCoord region : regions) {
            units.add(new RegionUnit(region.regionX(), region.regionZ()));
        }
        markRegionsStored(sessionToken, dimension, layer, units);
    }

    /** Registers the prediction-plane invalidator for newly available real-map coverage. */
    public void bindRealCoverageListener(final Consumer<TileKey> listener) {
        realCoverageListener = listener == null ? ignored -> { } : listener;
    }

    /**
     * The shared bounded upload queue every composition producer feeds. The prediction
     * facade binds this instance into its pyramid and scheduler so commit's enqueue, the
     * scheduler's back-pressure term, and the render-thread drain all see one queue.
     */
    public UploadMailbox uploadQueue() {
        return uploads;
    }

    /** Publishes the server send-distance snapshot used for local source authority. */
    public void setLocalAuthorityViewport(final ChunkViewport viewport) {
        mapWorlds.setLocalAuthorityViewport(viewport);
    }

    /**
     * The predicted-pixel mask this service masks uploads through, local-authority viewport
     * included. The predicted source composes against the same instance so the capture side's
     * authority snapshot governs its pixels too - a second mask would never see that snapshot.
     */
    public RealCoverageMask realCoverageMask() {
        return realCoverageMask;
    }

    /**
     * Main thread, from the session tracker: the session is identity, so every node, parked
     * payload, and queued upload dies (the epoch bump discards in-flight results at commit -
     * every domain is identity here).
     */
    public void onSessionChanged(final SessionGuard.Session session) {
        pyramid.clearDemand(DemandRegistry.FULLSCREEN);
        pyramid.clearDemand(DemandRegistry.MINIMAP);
        // Every session has its own tile identity (including timeline snapshots in the same world),
        // so stale nodes, uploadQueued flags, and in-flight compose entries must not survive.
        pyramid.clearAll();
        // The dead session's running compositions stop counting against admission at once;
        // their workers drop their results on the way out.
        scheduler.abandonRunning();
        for (final InputEpochs.Input input : InputEpochs.Input.values()) {
            epochs.bump(input);
        }
        // Drop only this plane's queued uploads from the shared mailbox, after epochs are bumped
        // and running work abandoned so no in-flight worker can enqueue a stale-session tile
        // behind this cleanup. Other planes' pending work survives.
        final List<TileCacheKey> dropped = uploadBus.discardForPlane(this);
        pyramid.clearUploadQueued(dropped);
        source.resetIncremental();
        viewportRegionPrefetch.reset();
        fullscreenViewport = null;
        viewportPins.unpin(DemandRegistry.FULLSCREEN);
        mapWorlds.clearLocalAuthorityViewport();
    }

    /** Where the viewer currently is, for the ring band's distance priority. */
    public void setViewpoint(final int blockX, final int blockZ) {
        admission.setViewpoint(blockX, blockZ);
    }

    /**
     * Main thread: tells the composer which tiles the fullscreen map is about to request. Requests
     * inside this rectangle are started from the top-left, left-to-right, then top-to-bottom.
     */
    public void setViewport(
        final MapLayer layer,
        final int lod,
        final int minTileX,
        final int maxTileX,
        final int minTileZ,
        final int maxTileZ
    ) {
        setViewport(DemandRegistry.FULLSCREEN, layer, lod, minTileX, maxTileX, minTileZ, maxTileZ);
    }

    /** True when {@code (type, regionX, regionZ)} feeds any tile in the open fullscreen viewport. */
    public boolean isRegionInActiveViewport(
        final MapLayer.Type type, final int regionX, final int regionZ
    ) {
        final LayerViewportRect active = fullscreenViewport;
        if (active == null || active.layerType() != type) {
            return false;
        }
        final int tileX = regionX >> active.lod();
        final int tileZ = regionZ >> active.lod();
        return tileX >= active.minTileX() && tileX <= active.maxTileX()
            && tileZ >= active.minTileZ() && tileZ <= active.maxTileZ();
    }

    /**
     * Publishes one rendering surface's viewport as a demand consumer: the rect anchors
     * that consumer's geometric demand - pure anchoring, no node is created and no work is
     * queued here - while the per-slot entries arrive through {@link #requestTile}. Both
     * surfaces publish every frame and the demand registry unions their windows, so the
     * fullscreen map opening never drops the minimap's demand or vice versa.
     */
    public void setViewport(
        final String consumerId,
        final MapLayer layer,
        final int lod,
        final int minTileX,
        final int maxTileX,
        final int minTileZ,
        final int maxTileZ
    ) {
        final LayerViewportRect rect =
            new LayerViewportRect(layer.type(), lod, minTileX, maxTileX, minTileZ, maxTileZ);
        if (DemandRegistry.FULLSCREEN.equals(consumerId)) {
            fullscreenViewport = rect;
            viewportPins.pin(DemandRegistry.FULLSCREEN, pinnedRegionBounds(rect));
        }
        viewportRegionPrefetch.offer(rect);
        pyramid.setDemand(
            consumerId,
            new cn.net.rms.confluxmap.core.pyramid.ViewportRect(
                lod, minTileX, maxTileX, minTileZ, maxTileZ
            )
        );
    }

    /** Clears fullscreen ordering after the screen closes so minimap requests return to distance priority. */
    public void clearViewport() {
        clearViewport(DemandRegistry.FULLSCREEN);
    }

    /** Ends one consumer's demand; the anchoring re-check cancels its queued work and prunes its nodes. */
    public void clearViewport(final String consumerId) {
        if (DemandRegistry.FULLSCREEN.equals(consumerId)) {
            fullscreenViewport = null;
            viewportPins.unpin(DemandRegistry.FULLSCREEN);
        }
        pyramid.clearDemand(consumerId);
    }

    /**
     * Converts a tile viewport into the inclusive LOD-0 region rectangle it covers. Mirrors
     * {@code regionX >> lod inside [minTileX, maxTileX]} for negative coordinates too:
     * arithmetic shifts floor, so {@code rx >= minTileX << lod} and
     * {@code rx <= ((maxTileX + 1) << lod) - 1} hold exactly when the old test did.
     */
    private static ViewportPinRegistry.RegionBounds pinnedRegionBounds(
        final LayerViewportRect rect
    ) {
        final int lod = rect.lod();
        return new ViewportPinRegistry.RegionBounds(
            rect.layerType(),
            rect.minTileX() << lod,
            ((rect.maxTileX() + 1) << lod) - 1,
            rect.minTileZ() << lod,
            ((rect.maxTileZ() + 1) << lod) - 1
        );
    }

    /**
     * Returns a fully recomposed CPU tile for non-render consumers such as PNG export. Persistent
     * backing regions are loaded first, one at a time, so an arbitrarily large export neither
     * replaces the visible viewport nor floods the bounded disk queue.
     */
    public CompletableFuture<int[]> snapshotTile(
        final TileKey key,
        final boolean dynamicLighting,
        final float daylightFactor
    ) {
        final MapWorld world = mapWorlds.current();
        if (world == null
            || !key.world().equals(world.session().world())
            || !key.dimension().equals(world.session().dimension())) {
            return CompletableFuture.failedFuture(new CancellationException("Map session changed"));
        }
        final long token = world.session().token();
        final MapLayer layer = MapLayer.parse(BiomeTileKeys.realLayerId(key.layerId()));
        final RegionLoadAccess cache = regionLoadAccess.get();
        final CompletableFuture<Void> loaded;
        if (cache != null && layer.type().persistent()) {
            final int regionsPerSide = 1 << key.lod();
            final int baseRegionX = key.tileX() << key.lod();
            final int baseRegionZ = key.tileZ() << key.lod();
            loaded = cache.awaitRegionsLoaded(
                layer.type(), baseRegionX, baseRegionZ, regionsPerSide
            );
        } else {
            loaded = CompletableFuture.completedFuture(null);
        }
        final CompletableFuture<int[]> composed = loaded.thenApplyAsync(ignored -> {
            final TileUpdate update = source.composeDirect(
                key, DirtyWork.full(token), dynamicLighting, daylightFactor,
                daylightModel.state().gamma()
            );
            if (update == null) {
                throw new CancellationException("Map session changed");
            }
            return update.argbPixels();
        }, executors.side());
        final CompletableFuture<int[]> result = new CompletableFuture<>();
        composed.whenComplete((pixels, error) -> {
            if (error == null) {
                result.complete(pixels);
            } else {
                result.completeExceptionally(error);
            }
        });
        result.whenComplete((ignored, error) -> {
            if (result.isCancelled()) {
                loaded.cancel(true);
                composed.cancel(true);
            }
        });
        return result;
    }

    /**
     * Called by the capture pipeline after a chunk was newly stored. Marks the tile covering
     * that chunk dirty at every LOD. When the chunk touches a tile edge, every
     * adjacent tile whose symmetric one-pixel relief stencil consumes that edge is included too.
     * Interior chunks still invalidate exactly one tile per LOD.
     */
    public void markChunkStored(
        final long token,
        final DimensionId dimensionId,
        final MapLayer layer,
        final int chunkX,
        final int chunkZ
    ) {
        markChunksStored(
            token, dimensionId, layer, List.of(new RegionUnit(chunkX, chunkZ))
        );
    }

    /**
     * Disk-cache counterpart of {@link #markChunkStored}: one region read may merge up to 256
     * chunks, so invalidate its affected fine-region rectangles once instead of issuing the same
     * parent keys 256 times. Relief consumers in all eight neighboring regions are included.
     */
    public void markRegionStored(
        final long token,
        final DimensionId dimensionId,
        final MapLayer layer,
        final int regionX,
        final int regionZ
    ) {
        markRegionsStored(
            token, dimensionId, layer, List.of(new RegionUnit(regionX, regionZ))
        );
    }

    /** Batch counterpart of {@link #markChunkStored}; all invalidations are merged per tile. */
    public void markChunksStored(
        final long token,
        final DimensionId dimensionId,
        final MapLayer layer,
        final List<RegionUnit> chunks
    ) {
        markStored(token, dimensionId, layer, chunks, true);
    }

    /** Batch counterpart of {@link #markRegionStored}; all invalidations are merged per tile. */
    public void markRegionsStored(
        final long token,
        final DimensionId dimensionId,
        final MapLayer layer,
        final List<RegionUnit> regions
    ) {
        markStored(token, dimensionId, layer, regions, false);
    }

    private void markStored(
        final long token, final DimensionId dimension, final MapLayer layer,
        final List<RegionUnit> units, final boolean chunks
    ) {
        final MapWorld world = mapWorlds.ifCurrent(token);
        if (world == null || units.isEmpty()) {
            return;
        }
        final SessionGuard.Session session = world.session();
        final Set<TileKey> coverage = new HashSet<>();
        final Set<TileKey> affected = new HashSet<>();
        final BiConsumer<TileKey, DirtyWork> park = (key, work) -> {
            if (pyramid.hasNode(key)) {
                source.parkIncremental(key, work);
                affected.add(key);
            }
        };
        for (final RegionUnit unit : units) {
            if (chunks) {
                source.markChunkConsumers(session, dimension, layer, unit.x, unit.z, token, coverage, park);
            } else {
                source.markRegionConsumers(session, dimension, layer, unit.x, unit.z, token, coverage, park);
            }
        }
        // Schedule only after the batch has merged so one compose sees all of its changes.
        coverage.forEach(realCoverageListener);
        affected.forEach(pyramid::markStale);
    }

    /** Integer coordinate pair used by batch invalidation entry points. */
    public record RegionUnit(int x, int z) {
    }

    /** Delegation kept for the mask tests; production reads {@link RealCoverageMask} directly. */
    public void maskKnownRealPixels(final TileKey realKey, final int[] predictedPixels) {
        realCoverageMask.maskKnownRealPixels(realKey, predictedPixels);
    }

    /** Delegation kept for the mask tests; production reads {@link RealCoverageMask} directly. */
    public void maskPredictedPixels(
        final TileKey realKey,
        final int[] predictedPixels,
        final CorrectionTile corrections,
        final CorrectionProfile profile
    ) {
        realCoverageMask.maskPredictedPixels(realKey, predictedPixels, corrections, profile);
    }

    /** Delegation kept for the mask tests; production reads {@link RealCoverageMask} directly. */
    public void maskPredictedPixels(
        final TileKey realKey,
        final int[] predictedPixels,
        final byte[] syncEvaluated,
        final long[] syncChunkSourceRevisions,
        final CorrectionProfile profile
    ) {
        realCoverageMask.maskPredictedPixels(
            realKey, predictedPixels, syncEvaluated, syncChunkSourceRevisions, profile
        );
    }

    /**
     * Called (from {@code McDaylightTracker}) whenever {@link DaylightModel}'s quantized bucket
     * changes: bumps the LIGHTING epoch; the next demand refresh discovers the mismatch
     * per node and recomposes it, so coarse LODs follow the same daylight the LOD-0 minimap
     * recomposed with, and nothing resident is cleared. The bump is global by construction -
     * non-current worlds hold no nodes after {@code forgetWorldsOtherThan}. A texture whose
     * backing regions were evicted to disk keeps its pixels (the recompose claims nothing) and
     * is softened in place by the render side's {@code relightStale}. The token stays in the
     * signature as part of the facade's call contract only; the method does not gate on it.
     */
    public void markSurfaceRelit(final long token) {
        pyramid.invalidateAll(InputEpochs.Input.LIGHTING);
    }

    /**
     * Re-shades queued and resident real tiles at the new map colour style: the style
     * epoch bumps and the next demand refresh recomposes each stale node - nothing is
     * cleared.
     */
    public synchronized void reloadMapColorStyle() {
        pyramid.invalidateAll(InputEpochs.Input.MAP_COLOR_STYLE);
    }

    /**
     * Re-shades queued and resident real tiles at the new global light state: the
     * lighting epoch bumps and the next demand refresh recomposes each stale node - nothing
     * is cleared.
     */
    public synchronized void reloadLighting() {
        pyramid.invalidateAll(InputEpochs.Input.LIGHTING);
    }

    /**
     * Re-shades queued and resident real tiles at the new void-column colour: the void
     * epoch bumps and the next demand refresh recomposes each stale node - nothing is
     * cleared. The predicted plane's counterpart is {@code PredictionTileService#
     * setVoidColumnColor}.
     */
    public synchronized void reloadVoidColumnColor() {
        pyramid.invalidateAll(InputEpochs.Input.VOID_COLUMN_COLOR);
    }

    /**
     * Clears the shared upload queue: compositions produced before this call are dropped
     * instead of landing stale pixels on the render thread, because the callers replace the
     * baked data those results were composed from.
     */
    public synchronized void invalidateCompositions() {
        final List<TileCacheKey> dropped = uploadBus.discardForPlane(this);
        pyramid.clearUploadQueued(dropped);
    }

    @Override
    public void requestTile(final TileCacheKey key) {
        if (key instanceof TileKey) {
            requestTile((TileKey) key);
        }
    }

    /** For a tile that's visible but has never been composed (or requested again after being evicted). */
    public void requestTile(final TileKey key) {
        final MapWorld world = mapWorlds.current();
        if (world == null) {
            return;
        }
        final SessionGuard.Session session = world.session();
        if (!key.world().equals(session.world()) || !key.dimension().equals(session.dimension())) {
            return;
        }
        // A missing texture is checked once per rendered frame. Do not turn that repeated
        // check into an invalidation loop while the same tile is already queued or composing:
        // the pyramid rework is idempotent for exactly those states.
        pyramid.requestTile(key);
        // A viewport proactively schedules every covered region at higher LODs. Keep this direct
        // LOD0 touch for callers that request a tile without first publishing a viewport.
        if (key.lod() == 0) {
            final MapLayer.Type layerType = MapLayer.parse(
                BiomeTileKeys.realLayerId(key.layerId())
            ).type();
            if (layerType.persistent()) {
                viewportRegionPrefetch.requestSingle(layerType, key.tileX(), key.tileZ());
            }
        }
    }

    /**
     * Render thread: the texture for {@code key} is gone (LRU eviction or a session release), so
     * the pyramid drops its residency flag - a demanded stale-eligible node requeues on the next
     * demand refresh - and the prediction plane learns of the eviction of its own keys.
     */
    public void forgetTile(final TileKey key) {
        if (owns(key)) {
            pyramid.textureEvicted(key);
        } else {
            uploadBus.notifyTileEvicted(key);
        }
    }

    @Override
    public void onTileRetained(final TileCacheKey key) {
        if (owns(key)) {
            pyramid.uploadLanded((TileKey) key);
        }
    }

    @Override
    public void onTileEvicted(final TileCacheKey key) {
        if (owns(key)) {
            pyramid.textureEvicted((TileKey) key);
        }
    }

    @Override
    public void onUploadsDrained(final List<TileUpdate> drained) {
        for (final TileUpdate update : drained) {
            final TileCacheKey key = update.key();
            if (owns(key)) {
                pyramid.uploadLanded((TileKey) key);
            }
        }
        scheduler.onUploadDrained();
    }

    @Override
    public void onUploadDisplaced(final TileCacheKey key) {
        if (owns(key)) {
            recomposeEvicted((TileKey) key);
        }
    }

    /**
     * Render thread: {@code key} has a texture again. Normally {@link #requestTile} already said
     * so, but an upload composed before an eviction can land after it - and a tile the renderer
     * holds while this service has forgotten it is exactly the tile that would freeze on screen,
     * since {@code bind} only re-requests a texture that is missing outright. The body is the
     * thin {@link TilePyramid#uploadLanded} notification; the method stays because it is part
     * of the facade's API.
     */
    public void retainTile(final TileKey key) {
        if (owns(key)) {
            pyramid.uploadLanded(key);
        } else {
            uploadBus.notifyTileRetained(key);
        }
    }

    /** The bus displacement callback: hand the dropped owned key back to this plane's pyramid. */
    private void recomposeEvicted(final TileKey key) {
        final MapWorld world = mapWorlds.current();
        if (world == null
            || !key.world().equals(world.session().world())
            || !key.dimension().equals(world.session().dimension())) {
            // A session change already invalidated the tile; onSessionChanged cleared the queue.
            return;
        }
        // Force-rework: the demanded stale-eligible node recomposes; an undemanded key parks
        // until its demand returns (the pyramid's I3 re-check).
        pyramid.requestTile(key);
    }

    /**
     * Retained as part of the facade's public API; production has no caller - the pyramid's
     * {@code commit} enqueues every produced tile. A composer outside this class's own pyramid
     * would call this to share the bounded, key-deduped upload queue instead of maintaining a
     * second one.
     */
    public void submitUpload(final TileUpdate update) {
        uploads.submit(update);
    }

    /** Drops queued uploads matching a predicate and clears the matching nodes' upload flags. */
    public List<TileCacheKey> discardUploads(final Predicate<TileCacheKey> predicate) {
        final List<TileCacheKey> dropped =
            uploadBus.discardForPlane(key -> owns(key) && predicate.test(key));
        pyramid.clearUploadQueued(dropped);
        return dropped;
    }

    /** Pending uploads waiting for the render thread to drain them. */
    public int pendingUploadCount() {
        return uploads.pending();
    }

    /** Whether any tile work is queued, composing, or awaiting upload. */
    public boolean hasPendingWork() {
        return pyramid.hasPendingWork();
    }

    /** Hard bound on the upload queue before enqueueing a new update evicts the oldest one. */
    public int uploadQueueCapacity() {
        return UploadMailbox.CAPACITY;
    }

    /**
     * Render thread: pop up to {@code max} freshly-composed tiles to upload to the GPU. The
     * drained real keys become resident textures (the same landed notification the texture
     * manager issues per fresh upload, idempotent), and the freed upload room releases the
     * scheduler's back-pressure. After every drain: the prediction plane learns its
     * landed keys and that upload room freed; fired outside every monitor.
     */
    public List<TileUpdate> drainUploads(final int max) {
        return uploadBus.drainUploads(max);
    }

    /** Test-support only: number of local-map compositions currently assigned to workers. */
    public int inFlightCountForTest() {
        return scheduler.runningKeysForTest().size();
    }

    /** Test-support only: whether every local-map composition has drained. */
    public boolean isIdleForTest() {
        return pyramid.isIdleForTest();
    }

}
