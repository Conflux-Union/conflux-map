package cn.net.rms.confluxmap.core.model;

/**
 * Chunk mutation descriptor carrying an optional vertical envelope {@code [minY, maxY]}.
 * Two-dimensional planes use {@code (chunkX, chunkZ)} only; three-dimensional consumers can
 * bound oblique shifts and shadow rays with the vertical envelope.
 */
public record ChunkDelta(int chunkX, int chunkZ, int minY, int maxY) {
    public static final int UNKNOWN_MIN_Y = Integer.MAX_VALUE;
    public static final int UNKNOWN_MAX_Y = Integer.MIN_VALUE;

    public static ChunkDelta fullColumn(final int chunkX, final int chunkZ) {
        return new ChunkDelta(chunkX, chunkZ, UNKNOWN_MIN_Y, UNKNOWN_MAX_Y);
    }

    public boolean hasVerticalBounds() {
        return minY <= maxY;
    }
}
