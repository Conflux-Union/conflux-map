package cn.net.rms.confluxmap.core.pyramid;

import cn.net.rms.confluxmap.core.color.MapColorStyle;
import cn.net.rms.confluxmap.core.color.XaeroMapStyle;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;

/**
 * Full-resolution terrain before lighting. One LOD-2 footprint costs at most 6 MiB.
 * Copies under the cache lock keep both worker scratch and mutable uploads private.
 * Never take a region monitor while holding this lock.
 */
final class RegionShadeCache {
    static final int CAPACITY = 16;
    private final LinkedHashMap<CacheKey, Entry> entries = new LinkedHashMap<>(CAPACITY, 0.75f, true);

    private record CacheKey(String layerId, long regionKey) {
    }

    record Style(MapColorStyle colors, XaeroMapStyle.Shadow shadow, MapLayer.Type layerType, int voidColor) {
    }

    /** Pin the exact neighbors used by this pass, even if a region is evicted mid-compose. */
    static final class Neighborhood {
        private final String layerId;
        private final RegionColumns[] regions = new RegionColumns[9];
        private final int[] versions = new int[9];

        Neighborhood(final String layerId, final ColumnStore store, final RegionColumns center) {
            this.layerId = layerId;
            for (int i = 0; i < regions.length; i++) {
                final RegionColumns region = i == 4 ? center
                    : store.region(center.regionX + i % 3 - 1, center.regionZ + i / 3 - 1);
                regions[i] = region;
                versions[i] = region == null ? 0 : region.version();
            }
        }

        RegionColumns at(final int dx, final int dz) {
            return regions[4 + dz * 3 + dx];
        }

        private CacheKey key() {
            return new CacheKey(layerId, DirtyWork.regionKey(regions[4].regionX, regions[4].regionZ));
        }
    }

    synchronized boolean load(
        final Neighborhood area, final Style style, final RegionColumns.TileRows rows, final int[] pixels
    ) {
        final Entry entry = entries.get(area.key());
        if (entry == null || !entry.matches(area, style)) {
            return false;
        }
        System.arraycopy(entry.pixels, 0, pixels, 0, pixels.length);
        System.arraycopy(entry.light, 0, rows.light, 0, pixels.length);
        System.arraycopy(entry.kind, 0, rows.kind, 0, pixels.length);
        return true;
    }

    synchronized void save(
        final Neighborhood area, final Style style, final RegionColumns.TileRows rows,
        final int[] pixels, final boolean allowEviction
    ) {
        // A racing writer can change the center snapshot or a single relief sample.
        for (int i = 0; i < area.regions.length; i++) {
            if (area.regions[i] != null && area.regions[i].version() != area.versions[i]) {
                return;
            }
        }
        final CacheKey key = area.key();
        Entry entry = entries.get(key);
        if (entry == null) {
            if (entries.size() < CAPACITY) {
                entry = new Entry();
            } else if (allowEviction) {
                entry = entries.remove(entries.keySet().iterator().next());
            } else {
                // A coarse scan can touch 256 regions. Keep the active working set resident.
                return;
            }
            entries.put(key, entry);
        }
        entry.style = style;
        entry.versions = area.versions;
        for (int i = 0; i < area.regions.length; i++) {
            entry.regions[i] = area.regions[i] == null ? null : new WeakReference<>(area.regions[i]);
        }
        System.arraycopy(pixels, 0, entry.pixels, 0, pixels.length);
        System.arraycopy(rows.light, 0, entry.light, 0, pixels.length);
        System.arraycopy(rows.kind, 0, entry.kind, 0, pixels.length);
    }

    synchronized void clear() {
        entries.clear();
    }

    private static final class Entry {
        private final int[] pixels = new int[RegionColumns.SIZE * RegionColumns.SIZE];
        private final byte[] light = new byte[pixels.length];
        private final byte[] kind = new byte[pixels.length];
        private final WeakReference<?>[] regions = new WeakReference<?>[9];
        private int[] versions;
        private Style style;

        private boolean matches(final Neighborhood area, final Style requested) {
            if (!style.equals(requested)) {
                return false;
            }
            for (int i = 0; i < regions.length; i++) {
                // A cleared reference must not match a newly absent neighbor.
                final RegionColumns region = area.regions[i];
                if (region == null ? regions[i] != null
                    : regions[i] == null || regions[i].get() != region || versions[i] != area.versions[i]) {
                    return false;
                }
            }
            return true;
        }
    }
}
