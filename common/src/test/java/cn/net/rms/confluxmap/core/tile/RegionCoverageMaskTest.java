package cn.net.rms.confluxmap.core.tile;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RegionCoverageMaskTest {

    @Test
    void lod0FullRectIsComplete() {
        final RegionCoverageMask mask = new RegionCoverageMask(0);
        assertFalse(mask.isComplete(), "a fresh texture has composed no region yet");
        mask.cover(new TileUpdate.Rect(0, 0, 256, 256));
        assertTrue(mask.isComplete(), "a LOD-0 tile is one region and the full rect is all of it");
    }

    @Test
    void lod2TwoQuadrantsIsIncomplete() {
        final RegionCoverageMask mask = new RegionCoverageMask(2);
        mask.cover(new TileUpdate.Rect(0, 0, 64, 64));
        mask.cover(new TileUpdate.Rect(192, 192, 64, 64));
        assertFalse(mask.isComplete(), "2 of 16 regions composed");
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                mask.cover(new TileUpdate.Rect(x * 64, z * 64, 64, 64));
            }
        }
        assertTrue(mask.isComplete(), "all 16 regions composed");
    }

    @Test
    void lod4NeedsAll256Regions() {
        final RegionCoverageMask mask = new RegionCoverageMask(4);
        for (int i = 0; i < 255; i++) {
            mask.cover(new TileUpdate.Rect((i % 16) * 16, (i / 16) * 16, 16, 16));
        }
        assertFalse(mask.isComplete(), "255 of 256 regions composed");
        mask.cover(new TileUpdate.Rect(15 * 16, 15 * 16, 16, 16));
        assertTrue(mask.isComplete(), "all 256 regions composed");
    }

    @Test
    void incrementalRectsAccumulate() {
        final RegionCoverageMask mask = new RegionCoverageMask(1);
        mask.cover(new TileUpdate.Rect(0, 0, 64, 64));
        assertFalse(mask.isComplete());
        mask.cover(new TileUpdate.Rect(128, 128, 128, 128));
        assertFalse(mask.isComplete());
        // A rect straddling region borders covers every region it touches: pixels 120..135
        // reach across the 128-pixel border of all four LOD-1 regions.
        mask.cover(new TileUpdate.Rect(120, 120, 16, 16));
        assertTrue(mask.isComplete());
    }
}
