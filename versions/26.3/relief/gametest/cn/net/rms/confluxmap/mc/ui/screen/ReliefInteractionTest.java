package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.core.config.ConfluxConfig.ReliefQuality;

import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.core.selection.ChunkSelectionMath;
import cn.net.rms.confluxmap.core.annotation.Annotation;
import cn.net.rms.confluxmap.core.annotation.AnnotationPersistence;
import cn.net.rms.confluxmap.core.annotation.AnnotationPoint;
import cn.net.rms.confluxmap.core.annotation.AnnotationStyle;
import cn.net.rms.confluxmap.core.annotation.LineAnnotationGeometry;
import cn.net.rms.confluxmap.core.export.MapExportBounds;
import cn.net.rms.confluxmap.core.export.MapExportResolution;
import cn.net.rms.confluxmap.core.tile.ReliefMap;
import cn.net.rms.confluxmap.relief.Facing;
import cn.net.rms.confluxmap.relief.Projection;
import cn.net.rms.confluxmap.relief.ReliefSession;
import com.mojang.blaze3d.platform.InputConstants;
import java.io.IOException;
import java.nio.file.Files;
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
        String kind = !map.showingRelief() ? "flat" : map.config.reliefQuality.name().toLowerCase(java.util.Locale.ROOT);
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
            if (!expected.equals(map.selectedRegion()) || !map.locationMenu.isOpen())
                throw new AssertionError("Expected " + expected + ", got " + map.selectedRegion());
            System.out.println("RIGHT_DRAG " + kind + " " + a + " to " + b + " " + expected);
        });
        checkBorder(ctx.takeScreenshot(kind + "-selected"), true);
        dismiss(ctx, map);
        ctx.runOnClient(mc -> {
            var right = new MouseButtonInfo(MouseButtons.RIGHT, 0);
            // Coalesced press/release with no intermediate drag callback, in reverse order.
            map.mouseClicked(new MouseButtonEvent(ax, ay, right), false);
            map.mouseReleased(new MouseButtonEvent(bx, by, right));
            if (!expected.equals(map.selectedRegion()) || !map.locationMenu.isOpen())
                throw new AssertionError("Fast drag lost the selection or the action menu");
        });
        if (map.showingRelief()) {
            dismiss(ctx, map);
        } else {
            exportButton(ctx, map);
            ctx.waitFor(mc -> mc.gui.screen() instanceof MapExportScreen);
            ctx.waitTicks(5);
            ctx.takeScreenshot("flat-export-form");
            ctx.getInput().pressKey(InputConstants.KEY_ESCAPE);
            ctx.waitFor(mc -> mc.gui.screen() == map);
        }
    }

    private static void dismiss(ClientGameTestContext ctx, FullscreenMapScreen map) {
        ctx.getInput().pressKey(InputConstants.KEY_ESCAPE);
        ctx.waitFor(mc -> !map.locationMenu.isOpen());
    }

    private static void exportButton(ClientGameTestContext ctx, FullscreenMapScreen map) {
        ctx.waitTicks(7);
        var pos = ctx.computeOnClient(mc -> {
            String key = "confluxmap.map.location_menu.export_png";
            String label = cn.net.rms.confluxmap.compat.Texts.translatable(key).getString();
            for (var child : map.children()) {
                if (child instanceof net.minecraft.client.gui.components.AbstractWidget w
                        && w.active && w.visible && w.getMessage().getString().equals(label))
                    return new int[]{w.getX() + w.getWidth()/2, w.getY() + w.getHeight()/2};
            }
            throw new AssertionError("Missing export action");
        });
        move(ctx, pos[0], pos[1]);
        ctx.getInput().pressMouse(MouseButtons.LEFT);
    }

    // The coordinates can be correct while the asynchronous ground lookup still leaves the map blank.
    private static void checkBorder(Path screenshot, boolean expected) {
        try {
            var image = ImageIO.read(screenshot.toFile());
            int count = 0;
            for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) == ConfluxMapClient.get().config().regionBorder()) count++;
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
            if (!java.util.Objects.equals(expected, map.selectedRegion()) || map.locationMenu.isOpen() != known)
                throw new AssertionError("Cave selection, expected " + expected + " got " + map.selectedRegion());
        });
        ctx.waitTicks(10);
        checkBorder(ctx.takeScreenshot(known ? "cave-selection" : "fog-no-selection"), known);
        if (known) dismiss(ctx, map);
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
        dismiss(ctx, map);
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
        ctx.runOnClient(mc -> MapCacheExportScreen.open(map));
        ctx.waitFor(mc -> mc.gui.screen() instanceof MapCacheExportScreen);
        ctx.waitFor(mc -> mc.gui.screen().children().stream().anyMatch(child ->
            child instanceof net.minecraft.client.gui.components.AbstractWidget w && w.active &&
            w.getMessage().getString().equals(cn.net.rms.confluxmap.compat.Texts.translatable("confluxmap.cache.begin").getString())), 900);
        ctx.runOnClient(mc -> {
            for (String option : java.util.List.of("surface", "caves", "render", "exploration", "waypoints", "settings")) {
                boolean checked = option.equals("surface") || option.equals("render") || option.equals("exploration");
                String prefix = (checked ? "[✓] " : "[ ] ") +
                    cn.net.rms.confluxmap.compat.Texts.translatable("confluxmap.cache." + option).getString() + " ";
                if (mc.gui.screen().children().stream().noneMatch(child ->
                        child instanceof net.minecraft.client.gui.components.AbstractWidget w &&
                        w.getMessage().getString().startsWith(prefix)))
                    throw new AssertionError("Wrong default cache option " + option);
            }
        });
        ctx.takeScreenshot("cache-dimensions");
        ctx.clickScreenButton("confluxmap.cache.begin");
        ctx.waitFor(mc -> mc.gui.screen() instanceof MapCacheExportScreen page && page.output() != null, 900);
        var archive = ctx.computeOnClient(mc -> ((MapCacheExportScreen)mc.gui.screen()).output());
        try (var zip = new java.util.zip.ZipFile(archive.toFile())) {
            var names = zip.stream().map(java.util.zip.ZipEntry::getName).toList();
            if (!names.contains("manifest.json") || names.stream().noneMatch(n -> n.startsWith("minecraft_the_end/"))
                || names.stream().noneMatch(n -> n.startsWith("minecraft_overworld/") && n.endsWith(".cfr"))
                || names.stream().noneMatch(n -> n.contains("/relief/") && n.endsWith(".omt"))
                || names.stream().anyMatch(n -> n.contains("-east") || n.contains("-south") || n.endsWith(".part")
                    || n.contains("/relief/cave") || n.contains("/relief/on-roof-")
                    || n.startsWith("config/") || n.startsWith("waypoints/"))
                || names.stream().noneMatch(n -> n.contains("-west") && n.endsWith(".omt"))) {
                throw new AssertionError("Wrong saved facings or ZIP layout " + names.stream().limit(25).toList());
            }
            System.out.println("CACHE_BACKUP " + archive + " entries=" + names.size());
        } catch (IOException error) {
            throw new AssertionError(error);
        }
        ctx.takeScreenshot("cache-done");
        // Uncheck a dimension and a view in the actual dialog, then inspect every entry.
        uncheck(ctx,"confluxmap.dimension.the_end");
        uncheck(ctx,"confluxmap.cache.relief");
        ctx.clickScreenButton("confluxmap.cache.begin");
        ctx.waitFor(mc -> mc.gui.screen() instanceof MapCacheExportScreen page && page.output() != null, 900);
        var filtered = ctx.computeOnClient(mc -> ((MapCacheExportScreen)mc.gui.screen()).output());
        try (var zip = new java.util.zip.ZipFile(filtered.toFile())) {
            if (zip.size() < 2 || zip.stream().map(java.util.zip.ZipEntry::getName)
                .anyMatch(n -> !n.equals("manifest.json") && !(n.startsWith("minecraft_overworld/") && n.endsWith(".cfr"))))
                throw new AssertionError("Unselected dimension or view in ZIP");
            System.out.println("CACHE_FILTER flat-only entries=" + zip.size());
        } catch (IOException error) {
            throw new AssertionError(error);
        }
        ctx.getInput().pressKey(InputConstants.KEY_ESCAPE);
        ctx.waitFor(mc -> mc.gui.screen() == map);
    }

    private static void uncheck(ClientGameTestContext ctx, String key) {
        var pos = ctx.computeOnClient(mc -> {
            String name = "[✓] " + cn.net.rms.confluxmap.compat.Texts.translatable(key).getString();
            for (var child : mc.gui.screen().children()) {
                if (child instanceof net.minecraft.client.gui.components.AbstractWidget w
                    && w.getMessage().getString().startsWith(name + "  ")) return new int[]{w.getX()+12,w.getY()+10};
            }
            throw new AssertionError("Missing option " + name);
        });
        move(ctx,pos[0],pos[1]);
        ctx.getInput().pressMouse(MouseButtons.LEFT);
        ctx.waitTicks(3);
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
                cfg.minimapReliefQuality = ReliefQuality.LOW;
                cfg.minimapFollowRelief = true;
                cfg.minimapShape = cn.net.rms.confluxmap.core.config.ConfluxConfig.Shape.CIRCLE;
                cfg.minimapRotate = true;
            });
            ctx.waitTicks(18);
            ctx.waitFor(mc -> ReliefSession.lightweightHud(),200);
            ctx.takeScreenshot("hud-follow-circle");
            float yaw = ctx.computeOnClient(mc -> mc.player.getYRot());
            ctx.runOnClient(mc -> mc.player.setYRot(yaw+57));
            ctx.waitTicks(6);
            ctx.takeScreenshot("hud-light-turned");
            ctx.runOnClient(mc -> cfg.minimapShape = cn.net.rms.confluxmap.core.config.ConfluxConfig.Shape.SQUARE);
            ctx.waitTicks(12);
            ctx.takeScreenshot("hud-light-square");
            ctx.waitFor(mc -> ReliefSession.hudDetailTiles() > 0,1200);
            ctx.waitTicks(12);
            ctx.takeScreenshot("hud-balanced-square");
            ctx.runOnClient(mc -> {
                cfg.minimapShape = cn.net.rms.confluxmap.core.config.ConfluxConfig.Shape.CIRCLE;
                mc.player.setYRot(yaw+116);
            });
            ctx.waitTicks(12);
            ctx.takeScreenshot("hud-balanced-circle");
            ctx.runOnClient(mc -> cfg.minimapRotate = false);
            ctx.waitTicks(6);
            ctx.runOnClient(mc -> {
                int count = ReliefSession.hudDetailTiles();
                if (count < 1 || count > 9) throw new AssertionError("Unexpected near HUD tile count " + count);
                System.out.println("BALANCED_HUD square, rotated circle and north-up, tiles=" + count);
                cfg.minimapReliefQuality = ReliefQuality.HIGH;
                cfg.minimapRotate = true;
            });
            ctx.runOnClient(mc -> {
                mc.player.setYRot(yaw);
            });
            ctx.waitFor(mc -> !ReliefSession.lightweightHud(),200);
            ctx.runOnClient(mc -> cfg.minimapReliefQuality = before.minimapReliefQuality);
            System.out.println("LIGHT_HUD circle square and HD override");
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
                cfg.minimapReliefQuality = before.minimapReliefQuality;
            });
        }
    }

    static void dragBy(FullscreenMapScreen map, double degrees) {
        var button = new MouseButtonInfo(MouseButtons.RIGHT, 0);
        double x = map.width * .35, y = map.height * .55;
        map.mouseClicked(new MouseButtonEvent(x, y, button), false);
        map.mouseReleased(new MouseButtonEvent(x + map.width * degrees / 360, y, button));
    }

    static void flatRotation(ClientGameTestContext ctx, FullscreenMapScreen map, String mode) {
        ctx.clickScreenButton("confluxmap.map.relief.rotate");
        ctx.runOnClient(mc -> {
            for (int q = 1; q <= 4; q++) {
                dragBy(map, q % 2 == 0 ? 88 : 92);
                if (map.rotation.degrees() != q * 90 % 360 || map.rotation.facing() != 0)
                    throw new AssertionError("Missed snap " + q);
            }
            dragBy(map, 86);
            if (map.rotation.degrees() != 86) throw new AssertionError("Strong snap");
            double x = map.centerX + 17, z = map.centerZ - 11;
            float sx = map.markerX(x,z), sy = map.markerY(x,z);
            if (Math.abs(map.flatX(sx,sy)-x) > .001 || Math.abs(map.flatZ(sx,sy)-z) > .001)
                throw new AssertionError("Wrong rotated cursor");
        });
        ctx.waitTicks(6);
        ctx.takeScreenshot(mode + "-rotated");
        ctx.clickScreenButton("confluxmap.map.relief.rotate");
        ctx.waitFor(mc -> !map.rotation.enabled());
    }

    private static java.util.Set<Path> exports() {
        Path dir = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("confluxmap/exports");
        if (!Files.isDirectory(dir)) return java.util.Set.of();
        try (var files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().startsWith("relief-east-")
                && p.toString().endsWith(".png")).collect(java.util.stream.Collectors.toSet());
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
    }

    private static void checkQuality(ClientGameTestContext ctx, ReliefExportScreen page,
                                     MapExportBounds bounds, MapExportResolution quality, int originalHeight) {
        var pos = ctx.computeOnClient(mc -> {
            String label = MapExportQuality.fraction(quality);
            for (var child : page.children()) {
                if (child instanceof net.minecraft.client.gui.components.Button w && w.getMessage().getString().equals(label))
                    return new int[]{w.getX()+w.getWidth()/2,w.getY()+9};
            }
            throw new AssertionError("Missing quality " + label);
        });
        move(ctx,pos[0],pos[1]);
        long start = System.nanoTime();
        ctx.getInput().pressMouse(MouseButtons.LEFT);
        ctx.waitFor(mc -> page.quality() == quality && page.ready() && page.canSubmit(),1200);
        long elapsed = (System.nanoTime()-start)/1_000_000;
        var size = ctx.computeOnClient(mc -> page.imageSize(bounds,quality));
        if (size.width() != Math.ceilDiv(bounds.blockHeight()*Projection.PIXELS_PER_UNIT,quality.blocksPerPixel())
            || size.height() != Math.ceilDiv(originalHeight,quality.blocksPerPixel()))
            throw new AssertionError("Wrong east preview " + size);
        System.out.println("PNG_QUALITY " + MapExportQuality.fraction(quality) + " " + size+" click_to_ready_ms="+elapsed);
    }

    private static void reselectEast(ClientGameTestContext ctx, FullscreenMapScreen map, ReliefExportScreen page) {
        ctx.clickScreenButton("confluxmap.screen.map_export.select_on_map");
        ctx.waitFor(mc -> mc.gui.screen() == map && map.showingRelief() && Projection.facing() == Facing.EAST);
        ctx.waitTicks(12);
        int x = map.width/2, y = map.height/2;
        var selected = ctx.computeOnClient(mc -> {
            var start = map.reliefPoint(x-45,y-14);
            var end = map.reliefPoint(x+38,y+12);
            if (start == null || end == null || !map.exportControls.selectingRelief() || map.rotation.degrees() != 90)
                throw new AssertionError("Lost east view when selecting");
            var left = new MouseButtonInfo(MouseButtons.LEFT,0);
            for (var event : java.util.List.of(new MouseButtonEvent(x-45,y-14,left),new MouseButtonEvent(x+38,y+12,left))) {
                map.mouseClicked(event,false);
                map.mouseReleased(event);
            }
            return MapExportBounds.between(start.x(),start.z(),end.x(),end.z());
        });
        ctx.waitTicks(6);
        checkBorder(ctx.takeScreenshot("relief-east-reselect"),true);
        ctx.clickScreenButton("confluxmap.screen.map_export.use_selection");
        ctx.waitFor(mc -> mc.gui.screen() == page && page.ready(),1200);
        ctx.runOnClient(mc -> {
            if (!selected.equals(page.parsedBounds())) throw new AssertionError("Reselection lost terrain hit coordinates");
        });
        System.out.println("PNG_RESELECT east " + selected);
    }

    private static void exportEast(ClientGameTestContext ctx, FullscreenMapScreen map) {
        ctx.runOnClient(mc -> dragBy(map, 46));
        ctx.waitFor(mc -> Projection.facing() == Facing.EAST && map.rotation.degrees() == 90);
        int cx = map.width / 2, cy = map.height / 2;
        ctx.waitFor(mc -> {
            var p = map.reliefPoint(cx, cy);
            return p != null && p.hasFaceY();
        }, 1800);
        ctx.waitTicks(15);
        ctx.takeScreenshot("relief-east");
        var before = exports();
        var bounds = ctx.computeOnClient(mc -> {
            var button = new MouseButtonInfo(MouseButtons.RIGHT, cn.net.rms.confluxmap.compat.Keys.MOD_SHIFT);
            var a = new MouseButtonEvent(cx-62, cy-16, button);
            var b = new MouseButtonEvent(cx+62, cy+16, button);
            var p = map.reliefPoint(a.x(),a.y());
            var q = map.reliefPoint(b.x(),b.y());
            if (p == null || q == null || q.z() - p.z() != 62 || q.x() >= p.x())
                throw new AssertionError("East pick mismatch " + p + " " + q);
            var expected = ChunkSelectionMath.betweenBlocks(p.x(),p.z(),q.x(),q.z());
            map.mouseClicked(a,false);
            map.mouseReleased(b);
            if (!map.locationMenu.isOpen() || !expected.equals(map.selectedRegion()))
                throw new AssertionError("Rotated selection " + map.selectedRegion());
            return expected;
        });
        ctx.waitTicks(10);
        checkBorder(ctx.takeScreenshot("relief-east-menu"), true);
        var mark = java.util.UUID.randomUUID();
        ctx.runOnClient(mc -> {
            double z = (bounds.minZ()+bounds.maxZ()+1)*.5;
            map.viewAnnotationStore().add(new Annotation(mark,map.viewSession().dimension(),
                new LineAnnotationGeometry(new AnnotationPoint(bounds.minX(),z),new AnnotationPoint(bounds.maxX(),z)),
                new AnnotationStyle(0xffff00ff),"",AnnotationPersistence.TRANSIENT,1));
        });
        exportButton(ctx,map);
        ctx.waitFor(mc -> !map.locationMenu.isOpen());
        ctx.waitFor(mc -> mc.gui.screen() instanceof ReliefExportScreen page && page.ready(), 1200);
        ctx.waitTicks(8);
        ctx.takeScreenshot("relief-east-export-form");
        var page = ctx.computeOnClient(mc -> (ReliefExportScreen)mc.gui.screen());
        int originalHeight = ctx.computeOnClient(mc -> page.imageSize(bounds,page.quality()).height());
        for (var quality : MapExportResolution.values()) {
            if (quality != MapExportResolution.ONE_BLOCK) checkQuality(ctx,page,bounds,quality,originalHeight);
        }
        checkQuality(ctx,page,bounds,MapExportResolution.ONE_BLOCK,originalHeight);
        // Exercise the real encoder without asking the desktop to overwrite the user's clipboard.
        ctx.runOnClient(mc -> page.startJob(page.requestFor(bounds)));
        ctx.waitFor(mc -> exports().stream().anyMatch(p -> !before.contains(p)), 1200);
        ctx.waitTicks(10);
        var png = exports().stream().filter(p -> !before.contains(p)).findFirst().orElseThrow();
        try {
            var image = ImageIO.read(png.toFile());
            int opaque = 0, ink = 0;
            for (int y=0; y<image.getHeight(); y++) for (int x=0; x<image.getWidth(); x++) {
                int pixel = image.getRGB(x,y);
                if ((pixel >>> 24) != 0) opaque++;
                if (pixel == 0xffff00ff) {
                    ink++;
                    if (Math.abs(x-image.getWidth()/2) > 2) throw new AssertionError("Drawing missed east rotation");
                }
            }
            if (ink == 0) throw new AssertionError("Missing drawing in 2.5D export");
            if (image.getWidth() != bounds.blockHeight() * Projection.PIXELS_PER_UNIT || opaque == 0)
                throw new AssertionError("Wrong PNG dimensions or empty terrain");
            System.out.println("PNG_EAST " + bounds + " " + image.getWidth() + "x" + image.getHeight() + " pixels=" + opaque);
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
        var withDrawings = exports();
        move(ctx,page.width/2-50,165);
        ctx.getInput().pressMouse(MouseButtons.LEFT);
        ctx.waitFor(mc -> page.ready() && page.canSubmit() && page.requestFor(bounds).annotations().isEmpty(),1200);
        ctx.runOnClient(mc -> page.startJob(page.requestFor(bounds)));
        ctx.waitFor(mc -> exports().stream().anyMatch(p -> !withDrawings.contains(p)),1200);
        var plain = exports().stream().filter(p -> !withDrawings.contains(p)).findFirst().orElseThrow();
        try {
            var image = ImageIO.read(plain.toFile());
            if (image.getWidth() != bounds.blockHeight()*Projection.PIXELS_PER_UNIT
                || image.getHeight()!=originalHeight) throw new AssertionError("Drawing changed PNG size");
            for (int y=0; y<image.getHeight(); y++) for (int x=0; x<image.getWidth(); x++)
                if (image.getRGB(x,y)==0xffff00ff) throw new AssertionError("Stale drawing on terrain");
            System.out.println("PNG_DRAWINGS off, no stale drawing");
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
        ctx.runOnClient(mc -> map.viewAnnotationStore().remove(mark));
        reselectEast(ctx,map,page);
        ctx.getInput().pressKey(InputConstants.KEY_ESCAPE);
        ctx.waitFor(mc -> mc.gui.screen() == map && Projection.facing() == Facing.EAST);
        for (var facing : new Facing[]{Facing.SOUTH, Facing.WEST, Facing.NORTH}) {
            ctx.runOnClient(mc -> dragBy(map, 89));
            ctx.waitFor(mc -> Projection.facing() == facing);
            ctx.waitFor(mc -> {
                var p = map.reliefPoint(cx,cy);
                return p != null && p.hasFaceY();
            }, 1800);
            ctx.waitTicks(8);
            ctx.takeScreenshot("relief-" + facing.id());
            System.out.println("FACING_OK " + facing);
        }
    }

    private static void rotationHint(ClientGameTestContext ctx, FullscreenMapScreen map) {
        var button = ctx.computeOnClient(mc -> {
            var name = cn.net.rms.confluxmap.compat.Texts.translatable("confluxmap.map.relief.rotate").getString();
            for (var child : map.children()) {
                if (child instanceof net.minecraft.client.gui.components.AbstractWidget w
                    && w.getMessage().getString().equals(name)) return w;
            }
            throw new AssertionError("Rotation button missing");
        });
        move(ctx,button.getX()+6,button.getY()+6);
        ctx.getInput().pressMouse(MouseButtons.RIGHT);
        ctx.waitTicks(2);
        ctx.takeScreenshot("rotation-hover");
        move(ctx,map.width/2,map.height/2);
        ctx.runOnClient(mc -> {
            if (map.locationMenu.isOpen() || map.rotation.enabled() || map.rotation.hintVisible(false)
                || map.annotationTooltips.containsKey(button)) throw new AssertionError("Sticky rotation hint");
        });
        ctx.takeScreenshot("rotation-right-away");
    }

    private static void rotate(ClientGameTestContext ctx, FullscreenMapScreen map) {
        ctx.clickScreenButton("confluxmap.map.relief.rotate");
        ctx.waitFor(mc -> map.rotation.enabled());
        int x = map.width / 3, y = map.height / 2;
        move(ctx,x,y);
        ctx.getInput().holdMouse(MouseButtons.RIGHT);
        try {
            move(ctx, x + map.width / 8, y);
            ctx.waitFor(mc -> Math.abs(map.rotation.degrees() - 45) <= 1 && map.rotation.liveProjection(), 40);
            ctx.runOnClient(mc -> {
                if (!map.rotation.liveProjection() || map.config.reliefQuality != ReliefQuality.HIGH)
                    throw new AssertionError("Drag must use low preview without changing quality");
            });
            ctx.takeScreenshot("temporary-low");
        } finally {
            ctx.getInput().releaseMouse(MouseButtons.RIGHT);
        }
        ctx.waitTicks(5);
        ctx.runOnClient(mc -> {
            if (map.rotation.liveProjection() || map.config.reliefQuality != ReliefQuality.HIGH)
                throw new AssertionError("Release must restore selected quality");
            if (map.selectedRegion() != null || map.locationMenu.isOpen()) throw new AssertionError("Rotation competed with selection");
            double dx = 30, dy = 20;
            var point = map.reliefPoint(map.width*.5+map.rotation.x(dx,dy),map.height*.5+map.rotation.y(dx,dy));
            if (point == null || Math.abs(point.x() - map.reliefCamera().worldX(map.width*.5+dx)) > 1)
                throw new AssertionError("Rotated terrain pick " + point);
            System.out.println("ROTATION degrees=" + map.rotation.degrees() + " pick=" + point);
        });
        ctx.takeScreenshot("relief-bearing");
        ctx.waitFor(mc -> !map.rotation.hintVisible(false), 400);
        ctx.takeScreenshot("rotation-timeout");
        System.out.println("ROTATION_HINT cleared after pointer exit and timeout");
        click(ctx,map,x,y);
        ctx.getInput().pressKey(InputConstants.KEY_ESCAPE);
        ctx.waitFor(mc -> !map.locationMenu.isOpen());
        exportEast(ctx,map);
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
        MapHotkeyTest.verify(ctx, map);
        flatRotation(ctx,map,"terrain");
        gestures(ctx, map);
        ctx.getInput().pressKey(InputConstants.KEY_V);
        ctx.waitFor(mc -> map.showingRelief());
        ctx.runOnClient(mc -> map.setScaleForTest(.5));
        ctx.waitTicks(4);
        rotationHint(ctx,map);
        var original = map.config.reliefQuality;
        try {
            ctx.runOnClient(mc -> map.config.reliefQuality = ReliefQuality.HIGH);
            ctx.waitTicks(5);
            rotate(ctx,map);
        } finally {
            ctx.runOnClient(mc -> map.config.reliefQuality = original);
        }
        gestures(ctx, map);
        var cfg = ConfluxMapClient.get().config();
        var before = cfg.copy();
        try {
            ctx.runOnClient(mc -> {
                cfg.reliefQuality = ReliefQuality.LOW;
                cfg.reliefRotationLighting = true;
                map.setScaleForTest(1);
            });
            int cx = map.width/2, cy = map.height/2;
            ctx.waitFor(mc -> {
                var p = map.reliefPoint(cx,cy);
                return p != null && p.hasFaceY();
            },1200);
            ctx.waitTicks(24);
            ctx.takeScreenshot("balanced-one");
            ctx.runOnClient(mc -> {
                var edge = map.reliefPoint(12,cy);
                if (edge == null || edge.hasFaceY()) throw new AssertionError("Missing light fallback outside HD radius " + edge);
            });
            gestures(ctx,map);
            ctx.runOnClient(mc -> map.setScaleForTest(2));
            ctx.waitTicks(12);
            ctx.takeScreenshot("balanced-zoom-out");
            ctx.runOnClient(mc -> map.setScaleForTest(.5));
            ctx.waitTicks(22);
            ctx.takeScreenshot("balanced-surface");
            ctx.clickScreenButton("confluxmap.map.relief.rotate");
            int startX = map.width / 3;
            move(ctx,startX,cy);
            ctx.getInput().holdMouse(MouseButtons.RIGHT);
            try {
                for (int degrees : new int[]{17,37}) {
                    move(ctx,startX + (int)Math.round(map.width * degrees / 360.0),cy);
                    ctx.waitFor(mc -> map.rotation.liveProjection()
                        && Math.abs(map.rotation.degrees()-degrees) <= 1,40);
                    ctx.takeScreenshot("low-drag-" + degrees);
                }
            } finally {
                ctx.getInput().releaseMouse(MouseButtons.RIGHT);
            }
            ctx.waitTicks(10);
            ctx.takeScreenshot("balanced-turn");
            var litPick = ctx.computeOnClient(mc -> map.reliefPoint(cx,cy));
            ctx.runOnClient(mc -> cfg.reliefRotationLighting = false);
            ctx.waitTicks(3);
            ctx.takeScreenshot("balanced-turn-unlit");
            ctx.runOnClient(mc -> {
                if (litPick == null || !litPick.equals(map.reliefPoint(cx,cy)))
                    throw new AssertionError("Lighting changed the terrain pick");
                cfg.reliefRotationLighting = true;
            });
            ctx.runOnClient(mc -> {
                var p = map.reliefPoint(cx,cy);
                if (!map.rotation.liveProjection() || Math.abs(map.rotation.degrees()-37) > 1 || p == null || !p.hasFaceY())
                    throw new AssertionError("Lost center after turning " + p);
                System.out.println("BALANCED_MAP near hit, distant fallback, selection, zoom, turn, center=" + p);
            });
            ctx.clickScreenButton("confluxmap.map.relief.rotate");
            ctx.runOnClient(mc -> cfg.reliefQuality = ReliefQuality.MEDIUM);
            ctx.runOnClient(mc -> map.setScaleForTest(.5));
            ctx.waitTicks(24);
            ctx.runOnClient(mc -> {
                cfg.regionBorderColor = 0xffdf37bc;
                cfg.regionFillColor = 0xff7229bb;
            });
            gestures(ctx, map);
            System.out.println("LIGHT_SELECTION customized border and terrain hit grid");
        } finally {
            ctx.runOnClient(mc -> {
                cfg.reliefQuality = before.reliefQuality;
                cfg.reliefRotationLighting = before.reliefRotationLighting;
                cfg.regionBorderColor = before.regionBorderColor;
                cfg.regionFillColor = before.regionFillColor;
            });
        }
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
