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

    /** Triggers lazy second-stage shell decompression; no-op where shells are not used. */
    default CompletableFuture<Void> ensureShellLoadedAsync(
        final MapLayer.Type layerType, final int regionX, final int regionZ
    ) {
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Strict snapshot/export wait: missing cache files are empty regions, but a file that exists
     * and fails to read must complete the returned future exceptionally with actionable context
     * instead of degrading to blank terrain.
     */
    CompletableFuture<Void> awaitRegionsLoaded(
        MapLayer.Type layerType, int baseRegionX, int baseRegionZ, int regionsPerSide
    );

    long evictionEpoch();
}
