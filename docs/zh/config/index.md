---
title: 配置参考
---

# 配置参考

以下选项均可在游戏内设置界面调整(`Mod Menu → Conflux Map → 设置`,或配置快捷键)。本页由模组自身的翻译文件生成;暂无说明的条目仅显示界面标签。


## fullmap

| Option | Key | Description |
| --- | --- | --- |
| 区块网格 | `confluxmap.config.fullmap.chunk_grid` | — |
| 区块网格不透明度 | `confluxmap.config.fullmap.chunk_grid_opacity` | — |
| 从已保存的区块加载地图 | `confluxmap.config.fullmap.mca_backfill` | — |

## interface

| Option | Key | Description |
| --- | --- | --- |
| 动画速度 | `confluxmap.config.interface.animation_speed` | — |
| 界面过渡动画 | `confluxmap.config.interface.animations` | — |
| 控件风格 | `confluxmap.config.interface.control_style` | — |

## layers

| Option | Key | Description |
| --- | --- | --- |
| 洞穴固定高度 | `confluxmap.config.layers.cave_slice_y` | — |
| 下界固定高度 | `confluxmap.config.layers.nether_slice_y` | — |
| 地图图层 | `confluxmap.config.layers.override` | 可选值：自动、地表、主世界洞穴 / 下界顶层、配置的固定高度。 |

## map

| Option | Key | Description |
| --- | --- | --- |
| 2.5D 昼夜跟随世界 | `confluxmap.config.map.25d_auto_daylight` | 2.5D 地图的光照随世界时间变化；关闭后使用固定的「2.5D 光照时刻」。 |
| 2.5D 光照时刻 | `confluxmap.config.map.25d_daylight_hour` | 「2.5D 昼夜跟随世界」关闭时，2.5D 地图固定使用的时刻。 |
| 完整 3D 自由视角模式 | `confluxmap.config.map.25d_full3d` | 在 2.5D 视图下启用 GPU 自由视角 3D 渲染（右键拖动可 360° 旋转与调整俯仰角）。若无可用 GPU 后端则自动回退到轻量 2.5D。 |
| 完整 3D 远景自动切 2D | `confluxmap.config.map.25d_full3d_auto_2d` | 在完整 3D 模式下随缩放拉远连续自动抬平回北，并在达到切换阈值时无缝淡入 2D 瓦片金字塔；关闭后将在所有缩放级别下保持 GPU 高度场 3D 渲染。 |
| 完整 3D 切 2D 缩放阈值 | `confluxmap.config.map.25d_full3d_auto_2d_threshold` | 完整 3D 模式下完全切入 2D 瓦片的缩放比例（格/像素）。地图会从该阈值的 25% 起随滚轮缩放连续抬平回北，调大阈值可在更广范围内保持 3D 视图。 |
| 记录手动旋转 3D 视角 | `confluxmap.config.map.25d_full3d_remember_orbit` | 开启时，缩小进 2D 再放大回 3D 或重新打开地图会恢复上次手动旋转的偏航与俯仰角；关闭后，每次缩小进 2D 再放大回 3D 均会回到默认 3D 观察视角。 |
| 未探索区 2.5D 衔接 | `confluxmap.config.map.25d_prediction` | — |
| 2.5D 地形细节 | `confluxmap.config.map.25d_quality` | 2.5D 视图每个区块保留的地表层层数。档位越高，保留的上下叠层越多（如洞穴地面、树冠下的地面），向下读取的深度也越大。修改后重新读取已加载的区块。 |
| 2.5D 阴影 | `confluxmap.config.map.25d_shadows` | 2.5D 地图上的柔边阴影、AO 暗角、夜间暖光晕与水面波光。 |
| 显示下界顶层基岩厚度 | `confluxmap.config.map.bedrock_thickness_shading` | — |
| 地图颜色风格 | `confluxmap.config.map.color_style` | — |
| 切换维度按键 | `confluxmap.config.map.dimension_key` | 点击后按下按键，即可在世界地图中循环切换维度。按 Esc 解绑。 |
| 恢复默认切换维度按键 | `confluxmap.config.map.dimension_key_reset` | — |
| 动态光照 | `confluxmap.config.map.dynamic_lighting` | — |
| 覆盖范围显示方式 | `confluxmap.config.map.loaded_range_style` | — |
| 真实地图范围高亮 | `confluxmap.config.map.loaded_range_visible` | — |
| 最大缩放倍率 | `confluxmap.config.map.max_zoom` | — |
| 最小缩放倍率 | `confluxmap.config.map.min_zoom` | — |
| 图片拖动与旋转 | `confluxmap.config.map.photo_gestures` | — |
| 地图图片 | `confluxmap.config.map.photos` | — |
| 地图画质等级 | `confluxmap.config.map.quality` | — |
| 地图对应位置显示截图 | `confluxmap.config.map.screenshots` | — |
| 预测及空白区域亮度 | `confluxmap.config.map.unloaded_brightness` | 100% 为原亮度，0% 为全暗。真实地形保持原亮度。 |
| 虚空颜色 | `confluxmap.config.map.void_color` | — |
| 对应路径点显示图片 | `confluxmap.config.map.waypoint_photos` | — |

## minimap

| Option | Key | Description |
| --- | --- | --- |
| 显示小地图标注 | `confluxmap.config.minimap.annotations` | — |
| 背景不透明度 | `confluxmap.config.minimap.background_opacity` | — |
| 小地图 | `confluxmap.config.minimap.enabled` | — |
| 自动避让 HUD | `confluxmap.config.minimap.hud_avoidance` | — |
| 调整小地图位置…… | `confluxmap.config.minimap.position` | — |
| 跟随视角旋转 | `confluxmap.config.minimap.rotate` | — |
| 形状 | `confluxmap.config.minimap.shape` | 可选值：圆形、方形。 |
| 显示生物群系 | `confluxmap.config.minimap.show_biome` | — |
| 显示坐标 | `confluxmap.config.minimap.show_coordinates` | — |
| 显示图层标签 | `confluxmap.config.minimap.show_layer_label` | — |
| 大小 | `confluxmap.config.minimap.size` | — |
| 缩放 | `confluxmap.config.minimap.zoom` | — |

## performance

| Option | Key | Description |
| --- | --- | --- |
| 已加载地图范围 | `confluxmap.config.performance.gpu_tile_cache_limit` | — |
| 动态重采间隔 | `confluxmap.config.performance.recapture_holdoff` | — |
| 地图更新速度 | `confluxmap.config.performance.snapshot_budget` | — |
| 启动时检查更新 | `confluxmap.config.performance.update_check` | — |
| 工作线程数量 | `confluxmap.config.performance.worker_thread_count` | — |
| 工作线程 | `confluxmap.config.performance.worker_threads` | 决定两个工作线程池（地图渲染、后台任务）各自的大小。在下次启动游戏时生效。 |

## player_marker

| Option | Key | Description |
| --- | --- | --- |
| 玩家箭头 | `confluxmap.config.player_marker.style` | — |

## player_trail

| Option | Key | Description |
| --- | --- | --- |
| 足迹红点大小 | `confluxmap.config.player_trail.dot_size` | — |
| 足迹保留时间 | `confluxmap.config.player_trail.duration` | — |
| 显示足迹 | `confluxmap.config.player_trail.enabled` | — |

## portals

| Option | Key | Description |
| --- | --- | --- |
| 传送门区块高亮 | `confluxmap.config.portals.chunk_highlight` | — |
| 传送门标记 | `confluxmap.config.portals.enabled` | — |
| 传送门高亮颜色 | `confluxmap.config.portals.highlight_color` | — |
| 缩放到阈值以下时隐藏传送门图标 | `confluxmap.config.portals.icon_detail_limit` | — |
| 传送门图标不透明度 | `confluxmap.config.portals.icon_opacity` | — |
| 传送门图标大小 | `confluxmap.config.portals.icon_size` | — |
| 末地传送门图标 | `confluxmap.config.portals.icon_texture.end` | 自定义图标纹理的资源路径，例如 minecraft:textures/block/crying_obsidian.png（命名空间可省略）。留空使用内置图标；纹理不存在时回退为内置图标。 |
| 末地折跃门图标 | `confluxmap.config.portals.icon_texture.gateway` | 自定义图标纹理的资源路径，例如 minecraft:textures/block/crying_obsidian.png（命名空间可省略）。留空使用内置图标；纹理不存在时回退为内置图标。 |
| 下界传送门图标 | `confluxmap.config.portals.icon_texture.nether` | 自定义图标纹理的资源路径，例如 minecraft:textures/block/crying_obsidian.png（命名空间可省略）。留空使用内置图标；纹理不存在时回退为内置图标。 |
| 传送门图标 | `confluxmap.config.portals.show_icons` | — |

## prediction

| Option | Key | Description |
| --- | --- | --- |
| 预测后端 | `confluxmap.config.prediction.backend` | 可选值：AUTO（默认，实测一次后选用更快的一方）、CPU、GPU（无显卡时自动回退）。 |
| 地图更新延迟 | `confluxmap.config.prediction.debounce` | — |
| 地图补全 | `confluxmap.config.prediction.enabled` | — |
| 配置本地种子 | `confluxmap.config.prediction.manual_seed` | — |
| 使用服务器地图改善补全 | `confluxmap.config.prediction.network_sync` | — |
| 显示可能存在的结构 | `confluxmap.config.prediction.show_structures` | — |
| 结构图标边框 | `confluxmap.config.prediction.structure_border_enabled` | — |
| 结构边框粗细 | `confluxmap.config.prediction.structure_border_thickness` | — |
| 候选结构边框颜色 | `confluxmap.config.prediction.structure_candidate_border_color` | — |
| 缩放到阈值以下时隐藏结构图标 | `confluxmap.config.prediction.structure_icon_detail_limit` | — |
| 结构图标大小 | `confluxmap.config.prediction.structure_icon_size` | — |
| 已确认结构边框颜色 | `confluxmap.config.prediction.structure_verified_border_color` | — |
| 补全显示范围 | `confluxmap.config.prediction.view_mode` | 可选值：全部区域、仅已生成区域、关闭（仅已探索区域）。 |

## radar

| Option | Key | Description |
| --- | --- | --- |
| 小地图常显玩家名称 | `confluxmap.config.radar.always_show_player_names` | — |
| 默认显示 | `confluxmap.config.radar.display_mode` | — |
| 雷达 | `confluxmap.config.radar.enabled` | — |
| 管理实体显示…… | `confluxmap.config.radar.entity_visibility` | — |
| 描边粗细 | `confluxmap.config.radar.icon_outline_thickness` | — |
| 雷达图标大小 | `confluxmap.config.radar.icon_size` | — |
| 雷达目标数量上限 | `confluxmap.config.radar.max_entities` | — |
| 跨维度高亮记忆时长 | `confluxmap.config.radar.player_highlight_ghost_duration` | — |
| 雷达图标描边 | `confluxmap.config.radar.player_icon_outline` | — |
| 显示敌对生物 | `confluxmap.config.radar.show_hostile` | — |
| 显示掉落物及其他实体 | `confluxmap.config.radar.show_other` | — |
| 显示友善生物 | `confluxmap.config.radar.show_passive` | — |
| 显示玩家名称 | `confluxmap.config.radar.show_player_names` | — |
| 显示玩家 | `confluxmap.config.radar.show_players` | — |

## waypoints

| Option | Key | Description |
| --- | --- | --- |
| 路径点光柱 | `confluxmap.config.waypoints.beams_enabled` | — |
| 保留的死亡点数量 | `confluxmap.config.waypoints.death_points_kept` | — |
| 屏幕外路径点指示器 | `confluxmap.config.waypoints.edge_indicators` | — |
| 跨维度显示高亮位置 | `confluxmap.config.waypoints.highlight_cross_dimension` | — |
| 高亮时其他路径点透明度 | `confluxmap.config.waypoints.highlight_dim_opacity` | — |
| 世界内路径点标签不透明度 | `confluxmap.config.waypoints.label_opacity` | — |
| 标签大小 | `confluxmap.config.waypoints.label_scale` | — |
| 路径点标签 | `confluxmap.config.waypoints.labels_enabled` | — |
| 路径点列表显示维度 | `confluxmap.config.waypoints.list_default_dimension` | — |
| 路径点列表初始标签页 | `confluxmap.config.waypoints.list_default_tab` | — |
| 路径点地图图标大小 | `confluxmap.config.waypoints.map_icon_size` | — |
| 路径点显示距离 | `confluxmap.config.waypoints.render_distance` | — |
| 显示同种子世界路径点 | `confluxmap.config.waypoints.show_cross_world` | — |
| 显示本地路径点 | `confluxmap.config.waypoints.show_local` | — |
| 显示共享路径点 | `confluxmap.config.waypoints.show_shared` | — |
| 传送后关闭地图 | `confluxmap.config.waypoints.teleport_close_map` | — |
| 自定义传送指令 | `confluxmap.config.waypoints.teleport_command` | — |
