package cn.net.rms.confluxmap.mixin;

//#if MC<12109
import cn.net.rms.confluxmap.mc.input.KeybindAction;
import java.util.HashSet;
import java.util.Map;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.util.InputUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#endif
import net.minecraft.client.option.KeyBinding;
import org.spongepowered.asm.mixin.Mixin;

/** Until 1.21.9 the controls menu can list several actions per key, but gameplay can dispatch only one. */
@Mixin(KeyBinding.class)
public abstract class KeyBindingMixin {
    //#if MC<12109
    @Shadow @Final private static Map<String, KeyBinding> KEYS_BY_ID;
    @Shadow @Final private static Map<InputUtil.Key, KeyBinding> KEY_TO_BINDINGS;

    @Inject(method = "updateKeysByCode", at = @At("RETURN"))
    private static void confluxmap$keepGameplayBindings(final CallbackInfo ci) {
        final var mapOnly = new HashSet<KeyBinding>();
        final var displaced = new HashSet<InputUtil.Key>();
        for (final KeybindAction action : KeybindAction.values()) {
            if (!action.mapOnly()) continue;
            final var binding = KEYS_BY_ID.get(action.translationKey());
            if (binding == null || binding.isUnbound()) continue;
            mapOnly.add(binding);
            final var key = KeyBindingHelper.getBoundKeyOf(binding);
            if (KEY_TO_BINDINGS.remove(key, binding)) displaced.add(key);
        }
        if (displaced.isEmpty()) return;
        // Replay vanilla's registration order for the affected keys. The map matches its own bindings directly.
        for (final var binding : KEYS_BY_ID.values()) {
            if (mapOnly.contains(binding)) continue;
            final var key = KeyBindingHelper.getBoundKeyOf(binding);
            if (displaced.contains(key)) KEY_TO_BINDINGS.put(key, binding);
        }
    }
    //#endif
}
