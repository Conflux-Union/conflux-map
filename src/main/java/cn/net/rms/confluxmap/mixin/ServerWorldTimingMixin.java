package cn.net.rms.confluxmap.mixin;

import cn.net.rms.confluxmap.server.ChunkTimingService;
import net.minecraft.entity.Entity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.chunk.WorldChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerWorld.class)
public abstract class ServerWorldTimingMixin {
    @Inject(method = "tickChunk", at = @At("HEAD"))
    private void confluxmap$beginChunk(final WorldChunk chunk, final int speed, final CallbackInfo ci) {
        final var samples = ChunkTimingService.samples((ServerWorld) (Object) this);
        if (samples != null) {
            samples.beginChunk(chunk.getPos().getStartX() >> 4, chunk.getPos().getStartZ() >> 4);
        }
    }

    @Inject(method = "tickChunk", at = @At("RETURN"))
    private void confluxmap$endChunk(final WorldChunk chunk, final int speed, final CallbackInfo ci) {
        final var samples = ChunkTimingService.samples((ServerWorld) (Object) this);
        if (samples != null) {
            samples.endChunk(chunk.getPos().getStartX() >> 4, chunk.getPos().getStartZ() >> 4);
        }
    }

    // Passenger ticks are already included in the root vehicle's call.
    //#if MC>=260100
    //$$ @Inject(method = "tickNonPassenger", at = @At("HEAD"))
    //#else
    @Inject(method = "tickEntity", at = @At("HEAD"))
    //#endif
    private void confluxmap$beginEntity(final Entity entity, final CallbackInfo ci) {
        final var samples = ChunkTimingService.samples((ServerWorld) (Object) this);
        if (samples != null) {
            samples.beginEntity(entity.getBlockPos().getX() >> 4, entity.getBlockPos().getZ() >> 4);
        }
    }

    //#if MC>=260100
    //$$ @Inject(method = "tickNonPassenger", at = @At("RETURN"))
    //#else
    @Inject(method = "tickEntity", at = @At("RETURN"))
    //#endif
    private void confluxmap$endEntity(final Entity entity, final CallbackInfo ci) {
        final var samples = ChunkTimingService.samples((ServerWorld) (Object) this);
        if (samples != null) {
            samples.endEntity();
        }
    }
}
