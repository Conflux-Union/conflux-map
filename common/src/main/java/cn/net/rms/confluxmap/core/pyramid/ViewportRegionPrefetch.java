package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.cache.RegionDiskCache;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.tile.TileService;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The bounded row-major slice of a viewport's LOD-0 regions offered to the disk cache per call -
 * the moved {@code TileService.scheduleViewportRegionLoads} semantics: the 128-attempts cap, the
 * cursor read and advanced under monitor discipline, session-deduped by {@link RegionDiskCache}.
 * Keeps its own cursor and monitor so the offer path survives the facade's dispatch lock going
 * away; until then the owner forwards under its own monitor exactly where the inline code ran.
 */
public final class ViewportRegionPrefetch {

    /** Regions one offer may ask the bounded disk queue for; the rest waits for a later frame. */
    private static final int VIEWPORT_REGION_LOAD_ATTEMPTS = 128;

    /** Late-bound: the disk cache is constructed after this class's owner. */
    private final Supplier<RegionDiskCache> cache;

    /**
     * The viewport the recorded cursor is traversing; the offer compares against it to detect a
     * change (the parity of the owner's former live viewport-field check), while a clear or a
     * session reset nulls it. Guarded by {@code this}.
     */
    private ViewportRect active;

    /** Next LOD-0 region in the current viewport to offer to the bounded disk-load queue. Guarded by {@code this}. */
    private long cursor;

    public ViewportRegionPrefetch(final Supplier<RegionDiskCache> cache) {
        this.cache = cache;
    }

    /** The cursor reset when the owner's viewport changed; the next offer restarts the traversal. */
    public void viewportChanged() {
        synchronized (this) {
            active = null;
            cursor = 0L;
        }
    }

    /** Session clear: drops the traversal with the rest of the session state. */
    public void reset() {
        synchronized (this) {
            active = null;
            cursor = 0L;
        }
    }

    /**
     * Offers a bounded row-major slice of the coarse viewport's LOD-0 regions to the disk cache.
     * The cache has its own pending-read cap; when full, the cursor stays put and the next rendered
     * frame retries. Already accepted regions are session-deduped by {@link RegionDiskCache}.
     */
    public void offer(final ViewportRect active) {
        if (!active.layerType().persistent()) {
            return;
        }
        final RegionDiskCache diskCache = cache.get();
        if (diskCache == null) {
            return;
        }
        final long tileWidth = (long) active.maxTileX() - active.minTileX() + 1L;
        final long tileHeight = (long) active.maxTileZ() - active.minTileZ() + 1L;
        if (tileWidth <= 0L || tileHeight <= 0L) {
            return;
        }
        final int regionsPerTile = 1 << active.lod();
        final long regionsPerTileSquared = (long) regionsPerTile * regionsPerTile;
        final long total = tileWidth * tileHeight * regionsPerTileSquared;
        final long cursorAtRead;
        synchronized (this) {
            // The moved TileService.setViewport changed-branch reset: a new rect or a reset-nulled traversal restarts the cursor.
            if (!active.equals(this.active)) {
                cursor = 0L;
            }
            this.active = active;
            if (cursor >= total) {
                return;
            }
            cursorAtRead = cursor;
        }
        final int offered = (int) Math.min(VIEWPORT_REGION_LOAD_ATTEMPTS, total - cursorAtRead);
        final List<TileService.RegionUnit> regions = new ArrayList<>(offered);
        for (int offset = 0; offset < offered; offset++) {
            final long index = cursorAtRead + offset;
            final long tileIndex = index / regionsPerTileSquared;
            final int regionIndex = (int) (index % regionsPerTileSquared);
            final int tileX = active.minTileX() + (int) (tileIndex % tileWidth);
            final int tileZ = active.minTileZ() + (int) (tileIndex / tileWidth);
            final int regionX = tileX * regionsPerTile + regionIndex % regionsPerTile;
            final int regionZ = tileZ * regionsPerTile + regionIndex / regionsPerTile;
            regions.add(new TileService.RegionUnit(regionX, regionZ));
        }
        final int accepted = diskCache.ensureRegionsLoadedAsync(active.layerType(), regions).size();
        synchronized (this) {
            if (active.equals(this.active) && cursor == cursorAtRead) {
                cursor += accepted;
            }
        }
    }

    /**
     * Direct LOD-0 touch for callers that request a tile without first publishing a viewport.
     * Stateless, so no cursor discipline applies.
     */
    public void requestSingle(final MapLayer.Type layerType, final int regionX, final int regionZ) {
        final RegionDiskCache diskCache = cache.get();
        if (diskCache != null) {
            diskCache.ensureRegionLoaded(layerType, regionX, regionZ);
        }
    }

    /**
     * The fullscreen viewport rect, moved verbatim from the facade with the prefetch that traverses
     * it. Carries the layer type the offer gates on, which the shared demand rect
     * {@link cn.net.rms.confluxmap.core.pyramid.ViewportRect} does not.
     */
    public record ViewportRect(
        MapLayer.Type layerType, int lod, int minTileX, int maxTileX, int minTileZ, int maxTileZ
    ) {
        public boolean contains(final TileKey key) {
            return key.lod() == lod
                && key.tileX() >= minTileX && key.tileX() <= maxTileX
                && key.tileZ() >= minTileZ && key.tileZ() <= maxTileZ;
        }
    }
}
