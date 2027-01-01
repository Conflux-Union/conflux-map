package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.core.net.ChunkLoadBand;
import java.util.Optional;
//#if MC<260100
import net.minecraft.server.world.ChunkHolder;
//#else
//$$ import net.minecraft.server.level.ChunkHolder;
//#endif
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.ChunkPos;

/** Version-adapted read access to the server's authoritative effective chunk ticket level. */
public final class ChunkLoadStateAccess {
    private ChunkLoadStateAccess() {
    }

    public record State(int level, ChunkLoadBand band) {
    }

    public static Optional<State> read(final ServerWorld world, final ChunkPos pos) {
        final ChunkHolder holder = chunkHolder(world, chunkLong(pos));
        if (holder == null) {
            return Optional.empty();
        }
        final int level = ticketLevel(holder);
        final ChunkLoadBand band = ChunkLoadBand.fromTicketLevel(level);
        return band == ChunkLoadBand.UNLOADED
            ? Optional.empty()
            : Optional.of(new State(level, band));
    }

    /**
     * Presence probe for viewport scans without allocating intermediate state. A chunk is
     * loaded exactly when {@link #read} exposes a non-unloaded band for it, so the timing
     * overlay and the load-state overlay agree on which chunks exist on the server.
     */
    public static boolean isLoaded(final ServerWorld world, final int chunkX, final int chunkZ) {
        final ChunkHolder holder = chunkHolder(world, chunkLong(chunkX, chunkZ));
        return holder != null
            && ChunkLoadBand.fromTicketLevel(ticketLevel(holder)) != ChunkLoadBand.UNLOADED;
    }

    private static ChunkHolder chunkHolder(final ServerWorld world, final long key) {
        //#if MC>=260100
        //$$ return world.getChunkSource().chunkMap.getVisibleChunkIfPresent(key);
        //#elseif MC>=12100
        //$$ return world.getChunkManager().chunkLoadingManager.getChunkHolder(key);
        //#else
        return world.getChunkManager().threadedAnvilChunkStorage.getChunkHolder(key);
        //#endif
    }

    private static int ticketLevel(final ChunkHolder holder) {
        //#if MC>=260100
        //$$ return holder.getTicketLevel();
        //#else
        return holder.getLevel();
        //#endif
    }

    private static long chunkLong(final ChunkPos pos) {
        //#if MC>=260100
        //$$ return pos.pack();
        //#else
        return pos.toLong();
        //#endif
    }

    private static long chunkLong(final int chunkX, final int chunkZ) {
        //#if MC>=260100
        //$$ return ChunkPos.pack(chunkX, chunkZ);
        //#else
        return ChunkPos.toLong(chunkX, chunkZ);
        //#endif
    }
}
