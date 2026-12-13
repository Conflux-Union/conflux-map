package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.HashSet;
import java.util.Set;

/**
 * The real plane's incremental recompose payload: the session token the compose must match, the
 * fine regions that changed ({@code null} = full recompose), and the LOD-0 sub-rect a stored chunk
 * claims ({@code null} = the full tile). Capture events merge fine-region sets per tile with
 * {@link #merge}; the payload rides {@link TileNode#pendingWork}.
 */
public record DirtyWork(long token, Set<Long> regions, TileUpdate.Rect lod0Rect) {

    /** The full-tile LOD-0 claim, package-visible for the compose path in this package. */
    static final TileUpdate.Rect FULL_RECT = new TileUpdate.Rect(
        0, 0, RegionColumns.SIZE, RegionColumns.SIZE
    );

    public static DirtyWork full(final long token) {
        return new DirtyWork(token, null, null);
    }

    public static DirtyWork regions(final long token, final int regionX, final int regionZ) {
        return new DirtyWork(token, Set.of(regionKey(regionX, regionZ)), FULL_RECT);
    }

    public static DirtyWork chunk(
        final long token,
        final int chunkX,
        final int chunkZ,
        final int regionX,
        final int regionZ
    ) {
        final long regionOriginX = (long) regionX * RegionColumns.SIZE;
        final long regionOriginZ = (long) regionZ * RegionColumns.SIZE;
        final long chunkOriginX = (long) chunkX * 16L;
        final long chunkOriginZ = (long) chunkZ * 16L;
        final int minX = (int) Math.max(0L, chunkOriginX - 1L - regionOriginX);
        final int minZ = (int) Math.max(0L, chunkOriginZ - 1L - regionOriginZ);
        final int maxX = (int) Math.min(
            RegionColumns.SIZE, chunkOriginX + 17L - regionOriginX
        );
        final int maxZ = (int) Math.min(
            RegionColumns.SIZE, chunkOriginZ + 17L - regionOriginZ
        );
        return new DirtyWork(
            token,
            Set.of(regionKey(regionX, regionZ)),
            new TileUpdate.Rect(minX, minZ, maxX - minX, maxZ - minZ)
        );
    }

    public static DirtyWork merge(final DirtyWork older, final DirtyWork newer) {
        if (newer.regions == null || older.regions == null) {
            return full(newer.token);
        }
        // Most capture batches update the same region repeatedly. Keep its immutable set
        // and expand only the LOD-0 rectangle until a new region joins the batch.
        Set<Long> merged = older.regions;
        if (!merged.containsAll(newer.regions)) {
            merged = new HashSet<>(merged);
            merged.addAll(newer.regions);
        }
        return new DirtyWork(newer.token, Set.copyOf(merged), mergeRects(older.lod0Rect, newer.lod0Rect));
    }

    private static TileUpdate.Rect mergeRects(
        final TileUpdate.Rect first, final TileUpdate.Rect second
    ) {
        final int minX = Math.min(first.x(), second.x());
        final int minY = Math.min(first.y(), second.y());
        final int maxX = Math.max(
            first.x() + first.width(), second.x() + second.width()
        );
        final int maxY = Math.max(
            first.y() + first.height(), second.y() + second.height()
        );
        return new TileUpdate.Rect(minX, minY, maxX - minX, maxY - minY);
    }

    static long regionKey(final int regionX, final int regionZ) {
        return ((long) regionX << 32) | (regionZ & 0xFFFFFFFFL);
    }
}
