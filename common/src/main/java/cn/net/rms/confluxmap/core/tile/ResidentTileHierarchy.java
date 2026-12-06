package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.util.TileMath;
import java.util.HashMap;
import java.util.Map;

/**
 * Tracks how many resident finer tiles exist strictly beneath each coarse ancestor tile so
 * {@link LodFallbackResolver} can prune empty subtrees in {@code O(1)} without allocating
 * child {@link TileKey}s on every frame.
 */
public final class ResidentTileHierarchy {
    private final Map<TileKey, Integer> descendantCounts = new HashMap<>();

    public void onAdded(final TileKey key) {
        for (int ancestorLod = key.lod() + 1; ancestorLod <= TileMath.MAX_LOD; ancestorLod++) {
            final int delta = ancestorLod - key.lod();
            final TileKey ancestor = new TileKey(
                key.world(),
                key.dimension(),
                key.layerId(),
                ancestorLod,
                TileMath.ancestorTile(key.tileX(), delta),
                TileMath.ancestorTile(key.tileZ(), delta)
            );
            descendantCounts.merge(ancestor, 1, Integer::sum);
        }
    }

    public void onRemoved(final TileKey key) {
        for (int ancestorLod = key.lod() + 1; ancestorLod <= TileMath.MAX_LOD; ancestorLod++) {
            final int delta = ancestorLod - key.lod();
            final TileKey ancestor = new TileKey(
                key.world(),
                key.dimension(),
                key.layerId(),
                ancestorLod,
                TileMath.ancestorTile(key.tileX(), delta),
                TileMath.ancestorTile(key.tileZ(), delta)
            );
            descendantCounts.computeIfPresent(ancestor, (ignored, count) -> count <= 1 ? null : count - 1);
        }
    }

    public boolean hasResidentDescendants(final TileKey key) {
        return key.lod() > 0 && descendantCounts.containsKey(key);
    }

    public void clear() {
        descendantCounts.clear();
    }

    int trackedAncestorCount() {
        return descendantCounts.size();
    }
}
