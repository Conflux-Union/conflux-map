package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.core.selection.ChunkSelectionMath;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import com.mojang.blaze3d.platform.InputConstants;
import java.io.IOException;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;

/** Real mouse press/drag/release on the ordinary-world fixture, with GUI transitions on. */
final class ReliefInteractionTest {
    private static void move(ClientGameTestContext ctx, int x, int y) {
        int scale = ctx.computeOnClient(mc -> mc.getWindow().getGuiScale());
        ctx.getInput().setCursorPos(x * scale, y * scale);
        ctx.waitTicks(2);
    }

    private static void click(ClientGameTestContext ctx, FullscreenMapScreen map, int x, int y) {
        move(ctx, x, y);
        ctx.runOnClient(mc -> {
            if (map.locationMenu.isOpen() && map.locationMenu.hoverContains(x, y))
                throw new AssertionError("Test must click outside the old menu");
        });
        ctx.getInput().holdMouse(MouseButtons.RIGHT);
        try {
            ctx.waitTicks(3);
            ctx.runOnClient(mc -> {
                if (map.locationMenu.isOpen()) throw new AssertionError("Location menu opened on press");
            });
        } finally {
            ctx.getInput().releaseMouse(MouseButtons.RIGHT);
        }
        ctx.waitFor(mc -> map.locationMenu.isOpen(), 60);
    }

    private static ReliefMap.Point point(FullscreenMapScreen map, int x, int y) {
        return map.showingRelief() ? map.reliefPoint(x, y)
            : new ReliefMap.Point((int)Math.floor(map.centerX + (x - map.width / 2.0) * map.scale),
                (int)Math.floor(map.centerZ + (y - map.height / 2.0) * map.scale));
    }

    private static void gestures(ClientGameTestContext ctx, FullscreenMapScreen map) {
        int ax = map.width / 4, ay = map.height / 3, bx = map.width - ax, by = map.height - ay;
        ctx.waitFor(mc -> point(map, ax, ay) != null && point(map, bx, by) != null, 600);
        click(ctx, map, bx, by);
        click(ctx, map, ax, ay);
        move(ctx, bx, by);
        var a = ctx.computeOnClient(mc -> point(map, bx, by));
        var b = ctx.computeOnClient(mc -> point(map, ax, ay));
        var expected = ChunkSelectionMath.betweenBlocks(a.x(), a.z(), b.x(), b.z());
        String kind = map.showingRelief() ? "relief" : "flat";
        ctx.getInput().holdMouse(MouseButtons.RIGHT);
        try {
            ctx.waitTicks(2);
            ctx.runOnClient(mc -> {
                if (map.locationMenu.isOpen()) throw new AssertionError("Right drag reopened the old menu");
            });
            move(ctx, ax, ay);
            ctx.waitFor(mc -> expected.equals(map.selectedRegion()) && !map.locationMenu.isOpen(), 80);
            ctx.waitTicks(8);
            checkBorder(ctx.takeScreenshot(kind + "-right-drag"), true);
        } finally {
            ctx.getInput().releaseMouse(MouseButtons.RIGHT);
        }
        ctx.waitTicks(2);
        ctx.runOnClient(mc -> {
            if (!expected.equals(map.selectedRegion()) || map.locationMenu.isOpen())
                throw new AssertionError("Expected " + expected + ", got " + map.selectedRegion());
            System.out.println("RIGHT_DRAG " + kind + " " + a + " to " + b + " " + expected);
        });
        checkBorder(ctx.takeScreenshot(kind + "-selected"), true);
        ctx.runOnClient(mc -> {
            var right = new MouseButtonInfo(MouseButtons.RIGHT, 0);
            // Coalesced press/release with no intermediate drag callback, in reverse order.
            map.mouseClicked(new MouseButtonEvent(ax, ay, right), false);
            map.mouseReleased(new MouseButtonEvent(bx, by, right));
            if (!expected.equals(map.selectedRegion()) || map.locationMenu.isOpen())
                throw new AssertionError("Fast drag opened a menu or selected the wrong chunks");
        });
    }

    // The coordinates can be correct while the asynchronous ground lookup still leaves the map blank.
    private static void checkBorder(Path screenshot, boolean expected) {
        try {
            var image = ImageIO.read(screenshot.toFile());
            int count = 0;
            for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) == FullscreenMapScreen.REGION_SELECT_BORDER) count++;
            }
            System.out.println("SELECTION_BORDER " + screenshot.getFileName() + " pixels=" + count);
            if ((count > 0) != expected) throw new AssertionError("Selection visibility in " + screenshot);
        } catch (IOException error) {
            throw new AssertionError("Could not read " + screenshot, error);
        }
    }

    static void caveDrag(ClientGameTestContext ctx, FullscreenMapScreen map, boolean known) {
        ctx.runOnClient(mc -> {
            var camera = map.reliefCamera();
            var button = new MouseButtonInfo(MouseButtons.RIGHT, 0);
            var start = new MouseButtonEvent(camera.screenX(-9.5), camera.screenY(-3.5, 71), button);
            var end = new MouseButtonEvent(camera.screenX(10.5), camera.screenY(3.5, 71), button);
            map.mouseClicked(start, false);
            map.mouseDragged(end, end.x() - start.x(), end.y() - start.y());
            map.mouseReleased(end);
            var expected = known ? ChunkSelectionMath.betweenBlocks(-10, -4, 10, 3) : null;
            if (!java.util.Objects.equals(expected, map.selectedRegion()) || map.locationMenu.isOpen())
                throw new AssertionError("Cave selection, expected " + expected + " got " + map.selectedRegion());
        });
        ctx.waitTicks(10);
        checkBorder(ctx.takeScreenshot(known ? "cave-selection" : "fog-no-selection"), known);
    }

    private static FullscreenMapScreen reopen(ClientGameTestContext ctx, FullscreenMapScreen map, double scale, boolean relief) {
        ctx.runOnClient(mc -> {
            map.jumpToCoordinates(1000, -2000);
            map.onClose();
        });
        ctx.waitFor(mc -> mc.gui.screen() == null);
        ctx.setScreen(() -> new FullscreenMapScreen(null));
        var fresh = ctx.computeOnClient(mc -> (FullscreenMapScreen)mc.gui.screen());
        ctx.runOnClient(mc -> {
            var player = fresh.gameBridge.viewpoint().orElseThrow();
            if (fresh.showingRelief() != relief || fresh.scale != scale || fresh.centerX != player.x() || fresh.centerZ != player.z()
                || fresh.toolPanel.openGroup() != null || fresh.selectedRegion() != null || fresh.locationMenu.isOpen())
                throw new AssertionError("Reopened with relief=" + fresh.showingRelief() + ", scale=" + fresh.scale);
        });
        ctx.waitTicks(10);
        return fresh;
    }

    static void verify(ClientGameTestContext ctx, FullscreenMapScreen map) {
        ctx.getInput().pressKey(InputConstants.KEY_ESCAPE);
        ctx.waitFor(mc -> map.toolPanel.openGroup() == null && map.toolPanel.retiring() == null);
        ctx.getInput().pressKey(InputConstants.KEY_V);
        ctx.waitFor(mc -> !map.showingRelief());
        ctx.runOnClient(mc -> map.setScaleForTest(1.5));
        gestures(ctx, map);
        ctx.getInput().pressKey(InputConstants.KEY_V);
        ctx.waitFor(mc -> map.showingRelief());
        ctx.runOnClient(mc -> map.setScaleForTest(.5));
        ctx.waitTicks(4);
        gestures(ctx, map);
        var restored = reopen(ctx, map, .5, true);
        ctx.getInput().pressKey(InputConstants.KEY_V);
        ctx.waitFor(mc -> !restored.showingRelief() && restored.scale == 1.5);
        ctx.clickScreenButton("confluxmap.map.tools.view");
        ctx.waitFor(mc -> !restored.toolPanel.revealAnimating());
        ctx.clickScreenButton("confluxmap.map.display_mode.biome");
        ctx.waitFor(mc -> restored.biomeMode());
        var flat = reopen(ctx, restored, 1.5, false);
        ctx.waitFor(mc -> flat.biomeMode());
        checkBorder(ctx.takeScreenshot("reopened-biome"), false);
        System.out.println("VIEW_REOPEN relief=0.5 biome=1.5 player-centred, no panel or selection");
    }
}
