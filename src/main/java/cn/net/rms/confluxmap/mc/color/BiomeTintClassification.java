package cn.net.rms.confluxmap.mc.color;

import cn.net.rms.confluxmap.core.predict.SyncedMaterialPalette;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.tag.FluidTags;

/**
 * Server-safe block tint category classification shared by {@link BiomeTintResolver}
 * and server-side tests without loading client-only color classes.
 */
public final class BiomeTintClassification {
    private BiomeTintClassification() {}

    /** Tint category retained when a synchronized material is sampled away from its source chunk. */
    public static SyncedMaterialPalette.Tint syncedTint(final BlockState state) {
        final Block block = state.getBlock();
        if (block == Blocks.SPRUCE_LEAVES || block == Blocks.BIRCH_LEAVES) {
            return SyncedMaterialPalette.Tint.FIXED;
        }
        if (isWater(state)) {
            return SyncedMaterialPalette.Tint.WATER;
        }
        if (isFoliageTinted(block)) {
            return SyncedMaterialPalette.Tint.FOLIAGE;
        }
        if (isGrassTinted(block)) {
            return SyncedMaterialPalette.Tint.GRASS;
        }
        return SyncedMaterialPalette.Tint.NONE;
    }

    public static boolean isWater(final BlockState state) {
        //#if MC>=260100
        //$$ return !state.getFluidState().isEmpty() && state.getFluidState().is(FluidTags.WATER);
        //#else
        return !state.getFluidState().isEmpty() && state.getFluidState().isIn(FluidTags.WATER);
        //#endif
    }

    /** §3: oak/jungle/acacia/dark oak/mangrove leaves plus vines use the generic foliage function. */
    public static boolean isFoliageTinted(final Block block) {
        if (block == Blocks.OAK_LEAVES || block == Blocks.JUNGLE_LEAVES
            || block == Blocks.ACACIA_LEAVES || block == Blocks.DARK_OAK_LEAVES
            || block == Blocks.VINE) {
            return true;
        }
        //#if MC>=11900
        //$$ // Mangrove leaves are greyscale like oak leaves and vanilla registers them with the
        //$$ // generic biome foliage provider (not a fixed constant like spruce/birch), so they
        //$$ // must receive the biome foliage tint in every live and synchronized palette path.
        //$$ return block == Blocks.MANGROVE_LEAVES;
        //#else
        return false;
        //#endif
    }

    /** §3: the grass-top block, short/tall grass and fern, reeds and lily pads use the grass function. */
    public static boolean isGrassTinted(final Block block) {
        return block == Blocks.GRASS_BLOCK || block == Blocks.GRASS || block == Blocks.FERN
            || block == Blocks.TALL_GRASS || block == Blocks.LARGE_FERN
            || block == Blocks.SUGAR_CANE || block == Blocks.LILY_PAD;
    }
}
