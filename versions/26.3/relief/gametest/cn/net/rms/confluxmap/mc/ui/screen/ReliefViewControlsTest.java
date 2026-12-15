package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.compat.MouseButtons;
import cn.net.rms.confluxmap.compat.Texts;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.components.AbstractWidget;

/** Exercise the same screen positions a player clicks, including the animated flyout. */
final class ReliefViewControlsTest {
    private record Slot(int x, int y) {
        void click(ClientGameTestContext context) {
            int scale = context.computeOnClient(client -> client.getWindow().getGuiScale());
            context.getInput().setCursorPos(x * scale, y * scale);
            context.getInput().pressMouse(MouseButtons.LEFT);
            context.waitTick();
        }
    }

    private static AbstractWidget shortcut(FullscreenMapScreen map, String key) {
        String label = Texts.translatable("confluxmap.map." + key).getString();
        for (var child : map.children()) {
            if (child instanceof AbstractWidget button && button.visible && button.getMessage().getString().equals(label)) {
                return button;
            }
        }
        throw new AssertionError("Missing view shortcut: " + key);
    }

    private static Slot slot(FullscreenMapScreen map, String key) {
        var button = shortcut(map, key);
        return new Slot(button.getX() + button.getWidth() / 2, button.getY() + button.getHeight() / 2);
    }

    static void verify(ClientGameTestContext context, FullscreenMapScreen map) {
        var cfg = ConfluxMapClient.get().config();
        boolean transitions = cfg.uiTransitionsEnabled;
        try {
            context.runOnClient(client -> cfg.uiTransitionsEnabled = true);
            var view = context.computeOnClient(client -> slot(map, "tools.view"));
            view.click(context);
            context.waitFor(client -> map.toolPanel.isOpen(FullscreenMapToolPanel.Group.VIEW)
                && !map.toolPanel.revealAnimating());
            var terrain = context.computeOnClient(client -> slot(map, "display_mode.terrain"));
            var biome = context.computeOnClient(client -> slot(map, "display_mode.biome"));
            var load = context.computeOnClient(client -> slot(map, "display_mode.chunk_load_state"));
            var relief = context.computeOnClient(client -> slot(map, "relief.title"));
            var caves = context.computeOnClient(client -> slot(map, "relief.caves"));
            var grid = context.computeOnClient(client -> slot(map, "chunk_grid"));
            var range = context.computeOnClient(client -> slot(map, "loaded_range"));
            context.takeScreenshot("view-shortcuts-start");
            terrain.click(context);
            context.waitFor(client -> !map.showingRelief() && !map.biomeMode());
            context.takeScreenshot("view-shortcuts-terrain");
            context.runOnClient(client -> {
                if (!grid.equals(slot(map, "chunk_grid")) || !range.equals(slot(map, "loaded_range"))
                    || !caves.equals(slot(map, "relief.caves")) || shortcut(map, "relief.caves").active
                    || !shortcut(map, "chunk_grid").active || !shortcut(map, "loaded_range").active) {
                    throw new AssertionError("Flat and relief toggles exchanged positions or actions");
                }
            });
            load.click(context);
            context.waitFor(client -> map.loadStateMode() && map.loadStateOverlay.hasDetailButton());
            ReliefInteractionTest.flatRotation(context, map, "load-state");
            biome.click(context);
            context.waitFor(client -> map.biomeMode());
            ReliefInteractionTest.flatRotation(context, map, "biome");
            var eye = context.computeOnClient(client -> shortcut(map, "tools.view"));
            context.waitTicks(3);
            context.runOnClient(client -> {
                if (map.loadStateOverlay.hasDetailButton() || eye != shortcut(map, "tools.view")) {
                    throw new AssertionError("Leaving load levels kept rebuilding the view panel");
                }
            });
            context.takeScreenshot("view-shortcuts-biome");
            relief.click(context);
            context.waitFor(client -> map.showingRelief());
            context.takeScreenshot("view-shortcuts-relief");
            context.runOnClient(client -> {
                if (!map.toolPanel.isOpen(FullscreenMapToolPanel.Group.VIEW)) {
                    throw new AssertionError("Clicking the 2.5D shortcut collapsed the view panel");
                }
                if (!terrain.equals(slot(map, "display_mode.terrain")) || !biome.equals(slot(map, "display_mode.biome"))
                    || !relief.equals(slot(map, "relief.title")) || !load.equals(slot(map, "display_mode.chunk_load_state"))
                    || shortcut(map, "chunk_grid").active || shortcut(map, "loaded_range").active) {
                    throw new AssertionError("View shortcuts moved after switching modes");
                }
            });
            boolean originalGrid = cfg.fullmapChunkGrid;
            boolean originalCaves = cfg.reliefCaves;
            grid.click(context);
            context.runOnClient(client -> {
                if (cfg.fullmapChunkGrid != originalGrid || cfg.reliefCaves != originalCaves || map.locationMenu.isOpen())
                    throw new AssertionError("Inactive shortcut forwarded a click");
            });
            caves.click(context);
            context.waitFor(client -> cfg.reliefCaves != originalCaves);
            caves.click(context);
            context.waitFor(client -> cfg.reliefCaves == originalCaves);
            relief.click(context);
            context.waitFor(client -> map.showingRelief() && map.toolPanel.isOpen(FullscreenMapToolPanel.Group.VIEW));
            context.getInput().pressKey(InputConstants.KEY_V);
            context.waitFor(client -> map.biomeMode() && map.toolPanel.isOpen(FullscreenMapToolPanel.Group.VIEW));
            terrain.click(context);
            context.waitFor(client -> !map.biomeMode() && !map.showingRelief());
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);
            context.waitFor(client -> map.toolPanel.openGroup() == null && map.toolPanel.retiring() == null);
            context.getInput().pressKey(InputConstants.KEY_V);
            context.waitFor(client -> map.showingRelief() && map.toolPanel.openGroup() == null);
            var waypoints = context.computeOnClient(client -> slot(map, "tools.waypoints"));
            waypoints.click(context);
            context.waitFor(client -> map.toolPanel.isOpen(FullscreenMapToolPanel.Group.WAYPOINTS)
                && !map.toolPanel.revealAnimating());
            // The first waypoint toggle sits in the flyout column on its group's row.
            var local = new Slot(relief.x(), waypoints.y());
            boolean visible = cfg.localWaypointsVisible;
            local.click(context);
            context.waitFor(client -> cfg.localWaypointsVisible != visible);
            local.click(context);
            context.waitFor(client -> cfg.localWaypointsVisible == visible);
            context.computeOnClient(client -> slot(map, "tools.actions")).click(context);
            context.waitFor(client -> map.toolPanel.isOpen(FullscreenMapToolPanel.Group.ACTIONS)
                && !map.toolPanel.revealAnimating() && map.toolPanel.retiring() == null);
            context.runOnClient(client -> {
                if (!shortcut(map, "search").active || shortcut(map, "tools.drawing").active || !map.showingRelief())
                    throw new AssertionError("2.5D must keep search available but guard flat-map drawing");
            });
            context.takeScreenshot("view-shortcuts-actions");
            ReliefInteractionTest.verify(context, map);
        } finally {
            context.runOnClient(client -> cfg.uiTransitionsEnabled = transitions);
        }
    }
}
