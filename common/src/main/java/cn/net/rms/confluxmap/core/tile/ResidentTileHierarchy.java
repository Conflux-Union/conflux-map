package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.model.TileCacheKey;
import java.util.HashMap;
import java.util.Map;

/**
 * Tracks how many resident finer tiles exist strictly beneath each coarse ancestor tile so a
 * stand-in search can prune empty subtrees in {@code O(1)} without allocating child keys on
 * every frame. Walks {@link TileCacheKey#parentKey()} up to {@code key.gridSpec().maxLod()},
 * naturally isolating 2D layers and 2.5D cardinal rotations via {@link TileCacheKey#planeId()}.
 */
public final class ResidentTileHierarchy {
    private final Map<TileCacheKey, Integer> descendantCounts = new HashMap<>();

    public void onAdded(final TileCacheKey key) {
        TileCacheKey.requireSupported(key);
        final int maxLod = key.gridSpec().maxLod();
        TileCacheKey ancestor = key;
        for (int ancestorLod = key.lod() + 1; ancestorLod <= maxLod; ancestorLod++) {
            ancestor = ancestor.parentKey();
            descendantCounts.merge(ancestor, 1, Integer::sum);
        }
    }

    public void onRemoved(final TileCacheKey key) {
        TileCacheKey.requireSupported(key);
        final int maxLod = key.gridSpec().maxLod();
        TileCacheKey ancestor = key;
        for (int ancestorLod = key.lod() + 1; ancestorLod <= maxLod; ancestorLod++) {
            ancestor = ancestor.parentKey();
            descendantCounts.computeIfPresent(ancestor, (ignored, count) -> count <= 1 ? null : count - 1);
        }
    }

    public boolean hasResidentDescendants(final TileCacheKey key) {
        return key.lod() > 0 && descendantCounts.containsKey(key);
    }

    public void clear() {
        descendantCounts.clear();
    }

    int trackedAncestorCount() {
        return descendantCounts.size();
    }
}
