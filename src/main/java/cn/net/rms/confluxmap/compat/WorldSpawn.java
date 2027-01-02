package cn.net.rms.confluxmap.compat;

import cn.net.rms.confluxmap.core.multiworld.SpawnPos;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;

/** Client-side world spawn read, isolated here for the pre-1.21.9 and 26.x API changes. */
public final class WorldSpawn {
    private WorldSpawn() {
    }

    /** Current client world spawn position, or null when no world is loaded. */
    public static SpawnPos spawnPos(final MinecraftClient client) {
        if (client == null || client.world == null) {
            return null;
        }
        final BlockPos pos = spawnBlockPos(client.world);
        return pos == null ? null : new SpawnPos(pos.getX(), pos.getY(), pos.getZ());
    }

    private static BlockPos spawnBlockPos(final ClientWorld world) {
        //#if MC>=260100
        //$$ final net.minecraft.world.level.storage.LevelData.RespawnData data = world.getRespawnData();
        //$$ return data == null ? null : data.pos();
        //#elseif MC>=12109
        //$$ final net.minecraft.world.WorldProperties.SpawnPoint point = world.getSpawnPoint();
        //$$ return point == null ? null : point.getPos();
        //#else
        return world.getSpawnPos();
        //#endif
    }
}
