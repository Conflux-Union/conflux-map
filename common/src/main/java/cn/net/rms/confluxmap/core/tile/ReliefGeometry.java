package cn.net.rms.confluxmap.core.tile;

import cn.net.rms.confluxmap.core.util.Argb;
import java.util.List;

/** Immutable, atlas-independent snapshots of visible block faces for the relief worker. */
public final class ReliefGeometry {
    private ReliefGeometry() {}

    public static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
    }

    public record Tile(List<Column> columns) {
        public Column at(int x, int z) {
            return columns.get((z & 15) * 16 + (x & 15));
        }
    }

    public record Column(int highest, List<Block> blocks, int minY, long[] opaqueWords) {
        public Column(int highest, List<Block> blocks) { this(highest, blocks, 0, new long[0]); }
        boolean occludes(int y) {
            int bit = y - minY;
            return bit >= 0 && (bit >>> 6) < opaqueWords.length && (opaqueWords[bit >>> 6] & (1L << bit)) != 0;
        }
    }
    public record Block(int y, int tint, List<Face> faces, int emission) {
        public Block(int y, int tint, List<Face> faces) { this(y, tint, faces, 0); }
    }
    public record Vertex(double x, double y, double z, double u, double v) {
        double ordinate() { return z * ReliefMap.Z_SCALE - y * ReliefMap.Y_SCALE; }
    }

    /** Box models and crossed plant planes use parallelograms. Resolve their inverse projection once per model. */
    public static final class Face {
        final Vertex a, b, d;
        final double xMin, xMax, vMin, vMax, inverse;
        final boolean tinted, side, water;
        final Texture texture;

        public Face(Vertex a, Vertex b, Vertex d, Texture texture, boolean tinted, boolean side) {
            this(a, b, d, texture, tinted, side, false);
        }

        public Face(Vertex a, Vertex b, Vertex d, Texture texture, boolean tinted, boolean side, boolean water) {
            this.a = a;
            this.b = b;
            this.d = d;
            this.texture = texture;
            this.tinted = tinted;
            this.side = side;
            this.water = water;
            double bx = b.x - a.x, dx = d.x - a.x;
            double bv = b.ordinate() - a.ordinate(), dv = d.ordinate() - a.ordinate();
            xMin = a.x + Math.min(0, bx) + Math.min(0, dx);
            xMax = a.x + Math.max(0, bx) + Math.max(0, dx);
            vMin = a.ordinate() + Math.min(0, bv) + Math.min(0, dv);
            vMax = a.ordinate() + Math.max(0, bv) + Math.max(0, dv);
            double determinant = bx * dv - dx * bv;
            inverse = Math.abs(determinant) < 1e-7 ? 0 : 1 / determinant;
        }
    }

    /** Frame-zero sprite mip chain, independent of the game's native image lifetime. */
    public static final class Texture {
        private final int[][] levels;
        public Texture(int[] pixels, int size) {
            if (size < 1 || Integer.bitCount(size) != 1 || pixels.length != size * size)
                throw new IllegalArgumentException("Expected a square power-of-two sprite");
            levels = new int[Integer.numberOfTrailingZeros(size) + 1][];
            levels[0] = pixels.clone();
            for (int i = 1; i < levels.length; i++) {
                int[] src = levels[i - 1];
                int width = size >> i;
                int[] dest = levels[i] = new int[width * width];
                for (int y = 0; y < width; y++) for (int x = 0; x < width; x++) {
                    int p = 2 * x + 4 * y * width;
                    dest[y * width + x] = Argb.average4Weighted(src[p], src[p+1],
                        src[p+2*width], src[p+2*width+1]);
                }
            }
        }

        int sample(double u, double v, int pixelsPerBlock) {
            int level = Math.max(0, levels.length - 1 - (31 - Integer.numberOfLeadingZeros(pixelsPerBlock)));
            int size = 1 << (levels.length - 1 - level);
            int x = Math.max(0, Math.min(size - 1, (int) (u * size)));
            int y = Math.max(0, Math.min(size - 1, (int) (v * size)));
            int texel = levels[level][y * size + x];
            // Diorama renders the average colour of each face. Retain the coverage mask
            // at every zoom, and gradually reveal resource-pack texels on close inspection.
            int mean = levels[levels.length - 1][0];
            int detail = Math.max(0, Math.min(16, pixelsPerBlock - 4));
            if (detail == 16) return texel;
            int flat = 16 - detail;
            return Argb.pack(texel >>> 24,
                (Argb.red(texel) * detail + Argb.red(mean) * flat) >> 4,
                (Argb.green(texel) * detail + Argb.green(mean) * flat) >> 4,
                (Argb.blue(texel) * detail + Argb.blue(mean) * flat) >> 4);
        }
    }
}
