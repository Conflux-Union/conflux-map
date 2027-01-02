package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.bridge.GameBridge;
import cn.net.rms.confluxmap.bridge.PlayerView;
import cn.net.rms.confluxmap.compat.Ids;
import cn.net.rms.confluxmap.compat.Keys;
import cn.net.rms.confluxmap.compat.MinecraftAccess;
import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.Widgets;
import cn.net.rms.confluxmap.core.api.ConfluxMapApiImpl;
import cn.net.rms.confluxmap.core.api.CustomMarkerService;
import cn.net.rms.confluxmap.core.annotation.AnnotationProjection;
import cn.net.rms.confluxmap.core.annotation.AnnotationService;
import cn.net.rms.confluxmap.core.annotation.AnnotationStore;
import cn.net.rms.confluxmap.core.annotation.AnnotationTool;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.export.MapExportRequest;
import cn.net.rms.confluxmap.core.export.MapExportResolution;
import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.oblique.CardinalYaw;
import cn.net.rms.confluxmap.core.oblique.CompositeColumnView;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.core.oblique.FullscreenViewMode;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueColumnSource;
import cn.net.rms.confluxmap.core.oblique.ObliqueM2MeshFeed;
import cn.net.rms.confluxmap.core.oblique.ObliqueMeshFeed;
import cn.net.rms.confluxmap.core.oblique.ObliqueProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileKey;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import cn.net.rms.confluxmap.core.oblique.StructureDepthEstimator;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkMeshCache;
import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.multiworld.ClientWorldProfile;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointAvailability;
import cn.net.rms.confluxmap.core.portal.PortalIcon;
import cn.net.rms.confluxmap.core.portal.PortalMarker;
import cn.net.rms.confluxmap.core.portal.PortalService;
import cn.net.rms.confluxmap.core.pyramid.FramePlanner;
import cn.net.rms.confluxmap.core.predict.BaselineSampler;
import cn.net.rms.confluxmap.core.predict.BiomeCandidateSearch;
import cn.net.rms.confluxmap.core.predict.NativeBaselineSampler;
import cn.net.rms.confluxmap.core.predict.PredictedTileKeys;
import cn.net.rms.confluxmap.core.predict.PredictionDimensions;
import cn.net.rms.confluxmap.core.predict.PredictionState;
import cn.net.rms.confluxmap.core.predict.PredictionTileService;
import cn.net.rms.confluxmap.core.predict.StructureIndex;
import cn.net.rms.confluxmap.core.radar.RadarEntry;
import cn.net.rms.confluxmap.core.radar.RadarViewRange;
import cn.net.rms.confluxmap.core.radar.ServerPlayerRadarEntries;
import cn.net.rms.confluxmap.core.radar.ServerPlayerRadarState;
import cn.net.rms.confluxmap.core.selection.ChunkSelectionMath;
import cn.net.rms.confluxmap.core.store.MapWorld;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.store.WorldMutationListener;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.tile.BiomeTileKeys;
import cn.net.rms.confluxmap.core.tile.TileService;
import cn.net.rms.confluxmap.core.trail.PlayerTrail;
import cn.net.rms.confluxmap.core.trail.PlayerTrailProjection;
import cn.net.rms.confluxmap.core.update.UpdateCheckService;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.Easing;
import cn.net.rms.confluxmap.core.util.Stagger;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.core.util.TileViewport;
import cn.net.rms.confluxmap.core.util.ChunkViewport;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderCatalog;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderEntry;
import cn.net.rms.confluxmap.core.waypoint.WaypointVerticalRelation;
import cn.net.rms.confluxmap.core.waypoint.DimensionScale;
import cn.net.rms.confluxmap.core.waypoint.WaypointService;
import cn.net.rms.confluxmap.core.waypoint.WaypointStore;
import cn.net.rms.confluxmap.mc.input.KeybindAction;
import cn.net.rms.confluxmap.mc.net.ChunkLoadStateClient;
import cn.net.rms.confluxmap.mc.net.CompanionSession;
import cn.net.rms.confluxmap.mc.net.shared.SharedWaypointClient;
import cn.net.rms.confluxmap.mc.oblique.CpuObliqueBackend;
import cn.net.rms.confluxmap.mc.oblique.ObliqueBackends;
import cn.net.rms.confluxmap.mc.oblique.ObliqueRenderRequest;
import cn.net.rms.confluxmap.mc.predict.StructureMarkerService;
import cn.net.rms.confluxmap.mc.radar.EntityIconManager;
import cn.net.rms.confluxmap.mc.radar.EntityRadarScanner;
import cn.net.rms.confluxmap.mc.radar.RadarMarkerRenderer;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import cn.net.rms.confluxmap.mc.render.MapTileRenderer;
import cn.net.rms.confluxmap.mc.render.ObliqueShadowTexturePool;
import cn.net.rms.confluxmap.mc.render.TextureBinds;
import cn.net.rms.confluxmap.mc.render.TileTextureManager;
import cn.net.rms.confluxmap.mc.teleport.ClientGroundTeleportService;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.UiIcon;
import cn.net.rms.confluxmap.mc.ui.UiResourceTheme;
import cn.net.rms.confluxmap.mc.ui.UiTextureRegion;
import cn.net.rms.confluxmap.mc.ui.AnnotationRenderer;
import cn.net.rms.confluxmap.mc.ui.DisplayModeIconCatalog;
import cn.net.rms.confluxmap.mc.ui.PlayerMarkerRenderer;
import cn.net.rms.confluxmap.mc.ui.PlayerTrailRenderer;
import cn.net.rms.confluxmap.mc.ui.anim.UiMotion;
import cn.net.rms.confluxmap.mc.ui.WaypointMarkerRenderer;
import cn.net.rms.confluxmap.mc.ui.world.WaypointHighlightState;
import cn.net.rms.confluxmap.mc.ui.PortalMarkerRenderer;
import cn.net.rms.confluxmap.mc.ui.StructureMarkerRenderer;
import cn.net.rms.confluxmap.mc.world.LayerSelector;
import cn.net.rms.confluxmap.mc.world.ClientMultiworldService;
import cn.net.rms.confluxmap.mc.world.FullscreenMapBrowseService;
import cn.net.rms.confluxmap.mc.world.FullscreenMapLayerPolicy;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import net.minecraft.client.MinecraftClient;
//#if MC>=12000
//$$ import net.minecraft.client.gui.DrawContext;
//#endif
//#if MC>=12109
//$$ import net.minecraft.client.gui.Click;
//$$ import net.minecraft.client.input.KeyInput;
//#endif
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.GameRenderer;
//#if MC>=12108 && MC<12111
//$$ import net.minecraft.client.gl.RenderPipelines;
//#elseif MC>=12103 && MC<12108
//$$ import net.minecraft.client.render.RenderLayer;
//#endif
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.Entity;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.MathHelper;

/**
 * Fullscreen, panning/zooming explorable map. Opened and closed by the
 * {@code open_map} keybind (M by default); always north-locked (no rotation).
 * View state is continuous: the persistent {@link #camera} holds the world point at
 * viewport center and the blocks-per-pixel zoom, clamped to the configured
 * fullscreen-map zoom limits. The displayed LOD is derived from that scale
 * ({@link #currentLod()}) so zooming out smoothly walks up the tile
 * pyramid {@link TileService} composes in core/. Each rendered pass reads an
 * immutable {@link MapFrameContext}, so split-map and coordinate-jump backdrop
 * passes never rewrite this screen's fields.
 *
 * <p>Never calls {@link TileTextureManager#beginFrame()} on the live manager - that owner call
 * belongs to the HUD's {@code MinimapTilePainter.beginFrame}. {@link #renderContents} joins the
 * owner's frame through {@link TileTextureManager#joinFrame()} exactly once per frame, and in a
 * frame the HUD owner was skipped the join carries the frame work itself.
 */
public final class FullscreenMapScreen extends ConfluxScreen {

    /**
     * Whether {@code screen} is a fullscreen map surface (either {@link FullscreenMapScreen}
     * itself or a {@link SplitMapScreen} that embeds it) and therefore owns the active map
     * viewport instead of the HUD minimap.
     */
    public static boolean isMapScreen(final Screen screen) {
        return screen instanceof FullscreenMapScreen || screen instanceof SplitMapScreen;
    }

    private static final double DEFAULT_SCALE = 2.0;
    private static final double ZOOM_STEP = 1.26;
    private static final int DEFAULT_CANDIDATE_WAYPOINT_Y = 64;
    private static final int FULL3D_TERRAIN_MIN_Y = -64;
    private static final int FULL3D_TERRAIN_MAX_Y = 320;

    static final int MARGIN = 6;
    static final int CONTROL_SIZE = 22;
    private static final int CONTROL_ICON_SIZE = 16;
    static final int CONTROL_GAP = 3;
    /**
     * Clear map between the compass and the buttons on its right: as wide as the gap the scale label
     * leaves above the compass. The label's Chinese glyphs hang one pixel below its digits.
     */
    static final int COMPASS_GAP = 11;
    /**
     * Share of the tool-group flight timeline that each button waits behind the previous
     * one; the slices compress per-button flights by the same factor, so the group still
     * finishes together.
     */
    private static final float TOOL_GROUP_STAGGER_FRACTION = 0.25f;
    private static final Identifier VIEW_GROUP_ICON = Ids.of(
        "confluxmap", "textures/gui/group_view.png"
    );
    private static final Identifier WAYPOINT_GROUP_ICON = Ids.of(
        "confluxmap", "textures/gui/group_waypoints.png"
    );
    private static final Identifier ACTIONS_GROUP_ICON = Ids.of(
        "confluxmap", "textures/gui/group_actions.png"
    );
    private static final Identifier LOCAL_WAYPOINT_ICON = Ids.of(
        "confluxmap", "textures/gui/waypoint_local.png"
    );
    private static final Identifier LOCAL_WAYPOINT_OFF_ICON = Ids.of(
        "confluxmap", "textures/gui/waypoint_local_off.png"
    );
    private static final Identifier SHARED_WAYPOINT_ICON = Ids.of(
        "confluxmap", "textures/gui/waypoint_shared.png"
    );
    private static final Identifier SHARED_WAYPOINT_OFF_ICON = Ids.of(
        "confluxmap", "textures/gui/waypoint_shared_off.png"
    );
    private static final Identifier MANAGE_WAYPOINT_ICON = Ids.of(
        "confluxmap", "textures/gui/waypoint_manage.png"
    );
    private static final Identifier STRUCTURE_SEARCH_ICON = Ids.of(
        "confluxmap", "textures/gui/structure_search.png"
    );
    private static final Identifier STRUCTURE_SEARCH_OFF_ICON = Ids.of(
        "confluxmap", "textures/gui/structure_search_off.png"
    );
    private static final Identifier MAP_EXPORT_ICON = Ids.of(
        "confluxmap", "textures/gui/map_export.png"
    );
    private static final Identifier MAP_IMPORT_ICON = Ids.of(
        "confluxmap", "textures/gui/map_import.png"
    );
    private static final Identifier MAP_COORDINATE_JUMP_ICON = Ids.of(
        "confluxmap", "textures/gui/map_coordinate_jump.png"
    );
    private static final Identifier MAP_LOADED_RANGE_ICON = Ids.of(
        "confluxmap", "textures/gui/map_loaded_range.png"
    );
    private static final Identifier TIMING_ICON = Ids.of("confluxmap", "textures/gui/chunk_timings.png");
    private static final Identifier MAP_CHUNK_GRID_ICON = Ids.of(
        "confluxmap", "textures/gui/map_chunk_grid.png"
    );
    private static final Identifier OBLIQUE_VIEW_ICON = Ids.of(
        "confluxmap", "textures/gui/map_oblique.png"
    );
    private static final Identifier FULL3D_VIEW_ICON = Ids.of(
        "confluxmap", "textures/gui/map_full3d.png"
    );
    private static final Identifier MAP_SETTINGS_ICON = Ids.of(
        "confluxmap", "textures/gui/map_settings.png"
    );
    private static final Identifier WORLD_PROFILE_ICON = Ids.of(
        "confluxmap", "textures/gui/world_profile.png"
    );
    private static final Identifier ANNOTATION_DRAWING_ICON = Ids.of(
        "confluxmap", "textures/gui/annotation_drawing.png"
    );
    private static final Identifier MAP_TIMELINE_ICON = Ids.of(
        "confluxmap", "textures/gui/map_timeline.png"
    );
    static final int TEXT_COLOR = 0xFFFFFFFF;
    /** Measure overlay: teal line reads over green/brown terrain without clashing with the amber annotation palette. */
    /** Region selection: amber stays distinct from the teal measure and blue export overlays. */
    private static final int REGION_SELECT_FILL = 0x26FFE066;
    private static final int REGION_SELECT_BORDER = 0xFFFFE066;
    private static final int REGION_SELECT_LABEL_BACKGROUND = 0xD0181822;
    private static final int REGION_SELECT_LABEL_PADDING = 3;
    private static final int REGION_SELECT_LABEL_LINE_GAP = 2;
    static final int BACKGROUND_COLOR = 0xFF101018;
    private static final int PLAYER_MARKER_COLOR = 0xFFFFFFFF;
    private static final int CHUNK_HIGHLIGHT_FILL = 0x22FFFFFF;
    private static final int CHUNK_HIGHLIGHT_BORDER = 0x66FFFFFF;
    /** Below this on-screen chunk width, skip the chunk grid/highlight entirely to avoid moire noise when zoomed out. */
    private static final double MIN_CHUNK_GRID_SPACING_PX = 6.0;
    /** Blocks-per-pixel threshold below which every marker's name shows continuously, not just on hover (deliverable C). */
    static final double NAME_LABEL_MAX_SCALE = 2.0;
    private static final double HOVER_RADIUS_PX = 6.0;
    /** Cursor travel between left-press and left-release below which a hovered marker click edits it, not pans (see {@link #mouseReleased}). */
    static final double CLICK_DRAG_TOLERANCE_PX = 4.0;
    /** Radar markers are ~12px across; cull with enough margin that one straddling the edge doesn't pop. */
    private static final float RADAR_CULL_MARGIN = 8f;

    /** Null when MaliLib owns the binding and closes this screen through the shared action handler. */
    private final KeyBinding openMapKey;
    private final MapKeyboard keyboard = new MapKeyboard();
    final GameBridge gameBridge;
    private final MapWorldService mapWorlds;
    private final TileService tiles;
    private final TileTextureManager textures;
    /** Plans the main viewport's draw; its stand-in memory must not mix with the embedded backdrop's. */
    private final FramePlanner<TileKey> framePlanner = new FramePlanner<>();
    /** Plans the split-screen embedded backdrop, whose temporary viewport never publishes a demand. */
    private final FramePlanner<TileKey> backdropPlanner = new FramePlanner<>();
    /**
     * The plan the most recent {@code drawTiles} pass drew from, read-only for the exposure
     * gametest. Written on the render thread after every {@link FramePlanner#plan} call; the
     * gametest drives only the non-split fullscreen path, so this single field covers both
     * planners.
     */
    private volatile FramePlanner.FramePlan<TileKey> lastPlanForTest;
    private final SplitMapBlur embeddedBlur = new SplitMapBlur();
    final DaylightModel daylightModel;
    final PredictionState predictionState;
    final PredictionTileService predictionTiles;
    final FullscreenMapViewState viewState;
    private final CustomMarkerService customMarkers;
    /** Guards the public API's map-opened event against the resize re-init of {@link #init()}. */
    private boolean openAnnounced;
    final LayerSelector layerSelector;
    final WaypointService waypointService;
    final AnnotationService annotationService;
    final WaypointRenderCatalog waypointRenderCatalog;
    final WaypointRenderCatalog archivedWaypointRenderCatalog;
    final ConfluxConfig config;
    final SharedWaypointClient sharedWaypoints;
    final CompanionSession companion;
    final ChunkLoadStateClient chunkLoadStates;
    private final EntityRadarScanner radarScanner;
    final ServerPlayerRadarState serverPlayerRadar;
    private final EntityIconManager radarIconManager;
    private final RadarViewRange radarViewRange;
    private final PlayerTrail playerTrail;
    final StructureMarkerService structureMarkers;
    private final PortalService portals;
    final UpdateCheckService updateCheck;
    final ClientGroundTeleportService groundTeleport;
    final ClientMultiworldService clientMultiworld;
    final FullscreenMapBrowseService mapBrowser;
    final UiResourceTheme uiTheme;
    private InitialFocus initialFocus;
    final WaypointHighlightState waypointHighlightState;

    /** Persistent camera: world point at viewport center, blocks-per-pixel zoom and reserved oblique state. */
    final MapCameraState camera = new MapCameraState();

    /** Recomputed every frame by {@link #drawWaypoints} - the marker nearest the cursor within {@link #HOVER_RADIUS_PX}, or none. */
    private final MapScreenshotOverlay screenshotOverlay = new MapScreenshotOverlay();
    private final MapPhotoMarkers mapPhotoMarkers = new MapPhotoMarkers();
    private final MapWaypointHover waypointHover = new MapWaypointHover();
    private final WaypointMapPhotoOverlay waypointPhotoOverlay = new WaypointMapPhotoOverlay();
    WaypointRenderEntry hoveredWaypoint;
    StructureIndex.Marker hoveredStructure;

    /** Cursor position at the last left-button press, so {@link #mouseReleased} can tell a click from a pan drag. */
    double leftPressX;
    double leftPressY;
    boolean mapPointerPress;
    /**
     * Right-button press arms a chunk-snapped region selection instead of opening the location
     * menu: dragging past {@link #CLICK_DRAG_TOLERANCE_PX} starts the rectangle from the anchor
     * block, releasing without dragging opens the menu (see {@link #mouseReleased}). The
     * committed {@link #regionSelection} stays highlighted until the next input on this screen.
     */
    private boolean regionSelectPress;
    private boolean regionSelectDragging;
    private boolean orbitDragActive;
    private boolean auto2dPausedMeshFeed;
    private double regionSelectPressX;
    private double regionSelectPressY;
    private int regionSelectAnchorX;
    private int regionSelectAnchorZ;
    private MapExportBounds regionSelection;
    final FullscreenMapToolPanel toolPanel = new FullscreenMapToolPanel();
    private final MapTargetSelectors selectors;
    final MapAnnotationController annotations;
    final MapLocationMenuController locationMenu;
    final MapExportSelectionController exportControls;
    final MapLoadStateOverlay loadStateOverlay;
    private final MapLoadedRangeOverlay loadedRange = new MapLoadedRangeOverlay();
    private final MapScreenHost screenHost = new Host();
    private final MapTargetAccess targetAccess = new TargetAccess();
    private MapIconButton coordinateJumpButton;
    private MapCoordinateJumpScreen coordinateJump;
    private final MapInfoLabels infoLabels;
    private final ObliqueTileService obliqueTiles;
    private final ObliqueShadowTexturePool obliqueShadowPool;
    private final ObliqueBackends obliqueBackend = new ObliqueBackends(new CpuObliqueBackend());
    private final ChunkMeshCache obliqueMeshCache = new ChunkMeshCache(
        defaultObliqueMeshCacheBudgetBytes()
    );

    private static long defaultObliqueMeshCacheBudgetBytes() {
        final long maxMem = Runtime.getRuntime().maxMemory();
        if (maxMem <= 0L || maxMem == Long.MAX_VALUE) {
            return 192L * 1024L * 1024L;
        }
        final long scaled = maxMem / 8L;
        return Math.max(64L * 1024L * 1024L, Math.min(384L * 1024L * 1024L, scaled));
    }
    private volatile ObliqueM2MeshFeed obliqueMeshFeed;
    private volatile long obliqueMeshSessionToken = Long.MIN_VALUE;
    private WorldIdentity obliqueMeshWorld;
    private volatile DimensionId obliqueMeshDimension;
    private volatile MapLayer obliqueMeshLayer;
    private boolean obliqueMeshTerrainDiff;
    private boolean obliqueMeshShowPrediction;
    private ChunkShell.QualityTier obliqueMeshQualityTier;
    private ConfluxConfig.MapQuality obliqueMeshMapQuality;
    private Object obliqueMeshViewSignature;
    private boolean obliqueMeshMutationSubscribed;
    private final WorldMutationListener obliqueMeshMutationListener = new WorldMutationListener() {
        private boolean matchesMeshTarget(final DimensionId dimension, final MapLayer.Type layerType) {
            final DimensionId activeDim = obliqueMeshDimension;
            final MapLayer activeLayer = obliqueMeshLayer;
            return activeDim != null && activeLayer != null
                && activeDim.equals(dimension)
                && activeLayer.type() == layerType;
        }

        @Override
        public void onChunksChanged(
            final long sessionToken,
            final DimensionId dimension,
            final MapLayer layer,
            final List<ChunkDelta> chunks
        ) {
            final ObliqueM2MeshFeed feed = obliqueMeshFeed;
            if (feed == null || !matchesMeshSession(sessionToken) || layer == null
                || !matchesMeshTarget(dimension, layer.type())) {
                return;
            }
            feed.invalidateChunks(dimension, layer.type(), chunks, false);
        }

        @Override
        public void onShellsChanged(
            final long sessionToken,
            final DimensionId dimension,
            final MapLayer layer,
            final List<ChunkDelta> chunks
        ) {
            final ObliqueM2MeshFeed feed = obliqueMeshFeed;
            if (feed == null || !matchesMeshSession(sessionToken) || layer == null
                || !matchesMeshTarget(dimension, layer.type())) {
                return;
            }
            feed.invalidateChunks(dimension, layer.type(), chunks, true);
        }

        @Override
        public void onRegionsLoaded(
            final long sessionToken,
            final DimensionId dimension,
            final MapLayer layer,
            final List<RegionCoord> regions
        ) {
            final ObliqueM2MeshFeed feed = obliqueMeshFeed;
            if (feed == null || !matchesMeshSession(sessionToken) || layer == null || regions == null
                || !matchesMeshTarget(dimension, layer.type())) {
                return;
            }
            for (int i = 0; i < regions.size(); i++) {
                final RegionCoord r = regions.get(i);
                feed.invalidateRegionWithBorder(
                    dimension, layer.type(), r.regionX(), r.regionZ(), false
                );
            }
        }

        @Override
        public void onRegionShellsHydrated(
            final long sessionToken,
            final DimensionId dimension,
            final MapLayer.Type layerType,
            final int regionX,
            final int regionZ
        ) {
            final ObliqueM2MeshFeed feed = obliqueMeshFeed;
            if (feed == null || !matchesMeshSession(sessionToken) || layerType == null
                || !matchesMeshTarget(dimension, layerType)) {
                return;
            }
            feed.invalidateRegionWithBorder(dimension, layerType, regionX, regionZ, true);
        }

        @Override
        public void onRegionEvicted(
            final long sessionToken,
            final DimensionId dimension,
            final MapLayer.Type layerType,
            final int regionX,
            final int regionZ
        ) {
            final ObliqueM2MeshFeed feed = obliqueMeshFeed;
            if (feed == null || !matchesMeshSession(sessionToken) || layerType == null
                || !matchesMeshTarget(dimension, layerType)) {
                return;
            }
            feed.invalidateRegionWithBorder(dimension, layerType, regionX, regionZ, false);
        }
    };
    /** The compass, placed by {@link #rebuildWaypointControls}; null while a timeline owns the toolbar. */
    private MapCompassLayout compass;
    /**
     * Where the compass is drawn this frame: laid out for the way the map is turned now, and shifted
     * left while expanded tool buttons pass over its place.
     */
    private MapCompassLayout compassFrame;
    private MapTimeline timeline;
    private boolean openingChildScreen;
    private boolean mapViewReleased;
    private SharedWaypointAvailability sharedAvailability;
    private MapIconButton viewGroupButton;
    private MapIconButton waypointGroupButton;
    private MapIconButton drawingGroupButton;
    private MapIconButton actionsGroupButton;
    private MapIconButton localVisibilityButton;
    private MapIconButton structureVisibilityButton;
    private MapIconButton screenshotVisibilityButton;
    private MapIconButton netherPortalVisibilityButton;
    private MapIconButton endGatewayVisibilityButton;
    private MapIconButton sharedVisibilityButton;
    private MapIconButton manageWaypointsButton;
    private MapIconButton structureSearchButton;
    private MapIconButton displayModeButton;
    private MapIconButton mapExportButton;
    private MapIconButton mapImportButton;
    MapIconButton clientWorldButton;
    private int waypointControlsBottom;
    ServerPlayerRadarState.PlayerView hoveredRadarPlayer;
    final Map<ButtonWidget, String> annotationTooltips = new LinkedHashMap<>();
    AnnotationToolbarBounds annotationToolbarBounds;
    AnnotationToolbarBounds annotationColorMenuBounds;
    private FullscreenDisplayMode controlsDisplayMode;
    private boolean controlsLoadStateAvailable;
    private boolean controlsLoadStateModeAvailable;
    private boolean controlsTimingsAvailable;
    private final MapTimingOverlay timingOverlay;
    private boolean controlsBiomeAvailable;
    private boolean controlsGpuFallback;
    /** Buttons of the currently expanded tool group with their settle slots, where each rebuild creates them. */
    private final List<FullscreenMapToolPanel.FlyingButton> expansionButtons = new ArrayList<>();
    /** True once the expansion flight has displaced buttons and the settle restore still pends. */
    private boolean expansionFlightApplied;
    /** Exclusive with every {@link AnnotationTool}: while on, left-click places measure points instead of drawing. */

    public FullscreenMapScreen(final KeyBinding openMapKey) {
        this(openMapKey, null);
    }

    private FullscreenMapScreen(final KeyBinding openMapKey, final InitialFocus initialFocus) {
        super(Texts.translatable("confluxmap.screen.map.title"));
        this.openMapKey = openMapKey;
        this.initialFocus = initialFocus;
        final ConfluxMapClient app = ConfluxMapClient.get();
        this.gameBridge = app.gameBridge();
        this.mapWorlds = app.mapWorlds();
        this.tiles = app.tileService();
        this.textures = app.tileTextureManager();
        this.daylightModel = app.daylightModel();
        this.predictionState = app.predictionState();
        this.predictionTiles = app.predictionTileService();
        this.viewState = app.fullscreenMapViewState();
        this.layerSelector = app.layerSelector();
        this.waypointService = app.waypointService();
        this.annotationService = app.annotationService();
        this.waypointRenderCatalog = app.waypointRenderCatalog();
        this.config = app.config();
        this.obliqueMeshTerrainDiff = config.obliqueTerrainDiff;
        this.obliqueMeshShowPrediction = config.obliqueShowPrediction;
        this.obliqueMeshQualityTier = config.obliqueQualityTier;
        this.obliqueMeshMapQuality = config.mapQuality;
        this.sharedWaypoints = app.sharedWaypoints();
        this.companion = app.companionSession();
        this.chunkLoadStates = app.chunkLoadStateClient();
        this.timingOverlay = new MapTimingOverlay(this, app.chunkTimingClient());
        this.radarScanner = app.radarScanner();
        this.serverPlayerRadar = app.serverPlayerRadar();
        this.radarIconManager = app.entityIconManager();
        this.radarViewRange = app.radarViewRange();
        this.playerTrail = app.playerTrail();
        this.structureMarkers = app.structureMarkerService();
        this.portals = app.portalService();
        this.updateCheck = app.updateCheck();
        this.groundTeleport = app.groundTeleportService();
        this.clientMultiworld = app.clientMultiworldService();
        this.mapBrowser = app.fullscreenMapBrowseService();
        this.uiTheme = app.uiResourceTheme();
        this.customMarkers = app.customMarkers();
        this.mapBrowser.clear();
        this.archivedWaypointRenderCatalog = new WaypointRenderCatalog(
            mapBrowser.waypoints(), List::of, config
        );
        this.waypointHighlightState = app.waypointHighlightState();

        this.selectors = new MapTargetSelectors(this);
        this.annotations = new MapAnnotationController(this, app.measureState());
        this.locationMenu = new MapLocationMenuController(this);
        this.exportControls = new MapExportSelectionController(screenHost);
        this.loadStateOverlay = new MapLoadStateOverlay();
        this.infoLabels = new MapInfoLabels(this);
        this.obliqueTiles = app.obliqueTileService();
        this.obliqueShadowPool = app.obliqueShadowTexturePool();

        final DimensionId dimension = gameBridge.session().dimension();
        final Optional<PlayerView> player = gameBridge.viewpoint();
        final FullscreenMapViewState.View initialView = viewState.viewForOpening(
            dimension,
            player.isPresent() ? player.get().x() : 0.0,
            player.isPresent() ? player.get().z() : 0.0,
            DEFAULT_SCALE
        );
        camera.setCenter(initialView.centerX(), initialView.centerZ());
        camera.setScale(config.clampFullscreenMapScale(initialView.scale()));
        camera.setObliqueMode(viewState.obliqueMode());
        camera.setObliqueYaw(viewState.obliqueYaw());
        camera.setFull3dAuto2dEnabled(config.obliqueFull3dAuto2d);
        camera.setFull3dAuto2dThreshold(config.obliqueFull3dAuto2dThreshold);
        camera.setFull3dRememberOrbit(config.obliqueFull3dRememberOrbit);
        camera.setFull3dMode(config.obliqueFull3dMode);
        if (config.obliqueFull3dMode && config.obliqueFull3dRememberOrbit && viewState.hasSavedOrbit()) {
            camera.setOrbitAngles(viewState.orbitYawDeg(), viewState.orbitPitchDeg());
        }
        camera.setObliqueCenterY(
            player.isPresent() ? player.get().y() : MapCameraState.DEFAULT_OBLIQUE_CENTER_Y
        );
    }

    /** True when the fullscreen map is currently rendering and interacting in 2.5D. */
    boolean isObliqueMode() {
        return obliqueTiles != null
            && camera.obliqueMode()
            && timeline == null
            && !mapBrowser.browsing()
            && !biomeMode();
    }

    /** True when the live fullscreen pass is actively in Full 3D GPU free-orbit mode. */
    boolean isFull3dActive() {
        return isObliqueMode()
            && camera.full3dMode()
            && !obliqueBackend.isGpuDisabled()
            && !camera.isAuto2dSettled();
    }

    /**
     * Synchronizes background 2.5D shell capture with the active fullscreen map view.
     * Intentionally NOT cleared in {@link #releaseMapView()} so closing the world map from 2.5D
     * keeps live 2.5D shell capture running until the user re-opens the world map and switches
     * to another view mode.
     */
    private void syncObliqueCaptureState() {
        ConfluxMapClient.get().setObliqueCaptureActive(isObliqueMode());
    }

    /** True when the live fullscreen pass can render 2.5D or 3D; snapshots and timelines are flat. */
    private boolean obliqueModeAvailable() {
        return obliqueTiles != null && !mapBrowser.browsing() && timeline == null;
    }

    /** The view mode currently shown by the map; biome and snapshot presentations count as 2D. */
    FullscreenViewMode currentViewMode() {
        if (!isObliqueMode()) {
            return FullscreenViewMode.TWO_D;
        }
        return FullscreenViewMode.of(true, camera.full3dMode() && !obliqueBackend.isGpuDisabled());
    }

    /**
     * Selects a view mode from the View toolbar and persists the Full 3D preference in config.
     * Clicking the active 2.5D or 3D button toggles back to 2D through {@link #toggleViewMode}.
     */
    void setViewMode(final FullscreenViewMode mode) {
        if (mode == null
            || !mode.available(obliqueModeAvailable(), obliqueBackend.isGpuDisabled())) {
            return;
        }
        if (!mode.oblique()) {
            final boolean wasFull3d = camera.full3dMode();
            camera.setFull3dMode(false);
            orbitDragActive = false;
            if (wasFull3d) {
                viewState.rememberObliqueYaw(camera.obliqueYaw());
            }
            if (camera.obliqueMode()) {
                setObliqueMode(false);
            } else {
                viewState.rememberObliqueMode(false);
                rebuildWaypointControls();
            }
            return;
        }
        final boolean full3d = mode.full3d();
        if (config.obliqueFull3dMode != full3d) {
            config.obliqueFull3dMode = full3d;
            ConfluxMapClient.get().configIo().save(config);
        }
        final boolean leavingFull3d = camera.full3dMode() && !full3d;
        setObliqueMode(true);
        if (leavingFull3d) {
            orbitDragActive = false;
            viewState.rememberObliqueYaw(camera.obliqueYaw());
            closeObliqueRuntime();
        }
    }

    private void toggleViewMode(final FullscreenViewMode target) {
        setViewMode(FullscreenViewMode.afterToggle(currentViewMode(), target));
    }

    void setObliqueMode(final boolean enabled) {
        if (enabled && obliqueTiles == null) {
            return;
        }
        if (enabled && biomeMode()) {
            setDisplayMode(FullscreenDisplayMode.TERRAIN);
        }
        camera.setObliqueMode(enabled);
        viewState.rememberObliqueMode(enabled);
        if (enabled) {
            camera.setFull3dAuto2dEnabled(config.obliqueFull3dAuto2d);
            camera.setFull3dAuto2dThreshold(config.obliqueFull3dAuto2dThreshold);
            camera.setFull3dRememberOrbit(config.obliqueFull3dRememberOrbit);
            camera.setFull3dMode(config.obliqueFull3dMode);
            if (config.obliqueFull3dMode && !config.obliqueFull3dRememberOrbit) {
                camera.resetOrbitToDefault();
            }
            camera.setObliqueCenterY(sampleCenterGroundY());
            tiles.clearViewport();
            predictionTiles.clearViewport();
            ConfluxMapClient.get().mapSyncClient().clearViewport();
            obliqueBackend.resetPlanners();
        } else {
            orbitDragActive = false;
            regionSelectDragging = false;
            regionSelectPress = false;
            if (obliqueTiles != null) {
                obliqueTiles.clearViewport();
            }
            closeObliqueRuntime();
        }
        // The view toggle shows the new state.
        rebuildWaypointControls();
    }

    /** Syncs camera Full 3D free-orbit state with config (e.g. after returning from ConfigScreen). */
    private void syncFull3dModeFromConfig() {
        camera.setFull3dAuto2dEnabled(config.obliqueFull3dAuto2d);
        camera.setFull3dAuto2dThreshold(config.obliqueFull3dAuto2dThreshold);
        camera.setFull3dRememberOrbit(config.obliqueFull3dRememberOrbit);
        if (!config.obliqueFull3dRememberOrbit) {
            viewState.clearSavedOrbit();
        }
        final boolean enabled = config.obliqueFull3dMode;
        if (camera.full3dMode() == enabled) {
            return;
        }
        camera.setFull3dMode(enabled);
        if (!enabled) {
            viewState.rememberObliqueYaw(camera.obliqueYaw());
            closeObliqueRuntime();
        } else {
            obliqueBackend.resetPlanners();
        }
        orbitDragActive = false;
        regionSelectDragging = false;
        regionSelectPress = false;
    }

    /**
     * Session-scoped mesh feed for the live 3D viewport; recreated when the viewed world,
     * dimension, or layer changes and cleared with the screen session.
     */
    private boolean matchesMeshSession(final long sessionToken) {
        final long active = obliqueMeshSessionToken;
        return active == Long.MIN_VALUE || sessionToken == active;
    }

    private ObliqueMeshFeed obliqueMeshFeedFor(final MapFrameContext frame) {
        if (frame.freeOrbit() == null || obliqueTiles == null) {
            return null;
        }
        final SessionGuard.Session session = frame.viewSession();
        final MapLayer layer = frame.viewLayer();
        final Object viewSignature = obliqueTiles.viewConfigurationSignature(
            session.dimension(), layer
        );
        final boolean optionsChanged = obliqueMeshTerrainDiff != config.obliqueTerrainDiff
            || obliqueMeshShowPrediction != config.obliqueShowPrediction
            || obliqueMeshQualityTier != config.obliqueQualityTier
            || obliqueMeshMapQuality != config.mapQuality
            || !java.util.Objects.equals(obliqueMeshViewSignature, viewSignature);
        if (obliqueMeshFeed != null
            && !optionsChanged
            && session.token() == obliqueMeshSessionToken
            && session.world().equals(obliqueMeshWorld)
            && session.dimension().equals(obliqueMeshDimension)
            && layer.equals(obliqueMeshLayer)) {
            return obliqueMeshFeed;
        }
        resetObliqueMeshFeed();
        obliqueMeshTerrainDiff = config.obliqueTerrainDiff;
        obliqueMeshShowPrediction = config.obliqueShowPrediction;
        obliqueMeshQualityTier = config.obliqueQualityTier;
        obliqueMeshMapQuality = config.mapQuality;
        obliqueMeshViewSignature = viewSignature;
        if (optionsChanged) {
            obliqueBackend.resetPlanners();
        }
        final ObliqueColumnSource view;
        try {
            view = obliqueTiles.createColumnView(new ObliqueTileKey(
                session.world(), session.dimension(), layer,
                camera.obliqueYaw(), 0, 0, 0
            ));
        } catch (final Throwable error) {
            if (error instanceof VirtualMachineError vmError) {
                throw vmError;
            }
            return null;
        }
        if (view == null) {
            return null;
        }
        final var app = ConfluxMapClient.get();
        final var executors = app != null ? app.executors() : null;
        final ObliqueM2MeshFeed created;
        if (executors != null) {
            created = new ObliqueM2MeshFeed(
                view, obliqueMeshCache, 0, executors.obliqueMesh(), executors.obliqueMeshThreads()
            );
        } else {
            created = new ObliqueM2MeshFeed(view, obliqueMeshCache, 16);
        }
        obliqueMeshSessionToken = session.token();
        obliqueMeshWorld = session.world();
        obliqueMeshDimension = session.dimension();
        obliqueMeshLayer = layer;
        obliqueMeshFeed = created;
        final WorldMutationBus bus = app != null ? app.worldMutationBus() : null;
        if (bus != null && !obliqueMeshMutationSubscribed) {
            bus.subscribe(obliqueMeshMutationListener);
            obliqueMeshMutationSubscribed = true;
        }
        return created;
    }

    /** Drops cached chunk meshes and the per-view feed snapshot; safe to call repeatedly. */
    private void resetObliqueMeshFeed() {
        if (obliqueMeshMutationSubscribed) {
            obliqueMeshMutationSubscribed = false;
            try {
                final var app = ConfluxMapClient.get();
                final WorldMutationBus bus = app != null ? app.worldMutationBus() : null;
                if (bus != null) {
                    bus.unsubscribe(obliqueMeshMutationListener);
                }
            } catch (final Throwable ignored) {
            }
        }
        final ObliqueM2MeshFeed existing = obliqueMeshFeed;
        obliqueMeshFeed = null;
        obliqueMeshSessionToken = Long.MIN_VALUE;
        if (existing != null) {
            try {
                existing.clear();
            } catch (final Throwable ignored) {
            }
        }
        obliqueMeshWorld = null;
        obliqueMeshDimension = null;
        obliqueMeshLayer = null;
        obliqueMeshViewSignature = null;
        try {
            obliqueMeshCache.clear();
        } catch (final Throwable ignored) {
        }
    }

    /** Releases the GPU-capable router and CPU fallback state on final screen teardown. */
    private void closeObliqueRuntime() {
        try {
            obliqueBackend.close();
        } catch (final Throwable ignored) {
        }
        try {
            resetObliqueMeshFeed();
        } catch (final Throwable ignored) {
        }
    }

    /** The compass's yaw: the flat map is always north-up, whatever the 2.5D/3D view is turned to. */
    private CardinalYaw compassYaw() {
        if (!isObliqueMode() || camera.isAuto2dSettled()) {
            return CardinalYaw.NORTH;
        }
        return isFull3dActive()
            ? MapCameraState.nearestCardinalYaw(camera.effectiveOrbitYawDeg())
            : (camera.full3dMode() ? camera.persistedObliqueYaw() : camera.obliqueYaw());
    }

    void rotateObliqueYaw(final boolean clockwise) {
        setObliqueYaw(clockwise ? camera.obliqueYaw().rotateCW() : camera.obliqueYaw().rotateCCW());
    }

    void setObliqueYaw(final CardinalYaw yaw) {
        final CardinalYaw next = yaw == null ? CardinalYaw.NORTH : yaw;
        if (camera.obliqueYaw() != next) {
            camera.setObliqueYaw(next);
            viewState.rememberObliqueYaw(next);
            obliqueBackend.resetPlanners();
        }
    }

    void rotateOrbitYaw(final boolean clockwise) {
        camera.rotateOrbitYawByDegrees(clockwise ? 90.0 : -90.0);
    }

    void resetOrbitYawNorth() {
        camera.resetOrbitYawNorth();
    }

    MapProjection projection() {
        return camera.projection(
            isObliqueMode(), camera.centerX(), camera.centerZ(), width, height
        );
    }

    /** True for Lite 2.5D and Full 3D free-orbit projections whose overlays drape terrain height. */
    static boolean isDrapedProjection(final MapProjection projection) {
        return projection.isOblique() || projection.isFreeOrbit3d();
    }

    /**
     * Conservative screen-space bounding box of a world rectangle projected at {@code y},
     * projecting all four corners so rotated free-orbit views stay enclosed.
     */
    static float[] projectWorldRectBoundsAtY(
        final MapProjection projection,
        final double minX,
        final double minZ,
        final double maxX,
        final double maxZ,
        final double y
    ) {
        final MapProjection.ScreenPoint a = projection.project(minX, y, minZ);
        final MapProjection.ScreenPoint b = projection.project(maxX, y, minZ);
        final MapProjection.ScreenPoint c = projection.project(maxX, y, maxZ);
        final MapProjection.ScreenPoint d = projection.project(minX, y, maxZ);
        return new float[] {
            Math.min(Math.min(a.x(), b.x()), Math.min(c.x(), d.x())),
            Math.min(Math.min(a.y(), b.y()), Math.min(c.y(), d.y())),
            Math.max(Math.max(a.x(), b.x()), Math.max(c.x(), d.x())),
            Math.max(Math.max(a.y(), b.y()), Math.max(c.y(), d.y()))
        };
    }

    /** Terrain surface + 1 for overlay draping, or the oblique reference height when unknown. */
    double groundYOrRef(final double worldX, final double worldZ) {
        final int bx = (int) Math.floor(worldX);
        final int bz = (int) Math.floor(worldZ);
        final MapWorld mapWorld = viewMapWorlds().current();
        if (mapWorld != null) {
            final ColumnStore.SurfaceLookup layerGround = mapWorld.store(viewLayer()).surfaceAt(bx, bz);
            if (layerGround.known() && layerGround.surfaceY().isPresent()) {
                return layerGround.surfaceY().getAsInt() + 1.0;
            }
        }
        final ColumnStore.SurfaceLookup captured = capturedGroundAt(bx, bz);
        if (captured.known() && captured.surfaceY().isPresent()) {
            return captured.surfaceY().getAsInt() + 1.0;
        }
        return camera.obliqueCenterY();
    }

    private double sampleCenterGroundY() {
        final int bx = (int) Math.floor(camera.centerX());
        final int bz = (int) Math.floor(camera.centerZ());
        final MapLayer layer = viewLayer();
        final MapWorld mapWorld = viewMapWorlds().current();
        if (mapWorld != null) {
            final ColumnStore.SurfaceLookup layerGround = mapWorld.store(layer).surfaceAt(bx, bz);
            if (layerGround.known() && layerGround.surfaceY().isPresent()) {
                return layerGround.surfaceY().getAsInt();
            }
        }
        final ColumnStore.SurfaceLookup captured = capturedGroundAt(bx, bz);
        if (captured.known() && captured.surfaceY().isPresent()) {
            return captured.surfaceY().getAsInt();
        }
        if (layer.equals(MapLayer.NETHER_CEILING)) {
            return 128.0;
        }
        final Optional<PlayerView> viewpoint = viewingLiveSession() ? gameBridge.viewpoint() : Optional.empty();
        return viewpoint.isPresent() ? viewpoint.get().y() : MapCameraState.DEFAULT_OBLIQUE_CENTER_Y;
    }

    ObliqueProjection.PickHit cursorPickHit(final int mouseX, final int mouseY) {
        final FreeOrbitProjection fullOrbit = isFull3dActive()
            ? camera.buildFreeOrbitProjection(width, height)
            : null;
        return cursorPickHit(mouseX, mouseY, fullOrbit);
    }

    private ObliqueProjection.PickHit cursorPickHit(
        final int mouseX,
        final int mouseY,
        final FreeOrbitProjection fullOrbit
    ) {
        if (!isObliqueMode()) {
            return null;
        }
        if (camera.hasCachedPick(mouseX, mouseY)) {
            return camera.cachedPick();
        }
        if (obliqueTiles == null) {
            return null;
        }
        final ObliqueProjection.PickHit hit;
        if (fullOrbit != null) {
            final ObliqueColumnSource columnSource = fullOrbitPickColumnSource();
            if (columnSource == null) {
                return null;
            }
            final int minY = Math.min(FULL3D_TERRAIN_MIN_Y, columnSource.globalMinY());
            final int maxY = Math.max(FULL3D_TERRAIN_MAX_Y, columnSource.globalMaxY());
            final FreeOrbitProjection.PickHit orbitHit = fullOrbit.pickBlock(
                mouseX, mouseY, columnSource, minY, maxY
            );
            hit = orbitHit == null ? null : new ObliqueProjection.PickHit(
                orbitHit.blockX(), orbitHit.blockY(), orbitHit.blockZ(),
                orbitHit.nodeIndex(), orbitHit.shape(),
                orbitHit.hitX(), orbitHit.hitY(), orbitHit.hitZ(), orbitHit.hitQuad()
            );
        } else {
            final MapProjection proj = projection();
            final double u = proj.screenToObliqueU(mouseX);
            final double v = proj.screenToObliqueV(mouseY);
            hit = obliqueTiles.pickBlock(viewLayer(), camera.obliqueYaw(), u, v);
        }
        camera.rememberPick(mouseX, mouseY, hit);
        return hit;
    }

    /**
     * Render-thread-safe cache-only column view for 3D cursor ray picking: reads live shells,
     * loaded columns, and already-cached predicted tiles directly with zero copying and zero
     * synchronous disk IO or native cubiomes blocking.
     */
    private ObliqueColumnSource fullOrbitPickColumnSource() {
        if (obliqueTiles == null) {
            return null;
        }
        final SessionGuard.Session session = viewSession();
        try {
            return obliqueTiles.createCacheOnlyColumnView(new ObliqueTileKey(
                session.world(), session.dimension(), viewLayer(),
                camera.obliqueYaw(), 0, 0, 0
            ));
        } catch (final Throwable error) {
            return null;
        }
    }

    MapProjection.WorldPoint screenToWorld(final double screenX, final double screenY) {
        if (isObliqueMode()) {
            final ObliqueProjection.PickHit hit = cursorPickHit(
                (int) Math.floor(screenX), (int) Math.floor(screenY)
            );
            if (hit != null) {
                return new MapProjection.WorldPoint(hit.hitX(), hit.hitZ());
            }
            return projection().screenToWorldAtReferenceY(screenX, screenY);
        }
        return projection().screenToWorldAtReferenceY(screenX, screenY);
    }

    @Override
    protected float revealStartScale() {
        // The fullscreen map fills the window, so it needs a deeper dip than dialogs
        // for the settle-in to read at all.
        return 0.96f;
    }

    //#if MC>=260100
    //$$ @Override
    //$$ protected void renderVanillaBackground(
    //$$     final GuiGraphicsExtractor context,
    //$$     final int mouseX,
    //$$     final int mouseY,
    //$$     final float tickDelta
    //$$ ) {
    //$$     // The map fills the window with its own reveal-faded background; the vanilla dim
    //$$     // would sit under it and resurface once the fade starts.
    //$$ }
    //#elseif MC>=12002
    //$$ @Override
    //$$ protected void renderVanillaBackground(
    //$$     final DrawContext context,
    //$$     final int mouseX,
    //$$     final int mouseY,
    //$$     final float tickDelta
    //$$ ) {
    //$$     // Same as above; this era extracts the dim before the render pass.
    //$$ }
    //#endif

    static FullscreenMapScreen focusedOnWaypoint(
        final DimensionId dimension,
        final double x,
        final double z
    ) {
        return new FullscreenMapScreen(null, new InitialFocus(dimension, x, z));
    }

    @Override
    protected void init() {
        mapViewReleased = false;
        orbitDragActive = false;
        syncFull3dModeFromConfig();
        camera.setScale(config.clampFullscreenMapScale(camera.scale()));
        if (applyServerRestriction()) {
            return;
        }
        MapChildLifecycle.mapShown(this, this::releaseFromExternalClose);
        locationMenu.reset();
        // init() reruns on resize; announce the open event exactly once per screen life.
        if (!openAnnounced) {
            openAnnounced = true;
            final ConfluxMapApiImpl api = ConfluxMapClient.get().api();
            if (api != null) {
                api.fireFullscreenMapOpened(gameBridge.session().dimension());
            }
        }
        final InitialFocus requestedFocus = initialFocus;
        if (requestedFocus != null) {
            initialFocus = null;
            selectViewTarget(new FullscreenMapBrowseService.Target(
                gameBridge.session().world(), requestedFocus.dimension()
            ));
            camera.setCenter(requestedFocus.x(), requestedFocus.z());
            camera.setScale(config.clampFullscreenMapScale(Math.min(camera.scale(), DEFAULT_SCALE)));
        }
        if (exportControls.selecting()) {
            syncObliqueCaptureState();
            exportControls.rebuildExportSelectionControls();
            return;
        }
        rebuildWaypointControls();
    }


    void rebuildWaypointControls() {
        syncObliqueCaptureState();
        clearMapWidgets();
        expansionButtons.clear();
        sharedAvailability = viewSharedAvailability();
        localVisibilityButton = null;
        structureVisibilityButton = null;
        screenshotVisibilityButton = null;
        netherPortalVisibilityButton = null;
        endGatewayVisibilityButton = null;
        sharedVisibilityButton = null;
        manageWaypointsButton = null;
        locationMenu.clearButtons();
        structureSearchButton = null;
        annotations.clearControls();
        displayModeButton = null;
        compass = null;
        compassFrame = null;
        mapExportButton = null;
        clientWorldButton = null;
        selectors.clearButtons();
        controlsDisplayMode = null;
        viewGroupButton = null;
        waypointGroupButton = null;
        drawingGroupButton = null;
        actionsGroupButton = null;

        if (displayMode() == FullscreenDisplayMode.TERRAIN) {
            selectors.addTargetSelectors();
        } else {
            selectors.closeDropdown();
        }

        if (timeline != null) {
            setFocused(null);
            timeline.addControls();
            return;
        }

        final int x = width - MARGIN - CONTROL_SIZE;
        final int top = MARGIN + this.textRenderer.fontHeight + 5;
        int y = top;
        final int step = CONTROL_SIZE + CONTROL_GAP;
        compass = compassBeside(width, width, top, compassYaw(), MapCompass.letterWidth(font()));
        compassFrame = compass;
        addCoordinateJumpButton(x, y);
        y += step;
        final int groupTop = y;
        viewGroupButton = addToolGroupButton(
            x, y, VIEW_GROUP_ICON, "confluxmap.map.tools.view", FullscreenMapToolPanel.Group.VIEW
        );
        y += CONTROL_SIZE + CONTROL_GAP;
        waypointGroupButton = addToolGroupButton(
            x, y, WAYPOINT_GROUP_ICON, "confluxmap.map.tools.waypoints",
            FullscreenMapToolPanel.Group.WAYPOINTS
        );
        y += CONTROL_SIZE + CONTROL_GAP;
        drawingGroupButton = addToolGroupButton(
            x, y, ANNOTATION_DRAWING_ICON, "confluxmap.map.tools.drawing",
            FullscreenMapToolPanel.Group.DRAWING
        );
        drawingGroupButton.active = viewAnnotationStore() != null;
        y += CONTROL_SIZE + CONTROL_GAP;
        actionsGroupButton = addToolGroupButton(
            x, y, ACTIONS_GROUP_ICON, "confluxmap.map.tools.actions",
            FullscreenMapToolPanel.Group.ACTIONS
        );
        y += CONTROL_SIZE + CONTROL_GAP;
        final MapIconButton settingsButton = addDrawableChild(new MapIconButton(
            x,
            y,
            MAP_SETTINGS_ICON,
            Texts.translatable("confluxmap.screen.config.title"),
            ignored -> openChildScreen(new ConfigScreen(this))
        ));
        annotationTooltips.put(settingsButton, "confluxmap.screen.config.title");
        waypointControlsBottom = y + CONTROL_SIZE;
        controlsDisplayMode = displayMode();
        controlsLoadStateAvailable = chunkLoadStates.available();
        controlsLoadStateModeAvailable = displayModeAvailable(FullscreenDisplayMode.CHUNK_LOAD_STATE);
        controlsTimingsAvailable = timingOverlay.available();
        controlsBiomeAvailable = displayModeAvailable(FullscreenDisplayMode.BIOME);
        controlsGpuFallback = obliqueBackend.isGpuDisabled();

        final FullscreenMapToolPanel.Group openGroup = toolPanel.openGroup();
        if (openGroup != null) {
            switch (openGroup) {
                case VIEW -> rebuildViewControls(groupTop);
                case WAYPOINTS -> rebuildWaypointGroupControls(groupTop + CONTROL_SIZE + CONTROL_GAP);
                case DRAWING -> annotations.rebuildAnnotationControls(groupTop + (CONTROL_SIZE + CONTROL_GAP) * 2);
                case ACTIONS -> rebuildActionControls(groupTop + (CONTROL_SIZE + CONTROL_GAP) * 3);
                default -> throw new IllegalStateException("Unhandled tool group: " + openGroup);
            }
        }
        loadStateOverlay.addLoadStateDetailControl(screenHost);
        if (locationMenu.isOpen()) {
            locationMenu.addLocationMenuButtons();
        }
        final FullscreenMapToolPanel.RetiringFlight retiring = toolPanel.retiring();
        if (retiring != null) {
            // The rebuild dropped the fly-back's widgets; putting them back keeps the
            // collapse rendering until it lands, and applyToolGroupFlight dismisses them then.
            for (final FullscreenMapToolPanel.FlyingButton flying : retiring.buttons()) {
                addWidget(flying.button());
            }
        }
    }


    private void addCoordinateJumpButton(final int x, final int y) {
        final String jumpKey = "confluxmap.map.coordinate_jump";
        coordinateJumpButton = addDrawableChild(new MapIconButton(
            x, y, MAP_COORDINATE_JUMP_ICON, Texts.translatable(jumpKey),
            button -> openCoordinateJump()
        ));
        setHoverTooltip(coordinateJumpButton, jumpKey);
    }

    private void toggleLoadedRange() {
        config.fullscreenLoadedRangeVisible = !config.fullscreenLoadedRangeVisible;
        ConfluxMapClient.get().configIo().save(config);
        loadedRange.clear();
        rebuildWaypointControls();
    }

    private void toggleChunkGrid() {
        config.fullmapChunkGrid = !config.fullmapChunkGrid;
        ConfluxMapClient.get().configIo().save(config);
        rebuildWaypointControls();
    }

    private void openCoordinateJump() {
        coordinateJump = new MapCoordinateJumpScreen(this);
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), coordinateJump);
    }

    /** The live map behind a form that floats over it, such as the coordinate jump or the rectangle size form. */
    void renderMapBackdrop(final GuiDraw draw, final int width, final int height, final float tickDelta) {
        renderContents(draw, -1, -1, tickDelta, frameForViewport(width, height));
    }

    void coordinateJumpRemoved(final MapCoordinateJumpScreen dialog, final boolean returnedToMap) {
        if (coordinateJump != dialog) {
            return;
        }
        coordinateJump = null;
        if (!returnedToMap) {
            releaseMapView();
            detachMapScreen();
        }
    }

    void jumpToCoordinates(final int blockX, final int blockZ) {
        camera.setCenter(blockX + 0.5, blockZ + 0.5);
        if (isObliqueMode()) {
            camera.setObliqueCenterY(sampleCenterGroundY());
        }
        waypointHover.clear();
    }

    private MapIconButton addToolGroupButton(
        final int x,
        final int y,
        final Identifier icon,
        final String tooltipKey,
        final FullscreenMapToolPanel.Group group
    ) {
        final MapIconButton button = addDrawableChild(new MapIconButton(
            x, y, icon, Texts.translatable(tooltipKey), ignored -> toggleToolGroup(group)
        ));
        button.setSelected(toolPanel.isOpen(group));
        annotationTooltips.put(button, tooltipKey);
        return button;
    }

    private void toggleToolGroup(final FullscreenMapToolPanel.Group group) {
        final boolean leavingDrawing = toolPanel.isOpen(FullscreenMapToolPanel.Group.DRAWING);
        retireExpandedGroupButtons();
        toolPanel.toggle(group);
        annotations.closeColorMenu();
        if (leavingDrawing && !toolPanel.isOpen(FullscreenMapToolPanel.Group.DRAWING)) {
            annotations.selectAnnotationTool(AnnotationTool.SELECT);
            return;
        }
        rebuildWaypointControls();
    }

    /**
     * Hands the expanded group's buttons to a fly-back instead of letting the rebuild
     * remove them outright. The capture only preps state: the rebuild that follows drops
     * the widgets, re-adds the retiring ones, and per-frame flight lives in
     * {@link #applyToolGroupFlight}. With transitions off every collapse stays instant.
     */
    private void retireExpandedGroupButtons() {
        if (!config.uiTransitionsEnabled || expansionButtons.isEmpty()) {
            return;
        }
        final MapIconButton originButton = expandedGroupButton();
        if (originButton == null) {
            return;
        }
        toolPanel.beginRetire(
            List.copyOf(expansionButtons),
            Widgets.x(originButton),
            Widgets.y(originButton),
            toolPanel.revealProgress(),
            UiMotion.durationSeconds(config.uiTransitionSpeed)
        );
    }

    /**
     * The expanded group's own button, where its children fly out from and back to. The
     * drawing grid flies from its group button too; its layout lives in the annotation
     * controller.
     */
    private MapIconButton expandedGroupButton() {
        final FullscreenMapToolPanel.Group group = toolPanel.openGroup();
        if (group == FullscreenMapToolPanel.Group.VIEW) {
            return viewGroupButton;
        }
        if (group == FullscreenMapToolPanel.Group.WAYPOINTS) {
            return waypointGroupButton;
        }
        if (group == FullscreenMapToolPanel.Group.DRAWING) {
            return drawingGroupButton;
        }
        if (group == FullscreenMapToolPanel.Group.ACTIONS) {
            return actionsGroupButton;
        }
        return null;
    }

    /**
     * Drives the expanded tool group's staggered fly-out and fly-back. Each button fades
     * through its own widget alpha — which reaches both the vanilla button texture and the
     * icon contents — while its position runs from its group button's slot with a slight
     * overshoot, so the buttons read as leaving and entering that button. Retiring buttons
     * keep rendering until their fly-back lands and are dismissed only then.
     */
    private void applyToolGroupFlight() {
        final boolean transitionsEnabled = config.uiTransitionsEnabled;
        final float durationSeconds = UiMotion.durationSeconds(config.uiTransitionSpeed);
        toolPanel.tickReveal(transitionsEnabled, durationSeconds);
        settleRetiredButtons(toolPanel.tickRetiring(transitionsEnabled, durationSeconds));

        if (!toolPanel.revealAnimating()) {
            if (expansionFlightApplied) {
                expansionFlightApplied = false;
                restoreExpandedButtons();
            }
        } else {
            expansionFlightApplied = true;
            applyExpansionFlight();
        }
        applyRetiringFlight();
        compassFrame = compassClearOfTools();
    }

    /** The compass resting beside the first toolbar button, or left of whichever expanded tool button overlaps its row. */
    private MapCompassLayout compassClearOfTools() {
        if (compass == null) {
            return null;
        }
        final int bandTop = compass.top() - COMPASS_GAP;
        final int bandBottom = compass.bottom() + COMPASS_GAP;
        int leftmost = width;
        for (final FullscreenMapToolPanel.FlyingButton flying : expansionButtons) {
            final int by = Widgets.y(flying.button());
            if (by < bandBottom && by + flying.button().getHeight() > bandTop) {
                leftmost = Math.min(leftmost, Widgets.x(flying.button()));
            }
        }
        if (toolPanel.retiring() != null) {
            for (final FullscreenMapToolPanel.FlyingButton flying : toolPanel.retiring().buttons()) {
                final int by = Widgets.y(flying.button());
                if (by < bandBottom && by + flying.button().getHeight() > bandTop) {
                    leftmost = Math.min(leftmost, Widgets.x(flying.button()));
                }
            }
        }
        return compassBeside(width, leftmost, compass.y(), compassYaw(), MapCompass.letterWidth(font()));
    }

    /** Dismisses a fly-back that just landed; its buttons sit on their group button, at alpha 0. */
    private void settleRetiredButtons(final List<FullscreenMapToolPanel.FlyingButton> landed) {
        if (landed == null) {
            return;
        }
        for (final FullscreenMapToolPanel.FlyingButton flying : landed) {
            Widgets.setVisible(flying.button(), false);
            flying.button().active = false;
        }
    }

    private void applyExpansionFlight() {
        final MapIconButton originButton = expandedGroupButton();
        if (originButton == null) {
            return;
        }
        applyGroupFlight(
            expansionButtons,
            toolPanel.revealProgress(),
            Widgets.x(originButton),
            Widgets.y(originButton)
        );
    }

    private void applyRetiringFlight() {
        final FullscreenMapToolPanel.RetiringFlight retiring = toolPanel.retiring();
        if (retiring == null) {
            return;
        }
        applyGroupFlight(
            retiring.buttons(),
            toolPanel.retiringProgress(),
            retiring.originX(),
            retiring.originY()
        );
    }

    /** Slices the group's shared progress into per-button progress and places each button. */
    private void applyGroupFlight(
        final List<FullscreenMapToolPanel.FlyingButton> buttons,
        final float progress,
        final int originX,
        final int originY
    ) {
        final int count = buttons.size();
        for (int index = 0; index < count; index++) {
            applyFlightStep(
                buttons.get(index),
                Stagger.slice(progress, index, count, TOOL_GROUP_STAGGER_FRACTION),
                originX,
                originY
            );
        }
    }

    private void applyFlightStep(
        final FullscreenMapToolPanel.FlyingButton flying,
        final float buttonProgress,
        final int originX,
        final int originY
    ) {
        final ButtonWidget button = flying.button();
        // Alpha follows the shared cubic so it stays within [0, 1]; the position takes the
        // back curve, whose rebound past the slot is what makes the landing read.
        button.setAlpha(Easing.easeOutCubic(buttonProgress));
        final float settled = Easing.easeOutBack(buttonProgress);
        Widgets.setX(
            button,
            Math.round(flying.settleX() + (1.0f - settled) * (originX - flying.settleX()))
        );
        Widgets.setY(
            button,
            Math.round(flying.settleY() + (1.0f - settled) * (originY - flying.settleY()))
        );
    }

    /** Returns a settled expansion to its exact pre-flight widgets, so steady frames stay untouched. */
    private void restoreExpandedButtons() {
        for (final FullscreenMapToolPanel.FlyingButton flying : expansionButtons) {
            flying.button().setAlpha(1.0f);
            Widgets.setX(flying.button(), flying.settleX());
            Widgets.setY(flying.button(), flying.settleY());
        }
    }

    /**
     * Records an expansion button's settle slot where its rebuild creates it. Package-private:
     * the annotation controller tracks the drawing grid's controls through the same seam.
     */
    void trackExpansionButton(final ButtonWidget button) {
        expansionButtons.add(new FullscreenMapToolPanel.FlyingButton(
            button,
            Widgets.x(button),
            Widgets.y(button)
        ));
    }

    /** Clicks under buttons still flying back must not re-fire the actions they are leaving with. */
    private boolean consumesRetiringButtonClick(final double mouseX, final double mouseY) {
        final FullscreenMapToolPanel.RetiringFlight retiring = toolPanel.retiring();
        if (retiring == null) {
            return false;
        }
        for (final FullscreenMapToolPanel.FlyingButton flying : retiring.buttons()) {
            final ButtonWidget button = flying.button();
            if (mouseX >= Widgets.x(button) && mouseX < Widgets.x(button) + button.getWidth()
                && mouseY >= Widgets.y(button) && mouseY < Widgets.y(button) + button.getHeight()) {
                return true;
            }
        }
        return false;
    }

    private int secondaryControlsX() {
        return width - MARGIN - CONTROL_SIZE * 2 - CONTROL_GAP;
    }

    /**
     * The compass turned to {@code yaw}, in the row that starts at {@code top}. Nothing it draws comes
     * within {@link #COMPASS_GAP} of the first toolbar button, nor of an expanded tool button
     * ({@code leftmostToolButton}, {@code width} when none is) that opens further left.
     */
    static MapCompassLayout compassBeside(
        final int width,
        final int leftmostToolButton,
        final int top,
        final CardinalYaw yaw,
        final int letterWidth
    ) {
        final int toolbar = Math.min(width - MARGIN - CONTROL_SIZE, leftmostToolButton);
        return new MapCompassLayout(yaw, letterWidth, 0, top).clearOf(toolbar, COMPASS_GAP);
    }

    private void rebuildViewControls(final int top) {
        final int x = secondaryControlsX();
        for (final FullscreenDisplayMode mode : FullscreenDisplayMode.values()) {
            final boolean available = displayModeAvailable(mode);
            final MapIconButton button = addDrawableChild(new MapIconButton(
                x,
                top,
                DisplayModeIconCatalog.icon(mode, available),
                Texts.translatable(displayModeValueKey(mode)),
                ignored -> setDisplayMode(mode)
            ));
            trackExpansionButton(button);
            button.setSelected(displayMode() == mode);
            button.active = available;
            annotationTooltips.put(button, displayModeValueKey(mode));
            if (displayMode() == mode) {
                displayModeButton = button;
            }
        }

        // Browsed worlds and the timeline are always drawn flat, so oblique modes cannot take effect there.
        final boolean obliqueAvailable = obliqueModeAvailable();
        final boolean gpuDisabled = obliqueBackend.isGpuDisabled();
        final FullscreenViewMode viewMode = currentViewMode();
        addViewModeToggle(
            x, top, OBLIQUE_VIEW_ICON, "confluxmap.map.oblique.view",
            FullscreenViewMode.OBLIQUE_25D,
            viewMode == FullscreenViewMode.OBLIQUE_25D,
            FullscreenViewMode.OBLIQUE_25D.available(obliqueAvailable, gpuDisabled),
            "confluxmap.map.oblique.view.on",
            "confluxmap.map.oblique.view.off"
        );
        addViewModeToggle(
            x, top, FULL3D_VIEW_ICON, "confluxmap.map.full3d.view",
            FullscreenViewMode.FULL_3D,
            viewMode == FullscreenViewMode.FULL_3D,
            FullscreenViewMode.FULL_3D.available(obliqueAvailable, gpuDisabled),
            "confluxmap.map.full3d.view.on",
            "confluxmap.map.full3d.view.off"
        );

        final boolean loadedRangeVisible = config.fullscreenLoadedRangeVisible;
        addViewToggle(x, top, MAP_LOADED_RANGE_ICON, "confluxmap.map.loaded_range", loadedRangeVisible,
            loadedRangeVisible ? "confluxmap.map.loaded_range.on" : "confluxmap.map.loaded_range.off",
            this::toggleLoadedRange);
        final boolean chunkGridVisible = config.fullmapChunkGrid;
        addViewToggle(x, top, MAP_CHUNK_GRID_ICON, "confluxmap.map.chunk_grid", chunkGridVisible,
            chunkGridVisible ? "confluxmap.map.chunk_grid.on" : "confluxmap.map.chunk_grid.off",
            this::toggleChunkGrid);
        if (controlsTimingsAvailable) {
            final boolean timingsEnabled = timingOverlay.enabled();
            addViewToggle(x, top, TIMING_ICON, "confluxmap.map.timings", timingsEnabled,
                timingsEnabled ? "confluxmap.map.timings.on" : "confluxmap.map.timings.off", () -> {
                    timingOverlay.toggle();
                    if (loadStateMode()) setDisplayMode(FullscreenDisplayMode.TERRAIN);
                    else rebuildWaypointControls();
                });
        }
        layoutExpandedControls(x, top);
        refreshDisplayModeButton();
    }

    private MapIconButton addViewToggle(
        final int x, final int top, final Identifier icon, final String key,
        final boolean selected, final String tooltipKey, final Runnable toggle
    ) {
        final MapIconButton button = addDrawableChild(
            new MapIconButton(x, top, icon, Texts.translatable(key), ignored -> toggle.run())
        );
        trackExpansionButton(button);
        button.setSelected(selected);
        setHoverTooltip(button, tooltipKey);
        return button;
    }

    private MapIconButton addViewModeToggle(
        final int x,
        final int top,
        final Identifier icon,
        final String messageKey,
        final FullscreenViewMode target,
        final boolean selected,
        final boolean active,
        final String onKey,
        final String offKey
    ) {
        final String disabledKey = viewModeDisabledTooltipKey(target);
        final MapIconButton button = addDrawableChild(new MapIconButton(
            x, top, icon, Texts.translatable(messageKey), ignored -> toggleViewMode(target)
        ));
        trackExpansionButton(button);
        button.setSelected(selected);
        button.active = active;
        setDynamicHoverTooltip(button, () -> {
            if (!button.active) {
                return Texts.translatable(disabledKey);
            }
            return Texts.translatable(currentViewMode() == target ? onKey : offKey);
        });
        return button;
    }

    private String viewModeDisabledTooltipKey(final FullscreenViewMode mode) {
        if (mode.full3d() && obliqueModeAvailable() && obliqueBackend.isGpuDisabled()) {
            return "confluxmap.map.full3d.gpu_unavailable";
        }
        return "confluxmap.map.oblique.unavailable";
    }

    private void rebuildWaypointGroupControls(final int top) {
        final int x = secondaryControlsX();
        int y = top;
        localVisibilityButton = addDrawableChild(new MapIconButton(
            x, y, LOCAL_WAYPOINT_ICON, ignored -> {
                config.localWaypointsVisible = !config.localWaypointsVisible;
                ConfluxMapClient.get().configIo().save(config);
                refreshWaypointVisibilityButtons();
            }
        ));
        trackExpansionButton(localVisibilityButton);
        y += CONTROL_SIZE + CONTROL_GAP;
        if (sharedAvailability.visible()) {
            sharedVisibilityButton = addDrawableChild(new MapIconButton(
                x, y, SHARED_WAYPOINT_ICON, ignored -> {
                    config.sharedWaypointsVisible = !config.sharedWaypointsVisible;
                    ConfluxMapClient.get().configIo().save(config);
                    refreshWaypointVisibilityButtons();
                }
            ));
            trackExpansionButton(sharedVisibilityButton);
            y += CONTROL_SIZE + CONTROL_GAP;
        }
        refreshWaypointVisibilityButtons();
        manageWaypointsButton = addDrawableChild(new MapIconButton(
            x, y, MANAGE_WAYPOINT_ICON, Texts.translatable(
                "confluxmap.map.waypoints.manage.tooltip"
            ), ignored -> openChildScreen(new WaypointListScreen(this, WaypointListScreen.Tab.LOCAL))
        ));
        trackExpansionButton(manageWaypointsButton);
        y += CONTROL_SIZE + CONTROL_GAP;
        structureVisibilityButton = addDrawableChild(new MapIconButton(x, y,
            Ids.of("confluxmap", "textures/gui/structure_visibility.png"), ignored -> {
                config.predictionShowStructures = !config.predictionShowStructures;
                ConfluxMapClient.get().configIo().save(config);
                refreshLayerButtons();
            }));
        trackExpansionButton(structureVisibilityButton);
        if (ConfluxMapClient.get().mapScreenshotIndex() != null) {
            y += CONTROL_SIZE + CONTROL_GAP;
            screenshotVisibilityButton = addDrawableChild(new MapIconButton(x, y,
                Ids.of("confluxmap", "textures/gui/screenshot_visibility.png"), ignored -> {
                    var memory = ConfluxMapClient.get().waypointListMemory();
                    memory.options().toggleScreenshots();
                    memory.save();
                    screenshotOverlay.clear();
                    refreshLayerButtons();
                }));
            trackExpansionButton(screenshotVisibilityButton);
        }
        y += CONTROL_SIZE + CONTROL_GAP;
        netherPortalVisibilityButton = addDrawableChild(new MapIconButton(x, y,
            Ids.of("confluxmap", "textures/gui/nether_portal_visibility.png"), ignored -> {
                config.fullscreenNetherPortalsVisible = !config.fullscreenNetherPortalsVisible;
                ConfluxMapClient.get().configIo().save(config);
                refreshLayerButtons();
            }));
        trackExpansionButton(netherPortalVisibilityButton);
        y += CONTROL_SIZE + CONTROL_GAP;
        endGatewayVisibilityButton = addDrawableChild(new MapIconButton(x, y,
            Ids.of("confluxmap", "textures/gui/end_gateway_visibility.png"), ignored -> {
                config.fullscreenEndGatewaysVisible = !config.fullscreenEndGatewaysVisible;
                ConfluxMapClient.get().configIo().save(config);
                refreshLayerButtons();
            }));
        trackExpansionButton(endGatewayVisibilityButton);
        refreshLayerButtons();
        manageWaypointsButton.active = viewingLiveWorld()
            && ConfluxMapClient.get().companionSession().waypointsAllowed();
        layoutExpandedControls(x, top);
    }

    private void layoutExpandedControls(final int x, final int top) {
        final int rows = waypointGroupRows(top, height);
        final int step = CONTROL_SIZE + CONTROL_GAP;
        final int count = expansionButtons.size();
        for (int i = 0; i < count; i++) {
            final ButtonWidget button = expansionButtons.get(i).button();
            final int settleX = x - (i / rows) * step;
            final int settleY = top + (i % rows) * step;
            Widgets.setX(button, settleX);
            Widgets.setY(button, settleY);
            expansionButtons.set(i, new FullscreenMapToolPanel.FlyingButton(button, settleX, settleY));
        }
        final int additionalWidth = ((count - 1) / rows) * step;
        annotationToolbarBounds = new AnnotationToolbarBounds(x - additionalWidth, top,
            CONTROL_SIZE + additionalWidth, (Math.min(rows, count) - 1) * step + CONTROL_SIZE);
    }

    static int waypointGroupRows(final int top, final int height) {
        return Math.max(1, (height - MARGIN - top + CONTROL_GAP) / (CONTROL_SIZE + CONTROL_GAP));
    }

    /**
     * Keeps both waypoint toggles showing what is actually on the map: the slashed icon covers
     * both "you hid this set" and "the server is not sharing", which is also why the shared
     * button's own enabled state has to be reapplied here.
     */
    private void refreshLayerButtons() {
        updateLayerButton(netherPortalVisibilityButton, "nether_portals", config.fullscreenNetherPortalsVisible);
        updateLayerButton(endGatewayVisibilityButton, "end_gateways", config.fullscreenEndGatewaysVisible);
        if (structureVisibilityButton != null) {
            structureVisibilityButton.setSelected(config.predictionShowStructures);
            structureVisibilityButton.setMessage(layerTooltip("structures", config.predictionShowStructures));
        }
        if (screenshotVisibilityButton != null) {
            boolean visible = ConfluxMapClient.get().waypointListMemory().options().screenshotMode
                != cn.net.rms.confluxmap.core.waypoint.library.WaypointListMemory.MapPhotoMode.OFF;
            screenshotVisibilityButton.setSelected(visible);
            screenshotVisibilityButton.setMessage(layerTooltip("screenshots", visible));
        }
    }

    private void updateLayerButton(MapIconButton button, String layer, boolean visible) {
        if (button != null) {
            button.setSelected(visible);
            button.setMessage(layerTooltip(layer, visible));
        }
    }

    private static Text layerTooltip(String layer, boolean visible) {
        return Texts.translatable("confluxmap.map.layers." + layer,
            Texts.translatable(visible ? "confluxmap.value.on" : "confluxmap.value.off").getString());
    }

    private void refreshWaypointVisibilityButtons() {
        if (localVisibilityButton != null) {
            localVisibilityButton.setSelected(config.localWaypointsVisible);
            localVisibilityButton.setIcon(
                config.localWaypointsVisible ? LOCAL_WAYPOINT_ICON : LOCAL_WAYPOINT_OFF_ICON
            );
        }
        if (sharedVisibilityButton != null) {
            final boolean ready = sharedAvailability != null && sharedAvailability.ready();
            sharedVisibilityButton.setSelected(config.sharedWaypointsVisible);
            sharedVisibilityButton.setIcon(
                config.sharedWaypointsVisible && ready
                    ? SHARED_WAYPOINT_ICON
                    : SHARED_WAYPOINT_OFF_ICON
            );
            sharedVisibilityButton.active = ready;
        }
    }

    private void rebuildActionControls(final int top) {
        final int x = secondaryControlsX();
        int y = top;
        structureSearchButton = addDrawableChild(new MapIconButton(
            x, y, STRUCTURE_SEARCH_ICON, Texts.translatable("confluxmap.map.search"),
            ignored -> openStructureSearch()
        ));
        trackExpansionButton(structureSearchButton);
        refreshStructureSearchButton();
        y += CONTROL_SIZE + CONTROL_GAP;
        mapExportButton = addDrawableChild(new MapIconButton(
            x, y, MAP_EXPORT_ICON, Texts.translatable("confluxmap.screen.map_export.tooltip"),
            ignored -> exportControls.openMapExport()
        ));
        trackExpansionButton(mapExportButton);
        mapExportButton.active = !mapBrowser.browsing();
        annotationTooltips.put(mapExportButton, "confluxmap.screen.map_export.tooltip");
        y += CONTROL_SIZE + CONTROL_GAP;
        mapImportButton = addDrawableChild(new MapIconButton(
            x, y, MAP_IMPORT_ICON, Texts.translatable("confluxmap.screen.map_import.tooltip"),
            ignored -> openChildScreen(new XaeroImportScreen(this))
        ));
        trackExpansionButton(mapImportButton);
        annotationTooltips.put(mapImportButton, "confluxmap.screen.map_import.tooltip");
        y += CONTROL_SIZE + CONTROL_GAP;
        final String key = "confluxmap.map.timeline.title";
        final MapIconButton timelineButton = addDrawableChild(new MapIconButton(
            x, y, MAP_TIMELINE_ICON, Texts.translatable(key),
            ignored -> enterTimeline()
        ));
        trackExpansionButton(timelineButton);
        annotationTooltips.put(timelineButton, key);
        y += CONTROL_SIZE + CONTROL_GAP;
        if (clientMultiworld.canManageProfiles()) {
            clientWorldButton = addDrawableChild(new MapIconButton(
                x, y, WORLD_PROFILE_ICON, Texts.translatable(
                    "confluxmap.map.client_world",
                    clientMultiworld.currentProfile().map(ClientWorldProfile::displayName).orElse("?")
                ),
                ignored -> openChildScreen(new ClientWorldSelectScreen(this, openMapKey, false))
            ));
            trackExpansionButton(clientWorldButton);
            annotationTooltips.put(clientWorldButton, "confluxmap.map.client_world");
            y += CONTROL_SIZE + CONTROL_GAP;
        }
        annotationToolbarBounds = new AnnotationToolbarBounds(
            x, top, CONTROL_SIZE, y - top - CONTROL_GAP
        );
    }



    private void setDisplayMode(final FullscreenDisplayMode mode) {
        if (!displayModeAvailable(mode)) {
            return;
        }
        final FullscreenDisplayMode current = displayMode();
        if (mode == FullscreenDisplayMode.CHUNK_LOAD_STATE) timingOverlay.close();
        if (mode == FullscreenDisplayMode.BIOME) {
            if (obliqueTiles != null) {
                obliqueTiles.clearViewport();
            }
            camera.invalidatePickCache();
        }
        config.fullscreenDisplayMode = mode;
        if (current == FullscreenDisplayMode.BIOME && isObliqueMode()) {
            camera.setObliqueCenterY(sampleCenterGroundY());
            obliqueBackend.resetPlanners();
            camera.invalidatePickCache();
        }
        if (current == FullscreenDisplayMode.CHUNK_LOAD_STATE
            && mode != FullscreenDisplayMode.CHUNK_LOAD_STATE) {
            screenshotOverlay.clear();
            waypointPhotoOverlay.clear();
            waypointHover.clear();
            mapPhotoMarkers.clear();
            chunkLoadStates.deactivate();
        }
        ConfluxMapClient.get().configIo().save(config);
        rebuildWaypointControls();
    }

    private boolean displayModeAvailable(final FullscreenDisplayMode mode) {
        return switch (mode) {
            case TERRAIN -> true;
            case CHUNK_LOAD_STATE -> viewingLiveSession();
            case BIOME -> companion.biomeMapAllowed();
        };
    }

    private static String displayModeValueKey(final FullscreenDisplayMode mode) {
        return switch (mode) {
            case TERRAIN -> "confluxmap.map.display_mode.terrain";
            case CHUNK_LOAD_STATE -> "confluxmap.map.display_mode.chunk_load_state";
            case BIOME -> "confluxmap.map.display_mode.biome";
        };
    }



    @Override
    public void tick() {
        super.tick();
        camera.invalidatePickCache();
        if (applyServerRestriction()) {
            return;
        }
        mapBrowser.tick(
            TileMath.blockToTile((int) Math.floor(camera.centerX())),
            TileMath.blockToTile((int) Math.floor(camera.centerZ()))
        );
        if (timeline != null) {
            if (timeline.sessionChanged()) {
                exitTimeline();
                return;
            }
            timeline.tick();
            return;
        }
        if (!chunkLoadStates.available() && chunkLoadStates.snapshot().active()) {
            chunkLoadStates.reset();
        }
        timingOverlay.tick();
        if (controlsDisplayMode != displayMode()
            || controlsTimingsAvailable != timingOverlay.available()
            || controlsLoadStateAvailable != chunkLoadStates.available()
            || controlsLoadStateModeAvailable != displayModeAvailable(FullscreenDisplayMode.CHUNK_LOAD_STATE)
            || controlsBiomeAvailable != displayModeAvailable(FullscreenDisplayMode.BIOME)
            || controlsGpuFallback != obliqueBackend.isGpuDisabled()) {
            rebuildWaypointControls();
            return;
        }
        if (loadStateMode() != loadStateOverlay.hasDetailButton()) {
            rebuildWaypointControls();
            return;
        }
        loadedRange.refresh(currentFrameContext(), config, predictionTiles);
        refreshDisplayModeButton();
        final SharedWaypointAvailability availability = viewSharedAvailability();
        if (sharedAvailability == null || availability.visible() != sharedAvailability.visible()) {
            rebuildWaypointControls();
            return;
        }
        sharedAvailability = availability;
        refreshWaypointVisibilityButtons();
        if (locationMenu.refreshGroundTarget()) {
            rebuildWaypointControls();
        }
        refreshStructureSearchButton();
    }

    private boolean applyServerRestriction() {
        final Screen permitted = ServerRestrictionScreen.resolve(this, companion);
        if (permitted == this) {
            return false;
        }
        releaseMapView();
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), permitted);
        return true;
    }

    private Text visibilityTooltip(final boolean local) {
        final boolean visible = local ? config.localWaypointsVisible : config.sharedWaypointsVisible;
        return Texts.translatable(
            local
                ? "confluxmap.map.waypoints.local.tooltip"
                : "confluxmap.map.waypoints.shared.tooltip",
            Texts.translatable(visible ? "confluxmap.value.on" : "confluxmap.value.off").getString()
        );
    }

    private SharedWaypointAvailability viewSharedAvailability() {
        return viewingLiveWorld()
            ? sharedWaypoints.availability()
            : new SharedWaypointAvailability(false, false, false);
    }

    /** Keep the world (and this session's capture pipeline) running while the map is open. */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    /**
     * Funnel point for every close path (ESC via the default {@code keyPressed}, or M
     * below). The map always closes to the world, so with transitions on this defers both
     * the switch and the cleanup until the fade lands — the viewport clears must not run
     * while the map is still fading over them — while a second close request finishes
     * immediately instead of restarting.
     */
    @Override
    public void onClose() {
        // An expanded group collapses alongside the close fade: its buttons fly back into
        // their group button while the screen sinks, and die with the switch instead of
        // vanishing mid-flight at the fade's first frame.
        retireExpandedGroupButtons();
        requestClose(null, this::releaseMapView);
    }

    /** Opens a child screen that will return to this map without tearing down archived browser state. */
    void openChildScreen(final Screen child) {
        openingChildScreen = true;
        MapChildLifecycle.prepareChild(this, child);
        MinecraftAccess.setScreen(MinecraftClient.getInstance(), child);
    }

    void onTimelineDeleteConfirmClosed() {
        if (timeline != null) {
            timeline.finishConfirmDelete();
        }
    }

    /** Called when the map or any descendant screen is externally replaced without returning. */
    void releaseFromExternalClose() {
        coordinateJump = null;
        if (timeline != null) {
            timeline.finishConfirmDelete();
        }
        releaseMapView();
        detachMapScreen();
    }

    /** Final map release: persists view state and releases archive resources exactly once. */
    private void releaseMapView() {
        if (mapViewReleased) {
            return;
        }
        mapViewReleased = true;
        MapChildLifecycle.mapClosed(this);
        viewState.rememberScale(viewSession().dimension(), camera.scale());
        viewState.rememberObliqueMode(camera.obliqueMode());
        if (camera.full3dMode()) {
            if (config.obliqueFull3dRememberOrbit) {
                viewState.rememberObliqueYaw(camera.persistedObliqueYaw());
                viewState.rememberOrbit(camera.orbitYawDeg(), camera.orbitPitchDeg());
            } else {
                viewState.clearSavedOrbit();
            }
        } else {
            viewState.rememberObliqueYaw(camera.obliqueYaw());
        }
        tiles.clearViewport();
        mapBrowser.tiles().clearViewport();
        predictionTiles.clearViewport();
        if (obliqueTiles != null) {
            obliqueTiles.clearViewport();
        }
        closeObliqueRuntime();
        ConfluxMapClient.get().mcaBackfillService().clearViewport();
        structureMarkers.flush();
        mapBrowser.clear();
    }

    @Override
    //#if MC>=12109
    //$$ protected boolean isCloseInterruptKey(final KeyInput input) {
    //$$     return super.isCloseInterruptKey(input) || openMapKey != null && openMapKey.matchesKey(input);
    //$$ }
    //#else
    protected boolean isCloseInterruptKey(final int keyCode, final int scanCode) {
        return super.isCloseInterruptKey(keyCode, scanCode)
            || openMapKey != null && openMapKey.matchesKey(keyCode, scanCode);
    }
    //#endif

    @Override
    public void removed() {
        keyboard.reset();
        final boolean childTransition = openingChildScreen;
        openingChildScreen = false;
        final boolean confirmingDelete = timeline != null && timeline.isConfirmingDelete();
        if (!childTransition && coordinateJump == null && !confirmingDelete) {
            releaseMapView();
        }
        if (coordinateJump == null && !confirmingDelete) {
            detachMapScreen();
        }
        super.removed();
    }

    /** Temporary screen detach: inputs, overlays, HUD subscriptions and API notification. */
    private void detachMapScreen() {
        screenshotOverlay.clear();
        waypointPhotoOverlay.clear();
        waypointHover.clear();
        mapPhotoMarkers.clear();
        timingOverlay.close();
        chunkLoadStates.deactivate();
        ConfluxMapClient.get().mapSyncClient().clearViewport();
        embeddedBlur.close();
        if (openAnnounced) {
            openAnnounced = false;
            final ConfluxMapApiImpl api = ConfluxMapClient.get().api();
            if (api != null) {
                api.fireFullscreenMapClosed(gameBridge.session().dimension());
            }
        }
    }

    private boolean navigable(final ClickableWidget widget) {
        if (!widget.active || !Widgets.isVisible(widget)) return false;
        final var retiring = toolPanel.retiring();
        if (retiring != null && retiring.buttons().stream().anyMatch(entry -> entry.button() == widget)) {
            return false;
        }
        if (locationMenu.isOpen()) return locationMenu.ownsTooltipWidget(widget);
        return !annotations.isColorMenuOpen() || annotations.ownsColorMenuWidget(widget);
    }

    private void focusNextButton(final boolean reverse) {
        final List<ClickableWidget> widgets = new ArrayList<>();
        for (final var child : children()) {
            if (child instanceof ClickableWidget widget && navigable(widget)) widgets.add(widget);
        }
        if (widgets.isEmpty()) return;
        final int current = widgets.indexOf(getFocused());
        final int nextIndex = MapKeyboard.nextIndex(current, widgets.size(), reverse);
        if (nextIndex < 0) return;
        final ClickableWidget next = widgets.get(nextIndex);
        setFocused(next);
        //#if MC<11904
        if (!next.isFocused()) {
            next.changeFocus(true);
        }
        //#endif
    }

    private boolean isPointerInteracting() {
        return regionSelectDragging || regionSelectPress || orbitDragActive
            || annotations.isPointerDown() || mapPointerPress;
    }

    @Override
    //#if MC>=12109
    //$$ public boolean keyPressed(final KeyInput input) {
    //$$     final int keyCode = input.key();
    //$$     final int modifiers = input.modifiers();
    //$$     if (swallowWhileClosing(input)) {
    //$$         return true;
    //$$     }
    //#else
    public boolean keyPressed(final int keyCode, final int scanCode, final int modifiers) {
        if (swallowWhileClosing(keyCode, scanCode)) {
            return true;
        }
    //#endif
        regionSelection = null;
        final boolean controlDown = (modifiers & (Keys.MOD_CONTROL | Keys.MOD_SUPER)) != 0;
        final boolean altDown = (modifiers & Keys.MOD_ALT) != 0;
        final boolean shiftDown = (modifiers & Keys.MOD_SHIFT) != 0;
        final boolean shiftActive = shiftDown || keyCode == Keys.LEFT_SHIFT || keyCode == Keys.RIGHT_SHIFT;
        final boolean enter = keyCode == Keys.ENTER || keyCode == Keys.KP_ENTER;
        if ((keyCode == Keys.TAB || enter) && !controlDown && !altDown && !isPointerInteracting()) {
            keyboard.cancelShift(shiftActive);
            if (selectors.navigate(enter, shiftDown)) return true;
            if (!enter) {
                focusNextButton(shiftDown);
                return true;
            }
            if (getFocused() instanceof ClickableWidget widget && navigable(widget)) {
                //#if MC>=12109
                //$$ final boolean handled = widget.keyPressed(input);
                //#else
                final boolean handled = widget.keyPressed(keyCode, scanCode, modifiers);
                //#endif
                locationMenu.performPendingLocationAction();
                if (handled) return true;
            }
        }
        if (regionSelectDragging && keyCode == Keys.ESCAPE) {
            regionSelectDragging = false;
            regionSelectPress = false;
            return true;
        }
        if (exportControls.selecting()) {
            //#if MC>=12109
            //$$ if (keyCode == Keys.ESCAPE || openMapKey != null && openMapKey.matchesKey(input)) {
            //#else
            if (keyCode == Keys.ESCAPE
                || openMapKey != null && openMapKey.matchesKey(keyCode, scanCode)) {
            //#endif
                exportControls.cancelExportSelection();
                return true;
            }
        }
        if (timeline != null && ((controlDown && (keyCode == Keys.Z || keyCode == Keys.Y)) || keyCode == Keys.F9)) {
            return true;
        }
        if (controlDown && keyCode == Keys.Z && !shiftDown && annotations.isMeasureMode()) {
            keyboard.cancelShift(shiftActive);
            annotations.undoMeasurePoint();
            return true;
        }
        if (controlDown && keyCode == Keys.Z) {
            keyboard.cancelShift(shiftActive);
            if (shiftDown) {
                annotations.redoAnnotationChange();
            } else {
                annotations.undoAnnotationChange();
            }
            return true;
        }
        if (controlDown && keyCode == Keys.Y) {
            keyboard.cancelShift(shiftActive);
            annotations.redoAnnotationChange();
            return true;
        }
        if (keyCode == Keys.F9) {
            ConfluxMapClient.get().reloadPredictionTiles();
            return true;
        }
        if (keyCode == Keys.ESCAPE && selectors.dropdownOpen()) {
            selectors.closeDropdown();
            return true;
        }
        if (keyCode == Keys.ESCAPE && timeline != null) {
            exitTimeline();
            return true;
        }
        if (keyCode == Keys.ESCAPE && annotations.isColorMenuOpen()) {
            annotations.closeColorMenu();
            rebuildWaypointControls();
            return true;
        }
        if (keyCode == Keys.ESCAPE && locationMenu.isOpen()) {
            locationMenu.dismissLocationMenu();
            return true;
        }
        if (keyCode == Keys.ESCAPE && toolPanel.openGroup() != null) {
            final boolean closingDrawing = toolPanel.isOpen(FullscreenMapToolPanel.Group.DRAWING);
            retireExpandedGroupButtons();
            toolPanel.close();
            if (closingDrawing) {
                annotations.selectAnnotationTool(AnnotationTool.SELECT);
            } else {
                rebuildWaypointControls();
            }
            return true;
        }
        //#if MC>=12109
        //$$ if (openMapKey != null && openMapKey.matchesKey(input)) {
        //#else
        if (openMapKey != null && openMapKey.matchesKey(keyCode, scanCode)) {
        //#endif
            onClose();
            return true;
        }
        final var keybinds = ConfluxMapClient.get().keybinds();
        //#if MC>=12109
        //$$ final KeybindAction action = keybinds.mapAction(input, controlDown, altDown);
        //#else
        final KeybindAction action = keybinds.mapAction(keyCode, scanCode, controlDown, altDown);
        //#endif
        if (action != null && canNavigateMap(false)) {
            if (action != KeybindAction.MAP_ZOOM_IN && (controlDown || altDown)) {
                keyboard.cancelShift(shiftActive);
            }
            keyboard.cancelMatching(heldAction -> keybinds.mapChordSubsumes(action, heldAction));
            if (keyboard.press(action, keyCode, System.nanoTime()) && action == KeybindAction.MAP_DIMENSION) {
                selectors.cycleDimension();
            }
            return true;
        }
        if (canNavigateMap(false) && timeline == null && !mapBrowser.browsing()) {
            if (!shiftActive && !controlDown && !altDown) {
                if (keyCode == Keys.V && obliqueTiles != null) {
                    setObliqueMode(!isObliqueMode());
                    return true;
                }
                if (isObliqueMode() && !camera.isAuto2dSettled()) {
                    if (keyCode == Keys.Q) {
                        if (isFull3dActive()) {
                            rotateOrbitYaw(false);
                        } else {
                            rotateObliqueYaw(false);
                        }
                        return true;
                    }
                    if (keyCode == Keys.E) {
                        if (isFull3dActive()) {
                            rotateOrbitYaw(true);
                        } else {
                            rotateObliqueYaw(true);
                        }
                        return true;
                    }
                }
            }
            if (isObliqueMode() && !camera.isAuto2dSettled() && controlDown && !shiftActive && !altDown && keyCode == Keys.R) {
                keyboard.cancelShift(shiftActive);
                if (isFull3dActive()) {
                    resetOrbitYawNorth();
                } else {
                    setObliqueYaw(CardinalYaw.NORTH);
                }
                return true;
            }
        }
        if (controlDown || altDown) {
            keyboard.cancelShift(shiftActive);
        }
        // Prevent vanilla Screen focus navigation from bypassing navigable() or toggling an open dropdown with Space.
        if (selectors.dropdownOpen() && keyCode == Keys.SPACE) {
            return true;
        }
        if (keyCode == Keys.TAB || keyCode == Keys.UP || keyCode == Keys.DOWN
            || keyCode == Keys.LEFT || keyCode == Keys.RIGHT) {
            return true;
        }
        //#if MC>=12109
        //$$ final boolean handled = super.keyPressed(input);
        //#else
        final boolean handled = super.keyPressed(keyCode, scanCode, modifiers);
        //#endif
        if (handled && locationMenu.isOpen()) {
            locationMenu.performPendingLocationAction();
        }
        return handled;
    }

    @Override
    //#if MC>=12109
    //$$ public boolean keyReleased(final KeyInput input) {
    //$$     return releaseMapKey(input.key()) || super.keyReleased(input);
    //#else
    public boolean keyReleased(final int keyCode, final int scanCode, final int modifiers) {
        return releaseMapKey(keyCode) || super.keyReleased(keyCode, scanCode, modifiers);
    //#endif
    }

    private boolean releaseMapKey(final int key) {
        locationMenu.hotkeyReleased(key);
        final var bindings = ConfluxMapClient.get().keybinds();
        return keyboard.release(key, action -> bindings.mapChordContains(action, key));
    }

    private boolean canNavigateMap(final boolean embeddedSplitPass) {
        return !isClosing() && !selectors.dropdownOpen() && !locationMenu.isOpen()
            && !annotations.isColorMenuOpen() && !exportControls.selecting()
            && !isPointerInteracting() && coordinateJump == null && !embeddedSplitPass;
    }

    private void updateKeyboard(final MapFrameContext frame) {
        if (!MinecraftClient.getInstance().isWindowFocused()) {
            keyboard.reset();
            locationMenu.onFocusLost();
            mapPointerPress = false;
            orbitDragActive = false;
            regionSelectPress = false;
            regionSelectDragging = false;
            return;
        }
        if (!canNavigateMap(frame.embeddedSplitPass())) {
            keyboard.clearMotion();
            return;
        }
        final MapKeyboard.Motion motion = keyboard.advance(System.nanoTime());
        if (motion == null) return;
        final MapProjection.WorldPoint panDelta = frame.projection()
            .screenPanToWorldDelta(motion.x(), motion.z());
        camera.setCenter(camera.centerX() + panDelta.x(), camera.centerZ() + panDelta.z());
        camera.setScale(config.clampFullscreenMapScale(
            camera.scale() * Math.pow(ZOOM_STEP, motion.zoomSteps())
        ));
    }

    /**
     * Right-click opens a location-action menu for the clicked block position.
     * Left-click on a hovered marker opens the source-appropriate management flow -
     * see {@link #mouseReleased}, which fires once the click (as opposed to a pan
     * drag) completes.
     */
    @Override
    //#if MC>=12109
    //$$ public boolean mouseClicked(final Click click, final boolean doubledClick) {
    //$$     final double mouseX = click.x();
    //$$     final double mouseY = click.y();
    //$$     final int button = click.button();
    //#else
    public boolean mouseClicked(final double mouseX, final double mouseY, final int button) {
    //#endif
        if (isClosing()) {
            return true;
        }
        if (button == MouseButtons.LEFT && consumesRetiringButtonClick(mouseX, mouseY)) {
            return true;
        }
        regionSelection = null;
        if (button == MouseButtons.LEFT && selectors.selectTargetDropdownOption(mouseX, mouseY)) {
            mapPointerPress = false;
            return true;
        }
        if (exportControls.selecting()) {
            //#if MC>=12109
            //$$ if (super.mouseClicked(click, doubledClick)) {
            //#else
            if (super.mouseClicked(mouseX, mouseY, button)) {
            //#endif
                return true;
            }
            if (button == MouseButtons.RIGHT) {
                exportControls.cancelExportSelection();
                return true;
            }
            if (button == MouseButtons.LEFT) {
                if (exportControls.selectionComplete()) {
                    return true;
                }
                leftPressX = mouseX;
                leftPressY = mouseY;
                mapPointerPress = true;
                return true;
            }
            return false;
        }
        if (locationMenu.isOpen()) {
            if (locationMenu.hoverContains(mouseX, mouseY)) {
                //#if MC>=12109
                //$$ super.mouseClicked(click, doubledClick);
                //#else
                super.mouseClicked(mouseX, mouseY, button);
                //#endif
                mapPointerPress = false;
                locationMenu.performPendingLocationAction();
                return true;
            }
            if (button == MouseButtons.RIGHT && !isOverMapControls(mouseX, mouseY)) {
                locationMenu.openLocationMenu(mouseX, mouseY);
                return true;
            }
            locationMenu.dismissLocationMenu();
            mapPointerPress = false;
            return true;
        }
        //#if MC>=12109
        //$$ if (super.mouseClicked(click, doubledClick)) {
        //#else
        if (super.mouseClicked(mouseX, mouseY, button)) {
        //#endif
            mapPointerPress = false;
            return true;
        }
        if (selectors.dropdownOpen()) {
            selectors.closeDropdown();
            mapPointerPress = false;
            return true;
        }
        setFocused(null);
        if (timeline != null) {
            mapPointerPress = !timeline.click(mouseX, mouseY, button) && button == MouseButtons.LEFT;
            return true;
        }
        if (annotations.isColorMenuOpen()) {
            annotations.closeColorMenu();
            rebuildWaypointControls();
            mapPointerPress = false;
            return true;
        }
        if (isOverMapControls(mouseX, mouseY)) {
            mapPointerPress = false;
            return true;
        }
        if (annotations.isMeasureMode()) {
            if (button == MouseButtons.RIGHT) {
                annotations.undoMeasurePoint();
                return true;
            }
            if (button == MouseButtons.LEFT) {
                // Press only arms pan; the point itself is placed on release (see mouseReleased)
                // so dragging still pans and a sub-tolerance release still measures.
                leftPressX = mouseX;
                leftPressY = mouseY;
                mapPointerPress = true;
                return true;
            }
            return false;
        }
        if (button == MouseButtons.LEFT && annotations.beginAnnotationPointer(mouseX, mouseY)) {
            return true;
        }
        if (button == MouseButtons.LEFT && (waypointHover.click(this, waypointPhotoOverlay, mouseX, mouseY)
            || screenshotOverlay.open(this, mouseX, mouseY)
            || waypointPhotoOverlay.open(this, mouseX, mouseY))) {
            mapPointerPress = false;
            return true;
        }
        if (button == MouseButtons.RIGHT) {
            // Press only arms; release without dragging opens the menu, dragging selects a
            // region (Lite) or orbits the free camera (Full 3D, see mouseDragged/mouseReleased).
            regionSelectPress = true;
            orbitDragActive = false;
            regionSelectPressX = mouseX;
            regionSelectPressY = mouseY;
            return true;
        }
        if (button == MouseButtons.LEFT) {
            leftPressX = mouseX;
            leftPressY = mouseY;
            mapPointerPress = true;
            return true;
        }
        return false;
    }



    /**
     * Captures the right-click menu target for a split-map screen embedding this map.
     * Hover state comes from the last {@link #renderEmbedded} pass, and the panel is placed
     * within the map pane rather than the full screen.
     */
    FullscreenMapLocationMenu.Capture openEmbeddedLocationMenu(
        final double mouseX,
        final double mouseY,
        final SplitMapLayout layout
    ) {
        return locationMenu.captureLocationMenu(
            mouseX, mouseY, layout.mapCenterX(), layout.mapCenterY(),
            layout.mapWidth(), layout.screenHeight(), false
        );
    }


    /**
     * Ground answer for one map column: a captured surface (or captured void), else the
     * predicted surface (or predicted void), else unknown - in which case the prediction tile
     * holding this column is queued ahead of the viewport order, because a map action may be
     * waiting on it.
     */
    ColumnStore.SurfaceLookup groundAt(final int blockX, final int blockZ) {
        final ColumnStore.SurfaceLookup captured = capturedGroundAt(blockX, blockZ);
        if (captured.known()) {
            return captured;
        }
        final MapLayer surfaceLayer = teleportSurfaceLayer(viewSession().dimension());
        final SessionGuard.Session session = viewSession();
        return surfaceLayer.equals(viewLayer()) && predictionActive(surfaceLayer, session, false)
            ? predictionTiles.predictedSurfaceAt(session.dimension(), currentLod(), blockX, blockZ)
            : ColumnStore.SurfaceLookup.UNKNOWN;
    }

    /** The layer whose column heights describe where a teleport should land. */
    private static MapLayer teleportSurfaceLayer(final DimensionId dimension) {
        return dimension.equals(DimensionId.NETHER)
            ? MapLayer.NETHER_CEILING
            : dimension.equals(DimensionId.END) ? MapLayer.END_SURFACE : MapLayer.SURFACE;
    }

    /** Captured-only ground for teleport decisions: a real column, a real void, or unknown. */
    ColumnStore.SurfaceLookup capturedGroundAt(final int blockX, final int blockZ) {
        final MapWorld mapWorld = viewMapWorlds().current();
        if (mapWorld == null) {
            return ColumnStore.SurfaceLookup.UNKNOWN;
        }
        return mapWorld
            .store(teleportSurfaceLayer(viewSession().dimension()))
            .surfaceAt(blockX, blockZ);
    }


    /**
     * Offers the open menu's digit shortcuts to the shared key funnel in
     * {@link ConfluxScreen}. Runs the same pending-action path as a click, so the delete
     * confirmation two-step and the post-dispatch rebuild behavior stay identical.
     */
    @Override
    protected boolean embeddedMenuHotkeyPressed(final int keyCode) {
        return locationMenu.hotkeyPressed(keyCode);
    }

    @Override
    protected void embeddedMenuHotkeyReleased(final int keyCode) {
        locationMenu.hotkeyReleased(keyCode);
    }


    /**
     * Completes the left-click-a-marker-to-edit gesture: if the cursor is still on
     * {@link #hoveredWaypoint} and travelled less than {@link #CLICK_DRAG_TOLERANCE_PX}
     * since {@link #mouseClicked}'s press, this was a click rather than a
     * {@link #mouseDragged} pan, so open the same edit flow {@link WaypointListScreen}
     * uses, returning to this screen on save/cancel.
     */
    @Override
    //#if MC>=12109
    //$$ public boolean mouseReleased(final Click click) {
    //$$     final double mouseX = click.x();
    //$$     final double mouseY = click.y();
    //$$     final int button = click.button();
    //#else
    public boolean mouseReleased(final double mouseX, final double mouseY, final int button) {
    //#endif
        if (isClosing()) {
            return true;
        }
        if (button == MouseButtons.RIGHT && regionSelectPress) {
            regionSelectPress = false;
            if (orbitDragActive) {
                orbitDragActive = false;
                regionSelectDragging = false;
                return true;
            }
            if (regionSelectDragging) {
                regionSelectDragging = false;
                final MapProjection.WorldPoint cursor =
                    projection().screenToWorldAtReferenceY(mouseX, mouseY);
                final int cursorX = (int) Math.floor(cursor.x());
                final int cursorZ = (int) Math.floor(cursor.z());
                regionSelection = ChunkSelectionMath.betweenBlocks(
                    regionSelectAnchorX, regionSelectAnchorZ, cursorX, cursorZ
                );
            } else if (!isOverMapControls(mouseX, mouseY)) {
                locationMenu.openLocationMenu(mouseX, mouseY);
            }
            return true;
        }
        if (exportControls.selecting() && button == MouseButtons.LEFT && mapPointerPress) {
            mapPointerPress = false;
            if (Math.hypot(mouseX - leftPressX, mouseY - leftPressY) < CLICK_DRAG_TOLERANCE_PX) {
                exportControls.selectExportCorner(mouseX, mouseY);
            }
            return true;
        }
        if (button == MouseButtons.LEFT && annotations.isPointerDown()) {
            annotations.commitAnnotationPointer(mouseX, mouseY);
            return true;
        }
        if (button != MouseButtons.LEFT || !mapPointerPress) {
            //#if MC>=12109
            //$$ return super.mouseReleased(click);
            //#else
            return super.mouseReleased(mouseX, mouseY, button);
            //#endif
        }
        mapPointerPress = false;
        if (timeline != null) return true;
        if (annotations.placeMeasurePoint(mouseX, mouseY)) {
            return true;
        }
        if (hoveredWaypoint != null
            && !isOverMapControls(mouseX, mouseY)
            && Math.hypot(mouseX - leftPressX, mouseY - leftPressY) < CLICK_DRAG_TOLERANCE_PX) {
            openWaypoint(hoveredWaypoint);
            return true;
        }
        return true;
    }


    @Override
    //#if MC>=12109
    //$$ public boolean mouseDragged(final Click click, final double deltaX, final double deltaY) {
    //$$     final double mouseX = click.x();
    //$$     final double mouseY = click.y();
    //$$     final int button = click.button();
    //#else
    public boolean mouseDragged(final double mouseX, final double mouseY, final int button, final double deltaX, final double deltaY) {
    //#endif
        if (button == MouseButtons.LEFT
            && annotations.isPointerDown()
            && annotations.dragPointer(mouseX, mouseY, deltaX, deltaY)) {
            return true;
        }
        if (button == MouseButtons.RIGHT && regionSelectPress) {
            if (isFull3dActive()) {
                if (!camera.canOrbitDrag()) {
                    orbitDragActive = false;
                    return true;
                }
                if (!orbitDragActive
                    && Math.hypot(mouseX - regionSelectPressX, mouseY - regionSelectPressY)
                        >= CLICK_DRAG_TOLERANCE_PX) {
                    orbitDragActive = true;
                    regionSelectDragging = false;
                }
                if (orbitDragActive) {
                    camera.rotateOrbitByScreenDelta(deltaX, deltaY);
                }
                return true;
            }
            if (!regionSelectDragging
                && Math.hypot(mouseX - regionSelectPressX, mouseY - regionSelectPressY) >= CLICK_DRAG_TOLERANCE_PX) {
                regionSelectDragging = true;
                final MapProjection.WorldPoint anchor = projection().screenToWorldAtReferenceY(
                    regionSelectPressX, regionSelectPressY
                );
                regionSelectAnchorX = (int) Math.floor(anchor.x());
                regionSelectAnchorZ = (int) Math.floor(anchor.z());
            }
            return true;
        }
        if (button == MouseButtons.LEFT && mapPointerPress) {
            // Opposite the drag direction, 1:1 in world-space at the current scale and rotation.
            camera.panByScreenDelta(deltaX, deltaY, width, height, isObliqueMode());
            return true;
        }
        //#if MC>=12109
        //$$ return super.mouseDragged(click, deltaX, deltaY);
        //#else
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
        //#endif
    }

    boolean isOverMapControls(final double mouseX, final double mouseY) {
        final int left = width - MARGIN - CONTROL_SIZE;
        final int top = MARGIN + this.textRenderer.fontHeight + 5;
        final boolean waypointControls = mouseX >= left && mouseX <= width - MARGIN
            && mouseY >= top && mouseY <= waypointControlsBottom;
        if (coordinateJumpButton != null && coordinateJumpButton.isMouseOver(mouseX, mouseY)) return true;
        return waypointControls
            || annotationToolbarBounds != null && annotationToolbarBounds.contains(mouseX, mouseY)
            || annotationColorMenuBounds != null && annotationColorMenuBounds.contains(mouseX, mouseY);
    }

    private void openWaypoint(final WaypointRenderEntry waypoint) {
        if (waypoint.shared()) {
            if (!viewingLiveWorld() || !sharedWaypoints.availability().enabled()) return;
            var model = ConfluxMapClient.get().sharedWaypointListModel();
            var row = model.rowById(waypoint.id());
            if (row != null && model.canEditWaypoint(row).granted()) {
                openChildScreen(WaypointEditScreen.forPublicEdit(this, row));
            } else {
                openChildScreen(new WaypointListScreen(this, WaypointListScreen.Tab.PUBLIC));
            }
            return;
        }
        if (waypoint.source() == WaypointRenderEntry.Source.SIBLING) return;
        for (final Waypoint local : viewWaypointService().list()) {
            if (local.id.equals(waypoint.id())) {
                openChildScreen(viewingLiveWorld()
                    ? WaypointEditScreen.forEdit(this, local)
                    : WaypointEditScreen.forEdit(this, local, this::viewWaypointStore));
                return;
            }
        }
    }

    @Override
    //#if MC>=12002
    //$$ public boolean mouseScrolled(
    //$$     final double mouseX,
    //$$     final double mouseY,
    //$$     final double horizontalAmount,
    //$$     final double amount
    //$$ ) {
    //#else
    public boolean mouseScrolled(final double mouseX, final double mouseY, final double amount) {
    //#endif
        if (isClosing()) {
            return true;
        }
        if (timeline != null && timeline.isPointInBar(mouseY)) {
            return timeline.scrollBy(amount);
        }
        if (waypointHover.scroll(mouseX, mouseY, amount)) return true;
        waypointHover.clear();
        if (!regionSelectDragging) {
            regionSelection = null;
        }
        if (selectors.wheelScrolled(mouseX, mouseY, amount)) {
            return true;
        }
        if (locationMenu.isOpen()) {
            locationMenu.dismissLocationMenu();
            return true;
        }
        if (amount == 0) {
            return false;
        }
        camera.zoomAtCursor(
            mouseX, mouseY, width, height, amount, ZOOM_STEP, config::clampFullscreenMapScale,
            isObliqueMode()
        );
        return true;
    }

    /**
     * Renders the map into a split-map pane. Builds an immutable embedded frame with the
     * pane's shifted render center; the persistent camera and the screen's width/height are
     * never rewritten.
     */
    void renderEmbedded(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final float tickDelta,
        final SplitMapLayout layout
    ) {
        updateKeyboard(embeddedFrame(layout));
        final MapFrameContext frame = embeddedFrame(layout);
        final boolean pointerInside = layout.containsMap(mouseX, mouseY);
        final int mapMouseX = pointerInside ? mouseX : (int) layout.mapCenterX();
        final int mapMouseY = pointerInside ? mouseY : (int) layout.mapCenterY();
        renderContents(draw, mapMouseX, mapMouseY, tickDelta, frame);
    }

    boolean renderEmbeddedPanelBlur(final GuiDraw draw, final SplitMapLayout layout) {
        if (!companion.worldMapAllowed()) {
            return false;
        }
        return embeddedBlur.render(
            draw, this.client, layout, matrices -> renderEmbeddedBackdrop(matrices, layout)
        );
    }

    private void renderEmbeddedBackdrop(
        final MatrixStack matrices,
        final SplitMapLayout layout
    ) {
        final MapFrameContext frame = embeddedFrame(layout);
        GuiShapes.fillRect(
            matrices, 0, 0, frame.viewportWidth(), frame.viewportHeight(), BACKGROUND_COLOR
        );
        // Same frame as the embedded map's join, so uploads only - never a second roll.
        viewTextures().syncUploads();
        drawTiles(matrices, false, frame);
    }

    void panEmbedded(final double deltaX, final double deltaY) {
        camera.panByScreenDelta(deltaX, deltaY, width, height, false);
    }

    boolean zoomEmbedded(
        final double mouseX,
        final double mouseY,
        final double amount,
        final SplitMapLayout layout
    ) {
        final double oldScale = camera.scale();
        final double newScale = config.clampFullscreenMapScale(
            oldScale * (amount > 0 ? 1.0 / ZOOM_STEP : ZOOM_STEP)
        );
        if (newScale == oldScale) {
            return true;
        }
        // Anchor through the same rendered frame the embedded pass draws with, then translate
        // the shifted result back into the persistent (unshifted) camera center.
        final MapFrameContext frame = embeddedFrame(layout);
        final MapProjection.WorldPoint anchored = frame.projection().zoomAnchoredCenter(
            mouseX, mouseY, frame.viewportWidth() / 2.0, frame.viewportHeight() / 2.0, newScale
        );
        final double shift = layout.mapRenderWidth() / 2.0 - layout.mapCenterX();
        camera.setCenter(anchored.x() - shift * newScale, anchored.z());
        camera.setScale(newScale);
        return true;
    }

    @Override
    protected void renderContents(final GuiDraw draw, final int mouseX, final int mouseY, final float tickDelta) {
        updateKeyboard(currentFrameContext());
        renderContents(draw, mouseX, mouseY, tickDelta, currentFrameContext());
    }

    private void renderContents(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final float tickDelta,
        final MapFrameContext frame
    ) {
        if (!companion.worldMapAllowed()) {
            return;
        }
        final MatrixStack matrices = draw.matrices();
        applyToolGroupFlight();
        final TileService visibleTiles = viewTiles();
        if (mapBrowser.browsing()) {
            mapBrowser.textures().beginFrame();
        } else {
            // Once per frame; where the HUD owner is skipped (a hidden GUI on 26.1+) this call rolls and relights.
            textures.joinFrame();
        }
        visibleTiles.setViewpoint((int) Math.floor(frame.centerX()), (int) Math.floor(frame.centerZ()));
        predictionTiles.setViewpoint((int) Math.floor(frame.centerX()), (int) Math.floor(frame.centerZ()));
        // This screen owns radarViewRange while it's open (MinimapHudRenderer stops writing it -
        // see its render() javadoc).
        final Optional<PlayerView> radarObserver = viewingLiveSession()
            ? gameBridge.viewpoint(tickDelta)
            : Optional.empty();
        if (radarObserver.isPresent()) {
            final PlayerView observer = radarObserver.get();
            if (isDrapedProjection(frame.projection())) {
                final MapProjection.WorldBlockBounds wb =
                    frame.projection().visibleWorldBlockBounds(-64, 320);
                final double farthestX = Math.max(
                    Math.abs(wb.minX() - observer.x()), Math.abs(wb.maxX() - observer.x())
                );
                final double farthestZ = Math.max(
                    Math.abs(wb.minZ() - observer.z()), Math.abs(wb.maxZ() - observer.z())
                );
                radarViewRange.set(Math.hypot(farthestX, farthestZ));
            } else {
                radarViewRange.setForAxisAlignedViewport(
                    observer.x(), observer.z(), frame.centerX(), frame.centerZ(),
                    frame.viewportWidth(), frame.viewportHeight(), frame.scale()
                );
            }
        } else {
            radarViewRange.set(0);
        }

        GuiShapes.fillRect(
            matrices, 0, 0, frame.viewportWidth(), frame.viewportHeight(), BACKGROUND_COLOR
        );
        drawTiles(matrices, true, frame);
        if (timeline != null) {
            drawChunkGrid(matrices, mouseX, mouseY, frame);
            infoLabels.drawDimensionLabel(draw);
            infoLabels.drawScaleLabel(draw, frame);
            timeline.draw(draw, mouseX, mouseY);
            return;
        }
        if (!frame.embeddedSplitPass() && !exportControls.selecting()) {
            loadedRange.draw(matrices, frame, config, predictionTiles);
        }
        if (frame.loadStateMode()) {
            loadStateOverlay.drawChunkLoadStateOverlay(
                draw, frame, config, chunkLoadStates, font(),
                companion.serverViewDistance(), gameBridge.session()
            );
        } else if (timingOverlay.enabled()) {
            timingOverlay.drawCells(draw, frame);
        }
        drawChunkGrid(matrices, mouseX, mouseY, frame);
        drawPlayerTrail(matrices, frame);
        annotations.drawAnnotations(draw, mouseX, mouseY, frame);
        drawStructures(draw, mouseX, mouseY, frame);
        drawPortals(draw, mouseX, mouseY, frame);
        MapNavigationOverlay.draw(
            draw, mouseX, mouseY, frame, font(), companion.waypointsAllowed(),
            this::mapOverlayIntersectsUi
        );
        drawRadar(draw, tickDelta, mouseX, mouseY, frame);

        mapPhotoMarkers.beginFrame(frame.viewportWidth(), frame.viewportHeight());
        waypointPhotoOverlay.beginFrame(viewingLiveWorld() && gameBridge.session().active() ? viewSession().world() : null);
        screenshotOverlay.draw(draw, this, mapPhotoMarkers, this.textRenderer, frame, mouseX, mouseY);
        drawWaypoints(draw, mouseX, mouseY, radarObserver, frame);
        drawCustomMarkers(draw, frame);
        drawCameraMarker(matrices, radarObserver, frame);
        drawPlayerMarker(matrices, tickDelta, frame);
        drawRegionSelection(draw, mouseX, mouseY, frame);
        annotations.drawMeasureOverlay(draw, mouseX, mouseY, frame);
        exportControls.drawExportSelection(draw, mouseX, mouseY, frame);
        infoLabels.drawDimensionLabel(draw);
        infoLabels.drawLayerLabel(draw);
        infoLabels.drawPredictionLabel(draw);
        infoLabels.drawServerSyncLabel(draw);
        if (loadStateOverlay.showLevels(frame, config, chunkLoadStates)) {
            loadStateOverlay.drawChunkLoadStateLegend(draw, frame, config, chunkLoadStates, font());
        } else if (timingOverlay.enabled()) {
            timingOverlay.drawBanner(draw, frame);
        }
        infoLabels.drawScaleLabel(draw, frame);
        infoLabels.drawCursorCoords(draw, mouseX, mouseY, frame);
        infoLabels.drawUpdateBadge(draw, frame);
        if (!frame.embeddedSplitPass() && !mapBrowser.browsing() && !exportControls.selecting()
            && isDrapedProjection(frame.projection())) {
            infoLabels.drawObliqueTickLockNotice(draw, frame, timingOverlay.enabled() || frame.loadStateMode());
        }
        if (!frame.embeddedSplitPass() && !exportControls.selecting() && compassFrame != null) {
            final MapProjection compassProj = frame.projection();
            if (compassProj.isFreeOrbit3d()) {
                final float northDeg = projectedDirectionDegrees(
                    compassProj, frame.centerX(), compassProj.centerY(), frame.centerZ(), 0.0, -1.0
                );
                MapCompass.draw(compassFrame, northDeg, this.client, draw, font());
            } else {
                MapCompass.draw(compassFrame, this.client, draw, font());
            }
        }
        locationMenu.drawLocationMenu(draw);
    }


    /**
     * Right-drag region selection: a chunk-snapped rectangle with the covered chunk and block
     * sizes labeled at its center. The rectangle stays highlighted after release until the next
     * input anywhere on this screen clears {@link #regionSelection}.
     */
    private void drawRegionSelection(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        final MapExportBounds bounds;
        if (regionSelectDragging) {
            final MapProjection.WorldPoint cursor =
                frame.projection().screenToWorldAtReferenceY(mouseX, mouseY);
            final int cursorX = (int) Math.floor(cursor.x());
            final int cursorZ = (int) Math.floor(cursor.z());
            bounds = ChunkSelectionMath.betweenBlocks(
                regionSelectAnchorX, regionSelectAnchorZ, cursorX, cursorZ
            );
        } else if (regionSelection != null) {
            bounds = regionSelection;
        } else {
            return;
        }
        final MapProjection projection = frame.projection();
        final float[] rect = projectWorldRectBoundsAtY(
            projection,
            bounds.minX(), bounds.minZ(),
            (long) bounds.maxX() + 1L, (long) bounds.maxZ() + 1L,
            projection.centerY()
        );
        final float left = rect[0];
        final float top = rect[1];
        final float right = rect[2];
        final float bottom = rect[3];
        final MatrixStack matrices = draw.matrices();
        GuiShapes.fillRect(matrices, left, top, right - left, bottom - top, REGION_SELECT_FILL);
        GuiShapes.fillRect(matrices, left, top, right - left, 1f, REGION_SELECT_BORDER);
        GuiShapes.fillRect(matrices, left, bottom - 1f, right - left, 1f, REGION_SELECT_BORDER);
        GuiShapes.fillRect(matrices, left, top, 1f, bottom - top, REGION_SELECT_BORDER);
        GuiShapes.fillRect(matrices, right - 1f, top, 1f, bottom - top, REGION_SELECT_BORDER);
        drawRegionSelectionLabel(
            draw, (left + right) / 2.0, (top + bottom) / 2.0, bounds, frame
        );
    }

    private void drawRegionSelectionLabel(
        final GuiDraw draw,
        final double x,
        final double y,
        final MapExportBounds bounds,
        final MapFrameContext frame
    ) {
        final String chunks = Texts.translatable(
            "confluxmap.map.selection.chunks",
            String.valueOf(ChunkSelectionMath.chunksAcrossX(bounds)),
            String.valueOf(ChunkSelectionMath.chunksAcrossZ(bounds))
        ).getString();
        final String blocks = Texts.translatable(
            "confluxmap.map.selection.blocks",
            String.valueOf(bounds.blockWidth()),
            String.valueOf(bounds.blockHeight())
        ).getString();
        final int chunksWidth = this.textRenderer.getWidth(chunks);
        final int blocksWidth = this.textRenderer.getWidth(blocks);
        final int textWidth = Math.max(chunksWidth, blocksWidth);
        final int fontHeight = this.textRenderer.fontHeight;
        final int plateWidth = textWidth + REGION_SELECT_LABEL_PADDING * 2;
        final int plateHeight = fontHeight * 2 + REGION_SELECT_LABEL_LINE_GAP + REGION_SELECT_LABEL_PADDING * 2;
        final float plateLeft = (float) (x - plateWidth / 2.0);
        final float plateTop = (float) (y - plateHeight / 2.0);
        if (plateLeft < 0.0f || plateTop < 0.0f
            || plateLeft + plateWidth > frame.viewportWidth()
            || plateTop + plateHeight > frame.viewportHeight()) {
            return;
        }
        if (mapOverlayIntersectsUi(
            plateLeft, plateTop, plateLeft + plateWidth, plateTop + plateHeight
        )) {
            return;
        }
        GuiShapes.fillRect(
            draw.matrices(),
            plateLeft,
            plateTop,
            plateWidth,
            plateHeight,
            REGION_SELECT_LABEL_BACKGROUND
        );
        draw.drawTextWithShadow(
            this.textRenderer,
            chunks,
            plateLeft + REGION_SELECT_LABEL_PADDING + (textWidth - chunksWidth) / 2.0f,
            plateTop + REGION_SELECT_LABEL_PADDING,
            TEXT_COLOR
        );
        draw.drawTextWithShadow(
            this.textRenderer,
            blocks,
            plateLeft + REGION_SELECT_LABEL_PADDING + (textWidth - blocksWidth) / 2.0f,
            plateTop + REGION_SELECT_LABEL_PADDING + fontHeight + REGION_SELECT_LABEL_LINE_GAP,
            TEXT_COLOR
        );
    }

    private void drawPlayerTrail(final MatrixStack matrices, final MapFrameContext frame) {
        if (!config.playerTrailEnabled || !viewingLiveSession()) {
            return;
        }
        if (isDrapedProjection(frame.projection())) {
            final MapProjection proj = frame.projection();
            final long nowNanos = System.nanoTime();
            final long retentionNanos = java.util.concurrent.TimeUnit.SECONDS.toNanos(
                config.playerTrailDurationSeconds
            );
            final List<PlayerTrail.Sample> samples = playerTrail.snapshot(nowNanos, retentionNanos);
            final int dotSize = config.playerTrailDotSize;
            final float half = dotSize / 2f;
            final List<GuiShapes.ColoredRect> dots = new ArrayList<>(samples.size());
            for (final PlayerTrail.Sample sample : samples) {
                final MapProjection.ScreenPoint pt = proj.project(
                    sample.x(), frame.groundYOrRef(sample.x(), sample.z()), sample.z()
                );
                if (pt.x() < -half || pt.x() > frame.viewportWidth() + half
                    || pt.y() < -half || pt.y() > frame.viewportHeight() + half) {
                    continue;
                }
                final long ageNanos = Math.max(0L, nowNanos - sample.recordedAtNanos());
                final double remaining = Math.max(0.0, 1.0 - ageNanos / (double) retentionNanos);
                final int alpha = Math.max(1, (int) Math.round(220.0 * remaining));
                dots.add(new GuiShapes.ColoredRect(
                    pt.x() - half, pt.y() - half, dotSize, dotSize, (alpha << 24) | 0x00EF4444
                ));
            }
            GuiShapes.fillRectsPreservingDestinationAlpha(matrices, dots);
            return;
        }
        PlayerTrailRenderer.draw(
            matrices,
            playerTrail,
            new PlayerTrailProjection(
                frame.centerX(), frame.centerZ(),
                frame.viewportWidth() / 2.0, frame.viewportHeight() / 2.0,
                frame.scale(), 0.0, frame.viewportWidth(), frame.viewportHeight()
            ),
            config.playerTrailDurationSeconds,
            config.playerTrailDotSize,
            1f
        );
    }


    FullscreenDisplayMode displayMode() {
        if (timeline != null) return FullscreenDisplayMode.TERRAIN;
        if (config.fullscreenDisplayMode == FullscreenDisplayMode.CHUNK_LOAD_STATE
            && !viewingLiveSession()) {
            return FullscreenDisplayMode.TERRAIN;
        }
        if (config.fullscreenDisplayMode == FullscreenDisplayMode.BIOME
            && !companion.biomeMapAllowed()) {
            return FullscreenDisplayMode.TERRAIN;
        }
        return config.fullscreenDisplayMode;
    }

    boolean loadStateMode() {
        return displayMode() == FullscreenDisplayMode.CHUNK_LOAD_STATE;
    }

    boolean biomeMode() {
        return displayMode() == FullscreenDisplayMode.BIOME;
    }

    private Text displayModeTooltip() {
        final String valueKey = switch (displayMode()) {
            case TERRAIN -> "confluxmap.map.display_mode.terrain";
            case CHUNK_LOAD_STATE -> "confluxmap.map.display_mode.chunk_load_state";
            case BIOME -> "confluxmap.map.display_mode.biome";
        };
        final Text currentMode = Texts.translatable(
            "confluxmap.map.display_mode",
            Texts.translatable(valueKey).getString()
        );
        return companion.biomeMapAllowed()
            ? currentMode
            : Texts.translatable(
                "confluxmap.map.display_mode.biome_disabled_by_server",
                currentMode.getString()
            );
    }

    private void refreshDisplayModeButton() {
        if (displayModeButton == null) {
            return;
        }
        displayModeButton.setMessage(displayModeTooltip());
        displayModeButton.active = true;
    }





    @Override
    protected void renderAfterWidgets(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final float tickDelta
    ) {
        locationMenu.drawHotkeyHints(draw);
        selectors.renderTargetDropdown(draw, mouseX, mouseY);
        if (timeline != null) return;
        if (!isClosing() && !locationMenu.isOpen() && !selectors.dropdownOpen() && !mapPointerPress
            && !annotations.isColorMenuOpen() && !annotations.isMeasureMode() && !exportControls.selecting()) {
            boolean waypointCard = waypointHover.draw(this, draw, this.textRenderer, waypointPhotoOverlay,
                mapPhotoMarkers, width, height, mouseX, mouseY);
            if (mapPhotoMarkers.drawHover(draw, this.textRenderer, mouseX, mouseY) || waypointCard) return;
        } else {
            waypointHover.clear();
        }
        final Text annotationTooltip = annotations.hoveredAnnotationTooltip();
        final Text locationActionTooltip = locationMenu.hoveredLocationActionTooltip();
        final Text tooltip;
        if (displayModeButton != null && Widgets.isHoveredOrFocused(displayModeButton)) {
            tooltip = displayModeTooltip();
        } else if (localVisibilityButton != null && Widgets.isHoveredOrFocused(localVisibilityButton)) {
            tooltip = visibilityTooltip(true);
        } else if (sharedVisibilityButton != null && Widgets.isHoveredOrFocused(sharedVisibilityButton)) {
            tooltip = sharedAvailability.disabledByServer()
                ? Texts.translatable("confluxmap.shared_waypoints.disabled_by_server")
                : sharedVisibilityButton.active
                    ? visibilityTooltip(false)
                    : Texts.translatable("confluxmap.map.waypoints.shared.unavailable");
        } else if (structureVisibilityButton != null && Widgets.isHoveredOrFocused(structureVisibilityButton)) {
            tooltip = layerTooltip("structures", config.predictionShowStructures);
        } else if (screenshotVisibilityButton != null && Widgets.isHoveredOrFocused(screenshotVisibilityButton)) {
            tooltip = screenshotVisibilityButton.getMessage();
        } else if (netherPortalVisibilityButton != null && Widgets.isHoveredOrFocused(netherPortalVisibilityButton)) {
            tooltip = netherPortalVisibilityButton.getMessage();
        } else if (endGatewayVisibilityButton != null && Widgets.isHoveredOrFocused(endGatewayVisibilityButton)) {
            tooltip = endGatewayVisibilityButton.getMessage();
        } else if (manageWaypointsButton != null && Widgets.isHoveredOrFocused(manageWaypointsButton)) {
            tooltip = Texts.translatable("confluxmap.map.waypoints.manage.tooltip");
        } else if (locationMenu.locationActionHeightUnavailable()) {
            tooltip = Texts.translatable("confluxmap.map.location_menu.height_unavailable");
        } else if (locationMenu.teleportUnavailableTooltip() != null) {
            tooltip = locationMenu.teleportUnavailableTooltip();
        } else if (locationActionTooltip != null) {
            tooltip = locationActionTooltip;
        } else if (structureSearchButton != null && Widgets.isHoveredOrFocused(structureSearchButton)) {
            tooltip = Texts.translatable(
                structureSearchButton.active
                    ? "confluxmap.map.search.tooltip"
                    : "confluxmap.map.search.unavailable"
            );
        } else if (annotationTooltip != null) {
            tooltip = annotationTooltip;
        } else if (hoveredStructure != null) {
            final Text baseTip = Texts.translatable(
                hoveredStructure.state() == StructureIndex.State.VERIFIED
                    ? "confluxmap.map.structure.verified_tooltip"
                    : "confluxmap.map.structure.candidate_tooltip",
                Texts.translatable(hoveredStructure.translationKey()).getString(),
                hoveredStructure.blockX(),
                hoveredStructure.blockZ()
            );
            if (isObliqueMode()) {
                final StructureDepthEstimator.DepthPin pin =
                    StructureDepthEstimator.estimate(hoveredStructure.type());
                tooltip = pin.subterranean()
                    ? Texts.literal(baseTip.getString() + " · "
                        + Texts.translatable(
                            "confluxmap.map.oblique.depth_estimated", pin.rangeLabel()
                        ).getString())
                    : baseTip;
            } else {
                tooltip = baseTip;
            }
        } else {
            return;
        }
        draw.drawTooltip(this, this.textRenderer, tooltip, mouseX, mouseY);
    }




    record AnnotationToolbarBounds(int x, int y, int width, int height) {
        boolean contains(final double mouseX, final double mouseY) {
            return mouseX >= x && mouseX <= x + width && mouseY >= y && mouseY <= y + height;
        }
    }

    final class MapIconButton extends ButtonWidget implements SelfFadingWidget {
        private Identifier icon;
        private boolean selected;

        MapIconButton(
            final int x,
            final int y,
            final Identifier icon,
            final ButtonWidget.PressAction onPress
        ) {
            this(x, y, CONTROL_SIZE, icon, Texts.literal(""), onPress);
        }

        MapIconButton(
            final int x,
            final int y,
            final Identifier icon,
            final net.minecraft.text.Text message,
            final ButtonWidget.PressAction onPress
        ) {
            this(x, y, CONTROL_SIZE, icon, message, onPress);
        }

        MapIconButton(
            final int x,
            final int y,
            final int size,
            final Identifier icon,
            final net.minecraft.text.Text message,
            final ButtonWidget.PressAction onPress
        ) {
            //#if MC>=12111
            //$$ super(
            //$$     x, y, size, size, message,
            //$$     onPress, ButtonWidget.DEFAULT_NARRATION_SUPPLIER
            //$$ );
            //#elseif MC>=11904
            //$$ super(x, y, size, size, message, onPress, ButtonWidget.DEFAULT_NARRATION_SUPPLIER);
            //#else
            super(x, y, size, size, message, onPress);
            //#endif
            this.icon = icon;
        }

        void setSelected(final boolean selected) {
            this.selected = selected;
        }

        void setIcon(final Identifier icon) {
            this.icon = icon;
        }

        /**
         * Draws the vanilla button background with a four-quadrant slice instead of calling
         * {@code super.renderButton}. The vanilla two-slice draw hardcodes the 20px-tall
         * widgets.png strip, so the 22px waypoint variant samples 2px into the next state's strip
         * and its bottom border lands 2px above the real button bounds. The annotation variant
         * reuses this path at the vanilla 20px size so both icon-button groups stay consistent.
         */
        @Override
        //#if MC>=260400
        //$$ protected void extractContents(final GuiGraphicsExtractor context) {
        //$$     extractDefaultSprite(context);
        //$$     drawContents(GuiDraw.of(context), Widgets.x(this), Widgets.y(this));
        //$$ }
        //#elseif MC>=260100
        //$$ protected void extractContents(
        //$$     final GuiGraphicsExtractor context,
        //$$     final int mouseX,
        //$$     final int mouseY,
        //$$     final float delta
        //$$ ) {
        //$$     extractDefaultSprite(context);
        //$$     drawContents(GuiDraw.of(context), Widgets.x(this), Widgets.y(this));
        //$$ }
        //#elseif MC>=12111
        //$$ protected void drawIcon(
        //$$     final DrawContext context,
        //$$     final int mouseX,
        //$$     final int mouseY,
        //$$     final float delta
        //$$ ) {
        //$$     drawButton(context);
        //$$     drawContents(GuiDraw.of(context), Widgets.x(this), Widgets.y(this));
        //$$ }
        //#elseif MC>=12108
        //$$ protected void renderWidget(
        //$$     final DrawContext context,
        //$$     final int mouseX,
        //$$     final int mouseY,
        //$$     final float delta
        //$$ ) {
        //$$     final int x = Widgets.x(this);
        //$$     final int y = Widgets.y(this);
        //$$     final Identifier background = !active
        //$$         ? Ids.of("widget/button_disabled")
        //$$         : Widgets.isHoveredOrFocused(this) ? Ids.of("widget/button_highlighted") : Ids.of("widget/button");
        //$$     context.drawGuiTexture(
        //$$         RenderPipelines.GUI_TEXTURED,
        //$$         background,
        //$$         x,
        //$$         y,
        //$$         getWidth(),
        //$$         getHeight(),
        //$$         ((int) (alpha * GuiShapes.revealAlpha() * 255.0f) << 24) | 0x00FFFFFF
        //$$     );
        //$$     drawContents(GuiDraw.of(context), x, y);
        //$$ }
        //#elseif MC>=12103
        //$$ protected void renderWidget(
        //$$     final DrawContext context,
        //$$     final int mouseX,
        //$$     final int mouseY,
        //$$     final float delta
        //$$ ) {
        //$$     final int x = Widgets.x(this);
        //$$     final int y = Widgets.y(this);
        //$$     final Identifier background = !active
        //$$         ? Ids.of("widget/button_disabled")
        //$$         : Widgets.isHoveredOrFocused(this) ? Ids.of("widget/button_highlighted") : Ids.of("widget/button");
        //$$     context.drawGuiTexture(
        //$$         RenderLayer::getGuiTextured,
        //$$         background,
        //$$         x,
        //$$         y,
        //$$         getWidth(),
        //$$         getHeight(),
        //$$         ((int) (alpha * GuiShapes.revealAlpha() * 255.0f) << 24) | 0x00FFFFFF
        //$$     );
        //$$     context.draw();
        //$$     drawContents(GuiDraw.of(context), x, y);
        //$$ }
        //#elseif MC>=12002
        //$$ protected void renderWidget(
        //$$     final DrawContext context,
        //$$     final int mouseX,
        //$$     final int mouseY,
        //$$     final float delta
        //$$ ) {
        //$$     final int x = Widgets.x(this);
        //$$     final int y = Widgets.y(this);
        //$$     final Identifier background = !active
        //$$         ? Ids.of("widget/button_disabled")
        //$$         : Widgets.isHoveredOrFocused(this) ? Ids.of("widget/button_highlighted") : Ids.of("widget/button");
        //$$     context.setShaderColor(1.0f, 1.0f, 1.0f, alpha * GuiShapes.revealAlpha());
        //$$     context.drawGuiTexture(background, x, y, getWidth(), getHeight());
        //$$     context.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        //$$     context.draw();
        //$$     drawContents(GuiDraw.of(context), x, y);
        //$$ }
        //#elseif MC>=12000
        //$$ protected void renderButton(
        //$$     final DrawContext context,
        //$$     final int mouseX,
        //$$     final int mouseY,
        //$$     final float delta
        //$$ ) {
        //$$     context.setShaderColor(1.0f, 1.0f, 1.0f, alpha * GuiShapes.revealAlpha());
        //$$     final int v = 46 + (!active ? 0 : Widgets.isHoveredOrFocused(this) ? 2 : 1) * 20;
        //$$     final int x = Widgets.x(this);
        //$$     final int y = Widgets.y(this);
        //$$     final int leftW = getWidth() / 2;
        //$$     final int rightW = getWidth() - leftW;
        //$$     final int topH = getHeight() / 2;
        //$$     final int bottomH = getHeight() - topH;
        //$$     context.drawTexture(WIDGETS_TEXTURE, x, y, 0, v, leftW, topH);
        //$$     context.drawTexture(WIDGETS_TEXTURE, x + leftW, y, 200 - rightW, v, rightW, topH);
        //$$     context.drawTexture(WIDGETS_TEXTURE, x, y + topH, 0, v + 20 - bottomH, leftW, bottomH);
        //$$     context.drawTexture(
        //$$         WIDGETS_TEXTURE, x + leftW, y + topH,
        //$$         200 - rightW, v + 20 - bottomH, rightW, bottomH
        //$$     );
        //$$     context.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        //$$     context.draw();
        //$$     drawContents(GuiDraw.of(context), x, y);
        //$$ }
        //#else
        public void renderButton(
            final MatrixStack matrices,
            final int mouseX,
            final int mouseY,
            final float delta
        ) {
            RenderSystem.setShader(GameRenderer::getPositionTexShader);
            RenderSystem.setShaderTexture(0, WIDGETS_TEXTURE);
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, alpha * GuiShapes.revealAlpha());
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.enableDepthTest();
            final int v = 46 + getYImage(isHovered()) * 20;
            final int x = Widgets.x(this);
            final int y = Widgets.y(this);
            final int leftW = getWidth() / 2;
            final int rightW = getWidth() - leftW;
            final int topH = getHeight() / 2;
            final int bottomH = getHeight() - topH;
            drawTexture(matrices, x, y, 0, v, leftW, topH);
            drawTexture(matrices, x + leftW, y, 200 - rightW, v, rightW, topH);
            drawTexture(matrices, x, y + topH, 0, v + 20 - bottomH, leftW, bottomH);
            drawTexture(matrices, x + leftW, y + topH, 200 - rightW, v + 20 - bottomH, rightW, bottomH);
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            drawContents(GuiDraw.of(matrices), x, y);
        }
        //#endif

        private void drawContents(final GuiDraw draw, final int x, final int y) {
            final MatrixStack matrices = draw.matrices();
            final UiIcon resolvedIcon = uiTheme.icon(icon);
            final MapIconButtonVisualState visual = MapIconButtonVisualState.of(
                active, selected, Widgets.isHoveredOrFocused(this), resolvedIcon.colorMode(),
                uiTheme.useVanillaButtonStyle()
            );
            // The tool-group reveal fades buttons through the widget alpha; the vanilla
            // texture paths above fold it in, these custom surfaces scale it themselves,
            // and a screen-level reveal frame multiplies the shape layer on top of both.
            // alpha is 1 outside reveals, so the steady state keeps its exact colors.
            final int background = alpha == 1.0f
                ? visual.background()
                : Argb.scaleAlpha(visual.background(), alpha);
            final int border = alpha == 1.0f
                ? visual.border()
                : Argb.scaleAlpha(visual.border(), alpha);
            final int iconTint = alpha == 1.0f
                ? visual.iconTint()
                : Argb.scaleAlpha(visual.iconTint(), alpha);
            if (background != 0) {
                GuiShapes.fillRect(matrices, x, y, getWidth(), getHeight(), background);
            }
            if (border != 0) {
                GuiShapes.fillRect(matrices, x, y, getWidth(), 1, border);
                GuiShapes.fillRect(matrices, x, y + getHeight() - 1, getWidth(), 1, border);
                GuiShapes.fillRect(matrices, x, y, 1, getHeight(), border);
                GuiShapes.fillRect(matrices, x + getWidth() - 1, y, 1, getHeight(), border);
            }
            final int iconX = x + (getWidth() - CONTROL_ICON_SIZE) / 2;
            final int iconY = y + (getHeight() - CONTROL_ICON_SIZE) / 2;
            final UiTextureRegion texture = resolvedIcon.region();
            TextureBinds.bindTexture(MinecraftClient.getInstance(), texture.texture());
            GuiShapes.drawTintedQuad(
                matrices,
                iconX,
                iconY,
                CONTROL_ICON_SIZE,
                CONTROL_ICON_SIZE,
                texture.u0(),
                texture.v0(),
                texture.u1(),
                texture.v1(),
                iconTint
            );
        }
    }

    MapCameraState camera() {
        return camera;
    }

    CpuObliqueBackend.FrameStats obliqueFrameStats() {
        return obliqueBackend.lastStats();
    }

    double centerX() {
        return camera.centerX();
    }

    double centerZ() {
        return camera.centerZ();
    }

    double scale() {
        return camera.scale();
    }

    /** Immutable frame for the regular fullscreen viewport. */
    MapFrameContext currentFrameContext() {
        return buildFrame(camera.centerX(), camera.centerZ(), width, height, false, null);
    }

    /** Immutable frame for an alternate fullscreen-sized backdrop (coordinate jump dialog). */
    private MapFrameContext frameForViewport(final int viewportWidth, final int viewportHeight) {
        return buildFrame(camera.centerX(), camera.centerZ(), viewportWidth, viewportHeight, false, null);
    }

    /**
     * Immutable frame for a split-map pane: the render center is shifted into the pane rect
     * and the viewport covers the full render width, with the persistent camera untouched.
     */
    private MapFrameContext embeddedFrame(final SplitMapLayout layout) {
        return buildFrame(
            layout.renderCenterX(camera.centerX(), camera.scale()),
            camera.centerZ(),
            layout.mapRenderWidth(),
            layout.mapHeight(),
            true,
            layout
        );
    }

    private MapFrameContext buildFrame(
        final double frameCenterX,
        final double frameCenterZ,
        final int viewportWidth,
        final int viewportHeight,
        final boolean embeddedSplitPass,
        final SplitMapLayout splitLayout
    ) {
        final FullscreenDisplayMode mode = displayMode();
        // 2.5D only on the live fullscreen pass: embedded split panes, archived/timeline
        // snapshots and biome mode fall back to 2D without clearing the stored preference.
        camera.setGpuFallbackActive(obliqueBackend.isGpuDisabled());
        final boolean obliqueActive = obliqueTiles != null
            && camera.obliqueMode()
            && !embeddedSplitPass
            && !mapBrowser.browsing()
            && timeline == null
            && mode != FullscreenDisplayMode.BIOME;
        if (!embeddedSplitPass) {
            camera.updateAuto2dTransition(obliqueActive && camera.full3dMode(), System.nanoTime());
            if (camera.isAuto2dSettled()) {
                if (!auto2dPausedMeshFeed) {
                    auto2dPausedMeshFeed = true;
                    final ObliqueM2MeshFeed feed = obliqueMeshFeed;
                    if (feed != null) {
                        feed.pauseAsyncBuilds();
                    }
                }
            } else {
                auto2dPausedMeshFeed = false;
            }
        }
        final FreeOrbitProjection freeOrbit = obliqueActive && camera.full3dMode()
            ? camera.buildFreeOrbitProjection(
                frameCenterX, frameCenterZ, viewportWidth, viewportHeight
            )
            : null;
        final MapProjection frameProjection = freeOrbit != null
            ? MapProjection.freeOrbit3d(freeOrbit.camera())
            : camera.projection(
                obliqueActive, frameCenterX, frameCenterZ, viewportWidth, viewportHeight
            );
        return new MapFrameContext(
            frameProjection,
            viewportWidth,
            viewportHeight,
            frameCenterX,
            frameCenterZ,
            camera.scale(),
            TileMath.lodForScale(camera.scale(), config.mapQuality),
            embeddedSplitPass,
            mapBrowser.browsing(),
            timeline != null,
            viewSession(),
            viewLayer(),
            mode,
            this::groundYOrRef,
            (mouseX, mouseY) -> cursorPickHit(mouseX, mouseY, freeOrbit),
            targetAccess,
            splitLayout,
            freeOrbit
        );
    }

    /**
     * Publishes the Full 3D viewport's conservative world-region bounds as the shared oblique
     * eviction pin. The GPU full-3D path consumes live column views directly rather than Lite
     * oblique tiles, so an empty tile-demand rect is used (its padded ring also contains no
     * tiles) while the region pin keeps visible regions resident in {@code RegionDiskCache}.
     */
    private void publishFullOrbitViewport(
        final MapFrameContext frame,
        final FreeOrbitProjection freeOrbit
    ) {
        final MapProjection projection = frame.projection();
        final MapProjection.WorldBlockBounds visible = projection.visibleWorldBlockBounds(
            FULL3D_TERRAIN_MIN_Y, FULL3D_TERRAIN_MAX_Y
        );
        final ViewportPinRegistry.RegionBounds regionBounds = new ViewportPinRegistry.RegionBounds(
            frame.viewLayer().type(),
            Math.floorDiv(visible.minX(), 256) - 1,
            Math.floorDiv(visible.maxX(), 256) + 1,
            Math.floorDiv(visible.minZ(), 256) - 1,
            Math.floorDiv(visible.maxZ(), 256) + 1
        );
        final int lod = CpuObliqueBackend.selectObliqueLod(
            projection.blocksPerPixel(), config.mapQuality
        );
        obliqueTiles.setViewport(
            frame.viewLayer(),
            projection.yaw(),
            lod,
            1, -2, 1, -2,
            (float) freeOrbit.camera().centerX(),
            (float) freeOrbit.camera().centerZ(),
            List.of(),
            regionBounds
        );
    }

    int currentLod() {
        return TileMath.lodForScale(camera.scale(), this.config.mapQuality);
    }

    /**
     * Test hook: snaps the view scale to an exact blocks-per-screen-pixel value, clamped to the
     * same bounds as user zooming, so a gametest can pin the displayed LOD precisely; the next
     * rendered frame reports the matching viewport to {@code PredictionTileService}.
     */
    public void setScaleForTest(final double blocksPerPixel) {
        camera.setScale(config.clampFullscreenMapScale(blocksPerPixel));
    }

    /** Test hook: the plan the most recent {@code drawTiles} pass drew from; do not mutate it. */
    public FramePlanner.FramePlan<TileKey> lastPlanForTest() {
        return lastPlanForTest;
    }

    FullscreenMapBrowseService.Target viewTarget() {
        final SessionGuard.Session session = viewSession();
        return new FullscreenMapBrowseService.Target(session.world(), session.dimension());
    }

    void showTimelineNode(final Long timestamp) {
        mapBrowser.select(viewTarget(), gameBridge.session(), timestamp);
        tiles.clearViewport();
        predictionTiles.clearViewport();
        ConfluxMapClient.get().mapSyncClient().clearViewport();
    }

    void selectViewTarget(final FullscreenMapBrowseService.Target target) {
        final SessionGuard.Session previous = viewSession();
        final boolean targetChanged = !target.world().equals(previous.world())
            || !target.dimension().equals(previous.dimension());
        if (targetChanged) {
            cancelRegionSelection();
        }
        viewState.rememberScale(previous.dimension(), camera.scale());
        final double previousCenterX = camera.centerX();
        final double previousCenterZ = camera.centerZ();
        final SessionGuard.Session live = gameBridge.session();
        if (!target.world().equals(previous.world())) {
            timeline = null;
        } else if (timeline != null) {
            timeline.onDimensionChanged();
        }
        mapBrowser.select(target, live, timeline == null ? null : timeline.selected());
        final SessionGuard.Session selected = viewSession();
        if (targetChanged) {
            retireExpandedGroupButtons();
            toolPanel.close();
            annotations.resetForTargetChange();
        }
        camera.setCenter(
            DimensionScale.convertHorizontal(previousCenterX, previous.dimension(), selected.dimension()),
            DimensionScale.convertHorizontal(previousCenterZ, previous.dimension(), selected.dimension())
        );
        camera.setScale(config.clampFullscreenMapScale(
            viewState.viewForOpening(
                selected.dimension(), camera.centerX(), camera.centerZ(), DEFAULT_SCALE
            ).scale()
        ));
        if (targetChanged) {
            camera.setObliqueCenterY(sampleCenterGroundY());
        }
        tiles.clearViewport();
        mapBrowser.tiles().clearViewport();
        predictionTiles.clearViewport();
        if (obliqueTiles != null) {
            obliqueTiles.clearViewport();
        }
        resetObliqueMeshFeed();
        obliqueBackend.resetPlanners();
        camera.invalidatePickCache();
        ConfluxMapClient.get().mapSyncClient().clearViewport();
        screenshotOverlay.clear();
        waypointPhotoOverlay.clear();
        waypointHover.clear();
        mapPhotoMarkers.clear();
        timingOverlay.close();
        chunkLoadStates.deactivate();
        loadedRange.clear();
        locationMenu.dismissLocationMenu();
        rebuildWaypointControls();
    }

    private void enterTimeline() {
        toolPanel.close();
        selectors.closeDropdown();
        annotations.resetForTargetChange();
        locationMenu.dismissLocationMenu();
        waypointHover.clear();
        cancelRegionSelection();
        hoveredWaypoint = null;
        timingOverlay.close();
        chunkLoadStates.deactivate();
        loadedRange.clear();
        predictionTiles.clearViewport();
        if (obliqueTiles != null) {
            obliqueTiles.clearViewport();
        }
        ConfluxMapClient.get().mapSyncClient().clearViewport();
        timeline = new MapTimeline(this);
        rebuildWaypointControls();
    }

    void exitTimeline() {
        timeline = null;
        showTimelineNode(null);
        if (isObliqueMode()) {
            camera.setObliqueCenterY(sampleCenterGroundY());
            obliqueBackend.resetPlanners();
            camera.invalidatePickCache();
        }
        rebuildWaypointControls();
    }

    private void cancelRegionSelection() {
        regionSelectPress = false;
        regionSelectDragging = false;
        orbitDragActive = false;
        regionSelection = null;
    }

    SessionGuard.Session viewSession() {
        return mapBrowser.displayedSession(gameBridge.session());
    }

    boolean viewingLiveWorld() {
        return viewSession().world().equals(gameBridge.session().world());
    }

    boolean viewingLiveSession() {
        final SessionGuard.Session viewed = viewSession();
        final SessionGuard.Session live = gameBridge.session();
        return (timeline == null || timeline.selected() == null)
            && viewed.world().equals(live.world()) && viewed.dimension().equals(live.dimension());
    }

    WaypointService viewWaypointService() {
        return viewingLiveWorld() ? waypointService : mapBrowser.waypoints();
    }

    WaypointStore viewWaypointStore() {
        return viewWaypointService().current();
    }

    WaypointRenderCatalog viewWaypointRenderCatalog() {
        return viewingLiveWorld() ? waypointRenderCatalog : archivedWaypointRenderCatalog;
    }

    AnnotationStore viewAnnotationStore() {
        final AnnotationService service = viewingLiveWorld()
            ? annotationService
            : mapBrowser.annotations();
        return service.current();
    }

    /** Fullscreen Nether maps default to the persistent top-of-roof surface, never the cave layer. */
    MapLayer viewLayer() {
        // Timeline snapshots only capture persistent layers, so keep Live and historical nodes on the same layer.
        return FullscreenMapLayerPolicy.select(
            viewSession().dimension(), timeline == null && viewingLiveSession(), layerSelector.current().layer()
        );
    }

    MapWorldService viewMapWorlds() {
        return mapBrowser.browsing() ? mapBrowser.mapWorlds() : mapWorlds;
    }

    TileService viewTiles() {
        return mapBrowser.browsing() ? mapBrowser.tiles() : tiles;
    }

    TileTextureManager viewTextures() {
        return mapBrowser.browsing() ? mapBrowser.textures() : textures;
    }

    /**
     * Draws the real tile grid, and - when a seed-predicted/synchronized plane is available for the
     * current dimension+layer ({@link MapLayer.Type#SURFACE} in the Overworld, {@link
     * MapLayer.Type#NETHER_CEILING} in the Nether, or {@link MapLayer.Type#END_SURFACE} in the End) -
     * the matching selected-source tile drawn afterward. That texture is transparent where local
     * authoritative data is newer, contains synchronized pixels where the server is newer, and
     * falls back to prediction only where neither real source has coverage.
     */
    private void drawTiles(
        final MatrixStack matrices,
        final boolean updateViewport,
        final MapFrameContext frame
    ) {
        if ((frame.projection().isOblique() || frame.freeOrbit() != null) && obliqueTiles != null) {
            final FreeOrbitProjection freeOrbit = frame.freeOrbit();
            final boolean auto2dCrossFade = freeOrbit != null && camera.shouldDraw2dForAuto2d();
            if (auto2dCrossFade) {
                // Warm up and render the North-up 2D tile pyramid underneath while 3D tilts/fades.
                draw2dTileGrid(matrices, updateViewport, frame);
            } else if (updateViewport) {
                tiles.clearViewport();
                predictionTiles.clearViewport();
                ConfluxMapClient.get().mapSyncClient().clearViewport();
                if (!mapBrowser.browsing()) {
                    final int backfillLod = frame.lod();
                    final MapProjection.WorldBlockBounds wb =
                        frame.projection().visibleWorldBlockBounds(-64, 320);
                    ConfluxMapClient.get().mcaBackfillService().reportViewport(
                        frame.viewSession().dimension(), backfillLod,
                        TileMath.blockToTile(wb.minX(), backfillLod),
                        TileMath.blockToTile(wb.maxX(), backfillLod),
                        TileMath.blockToTile(wb.minZ(), backfillLod),
                        TileMath.blockToTile(wb.maxZ(), backfillLod)
                    );
                } else {
                    ConfluxMapClient.get().mcaBackfillService().clearViewport();
                }
            }
            if (updateViewport && freeOrbit != null) {
                publishFullOrbitViewport(frame, freeOrbit);
            }
            final ObliqueMeshFeed meshFeed = freeOrbit != null ? obliqueMeshFeedFor(frame) : null;
            final MapProjection cpuFallbackProjection = camera.buildCpuFallbackProjection(
                frame.centerX(), frame.centerZ(), frame.viewportWidth(), frame.viewportHeight()
            );
            final float opacity = auto2dCrossFade ? camera.full3dCompositeOpacity() : 1.0f;
            obliqueBackend.render(new ObliqueRenderRequest(
                matrices,
                freeOrbit != null ? cpuFallbackProjection : frame.projection(),
                freeOrbit,
                cpuFallbackProjection,
                frame.viewSession(),
                frame.viewLayer(),
                config,
                obliqueTiles,
                viewTextures(),
                obliqueShadowPool,
                meshFeed,
                updateViewport,
                frame.viewportWidth(),
                frame.viewportHeight(),
                BACKGROUND_COLOR,
                opacity
            ));
            camera.setGpuFallbackActive(obliqueBackend.isGpuDisabled());
            return;
        }
        draw2dTileGrid(matrices, updateViewport, frame);
    }

    private void draw2dTileGrid(
        final MatrixStack matrices,
        final boolean updateViewport,
        final MapFrameContext frame
    ) {
        final int lod = frame.lod();
        final double pxPerBlock = 1.0 / frame.scale();
        final TileViewport viewport = TileViewport.covering(
            frame.centerX(), frame.centerZ(), frame.viewportWidth(), frame.viewportHeight(),
            frame.scale(), lod
        );
        final int firstTileX = viewport.minTileX();
        final int lastTileX = viewport.maxTileX();
        final int firstTileZ = viewport.minTileZ();
        final int lastTileZ = viewport.maxTileZ();

        final SessionGuard.Session session = frame.viewSession();
        final MapLayer layer = frame.viewLayer();
        final String layerId = layer.cacheId();
        final boolean biomeMode = frame.biomeMode();
        final boolean predictionActive = predictionActive(layer, session, biomeMode);
        final boolean syncActive = predictionActive(layer, session, false);
        // The padded ring is prefetch. It is ordered *after* this frame's visible tiles have been
        // bound (and therefore requested), so a preload never competes with a tile the user is
        // already looking at for worker slots or upload slots.
        final boolean preloadPaddedRing = updateViewport && predictionActive;
        if (updateViewport) {
            viewTiles().setViewport(layer, lod, firstTileX, lastTileX, firstTileZ, lastTileZ);
            if (!mapBrowser.browsing()) {
                ConfluxMapClient.get().mcaBackfillService().reportViewport(
                    session.dimension(), lod, firstTileX, lastTileX, firstTileZ, lastTileZ
                );
            } else {
                ConfluxMapClient.get().mcaBackfillService().clearViewport();
            }
            if (predictionActive) {
                if (session.dimension().equals(DimensionId.NETHER)) {
                    predictionTiles.setNetherBiomeY(layerSelector.current().pivotY());
                }
                predictionTiles.setViewport(
                    session.dimension(), lod, firstTileX, lastTileX, firstTileZ, lastTileZ
                );
                if (syncActive) {
                    final ChunkViewport mapChunks = ChunkViewport.covering(
                        frame.centerX(), frame.centerZ(),
                        frame.viewportWidth(), frame.viewportHeight(), frame.scale()
                    );
                    final ChunkViewport playerView;
                    if (this.client.player == null) {
                        playerView = null;
                    } else {
                        final int playerChunkX = this.client.player.getBlockPos().getX() >> 4;
                        final int playerChunkZ = this.client.player.getBlockPos().getZ() >> 4;
                        final int advertisedRadius = companion.serverViewDistance();
                        final int radius = advertisedRadius >= 0
                            ? advertisedRadius : MinecraftAccess.viewDistance(this.client);
                        playerView = ChunkViewport.centered(playerChunkX, playerChunkZ, radius);
                    }
                    ConfluxMapClient.get().mapSyncClient().reportViewport(
                        session.dimension(), lod, firstTileX, lastTileX, firstTileZ, lastTileZ,
                        mapChunks, playerView
                    );
                } else {
                    ConfluxMapClient.get().mapSyncClient().clearViewport();
                }
            } else {
                predictionTiles.clearViewport();
                ConfluxMapClient.get().mapSyncClient().clearViewport();
            }
        }

        final TileTextureManager drawTextures = viewTextures();
        final List<TileKey> realSlots = new ArrayList<>();
        final List<TileKey> predictedSlots = predictionActive ? new ArrayList<>() : List.of();
        for (int tileZ = firstTileZ; tileZ <= lastTileZ; tileZ++) {
            for (int tileX = firstTileX; tileX <= lastTileX; tileX++) {
                final TileKey terrainKey = new TileKey(
                    session.world(), session.dimension(), layerId, lod, tileX, tileZ
                );
                final TileKey key = biomeMode ? BiomeTileKeys.toBiome(terrainKey) : terrainKey;
                realSlots.add(key);
                if (predictionActive) {
                    predictedSlots.add(PredictedTileKeys.toPredicted(key));
                }
            }
        }
        final FramePlanner<TileKey> planner = updateViewport ? framePlanner : backdropPlanner;
        final FramePlanner.FramePlan<TileKey> plan = planner.plan(
            realSlots, predictedSlots, drawTextures, predictionTiles::compositionCurrent
        );
        lastPlanForTest = plan;
        // Every non-EXACT slot the plan drew from is published as demand. Predicted requests go out
        // unconditionally; real requests keep the caller-side !resident filter: requestTile
        // force-reworks an idle node without consulting uploadQueued, so an unfiltered
        // resident-but-incomplete tile would be full-recomposed at frame rate while its backing
        // regions arrive from disk. A miss is URGENT demand on the predicted plane; a real-plane
        // miss keeps the plain request.
        for (final TileKey key : plan.requests()) {
            if (PredictedTileKeys.isPredicted(key) || !drawTextures.resident(key)) {
                drawTextures.request(key);
            }
        }
        for (final TileKey key : plan.misses()) {
            if (PredictedTileKeys.isPredicted(key)) {
                predictionTiles.requestTileUrgently(key);
            }
        }

        // The planner draws stale predicted pixels below the real layer and current ones above it;
        // the reapply restores the flat shader drawTintedQuad switches away.
        TextureBinds.beginTexturedQuads();
        MapTileRenderer.draw(plan, drawTextures::bind, TextureBinds::beginTexturedQuads, op -> {
            final float screenX = (float) (frame.viewportWidth() / 2.0 + (op.blockX() - frame.centerX()) * pxPerBlock);
            final float screenY = (float) (frame.viewportHeight() / 2.0 + (op.blockZ() - frame.centerZ()) * pxPerBlock);
            final float quadSize = (float) (op.sizeBlocks() * pxPerBlock);
            if (op.plane() == FramePlanner.Plane.PREDICTED) {
                GuiShapes.drawTintedQuad(
                    matrices, screenX, screenY, quadSize, quadSize,
                    op.u0(), op.v0(), op.u1(), op.v1(), 0xFFFFFFFF
                );
            } else {
                GuiShapes.drawQuad(
                    matrices, screenX, screenY, quadSize, quadSize, op.u0(), op.v0(), op.u1(), op.v1()
                );
            }
        });

        if (preloadPaddedRing) {
            // Only now: every visible predicted tile above has been requested ahead of the ring.
            predictionTiles.preloadViewportPaddedRing(biomeMode ? layerId + "!biome" : layerId);
        }
    }

    /** Seed prediction can additionally fill lower Nether biome planes; synchronization stays top-only. */
    boolean predictionActive(
        final MapLayer layer,
        final SessionGuard.Session session,
        final boolean biomeMode
    ) {
        final SessionGuard.Session live = gameBridge.session();
        return timeline == null && config.predictionEnabled
            && ConfluxMapClient.get().companionSession().predictionAllowed()
            && session.world().equals(live.world())
            && session.dimension().equals(live.dimension())
            && FullscreenMapLayerPolicy.predictionAllowed(
                session.dimension(), layer, biomeMode
            )
            && predictionState.predictable(session.dimension());
    }

    /**
     * Radar entries above the map tiles but below waypoint markers (see {@link #render}), reusing
     * {@link RadarMarkerRenderer} in detailed mode while the minimap normally uses compact markers.
     * Always north-up (this screen never rotates), and positions use the same
     * live-interpolated-position-over-scan-snapshot preference as the minimap (see
     * {@code MinimapHudRenderer#drawRadar}'s javadoc). Category toggles and {@code radarEnabled}
     * already apply upstream in the scanner, so no extra filtering happens here beyond viewport
     * culling.
     */
    private void drawRadar(
        final GuiDraw draw,
        final float tickDelta,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        hoveredRadarPlayer = null;
        if (!viewingLiveWorld() || this.client.world == null) {
            return;
        }
        final Optional<PlayerView> playerView = gameBridge.viewpoint(tickDelta);
        if (playerView.isEmpty()) {
            return;
        }
        final PlayerView player = playerView.get();
        final long nowMs = System.currentTimeMillis();
        final MapProjection proj = frame.projection();
        final int viewportWidth = frame.viewportWidth();
        final int viewportHeight = frame.viewportHeight();
        final List<RadarMarkerRenderer.Marker> markers = new ArrayList<>();
        final DimensionId viewedDimension = viewSession().dimension();
        final List<RadarEntry> entries = ServerPlayerRadarEntries.merge(
            viewingLiveSession() ? radarScanner.snapshot() : List.of(),
            config.radarShowPlayers
                ? serverPlayerRadar.playersIn(viewedDimension, nowMs)
                : List.of(),
            this.client.player == null ? null : this.client.player.getUuid(),
            viewedDimension.equals(gameBridge.session().dimension()) ? player.y() : Double.NaN
        );
        final Optional<ServerPlayerRadarState.HighlightView> highlight =
            serverPlayerRadar.highlightedIn(
                viewedDimension,
                nowMs,
                config.radarPlayerHighlightGhostSeconds * 1_000L
            );
        final List<RadarEntry> visibleEntries;
        if (highlight.isPresent() && highlight.get().ghost()) {
            visibleEntries = new ArrayList<>(entries);
            visibleEntries.add(ServerPlayerRadarEntries.entry(
                highlight.get().player(),
                viewedDimension.equals(gameBridge.session().dimension())
                    ? player.y() : Double.NaN
            ));
        } else {
            visibleEntries = entries;
        }
        for (final RadarEntry entry : visibleEntries) {
            double ex = entry.x();
            double ez = entry.z();
            int yDelta = entry.yDelta();
            double ey = player.y() + yDelta;
            final Entity live = this.client.world.getEntityById(entry.entityId());
            if (live != null) {
                ex = MathHelper.lerp(tickDelta, live.prevX, live.getX());
                ey = MathHelper.lerp(tickDelta, live.prevY, live.getY());
                ez = MathHelper.lerp(tickDelta, live.prevZ, live.getZ());
                yDelta = (int) Math.round(live.getY() - player.y());
            }

            final MapProjection.ScreenPoint sp = proj.project(ex, ey, ez);
            float screenX = sp.x();
            float screenY = sp.y();
            final boolean highlighted = entry.playerId() != null
                && serverPlayerRadar.isHighlighted(entry.playerId());
            final boolean outside =
                screenX < -RADAR_CULL_MARGIN || screenX > viewportWidth + RADAR_CULL_MARGIN
                    || screenY < -RADAR_CULL_MARGIN || screenY > viewportHeight + RADAR_CULL_MARGIN;
            if (outside) {
                if (!highlighted) {
                    continue;
                }
                final float dx = screenX - viewportWidth / 2f;
                final float dy = screenY - viewportHeight / 2f;
                final float xLimit = Math.max(0f, viewportWidth / 2f - Math.max(8f, config.radarIconSize));
                final float yLimit = Math.max(0f, viewportHeight / 2f - Math.max(8f, config.radarIconSize));
                final float factor = Math.min(
                    dx == 0f ? Float.POSITIVE_INFINITY : xLimit / Math.abs(dx),
                    dy == 0f ? Float.POSITIVE_INFINITY : yLimit / Math.abs(dy)
                );
                screenX = viewportWidth / 2f + dx * factor;
                screenY = viewportHeight / 2f + dy * factor;
            }
            final boolean ghost = highlight.isPresent()
                && highlight.get().ghost()
                && entry.playerId() != null
                && entry.playerId().equals(highlight.get().player().playerId());
            final RadarMarkerRenderer.Marker marker = new RadarMarkerRenderer.Marker(
                entry,
                screenX,
                screenY,
                yDelta,
                live,
                highlighted,
                ghost,
                ghost ? highlight.get().destination() : null
            );
            markers.add(marker);
            if (entry.playerId() != null
                && !radarMarkerIntersectsUi(marker)
                && Math.hypot(mouseX - screenX, mouseY - screenY)
                    <= Math.max(8.0, config.radarIconSize / 2.0)) {
                hoveredRadarPlayer = ghost
                    ? highlight.get().player()
                    : serverPlayerRadar.player(entry.playerId(), nowMs).orElse(null);
            }
        }
        RadarMarkerRenderer.drawAll(
            draw, this.client, config, radarIconManager, markers,
            RadarMarkerRenderer.Presentation.detailed(config.radarShowPlayerNames),
            marker -> !radarMarkerIntersectsUi(marker),
            1f
        );
    }

    private static int withAlpha(final int color, final float alpha) {
        final int clamped = Math.round(Math.max(0f, Math.min(1f, alpha)) * 255f);
        return (clamped << 24) | (color & 0x00FFFFFF);
    }

    private boolean radarMarkerIntersectsUi(final RadarMarkerRenderer.Marker marker) {
        final float iconHalf = Math.max(2.5f, config.radarIconSize / 2f);
        final String name = marker.entry().name();
        final MapOverlayBounds bounds = MapOverlayBounds.radar(
            marker.x(), marker.y(), iconHalf,
            name == null ? 0f : this.textRenderer.getWidth(name),
            this.textRenderer.fontHeight,
            marker.entry().category(),
            config.radarShowPlayerNames
        );
        return mapOverlayIntersectsUi(bounds);
    }

    private void drawStructures(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        hoveredStructure = null;
        if (!viewingLiveWorld()
            || !companion.structureSearchAllowed() || !config.predictionShowStructures
            || FullscreenZoomLabel.isAtOrBelow(frame.scale(), config.predictionStructureIconHideZoom)
            || !predictionState.seedKnown()) {
            return;
        }
        final MapProjection proj = frame.projection();
        final boolean oblique = isDrapedProjection(proj);
        final MapProjection.WorldBlockBounds wb = proj.visibleWorldBlockBounds(-64, 320);
        final int minX = wb.minX();
        final int maxX = wb.maxX();
        final int minZ = wb.minZ();
        final int maxZ = wb.maxZ();
        final DimensionId dimension = viewSession().dimension();
        final java.util.EnumSet<StructureIndex.StructureType> visibleTypes =
            config.predictionStructureVisibility.visibleTypes(
                predictionState.mcVersion(),
                dimension,
                structureMarkers.availableTypes(dimension)
            );
        final int cellSize = StructureMarkerGrid.cellSize(frame.scale());
        final List<StructureIndex.Marker> visibleMarkers = StructureMarkerGrid.select(
            structureMarkers.queryViewport(
                StructureMarkerGrid.minimum(minX, cellSize),
                StructureMarkerGrid.maximum(maxX, cellSize),
                StructureMarkerGrid.minimum(minZ, cellSize),
                StructureMarkerGrid.maximum(maxZ, cellSize),
                frame.scale(), visibleTypes
            ),
            cellSize
        );
        final float iconSize = config.predictionStructureIconSize;
        final float iconHalf = iconSize * 0.5f;
        final boolean borderEnabled = config.predictionStructureBorderEnabled;
        final int borderThickness = config.predictionStructureBorderThickness;
        final int candidateBorderArgb = config.predictionStructureCandidateBorderColor.argb();
        final int verifiedBorderArgb = config.predictionStructureVerifiedBorderColor.argb();
        record ProjectedStructure(
            StructureIndex.Marker marker, double wy, float screenX, float screenY, boolean uiBlocked
        ) {
        }
        final List<ProjectedStructure> projected = new ArrayList<>(visibleMarkers.size());
        double bestHoverDistance = Math.max(8.0, iconHalf);
        for (final StructureIndex.Marker marker : visibleMarkers) {
            final double wy = oblique
                ? frame.groundYOrRef(marker.blockX() + 0.5, marker.blockZ() + 0.5)
                : proj.centerY();
            final MapProjection.ScreenPoint sp = proj.project(
                marker.blockX() + 0.5, wy, marker.blockZ() + 0.5
            );
            final float screenX = sp.x();
            final float screenY = sp.y();
            final boolean uiBlocked = mapOverlayIntersectsUi(
                MapOverlayBounds.structureIcon(screenX, screenY, iconSize)
            );
            projected.add(new ProjectedStructure(marker, wy, screenX, screenY, uiBlocked));
            if (uiBlocked) {
                continue;
            }
            final double hoverDistance = Math.hypot(mouseX - screenX, mouseY - screenY);
            if (hoverDistance <= bestHoverDistance) {
                bestHoverDistance = hoverDistance;
                hoveredStructure = marker;
            }
        }
        final List<GuiShapes.ColoredRect> pinDashes = oblique ? new ArrayList<>() : null;
        for (final ProjectedStructure item : projected) {
            final float screenX = item.screenX();
            final float screenY = item.screenY();
            if (screenX < -iconHalf || screenX > frame.viewportWidth() + iconHalf
                || screenY < -iconHalf || screenY > frame.viewportHeight() + iconHalf) {
                continue;
            }
            final StructureIndex.Marker marker = item.marker();
            final boolean hovered = marker.equals(hoveredStructure);
            if (!item.uiBlocked() && oblique) {
                final StructureDepthEstimator.DepthPin pin =
                    StructureDepthEstimator.estimate(marker.type());
                if (pin.subterranean() && pin.typicalY() < item.wy() - 2.0) {
                    final MapProjection.ScreenPoint deepPt = proj.project(
                        marker.blockX() + 0.5, pin.typicalY(), marker.blockZ() + 0.5
                    );
                    final float yStart = screenY + iconHalf;
                    final float yEnd = Math.min(frame.viewportHeight(), deepPt.y());
                    if (yEnd > yStart + 3f) {
                        final int pinColor = hovered ? 0xE6FFE066 : 0xA8C8D8F0;
                        for (float dy = yStart; dy < yEnd; dy += 5f) {
                            pinDashes.add(new GuiShapes.ColoredRect(
                                screenX - 0.5f, dy, 1f, Math.min(3f, yEnd - dy), pinColor
                            ));
                        }
                        pinDashes.add(new GuiShapes.ColoredRect(
                            screenX - 2f, yEnd - 1f, 4f, 2f, pinColor
                        ));
                    }
                }
            }
        }
        if (pinDashes != null && !pinDashes.isEmpty()) {
            GuiShapes.fillRects(draw.matrices(), pinDashes);
        }
        for (final ProjectedStructure item : projected) {
            final float screenX = item.screenX();
            final float screenY = item.screenY();
            if (screenX < -iconHalf || screenX > frame.viewportWidth() + iconHalf
                || screenY < -iconHalf || screenY > frame.viewportHeight() + iconHalf) {
                continue;
            }
            final StructureIndex.Marker marker = item.marker();
            final boolean hovered = marker.equals(hoveredStructure);
            if (!item.uiBlocked()) {
                StructureMarkerRenderer.draw(
                    draw, marker, screenX, screenY, hovered,
                    iconSize, borderEnabled, borderThickness, candidateBorderArgb, verifiedBorderArgb
                );
            }
            if (hovered) {
                final var label = Texts.translatable(marker.translationKey());
                final float labelX = screenX + iconHalf + 1f;
                final float labelY = screenY - 4f;
                final MapOverlayBounds labelBounds = MapOverlayBounds.text(
                    labelX, labelY, this.textRenderer.getWidth(label), this.textRenderer.fontHeight
                );
                if (!mapOverlayIntersectsUi(labelBounds)) {
                    draw.drawTextWithShadow(
                        this.textRenderer, label, labelX, labelY, TEXT_COLOR
                    );
                }
            }
        }
    }

    /**
     * Activated portal markers of the viewed dimension: an optional translucent
     * fill of each containing chunk, then icon plates at the anchors with the
     * same hover-label treatment as structure markers. Portals are
     * client-observed facts, so unlike predicted structures they need no seed
     * or companion permission - only a live world to belong to.
     */
    private void drawPortals(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        if (!viewingLiveWorld() || !config.portalMarkersEnabled) {
            return;
        }
        final DimensionId dimension = viewSession().dimension();
        final List<PortalMarker> markers = portals.list(dimension);
        if (markers.isEmpty()) {
            return;
        }
        final MapProjection proj = frame.projection();
        final boolean oblique = isDrapedProjection(proj);
        if (config.portalChunkHighlightEnabled) {
            final java.util.HashSet<Long> filledChunks = new java.util.HashSet<>();
            final List<GuiShapes.ColoredRect> portalRects = new ArrayList<>();
            final int highlightColor = config.portalHighlightColor.argb();
            for (int i = 0; i < markers.size(); i++) {
                final PortalMarker marker = markers.get(i);
                if (!filledChunks.add(((long) marker.chunkX() << 32) ^ marker.chunkZ() & 0xFFFFFFFFL)) {
                    continue;
                }
                final double chunkWy = oblique
                    ? frame.groundYOrRef(marker.anchorX() + 0.5, marker.anchorZ() + 0.5)
                    : proj.centerY();
                final double wx0 = marker.chunkX() * 16.0;
                final double wz0 = marker.chunkZ() * 16.0;
                final double wx1 = wx0 + 16.0;
                final double wz1 = wz0 + 16.0;
                final float[] r = projectWorldRectBoundsAtY(
                    proj, wx0, wz0, wx1, wz1, chunkWy
                );
                final float w = r[2] - r[0];
                final float h = r[3] - r[1];
                if (w < 2f || r[0] > frame.viewportWidth() || r[1] > frame.viewportHeight()
                    || r[2] < 0f || r[3] < 0f) {
                    continue;
                }
                if (proj.isFreeOrbit3d()) {
                    drawProjectedWorldQuad(
                        draw.matrices(), proj, wx0, wz0, wx1, wz1, chunkWy, highlightColor, 0, 0f
                    );
                } else {
                    portalRects.add(new GuiShapes.ColoredRect(r[0], r[1], w, h, highlightColor));
                }
            }
            if (!portalRects.isEmpty()) {
                GuiShapes.fillRects(draw.matrices(), portalRects);
            }
        }
        if (!config.portalIconsEnabled
            || FullscreenZoomLabel.isAtOrBelow(frame.scale(), config.portalIconHideZoom)) {
            return;
        }
        final List<PortalIcon> icons = portals.icons(dimension);
        final float[] portalScreenX = new float[icons.size()];
        final float[] portalScreenY = new float[icons.size()];
        final boolean[] portalVisible = new boolean[icons.size()];
        int hoveredIndex = -1;
        double bestHoverDistance = 8.0;
        for (int i = 0; i < icons.size(); i++) {
            final PortalIcon icon = icons.get(i);
            if (!config.fullscreenPortalIconVisible(icon.kind())) continue;
            final double iconWy = oblique
                ? frame.groundYOrRef(icon.centerX(), icon.centerZ())
                : proj.centerY();
            final MapProjection.ScreenPoint sp = proj.project(
                icon.centerX(), iconWy, icon.centerZ()
            );
            final float screenX = sp.x();
            final float screenY = sp.y();
            if (screenX < -16 || screenX > frame.viewportWidth() + 16
                || screenY < -16 || screenY > frame.viewportHeight() + 16) {
                continue;
            }
            portalScreenX[i] = screenX;
            portalScreenY[i] = screenY;
            portalVisible[i] = true;
            final double hoverDistance = Math.hypot(mouseX - screenX, mouseY - screenY);
            if (hoverDistance <= bestHoverDistance) {
                bestHoverDistance = hoverDistance;
                hoveredIndex = i;
            }
        }
        for (int i = 0; i < icons.size(); i++) {
            if (!portalVisible[i]) continue;
            final PortalIcon icon = icons.get(i);
            final float screenX = portalScreenX[i];
            final float screenY = portalScreenY[i];
            final boolean isHovered = i == hoveredIndex;
            final MapOverlayBounds bounds = MapOverlayBounds.portalIcon(
                screenX, screenY, config.portalIconSize
            );
            if (mapOverlayIntersectsUi(bounds)) {
                continue;
            }
            PortalMarkerRenderer.draw(
                draw, icon.kind(), config.portalIconTexture(icon.kind()),
                screenX, screenY,
                config.portalIconSize, config.portalIconOpacity, isHovered
            );
            if (isHovered) {
                final var label = Texts.translatable("confluxmap.portal." + icon.kind().blockId());
                final float labelX = screenX + 10f;
                final float labelY = screenY - 4f;
                final MapOverlayBounds labelBounds = MapOverlayBounds.text(
                    labelX, labelY, this.textRenderer.getWidth(label), this.textRenderer.fontHeight
                );
                if (!mapOverlayIntersectsUi(labelBounds)) {
                    draw.drawTextWithShadow(this.textRenderer, label, labelX, labelY, TEXT_COLOR);
                }
            }
        }
    }

    /**
     * Faint chunk-border lattice (Xaero-World-Map-style: thin, low-alpha, dark - readable over
     * both light and dark terrain) plus a highlight on the chunk under the cursor. Drawn after
     * the map tiles but before waypoint markers. Guarded by {@link ConfluxConfig#fullmapChunkGrid},
     * tinted to {@link ConfluxConfig#fullmapChunkGridOpacity}, and skipped once a chunk would
     * render under {@link #MIN_CHUNK_GRID_SPACING_PX} wide, to avoid moire noise when zoomed far out.
     */
    private void drawChunkGrid(
        final MatrixStack matrices,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame
    ) {
        if (!config.fullmapChunkGrid && !regionSelectDragging) {
            return;
        }
        final int chunkGridColor = Argb.withAlphaPercent(0x000000, config.fullmapChunkGridOpacity);
        final double pxPerBlock = 1.0 / frame.scale();
        final double chunkSpacingPx = 16.0 * pxPerBlock;
        if (!regionSelectDragging && chunkSpacingPx < MIN_CHUNK_GRID_SPACING_PX) {
            return;
        }
        final int stride = Math.max(1, (int) Math.ceil(MIN_CHUNK_GRID_SPACING_PX / chunkSpacingPx));

        final List<GuiShapes.ColoredRect> gridLines = new ArrayList<>();
        if (frame.projection().isOblique()) {
            final MapProjection proj = frame.projection();
            final MapProjection.WorldBlockBounds wb = proj.visibleWorldBlockBounds(-64, 320);
            final int obliqueFirstChunkX = TileMath.blockToChunk(wb.minX());
            final int obliqueLastChunkX = TileMath.blockToChunk(wb.maxX());
            final int obliqueFirstChunkZ = TileMath.blockToChunk(wb.minZ());
            final int obliqueLastChunkZ = TileMath.blockToChunk(wb.maxZ());
            final boolean swapped = proj.yaw() == CardinalYaw.EAST || proj.yaw() == CardinalYaw.WEST;
            for (int cx = Math.floorDiv(obliqueFirstChunkX, stride) * stride;
                 cx <= obliqueLastChunkX + 1; cx += stride) {
                final MapProjection.ScreenPoint sp = proj.project(
                    cx * 16.0, proj.centerY(), frame.centerZ()
                );
                if (swapped) {
                    if (sp.y() >= -1f && sp.y() <= frame.viewportHeight() + 1f) {
                        gridLines.add(new GuiShapes.ColoredRect(0f, sp.y(), frame.viewportWidth(), 1f, chunkGridColor));
                    }
                } else if (sp.x() >= -1f && sp.x() <= frame.viewportWidth() + 1f) {
                    gridLines.add(new GuiShapes.ColoredRect(sp.x(), 0f, 1f, frame.viewportHeight(), chunkGridColor));
                }
            }
            for (int cz = Math.floorDiv(obliqueFirstChunkZ, stride) * stride;
                 cz <= obliqueLastChunkZ + 1; cz += stride) {
                final MapProjection.ScreenPoint sp = proj.project(
                    frame.centerX(), proj.centerY(), cz * 16.0
                );
                if (swapped) {
                    if (sp.x() >= -1f && sp.x() <= frame.viewportWidth() + 1f) {
                        gridLines.add(new GuiShapes.ColoredRect(sp.x(), 0f, 1f, frame.viewportHeight(), chunkGridColor));
                    }
                } else if (sp.y() >= -1f && sp.y() <= frame.viewportHeight() + 1f) {
                    gridLines.add(new GuiShapes.ColoredRect(0f, sp.y(), frame.viewportWidth(), 1f, chunkGridColor));
                }
            }
            if (!gridLines.isEmpty()) {
                GuiShapes.fillRects(matrices, gridLines);
            }
            if (chunkSpacingPx >= MIN_CHUNK_GRID_SPACING_PX) {
                drawHoveredChunkHighlight(matrices, mouseX, mouseY, pxPerBlock, frame);
            }
            return;
        }
        if (frame.projection().isFreeOrbit3d()) {
            drawFullOrbitChunkGrid(matrices, frame, chunkGridColor, stride);
            if (chunkSpacingPx >= MIN_CHUNK_GRID_SPACING_PX) {
                drawHoveredChunkHighlight(matrices, mouseX, mouseY, pxPerBlock, frame);
            }
            return;
        }

        // Floor/ceil-then-blockToChunk (arithmetic shift) keeps lines exact on chunk borders
        // for negative world coordinates too.
        final int firstChunkX = TileMath.blockToChunk(
            (int) Math.floor(frame.centerX() - frame.viewportWidth() / 2.0 * frame.scale())
        );
        final int lastChunkX = TileMath.blockToChunk(
            (int) Math.ceil(frame.centerX() + frame.viewportWidth() / 2.0 * frame.scale())
        );
        for (int cx = Math.floorDiv(firstChunkX, stride) * stride; cx <= lastChunkX + 1; cx += stride) {
            final float screenX = (float) (frame.viewportWidth() / 2.0 + (cx * 16.0 - frame.centerX()) * pxPerBlock);
            gridLines.add(new GuiShapes.ColoredRect(screenX, 0f, 1f, frame.viewportHeight(), chunkGridColor));
        }
        final int firstChunkZ = TileMath.blockToChunk(
            (int) Math.floor(frame.centerZ() - frame.viewportHeight() / 2.0 * frame.scale())
        );
        final int lastChunkZ = TileMath.blockToChunk(
            (int) Math.ceil(frame.centerZ() + frame.viewportHeight() / 2.0 * frame.scale())
        );
        for (int cz = Math.floorDiv(firstChunkZ, stride) * stride; cz <= lastChunkZ + 1; cz += stride) {
            final float screenY = (float) (frame.viewportHeight() / 2.0 + (cz * 16.0 - frame.centerZ()) * pxPerBlock);
            gridLines.add(new GuiShapes.ColoredRect(0f, screenY, frame.viewportWidth(), 1f, chunkGridColor));
        }
        if (!gridLines.isEmpty()) {
            GuiShapes.fillRects(matrices, gridLines);
        }

        if (chunkSpacingPx >= MIN_CHUNK_GRID_SPACING_PX) {
            drawHoveredChunkHighlight(matrices, mouseX, mouseY, pxPerBlock, frame);
        }
    }

    /** Projects the reference-plane chunk lattice as clipped screen-space line segments. */
    private static void drawFullOrbitChunkGrid(
        final MatrixStack matrices,
        final MapFrameContext frame,
        final int color,
        final int stride
    ) {
        final MapProjection proj = frame.projection();
        final double refY = proj.centerY();
        final MapProjection.WorldBlockBounds wb = proj.visibleWorldBlockBounds(-64, 320);
        final int firstChunkX = TileMath.blockToChunk(wb.minX());
        final int lastChunkX = TileMath.blockToChunk(wb.maxX());
        final int firstChunkZ = TileMath.blockToChunk(wb.minZ());
        final int lastChunkZ = TileMath.blockToChunk(wb.maxZ());
        final double minX = wb.minX() - 1.0;
        final double maxX = wb.maxX() + 1.0;
        final double minZ = wb.minZ() - 1.0;
        final double maxZ = wb.maxZ() + 1.0;
        for (int cx = Math.floorDiv(firstChunkX, stride) * stride;
             cx <= lastChunkX + 1; cx += stride) {
            final double lineX = cx * 16.0;
            drawProjectedGridSegment(
                matrices, frame, proj, lineX, refY, minZ, lineX, refY, maxZ, color
            );
        }
        for (int cz = Math.floorDiv(firstChunkZ, stride) * stride;
             cz <= lastChunkZ + 1; cz += stride) {
            final double lineZ = cz * 16.0;
            drawProjectedGridSegment(
                matrices, frame, proj, minX, refY, lineZ, maxX, refY, lineZ, color
            );
        }
    }

    private static void drawProjectedGridSegment(
        final MatrixStack matrices,
        final MapFrameContext frame,
        final MapProjection proj,
        final double x0, final double y0, final double z0,
        final double x1, final double y1, final double z1,
        final int color
    ) {
        final MapProjection.ScreenPoint a = proj.project(x0, y0, z0);
        final MapProjection.ScreenPoint b = proj.project(x1, y1, z1);
        final double[] clipped = MapNavigationOverlay.clipSegment(
            a.x(), a.y(), b.x(), b.y(),
            -1.0, -1.0, frame.viewportWidth() + 1.0, frame.viewportHeight() + 1.0
        );
        if (clipped == null) {
            return;
        }
        AnnotationRenderer.stroke(
            matrices,
            new AnnotationProjection.ScreenPoint(clipped[0], clipped[1]),
            new AnnotationProjection.ScreenPoint(clipped[2], clipped[3]),
            1f, color
        );
    }

    /**
     * Projects an axis-aligned world rectangle at height {@code y} into a 4-corner screen quad,
     * filling it with two triangles and optionally stroking its 4 edges.
     */
    static void drawProjectedWorldQuad(
        final MatrixStack matrices,
        final MapProjection proj,
        final double minX, final double minZ,
        final double maxX, final double maxZ,
        final double y,
        final int fillColor,
        final int borderColor,
        final float borderWidth
    ) {
        final MapProjection.ScreenPoint p00 = proj.project(minX, y, minZ);
        final MapProjection.ScreenPoint p10 = proj.project(maxX, y, minZ);
        final MapProjection.ScreenPoint p11 = proj.project(maxX, y, maxZ);
        final MapProjection.ScreenPoint p01 = proj.project(minX, y, maxZ);
        if ((fillColor >>> 24) != 0) {
            GuiShapes.fillTriangle(
                matrices, p00.x(), p00.y(), p10.x(), p10.y(), p11.x(), p11.y(), fillColor
            );
            GuiShapes.fillTriangle(
                matrices, p00.x(), p00.y(), p11.x(), p11.y(), p01.x(), p01.y(), fillColor
            );
        }
        if ((borderColor >>> 24) != 0 && borderWidth > 0f) {
            strokeScreenEdge(matrices, p00, p10, borderWidth, borderColor);
            strokeScreenEdge(matrices, p10, p11, borderWidth, borderColor);
            strokeScreenEdge(matrices, p11, p01, borderWidth, borderColor);
            strokeScreenEdge(matrices, p01, p00, borderWidth, borderColor);
        }
    }

    /**
     * Computes the clockwise screen angle (degrees from straight up) of world horizontal direction
     * {@code (dirX, dirZ)} projected through {@code proj} at {@code (x, y, z)}, accounting for
     * both yaw rotation and pitch foreshortening.
     */
    static float projectedDirectionDegrees(
        final MapProjection proj,
        final double x, final double y, final double z,
        final double dirX, final double dirZ
    ) {
        final MapProjection.ScreenPoint p0 = proj.project(x, y, z);
        final MapProjection.ScreenPoint p1 = proj.project(x + dirX, y, z + dirZ);
        final double sx = p1.x() - p0.x();
        final double sy = p1.y() - p0.y();
        if (sx * sx + sy * sy < 1e-12) {
            return proj.yawOffsetDegrees();
        }
        return (float) Math.toDegrees(Math.atan2(sx, -sy));
    }

    private static float projectedPlayerYawDegrees(
        final MapProjection proj,
        final PlayerView player
    ) {
        if (!proj.isFreeOrbit3d()) {
            return player.yawDegrees() + 180f + proj.yawOffsetDegrees();
        }
        final double rad = Math.toRadians(player.yawDegrees());
        return projectedDirectionDegrees(
            proj, player.x(), player.y(), player.z(), -Math.sin(rad), Math.cos(rad)
        );
    }

    private static void strokeScreenEdge(
        final MatrixStack matrices,
        final MapProjection.ScreenPoint a,
        final MapProjection.ScreenPoint b
    ) {
        strokeScreenEdge(matrices, a, b, 1f, CHUNK_HIGHLIGHT_BORDER);
    }

    private static void strokeScreenEdge(
        final MatrixStack matrices,
        final MapProjection.ScreenPoint a,
        final MapProjection.ScreenPoint b,
        final float width,
        final int color
    ) {
        AnnotationRenderer.stroke(
            matrices,
            new AnnotationProjection.ScreenPoint(a.x(), a.y()),
            new AnnotationProjection.ScreenPoint(b.x(), b.y()),
            width, color
        );
    }

    /** Fills the 16x16-block chunk under the cursor and outlines it, layered on top of the grid lines drawn just above. */
    private void drawHoveredChunkHighlight(
        final MatrixStack matrices,
        final int mouseX,
        final int mouseY,
        final double pxPerBlock,
        final MapFrameContext frame
    ) {
        if (isDrapedProjection(frame.projection())) {
            // Chunk grid and chunk-snapped selections live on the reference plane y = centerY;
            // unproject onto that same plane so the hovered cell stays locked to the grid and cursor.
            final MapProjection proj = frame.projection();
            final MapProjection.WorldPoint wp = proj.screenToWorldAtReferenceY(mouseX, mouseY);
            final int chunkX = TileMath.blockToChunk((int) Math.floor(wp.x()));
            final int chunkZ = TileMath.blockToChunk((int) Math.floor(wp.z()));
            final double x0 = chunkX * 16.0;
            final double z0 = chunkZ * 16.0;
            drawProjectedWorldQuad(
                matrices, proj, x0, z0, x0 + 16.0, z0 + 16.0, proj.centerY(),
                CHUNK_HIGHLIGHT_FILL, CHUNK_HIGHLIGHT_BORDER, 1f
            );
            return;
        }
        final MapProjection.WorldPoint hover = frame.cursorWorld(mouseX, mouseY);
        final int chunkX = TileMath.blockToChunk((int) Math.floor(hover.x()));
        final int chunkZ = TileMath.blockToChunk((int) Math.floor(hover.z()));
        final float screenX = (float) (frame.viewportWidth() / 2.0 + (chunkX * 16.0 - frame.centerX()) * pxPerBlock);
        final float screenY = (float) (frame.viewportHeight() / 2.0 + (chunkZ * 16.0 - frame.centerZ()) * pxPerBlock);
        final float sizePx = (float) (16.0 * pxPerBlock);

        GuiShapes.fillRect(matrices, screenX, screenY, sizePx, sizePx, CHUNK_HIGHLIGHT_FILL);
        GuiShapes.fillRect(matrices, screenX, screenY, sizePx, 1f, CHUNK_HIGHLIGHT_BORDER);
        GuiShapes.fillRect(matrices, screenX, screenY + sizePx - 1f, sizePx, 1f, CHUNK_HIGHLIGHT_BORDER);
        GuiShapes.fillRect(matrices, screenX, screenY, 1f, sizePx, CHUNK_HIGHLIGHT_BORDER);
        GuiShapes.fillRect(matrices, screenX + sizePx - 1f, screenY, 1f, sizePx, CHUNK_HIGHLIGHT_BORDER);
    }

    /** Draws a translucent marker at the detached camera's world position. */
    private void drawCameraMarker(
        final MatrixStack matrices,
        final Optional<PlayerView> viewpoint,
        final MapFrameContext frame
    ) {
        if (!viewingLiveSession() || !gameBridge.isCameraDetached()) {
            return;
        }
        if (viewpoint.isEmpty()) {
            return;
        }
        final PlayerView viewpointPlayer = viewpoint.get();
        final MapProjection proj = frame.projection();
        final MapProjection.ScreenPoint sp = proj.project(
            viewpointPlayer.x(), viewpointPlayer.y(), viewpointPlayer.z()
        );
        PlayerMarkerRenderer.draw(
            this.client,
            matrices,
            uiTheme,
            config.playerMarkerStyle,
            sp.x(),
            sp.y(),
            projectedPlayerYawDegrees(proj, viewpointPlayer),
            PLAYER_MARKER_COLOR,
            0.5f
        );
    }

    /** Always north-locked, so only the arrow itself rotates with the player's facing (mirrors {@code MinimapHudRenderer}'s north-locked mode). */
    private void drawPlayerMarker(
        final MatrixStack matrices,
        final float tickDelta,
        final MapFrameContext frame
    ) {
        if (!viewingLiveSession()) {
            return;
        }
        final Optional<PlayerView> playerView = gameBridge.player(tickDelta);
        if (playerView.isEmpty()) {
            return;
        }
        final PlayerView player = playerView.get();
        final MapProjection proj = frame.projection();
        final MapProjection.ScreenPoint sp = proj.project(player.x(), player.y(), player.z());
        PlayerMarkerRenderer.draw(
            this.client,
            matrices,
            uiTheme,
            config.playerMarkerStyle,
            sp.x(),
            sp.y(),
            projectedPlayerYawDegrees(proj, player),
            PLAYER_MARKER_COLOR
        );
    }

    /**
     * Markers stored in the viewed dimension, using their raw local coordinates. Fixed
     * on-screen size regardless of zoom - only their world position, and thus screen
     * position, changes with pan/zoom. Names are shown continuously once zoomed in past
     * {@link #NAME_LABEL_MAX_SCALE} blocks-per-pixel, or always for the single marker
     * nearest the cursor within {@link #HOVER_RADIUS_PX} (deliverable C), which also gets
     * brightened (see {@link WaypointMarkerRenderer}) and has its coordinates shown in the
     * footer by {@link #drawCursorCoords}.
     */
    private void drawWaypoints(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final Optional<PlayerView> playerView,
        final MapFrameContext frame
    ) {
        final DimensionId currentDimension = frame.viewSession().dimension();
        final float markerHalfSize = config.waypointMapIconSize * 0.5f;
        final double hoverRadius = Math.max(HOVER_RADIUS_PX, markerHalfSize + 1.5);
        final MapProjection proj = frame.projection();
        final List<ScreenMarker> markers = new ArrayList<>();
        final List<WaypointRenderEntry> waypoints = waypointsForRender(currentDimension);
        for (final WaypointRenderEntry waypoint : waypoints) {
            final MapProjection.ScreenPoint sp = proj.project(waypoint.x(), waypoint.y(), waypoint.z());
            final float screenX = sp.x();
            final float screenY = sp.y();
            if (screenX < -markerHalfSize || screenX > frame.viewportWidth() + markerHalfSize
                || screenY < -markerHalfSize || screenY > frame.viewportHeight() + markerHalfSize) {
                continue;
            }
            markers.add(new ScreenMarker(waypoint, screenX, screenY));
        }

        ScreenMarker hovered = null;
        double bestHoverDist = hoverRadius;
        for (final ScreenMarker marker : markers) {
            final double hoverDist = Math.hypot(mouseX - marker.screenX(), mouseY - marker.screenY());
            if (hoverDist <= bestHoverDist
                && !mapOverlayIntersectsUi(marker.screenX() - markerHalfSize, marker.screenY() - markerHalfSize,
                    marker.screenX() + markerHalfSize, marker.screenY() + markerHalfSize)) {
                bestHoverDist = hoverDist;
                hovered = marker;
            }
        }
        hoveredWaypoint = hovered == null ? null : hovered.waypoint();
        var cardPoint = waypointHover.point();
        if (cardPoint != null && markers.stream().noneMatch(marker -> marker.waypoint().equals(cardPoint))) {
            waypointHover.clear();
        }
        if (hovered == null) waypointHover.track(null, 0, 0, 0, mouseX, mouseY);
        else waypointHover.track(hoveredWaypoint, Math.round(hovered.screenX()), Math.round(hovered.screenY()),
            (int) Math.ceil(hoverRadius), mouseX, mouseY);
        final boolean hasHighlight = waypointHighlightState.hasRenderableTarget(
            waypoints, currentDimension
        );

        for (final ScreenMarker marker : markers) {
            final WaypointRenderEntry waypoint = marker.waypoint();
            final boolean selected = waypointHighlightState.matchesEntry(waypoint, currentDimension);
            final boolean isHovered = waypoint == hoveredWaypoint || selected;
            final WaypointVerticalRelation relation = playerView
                .map(player -> WaypointVerticalRelation.between(waypoint.y(), player.y()))
                .orElse(WaypointVerticalRelation.NONE);
            final float markerLeft = marker.screenX() - markerHalfSize - 1f;
            final float markerTop = marker.screenY() - markerHalfSize - 1f;
            final float markerRight = marker.screenX() + markerHalfSize + 1f;
            final float markerBottom = marker.screenY() + markerHalfSize + 1f;
            if (!mapOverlayIntersectsUi(markerLeft, markerTop, markerRight, markerBottom)) {
                WaypointMarkerRenderer.draw(
                    draw, this.client.textRenderer, waypoint, marker.screenX(), marker.screenY(),
                    markerHalfSize, visibilityAlpha(selected, hasHighlight), isHovered, relation
                );
            }
            waypointPhotoOverlay.draw(draw, this, mapPhotoMarkers, this.textRenderer, waypoint,
                marker.screenX(), marker.screenY(), mouseX, mouseY);
            if (frame.scale() <= NAME_LABEL_MAX_SCALE || isHovered) {
                final float labelX = marker.screenX() + markerHalfSize + 2;
                final float labelY = marker.screenY() - 4;
                final float labelRight = labelX + this.textRenderer.getWidth(waypoint.name());
                final float labelBottom = labelY + this.textRenderer.fontHeight;
                if (!mapOverlayIntersectsUi(labelX, labelY, labelRight, labelBottom)) {
                    draw.drawTextWithShadow(
                        this.textRenderer, waypoint.name(), labelX, labelY,
                        withAlpha(TEXT_COLOR, visibilityAlpha(selected, hasHighlight))
                    );
                }
            }
        }
    }

    private List<WaypointRenderEntry> waypointsForRender(final DimensionId dimension) {
        final List<WaypointRenderEntry> base = viewWaypointRenderCatalog().snapshot(dimension);
        // The highlight belongs to the live world's session; a browsed world's map never
        // shows it, not even in the highlighted dimension.
        final Optional<WaypointHighlightState.Target> target = viewingLiveWorld()
            ? waypointHighlightState.locationTargetIn(dimension)
            : Optional.empty();
        if (target.isEmpty()) {
            return base;
        }
        final List<WaypointRenderEntry> result = new ArrayList<>(base.size() + 1);
        result.addAll(base);
        result.add(selectedLocationEntry(target.get(), dimension));
        return result;
    }

    private WaypointRenderEntry selectedLocationEntry(
        final WaypointHighlightState.Target target,
        final DimensionId displayedDimension
    ) {
        return WaypointHighlightState.locationEntry(
            target,
            WaypointHighlightState.locationDisplayName(target, displayedDimension),
            target.y(),
            0xFFFFE066
        );
    }

    private float visibilityAlpha(final boolean selected, final boolean hasHighlight) {
        return selected || !hasHighlight ? 1f : config.waypointHighlightDimOpacity / 100f;
    }

    boolean mapOverlayIntersectsUi(final MapOverlayBounds bounds) {
        return mapOverlayIntersectsUi(
            bounds.left(), bounds.top(), bounds.right(), bounds.bottom()
        );
    }

    /** Keeps map overlays out of persistent controls; the location menu draws over them instead. */
    boolean mapOverlayIntersectsUi(
        final float left,
        final float top,
        final float right,
        final float bottom
    ) {
        if (!exportControls.selecting() && compassFrame != null
            && intersects(left, top, right, bottom,
                compassFrame.left(), compassFrame.top(), compassFrame.right(), compassFrame.bottom())) {
            return true;
        }
        final var dropdown = selectors.targetDropdown();
        if (dropdown != null && intersects(
            left, top, right, bottom,
            dropdown.x() - 1f, dropdown.y() - 1f,
            dropdown.x() + dropdown.width() + 1f,
            dropdown.y() + dropdown.height() + 1f
        )) {
            return true;
        }
        for (final var child : children()) {
            if (!(child instanceof ClickableWidget widget) || !Widgets.isVisible(widget)
                || locationMenu.ownsTooltipWidget(widget)) {
                continue;
            }
            if (intersects(
                left, top, right, bottom,
                Widgets.x(widget), Widgets.y(widget),
                Widgets.x(widget) + widget.getWidth(),
                Widgets.y(widget) + widget.getHeight()
            )) {
                return true;
            }
        }
        return false;
    }

    private static boolean intersects(
        final float left,
        final float top,
        final float right,
        final float bottom,
        final float otherLeft,
        final float otherTop,
        final float otherRight,
        final float otherBottom
    ) {
        return right > otherLeft && left < otherRight
            && bottom > otherTop && top < otherBottom;
    }

    /** One waypoint's already-converted, already-viewport-culled screen position for this frame's {@link #drawWaypoints} pass. */
    private record ScreenMarker(WaypointRenderEntry waypoint, float screenX, float screenY) {
    }

    /**
     * Third-party markers from the public API, above waypoints: same marker visuals and
     * label threshold as {@link #drawWaypoints}, but no hover/selection state - external
     * markers are informational, not navigation targets.
     */
    private void drawCustomMarkers(final GuiDraw draw, final MapFrameContext frame) {
        final List<WaypointRenderEntry> entries = customMarkers.renderEntries(
            frame.viewSession().dimension(), false
        );
        if (entries.isEmpty()) {
            return;
        }
        final float markerHalfSize = config.waypointMapIconSize * 0.5f;
        final MapProjection proj = frame.projection();
        for (final WaypointRenderEntry marker : entries) {
            final MapProjection.ScreenPoint sp = proj.project(marker.x(), marker.y(), marker.z());
            final float screenX = sp.x();
            final float screenY = sp.y();
            if (screenX < -markerHalfSize || screenX > frame.viewportWidth() + markerHalfSize
                || screenY < -markerHalfSize || screenY > frame.viewportHeight() + markerHalfSize) {
                continue;
            }
            if (!mapOverlayIntersectsUi(
                screenX - markerHalfSize - 1f, screenY - markerHalfSize - 1f,
                screenX + markerHalfSize + 1f, screenY + markerHalfSize + 1f
            )) {
                WaypointMarkerRenderer.draw(
                    draw, this.textRenderer, marker, screenX, screenY,
                    markerHalfSize, 1f, false, WaypointVerticalRelation.NONE
                );
            }
            if (frame.scale() <= NAME_LABEL_MAX_SCALE) {
                final String label = marker.name();
                final float labelX = screenX + markerHalfSize + 2;
                final float labelY = screenY - 4;
                final float labelRight = labelX + this.textRenderer.getWidth(label);
                final float labelBottom = labelY + this.textRenderer.fontHeight;
                if (!mapOverlayIntersectsUi(labelX, labelY, labelRight, labelBottom)) {
                    draw.drawTextWithShadow(this.textRenderer, label, labelX, labelY, TEXT_COLOR);
                }
            }
        }
    }






    static String dimensionDisplayName(final DimensionId dimension) {
        if (dimension.equals(DimensionId.OVERWORLD)) {
            return Texts.translatable("confluxmap.dimension.overworld").getString();
        }
        if (dimension.equals(DimensionId.NETHER)) {
            return Texts.translatable("confluxmap.dimension.the_nether").getString();
        }
        if (dimension.equals(DimensionId.END)) {
            return Texts.translatable("confluxmap.dimension.the_end").getString();
        }
        return dimension.path();
    }

    private void refreshStructureSearchButton() {
        if (structureSearchButton == null) {
            return;
        }
        final boolean available = viewingLiveWorld();
        structureSearchButton.active = available;
        structureSearchButton.setIcon(
            available ? STRUCTURE_SEARCH_ICON : STRUCTURE_SEARCH_OFF_ICON
        );
    }

    private void openStructureSearch() {
        if (!viewingLiveWorld()) {
            return;
        }
        final DimensionId dimension = viewSession().dimension();
        openChildScreen(new StructureSearchScreen(
            this,
            structureMarkers,
            dimension,
            new ArrayList<>(structureMarkers.availableTypes(dimension))
        ));
    }

    int centerBlockX() {
        return (int) Math.floor(camera.centerX());
    }

    int centerBlockZ() {
        return (int) Math.floor(camera.centerZ());
    }

    SearchCenter searchCenter() {
        return SearchCenter.defaultCenter(
            gameBridge.viewpoint(), viewSession().dimension(), centerBlockX(), centerBlockZ()
        );
    }

    void focusStructure(final StructureIndex.Marker marker) {
        camera.setCenter(marker.blockX(), marker.blockZ());
        camera.setScale(config.clampFullscreenMapScale(Math.min(camera.scale(), DEFAULT_SCALE)));
        if (isObliqueMode()) {
            camera.setObliqueCenterY(sampleCenterGroundY());
        }
    }

    void focusBiome(final BiomeCandidateSearch.Candidate candidate) {
        camera.setCenter(candidate.blockX(), candidate.blockZ());
        camera.setScale(config.clampFullscreenMapScale(Math.min(camera.scale(), DEFAULT_SCALE)));
        if (isObliqueMode()) {
            camera.setObliqueCenterY(sampleCenterGroundY());
        }
    }

    void createWaypointForStructure(
        final StructureIndex.Marker marker,
        final Screen returnScreen
    ) {
        if (!ConfluxMapClient.get().companionSession().waypointsAllowed()) {
            return;
        }
        final Optional<PlayerView> player = gameBridge.player();
        final OptionalInt playerY = player.isPresent()
            ? OptionalInt.of(player.get().blockY())
            : OptionalInt.empty();
        openChildScreen(WaypointEditScreen.forCreate(
            returnScreen,
            viewSession().dimension(),
            Texts.translatable(marker.translationKey()).getString(),
            marker.blockX(),
            candidateWaypointY(groundAt(marker.blockX(), marker.blockZ()).surfaceY(), playerY),
            marker.blockZ()
        ));
    }

    void createWaypointForBiome(
        final String name,
        final BiomeCandidateSearch.Candidate candidate,
        final Screen returnScreen
    ) {
        if (!ConfluxMapClient.get().companionSession().waypointsAllowed()) {
            return;
        }
        final Optional<PlayerView> player = gameBridge.player();
        final OptionalInt playerY = player.isPresent()
            ? OptionalInt.of(player.get().blockY())
            : OptionalInt.empty();
        openChildScreen(WaypointEditScreen.forCreate(
            returnScreen,
            viewSession().dimension(),
            name,
            candidate.blockX(),
            candidateWaypointY(groundAt(candidate.blockX(), candidate.blockZ()).surfaceY(), playerY),
            candidate.blockZ()
        ));
    }

    ColumnStore biomeSearchStore() {
        final MapWorld world = viewMapWorlds().current();
        final MapLayer layer = PredictionDimensions.layer(viewSession().dimension());
        return world == null || layer == null ? new ColumnStore() : world.store(layer);
    }

    BaselineSampler biomeSearchSampler(final DimensionId dimension) {
        if (!predictionState.cubiomesBacked(dimension)) {
            return null;
        }
        return new NativeBaselineSampler(
            predictionState.mcVersion(),
            predictionState.seed(),
            PredictionDimensions.nativeDim(dimension),
            predictionState.cubiomesFlags(dimension)
        );
    }

    static int candidateWaypointY(final OptionalInt surfaceY, final OptionalInt playerY) {
        return surfaceY.orElseGet(() -> playerY.orElse(DEFAULT_CANDIDATE_WAYPOINT_Y));
    }

    private final class Host implements MapScreenHost {
        @Override
        public FullscreenMapScreen screen() {
            return FullscreenMapScreen.this;
        }

        @Override
        public MapFrameContext currentFrameContext() {
            return FullscreenMapScreen.this.currentFrameContext();
        }

        @Override
        public int currentLod() {
            return FullscreenMapScreen.this.currentLod();
        }

        @Override
        public TextRenderer font() {
            return FullscreenMapScreen.this.font();
        }

        @Override
        public ConfluxConfig config() {
            return FullscreenMapScreen.this.config;
        }

        @Override
        public DaylightModel daylightModel() {
            return FullscreenMapScreen.this.daylightModel;
        }

        @Override
        public PredictionTileService predictionTiles() {
            return FullscreenMapScreen.this.predictionTiles;
        }

        @Override
        public ChunkLoadStateClient chunkLoadStates() {
            return FullscreenMapScreen.this.chunkLoadStates;
        }

        @Override
        public boolean loadStateLevelsShown() {
            return loadStateOverlay.showLevels(currentFrameContext(), config, chunkLoadStates);
        }

        @Override
        public <T extends ClickableWidget> T addWidget(final T widget) {
            return FullscreenMapScreen.this.addWidget(widget);
        }

        @Override
        public void clearMapWidgets() {
            FullscreenMapScreen.this.clearMapWidgets();
        }

        @Override
        public void openChildScreen(final Screen child) {
            FullscreenMapScreen.this.openChildScreen(child);
        }

        @Override
        public void rebuildToolbar() {
            rebuildWaypointControls();
        }

        @Override
        public void clearMapPointerPress() {
            mapPointerPress = false;
        }

        @Override
        public void cancelAnnotationPointer() {
            annotations.cancelPointer();
        }
    }

    private final class TargetAccess implements MapTargetAccess {
        @Override
        public MapWorld currentMapWorld() {
            return viewMapWorlds().current();
        }

        @Override
        public AnnotationStore annotationStore() {
            return viewAnnotationStore();
        }

        @Override
        public boolean predictionActive(
            final MapLayer layer,
            final SessionGuard.Session session,
            final boolean biomeMode
        ) {
            return FullscreenMapScreen.this.predictionActive(layer, session, biomeMode);
        }

        @Override
        public boolean viewingLiveWorld() {
            return FullscreenMapScreen.this.viewingLiveWorld();
        }

        @Override
        public boolean viewingLiveSession() {
            return FullscreenMapScreen.this.viewingLiveSession();
        }
    }

    private record InitialFocus(DimensionId dimension, double x, double z) {
    }
    TextRenderer font() {
        return this.textRenderer;
    }

    MinecraftClient client() {
        return this.client;
    }

    <T extends ClickableWidget> T addWidget(final T widget) {
        return addDrawableChild(widget);
    }

    void clearMapWidgets() {
        setFocused(null);
        //#if MC>=260100
        //$$ clearWidgets();
        //#else
        clearChildren();
        //#endif
    }

    MapIconButton iconButton(
        final int x, final int y, final Identifier icon, final ButtonWidget.PressAction onPress
    ) {
        return new MapIconButton(x, y, icon, onPress);
    }

    MapIconButton iconButton(
        final int x, final int y, final int size, final Identifier icon,
        final Text message, final ButtonWidget.PressAction onPress
    ) {
        return new MapIconButton(x, y, size, icon, message, onPress);
    }

    MapIconButton iconButton(
        final int x, final int y, final Identifier icon, final Text message, final ButtonWidget.PressAction onPress
    ) {
        return new MapIconButton(x, y, icon, message, onPress);
    }

    void beginExportSelection(final MapExportScreen screen) {
        exportControls.beginExportSelection(screen);
    }

    MapExportRequest createExportRequest(
        final MapExportBounds bounds,
        final MapExportResolution resolution
    ) {
        return exportControls.createExportRequest(bounds, resolution);
    }

    void runLocationAction(
        final FullscreenMapLocationMenu.Action action,
        final FullscreenMapLocationMenu.Target target,
        final WaypointRenderEntry waypoint,
        final UUID playerId,
        final StructureIndex.Marker structure,
        final Screen returnTo
    ) {
        locationMenu.runLocationAction(action, target, waypoint, playerId, structure, returnTo);
    }

    List<FullscreenMapLocationMenu.ButtonSpec> locationMenuButtonSpecs(
        final FullscreenMapLocationMenu.Target target,
        final WaypointRenderEntry waypoint,
        final UUID playerId,
        final boolean deletePending,
        final StructureIndex.Marker structure
    ) {
        return locationMenu.locationMenuButtonSpecs(
            target, waypoint, playerId, deletePending, structure
        );
    }
}
