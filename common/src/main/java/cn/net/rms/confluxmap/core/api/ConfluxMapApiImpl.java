package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.ActionApi;
import cn.net.rms.confluxmap.api.ConfluxMapApi;
import cn.net.rms.confluxmap.api.ConfluxMapApiBridge;
import cn.net.rms.confluxmap.api.ConfluxMapEvents;
import cn.net.rms.confluxmap.api.Event;
import cn.net.rms.confluxmap.api.EventRegistration;
import cn.net.rms.confluxmap.api.IconApi;
import cn.net.rms.confluxmap.api.MapDataApi;
import cn.net.rms.confluxmap.api.MarkerApi;
import cn.net.rms.confluxmap.api.OverlayApi;
import cn.net.rms.confluxmap.api.PositionApi;
import cn.net.rms.confluxmap.api.SharedWaypointApi;
import cn.net.rms.confluxmap.api.TerrainApi;
import cn.net.rms.confluxmap.api.WaypointApi;
import cn.net.rms.confluxmap.bridge.GameBridge;
import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointAvailability;
import cn.net.rms.confluxmap.core.predict.PredictionTileService;
import cn.net.rms.confluxmap.core.shared.SharedWaypoint;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointService;
import cn.net.rms.confluxmap.core.waypoint.WaypointStore;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Assembles the public API over the live client services. Constructed (and
 * {@link #install()}ed) by the Fabric composition root once every service is wired; the
 * session tracker drives {@link #onSessionChanged} as the last listener of its chain so
 * plugins observe a session only after the mod's own listeners have applied it.
 */
public final class ConfluxMapApiImpl implements ConfluxMapApi {
    private final String version;
    private final WaypointService waypointService;
    private final WaypointApi waypoints;
    private final SharedWaypointApi sharedWaypoints;
    private final MapDataApi mapData;
    private final MarkerApi markers;
    private final IconApi icons;
    private final PositionApi positions;
    private final OverlayApi overlays;
    private final ExternalTerrainService terrainService;
    private final TerrainApi terrain;
    private final ActionApi actions;
    private final EventBus events = new EventBus();
    private SessionGuard.Session lastSeen = SessionGuard.Session.NONE;
    private Runnable uninstallHandle;

    public ConfluxMapApiImpl(
        final String version,
        final GameBridge bridge,
        final WaypointService waypointService,
        final SessionGuard guard,
        final MapWorldService mapWorlds,
        final TileService tiles,
        final PredictionTileService prediction,
        final DaylightModel daylight,
        final CustomMarkerService markers,
        final ActionApi actions,
        final Supplier<List<SharedWaypoint>> sharedWaypointList,
        final Supplier<SharedWaypointAvailability> sharedWaypointAvailability
    ) {
        this(
            version, bridge, waypointService, guard, mapWorlds, tiles, prediction, daylight,
            markers, new CustomIconService(), new DynamicPositionService(), new PolygonOverlayService(),
            new ExternalTerrainService(guard, mapWorlds, null, null, null, LogManager.getLogger()),
            actions, sharedWaypointList, sharedWaypointAvailability
        );
    }

    public ConfluxMapApiImpl(
        final String version,
        final GameBridge bridge,
        final WaypointService waypointService,
        final SessionGuard guard,
        final MapWorldService mapWorlds,
        final TileService tiles,
        final PredictionTileService prediction,
        final DaylightModel daylight,
        final CustomMarkerService markers,
        final CustomIconService icons,
        final DynamicPositionService positions,
        final PolygonOverlayService overlays,
        final ExternalTerrainService terrainService,
        final ActionApi actions,
        final Supplier<List<SharedWaypoint>> sharedWaypointList,
        final Supplier<SharedWaypointAvailability> sharedWaypointAvailability
    ) {
        this.version = Objects.requireNonNull(version, "version");
        this.waypointService = waypointService;
        this.waypoints = new ApiWaypoints(bridge, waypointService);
        this.sharedWaypoints = new ApiSharedWaypoints(sharedWaypointList, sharedWaypointAvailability);
        this.mapData = new ApiMapData(guard, mapWorlds, tiles, prediction, daylight);
        this.markers = new MarkerApiFacade(Objects.requireNonNull(markers, "markers"));
        this.icons = new IconApiFacade(Objects.requireNonNull(icons, "icons"));
        this.positions = new PositionApiFacade(Objects.requireNonNull(positions, "positions"));
        this.overlays = new OverlayApiFacade(Objects.requireNonNull(overlays, "overlays"));
        this.terrainService = Objects.requireNonNull(terrainService, "terrainService");
        this.terrain = new TerrainApiFacade(terrainService);
        this.actions = actions;
    }

    /** Convenience factory for wiring live disk-backed external terrain writes. */
    public static ExternalTerrainService createTerrainService(
        final SessionGuard guard,
        final MapWorldService mapWorlds,
        final RegionCacheService regionCaches,
        final WorldMutationBus mutations,
        final Path cacheRoot,
        final Logger logger
    ) {
        return new ExternalTerrainService(guard, mapWorlds, regionCaches, mutations, cacheRoot, logger);
    }

    @Override
    public String version() {
        return version;
    }

    @Override
    public int apiVersion() {
        return ConfluxMapApi.API_VERSION;
    }

    @Override
    public ConfluxMapEvents events() {
        return events;
    }

    @Override
    public WaypointApi waypoints() {
        return waypoints;
    }

    @Override
    public SharedWaypointApi sharedWaypoints() {
        return sharedWaypoints;
    }

    @Override
    public MapDataApi mapData() {
        return mapData;
    }

    @Override
    public MarkerApi markers() {
        return markers;
    }

    @Override
    public IconApi icons() {
        return icons;
    }

    @Override
    public PositionApi positions() {
        return positions;
    }

    @Override
    public OverlayApi overlays() {
        return overlays;
    }

    @Override
    public TerrainApi terrain() {
        return terrain;
    }

    @Override
    public ActionApi actions() {
        return actions;
    }

    public synchronized void install() {
        if (uninstallHandle != null) {
            return;
        }
        uninstallHandle = ConfluxMapApiBridge.install(this);
    }

    public synchronized void shutdown() {
        if (uninstallHandle != null) {
            final Runnable handle = uninstallHandle;
            uninstallHandle = null;
            handle.run();
        }
        terrainService.shutdown();
    }

    /** Session-tracker listener (main thread, last in the chain). */
    public void onSessionChanged(final SessionGuard.Session session) {
        final SessionGuard.Session before = lastSeen;
        lastSeen = session;
        if (before.active() && !session.active()) {
            events.fireSessionEnded(before);
        } else if (!before.active() && session.active()) {
            events.fireSessionStarted(session);
        } else if (before.active()) {
            if (!before.world().equals(session.world())) {
                events.fireSessionEnded(before);
                events.fireSessionStarted(session);
            } else if (!before.dimension().equals(session.dimension())) {
                events.dimensionChanged.fire(eventOf(session));
            }
        }
    }

    /** WaypointService change listener (main thread). */
    public void onWaypointsChanged(final List<Waypoint> waypoints) {
        final WaypointStore store = waypointService.current();
        final String worldId = store == null ? "" : store.world().worldId();
        events.waypointsChanged.fire(
            new ConfluxMapEvents.WaypointChangeEvent(worldId, ApiMappers.toApi(waypoints))
        );
    }

    /** Fullscreen map screen lifecycle hooks (render thread). */
    public void fireFullscreenMapOpened(final DimensionId dimension) {
        events.fullscreenMapOpened.fire(
            new ConfluxMapEvents.MapScreenEvent(dimension.toString())
        );
    }

    public void fireFullscreenMapClosed(final DimensionId dimension) {
        events.fullscreenMapClosed.fire(
            new ConfluxMapEvents.MapScreenEvent(dimension.toString())
        );
    }

    /** Shared-waypoint catalog change listener (main thread). */
    public void onSharedWaypointsChanged(final List<SharedWaypoint> waypoints) {
        events.sharedWaypointsChanged.fire(
            new ConfluxMapEvents.SharedWaypointChange(ApiSharedWaypoints.toApi(waypoints))
        );
    }

    /**
     * Fires {@link ConfluxMapEvents#waypointListOpening()} and returns the payload so the
     * opening screen can apply whatever the listeners requested (main thread).
     */
    public ConfluxMapEvents.WaypointListOpening queryWaypointListOpening(
        final boolean openedFromHotkey,
        final boolean sharedWaypointsEnabled
    ) {
        final ConfluxMapEvents.WaypointListOpening opening =
            ConfluxMapApiBridge.newWaypointListOpening(openedFromHotkey, sharedWaypointsEnabled);
        events.waypointListOpening.fire(opening);
        return opening;
    }

    /**
     * Fires {@link ConfluxMapEvents#teleportLandingResolve()} and returns the supplied
     * landing height, if any. Main thread only; the teleport paths consult this only
     * when they have no landing answer of their own.
     */
    public OptionalInt resolveTeleportLanding(
        final int blockX,
        final int blockZ,
        final DimensionId dimension,
        final boolean voidColumn
    ) {
        final ConfluxMapEvents.TeleportLandingResolve resolve =
            ConfluxMapApiBridge.newTeleportLandingResolve(
                blockX, blockZ, dimension.toString(), voidColumn
            );
        events.teleportLandingResolve.fire(resolve);
        return resolve.landingY();
    }

    /** Location-menu action report hook (main thread). */
    public void fireLocationActionPerformed(
        final ConfluxMapEvents.LocationAction action,
        final int blockX,
        final int blockZ,
        final DimensionId dimension,
        final boolean heightKnown
    ) {
        events.locationActionPerformed.fire(
            new ConfluxMapEvents.LocationActionEvent(action, blockX, blockZ, dimension.toString(), heightKnown)
        );
    }

    /** Runs {@code body} on the main thread; completes synchronously when already there. */
    public static <T> CompletableFuture<T> callOnMain(final GameBridge bridge, final Supplier<T> body) {
        if (bridge.isOnRenderThread()) {
            try {
                return CompletableFuture.completedFuture(body.get());
            } catch (final Throwable t) {
                return CompletableFuture.failedFuture(t);
            }
        }
        final CompletableFuture<T> result = new CompletableFuture<>();
        bridge.runOnRenderThread(() -> {
            try {
                result.complete(body.get());
            } catch (final Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result;
    }

    private static ConfluxMapEvents.SessionEvent eventOf(final SessionGuard.Session session) {
        return new ConfluxMapEvents.SessionEvent(
            session.world().serverId(), session.world().worldId(), session.dimension().toString()
        );
    }

    private static final class MarkerApiFacade implements MarkerApi {
        private final CustomMarkerService delegate;

        private MarkerApiFacade(final CustomMarkerService delegate) {
            this.delegate = delegate;
        }

        @Override
        public EventRegistration registerProvider(
            final String ownerId,
            final CustomMarkerProvider provider
        ) {
            return delegate.registerProvider(ownerId, provider);
        }

        @Override
        public List<ApiMarker> markers() {
            return delegate.markers();
        }
    }

    private static final class IconApiFacade implements IconApi {
        private final CustomIconService delegate;

        private IconApiFacade(final CustomIconService delegate) {
            this.delegate = delegate;
        }

        @Override
        public EventRegistration registerIcon(
            final String ownerId,
            final String iconKey,
            final int width,
            final int height,
            final int[] argbPixels
        ) {
            return delegate.registerIcon(ownerId, iconKey, width, height, argbPixels);
        }

        @Override
        public boolean unregisterIcon(final String ownerId, final String iconKey) {
            return delegate.unregisterIcon(ownerId, iconKey);
        }

        @Override
        public boolean hasIcon(final String ownerId, final String iconKey) {
            return delegate.hasIcon(ownerId, iconKey);
        }
    }

    private static final class PositionApiFacade implements PositionApi {
        private final DynamicPositionService delegate;

        private PositionApiFacade(final DynamicPositionService delegate) {
            this.delegate = delegate;
        }

        @Override
        public PositionSource registerSource(final String ownerId) {
            return delegate.registerSource(ownerId);
        }

        @Override
        public List<ApiPosition> positions() {
            return delegate.positions();
        }
    }

    private static final class OverlayApiFacade implements OverlayApi {
        private final PolygonOverlayService delegate;

        private OverlayApiFacade(final PolygonOverlayService delegate) {
            this.delegate = delegate;
        }

        @Override
        public OverlayLayer registerLayer(final String ownerId) {
            return delegate.registerLayer(ownerId);
        }

        @Override
        public List<ApiPolygon> polygons() {
            return delegate.polygons();
        }
    }

    private static final class TerrainApiFacade implements TerrainApi {
        private final ExternalTerrainService delegate;

        private TerrainApiFacade(final ExternalTerrainService delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableFuture<TerrainWriteResult> writeChunks(
            final Collection<ExternalTerrainChunk> chunks
        ) {
            return delegate.writeChunks(chunks);
        }
    }

    private static final class EventBus implements ConfluxMapEvents {
        final EventChannel<SessionEvent> sessionStarted = new EventChannel<>();
        final EventChannel<SessionEvent> sessionEnded = new EventChannel<>();
        final EventChannel<SessionEvent> dimensionChanged = new EventChannel<>();
        final EventChannel<MapScreenEvent> fullscreenMapOpened = new EventChannel<>();
        final EventChannel<MapScreenEvent> fullscreenMapClosed = new EventChannel<>();
        final EventChannel<WaypointChangeEvent> waypointsChanged = new EventChannel<>();
        final EventChannel<WaypointListOpening> waypointListOpening = new EventChannel<>();
        final EventChannel<SharedWaypointChange> sharedWaypointsChanged = new EventChannel<>();
        final EventChannel<LocationActionEvent> locationActionPerformed = new EventChannel<>();
        final EventChannel<TeleportLandingResolve> teleportLandingResolve = new EventChannel<>();

        void fireSessionStarted(final SessionGuard.Session session) {
            sessionStarted.fire(eventOf(session));
        }

        void fireSessionEnded(final SessionGuard.Session session) {
            sessionEnded.fire(eventOf(session));
        }

        @Override
        public Event<SessionEvent> sessionStarted() {
            return sessionStarted;
        }

        @Override
        public Event<SessionEvent> sessionEnded() {
            return sessionEnded;
        }

        @Override
        public Event<SessionEvent> dimensionChanged() {
            return dimensionChanged;
        }

        @Override
        public Event<MapScreenEvent> fullscreenMapOpened() {
            return fullscreenMapOpened;
        }

        @Override
        public Event<MapScreenEvent> fullscreenMapClosed() {
            return fullscreenMapClosed;
        }

        @Override
        public Event<WaypointChangeEvent> waypointsChanged() {
            return waypointsChanged;
        }

        @Override
        public Event<WaypointListOpening> waypointListOpening() {
            return waypointListOpening;
        }

        @Override
        public Event<SharedWaypointChange> sharedWaypointsChanged() {
            return sharedWaypointsChanged;
        }

        @Override
        public Event<LocationActionEvent> locationActionPerformed() {
            return locationActionPerformed;
        }

        @Override
        public Event<TeleportLandingResolve> teleportLandingResolve() {
            return teleportLandingResolve;
        }
    }
}
