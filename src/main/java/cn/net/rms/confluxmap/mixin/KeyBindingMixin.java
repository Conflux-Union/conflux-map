package cn.net.rms.confluxmap.mixin;

import cn.net.rms.confluxmap.mc.input.Keybinds;
//#if MC>=260100
//$$ import com.mojang.blaze3d.platform.InputConstants;
//$$ import net.minecraft.client.KeyMapping;
//#else
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Observes actual user keybinding setter calls (including Esc unbind and Reset) per binding. */
//#if MC>=260100
//$$ @Mixin(KeyMapping.class)
//#else
@Mixin(KeyBinding.class)
//#endif
public abstract class KeyBindingMixin {
    //#if MC>=260100
    //$$ @Inject(method = "setKey", at = @At("TAIL"))
    //$$ private void confluxmap$onKeyChanged(final InputConstants.Key key, final CallbackInfo ci) {
    //$$     Keybinds.onMapDimensionBindingChanged((Object) (Object) this);
    //$$ }
    //#else
    @Inject(method = "setBoundKey", at = @At("TAIL"))
    private void confluxmap$onKeyChanged(final InputUtil.Key key, final CallbackInfo ci) {
        Keybinds.onMapDimensionBindingChanged((Object) this);
    }
    //#endif
}
