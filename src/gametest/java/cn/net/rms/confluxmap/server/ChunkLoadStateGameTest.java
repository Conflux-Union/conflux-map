package cn.net.rms.confluxmap.server;

import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.Dimensions;
import cn.net.rms.confluxmap.core.net.ChunkLoadBand;
import cn.net.rms.confluxmap.core.net.LoadStateSubscribeC2S;
import cn.net.rms.confluxmap.core.net.TimingSnapshotS2C;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import cn.net.rms.confluxmap.gametest.GameTestCompat;
//#if MC>=12105
//$$ import net.fabricmc.fabric.api.gametest.v1.GameTest;
//#else
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
//#endif
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
//#if MC<12105
import net.minecraft.test.GameTest;
//#endif
import net.minecraft.test.TestContext;

/** Proves the companion reads the real server holder created by a forced-chunk ticket. */
//#if MC>=12105
//$$ public final class ChunkLoadStateGameTest {
//#else
public final class ChunkLoadStateGameTest implements FabricGameTest {
//#endif
    //#if MC>=12105
    //$$ @GameTest(maxTicks = 100)
    //#elseif MC>=12000
    //$$ @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 100)
    //#else
    @GameTest(structureName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 100)
    //#endif
    public void forcedChunkExposesItsEffectiveTicketLevel(final TestContext context) {
        final ServerWorld world = context.getWorld();
        final BlockPos origin = context.getAbsolutePos(new BlockPos(0, 0, 0));
        final ChunkPos forced = new ChunkPos((origin.getX() >> 4) + 64, (origin.getZ() >> 4) + 64);
        world.getChunkManager().setChunkForced(forced, true);
        context.runAtTick(20, () -> {
            try {
                final ChunkLoadStateAccess.State state = ChunkLoadStateAccess.read(world, forced).orElse(null);
                if (state == null) {
                    GameTestCompat.fail(context, "forced chunk did not expose a visible ChunkHolder");
                    return;
                }
                if (state.level() != 31 || state.band() != ChunkLoadBand.ENTITY_TICKING) {
                    GameTestCompat.fail(
                        context,
                        "forced chunk level was " + state.level() + " / " + state.band() + ", expected 31 / ENTITY_TICKING"
                    );
                    return;
                }
                context.complete();
            } finally {
                world.getChunkManager().setChunkForced(forced, false);
            }
        });
    }

    //#if MC>=12105
    //$$ @GameTest(maxTicks = 100)
    //#elseif MC>=12000
    //$$ @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 100)
    //#else
    @GameTest(structureName = FabricGameTest.EMPTY_STRUCTURE, tickLimit = 100)
    //#endif
    public void timingSubscriptionSamplesAndStops(final TestContext context) {
        final ServerWorld world = context.getWorld();
        final BlockPos origin = context.getAbsolutePos(new BlockPos(1, 1, 1));
        final int x = origin.getX() >> 4;
        final int z = origin.getZ() >> 4;
        final UUID viewer = UUID.randomUUID();
        final ChunkTimingService timings = ConfluxMapMod.companion().chunkTimings();
        final var result = new AtomicReference<TimingSnapshotS2C>();
        final var request = new LoadStateSubscribeC2S(7, Dimensions.indexOf(world.getServer(), world),
            true, x, z, x, z);
        world.setBlockState(origin, Blocks.HOPPER.getDefaultState(), Block.NOTIFY_ALL);
        timings.subscribe(world.getServer(), viewer, request, () -> true, result::set);
        context.runAtTick(25, () -> {
            timings.remove(viewer);
            if (ChunkTimingService.samples(world) != null) {
                GameTestCompat.fail(context, "timing sampler remained active after unsubscribe");
                return;
            }
            if (result.get() == null || result.get().entries().size() != 1
                || result.get().entries().get(0).nanosPerTick() <= 0) {
                GameTestCompat.fail(context, "missing live chunk timings: " + result.get());
                return;
            }
            context.complete();
        });
    }
}
