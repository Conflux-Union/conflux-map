package cn.net.rms.confluxmap.relief.mixin;

import cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class ReliefFrameMixin {
    @Inject(method = "extract(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("HEAD"))
    private void confluxrelief$processGpuTiles(CallbackInfo ci) {
        GpuTileBaker.frame();
    }
}
