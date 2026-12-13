package cn.net.rms.confluxmap.core.pyramid;

import static cn.net.rms.confluxmap.core.color.ShadingPipeline.NO_HEIGHT;
import static cn.net.rms.confluxmap.core.color.ShadingPipeline.filledShoulderWithSentinels;
import static cn.net.rms.confluxmap.core.store.RegionColumns.SIZE;

import cn.net.rms.confluxmap.core.color.ShadingPipeline;
import cn.net.rms.confluxmap.core.color.XaeroMapStyle;
import cn.net.rms.confluxmap.core.model.ChunkSnapshot;
import cn.net.rms.confluxmap.core.model.SurfaceKind;
import cn.net.rms.confluxmap.core.store.ColumnStore;
import cn.net.rms.confluxmap.core.store.RegionColumns;
import cn.net.rms.confluxmap.core.tile.TileUpdate;
import java.util.Arrays;

/**
 * Three rolling rows of relief samples. Region column x maps to slot x + 1 so both
 * styles can read their neighbors without testing for edges at every pixel.
 * Only the row buffers survive a compose. Region references stay local to this pass.
 */
final class ReliefRows {
    private static final byte[] UNKNOWN_ROW = new byte[SIZE];
    private final ColumnStore store;
    private final RegionColumns region;
    private final RegionColumns.TileRows rows;
    private final int first;
    private final int last;
    private final RegionColumns west;
    private final RegionColumns east;
    private Row north;
    private Row center;
    private Row south;

    ReliefRows(
        final ColumnStore store, final RegionColumns region, final TileUpdate.Rect bounds,
        final RegionColumns.TileRows rows, final Row[] scratch
    ) {
        this.store = store;
        this.region = region;
        this.rows = rows;
        first = bounds.x() - 1;
        last = bounds.x() + bounds.width();
        west = first < 0 ? store.region(region.regionX - 1, region.regionZ) : null;
        east = last == SIZE ? store.region(region.regionX + 1, region.regionZ) : null;
        north = scratch[0];
        center = scratch[1];
        south = scratch[2];
        // Seed the two rows that become north and center on the first advance.
        load(center, bounds.y() - 1);
        load(south, bounds.y());
    }

    void advance(final int z) {
        final Row spare = north;
        north = center;
        center = south;
        south = spare;
        load(south, z + 1);
    }

    boolean empty() {
        return center.empty;
    }

    int xaeroTerrain(
        final int x, final boolean floor, final int color, final int height, final XaeroMapStyle.Shadow shadow
    ) {
        final int[] above = north.heights(floor);
        final int[] below = south.heights(floor);
        return XaeroMapStyle.applyTerrain(
            color, height,
            filledShoulderWithSentinels(above[x], below[x], height),
            filledShoulderWithSentinels(above[x - 1], below[x + 1], height),
            1, true, shadow
        );
    }

    double multiplier(final int x, final boolean floor) {
        final int[] row = center.heights(floor);
        final int y = row[x];
        if (y == NO_HEIGHT) {
            return 1.0;
        }
        final int[] above = north.heights(floor);
        final int[] below = south.heights(floor);
        final int west = row[x - 1];
        final int east = row[x + 1];
        final int sw = below[x - 1];
        final int ne = above[x + 1];
        return ShadingPipeline.directionalReliefMultiplierWithSentinels(
            filledShoulderWithSentinels(west, east, y),
            filledShoulderWithSentinels(below[x], above[x], y),
            filledShoulderWithSentinels(sw, ne, y),
            filledShoulderWithSentinels(east, west, y),
            filledShoulderWithSentinels(above[x], below[x], y),
            filledShoulderWithSentinels(ne, sw, y),
            1
        );
    }

    static boolean isWaterOrIce(final byte kind) {
        return kind == SurfaceKind.WATER.ordinal() || kind == SurfaceKind.ICE.ordinal();
    }

    private void load(final Row row, final int z) {
        final boolean outside = z < 0 || z >= SIZE;
        final int rz = region.regionZ + Math.floorDiv(z, SIZE);
        final int localZ = Math.floorMod(z, SIZE);
        if (first < 0) {
            row.edge(0, outside ? store.region(region.regionX - 1, rz) : west, SIZE - 1, localZ);
        }
        if (last == SIZE) {
            row.edge(SIZE + 1, outside ? store.region(region.regionX + 1, rz) : east, 0, localZ);
        }
        final int from = Math.max(0, first);
        final int end = Math.min(SIZE, last + 1);
        if (outside) {
            final RegionColumns neighbor = store.region(region.regionX, rz);
            for (int x = from; x < end; x++) {
                row.edge(x + 1, neighbor, x, localZ);
            }
            return;
        }
        // Unexplored rows still supply absent shoulders to adjacent rows.
        row.empty = Arrays.equals(rows.kind, z * SIZE + from, z * SIZE + end, UNKNOWN_ROW, 0, end - from);
        if (row.empty) {
            Arrays.fill(row.surface, from + 1, end + 1, NO_HEIGHT);
            Arrays.fill(row.floor, from + 1, end + 1, NO_HEIGHT);
            return;
        }
        for (int x = from; x < end; x++) {
            final int index = z * SIZE + x;
            final byte kind = rows.kind[index];
            final int y = rows.surfaceY[index];
            if (kind == SurfaceKind.UNKNOWN.ordinal() || kind == SurfaceKind.VOID.ordinal()
                || y == ChunkSnapshot.NO_SURFACE) {
                row.surface[x + 1] = row.floor[x + 1] = NO_HEIGHT;
            } else {
                row.surface[x + 1] = y;
                row.floor[x + 1] = isWaterOrIce(kind) ? y - (rows.fluidDepth[index] & 0xFF) : y;
            }
        }
    }

    static final class Row {
        boolean empty;
        final int[] surface = new int[SIZE + 2];
        final int[] floor = new int[SIZE + 2];

        private int[] heights(final boolean bathymetry) {
            return bathymetry ? floor : surface;
        }

        private void edge(final int index, final RegionColumns region, final int x, final int z) {
            if (region == null) {
                surface[index] = floor[index] = NO_HEIGHT;
                return;
            }
            // Read both values from the same neighbor revision. Never hold two region locks.
            synchronized (region) {
                final short y = region.reliefYAt(x, z, false);
                surface[index] = y == ChunkSnapshot.NO_SURFACE ? NO_HEIGHT : y;
                floor[index] = y == ChunkSnapshot.NO_SURFACE ? NO_HEIGHT : region.reliefYAt(x, z, true);
            }
        }
    }
}
