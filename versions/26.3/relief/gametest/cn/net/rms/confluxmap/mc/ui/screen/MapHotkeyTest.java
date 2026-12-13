package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.mc.input.KeybindAction;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.components.AbstractWidget;

final class MapHotkeyTest {
    static void verify(ClientGameTestContext ctx, FullscreenMapScreen map) {
        var input = ctx.getInput();
        var app = ConfluxMapClient.get();
        var bindings = app.keybinds().mapHotkeys();
        boolean enabled = app.config().minimapEnabled;
        try {
            input.pressKey(InputConstants.KEY_Q);
            ctx.waitFor(mc -> map.rotation.degrees() == 270, 60);
            input.pressKey(InputConstants.KEY_E);
            ctx.waitFor(mc -> map.rotation.degrees() == 0, 60);
            ctx.clickScreenButton("confluxmap.map.relief.rotate");
            ctx.waitFor(mc -> !map.rotation.enabled(), 60);
            for (var dim : new DimensionId[]{DimensionId.NETHER, DimensionId.END, DimensionId.OVERWORLD}) {
                input.pressKey(InputConstants.KEY_R);
                ctx.waitFor(mc -> map.viewSession().dimension().equals(dim), 80);
            }
            input.pressKey(InputConstants.KEY_H);
            ctx.waitFor(mc -> app.config().minimapEnabled != enabled, 50);
            input.pressKey(InputConstants.KEY_H);
            ctx.waitFor(mc -> app.config().minimapEnabled == enabled, 50);
            input.pressKey(InputConstants.KEY_U);
            ctx.waitFor(mc -> mc.gui.screen() instanceof WaypointListScreen, 80);
            ctx.waitTicks(10);
            input.pressKey(InputConstants.KEY_ESCAPE);
            ctx.waitFor(mc -> mc.gui.screen() == map, 100);
            ctx.waitTicks(10);
            input.pressKey(InputConstants.KEY_COMMA);
            ctx.waitFor(mc -> mc.gui.screen() instanceof ConfigScreen, 80);
            var screen = ctx.computeOnClient(mc -> (ConfigScreen)mc.gui.screen());
            ctx.waitTicks(15);
            int border = app.config().regionBorderColor;
            try {
                int test = 0xff123456;
                ctx.runOnClient(mc -> app.config().regionBorderColor = test);
                hover(ctx, screen, "confluxmap.config.map.selection_border");
                ctx.takeScreenshot("setting-default");
                input.pressMouse(MouseButtons.RIGHT);
                ctx.waitTicks(4);
                ctx.runOnClient(mc -> {
                    if (app.config().regionBorderColor != 0xff66ccff)
                        throw new AssertionError("Color reset " + Integer.toHexString(app.config().regionBorderColor)
                            + " screen=" + mc.gui.screen() + " focused=" + screen.getFocused());
                });
                input.pressMouse(MouseButtons.RIGHT);
                ctx.waitFor(mc -> app.config().regionBorderColor == test, 50);
            } finally {
                ctx.runOnClient(mc -> app.config().regionBorderColor = border);
            }
            ctx.clickScreenButton("confluxmap.screen.config.category.hotkeys");
            ctx.waitFor(mc -> screen.category == ConfigScreen.Category.HOTKEYS, 100);
            ctx.waitTicks(18);
            ctx.takeScreenshot("map-hotkeys");
            // Rebind a gameplay action, then reset and undo with actual mouse events.
            var action = KeybindAction.TOGGLE_MINIMAP;
            String old = ctx.computeOnClient(mc -> bindings.value(action));
            try {
                hover(ctx, screen, action.translationKey());
                ctx.takeScreenshot("map-hotkeys-default");
                input.pressMouse(MouseButtons.LEFT);
                ctx.waitFor(mc -> screen.capture.active(), 40);
                input.pressKey(InputConstants.KEY_K);
                ctx.waitFor(mc -> !screen.capture.active() && !old.equals(bindings.value(action)), 60);
                var assigned = ctx.computeOnClient(mc -> bindings.value(action));
                ctx.runOnClient(mc -> {
                    var key = new net.minecraft.client.input.KeyEvent(InputConstants.KEY_K, 0, 0);
                    if (assigned.isBlank() || bindings.keyboard(key) != action)
                        throw new AssertionError("K did not round-trip through the active backend: " + assigned);
                    System.out.println("SETTING_ASSIGNED value=" + assigned + " label=" + bindings.label(action)
                        + " match=" + bindings.keyboard(key) + " enabled=" + app.config().minimapEnabled);
                });
                input.pressMouse(MouseButtons.RIGHT);
                ctx.waitFor(mc -> bindings.defaults(action).equals(bindings.value(action)), 60);
                ctx.waitTicks(6);
                ctx.takeScreenshot("map-hotkeys-undo");
                input.pressMouse(MouseButtons.RIGHT);
                ctx.waitFor(mc -> assigned.equals(bindings.value(action)), 60);
                input.pressKey(InputConstants.KEY_ESCAPE);
                ctx.waitFor(mc -> mc.gui.screen() == map, 100);
                ctx.waitTicks(10);
                ctx.runOnClient(mc -> {
                    var key = new net.minecraft.client.input.KeyEvent(InputConstants.KEY_K, 0, 0);
                    if (bindings.keyboard(key) != action || !assigned.equals(bindings.value(action)))
                        throw new AssertionError("K assignment " + assigned + " resolved as " + bindings.keyboard(key)
                            + " stored " + bindings.value(action));
                    if (app.config().minimapEnabled != enabled) throw new AssertionError("Key fired while recording");
                });
                input.pressKey(InputConstants.KEY_K);
                ctx.waitFor(mc -> app.config().minimapEnabled != enabled, 60);
                if (bindings.multi()) {
                    int shift = InputConstants.KEY_LSHIFT;
                    ctx.runOnClient(mc -> {
                        bindings.capture(action, java.util.List.of(shift, InputConstants.KEY_K));
                        var key = new net.minecraft.client.input.KeyEvent(InputConstants.KEY_K, 0, 0);
                        if (bindings.keyboard(key, java.util.Set.of(shift)) != action)
                            throw new AssertionError("Wrong chord stored " + bindings.value(action));
                    });
                    input.pressKey(InputConstants.KEY_K);
                    ctx.waitTicks(2);
                    if (app.config().minimapEnabled == enabled) throw new AssertionError("Chord fired without Shift");
                    input.holdKey(shift);
                    try {
                        input.pressKey(InputConstants.KEY_K);
                    } finally {
                        input.releaseKey(shift);
                    }
                    ctx.waitFor(mc -> app.config().minimapEnabled == enabled, 60);
                    input.pressKey(InputConstants.KEY_K);
                    ctx.waitTicks(2);
                    if (app.config().minimapEnabled != enabled) throw new AssertionError("Shift stuck after release");
                    System.out.println("MAP_CHORD Shift+K only");
                }
            } finally {
                ctx.runOnClient(mc -> bindings.bind(action, old));
            }
            System.out.println("MAP_HOTKEYS Q/E/R/U/H, settings, rebind, reset and undo; MaliLib=" + bindings.multi());
        } finally {
            ctx.runOnClient(mc -> {
                app.config().minimapEnabled = enabled;
                app.configIo().save(app.config());
            });
        }
    }
    private static void hover(ClientGameTestContext ctx, ConfigScreen screen, String key) {
        var pos = ctx.computeOnClient(mc -> {
            var prefix = Texts.translatable(key).getString();
            for (int step = 0; step < 8; step++) {
                for (var child : screen.children()) if (child instanceof AbstractWidget w && w.active
                    && w.getMessage().getString().startsWith(prefix)) {
                    int scale = mc.getWindow().getGuiScale();
                    return new int[]{(w.getX() + 10) * scale, (w.getY() + 8) * scale};
                }
                screen.mouseScrolled(screen.rowX() + 2, screen.rowsTop() + 2, 0, -1);
            }
            throw new AssertionError("Missing setting " + prefix);
        });
        System.out.println("SETTING_HOVER " + key + " at " + pos[0] + "," + pos[1]);
        ctx.getInput().setCursorPos(pos[0],pos[1]);
        ctx.waitTicks(8);
    }
}
