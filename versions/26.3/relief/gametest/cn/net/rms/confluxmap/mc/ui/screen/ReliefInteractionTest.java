package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.ConfluxMapClient;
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

    static void voidAndRadar(ClientGameTestContext ctx) {
        var mod = ConfluxMapClient.get();
        ctx.runOnClient(mc -> {
            mod.config().radarEnabled = true;
            mod.config().radarShowPassive = true;
        });
        ctx.setScreen(() -> new FullscreenMapScreen(null));
        var map = ctx.computeOnClient(mc -> (FullscreenMapScreen)mc.gui.screen());
        ctx.runOnClient(mc -> map.setScaleForTest(.25));
        ctx.waitFor(mc -> map.showingRelief() && mod.radarScanner().snapshot().stream()
            .anyMatch(e -> Math.abs(e.x() - 532.5) < 1), 400);
        ctx.waitTicks(8);
        var camera = ctx.computeOnClient(mc -> map.reliefCamera());
        var icons = ctx.takeScreenshot("end-radar");
        ctx.runOnClient(mc -> mod.config().radarEnabled = false);
        ctx.waitFor(mc -> mod.radarScanner().snapshot().isEmpty(), 100);
        ctx.waitTicks(4);
        var hidden = ctx.takeScreenshot("end-radar-off");
        try {
            var a = ImageIO.read(icons.toFile());
            var b = ImageIO.read(hidden.toFile());
            int scale = a.getWidth() / map.width;
            int x = (int)(camera.screenX(532.5) * scale), y = (int)(camera.screenY(10.5,98) * scale);
            int changed = 0;
            for (int j = y - 5 * scale; j < y + 5 * scale; j++)
                for (int i = x - 5 * scale; i < x + 5 * scale; i++)
                    if (a.getRGB(i,j) != b.getRGB(i,j)) changed++;
            if (changed == 0) throw new AssertionError("Missing projected entity icon");
            System.out.println("END_RADAR changed_pixels=" + changed);
        } catch (IOException error) {
            throw new AssertionError(error);
        }
        ctx.runOnClient(mc -> mod.config().radarEnabled = true);
        int ax = map.width / 3, ay = map.height / 3;
        int bx = map.width - ax, by = map.height - ay;
        var start = ctx.computeOnClient(mc -> map.reliefPoint(ax,ay));
        var end = ctx.computeOnClient(mc -> map.reliefPoint(bx,by));
        int tx = (int)Math.floor(camera.worldX(ax));
        int tz = (int)Math.floor(camera.worldZ(ay, camera.referenceY()));
        if (start == null || end == null || start.hasFaceY() || end.hasFaceY() || start.x()!=tx || start.z()!=tz)
            throw new AssertionError("Expected X/Z-only void picks: " + start + " to " + end);
        var expected = ChunkSelectionMath.betweenBlocks(tx,tz,end.x(),end.z());
        move(ctx,ax,ay);
        ctx.getInput().holdMouse(MouseButtons.RIGHT);
        try {
            move(ctx,bx,by);
            ctx.waitFor(mc -> expected.equals(map.selectedRegion()), 60);
            checkBorder(ctx.takeScreenshot("end-void-drag"), true);
        } finally {
            ctx.getInput().releaseMouse(MouseButtons.RIGHT);
        }
        ctx.waitTicks(3);
        checkBorder(ctx.takeScreenshot("end-void-selected"), true);
        click(ctx,map,ax,ay);
        ctx.waitTicks(8);
        ctx.takeScreenshot("end-void-menu");
        // The widget only queues an action. The screen dispatches it after the real mouse event.
        var teleport = ctx.computeOnClient(mc -> {
            var label = cn.net.rms.confluxmap.compat.Texts.translatable("confluxmap.map.location_menu.teleport").getString();
            for (var child : map.children()) {
                if (child instanceof net.minecraft.client.gui.components.AbstractWidget w
                        && w.active && w.visible && w.getMessage().getString().equals(label))
                    return new int[]{w.getX() + w.getWidth()/2, w.getY() + w.getHeight()/2};
            }
            throw new AssertionError("Teleport action not available in a commands-enabled world");
        });
        move(ctx,teleport[0],teleport[1]);
        ctx.getInput().pressMouse(MouseButtons.LEFT);
        ctx.waitFor(mc -> !map.locationMenu.isOpen(), 40);
        ctx.waitFor(mc -> Math.abs(mc.player.getX() - (tx+.5)) < .01
            && Math.abs(mc.player.getZ() - (tz+.5)) < .01 && Math.abs(mc.player.getY()-90) < .01, 180);
        System.out.println("END_VOID teleport=" + tx + ",90," + tz + " selection=" + expected);
        ctx.takeScreenshot("end-void-teleported");
    }

    private static FullscreenMapScreen reopen(ClientGameTestContext ctx, FullscreenMapScreen map, double scale, boolean relief) {
        ctx.runOnClient(mc -> {
            map.jumpToCoordinates(1000, -2000);
            map.onClose();
        });
        ctx.waitFor(mc -> mc.gui.screen() == null);
        if (relief) verifyHud(ctx);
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

    private static void verifyHud(ClientGameTestContext ctx) {
        var cfg = ConfluxMapClient.get().config();
        var before = cfg.copy();
        try {
            ctx.runOnClient(mc -> {
                cfg.minimapEnabled = true;
                cfg.minimapFollowRelief = true;
                cfg.minimapShape = cn.net.rms.confluxmap.core.config.ConfluxConfig.Shape.CIRCLE;
                cfg.minimapRotate = true;
            });
            ctx.waitTicks(18);
            ctx.takeScreenshot("hud-follow-circle");
            ctx.runOnClient(mc -> {
                cfg.minimapShape = cn.net.rms.confluxmap.core.config.ConfluxConfig.Shape.SQUARE;
                cfg.minimapFollowRelief = false;
                cfg.minimapRelief = true;
                cfg.minimapRotate = false;
            });
            ctx.waitTicks(6);
            ctx.takeScreenshot("hud-independent-square");
            ctx.runOnClient(mc -> cfg.minimapRelief = false);
            ctx.waitTicks(14);
            ctx.takeScreenshot("hud-independent-flat");
        } finally {
            ctx.runOnClient(mc -> {
                cfg.minimapEnabled = before.minimapEnabled;
                cfg.minimapFollowRelief = before.minimapFollowRelief;
                cfg.minimapRelief = before.minimapRelief;
                cfg.minimapShape = before.minimapShape;
                cfg.minimapRotate = before.minimapRotate;
            });
        }
    }

    private static void rotate(ClientGameTestContext ctx, FullscreenMapScreen map) {
        ctx.clickScreenButton("confluxmap.map.relief.rotate");
        ctx.waitFor(mc -> map.rotation.enabled());
        int x = map.width / 3, y = map.height / 2;
        move(ctx,x,y);
        ctx.getInput().holdMouse(MouseButtons.RIGHT);
        try {
            move(ctx, x + map.width / 8, y);
            ctx.waitFor(mc -> Math.abs(map.rotation.degrees() - 45) <= 1, 40);
        } finally {
            ctx.getInput().releaseMouse(MouseButtons.RIGHT);
        }
        ctx.waitTicks(5);
        ctx.runOnClient(mc -> {
            if (map.selectedRegion() != null || map.locationMenu.isOpen()) throw new AssertionError("Rotation competed with selection");
            double dx = 30, dy = 20;
            var point = map.reliefPoint(map.width*.5+map.rotation.x(dx,dy),map.height*.5+map.rotation.y(dx,dy));
            if (point == null || Math.abs(point.x() - map.reliefCamera().worldX(map.width*.5+dx)) > 1)
                throw new AssertionError("Rotated terrain pick " + point);
            System.out.println("ROTATION degrees=" + map.rotation.degrees() + " pick=" + point);
        });
        ctx.takeScreenshot("relief-bearing");
        click(ctx,map,x,y);
        ctx.getInput().pressKey(InputConstants.KEY_ESCAPE);
        ctx.waitFor(mc -> !map.locationMenu.isOpen());
        ctx.clickScreenButton("confluxmap.map.relief.rotate");
        ctx.waitFor(mc -> !map.rotation.enabled() && map.rotation.degrees()==0);
        ctx.waitTicks(4);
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
        rotate(ctx,map);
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
