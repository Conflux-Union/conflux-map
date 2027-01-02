---
title: Waypoints
---

# Waypoints

Waypoints mark important coordinates in the world and on the map. Press `B` to create one at your current position, `U` to open the list, or `J` to toggle local waypoints.

## Core Features

- **Sets & Management**: Names, colors, and sets; the list supports search, filtering, and batch moving. If you open the **Custom…** color picker while editing a waypoint, applying or canceling the color keeps your other edits. Select **Done** in the editor to save them.
- **Death Points**: Automatically recorded per dimension (5 by default, adjustable from `0` to `50`).
- **In-World Rendering**: Shown as beams, labels, and distances in the world; off-screen waypoints appear as screen-edge indicators with a configurable distance limit.

## Nether travel navigation

1. Right-click an empty spot on the fullscreen map, select **New Marker…**, and switch to the **Travel Node** tab — or click **Add travel node** at the bottom of `U → Travel nodes` to prefill your current position. Check the name, dimension and X/Y/Z coordinates. Click the type button to switch between **Nether portal** and **Bedrock hole**. Holes are only available in the Nether.
2. Travel through a registered, unpaired portal. When the client detects the exit portal, it pairs the entrance with the existing exit or records a new exit. Ordinary portal markers never join the network automatically.
3. Press `U` and open **Travel nodes**. Search by name or coordinates, filter by dimension, or scroll through the list. Use **Locate** to center the map on a node. You can edit or delete a node from its row. Click the pairing button to cycle through available portals in the opposite dimension. Save **Unpaired** to release both ends. Deleting a portal keeps its partner. Automatic pairing skips ambiguous exits and never takes a portal from another pair.
4. Right-click a local or shared waypoint on the map and choose **Navigate here**. The next stop appears in the world and on the minimap, while the fullscreen map renders recorded travel nodes and the planned route legs. Right-click anywhere on the map to **Cancel navigation**. Navigation ends automatically with a chat notice once you reach within 12 horizontal blocks on the same layer and in the same dimension as the destination.

The planner compares direct travel and shortcuts across the Overworld, the Nether below bedrock (Y < 128) and the Nether roof (Y ≥ 128). Only recorded holes connect the two Nether layers directly. Only paired portals connect dimensions. Distances use horizontal straight lines in each dimension (the exit coordinates already account for the 8:1 scale), plus a small transfer penalty per portal (32 blocks) or bedrock hole (12 blocks) so tiny detours do not suggest unnecessary transfers. Ties favor fewer transfers. Guidance updates as you move, change layers or edit nodes.

Routes ignore terrain obstacles, travel speeds and waiting times. Travel nodes stay on your device, separate for each world, even when navigating to a shared waypoint.

## Cross-Dimension & Same-Seed Sharing

- **Overworld ↔ Nether 1:8 Ratio**: Overworld and Nether waypoints are shown in both dimensions using the `1:8` portal coordinate ratio by default (configurable in settings); End waypoints appear only in the End.
- **Same-Seed Worlds**: On servers with multiple sub-worlds sharing one seed, enable "Show Same-Seed World Waypoints" in settings to display waypoints across those worlds (off by default).

## Sharing & One-Click Migration

- **Chat Coordinate Sharing**: Preview coordinates in both Conflux Map and Xaero formats before sending, and import coordinates shared by other players in one click (no server companion required).
- **One-Click Import**: Import waypoints from **Xaero's Minimap** and **VoxelMap** in one click; duplicates are skipped and original files remain untouched.

## Waypoint enhancements

The enhancements add inline favorite stars, custom notes, preset tags, and searchable resource products including modded items (counts abbreviate large numbers as k/m, with the exact value on hover). The waypoint screen opens the native Waypoints settings category. The native list is the default; enable Compact waypoint list in Waypoint enhancements to change only the list area, retaining header and footer positions. The compact grid combines local/public sources and sorts favorites before source preference and distance, with width and height sliders from 30% to 300%. Every enhancement has a switch, including favorites, notes/tags/search, photos, each preview location, compact/combined display, hover actions, source priority, quick publish, browsing memory, the temporary-point hotkey, and unknown-height fallback. Disabling a feature preserves its data. When automatic hover actions are off, right-click a card to open its actions. Its hover panel provides the native edit, visibility, confirmed deletion, share, locate, teleport, and photo actions. Quick publish creates a public copy while preserving the local original and enforcing server permissions and duplicate checks. Browsing state is remembered per world, without restoring selections or pending confirmations.

For a saved waypoint, open **Notes & Tags → Photos** to import or drag in PNG/JPEG files, edit captions, reorder, remove, and zoom. The image viewer supports arrow-key paging, Ctrl + wheel zooming, drag to pan, and right-click rotation in 90° steps saved with the photo; flipping pages saves the caption first. Image operations save immediately, independently of the note draft. Limits are 64 photos per waypoint, 32 MiB and 40 million pixels per image. Owned copies stay in `confluxmap/waypoint-media` on this device, including photos of public waypoints; photos stay private until explicitly selected for publication. Removal unlinks the photo while retaining its owned copy. External originals are never modified. Compact and fullscreen-map hover panels preview the first image. A new, initially unbound temporary-waypoint hotkey places a memory-only waypoint at the player's position. With MaliLib, its legacy binding is imported only when the native action has no stored entry; explicit native bindings, including an empty binding, are preserved.

Photos and screenshots can also appear on the fullscreen map at their positions. Waypoint photos and map screenshots are each set to off, icons only, or thumbnails; screenshots default to off, and in icon mode a waypoint's photo entry appears when you hover the waypoint. Taking a normal vanilla screenshot records where it was taken, and screenshots captured in the same block cluster into one counter.

Legacy halfmasa CM settings and list memory are imported once from `config/halfmasa`, preserving the original files and subsequent native preferences. Disable halfmasa's CM extension master switch before using the port to avoid duplicate handling.

For a saved public waypoint, use **Upload waypoint image** to select up to four photos from its album. When publishing a local waypoint, use **Select web photos** in the confirmation dialog. Operators can preview and approve submissions in **Settings → Server → Review waypoint photos**. The browser displays approved photos when you click the public waypoint.

---

See also: [Shared waypoints](shared-waypoints.md) · [Portal markers](portal-markers.md) · [Keybinds](../reference/keybinds.md)
