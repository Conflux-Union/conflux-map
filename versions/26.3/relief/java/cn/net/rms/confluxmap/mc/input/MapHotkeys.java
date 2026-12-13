package cn.net.rms.confluxmap.mc.input;

import cn.net.rms.confluxmap.core.config.ConfigIo;
import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import com.mojang.blaze3d.platform.InputConstants;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;

/** One live binding per action. Only the map-only vanilla bindings belong in CM's config. */
public final class MapHotkeys {
    // KeybindMulti encodes a mouse button as its native button ID minus this offset.
    private static final int MOUSE_OFFSET = 100;

    public static int mouseCode(int button) { return button - MOUSE_OFFSET; }

    private final ConfluxConfig config;
    private final ConfigIo io;
    private final Map<KeybindAction, KeyMapping> vanilla;
    private final MaliLibKeybindBackend mali;

    MapHotkeys(ConfluxConfig config, ConfigIo io, Map<KeybindAction, KeyMapping> vanilla,
               MaliLibKeybindBackend mali) {
        this.config = config;
        this.io = io;
        this.vanilla = vanilla;
        this.mali = mali;
    }

    public boolean multi() { return mali != null; }

    public String defaults(KeybindAction action) {
        if (multi()) return action.maliLibDefaultKeys();
        return action.mapOnly() ? InputConstants.Type.KEYBOARD.getOrCreate(action.vanillaDefaultKey()).getName()
            : vanilla.get(action).getDefaultKey().getName();
    }

    public String value(KeybindAction action) {
        if (multi()) return mali.binding(action).getStringValue();
        return action.mapOnly() ? config.mapHotkeys.getOrDefault(action.configName(), defaults(action))
            : vanilla.get(action).saveString();
    }

    public String label(KeybindAction action) {
        if (multi()) return mali.binding(action).getKeysDisplayString();
        return action.mapOnly() ? key(value(action)).getDisplayName().getString()
            : vanilla.get(action).getTranslatedKeyMessage().getString();
    }

    public String defaultLabel(KeybindAction action) {
        return multi() ? defaults(action) : key(defaults(action)).getDisplayName().getString();
    }

    private static InputConstants.Key key(String name) {
        // An unknown key in a config from another keyboard must not invalidate the entire screen.
        try {
            return InputConstants.getKey(name);
        } catch (IllegalArgumentException invalid) {
            return InputConstants.UNKNOWN;
        }
    }

    public void bind(KeybindAction action, String value) {
        if (multi()) {
            mali.rebind(action, value);
        } else if (action.mapOnly()) {
            if (defaults(action).equals(value)) config.mapHotkeys.remove(action.configName());
            else config.mapHotkeys.put(action.configName(), value);
            io.save(config);
        } else {
            vanilla.get(action).setKey(key(value));
            KeyMapping.resetMapping();
            Minecraft.getInstance().options.save();
        }
    }

    public void capture(KeybindAction action, List<Integer> codes) {
        if (multi()) {
            bind(action, mali.storage(codes));
        } else if (codes.isEmpty()) {
            bind(action, InputConstants.UNKNOWN.getName());
        } else {
            int code = codes.getLast();
            var input = code < 0 ? InputConstants.Type.MOUSE.getOrCreate(code + MOUSE_OFFSET)
                : InputConstants.Type.KEYBOARD.getOrCreate(code);
            bind(action, input.getName());
        }
    }

    public KeybindAction keyboard(KeyEvent event) {
        return keyboard(event, Set.of());
    }

    public KeybindAction keyboard(KeyEvent event, Set<Integer> held) {
        return match(InputConstants.getKey(event), event.key(), held);
    }

    public KeybindAction mouse(int button, Set<Integer> held) {
        return match(InputConstants.Type.MOUSE.getOrCreate(button), mouseCode(button), held);
    }

    private KeybindAction match(InputConstants.Key input, int code, Set<Integer> held) {
        if (input == InputConstants.UNKNOWN) return null;
        if (multi()) return mali.mapMatch(code, held);
        for (var action : KeybindAction.values()) {
            if (action.mapOnly() ? input.getName().equals(value(action)) : vanilla.get(action).matches(input))
                return action;
        }
        return null;
    }
}
