package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.color.MaterialDetailProfile;
import cn.net.rms.confluxmap.core.util.Argb;
import java.util.Arrays;
import java.util.Map;

/** Immutable snapshots of the block outlines and sprite samples visible at close zoom. */
public final class ReliefDetail {
    // Four samples per block, matching sprite profiles and native PNG resolution.
    public static final int GRID = 4;
    public static final ReliefDetail EMPTY = new ReliefDetail(Map.of(), 0, 0, 0);

    public static final class Model {
        private final float[] tops;
        private final MaterialDetailProfile texture;

        public Model(float[] heights, MaterialDetailProfile texture) {
            if (heights.length != GRID * GRID) throw new IllegalArgumentException("Invalid outline grid");
            this.tops = heights.clone();
            this.texture = texture;
        }

        public double height(int cell) { return tops[cell]; }
        public int shade(int color, int cell) { return Argb.scale(color, texture.contrast(cell)); }
    }

    /** Accumulate the highest box at each sample centre. Gaps expose the block floor. */
    public static final class Outline {
        private final float[] tops = new float[GRID * GRID];
        private boolean empty = true;

        public void add(double x0, double y0, double z0, double x1, double y1, double z1) {
            for (int z = 0; z < GRID; z++) for (int x = 0; x < GRID; x++) {
                double u = (x + .5) / GRID, v = (z + .5) / GRID;
                if (u < x0 || u >= x1 || v < z0 || v >= z1) continue;
                int index = z * GRID + x;
                tops[index] = Math.max(tops[index], (float)y1);
                empty = false;
            }
        }

        public Model finish(MaterialDetailProfile texture) {
            // A fluid or a crossed plant can have no solid outline. Preserve its column.
            if (empty) Arrays.fill(tops, 1);
            return new Model(tops, texture);
        }
    }

    public static final class Tile {
        private final short[] heights;
        private final Model[] models;
        public Tile(short[] heights, Model[] models) {
            if (heights.length != 256 || models.length != 256) throw new IllegalArgumentException("Invalid detail chunk");
            this.heights = heights.clone();
            this.models = models.clone();
        }
    }

    private final Tile[] tiles;
    private final int x0, z0, side;

    public ReliefDetail(Map<Long,Tile> source, int centerX, int centerZ, int radius) {
        x0 = centerX - radius;
        z0 = centerZ - radius;
        side = radius * 2 + 1;
        tiles = new Tile[side * side];
        source.forEach((key, tile) -> {
            int x = (int)(key >> 32) - x0, z = key.intValue() - z0;
            if (x >= 0 && z >= 0 && x < side && z < side) tiles[z*side+x] = tile;
        });
    }

    Model at(int x, int h, int z) {
        int cx = (x >> 4) - x0, cz = (z >> 4) - z0;
        if (cx < 0 || cz < 0 || cx >= side || cz >= side) return null;
        var tile = tiles[cz * side + cx];
        int i = (z & 15) * 16 + (x & 15);
        return tile != null && tile.heights[i] == h ? tile.models[i] : null;
    }
}
