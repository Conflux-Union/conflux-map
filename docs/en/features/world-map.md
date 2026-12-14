---
title: World map
---

# World map

Press `M` to open the fullscreen world map for browsing explored terrain, predicted terrain, and map markers.

On Fabric 26.3, open **View → 2.5D** from any display mode on the live Overworld surface map, or press `V`. The first visit starts at **1×**. The detail range follows the window size, zoom and projected terrain heights. Loaded chunks progressively show block models and resource-pack textures from the map center outwards. Previously mapped, unloaded areas use saved surface heights. Unexplored areas remain blank. Drag to pan and scroll to zoom. Press `V` again to restore the previous flat view and zoom.

Each dimension remembers the last view during the current session. Flat views and 2.5D keep separate zoom levels. Reopening the map centers it on the player with the tools collapsed and no selection. Leaving the world clears this memory.

In 26.3, click the rotation button above the settings gear in Terrain, Biomes, Chunk Load State or 2.5D. Drag horizontally with the right mouse button. The compass shows the bearing and gently snaps within 2.5° of north, east, south or west. Release at a cardinal bearing in 2.5D to redraw terrain and buildings from that direction. Turn rotation off to return to north up.

In **Settings → Minimap**, **Follow world map 2.5D mode** is on by default. The minimap switches to 2.5D or flat mode with the world map. Turn off following to choose **Use 2.5D on the minimap** independently. The minimap keeps its own zoom and player rotation settings.

On the 26.3 world map, **Q / E** turn 90° left or right and **R** cycles the dimensions of the current world. **U** opens waypoints and **comma** opens settings. Return to keep browsing the map. Text entry takes priority over map shortcuts.

Choose **Hotkey Settings** at the bottom of CM settings to open MaLiLib’s CM hotkeys or, without MaLiLib, Minecraft’s controls. Gameplay and the world map share these bindings. Turning and cycling dimensions only work on the world map, so Q and E still drop items and open the inventory in gameplay. Press M once to open the map, then release and press it again to close.

Hover over a map setting to see its default. Right-click to reset and right-click again to undo before closing the screen.

Choose quality independently in **Settings → Map → 2.5D view → Map quality** and **Settings → Minimap**. New configurations default to **Low**. High stays High, the old Low becomes Medium, and Balanced and Lightweight become Low. Low blends detailed terrain into the surface near the center, up to 12 chunks on the world map and 6 on the minimap, or your configured range if smaller. High and Medium temporarily use Low while right-dragging to rotate the surface and return to your chosen quality on release. Caves and roofed dimensions keep their block renderer.

Right-click to open the location menu on release. Right-drag to select whole chunks, or use **Shift + right-drag** while rotating. The hint below the compass disappears after three seconds. Hover over the rotation button to show it again. Release to open the actions menu and keep the selection and its dimensions visible.

Under **Settings → Map**, choose the selection border and fill colors for flat maps, 2.5D and PNG selection. To restore the defaults, enter `#66CCFF` for the border and `#3399FF` for the fill. The fill remains translucent.

Choose **Export as PNG** in either view. Edit the X and Z coordinates of each corner or select the area again on the map. Choose the image quality and whether to include drawings. Check the pixel dimensions and file size estimate, then choose **Export**.

2.5D keeps the current bearing. Quality **1** uses the native four pixels per block. **1/2, 1/4, 1/8 and 1/16** scale that image down. The preview updates automatically and appears below the form when space permits. The dimensions update once the terrain height is known. Drawings follow the terrain. The background is transparent, and markers, entities and controls are omitted. Empty selections produce no file. For oversized selections, lower the resolution or shrink the selection.

## Map cache in 26.3

In **Settings → Map → 2.5D view**, choose which of the four cardinal directions to save. Only north is saved by default. Unchecked directions temporarily render loaded terrain. Filling from a singleplayer save runs only for directions selected for storage. Unchecking a direction leaves existing files intact.

While in a world, open **Settings → Map → Export map cache (ZIP)**. Select dimensions and either or both view types. The ZIP preserves the directory structure of existing map caches for each dimension, including previously saved directions. World saves and waypoints are excluded. ZIP and PNG files go to `confluxmap/exports` in the game directory.

2.5D uses the world map's radar settings and positions icons at each entity's elevation. Clicks and selections follow visible blocks. In blank areas such as the End void, the map uses its reference plane for X/Z so you can still select chunks and open the teleport menu. Teleporting requires the usual permissions. Over the void it normally keeps your previous height and creates no platform. Hidden caves remain unavailable when explored-only mode is on.

Under **Settings → Map → 2.5D view**, you can find the original author and source URL, make this the default view, choose High, Medium or Low quality, and toggle terrain outlines and rounded exploration edges. Turn off automatic detail range to choose a radius of 4–24 chunks around the map center. The initial manual radius is 12 chunks, covering 25×25 chunks.

Hover over the 2.5D view icon to see the original mod credit. The renderer was ported and adapted from [Diorama](https://github.com/SunkenInTime/diorama) by Dara Adedeji (SunkenInTime) under the MIT license. [Upstream revision](https://github.com/SunkenInTime/diorama/tree/06f49d38c57a32531b15d2a8ca944658e3593224)

## Navigation & Interaction

- **Zoom & Pan**: Continuous zoom centered on the cursor, smooth panning, and an adjustable zoom range — the minimum zoom limit can be set between 80% and 200% of its 0.015625x default, and the maximum zoom limit between 20% and 200% of its 8x default (hover either slider to see the original limit).
- **Seamless Zooming**: While the tiles for the new zoom level are being prepared, the map shows the data it already holds for that area — the coarser picture when zooming in, the finer tiles already drawn pieced together when zooming out — and sharpens as the exact tiles arrive.
- **Coordinate Jump**: Enter `X`/`Z` coordinates (within ±30,000,000) and jump there while the background map stays visible.
- **Dynamic Lighting**: Map lighting follows the vanilla brightness setting, in-game time of day, and nearby block light.
- **In-Place Restyle**: Appearance and lighting changes — **Map Color Style**, **Void Color**, the vanilla brightness setting, and the in-game time of day — re-colour the map where it stands: the old picture stays until each tile's restyled version is ready; nothing is cleared first.
- **Context Menu**: Right-click anywhere on the map to create a waypoint or share coordinates; teleportation (including cross-dimension targets) is offered when permitted by the server.

## Layers & Height Views

The world map provides three layers — **map**, **biome**, and **load level** — and you can press `Y` to cycle height views:

| Dimension / Layer | Description |
|---|---|
| **Overworld** | Surface, current-cave, and fixed-height views |
| **Nether** | Current-level, bedrock-roof, and below-bedrock views |
| **The End** | Void-adapted background |
| **Load-level layer** | Status bands or exact levels — from the server companion in multiplayer, or from the built-in server in singleplayer; the active height is labeled on the map |

## Marker Toggles & Views

- **Waypoints & Structures**: Toggle structure icons, nether portals, end gateways, and map screenshots independently. Waypoint photos get a map entry when **Show photos at waypoints** is on (see [Waypoints](waypoints.md)).
- **View**: Toggle the real-map coverage highlight, the chunk grid, and the load-level layer. Right-click and drag a box on the map to show the chunk grid temporarily.

!!! tip "Real Map Coverage"
    The coverage highlight marks terrain the client has actually seen — predicted terrain never counts as covered. Choose **Dim Prediction and Blank Areas** or a **white solid-and-dashed outline**, and dim the unexplored underlay further with **Prediction and Blank Area Brightness** (0–100%); real terrain always keeps its own brightness.

---

See also: [Autofill & prediction](autofill-prediction.md) · [Waypoints](waypoints.md) · [Drawings & export](drawings-export.md)
