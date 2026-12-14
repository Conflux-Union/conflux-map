package cn.net.rms.confluxmap.mixin;

import cn.net.rms.confluxmap.server.ChunkTimingService;
import net.minecraft.entity.Entity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.chunk.WorldChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerWorld.class)
public abstract class ServerWorldTimingMixin {
    @Unique private int confluxmap$chunkDepth;
    @Unique private long confluxmap$chunkStart;
    @Unique private int confluxmap$entityDepth;
    @Unique private long confluxmap$entityStart;
    @Unique private int confluxmap$entityX;
    @Unique private int confluxmap$entityZ;

    @Inject(method = "tickChunk", at = @At("HEAD"))
    private void confluxmap$beginChunk(final WorldChunk chunk, final int speed, final CallbackInfo ci) {
        if (confluxmap$chunkDepth++ != 0) return;
        final var samples = ChunkTimingService.samples((ServerWorld) (Object) this);
        confluxmap$chunkStart = samples == null ? 0
            : samples.start(chunk.getPos().getStartX() >> 4, chunk.getPos().getStartZ() >> 4);
    }

    @Inject(method = "tickChunk", at = @At("RETURN"))
    private void confluxmap$endChunk(final WorldChunk chunk, final int speed, final CallbackInfo ci) {
        if (--confluxmap$chunkDepth > 0) return;
        confluxmap$chunkDepth = 0;
        final long start = confluxmap$chunkStart;
        confluxmap$chunkStart = 0;
        if (start == 0) return;
        final var samples = ChunkTimingService.samples((ServerWorld) (Object) this);
        if (samples != null) {
            samples.record(chunk.getPos().getStartX() >> 4, chunk.getPos().getStartZ() >> 4,
                System.nanoTime() - start);
        }
    }

    // Passenger ticks are already included in the root vehicle's call.
    //#if MC>=260100
    //$$ @Inject(method = "tickNonPassenger", at = @At("HEAD"))
    //#else
    @Inject(method = "tickEntity", at = @At("HEAD"))
    //#endif
    private void confluxmap$beginEntity(final Entity entity, final CallbackInfo ci) {
        if (confluxmap$entityDepth++ != 0) return;
        final var samples = ChunkTimingService.samples((ServerWorld) (Object) this);
        confluxmap$entityStart = 0;
        if (samples != null) {
            confluxmap$entityX = entity.getBlockPos().getX() >> 4;
            confluxmap$entityZ = entity.getBlockPos().getZ() >> 4;
            confluxmap$entityStart = samples.start(confluxmap$entityX, confluxmap$entityZ);
        }
    }

    //#if MC>=260100
    //$$ @Inject(method = "tickNonPassenger", at = @At("RETURN"))
    //#else
    @Inject(method = "tickEntity", at = @At("RETURN"))
    //#endif
    private void confluxmap$endEntity(final Entity entity, final CallbackInfo ci) {
        if (--confluxmap$entityDepth > 0) return;
        confluxmap$entityDepth = 0;
        final long start = confluxmap$entityStart;
        confluxmap$entityStart = 0;
        if (start == 0) return;
        final var samples = ChunkTimingService.samples((ServerWorld) (Object) this);
        if (samples != null) {
            samples.record(confluxmap$entityX, confluxmap$entityZ, System.nanoTime() - start);
        }
    }
}
