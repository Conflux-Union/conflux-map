package cn.net.rms.confluxmap.core.tile;

/** Chunk bounds covering the inverse-projected screen, or an explicit square around its center. */
public record ReliefCoverage(int minX, int maxX, int minZ, int maxZ, int centerX, int centerZ) {
    public static ReliefCoverage forView(ReliefMap.Camera camera, int minY, int maxY, boolean automatic, int radius) {
        int x = chunk(camera.x()), z = chunk(camera.z());
        if (!automatic) return new ReliefCoverage(x-radius, x+radius, z-radius, z+radius, x, z);
        return new ReliefCoverage(chunk(camera.worldX(0)), chunk(camera.worldX(camera.width())),
            chunk(camera.worldZ(0, minY) - 1), chunk(camera.worldZ(camera.height(), maxY + 1.0) + 1), x, z);
    }

    private static int chunk(double block) { return (int)Math.floor(block) >> 4; }

    public boolean contains(long key) {
        int x = (int)(key >> 32), z = (int)key;
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    /** Visits one ring position per step without building or sorting a screen-sized candidate list. */
    public static final class Scan {
        private final ReliefCoverage bounds;
        private final int lastRing;
        private int ring, position;

        public Scan(ReliefCoverage bounds) {
            this.bounds = bounds;
            lastRing = Math.max(Math.max(bounds.centerX-bounds.minX, bounds.maxX-bounds.centerX),
                Math.max(bounds.centerZ-bounds.minZ, bounds.maxZ-bounds.centerZ));
        }

        public boolean done() { return ring > lastRing; }

        public long next() {
            int dx = 0, dz = 0;
            if (ring > 0) {
                int width = 2 * ring, offset = position % width;
                switch (position / width) {
                    case 0 -> { dx = -ring + offset; dz = -ring; }
                    case 1 -> { dx = ring; dz = -ring + offset; }
                    case 2 -> { dx = ring - offset; dz = ring; }
                    default -> { dx = -ring; dz = ring - offset; }
                }
            }
            if (++position >= Math.max(1, 8 * ring)) {
                position = 0;
                ring++;
            }
            return ReliefGeometry.key(bounds.centerX + dx, bounds.centerZ + dz);
        }
    }
}
