package cn.net.rms.confluxmap.mixin;

import cn.net.rms.confluxmap.server.ChunkTimingService;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

//#if MC>=260100
//$$ @Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$BoundTickingBlockEntity")
//#else
@Mixin(targets = "net.minecraft.world.chunk.WorldChunk$DirectBlockEntityTickInvoker")
//#endif
public abstract class BlockEntityTimingMixin {
    @Shadow @Final private BlockEntity blockEntity;
    @Unique private long confluxmap$start;
    @Unique private boolean confluxmap$timing;

    @Inject(method = "tick", at = @At("HEAD"))
    private void confluxmap$beginTick(final CallbackInfo ci) {
        confluxmap$timing = false;
        if (blockEntity.isRemoved() || !blockEntity.hasWorld()) return;
        if (blockEntity.getWorld() instanceof final ServerWorld world) {
            final var samples = ChunkTimingService.samples(world);
            if (samples != null && samples.isSubscribed(blockEntity.getPos().getX() >> 4, blockEntity.getPos().getZ() >> 4)) {
                confluxmap$start = System.nanoTime();
                confluxmap$timing = true;
            }
        }
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void confluxmap$endTick(final CallbackInfo ci) {
        if (!confluxmap$timing) return;
        final long elapsed = System.nanoTime() - confluxmap$start;
        confluxmap$timing = false;
        if (blockEntity.getWorld() instanceof final ServerWorld world) {
            final var samples = ChunkTimingService.samples(world);
            if (samples != null) {
                samples.record(blockEntity.getPos().getX() >> 4, blockEntity.getPos().getZ() >> 4, elapsed);
            }
        }
    }
}
