package cn.net.rms.confluxmap.mc.ui.screen;

//#if MC==260300
//$$ import cn.net.rms.confluxmap.ConfluxMapClient;
//$$ import cn.net.rms.confluxmap.compat.MinecraftAccess;
//$$ import com.mojang.blaze3d.platform.InputConstants;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
//$$ import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
//$$
//$$ @SuppressWarnings("UnstableApiUsage")
//$$ public final class ReliefMapClientGameTest implements FabricClientGameTest {
//$$     private static cn.net.rms.confluxmap.core.tile.ReliefMap.Point hit(FullscreenMapScreen map, double x, double z, double y) {
//$$         var camera = map.reliefCamera();
//$$         return map.reliefPoint(camera.screenX(x), camera.screenY(z, y));
//$$     }
//$$     private static boolean seesFace(FullscreenMapScreen map, double x, double z, double y, int blockY) {
//$$         var p = hit(map, x, z, y);
//$$         return p != null && p.faceY() == blockY;
//$$     }
//$$     private static boolean cornersDetailed(FullscreenMapScreen map) {
//$$         for (double x : new double[]{-40.5, 40.5}) for (double z : new double[]{-36.5, 12.5}) {
//$$             var p = hit(map, x, z, 110);
//$$             if (p == null || !p.hasFaceY()) return false;
//$$         }
//$$         return true;
//$$     }
//$$     @Override
//$$     public void runTest(ClientGameTestContext context) {
//$$         try (var fixture = context.worldBuilder().create()) {
//$$             var server = fixture.getServer();
//$$             server.runCommand("gamemode creative @p");
//$$             server.runCommand("tp @p 0.5 132 0.5");
//$$             server.runCommand("fill -68 109 -68 68 109 68 minecraft:grass_block");
//$$             server.runCommand("fill -68 110 -28 -24 110 -17 minecraft:water");
//$$             server.runCommand("fill 19 110 -55 23 110 42 minecraft:gravel");
//$$             for (int[] tree : new int[][]{{-35, -30}, {-30, -38}, {-25, -33}, {32, -32}, {39, -27}, {30, 11}}) {
//$$                 int x = tree[0], z = tree[1];
//$$                 server.runCommand("fill " + x + " 110 " + z + " " + x + " 115 " + z + " minecraft:oak_log");
//$$                 server.runCommand("fill " + (x-2) + " 114 " + (z-2) + " " + (x+2) + " 116 " + (z+2)
//$$                     + " minecraft:oak_leaves[persistent=true]");
//$$             }
//$$             server.runCommand("fill -22 115 -18 22 115 18 minecraft:stone");
//$$             server.runCommand("fill -22 116 -18 22 116 18 minecraft:grass_block");
//$$             server.runCommand("fill -12 117 -10 12 120 10 minecraft:stone_bricks");
//$$             server.runCommand("fill -12 121 -10 12 121 10 minecraft:moss_block");
//$$             server.runCommand("fill -7 122 -7 7 130 5 minecraft:bricks");
//$$             server.runCommand("fill -8 131 -8 8 131 6 minecraft:deepslate_tiles");
//$$             server.runCommand("fill -16 117 -13 -12 134 -9 minecraft:stone_bricks");
//$$             server.runCommand("fill -17 135 -14 -11 135 -8 minecraft:dark_oak_planks");
//$$             server.runCommand("tp @p 0.5 132 0.5");
//$$             context.waitFor(client -> ConfluxMapClient.get().mapWorlds().current() != null);
//$$             context.runOnClient(client -> ConfluxMapClient.get().config().uiTransitionsEnabled = false);
//$$             context.setScreen(() -> new FullscreenMapScreen(null));
//$$             var map = context.computeOnClient(client -> (FullscreenMapScreen) MinecraftAccess.screen(client));
//$$             context.waitFor(client -> map.capturedGroundAt(0, 0).surfaceY().orElse(-1) == 131, 600);
//$$             context.runOnClient(client -> {
//$$                 map.jumpToCoordinates(0, 0);
//$$                 map.setScaleForTest(0.25);
//$$             });
//$$             context.getInput().pressKey(InputConstants.KEY_V);
//$$             context.waitFor(client -> map.showingRelief() && seesFace(map, 0.5, 6, 127.5, 127)
//$$                 && seesFace(map, -14.5, -8, 132.5, 132)
//$$                 && seesFace(map, 21.5, 19.5, 111, 110) && cornersDetailed(map), 900);
//$$             context.takeScreenshot("conflux-relief-26-3");
//$$             // Open a window under an unchanged roof. Its projected ray now hits a block further north.
//$$             server.runCommand("fill -3 125 -7 3 129 5 minecraft:air");
//$$             context.waitFor(client -> {
//$$                 var p = hit(map, 0.5, 6, 127.5);
//$$                 return p != null && p.hasFaceY() && p.z() < 5;
//$$             }, 600);
//$$             context.takeScreenshot("conflux-relief-window-26-3");
//$$             // Articulated roof, crenellations and a raised bridge for the visual comparison scene.
//$$             server.runCommand("tp @p 0.5 139 0.5");
//$$             for (int step = 0; step < 6; step++) {
//$$                 server.runCommand("fill -8 " + (131+step) + " " + (-8+step) + " 8 " + (131+step)
//$$                     + " " + (6-step) + " minecraft:oxidized_cut_copper");
//$$             }
//$$             for (int x : new int[]{-6, -2, 2, 6}) {
//$$                 server.runCommand("fill " + x + " 124 5 " + x + " 129 5 minecraft:stripped_oak_log");
//$$             }
//$$             server.runCommand("fill -7 125 5 7 125 5 minecraft:dark_oak_planks");
//$$             server.runCommand("fill -7 130 5 7 130 5 minecraft:dark_oak_planks");
//$$             for (int x : new int[]{-17,-14,-11}) for (int z : new int[]{-14,-11,-8}) {
//$$                 if (x != -14 || z != -11) server.runCommand("fill " + x + " 136 " + z + " " + x + " 137 " + z + " minecraft:stone_bricks");
//$$             }
//$$             server.runCommand("fill -34 110 21 42 110 27 minecraft:water");
//$$             server.runCommand("fill -5 115 16 5 115 34 minecraft:stone_bricks");
//$$             for (int x : new int[]{-5,5}) {
//$$                 server.runCommand("fill " + x + " 116 17 " + x + " 116 34 minecraft:stone_brick_wall");
//$$                 for (int z : new int[]{19,28,33}) server.runCommand("fill " + x + " 110 " + z + " " + x + " 115 " + z + " minecraft:stone_bricks");
//$$             }
//$$             server.runCommand("place template minecraft:village/plains/houses/plains_medium_house_1 27 110 -14");
//$$             server.runCommand("place template minecraft:village/plains/houses/plains_small_house_2 -38 110 -10");
//$$             for (int[] site : new int[][]{{-20,-28},{-19,9},{38,12},{12,-27},{28,-5},{-26,19}}) {
//$$                 server.runCommand("place feature minecraft:fancy_oak " + site[0] + " 110 " + site[1]);
//$$             }
//$$             context.runOnClient(client -> map.setScaleForTest(0.36));
//$$             context.waitFor(client -> seesFace(map, 0.5, -0.5, 137, 136)
//$$                 && seesFace(map, 0.5, 24.5, 116, 115), 600);
//$$             context.takeScreenshot("conflux-relief-keep-26-3");
//$$             var picked = context.computeOnClient(client -> map.reliefPoint(map.width / 2.0, map.height / 2.0));
//$$             if (Math.abs(picked.x()) > 1 || !picked.hasFaceY() || picked.faceY() < 131) throw new AssertionError("Roof pick: " + picked);
//$$             int guiScale = context.computeOnClient(client -> client.getWindow().getGuiScale());
//$$             context.getInput().setCursorPos((map.width / 2 + 8) * guiScale, (map.height / 2) * guiScale);
//$$             context.getInput().pressMouse(cn.net.rms.confluxmap.compat.MouseButtons.RIGHT);
//$$             context.waitFor(client -> map.locationMenu.isOpen());
//$$             var buttonPosition = context.computeOnClient(client -> {
//$$                 String label = cn.net.rms.confluxmap.compat.Texts.translatable("confluxmap.map.location_menu.set_waypoint").getString();
//$$                 var button = map.children().stream()
//$$                     .filter(child -> child instanceof net.minecraft.client.gui.components.AbstractWidget widget
//$$                         && widget.getMessage().getString().equals(label))
//$$                     .map(net.minecraft.client.gui.components.AbstractWidget.class::cast).findFirst().orElseThrow();
//$$                 return new int[]{button.getX() + button.getWidth() / 2, button.getY() + button.getHeight() / 2};
//$$             });
//$$             context.getInput().setCursorPos(buttonPosition[0] * guiScale, buttonPosition[1] * guiScale);
//$$             context.getInput().pressMouse(cn.net.rms.confluxmap.compat.MouseButtons.LEFT);
//$$             context.waitForScreen(WaypointEditScreen.class);
//$$             context.clickScreenButton("confluxmap.screen.waypoint.cancel");
//$$             context.waitFor(client -> MinecraftAccess.screen(client) == map && map.showingRelief());
//$$             context.clickScreenButton("confluxmap.map.relief.back");
//$$             context.waitFor(client -> !map.showingRelief());
//$$             context.takeScreenshot("conflux-flat-26-3");
//$$             context.clickScreenButton("confluxmap.map.tools.view");
//$$             context.clickScreenButton("2.5D");
//$$             context.waitFor(client -> map.showingRelief());
//$$             context.getInput().pressKey(InputConstants.KEY_V);
//$$             context.waitFor(client -> !map.showingRelief());
//$$         }
//$$     }
//$$ }
//#endif
