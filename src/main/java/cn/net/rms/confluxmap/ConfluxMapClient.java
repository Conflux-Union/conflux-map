package cn.net.rms.confluxmap;

import cn.net.rms.confluxmap.api.ConfluxMapApi;
import cn.net.rms.confluxmap.api.ConfluxMapPlugin;
import cn.net.rms.confluxmap.bridge.GameBridge;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.annotation.AnnotationService;
import cn.net.rms.confluxmap.core.api.ConfluxMapApiImpl;
import cn.net.rms.confluxmap.core.api.CustomIconService;
import cn.net.rms.confluxmap.core.api.CustomMarkerService;
import cn.net.rms.confluxmap.core.api.DynamicPositionService;
import cn.net.rms.confluxmap.core.api.ExternalTerrainService;
import cn.net.rms.confluxmap.core.api.PolygonOverlayService;
import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.config.ConfigIo;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.export.MapExportService;
import cn.net.rms.confluxmap.core.xaeroimport.XaeroImportService;
import cn.net.rms.confluxmap.core.backfill.McaBackfillService;
import cn.net.rms.confluxmap.mc.mapbackfill.ClientMcaRegionScanner;
import cn.net.rms.confluxmap.mc.snapshot.McaSnapshotBaker;
import cn.net.rms.confluxmap.mc.snapshot.XaeroSnapshotBaker;
import cn.net.rms.confluxmap.core.export.ServiceMapExportTileSource;
import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.measure.MeasureState;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileIo;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileRegistry;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfileResolver;
import cn.net.rms.confluxmap.core.multiworld.ServerAliasIo;
import cn.net.rms.confluxmap.core.multiworld.ServerAliasRegistry;
import cn.net.rms.confluxmap.core.multiworld.ServerAliasResolver;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import cn.net.rms.confluxmap.core.portal.PortalService;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.predict.PredictionDimensions;
import cn.net.rms.confluxmap.core.predict.PredictionTileService;
import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
import cn.net.rms.confluxmap.core.predict.CorrectionStore;
import cn.net.rms.confluxmap.core.predict.CubiomesBiomeIds;
import cn.net.rms.confluxmap.core.radar.RadarViewRange;
import cn.net.rms.confluxmap.core.radar.ServerPlayerRadarState;
import cn.net.rms.confluxmap.core.shared.SharedWaypoint;
import cn.net.rms.confluxmap.core.store.ClientStoreRoots;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.NamespaceAdoption;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.task.CpuTopology;
import cn.net.rms.confluxmap.core.task.CpuTopologyDetector;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.task.WorkerThreadPolicy;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.trail.PlayerTrail;
import cn.net.rms.confluxmap.core.update.GithubReleaseFetcher;
import cn.net.rms.confluxmap.core.update.UpdateCheckService;
import cn.net.rms.confluxmap.core.waypoint.CrossWorldWaypointService;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderCatalog;
import cn.net.rms.confluxmap.core.waypoint.WaypointService;
import cn.net.rms.confluxmap.core.waypoint.library.WaypointLibraryService;
import cn.net.rms.confluxmap.core.waypoint.list.ConfigWaypointPersonalPreferences;
import cn.net.rms.confluxmap.core.waypoint.list.LocalWaypointListModel;
import cn.net.rms.confluxmap.core.waypoint.list.SharedWaypointListModel;
import cn.net.rms.confluxmap.mc.McGameBridge;
import cn.net.rms.confluxmap.mc.api.CustomIconTextureManager;
import cn.net.rms.confluxmap.mc.api.FabricActionApi;
import cn.net.rms.confluxmap.mc.color.BiomeTintResolver;
import cn.net.rms.confluxmap.mc.color.ColorReloadListener;
import cn.net.rms.confluxmap.mc.color.SpriteColorSampler;
import cn.net.rms.confluxmap.mc.color.SyncedMaterialResolver;
import cn.net.rms.confluxmap.mc.input.Keybinds;
import cn.net.rms.confluxmap.mc.net.ClientNetworking;
import cn.net.rms.confluxmap.mc.net.CompanionSession;
import cn.net.rms.confluxmap.mc.net.ChunkLoadStateClient;
import cn.net.rms.confluxmap.mc.net.ChunkTimingClient;
import cn.net.rms.confluxmap.mc.net.MapSyncClient;
import cn.net.rms.confluxmap.mc.net.shared.SharedWaypointClient;
import cn.net.rms.confluxmap.mc.platform.UnsupportedPlatformWarningNotifier;
import cn.net.rms.confluxmap.mc.navigation.NavigationClient;
import cn.net.rms.confluxmap.mc.portal.PortalScanHandler;
import cn.net.rms.confluxmap.mc.portal.PortalScanService;
import cn.net.rms.confluxmap.mc.predict.PredictionBootstrap;
import cn.net.rms.confluxmap.mc.predict.ManualSeedService;
import cn.net.rms.confluxmap.mc.predict.PredictionPaletteBuilder;
import cn.net.rms.confluxmap.mc.predict.StructureMarkerService;
import cn.net.rms.confluxmap.mc.radar.EntityIconManager;
import cn.net.rms.confluxmap.mc.radar.EntityIconReloadListener;
import cn.net.rms.confluxmap.mc.radar.EntityRadarScanner;
import cn.net.rms.confluxmap.mc.render.ObliqueShadowTexturePool;
import cn.net.rms.confluxmap.mc.render.TileTextureManager;
import cn.net.rms.confluxmap.mc.render.Mesh;
import cn.net.rms.confluxmap.mc.snapshot.ChunkCaptureService;
import cn.net.rms.confluxmap.mc.survey.SurveyReminderNotifier;
import cn.net.rms.confluxmap.mc.teleport.ClientGroundTeleportService;
import cn.net.rms.confluxmap.mc.trail.PlayerTrailTracker;
import cn.net.rms.confluxmap.mc.ui.hud.MinimapHudRenderer;
import cn.net.rms.confluxmap.mc.ui.PortalIconReloadListener;
import cn.net.rms.confluxmap.mc.ui.DatapackBiomeNameService;
import cn.net.rms.confluxmap.mc.ui.UiResourceReloadListener;
import cn.net.rms.confluxmap.mc.ui.UiResourceTheme;
import cn.net.rms.confluxmap.mc.ui.screen.FullscreenMapViewState;
import cn.net.rms.confluxmap.mc.update.UpdateNotifier;
import cn.net.rms.confluxmap.mc.ui.world.WaypointWorldRenderer;
import cn.net.rms.confluxmap.mc.ui.world.WaypointHighlightState;
import cn.net.rms.confluxmap.mc.ui.world.WaypointItemHudRenderer;
import cn.net.rms.confluxmap.mc.world.DeathWatcher;
import cn.net.rms.confluxmap.mc.world.ClientMultiworldService;
import cn.net.rms.confluxmap.mc.world.ClientSessionCoordinator;
import cn.net.rms.confluxmap.mc.world.LayerSelector;
import cn.net.rms.confluxmap.mc.world.MapAppearanceController;
import cn.net.rms.confluxmap.mc.world.MapTileStack;
import cn.net.rms.confluxmap.mc.world.FullscreenMapBrowseService;
import cn.net.rms.confluxmap.mc.world.McDaylightTracker;
import cn.net.rms.confluxmap.mc.world.WorldSessionTracker;
import cn.net.rms.confluxmap.nativepredict.GpuBackend;
import cn.net.rms.confluxmap.nativepredict.GpuBenchmark;
import cn.net.rms.confluxmap.nativepredict.GpuBenchmarkStore;
import cn.net.rms.confluxmap.nativepredict.NativeLib;
import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.resource.ResourceType;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.UUID;

/** Composition root: builds and wires every client-side service. */
public final class ConfluxMapClient implements ClientModInitializer {
    private static ConfluxMapClient instance;

    private ConfluxConfig config;
    private ConfigIo configIo;
    private MapExecutors executors;
    private CpuTopology cpuTopology;
    private GpuBenchmark.BenchmarkContext autoBenchmarkContext;
    private SessionGuard sessionGuard;
    private WorldSessionTracker sessionTracker;
    private ClientSessionCoordinator sessionCoordinator;
    private ClientMultiworldService clientMultiworldService;
    private ServerAliasResolver serverAliasResolver;
    private GameBridge gameBridge;
    private MapWorldService mapWorlds;
    private WorldMutationBus mutations;
    private ViewportPinRegistry viewportPins;
    private TileService tileService;
    private ObliqueTileService obliqueTileService;
    private RegionCacheService regionCache;
    private SpriteColorSampler spriteColorSampler;
    private BiomeTintResolver biomeTintResolver;
    private SyncedMaterialResolver syncedMaterialResolver;
    private TileTextureManager tileTextureManager;
    private ObliqueShadowTexturePool obliqueShadowTexturePool;
    private FullscreenMapBrowseService fullscreenMapBrowseService;
    private ChunkCaptureService chunkCapture;
    private RadarViewRange radarViewRange;
    private EntityRadarScanner radarScanner;
    private ServerPlayerRadarState serverPlayerRadar;
    private EntityIconManager entityIconManager;
    private PlayerTrail playerTrail;
    private PlayerTrailTracker playerTrailTracker;
    private MinimapHudRenderer minimapHudRenderer;
    private UiResourceTheme uiResourceTheme;
    private FullscreenMapViewState fullscreenMapViewState;
    private LayerSelector layerSelector;
    private WaypointService waypointService;
    private cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory waypointListMemory;
    private WaypointLibraryService waypointLibraryService;
    private cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService waypointMediaService;
    private cn.net.rms.confluxmap.core.waypoint.library.MapScreenshotIndex mapScreenshotIndex;
    private AnnotationService annotationService;
    private CrossWorldWaypointService crossWorldWaypoints;
    private WaypointRenderCatalog waypointRenderCatalog;
    private LocalWaypointListModel localWaypointListModel;
    private SharedWaypointListModel sharedWaypointListModel;
    private DeathWatcher deathWatcher;
    private NavigationClient navigation;
    private PortalService portalService;
    private PortalScanService portalScanService;
    private WaypointWorldRenderer waypointWorldRenderer;
    private WaypointHighlightState waypointHighlightState;
    private MeasureState measureState;
    private WaypointItemHudRenderer waypointItemHudRenderer;
    private DaylightModel daylightModel;
    private McDaylightTracker daylightTracker;
    private PredictionState predictionState;
    private PredictionTileService predictionTileService;
    private MapAppearanceController appearance;
    private MapExportService mapExportService;
    private XaeroImportService xaeroImportService;
    private McaSnapshotBaker mcaSnapshotBaker;
    private McaBackfillService mcaBackfillService;
    private PredictionBootstrap predictionBootstrap;
    private ManualSeedService manualSeedService;
    private PredictionPaletteBuilder predictionPaletteBuilder;
    private StructureMarkerService structureMarkerService;
    private CompanionSession companionSession;
    private ClientNetworking clientNetworking;
    private DatapackBiomeNameService datapackBiomeNames;
    private SharedWaypointClient sharedWaypoints;
    private CorrectionStore correctionStore;
    private MapSyncClient mapSyncClient;
    private ChunkLoadStateClient chunkLoadStateClient;
    private ChunkTimingClient chunkTimingClient;
    private UpdateCheckService updateCheck;
    private UpdateNotifier updateNotifier;
    private SurveyReminderNotifier surveyReminderNotifier;
    private UnsupportedPlatformWarningNotifier unsupportedPlatformWarningNotifier;
    private ClientGroundTeleportService groundTeleportService;
    private Keybinds keybinds;
    private CustomMarkerService customMarkerService;
    private CustomIconService customIconService;
    private CustomIconTextureManager customIconTextures;
    private DynamicPositionService dynamicPositionService;
    private PolygonOverlayService polygonOverlayService;
    private ExternalTerrainService externalTerrainService;
    private ConfluxMapApiImpl api;

    public static ConfluxMapClient get() {
        return instance;
    }

    /**
     * Freshness window for reusing a cached CPU verdict without re-validating the device
     * (the OFF engine never probes one): long enough that ordinary boots never re-measure,
     * short enough that a changed GPU (or a driver upgrade that flips the ranking) is
     * re-benchmarked within a month.
     */
    private static final long AUTO_VERDICT_MAX_AGE_MILLIS = 30L * 24 * 60 * 60 * 1000;

    /**
     * Idempotent start of the AUTO backend benchmark (also called when the user switches
     * the backend row to AUTO): the first call per process runs, later calls are no-ops.
     */
    public void ensureAutoBenchmark() {
        if (autoBenchmarkContext != null && config.predictionBackend == PredictionBackend.AUTO) {
            GpuBenchmark.runAsync(autoBenchmarkContext);
        }
    }

    @Override
    public void onInitializeClient() {
        instance = this;
        final MinecraftClient client = MinecraftClient.getInstance();

        configIo = new ConfigIo(
            FabricLoader.getInstance().getConfigDir().resolve(ConfluxMapMod.ID).resolve("config.json"),
            ConfluxMapMod.LOGGER
        );
        config = configIo.load();
        GpuBackend.configure(config.predictionBackend);
        surveyReminderNotifier = new SurveyReminderNotifier(client, config, configIo);
        unsupportedPlatformWarningNotifier = new UnsupportedPlatformWarningNotifier(
            client, config, configIo
        );
        unsupportedPlatformWarningNotifier.register();
        final Path confluxRoot = FabricLoader.getInstance().getGameDir().resolve(ConfluxMapMod.ID);
        final Path cacheRoot = confluxRoot.resolve("cache");
        // Beside (not inside) the cache/waypoints directories below, same confluxmap/ root; a
        // failed load just leaves NativeLib.available() false and prediction permanently disabled.
        // Loading before the worker pool is created also lets topology detection ask the
        // library for CPU labels (Windows efficiency classes, Linux CPUID hybrid core types);
        // without it the pool falls back to sysfs grouping or a uniform CPU.
        NativeLib.init(confluxRoot);
        // A cached CPU verdict for AUTO (same CPU, library and workload, still fresh)
        // applies before the warmup decision: the engine goes OFF and the OpenCL JIT is
        // skipped entirely - the zero-cost path for exactly the machines AUTO protects.
        // The device field cannot be revalidated here because the OFF engine never probes
        // one; freshness bounds how long a stale entry can hold a changed GPU down.
        final GpuBenchmarkStore benchmarkStore =
            new GpuBenchmarkStore(cacheRoot.resolve("gpu-benchmark.json"), ConfluxMapMod.LOGGER);
        if (config.predictionBackend == PredictionBackend.AUTO && benchmarkStore.loadPrewarmVerdict(
                GpuBenchmark.key(GpuBenchmark.NO_DEVICE), AUTO_VERDICT_MAX_AGE_MILLIS).isPresent()) {
            GpuBackend.applyAutoVerdict(PredictionBackend.CPU);
            GpuBackend.configure(PredictionBackend.CPU);
            ConfluxMapMod.LOGGER.info("AUTO backend verdict from cache: CPU (prewarm; OpenCL skipped)");
        }
        // The GPU engine's OpenCL JIT (minutes on a cold driver cache) starts compiling on a
        // background thread from client start, overlapping menu time; prediction dispatches
        // that arrive first serve the CPU reference until the build lands. The config and the
        // backend choice above are already loaded, so a CPU backend skips this entirely.
        GpuBackend.warmupAsync();
        cpuTopology = CpuTopologyDetector.defaults().detect();
        executors = new MapExecutors(
            WorkerThreadPolicy.resolve(config.workerThreadMode, config.workerThreadCount, cpuTopology)
        );
        // The AUTO benchmark measures after the worker count is known; a cache hit (or the
        // prewarmed CPU verdict above) makes it a no-op exit.
        autoBenchmarkContext = new GpuBenchmark.BenchmarkContext(
            benchmarkStore,
            () -> config.predictionBackend,
            WorkerThreadPolicy.resolve(
                ConfluxConfig.WorkerThreadMode.AUTO, 0, cpuTopology),
            GpuBenchmark.productionSeams(),
            ConfluxMapMod.LOGGER
        );
        if (config.predictionBackend == PredictionBackend.AUTO) {
            GpuBenchmark.runAsync(autoBenchmarkContext);
        }
        sessionGuard = new SessionGuard();
        gameBridge = new McGameBridge(client, sessionGuard);
        companionSession = new CompanionSession();
        final ClientWorldProfileIo clientWorldProfileIo = new ClientWorldProfileIo(
            FabricLoader.getInstance().getConfigDir().resolve(ConfluxMapMod.ID).resolve("client_worlds.json"),
            ConfluxMapMod.LOGGER
        );
        final ClientWorldProfileRegistry clientWorldProfiles = clientWorldProfileIo.load();
        final ClientWorldProfileResolver clientWorldResolver = new ClientWorldProfileResolver(
            clientWorldProfiles, UUID::randomUUID, () -> clientWorldProfileIo.save(clientWorldProfiles)
        );
        final ClientStoreRoots stores = ClientStoreRoots.under(confluxRoot, cacheRoot);
        final Path waypointRoot = stores.waypointRoot();
        final Path waypointLibraryRoot = stores.waypointLibraryRoot();
        final Path travelRoot = stores.travelRoot();
        final Path portalRoot = stores.portalRoot();
        final Path annotationRoot = stores.annotationRoot();
        final ServerAliasIo serverAliasIo = new ServerAliasIo(
            FabricLoader.getInstance().getConfigDir().resolve(ConfluxMapMod.ID).resolve("server_aliases.json"),
            ConfluxMapMod.LOGGER
        );
        final ServerAliasRegistry serverAliases = serverAliasIo.load();
        serverAliasResolver = new ServerAliasResolver(
            serverAliases,
            stores::hasExistingServerData,
            () -> serverAliasIo.save(serverAliases)
        );
        clientMultiworldService = new ClientMultiworldService(
            client, companionSession, clientWorldResolver, cacheRoot, executors.io(), serverAliasResolver
        );
        sessionTracker = new WorldSessionTracker(
            sessionGuard, companionSession, clientMultiworldService, serverAliasResolver
        );
        // A server that starts advertising an instance id changes the key its data is stored
        // under. Carry the old namespace over before the session binds its directories, or the
        // player's map looks erased on the first reconnect after the server upgrades.
        final List<NamespaceAdoption.Store> adoptableStores = stores.adoptableStores();
        sessionTracker.bindAsyncNamespaceAdopter(identity -> {
            final String legacyWorldId = companionSession.companionWorldId();
            if (legacyWorldId == null || legacyWorldId.equals(identity.worldId())) {
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            }
            final RegionCacheService cache = regionCache;
            final java.util.concurrent.CompletableFuture<Void> cacheMove = cache != null
                ? cache.adoptNamespace(identity, legacyWorldId, adoptableStores, ConfluxMapMod.LOGGER)
                : java.util.concurrent.CompletableFuture.completedFuture(null);
            final java.util.concurrent.CompletableFuture<Void> mediaMove =
                waypointMediaService.adoptNamespaceAsync(identity, legacyWorldId, ConfluxMapMod.LOGGER);
            final java.util.concurrent.CompletableFuture<Void> screenshotMove =
                mapScreenshotIndex.adoptNamespaceAsync(identity, legacyWorldId);
            return java.util.concurrent.CompletableFuture.allOf(cacheMove, mediaMove, screenshotMove);
        });
        daylightModel = new DaylightModel();
        final MapTileStack liveTileStack = MapTileStack.createLive(
            cacheRoot, executors, config, daylightModel, ConfluxMapMod.LOGGER
        );
        mapWorlds = liveTileStack.mapWorlds();
        mutations = liveTileStack.mutations();
        viewportPins = liveTileStack.viewportPins();
        tileService = liveTileStack.tiles();
        regionCache = liveTileStack.cache();

        predictionState = new PredictionState();
        spriteColorSampler = new SpriteColorSampler(client);
        biomeTintResolver = new BiomeTintResolver(client);
        structureMarkerService = new StructureMarkerService(
            cacheRoot,
            predictionState,
            companionSession::structureSearchAllowed,
            executors
        );
        predictionTileService = new PredictionTileService(sessionGuard, predictionState, executors, tileService);
        predictionTileService.bindDaylightModel(daylightModel);
        appearance = new MapAppearanceController(
            config,
            companionSession::predictionAllowed,
            new MapAppearanceController.PredictionTiles() {
                @Override
                public void setViewMode(final PredictionViewMode mode) {
                    predictionTileService.setViewMode(mode);
                }

                @Override
                public void bumpMapColorStyle() {
                    predictionTileService.bumpMapColorStyle();
                }

                @Override
                public void setMapColorStyle(final MapColorStyle style) {
                    predictionTileService.setMapColorStyle(style);
                }

                @Override
                public void setVoidColumnColor(final ConfluxConfig.VoidColumnColor color) {
                    predictionTileService.setVoidColumnColor(color);
                }

                @Override
                public void setMapQuality(final ConfluxConfig.MapQuality quality) {
                    predictionTileService.setMapQuality(quality);
                }
            },
            new MapAppearanceController.TerrainPlanes() {
                @Override
                public void reloadMapColorStyle() {
                    tileService.reloadMapColorStyle();
                }

                @Override
                public void reloadVoidColumnColor() {
                    tileService.reloadVoidColumnColor();
                }

                @Override
                public void invalidateCompositions() {
                    tileService.invalidateCompositions();
                }

                @Override
                public void releaseTextures() {
                    tileTextureManager.releaseAll();
                    obliqueShadowTexturePool.releaseAll();
                }

                @Override
                public void recaptureCurrentView() {
                    if (chunkCapture != null) {
                        chunkCapture.recaptureCurrentView();
                    }
                }
            },
            new MapAppearanceController.ObliquePlane() {
                @Override
                public void setShadowsEnabled(final boolean enabled) {
                    obliqueTileService.setShadowsEnabled(enabled);
                }

                @Override
                public void setTerrainDiffMode(final boolean enabled) {
                    obliqueTileService.setTerrainDiffMode(enabled);
                }

                @Override
                public void invalidateAllBaseTiles() {
                    obliqueTileService.invalidateAllBaseTiles();
                }

                @Override
                public void recaptureShellsInView() {
                    if (chunkCapture != null) {
                        chunkCapture.recaptureShellsInView();
                    }
                }
            },
            GpuBackend::configure,
            this::ensureAutoBenchmark,
            () -> configIo.save(config),
            () -> {
                predictionPaletteBuilder.refreshCurrentWorld();
                syncedMaterialResolver.refresh();
            },
            gameBridge::runOnRenderThread
        );
        predictionTileService.setMapColorStyle(config.mapColorStyle);
        predictionTileService.setVoidColumnColor(config.voidColumnColor);
        predictionTileService.setMapQuality(config.mapQuality);
        appearance.setPredictionViewMode(config.predictionViewMode, false);
        predictionTileService.setServerPolicyAllowsPrediction(companionSession::predictionAllowed);
        correctionStore = new CorrectionStore(
            cacheRoot.resolve("prediction")
        );
        predictionTileService.bindCorrectionStore(correctionStore);
        syncedMaterialResolver = new SyncedMaterialResolver(
            client, spriteColorSampler, biomeTintResolver,
            predictionTileService.syncedMaterials()
        );
        predictionBootstrap = new PredictionBootstrap(
            client, predictionState, companionSession, config.predictionManualSeeds,
            syncedMaterialResolver::register
        );
        clientNetworking = new ClientNetworking(companionSession);
        datapackBiomeNames = new DatapackBiomeNameService(
            client, () -> clientNetworking.requestDatapackBiomeNames(MinecraftAccess.language(client))
        );
        mapSyncClient = new MapSyncClient(
            companionSession, clientNetworking, correctionStore, predictionTileService,
            config, syncedMaterialResolver::register
        );
        chunkLoadStateClient = new ChunkLoadStateClient(companionSession, clientNetworking);
        chunkTimingClient = new ChunkTimingClient(companionSession, clientNetworking);
        serverPlayerRadar = new ServerPlayerRadarState();
        mapExportService = new MapExportService(
            confluxRoot.resolve("exports"),
            sessionGuard,
            request -> new ServiceMapExportTileSource(
                tileService,
                predictionTileService,
                request,
                request.displayMode() == FullscreenDisplayMode.CHUNK_LOAD_STATE
                    ? chunkLoadStateClient::requestExportTile
                    : ignored -> java.util.concurrent.CompletableFuture.completedFuture(request.loadState())
            )
        );
        ClientTickEvents.END_CLIENT_TICK.register(ignored -> mapExportService.tick());
        xaeroImportService = new XaeroImportService(
            mapWorlds, regionCache, mutations, cacheRoot, new XaeroSnapshotBaker(client), ConfluxMapMod.LOGGER
        );
        mcaSnapshotBaker = new McaSnapshotBaker(client, spriteColorSampler);
        mcaBackfillService = new McaBackfillService(
            mapWorlds, regionCache, mutations, executors, config,
            new ClientMcaRegionScanner(client), mcaSnapshotBaker,
            id -> CubiomesBiomeIds.nameForId(id).map(name -> "minecraft:" + name).orElse(null),
            ConfluxMapMod.LOGGER
        );
        // 2.5D shell capture & backfill stay dormant until the player switches the world map into 2.5D view.
        mcaBackfillService.setShellBackfillActive(false);
        clientNetworking.bindMapSync(mapSyncClient);
        clientNetworking.bindChunkLoadStates(chunkLoadStateClient);
        clientNetworking.bindChunkTimings(chunkTimingClient);
        clientNetworking.bindPlayerRadar(serverPlayerRadar);
        clientNetworking.register();
        sharedWaypoints = new SharedWaypointClient(client, config, configIo);
        sharedWaypoints.register();
        cn.net.rms.confluxmap.mc.net.WebMapClient.register();
        groundTeleportService = new ClientGroundTeleportService(client, config, this::resolveUnknownLanding);

        predictionPaletteBuilder = new PredictionPaletteBuilder(client, predictionState, spriteColorSampler);
        tileTextureManager = new TileTextureManager(config, liveTileStack.uploadBus(), daylightModel);
        obliqueTileService = new ObliqueTileService(
            mapWorlds, executors, config, liveTileStack.uploadBus(), liveTileStack.viewportPins(),
            regionCache::current, predictionState, companionSession::predictionAllowed
        );
        obliqueTileService.setShadowsEnabled(config.obliqueShowShadows);
        obliqueTileService.setTerrainDiffMode(config.obliqueTerrainDiff);
        mutations.subscribe(obliqueTileService);
        obliqueShadowTexturePool = new ObliqueShadowTexturePool();
        fullscreenMapBrowseService = new FullscreenMapBrowseService(
            cacheRoot,
            waypointRoot,
            annotationRoot,
            executors,
            config,
            daylightModel,
            predictionTileService
        );
        appearance.addMapColorStyleListener(
            () -> fullscreenMapBrowseService.tiles().reloadMapColorStyle()
        );
        appearance.addMapColorStyleListener(obliqueTileService::invalidateAllBaseTiles);
        appearance.addVoidColumnColorListener(
            () -> fullscreenMapBrowseService.tiles().reloadVoidColumnColor()
        );
        appearance.addVoidColumnColorListener(obliqueTileService::invalidateAllBaseTiles);
        manualSeedService = new ManualSeedService(
            config,
            configIo,
            sessionGuard,
            client::isInSingleplayer,
            companionSession::isActive,
            () -> companionSession.seedFor(PredictionDimensions.OVERWORLD).isPresent(),
            this::refreshPredictionSource
        );
        layerSelector = new LayerSelector(client, config, gameBridge);

        chunkCapture = new ChunkCaptureService(
            client, gameBridge, config, mapWorlds, executors, mutations, predictionTileService,
            companionSession::serverViewDistance,
            regionCache, spriteColorSampler, biomeTintResolver, layerSelector
        );
        clientMultiworldService.bindChunkCapture(chunkCapture);
        radarViewRange = new RadarViewRange();
        customMarkerService = new CustomMarkerService(ConfluxMapMod.LOGGER);
        customIconService = new CustomIconService();
        customIconTextures = new CustomIconTextureManager(customIconService);
        dynamicPositionService = new DynamicPositionService();
        polygonOverlayService = new PolygonOverlayService();
        externalTerrainService = ConfluxMapApiImpl.createTerrainService(
            sessionGuard, mapWorlds, regionCache, mutations, cacheRoot, ConfluxMapMod.LOGGER
        );
        radarScanner = new EntityRadarScanner(
            client, config, radarViewRange, companionSession::entityRadarAllowed
        );
        entityIconManager = new EntityIconManager(executors.side());
        playerTrail = new PlayerTrail();
        playerTrailTracker = new PlayerTrailTracker(client, config, sessionGuard, playerTrail);
        waypointService = new WaypointService(waypointRoot, executors, ConfluxMapMod.LOGGER);
        waypointListMemory = new cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory(
            confluxRoot.resolve("waypoint-list.json"), MinecraftClient.getInstance().runDirectory.toPath().resolve("config/halfmasa"), executors.io(), ConfluxMapMod.LOGGER);
        waypointLibraryService = new WaypointLibraryService(waypointLibraryRoot, executors, ConfluxMapMod.LOGGER);
        mapScreenshotIndex = new cn.net.rms.confluxmap.core.waypoint.library.MapScreenshotIndex(
            confluxRoot.resolve("map-screenshots.json"), FabricLoader.getInstance().getGameDir().resolve("screenshots"),
            executors.io(), ConfluxMapMod.LOGGER);
        waypointMediaService = new cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService(
            confluxRoot.resolve("waypoint-media"));
        waypointService.addChangeListener(waypointLibraryService::onWaypointsChanged);
        portalService = new PortalService(portalRoot, executors, ConfluxMapMod.LOGGER);
        portalScanService = new PortalScanService(client, config, portalService);
        PortalScanHandler.bind(portalScanService);
        annotationService = new AnnotationService(annotationRoot, executors, ConfluxMapMod.LOGGER);
        crossWorldWaypoints = new CrossWorldWaypointService(
            waypointRoot, clientWorldProfiles, config,
            () -> configIo.save(config), ConfluxMapMod.LOGGER
        );
        navigation = new NavigationClient(this, travelRoot);
        waypointRenderCatalog = new WaypointRenderCatalog(
            waypointService, sharedWaypoints::list, crossWorldWaypoints::siblings, config,
            companionSession::waypointsAllowed, navigation::guidance
        );
        localWaypointListModel = new LocalWaypointListModel(
            waypointService::current,
            crossWorldWaypoints::siblings,
            () -> config.localWaypointsVisible && config.crossWorldWaypointsVisible,
            (key, args) -> Texts.translatable(key, args).getString()
        );
        sharedWaypointListModel = new SharedWaypointListModel(
            sharedWaypoints::view,
            sharedWaypoints::negotiatedMinor,
            sharedWaypoints::ownerManagementAllowed,
            () -> client.player == null ? null : client.player.getUuid(),
            new ConfigWaypointPersonalPreferences(config, configIo),
            sharedWaypoints,
            (key, args) -> Texts.translatable(key, args).getString()
        );
        waypointHighlightState = new WaypointHighlightState(
            () -> config.highlightCrossDimensionVisible
        );
        measureState = new MeasureState();
        deathWatcher = new DeathWatcher(gameBridge, config, waypointService, companionSession::waypointsAllowed);
        uiResourceTheme = new UiResourceTheme(() -> config.controlStyle);
        minimapHudRenderer = new MinimapHudRenderer(
            client, config, gameBridge, tileService, tileTextureManager, radarScanner, entityIconManager,
            serverPlayerRadar, playerTrail, annotationService, layerSelector, waypointRenderCatalog,
            portalService, radarViewRange, uiResourceTheme, customMarkerService, customIconTextures,
            dynamicPositionService, polygonOverlayService, chunkCapture::setMinimapViewport,
            chunkCapture::liveTerrainPaused, companionSession::minimapAllowed
        );
        waypointItemHudRenderer = new WaypointItemHudRenderer(client, config, entityIconManager);
        waypointWorldRenderer = new WaypointWorldRenderer(
            client, config, gameBridge, waypointRenderCatalog, waypointHighlightState,
            serverPlayerRadar, waypointItemHudRenderer
        );
        fullscreenMapViewState = new FullscreenMapViewState();
        daylightTracker = new McDaylightTracker(
            client,
            config,
            daylightModel,
            mapWorlds,
            tileService,
            () -> {
                tileService.reloadLighting();
                predictionTileService.bumpLighting();
            }
        );

        // One coordinator owns the whole session transition in four explicit phases:
        // persist/rotate stores, reset in-memory state, release render resources once, notify API.
        sessionCoordinator = new ClientSessionCoordinator(gameBridge::runOnRenderThread);
        sessionCoordinator
            .addPersistStep(regionCache::onSessionChanged)
            .addPersistStep(waypointService::onSessionChanged)
            .addPersistStep(waypointLibraryService::onSessionChanged)
            .addPersistStep(portalService::onSessionChanged)
            .addPersistStep(annotationService::onSessionChanged)
            .addResetStep(fullscreenMapViewState::onSessionChanged)
            .addResetStep(chunkCapture::onSessionChanged)
            .addResetStep(tileService::onSessionChanged)
            .addResetStep(obliqueTileService::onSessionChanged)
            .addResetStep(mcaBackfillService::onSessionChanged)
            .addResetStep(session -> mcaBackfillService.setShellBackfillActive(
                chunkCapture.isShellCaptureActive()
            ))
            .addResetStep(radarScanner::onSessionChanged)
            .addResetStep(serverPlayerRadar::onSessionChanged)
            .addResetStep(playerTrailTracker::onSessionChanged)
            .addResetStep(navigation::onSessionChanged)
            .addResetStep(portalScanService::onSessionChanged)
            .addResetStep(session -> crossWorldWaypoints.update(
                session.active() ? session.world() : null,
                clientMultiworldService.currentSeedHash()
            ))
            .addResetStep(waypointHighlightState::onSessionChanged)
            .addResetStep(measureState::onSessionChanged)
            .addResetStep(correctionStore::onSessionChanged)
            .addResetStep(session -> mapSyncClient.reset())
            .addResetStep(datapackBiomeNames::onSessionChanged)
            .addResetStep(session -> chunkLoadStateClient.deactivate())
            .addResetStep(session -> chunkTimingClient.onSessionChanged())
            .addResetStep(predictionBootstrap::onSessionChanged)
            .addResetStep(predictionPaletteBuilder::onSessionChanged)
            .addResetStep(predictionTileService::onSessionChanged)
            .addResetStep(structureMarkerService::onSessionChanged)
            .addResetStep(session -> groundTeleportService.reset())
            .addRenderCleanup(entityIconManager::onSessionChanged)
            .addRenderCleanup(fullscreenMapBrowseService::clear)
            .addRenderCleanup(tileTextureManager::releaseAll)
            .addRenderCleanup(obliqueShadowTexturePool::releaseAll);
        sessionTracker.addListener(sessionCoordinator::onSessionChanged);
        clientMultiworldService.register();
        sessionTracker.register();
        ClientTickEvents.END_CLIENT_TICK.register(navigation::tick);
        ClientTickEvents.END_CLIENT_TICK.register(ignored -> mapSyncClient.tick());

        chunkCapture.register();
        portalScanService.register();
        radarScanner.register();
        entityIconManager.register();
        playerTrailTracker.register();
        minimapHudRenderer.register();
        waypointWorldRenderer.register();
        waypointItemHudRenderer.register();
        deathWatcher.register();
        daylightTracker.register();
        groundTeleportService.register();
        ResourceManagerHelper.get(ResourceType.CLIENT_RESOURCES).registerReloadListener(
            new ColorReloadListener(client, spriteColorSampler, () -> {
                if (mcaSnapshotBaker != null) {
                    mcaSnapshotBaker.clearCache();
                }
                appearance.onClientResourcesReloaded();
                chunkCapture.recaptureShellsInView();
                obliqueTileService.invalidateAllBaseTiles();
            })
        );
        ResourceManagerHelper.get(ResourceType.CLIENT_RESOURCES).registerReloadListener(
            new EntityIconReloadListener(entityIconManager)
        );
        ResourceManagerHelper.get(ResourceType.CLIENT_RESOURCES).registerReloadListener(
            new UiResourceReloadListener(uiResourceTheme, () -> gameBridge.runOnRenderThread(() -> {
                cn.net.rms.confluxmap.mc.ui.screen.WaypointPhotoTexture.invalidateAll();
                customIconTextures.closeAll();
            }))
        );
        ResourceManagerHelper.get(ResourceType.CLIENT_RESOURCES).registerReloadListener(
            new PortalIconReloadListener()
        );
        ResourceManagerHelper.get(ResourceType.CLIENT_RESOURCES).registerReloadListener(
            datapackBiomeNames
        );

        updateCheck = new UpdateCheckService(
            ConfluxMapMod.getVersion(),
            GithubReleaseFetcher.confluxMapReleases(ConfluxMapMod.getVersion()),
            ConfluxMapMod.LOGGER
        );
        if (config.updateCheckEnabled) {
            updateCheck.checkAsync();
        }
        updateNotifier = new UpdateNotifier(client, updateCheck);
        updateNotifier.register();
        surveyReminderNotifier.register();

        keybinds = new Keybinds(config, configIo, layerSelector);
        clientMultiworldService.bindOpenMapKeyDisplayName(keybinds::openMapKeyDisplayName);

        ClientTickEvents.END_CLIENT_TICK.register(ignored -> customMarkerService.tick());
        api = new ConfluxMapApiImpl(
            ConfluxMapMod.getVersion(),
            gameBridge,
            waypointService,
            sessionGuard,
            mapWorlds,
            tileService,
            predictionTileService,
            daylightModel,
            customMarkerService,
            customIconService,
            dynamicPositionService,
            polygonOverlayService,
            externalTerrainService,
            new FabricActionApi(
                client, gameBridge, config, configIo, keybinds, waypointService,
                groundTeleportService, layerSelector, sessionGuard, companionSession
            ),
            sharedWaypoints::list,
            sharedWaypoints::availability
        );
        api.install();
        // Fourth coordinator phase: plugins observe a session only after every internal module
        // (persist/rotate, state reset, render release) has applied it.
        sessionCoordinator.bindExternalApi(api::onSessionChanged);
        waypointService.addChangeListener(api::onWaypointsChanged);
        sharedWaypoints.addListener(new SharedWaypointClient.Listener() {
            @Override
            public void onWaypointsChanged(final List<SharedWaypoint> waypoints, final long revision) {
                api.onSharedWaypointsChanged(waypoints);
            }
        });
        dispatchApiPlugins(api);

        ClientLifecycleEvents.CLIENT_STOPPING.register(client2 -> shutdown());
        ConfluxMapMod.LOGGER.info(
            "Conflux Map client services started ({} threads per pool, worker threads mode {}, cpu: {})",
            executors.tileThreads(), config.workerThreadMode.toString().toLowerCase(Locale.ROOT), cpuTopology.description()
        );
    }

    /** Invokes every third-party "confluxmap" entrypoint; one failing plugin never blocks the rest. */
    private static void dispatchApiPlugins(final ConfluxMapApi apiInstance) {
        for (final ConfluxMapPlugin plugin : FabricLoader.getInstance()
            .getEntrypoints("confluxmap", ConfluxMapPlugin.class)) {
            try {
                plugin.onConfluxMapInitialize(apiInstance);
            } catch (final Throwable t) {
                ConfluxMapMod.LOGGER.error(
                    "Conflux Map API plugin {} failed to initialize",
                    plugin.getClass().getName(),
                    t
                );
            }
        }
    }

    private void shutdown() {
        // Quitting mid-world fires no session tick, so close the complete session lifecycle here.
        if (mcaSnapshotBaker != null) {
            mcaSnapshotBaker.beginShutdown();
        }
        sessionTracker.endSession();
        mapExportService.close();
        correctionStore.flush();
        surveyReminderNotifier.flush();
        configIo.save(config);
        entityIconManager.close();
        chunkCapture.close();
        datapackBiomeNames.shutdown();
        //#if MC>=260200
        //$$ Mesh.close();
        //#endif
        waypointMediaService.close();
        customIconTextures.closeAll();
        api.shutdown();
        navigation.shutdown();
        executors.shutdown(5000L);
    }

    public ConfluxConfig config() {
        return config;
    }

    public ConfigIo configIo() {
        return configIo;
    }

    public Keybinds keybinds() {
        return keybinds;
    }

    public MapExecutors executors() {
        return executors;
    }

    public SessionGuard sessionGuard() {
        return sessionGuard;
    }

    public ServerAliasResolver serverAliasResolver() {
        return serverAliasResolver;
    }

    public WorldSessionTracker sessionTracker() {
        return sessionTracker;
    }

    public ClientMultiworldService clientMultiworldService() {
        return clientMultiworldService;
    }

    public GameBridge gameBridge() {
        return gameBridge;
    }

    public MapWorldService mapWorlds() {
        return mapWorlds;
    }

    public TileService tileService() {
        return tileService;
    }

    public ObliqueTileService obliqueTileService() {
        return obliqueTileService;
    }

    public ObliqueShadowTexturePool obliqueShadowTexturePool() {
        return obliqueShadowTexturePool;
    }

    public DaylightModel daylightModel() {
        return daylightModel;
    }

    public RegionCacheService regionCache() {
        return regionCache;
    }

    public ChunkCaptureService chunkCapture() {
        return chunkCapture;
    }

    public EntityRadarScanner radarScanner() {
        return radarScanner;
    }

    public ServerPlayerRadarState serverPlayerRadar() {
        return serverPlayerRadar;
    }

    public RadarViewRange radarViewRange() {
        return radarViewRange;
    }

    public EntityIconManager entityIconManager() {
        return entityIconManager;
    }

    public PlayerTrail playerTrail() {
        return playerTrail;
    }

    public TileTextureManager tileTextureManager() {
        return tileTextureManager;
    }

    static List<NamespaceAdoption.Store> adoptableStores(final Path confluxRoot, final Path cacheRoot) {
        return ClientStoreRoots.under(confluxRoot, cacheRoot).adoptableStores();
    }

    public FullscreenMapBrowseService fullscreenMapBrowseService() {
        return fullscreenMapBrowseService;
    }

    public UiResourceTheme uiResourceTheme() {
        return uiResourceTheme;
    }

    /** Single controller for every appearance and prediction setting shared by all entry points. */
    public MapAppearanceController appearance() {
        return appearance;
    }

    /**
     * Forces a prediction-plane re-shade through the style epoch; no cache is cleared and
     * captured map textures remain resident.
     */
    public void reloadPredictionTiles() {
        appearance.reloadPredictionTiles();
    }

    /**
     * Restyles every rendered terrain plane after the shared colour style changes: both planes
     * re-shade in place through their style epochs - resident textures stay until each
     * tile's recomposed replacement uploads.
     */
    public void onMapColorStyleChanged() {
        appearance.setMapColorStyle(config.mapColorStyle, false);
    }

    /**
     * Restyles every rendered terrain plane after the void-column color changes: both planes
     * re-shade in place through their void epochs - resident textures stay until each
     * tile's recomposed replacement uploads.
     */
    public void onVoidColumnColorChanged() {
        appearance.setVoidColumnColor(config.voidColumnColor, false);
    }

    /** Invalidates terrain planes after the Nether ceiling bedrock thickness toggle changes. */
    public void onNetherCeilingBedrockThicknessChanged() {
        appearance.setNetherCeilingBedrockThickness(config.showNetherCeilingBedrockThickness, false);
    }

    /** Re-resolves the active session's seed source after a local seed setting changes. */
    private void refreshPredictionSource() {
        final SessionGuard.Session session = sessionGuard.current();
        predictionBootstrap.onSessionChanged(session);
        predictionPaletteBuilder.onSessionChanged(session);
        predictionTileService.reloadAll();
        obliqueTileService.invalidateAllBaseTiles();
        structureMarkerService.onSessionChanged(session);
        gameBridge.runOnRenderThread(tileTextureManager::releasePredicted);
    }

    public FullscreenMapViewState fullscreenMapViewState() {
        return fullscreenMapViewState;
    }

    /**
     * Enables or disables live 2.5D {@code ChunkShell} extraction and singleplayer MCA shell
     * backfill together. Activated when the player switches the fullscreen map into 2.5D view,
     * kept active when closing the fullscreen map from 2.5D view, and deactivated when returning
     * to the fullscreen map and switching to another view mode (or leaving the world).
     */
    public void setObliqueCaptureActive(final boolean active) {
        if (chunkCapture != null) {
            chunkCapture.setShellCaptureActive(active);
        }
        if (mcaBackfillService != null) {
            mcaBackfillService.setShellBackfillActive(active);
        }
    }

    public LayerSelector layerSelector() {
        return layerSelector;
    }

    public WaypointService waypointService() {
        return waypointService;
    }

    public cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory waypointListMemory() { return waypointListMemory; }

    public WaypointLibraryService waypointLibraryService() {
        return waypointLibraryService;
    }

    public cn.net.rms.confluxmap.core.waypoint.library.MapScreenshotIndex mapScreenshotIndex() { return mapScreenshotIndex; }

    public cn.net.rms.confluxmap.core.waypoint.library.WaypointMediaService waypointMediaService() {
        return waypointMediaService;
    }

    public NavigationClient navigation() {
        return navigation;
    }

    public PortalService portalService() {
        return portalService;
    }

    public PortalScanService portalScanService() {
        return portalScanService;
    }

    public AnnotationService annotationService() {
        return annotationService;
    }

    public CrossWorldWaypointService crossWorldWaypoints() {
        return crossWorldWaypoints;
    }

    public WaypointRenderCatalog waypointRenderCatalog() {
        return waypointRenderCatalog;
    }

    public WaypointHighlightState waypointHighlightState() {
        return waypointHighlightState;
    }

    public MeasureState measureState() {
        return measureState;
    }

    public WaypointItemHudRenderer waypointItemHudRenderer() {
        return waypointItemHudRenderer;
    }

    public PredictionState predictionState() {
        return predictionState;
    }

    public PredictionTileService predictionTileService() {
        return predictionTileService;
    }

    public MapExportService mapExportService() {
        return mapExportService;
    }

    public XaeroImportService xaeroImportService() {
        return xaeroImportService;
    }

    public McaBackfillService mcaBackfillService() {
        return mcaBackfillService;
    }

    public StructureMarkerService structureMarkerService() {
        return structureMarkerService;
    }

    public ManualSeedService manualSeedService() {
        return manualSeedService;
    }

    public CompanionSession companionSession() {
        return companionSession;
    }

    public ClientNetworking clientNetworking() {
        return clientNetworking;
    }

    public MapSyncClient mapSyncClient() {
        return mapSyncClient;
    }

    public ChunkLoadStateClient chunkLoadStateClient() {
        return chunkLoadStateClient;
    }

    public ChunkTimingClient chunkTimingClient() {
        return chunkTimingClient;
    }

    public LocalWaypointListModel localWaypointListModel() {
        return localWaypointListModel;
    }

    public SharedWaypointListModel sharedWaypointListModel() {
        return sharedWaypointListModel;
    }

    public SharedWaypointClient sharedWaypoints() {
        return sharedWaypoints;
    }

    public UpdateCheckService updateCheck() {
        return updateCheck;
    }

    public void dismissSurveyReminder() {
        surveyReminderNotifier.dismiss();
    }

    public ClientGroundTeleportService groundTeleportService() {
        return groundTeleportService;
    }

    public CustomMarkerService customMarkers() {
        return customMarkerService;
    }

    public CustomIconTextureManager customIconTextures() {
        return customIconTextures;
    }

    public DynamicPositionService dynamicPositions() {
        return dynamicPositionService;
    }

    public PolygonOverlayService polygonOverlays() {
        return polygonOverlayService;
    }

    /** The public API facade; non-null once client services have started. */
    public ConfluxMapApiImpl api() {
        return api;
    }

    /**
     * Teleport-resolver bridge: forwards the service's unknown-landing query to the API
     * event. The service is constructed before {@code api}, so the answer stays empty
     * until the API is installed; every real teleport happens after client startup.
     */
    private OptionalInt resolveUnknownLanding(
        final int blockX,
        final int blockZ,
        final DimensionId dimension,
        final boolean voidColumn
    ) {
        final ConfluxMapApiImpl current = api;
        final OptionalInt extension = current == null ? OptionalInt.empty() : current.resolveTeleportLanding(
            blockX, blockZ, dimension, voidColumn
        );
        if (extension.isPresent() || waypointListMemory == null || !waypointListMemory.options().unknownHeightFallback) return extension;
        final var world = MinecraftClient.getInstance().world;
        if (world == null || !dimension.equals(gameBridge.session().dimension())) return OptionalInt.empty();
        final int bottom = world.getBottomY();
        final int ceiling = Math.min(world.getTopY(), bottom
            + cn.net.rms.confluxmap.mc.world.LayerSelector.logicalHeight(world.getDimension()));
        return ceiling - bottom < 3 ? OptionalInt.empty()
            : OptionalInt.of(Math.max(bottom + 1, Math.min(ceiling - 2, waypointListMemory.options().unknownHeight)));
    }
}
