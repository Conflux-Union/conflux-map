package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.mc.input.KeybindAction;
import cn.net.rms.confluxmap.mc.input.MapHotkeys;
import com.mojang.blaze3d.platform.InputConstants;
import java.util.ArrayList;
import java.util.List;

/** Capture a chord until its first key is released. Do not feed it to the search box. */
final class HotkeyCapture {
    private final ConfigScreen screen;
    private final List<Integer> held = new ArrayList<>();
    private KeybindAction action;

    HotkeyCapture(ConfigScreen screen) { this.screen = screen; }

    boolean active() { return action != null; }

    void start(KeybindAction next) {
        action = next;
        held.clear();
        screen.setFocused(null);
        screen.rebuild();
    }

    String label(KeybindAction entry) {
        return action == entry ? Texts.translatable("confluxmap.hotkey.listening").getString()
            : ConfluxMapClient.get().keybinds().mapHotkeys().label(entry);
    }

    boolean key(int key) {
        if (key == InputConstants.KEY_ESCAPE) return finish(false);
        if (key == InputConstants.KEY_BACKSPACE || key == InputConstants.KEY_DELETE) {
            held.clear();
            return finish(true);
        }
        if (key >= 0 && !held.contains(key)) held.add(key);
        return true;
    }

    boolean mouse(int button) {
        if (button == MouseButtons.LEFT || button == MouseButtons.RIGHT) return finish(false);
        held.add(MapHotkeys.mouseCode(button));
        return finish(true);
    }

    boolean release(int key) {
        return !held.contains(key) || finish(true);
    }

    private boolean finish(boolean apply) {
        if (apply) ConfluxMapClient.get().keybinds().mapHotkeys().capture(action, held);
        held.clear();
        action = null;
        screen.rebuild();
        return true;
    }
}
