package cn.net.rms.confluxmap.core.config;

import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadDetailMode;
import cn.net.rms.confluxmap.core.loadstate.ChunkLoadDisplay;
import cn.net.rms.confluxmap.core.loadstate.FullscreenDisplayMode;
import cn.net.rms.confluxmap.core.portal.PortalKind;
import cn.net.rms.confluxmap.core.predict.PredictionViewMode;
import cn.net.rms.confluxmap.core.survey.SurveyReminderSchedule;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.util.TileMath;
import cn.net.rms.confluxmap.nativepredict.PredictionBackend;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * All client settings, serialized as one JSON document.
 * Add fields with defaults only; never rename without bumping
 * {@link #SCHEMA_VERSION} and adding a migration in {@link ConfigIo}.
 */
public final class ConfluxConfig {
    public static final int SCHEMA_VERSION = 13;
    public static final String DEFAULT_TELEPORT_COMMAND = "execute in {dimension} run tp @s {x} {y} {z}";
    public static final int DEFAULT_MINIMAP_SIZE = 90;
    public static final int MINIMAP_ZOOM_LEVEL_COUNT = 5;
    public static final int MIN_FULLSCREEN_ZOOM_LIMIT_PERCENT = 20;
    public static final int MIN_FULLSCREEN_MIN_ZOOM_LIMIT_PERCENT = 80;
    public static final int MAX_FULLSCREEN_ZOOM_LIMIT_PERCENT = 200;
    public static final int DEFAULT_FULLSCREEN_ZOOM_LIMIT_PERCENT = 100;
    public static final double ORIGINAL_FULLSCREEN_MIN_ZOOM = 0.015625;
    public static final double ORIGINAL_FULLSCREEN_MAX_ZOOM = 8.0;
    public static final int MIN_MINIMAP_BACKGROUND_OPACITY = 0;
    public static final int MAX_MINIMAP_BACKGROUND_OPACITY = 100;
    /** Matches the historical hard-coded 0x80 backing plate alpha. */
    public static final int DEFAULT_MINIMAP_BACKGROUND_OPACITY = 50;
    public static final int MIN_ANNOTATION_ERASER_SIZE = 4;
    public static final int MAX_ANNOTATION_ERASER_SIZE = 64;
    public static final int DEFAULT_ANNOTATION_ERASER_SIZE = 16;
    public static final int MIN_RADAR_ICON_SIZE = 4;
    public static final int MAX_RADAR_ICON_SIZE = 16;
    public static final int DEFAULT_RADAR_ICON_SIZE = 10;
    public static final int MIN_RADAR_ICON_OUTLINE_THICKNESS = 0;
    public static final int MAX_RADAR_ICON_OUTLINE_THICKNESS = 4;
    public static final int DEFAULT_RADAR_ICON_OUTLINE_THICKNESS = 1;
    public static final int MIN_RADAR_PLAYER_HIGHLIGHT_GHOST_SECONDS = 0;
    public static final int MAX_RADAR_PLAYER_HIGHLIGHT_GHOST_SECONDS = 300;
    public static final int DEFAULT_RADAR_PLAYER_HIGHLIGHT_GHOST_SECONDS = 30;
    public static final int MIN_WAYPOINT_ICON_OPACITY = 0;
    public static final int MAX_WAYPOINT_ICON_OPACITY = 100;
    public static final int DEFAULT_WAYPOINT_ICON_OPACITY = 100;
    public static final int DEFAULT_WAYPOINT_RENDER_DISTANCE = 1_000;
    public static final int MIN_WAYPOINT_HIGHLIGHT_DIM_OPACITY = 0;
    public static final int MAX_WAYPOINT_HIGHLIGHT_DIM_OPACITY = 100;
    /** Preserve the previous hard-coded highlight dimming behavior. */
    public static final int DEFAULT_WAYPOINT_HIGHLIGHT_DIM_OPACITY = 28;
    public static final int MIN_PLAYER_TRAIL_DURATION_SECONDS = 1;
    public static final int MAX_PLAYER_TRAIL_DURATION_SECONDS = 120;
    public static final int DEFAULT_PLAYER_TRAIL_DURATION_SECONDS = 4;
    public static final int MIN_PLAYER_TRAIL_DOT_SIZE = 1;
    public static final int MAX_PLAYER_TRAIL_DOT_SIZE = 8;
    public static final int DEFAULT_PLAYER_TRAIL_DOT_SIZE = 3;
    /** Mirrors the 300% upper bound: one third of default size. */
    public static final int MIN_WAYPOINT_LABEL_SCALE_PERCENT = 33;
    public static final int MAX_WAYPOINT_LABEL_SCALE_PERCENT = 300;
    public static final int DEFAULT_WAYPOINT_LABEL_SCALE_PERCENT = 100;
    public static final int MIN_WAYPOINT_MAP_ICON_SIZE = 6;
    public static final int MAX_WAYPOINT_MAP_ICON_SIZE = 20;
    public static final int DEFAULT_WAYPOINT_MAP_ICON_SIZE = 9;
    /** Always hide structure icons at the furthest fullscreen-map zoom. */
    public static final double MIN_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM = 0.0625;
    /** Largest fullscreen-map zoom multiplier the renderer can display. */
    public static final double MAX_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM = 4.0;
    /** Preserve the old default: hide only at the furthest 0.0625x zoom. */
    public static final double DEFAULT_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM = 0.0625;
    public static final int MIN_STRUCTURE_ICON_SIZE = 12;
    public static final int MAX_STRUCTURE_ICON_SIZE = 28;
    public static final int DEFAULT_STRUCTURE_ICON_SIZE = 18;
    public static final int MIN_STRUCTURE_BORDER_THICKNESS = 1;
    public static final int MAX_STRUCTURE_BORDER_THICKNESS = 3;
    public static final int DEFAULT_STRUCTURE_BORDER_THICKNESS = 2;
    public static final int MIN_PORTAL_ICON_SIZE = 8;
    public static final int MAX_PORTAL_ICON_SIZE = 32;
    public static final int DEFAULT_PORTAL_ICON_SIZE = 14;
    public static final int MIN_WORKER_THREADS = 1;
    public static final int MAX_WORKER_THREADS = 32;
    public static final int DEFAULT_CUSTOM_WORKER_THREADS = 4;
    public static final int MIN_PORTAL_ICON_OPACITY = 0;
    public static final int MAX_PORTAL_ICON_OPACITY = 100;
    public static final int DEFAULT_PORTAL_ICON_OPACITY = 90;
    public static final double MIN_PORTAL_ICON_HIDE_ZOOM = 0.0625;
    public static final double MAX_PORTAL_ICON_HIDE_ZOOM = 4.0;
    public static final double DEFAULT_PORTAL_ICON_HIDE_ZOOM = 0.0625;
    /** Schema-v4 lower bound for the now-retired blocks-per-pixel setting. */
    private static final double LEGACY_MIN_PREDICTION_STRUCTURE_ICON_HIDE_SCALE = 0.25;
    /** Schema-v4 upper bound for the now-retired blocks-per-pixel setting. */
    private static final double LEGACY_MAX_PREDICTION_STRUCTURE_ICON_HIDE_SCALE = 16.0;
    /** Schema-v9 default for the trail retention window, retired as far too long. */
    private static final int LEGACY_PLAYER_TRAIL_DURATION_SECONDS = 120;
    /** Schema-v10 default teleport command; could not switch dimensions. */
    private static final String LEGACY_TELEPORT_COMMAND = "tp {x} {y} {z}";

    public int schemaVersion = SCHEMA_VERSION;

    /** Serialized only by schema v1; retained so old files can be migrated. */
    @Deprecated
    public enum Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    public enum Shape { SQUARE, CIRCLE }

    public enum PlayerMarkerStyle { TRADITIONAL, MODERN }

    public enum ControlStyle { AUTO, CONFLUX, VANILLA }

    /**
     * Map quality preset governing the slope (loadline) at which fullscreen and minimap views
     * transition between LOD levels as scale increases.
     * Scale <= 1.0 is strictly clamped to LOD 0 regardless of setting.
     */
    public enum MapQuality {
        /*
         * Each tier's tile limit also sizes the two prediction CPU caches as byte budgets: the
         * limit becomes a per-cache budget on the base per-entry cost (339,112 B derived +
         * 265,456 B sampled), with no entry clamp, so the 1024-tile top tier pins ~590 MiB
         * combined (~331 MiB derived + ~259 MiB sampled). A corrected LOD4 tile adds a
         * (16<<lod)^2 x 8 B revision plane (512 KiB) to its derived entry, so an all-corrected
         * top tier fits ~402 derived tiles in the same budget - the bytes stay capped and only
         * the resident tile count shrinks.
         */
        ULTRA_PERFORMANCE(1.60, 64),
        PERFORMANCE(1.30, 128),
        BALANCED(1.00, 256),
        QUALITY(0.75, 512),
        ULTRA_QUALITY(0.55, 1024);

        private final double slope;
        private final int predictionTileCacheLimit;

        MapQuality(final double slope, final int predictionTileCacheLimit) {
            this.slope = slope;
            this.predictionTileCacheLimit = predictionTileCacheLimit;
        }

        public double slope() {
            return slope;
        }

        public int predictionTileCacheLimit() {
            return predictionTileCacheLimit;
        }
    }

    public enum RadarDisplayMode { DOTS, PORTRAITS }

    public enum LoadedRangeStyle { DIM, DASHED }

    /** Preset portal chunk-highlight fills; the alpha is baked in so a fill stays translucent. */
    public enum PortalHighlightColor {
        PURPLE(0x508036C9),
        GOLD(0x50E5A02B),
        CYAN(0x5037B7C9),
        RED(0x50D0483C),
        GREEN(0x505FA83C);

        private final int argb;

        PortalHighlightColor(final int argb) {
            this.argb = argb;
        }

        public int argb() {
            return argb;
        }
    }

    /** Preset border colors for predicted and verified structure icons on the map. */
    public enum StructureBorderColor {
        BLUE(0xB34FA3FF),
        GREEN(0xFF55D6A5),
        GOLD(0xFFE5A02B),
        RED(0xFFE05252),
        PURPLE(0xFF9B6BFF),
        CYAN(0xFF37C9D6),
        WHITE(0xFFE6E6E6);

        private final int argb;

        StructureBorderColor(final int argb) {
            this.argb = argb;
        }

        public int argb() {
            return argb;
        }
    }

    /**
     * Preset fills for scanned VOID columns (End island surroundings, void-world servers), so
     * explored void reads differently from never-scanned (UNKNOWN) columns. Every non-OFF preset
     * is fully opaque: LOD downsampling treats transparent as unexplored and excludes its RGB, so
     * an opaque void color must stay opaque or composed void would darken terrain averages.
     */
    public enum VoidColumnColor {
        OFF(Argb.TRANSPARENT),
        DARK_INDIGO(0xFF2A1F45),
        DARK_SLATE(0xFF1F2E33),
        XAERO_VIOLET(0xFF0A0017);

        private final int argb;

        VoidColumnColor(final int argb) {
            this.argb = argb;
        }

        public int argb() {
            return argb;
        }
    }

    /**
     * Manual layer override cycled by {@code key.confluxmap.cycle_layer}; see
     * {@code mc.world.LayerSelector} for how each dimension interprets these
     * (e.g. FORCE_UNDERGROUND means CAVE_AUTO in the Overworld and NETHER_CEILING
     * in the Nether, while FORCE_SLICE selects that dimension's configured fixed Y).
     */
    public enum LayerOverride { AUTO, FORCE_SURFACE, FORCE_UNDERGROUND, FORCE_SLICE }

    /** Which tab the waypoint list opens on when summoned by the mod's own hotkey. */
    public enum WaypointListTab { LOCAL, PUBLIC }

    /** Which dimensions the waypoint list shows when summoned by the mod's own hotkey. */
    public enum WaypointListDefaultDimension { CURRENT, ALL }

    /**
     * How the shared worker-pool size is chosen (see {@code core.task.WorkerThreadPolicy}).
     * The pool serves every background pipeline of the mod, not just prediction, so the
     * setting lives under the general performance group.
     */
    public enum WorkerThreadMode { AUTO, ALL_THREADS, CUSTOM }

    /** Reveal duration tier for the interface transitions; names serialize verbatim. */
    public enum UiTransitionSpeed { FAST, STANDARD, RELAXED }

    public boolean minimapEnabled = true;
    /** Saved key translation name for the map-only dimension cycle; empty means unbound. */
    public static final String DEFAULT_MAP_DIMENSION_KEY = "key.keyboard.r";
    public String mapDimensionKey = DEFAULT_MAP_DIMENSION_KEY;
    /** Legacy schema-v1 field. Null after migration and omitted from newly written JSON. */
    @Deprecated
    public Corner minimapCorner;
    /** Top-left origin as a fraction of the available horizontal HUD travel. */
    public double minimapPositionX = 1.0;
    /** Top-left origin as a fraction of the available vertical HUD travel. */
    public double minimapPositionY = 0.0;
    /** Temporarily moves only the minimap to keep it clear of vanilla HUD elements. */
    public boolean minimapHudAvoidance = true;
    public Shape minimapShape = Shape.SQUARE;
    /** Code-drawn player marker used on both map surfaces when no resource pack overrides it. */
    public PlayerMarkerStyle playerMarkerStyle = PlayerMarkerStyle.MODERN;
    public int minimapSize = DEFAULT_MINIMAP_SIZE;
    public boolean minimapRotate = true;
    /** Backing plate opacity percentage under the minimap tiles; the plate RGB stays fixed. */
    public int minimapBackgroundOpacity = DEFAULT_MINIMAP_BACKGROUND_OPACITY;
    public int minimapZoomIndex = 1;
    public boolean showCoordinates = true;
    public boolean showBiome = true;
    /** Show recent player movement as fading red dots on both map surfaces. */
    public boolean playerTrailEnabled = true;
    /** Serialized only by schema v2; retained so old files can be migrated. */
    @Deprecated
    public Integer playerTrailDurationMinutes;
    /** Wall-clock retention window for player trail samples. */
    public int playerTrailDurationSeconds = DEFAULT_PLAYER_TRAIL_DURATION_SECONDS;
    /** Player trail dot diameter in screen pixels. */
    public int playerTrailDotSize = DEFAULT_PLAYER_TRAIL_DOT_SIZE;
    /** Fullscreen map only: subtle chunk-border grid with a highlight on the hovered chunk. */
    public boolean fullmapChunkGrid = true;
    /** Fullscreen map only: chunk-grid line opacity in percent; 25 reproduces the old 0x40 alpha. */
    public int fullmapChunkGridOpacity = 25;
    public static final int MIN_FULLMAP_CHUNK_GRID_OPACITY = 0;
    public static final int MAX_FULLMAP_CHUNK_GRID_OPACITY = 100;
    /** Copy the private annotation layer onto the minimap HUD. Fullscreen annotations remain visible. */
    public boolean annotationsOnHud = true;
    /** Fullscreen annotation eraser diameter in screen pixels. */
    public int annotationEraserSize = DEFAULT_ANNOTATION_ERASER_SIZE;
    /** Last requested fullscreen base plane; unavailable server-authoritative modes fall back safely. */
    public FullscreenDisplayMode fullscreenDisplayMode = FullscreenDisplayMode.TERRAIN;
    /** Local presentation choice for server chunk levels. */
    public ChunkLoadDisplay chunkLoadDisplay = ChunkLoadDisplay.BOTH;
    public ChunkLoadDetailMode chunkLoadDetailMode = ChunkLoadDetailMode.BANDS;

    /** cave-nether-layers.md §1/§6: manual pin, or AUTO for the per-dimension automatic detection. */
    public LayerOverride layerOverride = LayerOverride.AUTO;
    /** Minimap/fullscreen-map info line: a small text label naming the currently active layer. */
    public boolean showLayerIndicator = true;
    /** Fixed-band Y for the Overworld fixed-height preset. */
    public int caveSliceY = 32;
    /** Fixed-band Y for the Nether below-bedrock preset. */
    public int netherSliceY = 64;
    /**
     * VoxelMap-style day/night + block-light darkening on the SURFACE layer only (cave/nether/end
     * layers always keep their baked light). Off = exactly today's fixed-brightness rendering.
     */
    public boolean dynamicLighting = true;
    /** Shade Nether ceiling bedrock brightness based on 1–5 layer column thickness. Off = uniform bedrock color. */
    public boolean showNetherCeilingBedrockThickness = true;
    /** Keeps the historical Conflux renderer by default; XAERO is an explicit presentation choice. */
    public MapColorStyle mapColorStyle = MapColorStyle.CONFLUX;
    /** Paint for scanned VOID columns; OFF keeps them transparent like unexplored ones. */
    public VoidColumnColor voidColumnColor = VoidColumnColor.DARK_INDIGO;
    /** Map quality level controlling LOD scale transition points. */
    public MapQuality mapQuality = MapQuality.BALANCED;
    public int fullscreenMinZoomPercent = DEFAULT_FULLSCREEN_ZOOM_LIMIT_PERCENT;
    public int fullscreenMaxZoomPercent = DEFAULT_FULLSCREEN_ZOOM_LIMIT_PERCENT;
    public boolean fullscreenLoadedRangeVisible = false;
    public LoadedRangeStyle fullscreenLoadedRangeStyle = LoadedRangeStyle.DIM;
    public int fullscreenUnloadedBrightnessPercent = 50;

    /** Visible-capture target per tick; scales the synchronous sampling window (CaptureTickBudget). */
    public int snapshotBudgetPerTick = 8;
    /** Tick window during which packet-driven marks on a just-captured chunk are deferred; 0 disables. */
    public int recaptureHoldoffTicks = 10;
    public int gpuTileCacheLimit = 256;
    /**
     * Shared worker-pool sizing mode; applied when the client services start, so a
     * change takes effect on the next game launch.
     */
    public WorkerThreadMode workerThreadMode = WorkerThreadMode.AUTO;
    /** Worker-pool size used while {@link #workerThreadMode} is {@link WorkerThreadMode#CUSTOM}. */
    public int workerThreadCount = DEFAULT_CUSTOM_WORKER_THREADS;

    /** Master toggle for the whole entity-radar overlay (docs/reference-specs/radar-icons.md sec 4). */
    public boolean radarEnabled = true;
    /** Default minimap marker detail; the player-list key can still temporarily expand dots. */
    public RadarDisplayMode radarDisplayMode = RadarDisplayMode.PORTRAITS;
    public boolean radarShowPlayers = true;
    public boolean radarShowHostile = true;
    /** Friendly and neutral mobs; enabled so a fresh install exposes the complete entity radar. */
    public boolean radarShowPassive = true;
    /** Dropped items, vehicles, projectiles, and defensive fallback targets. */
    public boolean radarShowOther = true;
    /**
     * Per-entity-type visibility overrides for the entity radar, keyed by registry id
     * (e.g. {@code minecraft:creeper}). An absent key follows the category toggles
     * above; {@code true}/{@code false} force that type shown/hidden regardless of
     * its category toggle. The player type is managed by {@link #radarShowPlayers}.
     */
    public Map<String, Boolean> radarEntityTypeVisibility = new LinkedHashMap<>();
    public boolean radarShowPlayerNames = true;
    /**
     * Show player name labels on the minimap without holding the player-list key. The
     * fullscreen map always honors {@link #radarShowPlayerNames}; this only lifts the
     * minimap's key-held requirement, and {@link #radarShowPlayerNames} stays the master
     * switch. Ships off to keep the default minimap uncluttered.
     */
    public boolean radarAlwaysShowPlayerNames;
    public int radarMaxEntities = 100;
    /** Draw an outline around radar portraits; retained name keeps older config files compatible. */
    public boolean radarPlayerIconOutlineEnabled = true;
    /** Radar portrait outline thickness in screen pixels; zero disables the outline. */
    public int radarIconOutlineThickness = DEFAULT_RADAR_ICON_OUTLINE_THICKNESS;
    /** Screen-pixel size shared by entity faces and item-form radar icons. */
    public int radarIconSize = DEFAULT_RADAR_ICON_SIZE;
    /** Retention window for a highlighted player's last position after changing dimension. */
    public int radarPlayerHighlightGhostSeconds =
        DEFAULT_RADAR_PLAYER_HIGHLIGHT_GHOST_SECONDS;
    /** 3-D straight-line blocks; 0 means "no cutoff" (see waypoint-ux.md S7). */
    public int waypointRenderDistance = DEFAULT_WAYPOINT_RENDER_DISTANCE;
    /** Show private, client-owned waypoints on every map/world rendering surface. */
    public boolean localWaypointsVisible = true;
    /** In singleplayer, scan unexplored map regions straight from the save's .mca files. */
    public boolean mcaBackfillEnabled = true;
    /** Show server-synchronized public waypoints on every map/world rendering surface. */
    public boolean sharedWaypointsVisible = true;
    /** Public waypoint IDs allowed to render from the portal-linked dimension on this client. */
    public Set<String> sharedWaypointCrossDimensionVisibleIds = new LinkedHashSet<>();
    /**
     * Per-public-waypoint Y shown when that waypoint renders from the portal-linked dimension
     * on this client; absent ids keep the waypoint's own Y. Keyed by id string like the
     * cross-dimension allowlist because the override is the same kind of viewer preference.
     */
    public Map<String, Double> sharedWaypointCrossDimensionYById = new LinkedHashMap<>();
    /** Public waypoint ids this player hid with the list's eye toggle; purely client-side. */
    public Set<String> hiddenSharedWaypointIds = new LinkedHashSet<>();
    /** Public group ids (plus the empty ungrouped key) this player folded in the list. */
    public Set<String> collapsedSharedWaypointGroupIds = new LinkedHashSet<>();
    /**
     * Show this world's seed-sibling sub-world waypoints on every rendering surface. Siblings are
     * other world namespaces under the same server address whose observed hashed seed matches; the
     * toggle ships off so nothing appears until the player opts in.
     */
    public boolean crossWorldWaypointsVisible;
    /** Latest hashed seed observed per multiplayer world identity; powers sibling grouping. */
    public CrossWorldSeedObservations crossWorldSeedObservations = new CrossWorldSeedObservations();
    public boolean waypointEdgeIndicatorsEnabled = true;
    /** Death points kept per dimension, oldest auto-pruned; 0 disables creating new ones. */
    public int deathPointsKept = 5;
    /** In-world vertical beam at each visible waypoint's column (see {@code mc.ui.world.WaypointWorldRenderer}). */
    public boolean waypointBeamsEnabled = true;
    /** In-world floating name/distance label above each visible waypoint. */
    public boolean waypointLabelsEnabled = true;
    /** Opacity percentage for the whole in-world waypoint label (icon, expanded panel background and text); map icons are unchanged. */
    public int waypointIconOpacity = DEFAULT_WAYPOINT_ICON_OPACITY;
    /** Opacity retained by non-highlighted waypoints while a highlight is active. */
    public int waypointHighlightDimOpacity = DEFAULT_WAYPOINT_HIGHLIGHT_DIM_OPACITY;
    /**
     * Show the temporary highlighted map location from the portal-linked dimension with
     * converted coordinates, and keep that highlight alive across same-world dimension
     * changes (see {@link cn.net.rms.confluxmap.core.waypoint.DimensionScale}).
     */
    public boolean highlightCrossDimensionVisible = true;
    /** Command template used by the fullscreen map's teleport action. */
    public String teleportCommand = DEFAULT_TELEPORT_COMMAND;
    /** Close the fullscreen map after its teleport action sends the command. */
    public boolean teleportCloseMap;
    /** Which tab the waypoint list opens on when summoned by the mod's own hotkey. */
    public WaypointListTab waypointListDefaultTab = WaypointListTab.LOCAL;
    /** Which dimensions the waypoint list shows when summoned by the mod's own hotkey. */
    public WaypointListDefaultDimension waypointListDefaultDimension = WaypointListDefaultDimension.CURRENT;
    /**
     * Apparent size of the in-world waypoint label, as a percentage of the distance-compensated
     * default. Scales the icon plate, background panel, and both text lines together.
     */
    public int waypointLabelScalePercent = DEFAULT_WAYPOINT_LABEL_SCALE_PERCENT;
    /** Waypoint icon plate size on the fullscreen map in pixels; the minimap scales proportionally. */
    public int waypointMapIconSize = DEFAULT_WAYPOINT_MAP_ICON_SIZE;

    /** Master toggle for activated-portal markers (nether/end portals, end gateways) on both map surfaces. */
    public boolean portalMarkersEnabled = true;
    public boolean fullscreenNetherPortalsVisible = true;
    public boolean fullscreenEndGatewaysVisible = true;
    /** Draw the portal icon plate at each marker's anchor; the chunk highlight is a separate option. */
    public boolean portalIconsEnabled = true;
    /** Custom nether-portal icon texture (resource location); empty keeps the built-in vanilla stand-in. */
    public String portalIconTextureNether = "";
    /** Custom end-portal icon texture (resource location); empty keeps the built-in vanilla stand-in. */
    public String portalIconTextureEnd = "";
    /** Custom end-gateway icon texture (resource location); empty keeps the built-in vanilla stand-in. */
    public String portalIconTextureGateway = "";
    /** Portal icon plate size in screen pixels, shared by minimap and fullscreen map. */
    public int portalIconSize = DEFAULT_PORTAL_ICON_SIZE;
    /** Portal icon opacity percentage, applied to plate and texture together. */
    public int portalIconOpacity = DEFAULT_PORTAL_ICON_OPACITY;
    /** Fill the chunk containing each portal marker with a translucent color. */
    public boolean portalChunkHighlightEnabled = true;
    /** Preset fill color for the chunk highlight. */
    public PortalHighlightColor portalHighlightColor = PortalHighlightColor.PURPLE;
    /** Hide portal icons at or below this fullscreen-map zoom multiplier. */
    public double portalIconHideZoom = DEFAULT_PORTAL_ICON_HIDE_ZOOM;

    /** Master toggle for the seed-predicted fullscreen-map underlay. */
    public boolean predictionEnabled = true;
    /**
     * Engine for the predicted underlay: GPU uses the OpenCL executor when the machine has a
     * working device and silently serves the CPU reference otherwise; CPU never touches the
     * GPU; AUTO serves whichever side the one-time hardware benchmark measured faster (GPU
     * while undecided). All backends produce the same baseline, so residual patches remain
     * compatible.
     */
    public PredictionBackend predictionBackend = PredictionBackend.AUTO;
    /**
     * Client-side opt-out for the companion handshake / correction sync. When false the client
     * skips HELLO_C2S and never sends MAP_VIEW_REQ; the predicted underlay still works in
     * singleplayer. S5's request planner reads this flag; S3 only adds it so the config schema
     * is stable before the sync loop lands.
     */
    public boolean predictionNetworkSync = true;
    /** View filter for the predicted plane; EVERYWHERE is the honest default. */
    public PredictionViewMode predictionViewMode = PredictionViewMode.EVERYWHERE;
    public boolean predictionShowStructures = true;
    /** Hide fullscreen-map structure markers at or below this displayed zoom multiplier. */
    public double predictionStructureIconHideZoom = DEFAULT_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM;
    /** Structure marker icon size on the fullscreen map in screen pixels. */
    public int predictionStructureIconSize = DEFAULT_STRUCTURE_ICON_SIZE;
    /** Draw the framed border around structure icons on the fullscreen map. */
    public boolean predictionStructureBorderEnabled = true;
    /** Colored ring thickness of the structure icon border in screen pixels. */
    public int predictionStructureBorderThickness = DEFAULT_STRUCTURE_BORDER_THICKNESS;
    /** Preset border color for candidate (unverified) structure markers. */
    public StructureBorderColor predictionStructureCandidateBorderColor = StructureBorderColor.BLUE;
    /** Preset border color for verified structure markers. */
    public StructureBorderColor predictionStructureVerifiedBorderColor = StructureBorderColor.GREEN;
    /** Schema-v4 setting retained solely to migrate the incorrectly exposed blocks-per-pixel value. */
    @Deprecated
    public Double predictionStructureIconHideScale;
    /** Schema-v3 setting retained solely to migrate old discrete LOD values. */
    @Deprecated
    public Integer predictionStructureMaxLod;
    /** Per-version and per-dimension structure-type visibility profiles. */
    public StructureVisibilityConfig predictionStructureVisibility = new StructureVisibilityConfig();
    /** Client-only multiplayer seed choices, isolated by the current world identity. */
    public ManualSeedConfig predictionManualSeeds = new ManualSeedConfig();
    /** Pan-settle debounce, clamped to 100..2000 ms. */
    public int predictionDebounceMs = 300;

    /** Startup GitHub release probe; drives the chat notice and the fullscreen-map badge. */
    public boolean updateCheckEnabled = true;

    /** Fade-and-scale reveal when the mod's own screens and popups open. */
    public boolean uiTransitionsEnabled = true;
    /** Reveal duration tier for {@link #uiTransitionsEnabled}. */
    public UiTransitionSpeed uiTransitionSpeed = UiTransitionSpeed.STANDARD;
    /** Visual skin for screen buttons and toolbar controls. */
    public ControlStyle controlStyle = ControlStyle.CONFLUX;

    /** Permanent local opt-out for the unsupported-platform startup warning. */
    public boolean unsupportedPlatformWarningDismissed;

    /** Cumulative client-open time used only to schedule the optional survey chat reminder. */
    public long surveyReminderGameOpenMillis;
    /** Cumulative client-open time at which the next survey reminder becomes due. */
    public long surveyReminderNextPromptAtMillis = SurveyReminderSchedule.FIRST_DELAY_MILLIS;
    /** Permanent local opt-out selected through the survey reminder's chat action. */
    public boolean surveyReminderDismissed;

    // The three deprecated migration inputs are consumed by normalize(), not carried into copies.
    private static final List<CopyField<?>> COPY_FIELDS = List.of(
        field(c -> c.schemaVersion, (c, v) -> c.schemaVersion = v),
        field(c -> c.minimapEnabled, (c, v) -> c.minimapEnabled = v),
        field(c -> c.mapDimensionKey, (c, v) -> c.mapDimensionKey = v),
        field(c -> c.minimapCorner, (c, v) -> c.minimapCorner = v),
        field(c -> c.minimapPositionX, (c, v) -> c.minimapPositionX = v),
        field(c -> c.minimapPositionY, (c, v) -> c.minimapPositionY = v),
        field(c -> c.minimapHudAvoidance, (c, v) -> c.minimapHudAvoidance = v),
        field(c -> c.minimapShape, (c, v) -> c.minimapShape = v),
        field(c -> c.playerMarkerStyle, (c, v) -> c.playerMarkerStyle = v),
        field(c -> c.minimapSize, (c, v) -> c.minimapSize = v),
        field(c -> c.minimapRotate, (c, v) -> c.minimapRotate = v),
        field(c -> c.minimapBackgroundOpacity, (c, v) -> c.minimapBackgroundOpacity = v),
        field(c -> c.minimapZoomIndex, (c, v) -> c.minimapZoomIndex = v),
        field(c -> c.showCoordinates, (c, v) -> c.showCoordinates = v),
        field(c -> c.showBiome, (c, v) -> c.showBiome = v),
        field(c -> c.playerTrailEnabled, (c, v) -> c.playerTrailEnabled = v),
        field(c -> c.playerTrailDurationSeconds, (c, v) -> c.playerTrailDurationSeconds = v),
        field(c -> c.playerTrailDotSize, (c, v) -> c.playerTrailDotSize = v),
        field(c -> c.fullmapChunkGrid, (c, v) -> c.fullmapChunkGrid = v),
        field(c -> c.fullmapChunkGridOpacity, (c, v) -> c.fullmapChunkGridOpacity = v),
        field(c -> c.annotationsOnHud, (c, v) -> c.annotationsOnHud = v),
        field(c -> c.annotationEraserSize, (c, v) -> c.annotationEraserSize = v),
        field(c -> c.fullscreenDisplayMode, (c, v) -> c.fullscreenDisplayMode = v),
        field(c -> c.chunkLoadDisplay, (c, v) -> c.chunkLoadDisplay = v),
        field(c -> c.chunkLoadDetailMode, (c, v) -> c.chunkLoadDetailMode = v),
        field(c -> c.layerOverride, (c, v) -> c.layerOverride = v),
        field(c -> c.showLayerIndicator, (c, v) -> c.showLayerIndicator = v),
        field(c -> c.caveSliceY, (c, v) -> c.caveSliceY = v),
        field(c -> c.netherSliceY, (c, v) -> c.netherSliceY = v),
        field(c -> c.dynamicLighting, (c, v) -> c.dynamicLighting = v),
        field(c -> c.showNetherCeilingBedrockThickness, (c, v) -> c.showNetherCeilingBedrockThickness = v),
        field(c -> c.mapColorStyle, (c, v) -> c.mapColorStyle = v),
        field(c -> c.voidColumnColor, (c, v) -> c.voidColumnColor = v),
        field(c -> c.mapQuality, (c, v) -> c.mapQuality = v),
        field(c -> c.fullscreenMinZoomPercent, (c, v) -> c.fullscreenMinZoomPercent = v),
        field(c -> c.fullscreenMaxZoomPercent, (c, v) -> c.fullscreenMaxZoomPercent = v),
        field(c -> c.fullscreenLoadedRangeVisible, (c, v) -> c.fullscreenLoadedRangeVisible = v),
        field(c -> c.fullscreenLoadedRangeStyle, (c, v) -> c.fullscreenLoadedRangeStyle = v),
        field(c -> c.fullscreenUnloadedBrightnessPercent, (c, v) -> c.fullscreenUnloadedBrightnessPercent = v),
        field(c -> c.snapshotBudgetPerTick, (c, v) -> c.snapshotBudgetPerTick = v),
        field(c -> c.recaptureHoldoffTicks, (c, v) -> c.recaptureHoldoffTicks = v),
        field(c -> c.gpuTileCacheLimit, (c, v) -> c.gpuTileCacheLimit = v),
        field(c -> c.workerThreadMode, (c, v) -> c.workerThreadMode = v),
        field(c -> c.workerThreadCount, (c, v) -> c.workerThreadCount = v),
        field(c -> c.portalMarkersEnabled, (c, v) -> c.portalMarkersEnabled = v),
        field(c -> c.fullscreenNetherPortalsVisible, (c, v) -> c.fullscreenNetherPortalsVisible = v),
        field(c -> c.fullscreenEndGatewaysVisible, (c, v) -> c.fullscreenEndGatewaysVisible = v),
        field(c -> c.portalIconsEnabled, (c, v) -> c.portalIconsEnabled = v),
        field(c -> c.portalIconTextureNether, (c, v) -> c.portalIconTextureNether = v),
        field(c -> c.portalIconTextureEnd, (c, v) -> c.portalIconTextureEnd = v),
        field(c -> c.portalIconTextureGateway, (c, v) -> c.portalIconTextureGateway = v),
        field(c -> c.portalIconSize, (c, v) -> c.portalIconSize = v),
        field(c -> c.portalIconOpacity, (c, v) -> c.portalIconOpacity = v),
        field(c -> c.portalChunkHighlightEnabled, (c, v) -> c.portalChunkHighlightEnabled = v),
        field(c -> c.portalHighlightColor, (c, v) -> c.portalHighlightColor = v),
        field(c -> c.portalIconHideZoom, (c, v) -> c.portalIconHideZoom = v),
        field(c -> c.radarEnabled, (c, v) -> c.radarEnabled = v),
        field(c -> c.radarDisplayMode, (c, v) -> c.radarDisplayMode = v),
        field(c -> c.radarShowPlayers, (c, v) -> c.radarShowPlayers = v),
        field(c -> c.radarShowHostile, (c, v) -> c.radarShowHostile = v),
        field(c -> c.radarShowPassive, (c, v) -> c.radarShowPassive = v),
        field(c -> c.radarShowOther, (c, v) -> c.radarShowOther = v),
        field(c -> c.radarShowPlayerNames, (c, v) -> c.radarShowPlayerNames = v),
        field(c -> c.radarAlwaysShowPlayerNames, (c, v) -> c.radarAlwaysShowPlayerNames = v),
        field(c -> c.radarMaxEntities, (c, v) -> c.radarMaxEntities = v),
        field(c -> c.radarPlayerIconOutlineEnabled, (c, v) -> c.radarPlayerIconOutlineEnabled = v),
        field(c -> c.radarIconOutlineThickness, (c, v) -> c.radarIconOutlineThickness = v),
        field(c -> c.radarIconSize, (c, v) -> c.radarIconSize = v),
        field(c -> c.radarPlayerHighlightGhostSeconds, (c, v) -> c.radarPlayerHighlightGhostSeconds = v),
        field(c -> c.waypointRenderDistance, (c, v) -> c.waypointRenderDistance = v),
        field(c -> c.localWaypointsVisible, (c, v) -> c.localWaypointsVisible = v),
        field(c -> c.mcaBackfillEnabled, (c, v) -> c.mcaBackfillEnabled = v),
        field(c -> c.sharedWaypointsVisible, (c, v) -> c.sharedWaypointsVisible = v),
        field(c -> c.sharedWaypointCrossDimensionVisibleIds, (c, v) -> c.sharedWaypointCrossDimensionVisibleIds = v,
            ConfluxConfig::copySet),
        field(c -> c.sharedWaypointCrossDimensionYById, (c, v) -> c.sharedWaypointCrossDimensionYById = v,
            ConfluxConfig::copyMap),
        field(c -> c.radarEntityTypeVisibility, (c, v) -> c.radarEntityTypeVisibility = v,
            ConfluxConfig::copyMap),
        field(c -> c.hiddenSharedWaypointIds, (c, v) -> c.hiddenSharedWaypointIds = v,
            ConfluxConfig::copySet),
        field(c -> c.collapsedSharedWaypointGroupIds, (c, v) -> c.collapsedSharedWaypointGroupIds = v,
            ConfluxConfig::copySet),
        field(c -> c.crossWorldWaypointsVisible, (c, v) -> c.crossWorldWaypointsVisible = v),
        field(c -> c.crossWorldSeedObservations, (c, v) -> c.crossWorldSeedObservations = v,
            v -> v == null ? new CrossWorldSeedObservations() : v.copy()),
        field(c -> c.waypointEdgeIndicatorsEnabled, (c, v) -> c.waypointEdgeIndicatorsEnabled = v),
        field(c -> c.deathPointsKept, (c, v) -> c.deathPointsKept = v),
        field(c -> c.waypointBeamsEnabled, (c, v) -> c.waypointBeamsEnabled = v),
        field(c -> c.waypointLabelsEnabled, (c, v) -> c.waypointLabelsEnabled = v),
        field(c -> c.waypointIconOpacity, (c, v) -> c.waypointIconOpacity = v),
        field(c -> c.waypointHighlightDimOpacity, (c, v) -> c.waypointHighlightDimOpacity = v),
        field(c -> c.highlightCrossDimensionVisible, (c, v) -> c.highlightCrossDimensionVisible = v),
        field(c -> c.teleportCommand, (c, v) -> c.teleportCommand = v),
        field(c -> c.teleportCloseMap, (c, v) -> c.teleportCloseMap = v),
        field(c -> c.waypointListDefaultTab, (c, v) -> c.waypointListDefaultTab = v),
        field(c -> c.waypointListDefaultDimension, (c, v) -> c.waypointListDefaultDimension = v),
        field(c -> c.waypointLabelScalePercent, (c, v) -> c.waypointLabelScalePercent = v),
        field(c -> c.waypointMapIconSize, (c, v) -> c.waypointMapIconSize = v),
        field(c -> c.predictionEnabled, (c, v) -> c.predictionEnabled = v),
        field(c -> c.predictionBackend, (c, v) -> c.predictionBackend = v),
        field(c -> c.predictionNetworkSync, (c, v) -> c.predictionNetworkSync = v),
        field(c -> c.predictionViewMode, (c, v) -> c.predictionViewMode = v),
        field(c -> c.predictionShowStructures, (c, v) -> c.predictionShowStructures = v),
        field(c -> c.predictionStructureIconHideZoom, (c, v) -> c.predictionStructureIconHideZoom = v),
        field(c -> c.predictionStructureIconSize, (c, v) -> c.predictionStructureIconSize = v),
        field(c -> c.predictionStructureBorderEnabled, (c, v) -> c.predictionStructureBorderEnabled = v),
        field(c -> c.predictionStructureBorderThickness, (c, v) -> c.predictionStructureBorderThickness = v),
        field(c -> c.predictionStructureCandidateBorderColor, (c, v) -> c.predictionStructureCandidateBorderColor = v),
        field(c -> c.predictionStructureVerifiedBorderColor, (c, v) -> c.predictionStructureVerifiedBorderColor = v),
        field(c -> c.predictionStructureVisibility, (c, v) -> c.predictionStructureVisibility = v,
            v -> v == null ? new StructureVisibilityConfig() : v.copy()),
        field(c -> c.predictionManualSeeds, (c, v) -> c.predictionManualSeeds = v,
            v -> v == null ? new ManualSeedConfig() : v.copy()),
        field(c -> c.predictionDebounceMs, (c, v) -> c.predictionDebounceMs = v),
        field(c -> c.updateCheckEnabled, (c, v) -> c.updateCheckEnabled = v),
        field(c -> c.uiTransitionsEnabled, (c, v) -> c.uiTransitionsEnabled = v),
        field(c -> c.uiTransitionSpeed, (c, v) -> c.uiTransitionSpeed = v),
        field(c -> c.controlStyle, (c, v) -> c.controlStyle = v),
        field(c -> c.unsupportedPlatformWarningDismissed, (c, v) -> c.unsupportedPlatformWarningDismissed = v),
        field(c -> c.surveyReminderGameOpenMillis, (c, v) -> c.surveyReminderGameOpenMillis = v),
        field(c -> c.surveyReminderNextPromptAtMillis, (c, v) -> c.surveyReminderNextPromptAtMillis = v),
        field(c -> c.surveyReminderDismissed, (c, v) -> c.surveyReminderDismissed = v)
    );

    private record CopyField<T>(
        Function<ConfluxConfig, T> read,
        BiConsumer<ConfluxConfig, T> write,
        UnaryOperator<T> copyValue
    ) {
        void copy(final ConfluxConfig source, final ConfluxConfig target) {
            write.accept(target, copyValue.apply(read.apply(source)));
        }
    }

    private static <T> CopyField<T> field(
        final Function<ConfluxConfig, T> read,
        final BiConsumer<ConfluxConfig, T> write
    ) {
        return field(read, write, UnaryOperator.identity());
    }

    private static <T> CopyField<T> field(
        final Function<ConfluxConfig, T> read,
        final BiConsumer<ConfluxConfig, T> write,
        final UnaryOperator<T> copyValue
    ) {
        return new CopyField<>(read, write, copyValue);
    }

    private static <K, V> Map<K, V> copyMap(final Map<K, V> value) {
        return value == null ? new LinkedHashMap<>() : new LinkedHashMap<>(value);
    }

    private static <T> Set<T> copySet(final Set<T> value) {
        return value == null ? new LinkedHashSet<>() : new LinkedHashSet<>(value);
    }

    public ConfluxConfig copy() {
        final ConfluxConfig target = new ConfluxConfig();
        for (final CopyField<?> field : COPY_FIELDS) {
            field.copy(this, target);
        }
        return target;
    }

    public boolean isSharedWaypointCrossDimensionVisible(final UUID waypointId) {
        return waypointId != null
            && sharedWaypointCrossDimensionVisibleIds.contains(waypointId.toString());
    }

    public void setSharedWaypointCrossDimensionVisible(
        final UUID waypointId,
        final boolean visible
    ) {
        if (waypointId == null) {
            return;
        }
        if (visible) {
            sharedWaypointCrossDimensionVisibleIds.add(waypointId.toString());
        } else {
            sharedWaypointCrossDimensionVisibleIds.remove(waypointId.toString());
        }
    }

    /** This client's Y override for the public waypoint, or null to keep its own Y. */
    public Double sharedWaypointCrossDimensionY(final UUID waypointId) {
        if (waypointId == null) {
            return null;
        }
        return sharedWaypointCrossDimensionYById.get(waypointId.toString());
    }

    /** Stores (or clears with null) this client's Y override for the public waypoint. */
    public void setSharedWaypointCrossDimensionY(final UUID waypointId, final Double y) {
        if (waypointId == null) {
            return;
        }
        if (y == null || !Double.isFinite(y)) {
            sharedWaypointCrossDimensionYById.remove(waypointId.toString());
        } else {
            sharedWaypointCrossDimensionYById.put(waypointId.toString(), y);
        }
    }

    /** True when this player hid the public waypoint with the list's eye toggle. */
    public boolean isHiddenSharedWaypoint(final UUID waypointId) {
        return waypointId != null && hiddenSharedWaypointIds.contains(waypointId.toString());
    }

    public void setHiddenSharedWaypoint(final UUID waypointId, final boolean hidden) {
        if (waypointId == null) {
            return;
        }
        if (hidden) {
            hiddenSharedWaypointIds.add(waypointId.toString());
        } else {
            hiddenSharedWaypointIds.remove(waypointId.toString());
        }
    }

    /** True when this player folded the public group; the empty key is the ungrouped bucket. */
    public boolean isSharedWaypointGroupCollapsed(final String groupKey) {
        return groupKey != null && collapsedSharedWaypointGroupIds.contains(groupKey);
    }

    public void setSharedWaypointGroupCollapsed(final String groupKey, final boolean collapsed) {
        if (groupKey == null) {
            return;
        }
        if (collapsed) {
            collapsedSharedWaypointGroupIds.add(groupKey);
        } else {
            collapsedSharedWaypointGroupIds.remove(groupKey);
        }
    }

    /** Advances to the next minimap zoom level, wrapping after the final level. */
    public void cycleMinimapZoom() {
        minimapZoomIndex = (minimapZoomIndex + 1) % MINIMAP_ZOOM_LEVEL_COUNT;
    }

    /** Custom icon texture resource location for the portal kind; empty keeps the built-in default. */
    public boolean fullscreenPortalIconVisible(PortalKind kind) {
        return switch (kind) {
            case NETHER_PORTAL -> fullscreenNetherPortalsVisible;
            case END_GATEWAY -> fullscreenEndGatewaysVisible;
            case END_PORTAL -> true;
        };
    }

    public String portalIconTexture(final PortalKind kind) {
        return switch (kind) {
            case NETHER_PORTAL -> portalIconTextureNether;
            case END_PORTAL -> portalIconTextureEnd;
            case END_GATEWAY -> portalIconTextureGateway;
        };
    }

    /** Stores (or clears with empty/null) the custom icon texture for the portal kind. */
    public void setPortalIconTexture(final PortalKind kind, final String texture) {
        final String trimmed = texture == null ? "" : texture.trim();
        switch (kind) {
            case NETHER_PORTAL -> portalIconTextureNether = trimmed;
            case END_PORTAL -> portalIconTextureEnd = trimmed;
            case END_GATEWAY -> portalIconTextureGateway = trimmed;
        }
    }

    public static double fullscreenZoomLimit(final double originalMultiplier, final int percent) {
        return fullscreenZoomLimit(originalMultiplier, percent, MIN_FULLSCREEN_ZOOM_LIMIT_PERCENT);
    }

    public static double fullscreenZoomLimit(
        final double originalMultiplier,
        final int percent,
        final int minPercent
    ) {
        return originalMultiplier * normalizedFullscreenZoomPercent(percent, minPercent) / 100.0;
    }

    /** The renderer uses blocks per pixel, the reciprocal of the displayed zoom multiplier. */
    public double clampFullscreenMapScale(final double blocksPerPixel) {
        return clamp(
            blocksPerPixel,
            1.0 / fullscreenZoomLimit(
                ORIGINAL_FULLSCREEN_MAX_ZOOM,
                fullscreenMaxZoomPercent,
                MIN_FULLSCREEN_ZOOM_LIMIT_PERCENT
            ),
            1.0 / fullscreenZoomLimit(
                ORIGINAL_FULLSCREEN_MIN_ZOOM,
                fullscreenMinZoomPercent,
                MIN_FULLSCREEN_MIN_ZOOM_LIMIT_PERCENT
            )
        );
    }

    private static int normalizedFullscreenZoomPercent(final int percent, final int minPercent) {
        return clamp(percent, minPercent, MAX_FULLSCREEN_ZOOM_LIMIT_PERCENT);
    }

    /** Clamp out-of-range values loaded from a hand-edited file. */
    public void normalize() {
        fullscreenMinZoomPercent = normalizedFullscreenZoomPercent(
            fullscreenMinZoomPercent,
            MIN_FULLSCREEN_MIN_ZOOM_LIMIT_PERCENT
        );
        fullscreenMaxZoomPercent = normalizedFullscreenZoomPercent(
            fullscreenMaxZoomPercent,
            MIN_FULLSCREEN_ZOOM_LIMIT_PERCENT
        );
        if (fullscreenLoadedRangeStyle == null) {
            fullscreenLoadedRangeStyle = LoadedRangeStyle.DIM;
        }
        fullscreenUnloadedBrightnessPercent = clamp(fullscreenUnloadedBrightnessPercent, 0, 100);
        if (schemaVersion < 2) {
            final MinimapPlacement.Position migrated = MinimapPlacement.fromLegacyCorner(minimapCorner);
            minimapPositionX = migrated.x();
            minimapPositionY = migrated.y();
        }
        minimapCorner = null;
        final MinimapPlacement.Position position = MinimapPlacement.normalize(minimapPositionX, minimapPositionY);
        minimapPositionX = position.x();
        minimapPositionY = position.y();
        if (minimapShape == null) {
            minimapShape = Shape.SQUARE;
        }
        if (playerMarkerStyle == null) {
            playerMarkerStyle = PlayerMarkerStyle.MODERN;
        }
        if (controlStyle == null) {
            controlStyle = ControlStyle.CONFLUX;
        }
        if (mapDimensionKey == null) {
            mapDimensionKey = DEFAULT_MAP_DIMENSION_KEY;
        }
        if (layerOverride == null) {
            layerOverride = LayerOverride.AUTO;
        }
        if (waypointListDefaultTab == null) {
            waypointListDefaultTab = WaypointListTab.LOCAL;
        }
        if (waypointListDefaultDimension == null) {
            waypointListDefaultDimension = WaypointListDefaultDimension.CURRENT;
        }
        if (fullscreenDisplayMode == null) {
            fullscreenDisplayMode = FullscreenDisplayMode.TERRAIN;
        }
        if (chunkLoadDisplay == null) {
            chunkLoadDisplay = ChunkLoadDisplay.BOTH;
        }
        if (chunkLoadDetailMode == null) {
            chunkLoadDetailMode = ChunkLoadDetailMode.BANDS;
        }
        if (mapColorStyle == null) {
            mapColorStyle = MapColorStyle.CONFLUX;
        }
        if (mapQuality == null) {
            mapQuality = MapQuality.BALANCED;
        }
        if (radarDisplayMode == null) {
            radarDisplayMode = RadarDisplayMode.PORTRAITS;
        }
        if (predictionBackend == null) {
            predictionBackend = PredictionBackend.AUTO;
        }
        if (sharedWaypointCrossDimensionVisibleIds == null) {
            sharedWaypointCrossDimensionVisibleIds = new LinkedHashSet<>();
        }
        if (sharedWaypointCrossDimensionYById == null) {
            sharedWaypointCrossDimensionYById = new LinkedHashMap<>();
        }
        if (radarEntityTypeVisibility == null) {
            radarEntityTypeVisibility = new LinkedHashMap<>();
        }
        radarEntityTypeVisibility.entrySet().removeIf(
            e -> e.getKey() == null || e.getValue() == null
        );
        sharedWaypointCrossDimensionYById.values().removeIf(
            y -> y == null || !Double.isFinite(y)
        );
        if (schemaVersion < 3 && playerTrailDurationMinutes != null) {
            final long legacyDurationSeconds = playerTrailDurationMinutes.longValue() * 60L;
            playerTrailDurationSeconds = (int) Math.max(
                MIN_PLAYER_TRAIL_DURATION_SECONDS,
                Math.min(MAX_PLAYER_TRAIL_DURATION_SECONDS, legacyDurationSeconds)
            );
        }
        playerTrailDurationMinutes = null;
        if (schemaVersion < 10 && playerTrailDurationSeconds == LEGACY_PLAYER_TRAIL_DURATION_SECONDS) {
            // Schema v9 shipped 120 s as the default; only that exact value collapses.
            // The clamp below still maps out-of-range values to the 120 s maximum.
            playerTrailDurationSeconds = DEFAULT_PLAYER_TRAIL_DURATION_SECONDS;
        }
        minimapSize = clamp(minimapSize, 64, 256);
        minimapZoomIndex = clamp(minimapZoomIndex, 0, MINIMAP_ZOOM_LEVEL_COUNT - 1);
        minimapBackgroundOpacity = clamp(
            minimapBackgroundOpacity, MIN_MINIMAP_BACKGROUND_OPACITY, MAX_MINIMAP_BACKGROUND_OPACITY
        );
        playerTrailDurationSeconds = clamp(
            playerTrailDurationSeconds,
            MIN_PLAYER_TRAIL_DURATION_SECONDS,
            MAX_PLAYER_TRAIL_DURATION_SECONDS
        );
        playerTrailDotSize = clamp(
            playerTrailDotSize,
            MIN_PLAYER_TRAIL_DOT_SIZE,
            MAX_PLAYER_TRAIL_DOT_SIZE
        );
        annotationEraserSize = clamp(
            annotationEraserSize, MIN_ANNOTATION_ERASER_SIZE, MAX_ANNOTATION_ERASER_SIZE
        );
        caveSliceY = clamp(caveSliceY, 0, 255);
        netherSliceY = clamp(netherSliceY, 0, 127);
        snapshotBudgetPerTick = clamp(snapshotBudgetPerTick, 1, 64);
        recaptureHoldoffTicks = clamp(recaptureHoldoffTicks, 0, 100);
        gpuTileCacheLimit = clamp(gpuTileCacheLimit, 16, 2048);
        if (workerThreadMode == null) {
            workerThreadMode = WorkerThreadMode.AUTO;
        }
        workerThreadCount = clamp(workerThreadCount, MIN_WORKER_THREADS, MAX_WORKER_THREADS);
        radarMaxEntities = clamp(radarMaxEntities, 1, 500);
        radarIconSize = clamp(radarIconSize, MIN_RADAR_ICON_SIZE, MAX_RADAR_ICON_SIZE);
        radarIconOutlineThickness = clamp(
            radarIconOutlineThickness,
            MIN_RADAR_ICON_OUTLINE_THICKNESS,
            MAX_RADAR_ICON_OUTLINE_THICKNESS
        );
        radarPlayerHighlightGhostSeconds = clamp(
            radarPlayerHighlightGhostSeconds,
            MIN_RADAR_PLAYER_HIGHLIGHT_GHOST_SECONDS,
            MAX_RADAR_PLAYER_HIGHLIGHT_GHOST_SECONDS
        );
        waypointRenderDistance = clamp(waypointRenderDistance, 0, 100_000);
        waypointLabelScalePercent = clamp(
            waypointLabelScalePercent,
            MIN_WAYPOINT_LABEL_SCALE_PERCENT, MAX_WAYPOINT_LABEL_SCALE_PERCENT
        );
        waypointMapIconSize = clamp(
            waypointMapIconSize,
            MIN_WAYPOINT_MAP_ICON_SIZE, MAX_WAYPOINT_MAP_ICON_SIZE
        );
        if (schemaVersion < 11 && LEGACY_TELEPORT_COMMAND.equals(teleportCommand)) {
            // Schema v10 shipped "tp {x} {y} {z}" as the default; only that exact value
            // upgrades to the cross-dimension default, so a deliberate copy stays put.
            teleportCommand = DEFAULT_TELEPORT_COMMAND;
        }
        if (!TeleportCommandTemplate.valid(teleportCommand)) {
            teleportCommand = DEFAULT_TELEPORT_COMMAND;
        }
        deathPointsKept = clamp(deathPointsKept, 0, 50);
        waypointIconOpacity = clamp(
            waypointIconOpacity, MIN_WAYPOINT_ICON_OPACITY, MAX_WAYPOINT_ICON_OPACITY
        );
        waypointHighlightDimOpacity = clamp(
            waypointHighlightDimOpacity,
            MIN_WAYPOINT_HIGHLIGHT_DIM_OPACITY,
            MAX_WAYPOINT_HIGHLIGHT_DIM_OPACITY
        );
        portalIconSize = clamp(portalIconSize, MIN_PORTAL_ICON_SIZE, MAX_PORTAL_ICON_SIZE);
        portalIconOpacity = clamp(portalIconOpacity, MIN_PORTAL_ICON_OPACITY, MAX_PORTAL_ICON_OPACITY);
        portalIconHideZoom = clamp(
            portalIconHideZoom,
            MIN_PORTAL_ICON_HIDE_ZOOM,
            MAX_PORTAL_ICON_HIDE_ZOOM
        );
        if (portalHighlightColor == null) {
            portalHighlightColor = PortalHighlightColor.PURPLE;
        }
        fullmapChunkGridOpacity = Math.max(
            MIN_FULLMAP_CHUNK_GRID_OPACITY, Math.min(MAX_FULLMAP_CHUNK_GRID_OPACITY, fullmapChunkGridOpacity));
        if (voidColumnColor == null) {
            voidColumnColor = VoidColumnColor.DARK_INDIGO;
        }
        portalIconTextureNether = normalizeIconTexture(portalIconTextureNether);
        portalIconTextureEnd = normalizeIconTexture(portalIconTextureEnd);
        portalIconTextureGateway = normalizeIconTexture(portalIconTextureGateway);
        if (predictionViewMode == null) {
            predictionViewMode = PredictionViewMode.EVERYWHERE;
        }
        if (schemaVersion < 4 && predictionStructureMaxLod != null) {
            final int legacyLod = clamp(predictionStructureMaxLod, 0, TileMath.MAX_LOD);
            predictionStructureIconHideZoom = legacyLod == TileMath.MAX_LOD
                ? 0.0
                : 1.0 / TileMath.blocksPerPixel(legacyLod + 1);
        } else if (schemaVersion < 5 && predictionStructureIconHideScale != null) {
            // Schema v4 stored blocks per pixel and normalized this value before use.
            // Clamp first so hand-edited v4 files retain their old effective behavior.
            final double legacyScale = clamp(
                predictionStructureIconHideScale,
                LEGACY_MIN_PREDICTION_STRUCTURE_ICON_HIDE_SCALE,
                LEGACY_MAX_PREDICTION_STRUCTURE_ICON_HIDE_SCALE
            );
            predictionStructureIconHideZoom = 1.0 / legacyScale;
        }
        predictionStructureMaxLod = null;
        predictionStructureIconHideScale = null;
        predictionStructureIconHideZoom = clamp(
            predictionStructureIconHideZoom,
            MIN_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM,
            MAX_PREDICTION_STRUCTURE_ICON_HIDE_ZOOM
        );
        predictionStructureIconSize = clamp(
            predictionStructureIconSize,
            MIN_STRUCTURE_ICON_SIZE,
            MAX_STRUCTURE_ICON_SIZE
        );
        predictionStructureBorderThickness = clamp(
            predictionStructureBorderThickness,
            MIN_STRUCTURE_BORDER_THICKNESS,
            MAX_STRUCTURE_BORDER_THICKNESS
        );
        if (predictionStructureCandidateBorderColor == null) {
            predictionStructureCandidateBorderColor = StructureBorderColor.BLUE;
        }
        if (predictionStructureVerifiedBorderColor == null) {
            predictionStructureVerifiedBorderColor = StructureBorderColor.GREEN;
        }
        if (predictionStructureVisibility == null) {
            predictionStructureVisibility = new StructureVisibilityConfig();
        } else {
            predictionStructureVisibility.normalize();
        }
        if (predictionManualSeeds == null) {
            predictionManualSeeds = new ManualSeedConfig();
        } else {
            predictionManualSeeds.normalize();
        }
        if (crossWorldSeedObservations == null) {
            crossWorldSeedObservations = new CrossWorldSeedObservations();
        } else {
            crossWorldSeedObservations.normalize();
        }
        predictionDebounceMs = clamp(predictionDebounceMs, 100, 2000);
        if (uiTransitionSpeed == null) {
            uiTransitionSpeed = UiTransitionSpeed.STANDARD;
        }
        surveyReminderGameOpenMillis = Math.max(0L, surveyReminderGameOpenMillis);
        if (surveyReminderNextPromptAtMillis <= 0L) {
            surveyReminderNextPromptAtMillis = SurveyReminderSchedule.FIRST_DELAY_MILLIS;
        }
    }

    private static int clamp(final int v, final int min, final int max) {
        return Math.max(min, Math.min(max, v));
    }
    private static double clamp(final double value, final double min, final double max) {
        return Double.isFinite(value) ? Math.max(min, Math.min(max, value)) : min;
    }

    /** Null-safe trim for hand-edited icon texture fields; empty means the built-in default. */
    private static String normalizeIconTexture(final String texture) {
        return texture == null ? "" : texture.trim();
    }
}
