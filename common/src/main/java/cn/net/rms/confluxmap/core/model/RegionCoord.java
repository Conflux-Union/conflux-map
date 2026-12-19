package cn.net.rms.confluxmap.core.model;

/** Region grid coordinate (1 region = 16x16 chunks = 256x256 blocks). */
public record RegionCoord(int regionX, int regionZ) {
    public static RegionCoord ofChunk(final int chunkX, final int chunkZ) {
        return new RegionCoord(chunkX >> 4, chunkZ >> 4);
    }
}
