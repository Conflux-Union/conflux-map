package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.store.RegionColumns;
import java.util.BitSet;

/**
 * Which of a tile's {@code 2^lod x 2^lod} regions have been composed into its texture. A
 * texture whose regions are not all covered is resident but full of holes - regions absent
 * from the in-memory store at compose time are left transparent - so the render side must
 * not treat it as an exact layer.
 *
 * <p>{@link #cover} takes the rects a compose actually wrote (tile-pixel coordinates, one
 * region spanning {@link RegionColumns#SIZE} {@code >> lod} pixels on a side) and marks every
 * region the rect touches; incremental rects accumulate. A full-tile update covers every
 * region, so predicted tiles, whose updates are always full, complete naturally.
 */
public final class RegionCoverageMask implements TileCoverage {
    private final int regionPixels;
    private final int regionsPerSide;
    private final int totalRegions;
    private final BitSet covered;

    public RegionCoverageMask(final int lod) {
        this.regionsPerSide = 1 << lod;
        this.regionPixels = RegionColumns.SIZE >> lod;
        this.totalRegions = regionsPerSide * regionsPerSide;
        this.covered = new BitSet(totalRegions);
    }

    /** Marks every region the composed rect touches, accumulating with previous calls. */
    @Override
    public void cover(final TileUpdate.Rect changed) {
        final int minX = changed.x() / regionPixels;
        final int maxX = (changed.x() + changed.width() - 1) / regionPixels;
        final int minZ = changed.y() / regionPixels;
        final int maxZ = (changed.y() + changed.height() - 1) / regionPixels;
        for (int z = minZ; z <= maxZ; z++) {
            final int rowBase = z * regionsPerSide;
            for (int x = minX; x <= maxX; x++) {
                covered.set(x + rowBase);
            }
        }
    }

    /** Whether every region the tile covers has been composed into its texture. */
    @Override
    public boolean isComplete() {
        return covered.cardinality() == totalRegions;
    }
}
