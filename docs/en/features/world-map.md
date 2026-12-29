---
title: World map
---

# World map

Press `M` to open the fullscreen world map for browsing explored terrain, predicted terrain, and map markers.

## Navigation & Interaction

- **Keyboard navigation** — Hold `WASD` to pan, `Space` to zoom out or `Shift` to zoom in. Press `R` to cycle dimensions. Move between buttons and dropdown options with `Tab` or `Shift + Tab` and press `Enter` to confirm. Closing the map restores gameplay controls.
- **Rebinding** — Use the MaliLib hotkey screen when installed. Otherwise panning and zooming use Minecraft’s movement, jump and sneak bindings. Rebind dimension cycling in **Conflux Map Settings → Map → Map Controls**; it is a map-only key, not a global vanilla binding. See [Keybinds](../reference/keybinds.md).
- **Zoom & Pan**: Continuous zoom centered on the cursor, smooth panning, and an adjustable zoom range — the minimum zoom limit can be set between 80% and 200% of its 0.015625x default, and the maximum zoom limit between 20% and 200% of its 8x default (hover either slider to see the original limit).
- **Seamless Zooming**: While the tiles for the new zoom level are being prepared, the map shows the data it already holds for that area — the coarser picture when zooming in, the finer tiles already drawn pieced together when zooming out — and sharpens as the exact tiles arrive.
- **Coordinate Jump**: Enter `X`/`Z` coordinates (within ±30,000,000) and jump there while the background map stays visible.
- **Dynamic Lighting**: Map lighting follows the vanilla brightness setting, in-game time of day, and nearby block light.
- **In-Place Restyle**: Appearance and lighting changes — **Map Color Style**, **Void Color**, the vanilla brightness setting, and the in-game time of day — re-colour the map where it stands: the old picture stays until each tile's restyled version is ready; nothing is cleared first.
- **Context Menu & Quick Selection**: Right-click anywhere on the map to create a waypoint or share coordinates; teleportation (including cross-dimension targets) is offered when permitted by the server. Starting a right-drag dismisses an open context menu and immediately begins a fresh chunk-aligned selection; releasing opens the menu with **Export selection (PNG)** at the top.
- **Quick Reset in Settings**: Right-click any supported option in **Conflux Map Settings** to restore its default value, or right-click again to undo the reset.

## Layers & Height Views

The world map provides three layers — **map**, **biome**, and **load level** — and you can press `Y` to cycle height views:

| Dimension / Layer | Description |
|---|---|
| **Overworld** | Surface, current-cave, and fixed-height views |
| **Nether** | Current-level, bedrock-roof, and below-bedrock views |
| **The End** | Void-adapted background |
| **Load-level layer** | Status bands or exact levels — from the server companion in multiplayer, or from the built-in server in singleplayer; the active height is labeled on the map |

## 2.5D view

Turn on **2.5D View** in **View** to draw the map layer as tilted, raised terrain instead of a flat top-down picture. The view applies to the **map** layer: turning it on while **Biomes** is selected switches back to **map**, and it comes back whenever you leave **Biomes**. 2.5D terrain layers begin capturing once you switch into 2.5D view and keep capturing after you close the world map until you return to the world map and switch to another view mode.

A compass sits at the top right, under the scale, in both the flat map and the 2.5D view: a red arrow that always points north, with an `N` at its tip. It turns with the map, so it points up on the flat map and follows the terrain wherever 2.5D has turned it. Press `V` to toggle 2.5D view; in 2.5D, `Q` and `E` turn the terrain 90° counter-clockwise and clockwise, and `Ctrl + R` resets it to face north. The look of the view is set in **Conflux Map Settings → Map → 2.5D** (see [Configuration](../config/index.md)):

- **2.5D Terrain Detail**: how many surface layers each chunk keeps for the view
- **2.5D Shadows**: soft shadows, ambient occlusion, warm night glow and light glinting off water
- **Unexplored 2.5D Terrain**: continues unexplored terrain with seed prediction; needs seed prediction to be available
- **2.5D Daylight Follows World** / **2.5D Daylight Hour**: whether the light follows the world clock or stays at a fixed time

## Marker Toggles & Views

- **Waypoints & Structures**: Toggle structure icons, nether portals, end gateways, and map screenshots independently. Waypoint photos get a map entry when **Show photos at waypoints** is on (see [Waypoints](waypoints.md)).
- **View**: Toggle the real-map coverage highlight, the chunk grid, the load-level layer, and the 2.5D view. Right-click and drag a box on the map to show the chunk grid temporarily.

In **Load Levels**, use **Display** to show both overlays (default), render distance alone, or load levels alone. The cyan outline follows your render distance. Without server load data only the outline is available. Adjust **Load Level Transparency** (0–100%, default 65%) under **Settings → Map** — the chosen transparency applies to both the live overlay and PNG exports (including server-paged tiles), while the grid and render-distance outline thin automatically when zoomed out and the legend keeps full-opacity swatches.

!!! tip "Real Map Coverage"
    The coverage highlight marks terrain the client has actually seen — predicted terrain never counts as covered. Choose **Dim Prediction and Blank Areas** or a **white solid-and-dashed outline**, and dim the unexplored underlay further with **Prediction and Blank Area Brightness** (0–100%); real terrain always keeps its own brightness.

## Chunk performance

Enable **Chunk performance** in **View** and zoom in to read average milliseconds per game tick directly on each chunk. The map updates every 20 ticks. Green changes to yellow at 0.1 ms, orange at 0.5 ms and red at 1 ms. Numbers disappear when they no longer fit. Transparent chunks have no samples. Pan to center the area of interest.

Singleplayer works locally. Multiplayer requires a compatible Fabric companion and permission level 2 or higher. Turning the overlay off, selecting Load Levels, opening Map Timeline, or leaving the map ends the subscription.

## Map timeline

Open **Actions → Map Timeline** and choose **Save Snapshot** to capture explored terrain across all dimensions of the selected world. Each manual save adds a full copy under `confluxmap/snapshots`, so disk usage grows with the number of saved snapshots. Reads and writes run in the background. Only persistent on-disk `.cfr` terrain is captured; predictions, server sync prediction caches, dynamic height slices, and markers are excluded.

Left-click a node to view it. Switching dimensions keeps the selected time. Hover at either end (or scroll the mouse wheel over the timeline bar) to scroll a long timeline. **Play** (available once at least two snapshots are saved) advances one snapshot per second in chronological order up to the latest saved snapshot; press it again to pause. Select the rightmost live node to save again, or click **Back** / press `Esc` to leave the timeline. Right-click a historical node and confirm to permanently delete just that snapshot.

---

See also: [Autofill & prediction](autofill-prediction.md) · [Waypoints](waypoints.md) · [Drawings & export](drawings-export.md)
