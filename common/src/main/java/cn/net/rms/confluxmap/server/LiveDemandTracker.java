package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.core.net.MapRegionSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapRegionViewReqC2S;
import cn.net.rms.confluxmap.core.net.MapSyncSubscribeC2S;
import cn.net.rms.confluxmap.core.net.MapViewReqC2S;
import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tracks the short-lived request demand and persistent viewport watches used to gate live chunk
 * summary capture on both the Fabric and Paper companions. Tile requests expire after a two-second
 * window; active viewport subscriptions survive until unsubscribed.
 */
public final class LiveDemandTracker {
    public static final long REQUEST_TTL_NANOS = 2_000_000_000L;

    private record Demand(
        int dimensionIndex,
        int minChunkX,
        int minChunkZ,
        int maxChunkX,
        int maxChunkZ,
        long expiresAtNanos,
        boolean persistent
    ) {
        boolean contains(
            final int dimension,
            final int chunkX,
            final int chunkZ,
            final long nowNanos
        ) {
            return dimensionIndex == dimension && (persistent || nowNanos - expiresAtNanos < 0L)
                && chunkX >= minChunkX && chunkX <= maxChunkX
                && chunkZ >= minChunkZ && chunkZ <= maxChunkZ;
        }
    }

    private final List<Demand> requests = new ArrayList<>();
    private final Map<UUID, Demand> watched = new HashMap<>();

    public synchronized void nominate(final MapViewReqC2S request, final long nowNanos) {
        final long chunksPerTile = 16L << request.lod();
        final long expiresAt = nowNanos + REQUEST_TTL_NANOS;
        for (final MapViewReqC2S.TileReq tile : request.tiles()) {
            final long minX = (long) tile.tileX() * chunksPerTile;
            final long minZ = (long) tile.tileZ() * chunksPerTile;
            final long maxX = minX + chunksPerTile - 1L;
            final long maxZ = minZ + chunksPerTile - 1L;
            if (!insideInt(minX, maxX) || !insideInt(minZ, maxZ)) {
                continue;
            }
            requests.add(new Demand(
                request.dimIndex(), (int) minX, (int) minZ, (int) maxX, (int) maxZ,
                expiresAt, false
            ));
        }
    }

    public synchronized void nominate(final MapRegionViewReqC2S request, final long nowNanos) {
        final long expiresAt = nowNanos + REQUEST_TTL_NANOS;
        for (final MapRegionViewReqC2S.RegionReq region : request.regions()) {
            final ChunkRegionSlice slice = region.slice();
            final long baseX = (long) slice.regionX() * ChunkRegionSlice.REGION_CHUNKS;
            final long baseZ = (long) slice.regionZ() * ChunkRegionSlice.REGION_CHUNKS;
            final long minX = baseX + slice.minLocalChunkX();
            final long minZ = baseZ + slice.minLocalChunkZ();
            final long maxX = baseX + slice.maxLocalChunkX();
            final long maxZ = baseZ + slice.maxLocalChunkZ();
            if (!insideInt(minX, maxX) || !insideInt(minZ, maxZ)) {
                continue;
            }
            requests.add(new Demand(
                request.dimIndex(), (int) minX, (int) minZ, (int) maxX, (int) maxZ,
                expiresAt, false
            ));
        }
    }

    public synchronized boolean watch(final UUID player, final MapSyncSubscribeC2S request) {
        if (!request.active()) {
            watched.remove(player);
            return true;
        }
        final long chunksPerTile = 16L << request.lod();
        final long minX = (long) request.minTileX() * chunksPerTile;
        final long minZ = (long) request.minTileZ() * chunksPerTile;
        final long maxX = ((long) request.maxTileX() + 1L) * chunksPerTile - 1L;
        final long maxZ = ((long) request.maxTileZ() + 1L) * chunksPerTile - 1L;
        if (!insideInt(minX, maxX) || !insideInt(minZ, maxZ)) {
            return false;
        }
        watched.put(player, new Demand(
            request.dimIndex(), (int) minX, (int) minZ, (int) maxX, (int) maxZ,
            0L, true
        ));
        return true;
    }

    public synchronized boolean watch(final UUID player, final MapRegionSyncSubscribeC2S request) {
        if (!request.active()) {
            watched.remove(player);
            return true;
        }
        watched.put(player, new Demand(
            request.dimIndex(),
            request.minChunkX(),
            request.minChunkZ(),
            request.maxChunkX(),
            request.maxChunkZ(),
            0L, true
        ));
        return true;
    }

    public synchronized boolean contains(
        final int dimension,
        final int chunkX,
        final int chunkZ,
        final long nowNanos
    ) {
        for (final Demand demand : requests) {
            if (demand.contains(dimension, chunkX, chunkZ, nowNanos)) {
                return true;
            }
        }
        for (final Demand demand : watched.values()) {
            if (demand.contains(dimension, chunkX, chunkZ, nowNanos)) {
                return true;
            }
        }
        return false;
    }

    /** Drops expired request demands; persistent viewport watches stay until removed. */
    public synchronized void tick(final long nowNanos) {
        requests.removeIf(demand -> nowNanos - demand.expiresAtNanos() >= 0L);
    }

    public synchronized boolean isEmpty() {
        return requests.isEmpty() && watched.isEmpty();
    }

    public synchronized int pendingRequests() {
        return requests.size();
    }

    public synchronized void remove(final UUID playerId) {
        watched.remove(playerId);
    }

    public synchronized void clear() {
        requests.clear();
        watched.clear();
    }

    private static boolean insideInt(final long minimum, final long maximum) {
        return minimum >= Integer.MIN_VALUE && maximum <= Integer.MAX_VALUE;
    }
}
