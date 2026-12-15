package cn.net.rms.confluxmap.relief.data;

//#if MC>=260102
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
//#endif
//#if MC>=12001 && MC<=12111
//$$ import net.minecraft.registry.entry.RegistryEntry;
//#endif
//#if MC==11802
//$$ import net.minecraft.util.registry.RegistryEntry;
//#endif
//#if MC<=12111
//$$ import net.minecraft.world.biome.Biome;
//$$ import net.minecraft.block.BlockState;
//$$ import net.minecraft.world.chunk.ChunkNibbleArray;
//$$ import net.minecraft.world.chunk.PalettedContainer;
//#endif
//#if MC>=12001 && MC<=12111
//$$ import net.minecraft.world.chunk.ReadableContainer;
//#endif
import org.jspecify.annotations.Nullable;

/**
 * One chunk as the world's save has it, read for {@link ChunkSnapshot#fromSave}. Only a finished
 * chunk has blocks worth drawing; the chunks round the edge of a generated area are kept half-done
 * (biomes, maybe bare terrain) and only lend their biomes to tints.
 *
 * @param states block states per section, null where the save has none or the chunk isn't finished
 * @param biomes per section, null where the save has none
 * @param blockLight per section, null where the save stores none or {@link SavedChunks} wasn't asked for light
 * @param skyLight the same
 * @param surface per column, indexed {@code (z << 4) | x}: the top block's y; empty unless finished
 * @param solid the same for the top block that stops movement or holds fluid
 */
public record SavedChunk(
	int chunkX,
	int chunkZ,
	boolean finished,
	@Nullable PalettedContainer<BlockState>[] states,
    //#if MC>=260102
	@Nullable PalettedContainerRO<Holder<Biome>>[] biomes,
	@Nullable DataLayer[] blockLight,
	@Nullable DataLayer[] skyLight,
    //#endif
    //#if MC>=12001 && MC<=12111
	//$$ @Nullable ReadableContainer<RegistryEntry<Biome>>[] biomes,
    //#endif
    //#if MC==11802
	//$$ @Nullable PalettedContainer<RegistryEntry<Biome>>[] biomes,
    //#endif
    //#if MC==11701
	//$$ net.minecraft.world.biome.source.@Nullable BiomeArray biomes,
    //#endif
    //#if MC<=12111
	//$$ @Nullable ChunkNibbleArray[] blockLight,
	//$$ @Nullable ChunkNibbleArray[] skyLight,
    //#endif
	int[] surface,
	int[] solid
) {
}
