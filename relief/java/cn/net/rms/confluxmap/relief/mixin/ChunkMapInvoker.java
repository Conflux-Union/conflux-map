package cn.net.rms.confluxmap.relief.mixin;

//#if MC>=260102
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
//#endif
//#if MC<=12111
//$$ import net.minecraft.nbt.NbtCompound;
//#endif
//#if MC>=12101 && MC<=12111
//$$ import net.minecraft.server.world.ServerChunkLoadingManager;
//#endif
//#if MC<=12006
//$$ import net.minecraft.server.world.ThreadedAnvilChunkStorage;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Upgrades a saved chunk the way the game does before loading it, read for the map. */
//#if MC>=260102
@Mixin(ChunkMap.class)
//#endif
//#if MC>=12101 && MC<=12111
//$$ @Mixin(ServerChunkLoadingManager.class)
//#endif
//#if MC<=12006
//$$ @Mixin(ThreadedAnvilChunkStorage.class)
//#endif
public interface ChunkMapInvoker {
    //#if MC>=260102
	@Invoker("upgradeChunkTag")
	CompoundTag confluxrelief$upgrade(CompoundTag tag);
    //#endif
    //#if MC>=12001 && MC<=12111
	//$$ @Invoker("updateChunkNbt")
	//$$ NbtCompound confluxrelief$upgrade(NbtCompound tag);
    //#endif
    //#if MC<=11802
	//$$ @Invoker("getUpdatedChunkNbt")
	//$$ NbtCompound confluxrelief$load(net.minecraft.util.math.ChunkPos pos) throws java.io.IOException;
    //#endif
}
