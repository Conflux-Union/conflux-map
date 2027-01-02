package cn.net.rms.confluxmap.mc.snapshot;

import cn.net.rms.confluxmap.gametest.GameTestCompat;
import java.util.List;
//#if MC>=12105
//$$ import net.fabricmc.fabric.api.gametest.v1.GameTest;
//#else
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
//#endif
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
//#if MC<12105
import net.minecraft.test.GameTest;
//#endif
import net.minecraft.test.TestContext;

/** Minecraft-backed snapshot normalization checks that require a Fabric Loader runtime. */
//#if MC>=12105
//$$ public final class McChunkSnapshotFactoryGameTest {
//#else
public final class McChunkSnapshotFactoryGameTest implements FabricGameTest {
//#endif
    //#if MC>=12105
    //$$ @GameTest(maxTicks = 20)
    //#elseif MC>=12000
    //$$ @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 20)
    //#else
    @GameTest(structureName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 20)
    //#endif
    public void submergedVegetationCollapsesToWater(final TestContext context) {
        final List<BlockState> vegetation = List.of(
            Blocks.KELP.getDefaultState(),
            Blocks.KELP_PLANT.getDefaultState(),
            Blocks.SEAGRASS.getDefaultState(),
            Blocks.TALL_SEAGRASS.getDefaultState()
        );
        for (final BlockState state : vegetation) {
            final BlockState collapsed = McChunkSnapshotFactory.collapse(state);
            if (!collapsed.isOf(Blocks.WATER)) {
                GameTestCompat.fail(context,
                    "submerged vegetation did not collapse to water: " + state
                );
                return;
            }
            if (McChunkSnapshotFactory.isSeafloorCapturable(collapsed)) {
                GameTestCompat.fail(context,
                    "collapsed vegetation remained seafloor-capturable: " + state
                );
                return;
            }
        }
        context.complete();
    }

    //#if MC>=12105
    //$$ @GameTest(maxTicks = 20)
    //#elseif MC>=12000
    //$$ @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 20)
    //#else
    @GameTest(structureName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 20)
    //#endif
    public void bedrockThicknessMultiplierFormula(final TestContext context) {
        final float[] expected = {1.15f, 1.075f, 1.00f, 0.925f, 0.85f};
        for (int i = 1; i <= 5; i++) {
            final float multiplier = cn.net.rms.confluxmap.core.color.ShadingPipeline.bedrockThicknessMultiplier(i);
            if (Math.abs(multiplier - expected[i - 1]) > 1e-5f) {
                GameTestCompat.fail(context, "unexpected bedrock multiplier for layer " + i + ": " + multiplier);
                return;
            }
        }
        context.complete();
    }

    //#if MC>=12105
    //$$ @GameTest(maxTicks = 20)
    //#elseif MC>=12000
    //$$ @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 20)
    //#else
    @GameTest(structureName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 20)
    //#endif
    public void mangroveLeavesUseBiomeFoliageTint(final TestContext context) {
        //#if MC>=11900
        //$$ final BlockState leaves = Blocks.MANGROVE_LEAVES.getDefaultState();
        //$$ final cn.net.rms.confluxmap.core.predict.SyncedMaterialPalette.Tint tint =
        //$$     cn.net.rms.confluxmap.mc.color.BiomeTintClassification.syncedTint(leaves);
        //$$ if (tint != cn.net.rms.confluxmap.core.predict.SyncedMaterialPalette.Tint.FOLIAGE) {
        //$$     GameTestCompat.fail(context, "mangrove leaves must use the biome foliage tint, got " + tint);
        //$$     return;
        //$$ }
        //$$ if (!cn.net.rms.confluxmap.mc.color.BiomeTintClassification.isFoliageTinted(Blocks.MANGROVE_LEAVES)) {
        //$$     GameTestCompat.fail(context, "mangrove leaves must be classified as foliage-tinted");
        //$$     return;
        //$$ }
        //#endif
        context.complete();
    }
}
