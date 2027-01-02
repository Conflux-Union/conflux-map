package cn.net.rms.confluxmap.api;

import java.util.Optional;

/**
 * Root of the Conflux Map client API. The interface is deliberately Minecraft-free: one
 * published artifact serves every supported Minecraft version, positions are plain
 * doubles/ints, dimensions are resource-id strings such as {@code "minecraft:the_nether"},
 * and icons are item-id strings such as {@code "minecraft:red_banner"}.
 *
 * <p>Threading contract:
 * <ul>
 *   <li>Read-like methods return immutable snapshots and are safe from any thread.</li>
 *   <li>Write-like methods return {@link java.util.concurrent.CompletableFuture} and marshal
 *       themselves onto the client main thread when called from elsewhere.</li>
 *   <li>Events fire on the client main thread.</li>
 * </ul>
 *
 * <p>Nullability contract: every parameter, return value, and record component in this
 * package is non-null unless annotated with {@link Nullable}.
 *
 * <p>Obtain the instance either through the {@code "confluxmap"} entrypoint (declare
 * {@code "entrypoints": {"confluxmap": ["com.example.YourPlugin"]}} in your
 * {@code fabric.mod.json} and implement {@link ConfluxMapPlugin}) or lazily via
 * {@link #instance()}, which is empty until the mod's client services have started.
 */
@ApiStatus.Experimental
public interface ConfluxMapApi {
    /**
     * Independent API revision number, incremented whenever the public API surface adds
     * capabilities or changes contract. Decoupled from the mod's release version
     * ({@link #version()}) and mirrored in {@code fabric.mod.json} under
     * {@code custom.confluxmap:api.version}.
     */
    int API_VERSION = 2;

    /** The mod version providing this API, identical to the mod's own version string. */
    String version();

    /**
     * The independent API revision implemented by the installed Conflux Map mod.
     * Consumers can compare this against {@link #API_VERSION} or a required minimum
     * revision instead of probing methods by reflection.
     */
    default int apiVersion() {
        return API_VERSION;
    }

    /** Lifecycle events; see {@link ConfluxMapEvents}. */
    ConfluxMapEvents events();

    /** Waypoint read/write access and the waypoints-changed event surface. */
    WaypointApi waypoints();

    /** Read-only access to the server-published ("shared") waypoints. */
    SharedWaypointApi sharedWaypoints();

    /** Read-only queries against the current map session's captured and predicted data. */
    MapDataApi mapData();

    /** Registration of third-party map markers. */
    MarkerApi markers();

    /** Registration of custom RGBA image icons usable by markers and dynamic positions. */
    IconApi icons();

    /** Push-based dynamic position sources with frame-to-frame interpolation. */
    PositionApi positions();

    /** Push-based polygon area overlays supporting holes and 2.5D terrain draping. */
    OverlayApi overlays();

    /** External chunk-level terrain writes merged at {@code IMPORTED} priority. */
    TerrainApi terrain();

    /** Screen, layer, and teleport actions. */
    ActionApi actions();

    /** The installed instance, or empty before client init and after client shutdown. */
    static Optional<ConfluxMapApi> instance() {
        return ApiHolder.get();
    }
}
