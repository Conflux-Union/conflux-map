package cn.net.rms.confluxmap.core.tile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import org.junit.jupiter.api.Test;

class ResidentTileHierarchyTest {
    private static TileKey key(final int lod, final int tileX, final int tileZ) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain", lod, tileX, tileZ);
    }

    @Test
    void leafTracksEveryAncestorAndCleansUpOnRemoval() {
        final ResidentTileHierarchy hierarchy = new ResidentTileHierarchy();
        final TileKey lod0Leaf = key(0, 5, 3);
        final TileKey lod4Root = key(4, 0, 0);

        hierarchy.onAdded(lod0Leaf);

        assertEquals(4, hierarchy.trackedAncestorCount());
        assertTrue(hierarchy.hasResidentDescendants(lod4Root));

        hierarchy.onRemoved(lod0Leaf);

        assertEquals(0, hierarchy.trackedAncestorCount());
        assertFalse(hierarchy.hasResidentDescendants(lod4Root));
    }

    @Test
    void ancestorStaysTrackedWhileAnotherLeafBeneathItRemains() {
        final ResidentTileHierarchy hierarchy = new ResidentTileHierarchy();
        final TileKey lod2Ancestor = key(2, 1, 1);

        hierarchy.onAdded(key(0, 4, 4));
        hierarchy.onAdded(key(0, 7, 7));
        hierarchy.onRemoved(key(0, 4, 4));

        assertTrue(hierarchy.hasResidentDescendants(lod2Ancestor));
        hierarchy.onRemoved(key(0, 7, 7));
        assertFalse(hierarchy.hasResidentDescendants(lod2Ancestor));
    }

    @Test
    void negativeTilesFloorIntoTheirCoarserAncestor() {
        final ResidentTileHierarchy hierarchy = new ResidentTileHierarchy();

        hierarchy.onAdded(key(0, -3, -5));

        assertTrue(hierarchy.hasResidentDescendants(key(1, -2, -3)));
        assertTrue(hierarchy.hasResidentDescendants(key(4, -1, -1)));
        assertFalse(hierarchy.hasResidentDescendants(key(1, -1, -2)));
    }
}
