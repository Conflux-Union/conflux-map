package cn.net.rms.confluxmap.core.model;

/** Chunk mutation descriptor: a chunk whose stored column changed. */
public record ChunkDelta(int chunkX, int chunkZ) {
    public static ChunkDelta fullColumn(final int chunkX, final int chunkZ) {
        return new ChunkDelta(chunkX, chunkZ);
    }
}
