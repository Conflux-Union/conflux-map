package cn.net.rms.confluxmap.relief.bake;

//#if MC>=260102
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
//#endif
//#if MC<=12111
//$$ import net.minecraft.client.color.world.BiomeColors;
//$$ import net.minecraft.util.math.BlockPos;
//$$ import net.minecraft.util.math.Direction;
//$$ import net.minecraft.world.BlockRenderView;
//#endif
//#if MC<=12101
//$$ import net.minecraft.world.LightType;
//#endif
//#if MC>=12001 && MC<=12111
//$$ import net.minecraft.world.biome.ColorResolver;
//#endif
//#if MC<=11802
//$$ import net.minecraft.world.level.ColorResolver;
//#endif
//#if MC<=12111
//$$ import net.minecraft.block.Blocks;
//$$ import net.minecraft.block.entity.BlockEntity;
//$$ import net.minecraft.block.BlockState;
//$$ import net.minecraft.world.chunk.light.LightingProvider;
//$$ import net.minecraft.fluid.FluidState;
//$$ import net.minecraft.fluid.Fluids;
//#endif
import org.jspecify.annotations.Nullable;

/**
 * An empty world to hand a block's tint code, which notes the biome colour the code asks for.
 * Tint code that follows the biome, the game's and mods' alike, asks the world for its grass,
 * foliage or water colour; knowing which, the map blends that biome colour itself.
 */
//#if MC>=260102
final class TintProbe implements BlockAndTintGetter {
//#endif
//#if MC<=12111
//$$ final class TintProbe implements BlockRenderView {
//#endif
	private @Nullable ColorResolver asked;

	/** Forgets what the last tint code asked for. */
	void reset() {
		this.asked = null;
	}

	/** Whether the tint code asked for any biome colour, one the map knows or not. */
	boolean askedForBiome() {
		return this.asked != null;
	}

	/** The biome colour the tint code asked for first, or null. */
	@Nullable ColorResolver asked() {
		return this.asked;
	}

	/** The {@code BlockLooks.TINT_*} kind of the biome colour asked for, or {@code TINT_NONE}. */
	byte kind() {
		ColorResolver resolver = this.asked;
        //#if MC>=260102
		if (resolver == BiomeColors.GRASS_COLOR_RESOLVER) {
        //#endif
        //#if MC<=12111
		//$$ if (resolver == BiomeColors.GRASS_COLOR) {
        //#endif
			return BlockLooks.TINT_GRASS;
		}
        //#if MC>=260102
		if (resolver == BiomeColors.FOLIAGE_COLOR_RESOLVER) {
        //#endif
        //#if MC<=12111
		//$$ if (resolver == BiomeColors.FOLIAGE_COLOR) {
        //#endif
			return BlockLooks.TINT_FOLIAGE;
		}
        //#if MC>=260102
		if (resolver == BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER) {
        //#endif
        //#if MC>=12105 && MC<=12111
		//$$ if (resolver == BiomeColors.DRY_FOLIAGE_COLOR) {
        //#endif
        //#if MC>=12105
			return BlockLooks.TINT_DRY_FOLIAGE;
		}
        //#endif
        //#if MC>=260102
		if (resolver == BiomeColors.WATER_COLOR_RESOLVER || resolver == BiomeTints.water()) {
        //#endif
        //#if MC<=12111
		//$$ if (resolver == BiomeColors.WATER_COLOR || resolver == BiomeTints.water()) {
        //#endif
			return BlockLooks.TINT_WATER;
		}
		return BlockLooks.TINT_NONE;
	}

	@Override
    //#if MC>=260102
	public int getBlockTint(BlockPos pos, ColorResolver resolver) {
    //#endif
    //#if MC<=12111
	//$$ public int getColor(BlockPos pos, ColorResolver resolver) {
    //#endif
		if (this.asked == null) {
			this.asked = resolver;
		}
		return 0xFFFFFFFF;
	}

	@Override
	public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
		return null;
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
        //#if MC>=260102
		return Blocks.AIR.defaultBlockState();
        //#endif
        //#if MC<=12111
		//$$ return Blocks.AIR.getDefaultState();
        //#endif
	}

	@Override
	public FluidState getFluidState(BlockPos pos) {
        //#if MC>=260102
		return Fluids.EMPTY.defaultFluidState();
        //#endif
        //#if MC<=12111
		//$$ return Fluids.EMPTY.getDefaultState();
        //#endif
	}

	@Override
	public int getHeight() {
		return 384;
	}

	@Override
    //#if MC>=260102
	public int getMinY() {
    //#endif
    //#if MC<=12111
	//$$ public int getBottomY() {
    //#endif
		return -64;
	}

	@Override
    //#if MC>=260102
	public LevelLightEngine getLightEngine() {
		return LevelLightEngine.EMPTY;
    //#endif
    //#if MC>=12103 && MC<=12111
	//$$ public LightingProvider getLightingProvider() {
		//$$ return LightingProvider.DEFAULT;
    //#endif
    //#if MC<=12101
	//$$ public @Nullable LightingProvider getLightingProvider() {
		//$$ return null;
	//$$ }
//$$
	//$$ // There's no empty light engine to hand out before 1.21.2: answer light questions directly.
	//$$ @Override
	//$$ public int getLightLevel(LightType layer, BlockPos pos) {
		//$$ return 15;
    //#endif
	}

	@Override
    //#if MC>=260102
	public CardinalLighting cardinalLighting() {
		return CardinalLighting.DEFAULT;
    //#endif
    //#if MC<=12101
	//$$ public int getBaseLightLevel(BlockPos pos, int darkening) {
		//$$ return 15 - darkening;
	//$$ }
//$$
	//$$ @Override
    //#endif
    //#if MC<=12111
	//$$ public float getBrightness(Direction direction, boolean shade) {
		//$$ return 1.0F;
    //#endif
	}
}
