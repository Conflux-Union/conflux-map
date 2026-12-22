package cn.net.rms.confluxmap.mc.world;

import cn.net.rms.confluxmap.core.cache.RegionCacheService;
import cn.net.rms.confluxmap.core.color.DaylightModel;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.pyramid.TileUploadBus;
import cn.net.rms.confluxmap.core.store.MapWorldService;
import cn.net.rms.confluxmap.core.store.ViewportPinRegistry;
import cn.net.rms.confluxmap.core.store.WorldMutationBus;
import cn.net.rms.confluxmap.core.task.MapExecutors;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.nio.file.Path;
import org.apache.logging.log4j.Logger;

/**
 * One complete tile-stack assembly: the world store, mutation bus, viewport pins, shared
 * upload bus, real-plane {@link TileService} and region cache, wired together once so the live
 * map and the read-only fullscreen archive browser cannot drift apart. The read-only browse
 * stack carries only its own real plane and upload bus - it never binds the live session's
 * prediction plane into its texture manager.
 */
public final class MapTileStack {
    private final MapWorldService mapWorlds = new MapWorldService();
    private final WorldMutationBus mutations = new WorldMutationBus();
    private final ViewportPinRegistry viewportPins = new ViewportPinRegistry();
    private final TileUploadBus uploadBus = new TileUploadBus();
    private final TileService tiles;
    private final RegionCacheService cache;
    private final boolean readOnly;

    private MapTileStack(
        final Path cacheRoot,
        final MapExecutors executors,
        final ConfluxConfig config,
        final DaylightModel daylightModel,
        final Logger logger,
        final boolean readOnly
    ) {
        this.readOnly = readOnly;
        this.tiles = new TileService(
            mapWorlds, executors, config, daylightModel, viewportPins, uploadBus
        );
        mutations.subscribe(tiles);
        this.cache = new RegionCacheService(
            cacheRoot, mapWorlds, executors, mutations, viewportPins, logger, readOnly
        );
        tiles.bindRegionCache(cache);
    }

    /** Writable live session stack; extra planes such as prediction register on {@link #uploadBus()}. */
    public static MapTileStack createLive(
        final Path cacheRoot,
        final MapExecutors executors,
        final ConfluxConfig config,
        final DaylightModel daylightModel,
        final Logger logger
    ) {
        return new MapTileStack(cacheRoot, executors, config, daylightModel, logger, false);
    }

    /** Read-only archive stack used while the fullscreen map browses a non-live session. */
    public static MapTileStack createReadOnlyBrowse(
        final Path cacheRoot,
        final MapExecutors executors,
        final ConfluxConfig config,
        final DaylightModel daylightModel,
        final Logger logger
    ) {
        return new MapTileStack(cacheRoot, executors, config, daylightModel, logger, true);
    }

    public boolean readOnly() {
        return readOnly;
    }

    public MapWorldService mapWorlds() {
        return mapWorlds;
    }

    public WorldMutationBus mutations() {
        return mutations;
    }

    public ViewportPinRegistry viewportPins() {
        return viewportPins;
    }

    public TileUploadBus uploadBus() {
        return uploadBus;
    }

    public TileService tiles() {
        return tiles;
    }

    public RegionCacheService cache() {
        return cache;
    }
}
