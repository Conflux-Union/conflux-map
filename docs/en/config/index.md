---
title: Configuration
---

# Configuration

Every option below is available in the in-game settings screen (`Mod Menu → Conflux Map → Settings`, or the config hotkey). This page is generated from the mod's own translations; entries without a description yet only show their on-screen label.


## fullmap

| Option | Key | Description |
| --- | --- | --- |
| Chunk Grid | `confluxmap.config.fullmap.chunk_grid` | — |
| Chunk Grid Opacity | `confluxmap.config.fullmap.chunk_grid_opacity` | — |
| Load Map From Saved Chunks | `confluxmap.config.fullmap.mca_backfill` | — |

## interface

| Option | Key | Description |
| --- | --- | --- |
| Animation Speed | `confluxmap.config.interface.animation_speed` | — |
| Interface Animations | `confluxmap.config.interface.animations` | — |
| Control Style | `confluxmap.config.interface.control_style` | — |

## layers

| Option | Key | Description |
| --- | --- | --- |
| Fixed Cave Height | `confluxmap.config.layers.cave_slice_y` | — |
| Fixed Nether Height | `confluxmap.config.layers.nether_slice_y` | — |
| Map Layer | `confluxmap.config.layers.override` | Values: Auto, Surface, Overworld Cave / Nether Roof, Configured Fixed Height. |

## map

| Option | Key | Description |
| --- | --- | --- |
| 2.5D Daylight Follows World | `confluxmap.config.map.25d_auto_daylight` | Light the 2.5D map by the world's time of day. Off uses the fixed 2.5D Daylight Hour. |
| 2.5D Daylight Hour | `confluxmap.config.map.25d_daylight_hour` | Time of day the 2.5D map keeps while 2.5D Daylight Follows World is off. |
| Full 3D Free-Orbit Mode | `confluxmap.config.map.25d_full3d` | Use the GPU free-orbit 3D renderer in 2.5D view (right-drag to orbit 360° and tilt pitch). Falls back to Lite 2.5D if no GPU backend is available. |
| Full 3D Far-View Auto-2D | `confluxmap.config.map.25d_full3d_auto_2d` | Continuously level and align North as you zoom out in Full 3D mode, cross-fading seamlessly into 2D tiles at the configured threshold. Turn off to keep GPU Heightfield 3D active at all zoom levels. |
| Full 3D Auto-2D Threshold | `confluxmap.config.map.25d_full3d_auto_2d_threshold` | Zoom scale (blocks/px) where Full 3D finishes leveling into 2D tiles. Continuous auto-leveling begins at 25% of this threshold; raise it to view larger areas in 3D. |
| Remember Manual 3D Orbit | `confluxmap.config.map.25d_full3d_remember_orbit` | When on, manual yaw and pitch rotations are preserved across Auto-2D zoom cycles and map reopens. When off, zooming out to 2D and back into 3D always resets to the default 3D viewing angle. |
| Unexplored 2.5D Terrain | `confluxmap.config.map.25d_prediction` | — |
| 2.5D Terrain Detail | `confluxmap.config.map.25d_quality` | Surface layers kept per chunk for the 2.5D view. Deeper tiers keep more stacked surfaces such as cave floors and the ground under trees, and read further below the surface. Changing the tier re-reads the loaded chunks. |
| 2.5D Shadows | `confluxmap.config.map.25d_shadows` | Soft shadows, ambient occlusion, warm night glow and light glinting off water on the 2.5D map. |
| Show Nether Ceiling Bedrock Thickness | `confluxmap.config.map.bedrock_thickness_shading` | — |
| Map Color Style | `confluxmap.config.map.color_style` | — |
| Cycle Dimension Key | `confluxmap.config.map.dimension_key` | Click, then press a key to cycle dimensions while the world map is open. Press Esc to unbind. |
| Reset Cycle Dimension Key | `confluxmap.config.map.dimension_key_reset` | — |
| Dynamic Lighting | `confluxmap.config.map.dynamic_lighting` | — |
| Real Map Coverage Style | `confluxmap.config.map.loaded_range_style` | — |
| Highlight Real Map Coverage | `confluxmap.config.map.loaded_range_visible` | — |
| Maximum Zoom | `confluxmap.config.map.max_zoom` | — |
| Minimum Zoom | `confluxmap.config.map.min_zoom` | — |
| Photo pan and rotation | `confluxmap.config.map.photo_gestures` | — |
| Map photos | `confluxmap.config.map.photos` | — |
| Map Quality | `confluxmap.config.map.quality` | — |
| Show screenshots on map | `confluxmap.config.map.screenshots` | — |
| Prediction and Blank Area Brightness | `confluxmap.config.map.unloaded_brightness` | 100% keeps the original brightness. 0% is fully dark. Real terrain stays at its original brightness. |
| Void Color | `confluxmap.config.map.void_color` | — |
| Show photos at waypoints | `confluxmap.config.map.waypoint_photos` | — |

## minimap

| Option | Key | Description |
| --- | --- | --- |
| Show Minimap Annotations | `confluxmap.config.minimap.annotations` | — |
| Background Opacity | `confluxmap.config.minimap.background_opacity` | — |
| Minimap | `confluxmap.config.minimap.enabled` | — |
| Avoid HUD Overlap | `confluxmap.config.minimap.hud_avoidance` | — |
| Adjust Minimap Position... | `confluxmap.config.minimap.position` | — |
| Rotate With Player | `confluxmap.config.minimap.rotate` | — |
| Shape | `confluxmap.config.minimap.shape` | Values: Circle, Square. |
| Show Biome | `confluxmap.config.minimap.show_biome` | — |
| Show Coordinates | `confluxmap.config.minimap.show_coordinates` | — |
| Show Layer Label | `confluxmap.config.minimap.show_layer_label` | — |
| Size | `confluxmap.config.minimap.size` | — |
| Zoom | `confluxmap.config.minimap.zoom` | — |

## performance

| Option | Key | Description |
| --- | --- | --- |
| Loaded Map Area | `confluxmap.config.performance.gpu_tile_cache_limit` | — |
| Live Recapture Interval | `confluxmap.config.performance.recapture_holdoff` | — |
| Map Update Speed | `confluxmap.config.performance.snapshot_budget` | — |
| Check for Updates on Launch | `confluxmap.config.performance.update_check` | — |
| Worker Thread Count | `confluxmap.config.performance.worker_thread_count` | — |
| Worker Threads | `confluxmap.config.performance.worker_threads` | Sizes each of the two worker pools (map tiles and background jobs). Applies the next time the game starts. |

## player_marker

| Option | Key | Description |
| --- | --- | --- |
| Player Marker | `confluxmap.config.player_marker.style` | — |

## player_trail

| Option | Key | Description |
| --- | --- | --- |
| Trail Dot Size | `confluxmap.config.player_trail.dot_size` | — |
| Trail Duration | `confluxmap.config.player_trail.duration` | — |
| Player Trail | `confluxmap.config.player_trail.enabled` | — |

## portals

| Option | Key | Description |
| --- | --- | --- |
| Portal Chunk Highlight | `confluxmap.config.portals.chunk_highlight` | — |
| Portal Markers | `confluxmap.config.portals.enabled` | — |
| Portal Highlight Color | `confluxmap.config.portals.highlight_color` | — |
| Hide Portal Icons Below Zoom | `confluxmap.config.portals.icon_detail_limit` | — |
| Portal Icon Opacity | `confluxmap.config.portals.icon_opacity` | — |
| Portal Icon Size | `confluxmap.config.portals.icon_size` | — |
| End Portal Icon | `confluxmap.config.portals.icon_texture.end` | Custom icon texture as a resource location, e.g. minecraft:textures/block/crying_obsidian.png (namespace optional). Leave empty for the built-in icon; a texture no loaded pack provides falls back to the built-in one. |
| End Gateway Icon | `confluxmap.config.portals.icon_texture.gateway` | Custom icon texture as a resource location, e.g. minecraft:textures/block/crying_obsidian.png (namespace optional). Leave empty for the built-in icon; a texture no loaded pack provides falls back to the built-in one. |
| Nether Portal Icon | `confluxmap.config.portals.icon_texture.nether` | Custom icon texture as a resource location, e.g. minecraft:textures/block/crying_obsidian.png (namespace optional). Leave empty for the built-in icon; a texture no loaded pack provides falls back to the built-in one. |
| Portal Icons | `confluxmap.config.portals.show_icons` | — |

## prediction

| Option | Key | Description |
| --- | --- | --- |
| Prediction Backend | `confluxmap.config.prediction.backend` | Values: AUTO (default; measures once and serves the faster side), CPU, GPU (falls back to CPU). |
| Map Update Delay | `confluxmap.config.prediction.debounce` | — |
| Map Autofill | `confluxmap.config.prediction.enabled` | — |
| Configure Local Seed | `confluxmap.config.prediction.manual_seed` | — |
| Improve Autofill with Server Map | `confluxmap.config.prediction.network_sync` | — |
| Show Possible Structures | `confluxmap.config.prediction.show_structures` | — |
| Structure Icon Border | `confluxmap.config.prediction.structure_border_enabled` | — |
| Structure Border Thickness | `confluxmap.config.prediction.structure_border_thickness` | — |
| Candidate Structure Border Color | `confluxmap.config.prediction.structure_candidate_border_color` | — |
| Hide Structure Icons Below Zoom | `confluxmap.config.prediction.structure_icon_detail_limit` | — |
| Structure Icon Size | `confluxmap.config.prediction.structure_icon_size` | — |
| Verified Structure Border Color | `confluxmap.config.prediction.structure_verified_border_color` | — |
| Autofill Area | `confluxmap.config.prediction.view_mode` | Values: Everywhere, Generated Only, Off (Explored Only). |

## radar

| Option | Key | Description |
| --- | --- | --- |
| Always Show Names on Minimap | `confluxmap.config.radar.always_show_player_names` | — |
| Default Display | `confluxmap.config.radar.display_mode` | — |
| Radar | `confluxmap.config.radar.enabled` | — |
| Manage Entity Visibility... | `confluxmap.config.radar.entity_visibility` | — |
| Outline Thickness | `confluxmap.config.radar.icon_outline_thickness` | — |
| Radar Icon Size | `confluxmap.config.radar.icon_size` | — |
| Radar Target Limit | `confluxmap.config.radar.max_entities` | — |
| Cross-dimension Highlight Memory | `confluxmap.config.radar.player_highlight_ghost_duration` | — |
| Radar Icon Outline | `confluxmap.config.radar.player_icon_outline` | — |
| Show Hostile Mobs | `confluxmap.config.radar.show_hostile` | — |
| Show Items and Other Entities | `confluxmap.config.radar.show_other` | — |
| Show Friendly Mobs | `confluxmap.config.radar.show_passive` | — |
| Show Player Names | `confluxmap.config.radar.show_player_names` | — |
| Show Players | `confluxmap.config.radar.show_players` | — |

## waypoints

| Option | Key | Description |
| --- | --- | --- |
| Waypoint Beams | `confluxmap.config.waypoints.beams_enabled` | — |
| Saved Death Waypoints | `confluxmap.config.waypoints.death_points_kept` | — |
| Off-screen Waypoint Indicators | `confluxmap.config.waypoints.edge_indicators` | — |
| Show Highlight Across Dimensions | `confluxmap.config.waypoints.highlight_cross_dimension` | — |
| Other Waypoint Opacity During Highlight | `confluxmap.config.waypoints.highlight_dim_opacity` | — |
| In-World Waypoint Label Opacity | `confluxmap.config.waypoints.label_opacity` | — |
| Label Size | `confluxmap.config.waypoints.label_scale` | — |
| Waypoint Labels | `confluxmap.config.waypoints.labels_enabled` | — |
| Waypoint List Dimensions | `confluxmap.config.waypoints.list_default_dimension` | — |
| Waypoint List Opening Tab | `confluxmap.config.waypoints.list_default_tab` | — |
| Waypoint Map Icon Size | `confluxmap.config.waypoints.map_icon_size` | — |
| Waypoint Visibility Distance | `confluxmap.config.waypoints.render_distance` | — |
| Show Same-Seed World Waypoints | `confluxmap.config.waypoints.show_cross_world` | — |
| Show Local Waypoints | `confluxmap.config.waypoints.show_local` | — |
| Show Shared Waypoints | `confluxmap.config.waypoints.show_shared` | — |
| Close Map After Teleport | `confluxmap.config.waypoints.teleport_close_map` | — |
| Customize Teleport Command | `confluxmap.config.waypoints.teleport_command` | — |
