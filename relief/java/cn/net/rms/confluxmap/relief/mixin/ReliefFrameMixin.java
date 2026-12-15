package cn.net.rms.confluxmap.relief.mixin;

import cn.net.rms.confluxmap.relief.render.gpu.GpuTileBaker;
//#if MC>=260102
import net.minecraft.client.renderer.GameRenderer;
//#endif
//#if MC<=12111
//$$ import net.minecraft.client.render.GameRenderer;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class ReliefFrameMixin {
    //#if MC>=260102
    @Inject(method = "extract(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("HEAD"))
    //#endif
    //#if MC>=12101 && MC<=12111
    //$$ @Inject(method = "render(Lnet/minecraft/client/render/RenderTickCounter;Z)V", at = @At("HEAD"))
    //#endif
    //#if MC<=12006
    //$$ @Inject(method = "render(FJZ)V", at = @At("HEAD"))
    //#endif
    private void confluxrelief$processGpuTiles(CallbackInfo ci) {
        GpuTileBaker.frame();
    }
}
