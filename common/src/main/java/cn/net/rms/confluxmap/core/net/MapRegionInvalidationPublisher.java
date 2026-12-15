package cn.net.rms.confluxmap.core.net;

import cn.net.rms.confluxmap.core.util.ChunkRegionSlice;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Coalesces source-region changes for one exact chunk viewport per player. */
public final class MapRegionInvalidationPublisher {
    private final Map<UUID, Subscription> subscriptions = new HashMap<>();

    public synchronized boolean subscribe(
        final UUID player, final MapRegionSyncSubscribeC2S request
    ) {
        if (player == null || request == null) {
            return false;
        }
        if (!request.active()) {
            subscriptions.remove(player);
            return true;
        }
        if (!valid(request)) {
            return false;
        }
        final Subscription previous = subscriptions.get(player);
        final Subscription replacement = new Subscription(request);
        if (previous != null && previous.request.dimIndex() == request.dimIndex()
            && previous.request.lod() == request.lod()) {
            copyVisible(previous.pending, replacement.pending, request);
        }
        subscriptions.put(player, replacement);
        return true;
    }

    public synchronized void remove(final UUID player) {
        subscriptions.remove(player);
    }

    public synchronized void clear() {
        subscriptions.clear();
    }

    public synchronized void invalidateRegion(
        final int dimIndex, final int regionX, final int regionZ
    ) {
        final MapRegionInvalidateS2C.Region region = new MapRegionInvalidateS2C.Region(regionX, regionZ);
        for (final Subscription subscription : subscriptions.values()) {
            if (subscription.request.dimIndex() != dimIndex) {
                continue;
            }
            final RegionMask visible = visibleMask(subscription.request, region);
            if (visible != null) {
                final PendingRegion entry =
                    subscription.pending.computeIfAbsent(region, ignored -> new PendingRegion());
                // A new region-level change invalidates every previously acknowledged slice,
                // including slices outside the current viewport.
                entry.acknowledged.clearAll();
                entry.dirty.or(visible);
            }
        }
    }

    public synchronized MapRegionInvalidateS2C poll(final UUID player) {
        final Subscription subscription = subscriptions.get(player);
        if (subscription == null || subscription.pending.isEmpty()) {
            return null;
        }
        final List<MapRegionInvalidateS2C.Region> regions = new ArrayList<>(Math.min(
            subscription.pending.size(), Proto.MAX_REGION_INVALIDATIONS
        ));
        final java.util.Iterator<Map.Entry<MapRegionInvalidateS2C.Region, PendingRegion>> iterator =
            subscription.pending.entrySet().iterator();
        while (iterator.hasNext() && regions.size() < Proto.MAX_REGION_INVALIDATIONS) {
            final Map.Entry<MapRegionInvalidateS2C.Region, PendingRegion> entry = iterator.next();
            iterator.remove();
            regions.add(entry.getKey());
        }
        return new MapRegionInvalidateS2C(
            subscription.request.dimIndex(), subscription.request.lod(), regions
        );
    }

    public synchronized void acknowledge(
        final UUID player, final MapRegionViewReqC2S request
    ) {
        final Subscription subscription = subscriptions.get(player);
        if (subscription == null || subscription.request.dimIndex() != request.dimIndex()
            || subscription.request.lod() != request.lod()) {
            return;
        }
        for (final MapRegionViewReqC2S.RegionReq region : request.regions()) {
            final MapRegionInvalidateS2C.Region key = new MapRegionInvalidateS2C.Region(
                region.regionX(), region.regionZ()
            );
            final PendingRegion entry = subscription.pending.get(key);
            if (entry == null) {
                continue;
            }
            entry.dirty.clearSlice(region.slice());
            entry.acknowledged.setSlice(region.slice());
            if (entry.dirty.isEmpty()) {
                subscription.pending.remove(key);
            }
        }
    }

    /** A web tile refresh acknowledges every source region covered by that tile. */
    public synchronized void acknowledge(final UUID player, final MapViewReqC2S request) {
        final Subscription subscription = subscriptions.get(player);
        if (subscription == null
            || subscription.request.dimIndex() != request.dimIndex()
            || subscription.request.lod() != request.lod()) {
            return;
        }
        final int regionsPerTile = 1 << request.lod();
        for (final MapViewReqC2S.TileReq tile : request.tiles()) {
            final long baseX = (long) tile.tileX() * regionsPerTile;
            final long baseZ = (long) tile.tileZ() * regionsPerTile;
            for (int dz = 0; dz < regionsPerTile; dz++) {
                for (int dx = 0; dx < regionsPerTile; dx++) {
                    final long regionX = baseX + dx;
                    final long regionZ = baseZ + dz;
                    if (regionX < Integer.MIN_VALUE || regionX > Integer.MAX_VALUE
                        || regionZ < Integer.MIN_VALUE || regionZ > Integer.MAX_VALUE) {
                        continue;
                    }
                    final MapRegionInvalidateS2C.Region key =
                        new MapRegionInvalidateS2C.Region((int) regionX, (int) regionZ);
                    subscription.pending.remove(key);
                }
            }
        }
    }

    public synchronized boolean watches(
        final int dimIndex, final int lod, final int regionX, final int regionZ
    ) {
        final MapRegionInvalidateS2C.Region region = new MapRegionInvalidateS2C.Region(regionX, regionZ);
        for (final Subscription subscription : subscriptions.values()) {
            if (subscription.request.dimIndex() == dimIndex
                && subscription.request.lod() == lod
                && contains(subscription.request, region)) {
                return true;
            }
        }
        return false;
    }

    private static boolean valid(final MapRegionSyncSubscribeC2S request) {
        if (request.dimIndex() < 0 || request.dimIndex() >= Proto.MAX_DIM_ENTRIES
            || request.lod() < 0 || request.lod() > cn.net.rms.confluxmap.core.util.TileMath.MAX_LOD
            || request.minChunkX() > request.maxChunkX()
            || request.minChunkZ() > request.maxChunkZ()) {
            return false;
        }
        final long width = (long) request.maxChunkX() - request.minChunkX() + 1L;
        final long height = (long) request.maxChunkZ() - request.minChunkZ() + 1L;
        return width <= Proto.MAX_REGION_SYNC_SPAN_CHUNKS
            && height <= Proto.MAX_REGION_SYNC_SPAN_CHUNKS;
    }

    private static boolean contains(
        final MapRegionSyncSubscribeC2S request,
        final MapRegionInvalidateS2C.Region region
    ) {
        final long minX = (long) region.regionX() * ChunkRegionSlice.REGION_CHUNKS;
        final long minZ = (long) region.regionZ() * ChunkRegionSlice.REGION_CHUNKS;
        final long maxX = minX + ChunkRegionSlice.REGION_CHUNKS - 1L;
        final long maxZ = minZ + ChunkRegionSlice.REGION_CHUNKS - 1L;
        return minX <= request.maxChunkX() && maxX >= request.minChunkX()
            && minZ <= request.maxChunkZ() && maxZ >= request.minChunkZ();
    }

    private static RegionMask visibleMask(
        final MapRegionSyncSubscribeC2S request,
        final MapRegionInvalidateS2C.Region region
    ) {
        final long baseX = (long) region.regionX() * ChunkRegionSlice.REGION_CHUNKS;
        final long baseZ = (long) region.regionZ() * ChunkRegionSlice.REGION_CHUNKS;
        final long loX = Math.max(baseX, request.minChunkX());
        final long hiX = Math.min(baseX + ChunkRegionSlice.REGION_CHUNKS - 1L, request.maxChunkX());
        final long loZ = Math.max(baseZ, request.minChunkZ());
        final long hiZ = Math.min(baseZ + ChunkRegionSlice.REGION_CHUNKS - 1L, request.maxChunkZ());
        if (loX > hiX || loZ > hiZ) {
            return null;
        }
        final RegionMask mask = new RegionMask();
        mask.setRect((int) (loX - baseX), (int) (loZ - baseZ), (int) (hiX - baseX), (int) (hiZ - baseZ));
        return mask;
    }

    private static void copyVisible(
        final Map<MapRegionInvalidateS2C.Region, PendingRegion> source,
        final Map<MapRegionInvalidateS2C.Region, PendingRegion> target,
        final MapRegionSyncSubscribeC2S request
    ) {
        for (final Map.Entry<MapRegionInvalidateS2C.Region, PendingRegion> entry : source.entrySet()) {
            final RegionMask visible = visibleMask(request, entry.getKey());
            if (visible == null) {
                continue;
            }
            // Region invalidations cover the whole source region; a viewport pan can move the
            // visible chunk slice within the same region without overlapping the old mask, so
            // re-project the undelivered notification onto the new visible slice instead of
            // intersecting it away. Chunks already acknowledged without a new change stay clean.
            final RegionMask dirty = visible.copy();
            dirty.andNot(entry.getValue().acknowledged);
            if (!dirty.isEmpty()) {
                target.put(entry.getKey(), new PendingRegion(dirty, entry.getValue().acknowledged.copy()));
            }
        }
    }

    private static final class Subscription {
        final MapRegionSyncSubscribeC2S request;
        final Map<MapRegionInvalidateS2C.Region, PendingRegion> pending = new LinkedHashMap<>();

        Subscription(final MapRegionSyncSubscribeC2S request) {
            this.request = request;
        }
    }

    private static final class PendingRegion {
        final RegionMask dirty;
        final RegionMask acknowledged;

        PendingRegion() {
            this(new RegionMask(), new RegionMask());
        }

        PendingRegion(final RegionMask dirty, final RegionMask acknowledged) {
            this.dirty = dirty;
            this.acknowledged = acknowledged;
        }
    }

    /** 16x16 per-chunk pending invalidation mask for one source region. */
    private static final class RegionMask {
        private final long[] words = new long[4];

        boolean isEmpty() {
            return (words[0] | words[1] | words[2] | words[3]) == 0L;
        }

        void or(final RegionMask other) {
            for (int i = 0; i < words.length; i++) {
                words[i] |= other.words[i];
            }
        }

        void and(final RegionMask other) {
            for (int i = 0; i < words.length; i++) {
                words[i] &= other.words[i];
            }
        }

        void andNot(final RegionMask other) {
            for (int i = 0; i < words.length; i++) {
                words[i] &= ~other.words[i];
            }
        }

        void clearAll() {
            java.util.Arrays.fill(words, 0L);
        }

        RegionMask copy() {
            final RegionMask copy = new RegionMask();
            System.arraycopy(words, 0, copy.words, 0, words.length);
            return copy;
        }

        private static int rowBits(final int minX, final int maxX) {
            return ((1 << (maxX - minX + 1)) - 1) << minX;
        }

        void setRect(final int minX, final int minZ, final int maxX, final int maxZ) {
            final int bits = rowBits(minX, maxX);
            for (int z = minZ; z <= maxZ; z++) {
                words[z >>> 2] |= ((long) bits) << ((z & 3) * 16);
            }
        }

        void setSlice(final ChunkRegionSlice slice) {
            setRect(
                slice.minLocalChunkX(), slice.minLocalChunkZ(),
                slice.maxLocalChunkX(), slice.maxLocalChunkZ()
            );
        }

        void clearSlice(final ChunkRegionSlice slice) {
            final int bits = rowBits(slice.minLocalChunkX(), slice.maxLocalChunkX());
            for (int z = slice.minLocalChunkZ(); z <= slice.maxLocalChunkZ(); z++) {
                words[z >>> 2] &= ~(((long) bits) << ((z & 3) * 16));
            }
        }
    }
}
