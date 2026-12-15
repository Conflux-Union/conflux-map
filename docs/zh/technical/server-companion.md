---
title: 服务端组件(Fabric)
---

# 服务端组件

安装服务端组件后，整个服务器可以共享实时地形校正、公共路径点列表以及内置的浏览器网页地图。

## 安装方式

- **Fabric 服务端**：将对应 Minecraft 版本的 Conflux Map JAR 放入服务端 `mods/` 目录。
- **Paper 服务端**：将 `confluxmap-paper-<version>.jar` 放入 `plugins/` 目录（支持 Paper `1.21.1` 至 `26.4`，详见 [Paper 组件](../technical/paper-companion.md)）。

!!! info "跨版本兼容与同步机制"
    客户端与服务端可以分别独立升级：两侧预测算法一致时采用体积较小的**差分同步**，不一致时自动回退至**完整数据同步**，旧协议客户端始终可以获得基础地图服务。

## 区块耗时采样

[世界地图](../features/world-map.md)的「区块性能」仅向权限等级至少为 2 的玩家开放。Fabric 组件在连接时协商支持情况，并在订阅期间复核权限。Paper 暂不提供此功能。

每位查看者订阅地图中心附近最多 64 × 64 个区块。同一维度共享采样，不主动加载区块。最后一位查看者退出后停止计时。耗时包括区块更新、实体更新（乘客计入载具所在区块）和方块实体更新。全局调度、网络和存盘等工作未分摊到区块，图中数字之和不能代表整服 MSPT。

## 特殊世界生成器支持

运行 [quadra-gen](https://github.com/Fallen-Breath/quadra-gen) 的服务器会被自动识别：安装组件后，预测地图会按其四个象限的世界样式（自然地形、玻璃超平坦、群系虚空、虚空）分别计算，而不是整图按自然地形绘制。单人世界中由 `quadra-gen` 接管世界生成时同样生效。

## 配置文件：`config/confluxmap/server.json`

### 1. 基础、种子与地形同步

| 配置项 | 默认值 / 说明 |
|---|---|
| `enabled` | 服务端组件总开关 |
| `checkForUpdates` | 服务端启动时是否在控制台检查并提示新版本 |
| `shareSeed` | **默认关闭**。开启后种子将对客户端游戏可读，用于群系与结构预测 |
| `allowBiomeMap` | 控制客户端是否允许使用群系图层 |
| `allowStructureSearch` | 控制客户端是否允许使用结构搜索 |
| `shareCorrections` | 将服务端掌握的真实地形发送至客户端，用于修正预测结果 |
| `fullSyncEnabled` | **默认关闭**（需 Fabric 组件）。允许管理员执行 `/confluxmap fullsync` 将当前维度全部已生成区域一次性同步到自己的客户端（`/confluxmap fullsync cancel` 可中止） |
| `shareChunkLoadState` | **默认关闭**。公开服务端保持加载的区块，默认关闭以减少玩家活动与农场位置的暴露 |

### 2. 客户端功能限制与雷达

| 配置项 | 默认值 / 说明 |
|---|---|
| `allowEntityRadar` | **默认开启**。向客户端广播所有在线玩家的实时位置；关闭后位置流停止，客户端实体雷达不可用 |
| `allowMinimap` | **默认开启**。关闭时配合客户端将隐藏 HUD 小地图 |
| `allowWorldMap` | **默认开启**。关闭时配合客户端将禁用全屏世界地图（含导出、标注与标记） |
| `allowWaypoints` | **默认开启**。关闭时配合客户端将禁用本地路径点 |
| `allowPrediction` | **默认开启**。关闭时配合客户端将禁用种子预测图层 |
| `restrictionMessage` | 玩家尝试打开受限功能时显示的纯文本提示；留空则使用客户端语言默认提示（最多保留 256 个 UTF-8 字节） |

!!! note "第三方插件下发限制"
    上述客户端限制仅对配合的客户端生效。第三方服务端插件无需安装 companion，只需按照 [网络协议](../technical/protocol.md) 下发对应限制消息即可。

### 3. 共享路径点与性能统计

- `shareWaypoints`：启用共享路径点列表（默认开启）。
- `allowNonOperatorSharedWaypointManagement`：是否允许普通玩家管理自己发布的条目（默认开启）。
- 每位玩家的流量限制与带宽预算亦在同一配置文件中调整；玩家可在游戏内执行 `/confluxmap performance` 查看当前连接的同步统计。

## 内置网页地图 (`webMap.*`)

组件内置了独立的 HTTP 网页地图，可在浏览器中查看已探索地形、预测地形与共享路径点（浏览端功能见[网页地图](../features/web-map.md)）：

- **默认监听**：`127.0.0.1:8123`，默认开启且不显示玩家位置（由 `sharePlayers` 控制）。
- **公网访问**：如需公开访问，请将其置于保留原始 `Host` 请求头的 HTTPS 反向代理之后。
- **多服共用入口**：`sharedGateway`（默认开启）允许同一主机上的 Fabric 与 Paper 服务端共用一个网页入口；访客通过「切换服务端」下拉框选择实例，`serverDisplayName` 设定本服在列表中显示的名称。
- **隐私隐藏**：玩家可在游戏内执行 `/confluxmap webmap hide` 将自己从网页地图中隐藏，执行 `/confluxmap webmap show` 恢复显示。

### 网页地图选项

| 选项 | 默认 | 说明 |
|---|---|---|
| `enableChat` | 关闭 | 显示网页聊天面板 |
| `allowRelief` | 关闭 | 允许 Fabric 服务器的访客在网页上切换 2.5D 视图。关闭后，在线网页恢复平面视图 |
| `showGameChat` | 开启 | 将游戏聊天转发到网页面板 |
| `allowWebChat` | 关闭 | 允许浏览器向游戏发送消息 |
| `allowPlayerSearch` | 关闭 | 网页中的玩家搜索 |
| `allowWaypointSearch` | 开启 | 网页中的公共路径点搜索 |
| `showWaypointImages` | 开启 | 在网页中显示路径点照片 |
| `waypointImageMode` | `APPROVAL` | 谁可以查看路径点照片：`APPROVAL`（需要审核）、`OP_ONLY`（仅管理员）、`EVERYONE`（所有玩家）、`DISABLED`（关闭） |
| `defaultMode` | `AUTO` | 新访客的默认区域模式：`AUTO`（自动）、`ALL`（全部区域）、`GENERATED`（已生成区域） |

### 游戏内服务端配置

在 Fabric 的「设置 → 服务端配置」中，单人存档主人无需开启作弊即可编辑。多人服务器需要 OP 权限，且服务器须开启 `webMap.allowOperatorClientConfig`。在「网页地图」组开启「允许网页 2.5D 视图」即可向访客提供切换入口。网页地图服务本身有独立的开关。

需要重启的设置单独分组。仅限文件修改的项目会列出 `config/confluxmap/server.json` 中的字段路径，服务端不会把这些值发给设置页。游戏端的 `minRequestIntervalMs` 和网页端的 `webMap.minRequestIntervalMs` 分别保存，网页请求采用两者中较长的间隔。

### 自定义网页标题与图标

在 `server.json` 的 `webMap` 节点中设置：

```json
{
  "webMap": {
    "title": "Conflux Map",
    "favicon": "favicon.png"
  }
}
```

- **图标位置与格式**：`favicon` 仅填写文件名，并将图片放在 `server.json` 同目录（通常为 `config/confluxmap/`）；支持 PNG 与 ICO 格式，最大 **1 MiB**（不支持子路径或网络 URL）。
- **回退与生效**：`title` 留空则使用 `Conflux Map`；`favicon` 留空保持默认无自定义图标行为；图标读取失败会记录警告而不影响地图启动。修改后需重启服务端，图标的浏览器缓存为 5 分钟。该配置仅修改浏览器标签页标题，地图内的 `Conflux Map` 标识保持不变。

---

相关页面：[Paper 组件](../technical/paper-companion.md) · [共享路径点](../features/shared-waypoints.md) · [多服务器数据管理](../features/multi-server.md)
