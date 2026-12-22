package cn.net.rms.confluxmap.core.cache;

import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Narrow downward port used by tile planes and exporters to demand on-disk region hydration. */
public interface RegionLoadAccess {
    void ensureRegionLoaded(MapLayer.Type layerType, int regionX, int regionZ);

    List<CompletableFuture<Void>> ensureRegionsLoadedAsync(
        MapLayer.Type layerType, List<RegionCoord> regions
    );

    CompletableFuture<Void> awaitRegionsLoaded(
        MapLayer.Type layerType, int baseRegionX, int baseRegionZ, int regionsPerSide
    );

    long evictionEpoch();
}
