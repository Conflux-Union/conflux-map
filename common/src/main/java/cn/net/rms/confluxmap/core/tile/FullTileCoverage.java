package cn.net.rms.confluxmap.core.tile;

/**
 * Lightweight 1-bit {@link TileCoverage} for 2.5D oblique tiles, which are always rasterized
 * as complete 256x256 base tiles with zero {@link java.util.BitSet} allocation.
 */
public final class FullTileCoverage implements TileCoverage {
    private boolean complete;

    @Override
    public void cover(final TileUpdate.Rect changed) {
        if (changed != null && changed.width() > 0 && changed.height() > 0) {
            complete = true;
        }
    }

    @Override
    public boolean isComplete() {
        return complete;
    }
}
