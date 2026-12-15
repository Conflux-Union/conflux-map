package cn.net.rms.confluxmap.relief.data;

import com.mojang.serialization.Codec;
import net.minecraft.SharedConstants;
//#if MC>=260102
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
//#endif
//#if MC>=12001 && MC<=12111
//$$ import net.minecraft.registry.entry.RegistryEntry;
//$$ import net.minecraft.registry.RegistryKeys;
//#endif
//#if MC==11802
//$$ import net.minecraft.util.registry.RegistryEntry;
//#endif
//#if MC<=12111
//$$ import net.minecraft.nbt.NbtCompound;
//$$ import net.minecraft.nbt.NbtList;
//#endif
import net.minecraft.nbt.NbtOps;
//#if MC>=260102
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.Heightmap;
//#endif
//#if MC<=12111
//$$ import net.minecraft.util.math.MathHelper;
//#endif
//#if MC>=11802 && MC<=12111
//$$ import net.minecraft.util.collection.PackedIntegerArray;
//#endif
//#if MC<=12111
//$$ import net.minecraft.world.World;
//$$ import net.minecraft.world.biome.Biome;
//$$ import net.minecraft.world.biome.BiomeKeys;
//$$ import net.minecraft.block.Block;
//$$ import net.minecraft.block.Blocks;
//$$ import net.minecraft.block.BlockState;
//$$ import net.minecraft.world.chunk.ChunkNibbleArray;
//$$ import net.minecraft.world.chunk.PalettedContainer;
//#endif
//#if MC>=12001 && MC<=12111
//$$ import net.minecraft.world.chunk.ReadableContainer;
//#endif
//#if MC<=12111
//$$ import net.minecraft.world.Heightmap;
//#endif
import org.jspecify.annotations.Nullable;

/**
 * Reads a chunk as the save stores it, which has stayed the same from 1.18 on, with the game's own
 * codecs rather than its chunk loader: that one builds a whole chunk and, before 1.21.2, starts on
 * its light and points of interest as it goes. The world's save in singleplayer ({@link SavedChunks})
 * and the chunks a server shares both come this way. No client classes, so the server half uses it
 * too. It keeps nothing between reads, so threads can share one.
 */
public final class ChunkTags {
    //#if MC>=260102
	private final Level level;
    //#endif
    //#if MC<=12111
	//$$ private final World level;
    //#endif
	private final boolean withLight;
    //#if MC>=11802
	private final Codec<PalettedContainer<BlockState>> blockStates;
    //#endif
    //#if MC>=260102
	private final Codec<PalettedContainerRO<Holder<Biome>>> biomes;
    //#endif
    //#if MC>=12001 && MC<=12111
	//$$ private final Codec<ReadableContainer<RegistryEntry<Biome>>> biomes;
    //#endif
    //#if MC==11802
	//$$ private final Codec<PalettedContainer<RegistryEntry<Biome>>> biomes;
    //#endif
	private final int heightBits;

	/** What a chunk's save says about it without reading its blocks. */
	public record Summary(boolean finished, int maxY, int floorY) {
		public static final Summary UNFINISHED = new Summary(false, Integer.MIN_VALUE, Integer.MIN_VALUE);
	}

	/**
	 * For chunks of {@code level}, whose registries name the biomes. Block light is always kept;
	 * {@code withLight} keeps the sky light too, which only a view from under a roof draws.
	 */
    //#if MC>=260102
	public ChunkTags(Level level, boolean withLight) {
    //#endif
    //#if MC<=12111
	//$$ public ChunkTags(World level, boolean withLight) {
    //#endif
		this.level = level;
		this.withLight = withLight;
        //#if MC>=260102
		this.blockStates = level.palettedContainerFactory().blockStatesContainerCodec();
		this.biomes = level.palettedContainerFactory().biomeContainerCodec();
		this.heightBits = Mth.ceillog2(level.getHeight() + 1);
        //#endif
        //#if MC>=12109 && MC<=12111
		//$$ this.blockStates = level.getPalettesFactory().blockStatesContainerCodec();
		//$$ this.biomes = level.getPalettesFactory().biomeContainerCodec();
        //#endif
        //#if MC>=12001 && MC<=12108
		//$$ this.blockStates = PalettedContainer.createPalettedContainerCodec(Block.STATE_IDS, BlockState.CODEC, PalettedContainer.PaletteProvider.BLOCK_STATE, Blocks.AIR.getDefaultState());
        //#endif
        //#if MC>=12103 && MC<=12108
		//$$ net.minecraft.registry.Registry<Biome> registry = level.getRegistryManager().getOrThrow(RegistryKeys.BIOME);
		//$$ RegistryEntry<Biome> plains = registry.getOrThrow(BiomeKeys.PLAINS);
        //#endif
        //#if MC>=12001 && MC<=12101
		//$$ net.minecraft.registry.Registry<Biome> registry = level.getRegistryManager().get(RegistryKeys.BIOME);
        //#endif
        //#if MC==11802
		//$$ this.blockStates = PalettedContainer.createCodec(Block.STATE_IDS, BlockState.CODEC, PalettedContainer.PaletteProvider.BLOCK_STATE, Blocks.AIR.getDefaultState());
		//$$ net.minecraft.util.registry.Registry<Biome> registry = level.getRegistryManager().get(net.minecraft.util.registry.Registry.BIOME_KEY);
        //#endif
        //#if MC>=11802 && MC<=12101
		//$$ RegistryEntry<Biome> plains = registry.entryOf(BiomeKeys.PLAINS);
        //#endif
        //#if MC>=12006 && MC<=12108
		//$$ this.biomes = PalettedContainer.createReadableContainerCodec(registry.getIndexedEntries(), registry.getEntryCodec(), PalettedContainer.PaletteProvider.BIOME, plains);
        //#endif
        //#if MC==12001
		//$$ this.biomes = PalettedContainer.createReadableContainerCodec(registry.getIndexedEntries(), registry.createEntryCodec(), PalettedContainer.PaletteProvider.BIOME, plains);
        //#endif
        //#if MC==11802
		//$$ this.biomes = PalettedContainer.createCodec(registry.getIndexedEntries(), registry.createEntryCodec(), PalettedContainer.PaletteProvider.BIOME, plains);
        //#endif
        //#if MC>=11802 && MC<=12111
		//$$ this.heightBits = MathHelper.ceilLog2(level.getHeight() + 1);
        //#endif
        //#if MC==11701
		//$$ this.heightBits = MathHelper.log2DeBruijn(level.getHeight() + 1);
        //#endif
	}

    //#if MC>=11802
	public Codec<PalettedContainer<BlockState>> blockStates() {
		return this.blockStates;
	}
    //#endif

	/** The chunk in {@code tag}, already brought up to this version. */
	@SuppressWarnings("unchecked")
    //#if MC>=260102
	public SavedChunk read(int chunkX, int chunkZ, CompoundTag tag) {
    //#endif
    //#if MC<=12111
	//$$ public SavedChunk read(int chunkX, int chunkZ, NbtCompound tag) {
    //#endif
        //#if MC==11701
		//$$ tag = Nbt.compound(tag, "Level");
        //#endif
		boolean finished = finished(tag);
        //#if MC>=260102
		int count = this.level.getSectionsCount();
		int minSection = this.level.getMinSectionY();
        //#endif
        //#if MC<=12111
		//$$ int count = this.level.countVerticalSections();
		//$$ int minSection = this.level.getBottomSectionCoord();
        //#endif
		PalettedContainer<BlockState>[] states = new PalettedContainer[count];
        //#if MC>=260102
		PalettedContainerRO<Holder<Biome>>[] biomes = this.biomes(tag);
		DataLayer[] blockLight = new DataLayer[count];
		DataLayer[] skyLight = new DataLayer[count];
		ListTag sections = Nbt.list(tag, "sections");
        //#endif
        //#if MC>=12001 && MC<=12111
		//$$ ReadableContainer<RegistryEntry<Biome>>[] biomes = this.biomes(tag);
        //#endif
        //#if MC==11802
		//$$ PalettedContainer<RegistryEntry<Biome>>[] biomes = this.biomes(tag);
        //#endif
        //#if MC==11701
		//$$ net.minecraft.world.biome.source.BiomeArray biomes = this.biomes(tag);
        //#endif
        //#if MC<=12111
		//$$ ChunkNibbleArray[] blockLight = new ChunkNibbleArray[count];
		//$$ ChunkNibbleArray[] skyLight = new ChunkNibbleArray[count];
        //#endif
        //#if MC>=11802 && MC<=12111
		//$$ NbtList sections = Nbt.list(tag, "sections");
        //#endif
        //#if MC==11701
		//$$ NbtList sections = Nbt.list(tag, "Sections");
        //#endif
		for (int s = 0; s < sections.size(); s++) {
            //#if MC>=260102
			CompoundTag section = Nbt.compound(sections, s);
            //#endif
            //#if MC<=12111
			//$$ NbtCompound section = Nbt.compound(sections, s);
            //#endif
			int i = Nbt.sectionY(section) - minSection;
			if (i < 0 || i >= count) {
				continue;
			}
			if (finished) {
				states[i] = this.blockStates(section);
			}
			if (finished) {
				// Block light lights every view at night; sky light only the view from under a roof.
				blockLight[i] = light(section, "BlockLight");
				if (this.withLight) {
					skyLight[i] = light(section, "SkyLight");
				}
			}
		}
		int[] surface = finished ? this.surface(tag) : null;
		int[] solid = finished ? this.solid(tag) : null;
        //#if MC>=260102
		if (finished && surface == null && solid == null && !Nbt.compound(tag, "Heightmaps").contains(Heightmap.Types.WORLD_SURFACE.getSerializationKey())) {
        //#endif
        //#if MC>=12105 && MC<=12111
		//$$ if (finished && surface == null && solid == null && !Nbt.compound(tag, "Heightmaps").contains(Heightmap.Type.WORLD_SURFACE.getId())) {
        //#endif
        //#if MC<=12104
		//$$ if (finished && surface == null && solid == null && !Nbt.compound(tag, "Heightmaps").contains(Heightmap.Type.WORLD_SURFACE.getName())) {
        //#endif
			// A shared chunk comes without its height maps: they follow from its blocks.
            //#if MC>=260102
			surface = heights(states, minSection, Heightmap.Types.WORLD_SURFACE);
			solid = heights(states, minSection, Heightmap.Types.MOTION_BLOCKING);
            //#endif
            //#if MC<=12111
			//$$ surface = heights(states, minSection, Heightmap.Type.WORLD_SURFACE);
			//$$ solid = heights(states, minSection, Heightmap.Type.MOTION_BLOCKING);
            //#endif
		}
		finished &= surface != null && solid != null;
		return new SavedChunk(chunkX, chunkZ, finished, states, biomes, blockLight, skyLight, finished ? surface : new int[0], finished ? solid : new int[0]);
	}

	/** Only the biomes of the chunk in {@code tag}, already brought up to this version: per section, null where the save has none. */
	@SuppressWarnings("unchecked")
    //#if MC>=260102
	public @Nullable PalettedContainerRO<Holder<Biome>>[] biomes(CompoundTag tag) {
		int count = this.level.getSectionsCount();
		int minSection = this.level.getMinSectionY();
		PalettedContainerRO<Holder<Biome>>[] biomes = new PalettedContainerRO[count];
		ListTag sections = Nbt.list(tag, "sections");
    //#endif
    //#if MC>=12001 && MC<=12111
	//$$ public @Nullable ReadableContainer<RegistryEntry<Biome>>[] biomes(NbtCompound tag) {
    //#endif
    //#if MC==11802
	//$$ public @Nullable PalettedContainer<RegistryEntry<Biome>>[] biomes(NbtCompound tag) {
    //#endif
        //#if MC>=11802 && MC<=12111
		//$$ int count = this.level.countVerticalSections();
		//$$ int minSection = this.level.getBottomSectionCoord();
        //#endif
        //#if MC>=12001 && MC<=12111
		//$$ ReadableContainer<RegistryEntry<Biome>>[] biomes = new ReadableContainer[count];
        //#endif
        //#if MC==11802
		//$$ PalettedContainer<RegistryEntry<Biome>>[] biomes = new PalettedContainer[count];
        //#endif
        //#if MC>=11802 && MC<=12111
		//$$ NbtList sections = Nbt.list(tag, "sections");
        //#endif
        //#if MC>=11802
		for (int s = 0; s < sections.size(); s++) {
        //#endif
            //#if MC>=260102
			CompoundTag section = Nbt.compound(sections, s);
            //#endif
            //#if MC>=11802 && MC<=12111
			//$$ NbtCompound section = Nbt.compound(sections, s);
            //#endif
    //#if MC>=11802
			int i = Nbt.sectionY(section) - minSection;
			if (i >= 0 && i < count) {
				biomes[i] = this.biomes.parse(NbtOps.INSTANCE, Nbt.compound(section, "biomes")).resultOrPartial(e -> {
				}).orElse(null);
			}
		}
		return biomes;
	}
    //#endif
    //#if MC==11701
	//$$ public net.minecraft.world.biome.source.BiomeArray biomes(NbtCompound tag) {
        //$$ int[] ids = tag.getIntArray("Biomes");
        //$$ if (ids.length == 0) return null;
        //$$ return new net.minecraft.world.biome.source.BiomeArray(
            //$$ this.level.getRegistryManager().get(net.minecraft.util.registry.Registry.BIOME_KEY), this.level, ids);
    //$$ }
    //#endif

	/** A saved section's blocks, or null if it has none or they can't be read. */
    //#if MC>=260102
	public @Nullable PalettedContainer<BlockState> blockStates(CompoundTag section) {
    //#endif
    //#if MC<=12111
	//$$ public @Nullable PalettedContainer<BlockState> blockStates(NbtCompound section) {
    //#endif
    //#if MC>=11802
		return this.blockStates.parse(NbtOps.INSTANCE, Nbt.compound(section, "block_states")).resultOrPartial(e -> {
		}).orElse(null);
	}
    //#endif
    //#if MC==11701
        //$$ NbtList palette = Nbt.list(section, "Palette");
        //$$ long[] data = Nbt.longs(section, "BlockStates");
        //$$ if (palette.isEmpty() || data == null || data.length == 0) return null;
        //$$ PalettedContainer<BlockState> states = new net.minecraft.world.chunk.ChunkSection(0).getContainer();
        //$$ states.read(palette, data);
        //$$ return states;
    //$$ }
    //#endif

	/** Each column's top block y, or null if the chunk's save has no such height map. */
    //#if MC>=260102
	public int @Nullable [] surface(CompoundTag tag) {
		return this.heights(Nbt.longs(Nbt.compound(tag, "Heightmaps"), Heightmap.Types.WORLD_SURFACE.getSerializationKey()));
    //#endif
    //#if MC<=12111
	//$$ public int @Nullable [] surface(NbtCompound tag) {
    //#endif
        //#if MC>=12105 && MC<=12111
		//$$ return this.heights(Nbt.longs(Nbt.compound(tag, "Heightmaps"), Heightmap.Type.WORLD_SURFACE.getId()));
        //#endif
        //#if MC<=12104
		//$$ return this.heights(Nbt.longs(Nbt.compound(tag, "Heightmaps"), Heightmap.Type.WORLD_SURFACE.getName()));
        //#endif
	}

	/** Each column's top block that stops movement or holds fluid, or null if the save has none. */
    //#if MC>=260102
	public int @Nullable [] solid(CompoundTag tag) {
		return this.heights(Nbt.longs(Nbt.compound(tag, "Heightmaps"), Heightmap.Types.MOTION_BLOCKING.getSerializationKey()));
    //#endif
    //#if MC<=12111
	//$$ public int @Nullable [] solid(NbtCompound tag) {
    //#endif
        //#if MC>=12105 && MC<=12111
		//$$ return this.heights(Nbt.longs(Nbt.compound(tag, "Heightmaps"), Heightmap.Type.MOTION_BLOCKING.getId()));
        //#endif
        //#if MC<=12104
		//$$ return this.heights(Nbt.longs(Nbt.compound(tag, "Heightmaps"), Heightmap.Type.MOTION_BLOCKING.getName()));
        //#endif
	}

	/** A saved height map as each column's top block y, or null if it's missing or the wrong size. */
	private int @Nullable [] heights(long @Nullable [] packed) {
		if (packed == null) {
			return null;
		}
		try {
            //#if MC>=260102
			SimpleBitStorage storage = new SimpleBitStorage(this.heightBits, 256, packed);
            //#endif
            //#if MC>=11802 && MC<=12111
			//$$ PackedIntegerArray storage = new PackedIntegerArray(this.heightBits, 256, packed);
            //#endif
            //#if MC==11701
			//$$ net.minecraft.util.collection.PackedIntegerArray storage = new net.minecraft.util.collection.PackedIntegerArray(this.heightBits, 256, packed);
            //#endif
			int[] heights = new int[256];
            //#if MC>=260102
			int minY = this.level.getMinY();
            //#endif
            //#if MC<=12111
			//$$ int minY = this.level.getBottomY();
            //#endif
			for (int i = 0; i < 256; i++) {
				// Saved as the first free y above the column, counted from the bottom of the world.
				heights[i] = storage.get(i) + minY - 1;
			}
			return heights;
		} catch (RuntimeException e) {
			return null;
		}
	}

	/**
	 * Each column's top block of the kind a height map counts, from the sections there are: below
	 * the lowest of them if a column has none there.
	 */
    //#if MC>=260102
	private int[] heights(PalettedContainer<BlockState>[] states, int minSection, Heightmap.Types type) {
		java.util.function.Predicate<BlockState> counts = type.isOpaque();
    //#endif
    //#if MC<=12111
	//$$ private int[] heights(PalettedContainer<BlockState>[] states, int minSection, Heightmap.Type type) {
		//$$ java.util.function.Predicate<BlockState> counts = type.getBlockPredicate();
    //#endif
		int lowest = Integer.MAX_VALUE;
		for (int i = 0; i < states.length; i++) {
			if (states[i] != null) {
				lowest = Math.min(lowest, (i + minSection) * 16 - 1);
			}
		}
		int[] heights = new int[256];
        //#if MC>=260102
		java.util.Arrays.fill(heights, lowest == Integer.MAX_VALUE ? this.level.getMinY() - 1 : lowest);
        //#endif
        //#if MC<=12111
		//$$ java.util.Arrays.fill(heights, lowest == Integer.MAX_VALUE ? this.level.getBottomY() - 1 : lowest);
        //#endif
		for (int column = 0; column < 256; column++) {
			int x = column & 15;
			int z = column >> 4;
			found:
			for (int i = states.length - 1; i >= 0; i--) {
				if (states[i] == null) {
					continue;
				}
				for (int y = 15; y >= 0; y--) {
					if (counts.test(states[i].get(x, y, z))) {
						heights[column] = (i + minSection) * 16 + y;
						break found;
					}
				}
			}
		}
		return heights;
	}

	/** How high a finished chunk reaches and how deep its sky view can see. */
	public static Summary summaryOf(int[] surface, int[] solid) {
		int top = Integer.MIN_VALUE;
		int floor = Integer.MAX_VALUE;
		for (int i = 0; i < 256; i++) {
			top = Math.max(top, surface[i]);
			floor = Math.min(floor, solid[i]);
		}
		// Water and shallow overhangs can hide blocks below the height map, as in ChunkSnapshot.
		return new Summary(true, top, floor - 24);
	}

	/**
	 * Whether a chunk's blocks are final. A pre-generator's terrain-only chunks aren't: they have
	 * no trees, ores or villages yet and no light, and look different once the game finishes them.
	 * A chunk from before 1.18 reads as not even started once upgraded, which only means the game
	 * has yet to add the new depths under it; {@code below_zero_retrogen} names what it really was.
	 */
    //#if MC>=260102
	public static boolean finished(CompoundTag tag) {
    //#endif
    //#if MC<=12111
	//$$ public static boolean finished(NbtCompound tag) {
    //#endif
		String status = Nbt.string(tag, "Status");
		if ("empty".equals(status) || "minecraft:empty".equals(status)) {
			status = Nbt.string(Nbt.compound(tag, "below_zero_retrogen"), "target_status");
			return status.endsWith("heightmaps") || status.endsWith("initialize_light") || status.endsWith("light") || status.endsWith("spawn") || status.endsWith("full");
		}
		return status.equals("full") || status.equals("minecraft:full");
	}

	/**
	 * Whether the chunk's biomes are its own. Generation fills them in at its third step; a chunk
	 * saved before that has Plains everywhere, the game's stand-in. A chunk from before 1.18 that is
	 * waiting for its new depths (see {@link #finished}) has had its biomes all along.
	 */
    //#if MC>=260102
	public static boolean hasBiomes(CompoundTag tag) {
    //#endif
    //#if MC<=12111
	//$$ public static boolean hasBiomes(NbtCompound tag) {
    //#endif
		String status = Nbt.string(tag, "Status");
		if ("empty".equals(status) || "minecraft:empty".equals(status)) {
			return !Nbt.string(Nbt.compound(tag, "below_zero_retrogen"), "target_status").isEmpty();
		}
		return !status.isEmpty() && !status.endsWith("structure_starts") && !status.endsWith("structure_references");
	}

    //#if MC>=260102
	private static @Nullable DataLayer light(CompoundTag section, String name) {
    //#endif
    //#if MC<=12111
	//$$ private static @Nullable ChunkNibbleArray light(NbtCompound section, String name) {
    //#endif
		byte[] bytes = Nbt.bytes(section, name);
        //#if MC>=260102
		return bytes == null || bytes.length != DataLayer.SIZE ? null : new DataLayer(bytes);
        //#endif
        //#if MC<=12111
		//$$ return bytes == null || bytes.length != ChunkNibbleArray.BYTES_LENGTH ? null : new ChunkNibbleArray(bytes);
        //#endif
	}

	/** This version's chunk data version: older chunks need upgrading before their fields mean what they say. */
	public static int dataVersion() {
        //#if MC>=260102
		return SharedConstants.getCurrentVersion().dataVersion().version();
        //#endif
        //#if MC>=12108 && MC<=12111
		//$$ return SharedConstants.getGameVersion().dataVersion().id();
        //#endif
        //#if MC>=11802 && MC<=12105
		//$$ return SharedConstants.getGameVersion().getSaveVersion().getId();
        //#endif
        //#if MC==11701
		//$$ return SharedConstants.getGameVersion().getWorldVersion();
        //#endif
	}
}
