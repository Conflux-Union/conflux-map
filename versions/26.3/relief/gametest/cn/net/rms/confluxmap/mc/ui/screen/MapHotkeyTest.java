package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.model.DimensionId;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.components.AbstractWidget;

final class MapHotkeyTest {
    // Exercise the actual input pipeline. Installing a screen directly cannot detect a single M
    // reaching both MaLiLib's callback and the screen that the callback just opened.
    static void openFromGameplay(ClientGameTestContext ctx) {
        var input = ctx.getInput();
        var config = ConfluxMapClient.get().config();
        ctx.waitFor(mc -> mc.gui.screen() == null && mc.gui.overlay() == null, 100);
        ctx.runOnClient(mc -> config.uiTransitionsEnabled = true);
        try {
            input.holdKey(InputConstants.KEY_M);
            try {
                ctx.waitFor(mc -> mc.gui.screen() instanceof FullscreenMapScreen, 80);
                ctx.waitTicks(20);
                ctx.runOnClient(mc -> {
                    if (!(mc.gui.screen() instanceof FullscreenMapScreen))
                        throw new AssertionError("Opening M closed the map again");
                });
            } finally {
                input.releaseKey(InputConstants.KEY_M);
            }
            ctx.waitTicks(5);
            input.pressKey(InputConstants.KEY_M);
            ctx.waitFor(mc -> mc.gui.screen() == null, 100);
        } finally {
            ctx.runOnClient(mc -> config.uiTransitionsEnabled = false);
        }
        input.pressKey(InputConstants.KEY_M);
        ctx.waitFor(mc -> mc.gui.screen() instanceof FullscreenMapScreen, 80);
        System.out.println("MAP_TOGGLE M opens once, release and press again closes, M reopens");
    }

    static void verify(ClientGameTestContext ctx, FullscreenMapScreen map) {
        var input = ctx.getInput();
        var app = ConfluxMapClient.get();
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
            ctx.runOnClient(mc -> screen.setFocused(null));
            input.pressKey(InputConstants.KEY_Q);
            input.pressKey(InputConstants.KEY_H);
            input.pressKey(InputConstants.KEY_M);
            ctx.waitTicks(5);
            ctx.runOnClient(mc -> {
                if (mc.gui.screen() != screen || map.rotation.enabled() || app.config().minimapEnabled != enabled)
                    throw new AssertionError("Map bindings leaked into settings");
            });
            input.pressKey(InputConstants.KEY_ESCAPE);
            ctx.waitFor(mc -> mc.gui.screen() == map, 100);
            System.out.println("MAP_HOTKEYS Q/E/R/U/H, settings isolation, reset and undo");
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
