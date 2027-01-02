package cn.net.rms.confluxmap.mc.color;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
//#if MC>=260100
//$$ import net.minecraft.client.color.block.BlockTintSource;
//#endif
import net.minecraft.client.color.world.BiomeColors;
import net.minecraft.client.color.world.FoliageColors;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import cn.net.rms.confluxmap.core.predict.SyncedMaterialPalette;

/**
 * Live per-position biome tint resolution, per surface-color-sampling.md §3's
 * "live" path (single-point sample; the game's own biome-blend client setting
 * provides whatever smoothing is visible, not this pipeline). Only the "live"
 * path is implemented in this slice - the cached/world-map pass's 3x3 average
 * belongs to the persisted-map slice.
 *
 * <p>Redstone wire is deliberately not routed through here (§6): its color is
 * baked directly into the base color by the sprite sampler.
 */
public final class BiomeTintResolver {
    /** §3: fixed reference colors, not biome-sampled at all (matches the base game's own special-casing). */
    //#if MC>=12104
    //$$ private static final int SPRUCE_LEAVES_ARGB = 0xFF000000 | FoliageColors.SPRUCE;
    //$$ private static final int BIRCH_LEAVES_ARGB = 0xFF000000 | FoliageColors.BIRCH;
    //#else
    private static final int SPRUCE_LEAVES_ARGB = 0xFF000000 | FoliageColors.getSpruceColor();
    private static final int BIRCH_LEAVES_ARGB = 0xFF000000 | FoliageColors.getBirchColor();
    //#endif
    private static final int NO_TINT = 0xFFFFFFFF;

    private final MinecraftClient client;

    public BiomeTintResolver(final MinecraftClient client) {
        this.client = client;
    }

    /** The tint color (opaque ARGB, white = no tint) for {@code state} at {@code pos}. */
    public int resolve(final BlockState state, final ClientWorld world, final BlockPos pos) {
        final Block block = state.getBlock();
        if (block == Blocks.SPRUCE_LEAVES) {
            return SPRUCE_LEAVES_ARGB;
        }
        if (block == Blocks.BIRCH_LEAVES) {
            return BIRCH_LEAVES_ARGB;
        }
        if (BiomeTintClassification.isWater(state)) {
            return 0xFF000000 | BiomeColors.getWaterColor(world, pos);
        }
        if (BiomeTintClassification.isFoliageTinted(block)) {
            return 0xFF000000 | BiomeColors.getFoliageColor(world, pos);
        }
        if (BiomeTintClassification.isGrassTinted(block)) {
            return 0xFF000000 | BiomeColors.getGrassColor(world, pos);
        }
        // §3/§6: anything outside the fixed set (including modded blocks) still gets probed
        // through the game's own tint provider registry; unregistered blocks report NO_COLOR.
        //#if MC>=260100
        //$$ // 26.1 split BlockColors.getColor into a per-tint-index source object, and a block with
        //$$ // no registered provider has no source at all rather than a blank one - the lookup
        //$$ // returns null. Vanilla's own ClientLevel probe answers -1 there, which is the same
        //$$ // NO_COLOR sentinel getColor used to return, so the check below still covers it.
        //$$ final BlockTintSource tintSource = client.getBlockColors().getTintSource(state, 0);
        //$$ final int color = tintSource == null ? -1 : tintSource.colorInWorld(state, world, pos);
        //#else
        final int color = client.getBlockColors().getColor(state, world, pos, 0);
        //#endif
        return color == -1 ? NO_TINT : (0xFF000000 | color);
    }

    /** Tint category retained when a synchronized material is sampled away from its source chunk. */
    public SyncedMaterialPalette.Tint syncedTint(final BlockState state) {
        return BiomeTintClassification.syncedTint(state);
    }

    public int fixedSyncedTint(final BlockState state) {
        if (state.getBlock() == Blocks.SPRUCE_LEAVES) {
            return SPRUCE_LEAVES_ARGB;
        }
        if (state.getBlock() == Blocks.BIRCH_LEAVES) {
            return BIRCH_LEAVES_ARGB;
        }
        return NO_TINT;
    }
}
