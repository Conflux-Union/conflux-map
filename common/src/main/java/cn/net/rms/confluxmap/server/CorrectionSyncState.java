package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.core.net.MapInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapInvalidationPublisher;
import cn.net.rms.confluxmap.core.net.MapRegionInvalidateS2C;
import cn.net.rms.confluxmap.core.net.MapRegionInvalidationPublisher;
import cn.net.rms.confluxmap.core.net.MapRegionSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapViewReqC2S;
import java.util.UUID;

/**
 * Shared per-player correction subscription and invalidation state: tile/region viewport
 * subscriptions with live-demand watch rollback, request acknowledgements, coalesced invalidation
 * polls, and removal. Both the Fabric and Paper companions delegate their identical sync wiring
 * here while the platform adapters own the actual terrain work.
 */
public final class CorrectionSyncState {
    private final MapInvalidationPublisher tileInvalidations = new MapInvalidationPublisher();
    private final MapRegionInvalidationPublisher regionInvalidations =
        new MapRegionInvalidationPublisher();
    private final LiveDemandTracker demand;

    public CorrectionSyncState() {
        this(new LiveDemandTracker());
    }

    public CorrectionSyncState(final LiveDemandTracker demand) {
        this.demand = demand;
    }

    public LiveDemandTracker demand() {
        return demand;
    }

    /** Subscribes tile invalidations and the matching live-demand watch, rolling back on failure. */
    public boolean subscribeTiles(final UUID player, final MapSyncSubscribeC2S request) {
        if (!tileInvalidations.subscribe(player, request)) {
            return false;
        }
        if (!demand.watch(player, request)) {
            tileInvalidations.remove(player);
            demand.remove(player);
            return false;
        }
        return true;
    }

    /** Subscribes region invalidations and the matching live-demand watch, rolling back on failure. */
    public boolean subscribeRegions(final UUID player, final MapRegionSyncSubscribeC2S request) {
        if (!regionInvalidations.subscribe(player, request)) {
            return false;
        }
        if (!demand.watch(player, request)) {
            regionInvalidations.remove(player);
            demand.remove(player);
            return false;
        }
        return true;
    }

    /** Acknowledges the accepted subset of a tile request and nominates its live demand. */
    public void acknowledge(final UUID player, final MapViewReqC2S accepted, final long nowNanos) {
        tileInvalidations.acknowledge(player, accepted);
        regionInvalidations.acknowledge(player, accepted);
        demand.nominate(accepted, nowNanos);
    }

    /** Acknowledges the accepted subset of a region request and nominates its live demand. */
    public void acknowledge(
        final UUID player,
        final MapRegionViewReqC2S accepted,
        final long nowNanos
    ) {
        regionInvalidations.acknowledge(player, accepted);
        demand.nominate(accepted, nowNanos);
    }

    /** Marks a source region changed for both tile-level and region-level subscribers. */
    public void invalidateRegion(final int dimIndex, final int regionX, final int regionZ) {
        tileInvalidations.invalidateRegion(dimIndex, regionX, regionZ);
        regionInvalidations.invalidateRegion(dimIndex, regionX, regionZ);
    }

    public boolean watches(
        final int dimIndex, final int lod, final int tileX, final int tileZ
    ) {
        return tileInvalidations.watches(dimIndex, lod, tileX, tileZ);
    }

    public MapInvalidateS2C pollTiles(final UUID player) {
        return tileInvalidations.poll(player);
    }

    public MapRegionInvalidateS2C pollRegions(final UUID player) {
        return regionInvalidations.poll(player);
    }

    public void tick(final long nowNanos) {
        demand.tick(nowNanos);
    }

    /** Drops every subscription and demand recorded for one player. */
    public void remove(final UUID player) {
        tileInvalidations.remove(player);
        regionInvalidations.remove(player);
        demand.remove(player);
    }

    public void clear() {
        tileInvalidations.clear();
        regionInvalidations.clear();
        demand.clear();
    }
}
