package cn.net.rms.confluxmap.mc.ui.screen;

//#if MC>=12104
//$$ import cn.net.rms.confluxmap.ConfluxMapClient;
//$$ import cn.net.rms.confluxmap.compat.MinecraftAccess;
//#if MC==260300
//$$ import com.mojang.blaze3d.platform.InputConstants;
//#endif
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
//$$     private static void openReliefView(ClientGameTestContext context, FullscreenMapScreen map, int x, int z) {
//$$         context.waitFor(client -> map.capturedGroundAt(x, z).surfaceY().orElse(-1) == 131, 600);
//$$         context.runOnClient(client -> {
//$$             map.jumpToCoordinates(x, z);
//$$             map.setScaleForTest(0.25);
//$$         });
//$$         context.clickScreenButton("confluxmap.map.tools.view");
//$$         context.clickScreenButton("confluxmap.map.display_mode.biome");
//$$         context.waitFor(client -> map.biomeMode());
//$$         context.takeScreenshot("conflux-biome-view-menu");
//$$         context.clickScreenButton("confluxmap.map.relief.title");
//$$         context.waitFor(client -> map.showingRelief() && map.scale == 1.0);
//$$         context.runOnClient(client -> {
//$$             if (!map.toolPanel.isOpen(FullscreenMapToolPanel.Group.VIEW))
//$$                 throw new AssertionError("2.5D closed the view panel with animations disabled");
//$$         });
//$$         context.clickScreenButton("confluxmap.map.tools.view");
//$$     }
//#if MC==260300
//$$     private static boolean cornersDetailed(FullscreenMapScreen map) {
//$$         for (double x : new double[]{-40.5, 40.5}) for (double z : new double[]{-36.5, 12.5}) {
//$$             var p = hit(map, x, z, 110);
//$$             if (p == null || !p.hasFaceY()) return false;
//$$         }
//$$         return true;
//$$     }
//$$     private static boolean fullscreenDetailed(FullscreenMapScreen map) {
//$$         for (int x : new int[]{1, map.width - 2}) for (int y : new int[]{1, map.height - 2}) {
//$$             var point = map.reliefPoint(x, y);
//$$             if (point == null || !point.hasFaceY()) return false;
//$$         }
//$$         return true;
//$$     }
//$$     @Override
//$$     public void runTest(ClientGameTestContext context) {
//$$         context.runOnClient(client -> client.options.renderDistance().set(18));
//$$         try (var fixture = context.worldBuilder().create()) {
//$$             var server = fixture.getServer();
//$$             server.runCommand("gamemode creative @p");
//$$             server.runCommand("tp @p 0.5 132 0.5");
//$$             server.runOnServer(s -> s.getPlayerList().setViewDistance(18));
//$$             server.waitFor(s -> s.overworld().hasChunk(14, 12) && s.overworld().hasChunk(-14, -12), 1800);
//$$             for (int z = -192; z < 192; z += 48)
//$$                 server.runCommand("fill -224 109 " + z + " 224 109 " + (z+47) + " minecraft:grass_block");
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
//$$             context.runOnClient(client -> {
//$$                 var config = ConfluxMapClient.get().config();
//$$                 if (config.reliefQuality != cn.net.rms.confluxmap.core.config.ConfluxConfig.ReliefQuality.LOW)
//$$                     throw new AssertionError("New maps should default to Low");
//$$                 // This fixture checks full-screen face picking, outside the Low near radius.
//$$                 config.reliefQuality = cn.net.rms.confluxmap.core.config.ConfluxConfig.ReliefQuality.HIGH;
//$$                 config.uiTransitionsEnabled = false;
//$$             });
//$$             MapHotkeyTest.openFromGameplay(context);
//$$             var map = context.computeOnClient(client -> (FullscreenMapScreen) MinecraftAccess.screen(client));
//$$             openReliefView(context, map, 0, 0);
//$$             context.waitFor(client -> fullscreenDetailed(map), 3600);
//$$             context.takeScreenshot("conflux-relief-1x-fullscreen");
//$$             context.runOnClient(client -> map.setScaleForTest(0.25));
//$$             context.waitFor(client -> map.showingRelief() && seesFace(map, 0.5, 6, 127.5, 127)
//$$                 && seesFace(map, -14.5, -8, 132.5, 132)
//$$                 && seesFace(map, 21.5, 19.5, 111, 110) && cornersDetailed(map), 900);
//$$             context.takeScreenshot("conflux-relief-26-3");
//$$             // Open a window under an unchanged roof. Its projected ray now hits a block further north.
//$$             server.runCommand("fill -3 125 -7 3 129 5 minecraft:air");
//$$             context.waitFor(client -> client.level.getBlockState(new net.minecraft.core.BlockPos(0, 127, 5)).isAir(), 600);
//$$             var windowHit = new cn.net.rms.confluxmap.core.tile.ReliefMap.Point[1];
//$$             try {
//$$                 context.waitFor(client -> {
//$$                     windowHit[0] = hit(map, 0.5, 6, 127.5);
//$$                     return windowHit[0] != null && windowHit[0].hasFaceY() && windowHit[0].z() < 5;
//$$                 }, 600);
//$$             } catch (AssertionError timeout) {
//$$                 throw new AssertionError("Expected to see through the open window, last hit " + windowHit[0], timeout);
//$$             }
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
//$$             context.clickScreenButton("confluxmap.screen.config.title");
//$$             context.waitForScreen(ConfigScreen.class);
//$$             context.runOnClient(client -> {
//$$                 if (((ConfigScreen)MinecraftAccess.screen(client)).category != ConfigScreen.Category.MAP)
//$$                     throw new AssertionError("Expected map settings");
//$$             });
//$$             context.takeScreenshot("conflux-relief-map-settings");
//$$             context.clickScreenButton("confluxmap.config.map.selection_border");
//$$             context.waitForScreen(WaypointColorPickerScreen.class);
//$$             context.waitTicks(6);
//$$             context.takeScreenshot("selection-color-picker");
//$$             context.getInput().pressKey(InputConstants.KEY_ESCAPE);
//$$             context.waitForScreen(ConfigScreen.class);
//$$             String autoRange = "confluxmap.config.relief.auto_range";
//$$             context.runOnClient(client -> {
//$$                 var settings = (ConfigScreen)MinecraftAccess.screen(client);
//$$                 String name = ConfigValueLabels.boolLabel(autoRange, true).getString();
//$$                 for (int i = 0; i < 10; i++) {
//$$                     var toggle = settings.children().stream()
//$$                         .filter(w -> w instanceof net.minecraft.client.gui.components.AbstractWidget widget
//$$                             && widget.getMessage().getString().equals(name))
//$$                         .map(w -> (net.minecraft.client.gui.components.AbstractWidget)w).findFirst();
//$$                     if (toggle.isPresent() && toggle.get().getY() + 2 * ConfigScreen.ROW_HEIGHT <= settings.height - 34) break;
//$$                     settings.mouseScrolled(settings.rowX() + 2, settings.rowsTop() + 2, 0, -1);
//$$                 }
//$$             });
//$$             context.waitTicks(4);
//$$             context.clickScreenButton(context.computeOnClient(client -> ConfigValueLabels.boolLabel(autoRange, true).getString()));
//$$             context.waitFor(client -> !ConfluxMapClient.get().config().reliefAutoRange);
//$$             context.runOnClient(client -> {
//$$                 var label = cn.net.rms.confluxmap.compat.Texts.translatable("confluxmap.config.relief.radius", "12 (25×25)").getString();
//$$                 var radius = MinecraftAccess.screen(client).children().stream()
//$$                     .filter(net.minecraft.client.gui.components.EditBox.class::isInstance)
//$$                     .map(net.minecraft.client.gui.components.EditBox.class::cast)
//$$                     .filter(field -> field.active && field.getMessage().getString().equals(label)).findFirst().orElseThrow();
//$$                 radius.setValue("18");
//$$             });
//$$             context.waitFor(client -> ConfluxMapClient.get().config().reliefRadius == 18);
//$$             context.clickScreenButton(context.computeOnClient(client -> ConfigValueLabels.boolLabel(autoRange, false).getString()));
//$$             context.waitFor(client -> ConfluxMapClient.get().config().reliefAutoRange);
//$$             context.getInput().pressKey(InputConstants.KEY_ESCAPE);
//$$             context.waitFor(client -> MinecraftAccess.screen(client) == map && map.showingRelief());
//$$             context.clickScreenButton("confluxmap.map.tools.view");
//$$             context.clickScreenButton("confluxmap.map.display_mode.terrain");
//$$             context.waitFor(client -> !map.showingRelief());
//$$             context.takeScreenshot("conflux-flat-26-3");
//$$             context.clickScreenButton("confluxmap.map.relief.title");
//$$             context.waitFor(client -> map.showingRelief());
//$$             context.getInput().pressKey(InputConstants.KEY_V);
//$$             context.waitFor(client -> !map.showingRelief() && map.toolPanel.isOpen(FullscreenMapToolPanel.Group.VIEW));
//$$         }
//$$         // A normal seed exercises the same 1x acceptance check across hills, trees and water.
//$$         try (var terrain = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(creator -> {
//$$             creator.setSeed("146008555");
//$$             creator.setWorldType(creator.getNormalPresetList().get(0));
//$$         }).create()) {
//$$             terrain.getServer().runOnServer(s -> s.getPlayerList().setViewDistance(18));
//$$             context.waitFor(client -> ConfluxMapClient.get().mapWorlds().current() != null);
//$$             context.runOnClient(client -> ConfluxMapClient.get().config().reliefDefaultView = true);
//$$             context.setScreen(() -> new FullscreenMapScreen(null));
//$$             var map = context.computeOnClient(client -> (FullscreenMapScreen) MinecraftAccess.screen(client));
//$$             context.waitFor(client -> map.showingRelief() && map.scale == 1.0 && fullscreenDetailed(map), 6000);
//$$             context.takeScreenshot("conflux-relief-natural-1x");
//$$             ReliefViewControlsTest.verify(context, map);
//$$             context.runOnClient(client -> ConfluxMapClient.get().config().reliefDefaultView = false);
//$$         }
//$$     }
//#else
//$$     @Override
//$$     public void runTest(ClientGameTestContext context) {
//$$         try (var fixture = context.worldBuilder().create()) {
//$$             var app = ConfluxMapClient.get();
//$$             context.waitFor(client -> app.mapWorlds().current() != null && app.gameBridge().player().isPresent(), 600);
//$$             var player = context.computeOnClient(client -> app.gameBridge().player().orElseThrow());
//$$             int x = player.blockX(), z = player.blockZ();
//$$             var server = fixture.getServer();
//$$             server.runCommand("gamemode creative @p");
//$$             server.runCommand("fill " + (x-12) + " 131 " + (z-12) + " " + (x+12) + " 131 " + (z+12) + " minecraft:grass_block");
//$$             server.runCommand("tp @p " + (x+.5) + " 132 " + (z+.5));
//$$             var config = app.config();
//$$             boolean animations = config.uiTransitionsEnabled, defaultView = config.reliefDefaultView, caves = config.reliefCaves;
//$$             try {
//$$                 context.runOnClient(client -> {
//$$                     config.uiTransitionsEnabled = false;
//$$                     config.reliefDefaultView = false;
//$$                     config.reliefCaves = false;
//$$                 });
//$$                 context.setScreen(() -> new FullscreenMapScreen(null));
//$$                 var map = context.computeOnClient(client -> (FullscreenMapScreen) MinecraftAccess.screen(client));
//$$                 openReliefView(context, map, x, z);
//$$                 context.waitFor(client -> seesFace(map, x+.5, z+.5, 132, 131), 900);
//$$                 context.takeScreenshot("conflux-relief-portable");
//$$                 context.runOnClient(client -> {
//$$                     map.setScaleForTest(.25);
//$$                     map.rotation.step(1, true);
//$$                 });
//$$                 context.waitTicks(5);
//$$                 context.waitFor(client -> map.rotation.degrees() == 90 && seesFace(map, x+.5, z+.5, 132, 131), 600);
//$$                 var bounds = new cn.net.rms.confluxmap.core.export.MapExportBounds(x-8, z-4, x+7, z+3);
//$$                 context.runOnClient(client -> map.exportRegion(bounds));
//$$                 context.waitFor(client -> MinecraftAccess.screen(client) instanceof ReliefExportScreen page
//$$                     && page.ready() && page.canSubmit(), 900);
//$$                 var page = context.computeOnClient(client -> (ReliefExportScreen) MinecraftAccess.screen(client));
//$$                 context.takeScreenshot("conflux-relief-export");
//$$                 // Exercise the encoder without the submit action copying into the desktop clipboard.
//$$                 context.runOnClient(client -> page.startJob(page.requestFor(bounds)));
//$$                 context.waitFor(client -> page.status().terminal(), 900);
//$$                 var result = context.computeOnClient(client -> page.status());
//$$                 if (result.output() == null) throw new AssertionError("2.5D export failed: " + result);
//$$                 var png = javax.imageio.ImageIO.read(result.output().toFile());
//$$                 if (png == null || png.getWidth() != 4 * bounds.blockHeight() || png.getHeight() == 0)
//$$                     throw new AssertionError("Wrong east-facing PNG dimensions");
//#if MC>=260100
//$$                 context.runOnClient(client -> page.onClose());
//#else
//$$                 context.runOnClient(client -> page.close());
//#endif
//$$                 context.waitFor(client -> MinecraftAccess.screen(client) == map && map.showingRelief());
//$$                 context.runOnClient(client -> MapCacheExportScreen.open(map));
//$$                 context.waitFor(client -> MinecraftAccess.screen(client) instanceof MapCacheExportScreen cache
//$$                     && cache.children().stream().anyMatch(child -> child instanceof net.minecraft.client.gui.widget.ClickableWidget w
//$$                         && w.active && w.getMessage().getString().equals(
//$$                             cn.net.rms.confluxmap.compat.Texts.translatable("confluxmap.cache.begin").getString())), 900);
//$$                 context.clickScreenButton("confluxmap.cache.begin");
//$$                 context.waitFor(client -> MinecraftAccess.screen(client) instanceof MapCacheExportScreen cache
//$$                     && cache.output() != null, 900);
//$$                 var archive = context.computeOnClient(client -> ((MapCacheExportScreen) MinecraftAccess.screen(client)).output());
//$$                 try (var zip = new java.util.zip.ZipFile(archive.toFile());
//$$                      var input = zip.getInputStream(zip.getEntry("manifest.json"))) {
//$$                     var manifest = new com.google.gson.Gson().fromJson(
//$$                         new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8), com.google.gson.JsonObject.class);
//$$                     if (!manifest.get("surface").getAsBoolean() || manifest.get("caves").getAsBoolean()
//$$                         || zip.stream().noneMatch(entry -> entry.getName().endsWith(".cfr"))
//$$                         || zip.stream().anyMatch(entry -> entry.getName().contains("/cave")))
//$$                         throw new AssertionError("Unexpected default cache export: " + manifest);
//$$                 }
//#if MC>=260100
//$$                 context.runOnClient(client -> ((MapCacheExportScreen) MinecraftAccess.screen(client)).onClose());
//#else
//$$                 context.runOnClient(client -> ((MapCacheExportScreen) MinecraftAccess.screen(client)).close());
//#endif
//$$                 context.waitFor(client -> MinecraftAccess.screen(client) == map && map.showingRelief());
//$$                 context.clickScreenButton("confluxmap.map.tools.view");
//$$                 context.clickScreenButton("confluxmap.map.display_mode.terrain");
//$$                 context.waitFor(client -> !map.showingRelief());
//$$             } finally {
//$$                 context.setScreen(() -> null);
//$$                 context.runOnClient(client -> {
//$$                     config.uiTransitionsEnabled = animations;
//$$                     config.reliefDefaultView = defaultView;
//$$                     config.reliefCaves = caves;
//$$                 });
//$$             }
//$$         } catch (java.io.IOException failure) {
//$$             throw new AssertionError("Cannot read exported terrain", failure);
//$$         }
//$$     }
//#endif
//$$ }
//#endif
