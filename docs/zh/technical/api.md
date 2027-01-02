---
title: 公共 API
---

# Conflux Map 客户端 API

Conflux Map 为第三方模组提供客户端公共 API，涵盖路径点、共享路径点、地图数据查询、自定义地图标记、自定义图片图标、推送式动态位置源、多边形区域叠层、外部地形按区块写入、界面/传送动作与生命周期事件。在模组处于 0.x 阶段期间，API 仍为**实验性（experimental）** —— `cn.net.rms.confluxmap.api` 下的全部顶层公开类型均标注了 `@ApiStatus.Experimental`，在正式声明稳定之前，次版本间接口可能发生变更。

单个发布制品即可覆盖**所有受支持的 Minecraft 版本**（1.17.1 至 26.x 系列）。API 刻意不引入任何 Minecraft 类：坐标为普通 `double` / `int`，维度为资源 ID 字符串（如 `"minecraft:the_nether"`），图标为物品 ID 字符串（如 `"minecraft:red_banner"`）。无需任何重映射，同一份依赖可直接用于所有受支持版本。

## 引入依赖

API JAR 通过 JitPack 发布：

```groovy
repositories {
    maven { url = 'https://jitpack.io' }
}

dependencies {
    compileOnly 'com.github.Conflux-Union.conflux-map:api:<tag>'
}
```

将 `<tag>` 替换为目标 Conflux Map 版本标签（例如 `v0.2.0`）。请使用 `compileOnly`：运行时实现由 Conflux Map 模组本体提供。在你的 `fabric.mod.json` 中将模组声明为 `depends`，以确保玩家安装：

```json
"depends": {
  "confluxmap": "*"
}
```

## 入口点（Entrypoint）

在 `fabric.mod.json` 中通过 `confluxmap` 入口点声明插件：

```json
"entrypoints": {
  "confluxmap": [ "com.example.ExamplePlugin" ]
}
```

```java
public final class ExamplePlugin implements ConfluxMapPlugin {
    @Override
    public void onConfluxMapInitialize(ConfluxMapApi api) {
        api.events().sessionStarted().register(event ->
            System.out.println("joined " + event.worldId())
        );
    }
}
```

当 Conflux Map 全部客户端服务启动完成后，模组会在客户端主线程依次调用所有声明的插件。单个插件抛出异常时仅记录日志并跳过，不会阻塞其他插件加载。如果不使用入口点，也可以通过 `ConfluxMapApi.instance()` 延迟获取实例；在客户端初始化完成前及客户端关闭后该方法返回空 `Optional`。

## 线程模型、空值与暴露面契约

- **读取类方法**返回不可变快照，可在任意线程安全调用。
- **写入类方法**返回 `CompletableFuture`，在非主线程调用时自动切回客户端主线程执行；若已在主线程调用则同步完成。
- **事件**在客户端主线程触发。监听器不得抛出异常 —— 任意监听器抛异常会中断该次事件的后续通知。
- 及时注销已注册资源：`EventRegistration` 实现了 `AutoCloseable`，请在模组停用时调用 `close()`（重复关闭为空操作）。
- **空值契约**：`cn.net.rms.confluxmap.api` 中所有参数、返回值与 record 组件默认均为**非空**，仅当显式标注 `@Nullable`（`cn.net.rms.confluxmap.api.Nullable`，零依赖运行时注解）时允许为 `null`。
- **只读控制面**：第三方代码只能订阅事件（`Event#register`）并关闭自己的注册句柄（`EventRegistration#close`），无法主动触发模组事件、安装或卸载 `ConfluxMapApi` 单例，也无法自行构造可变请求负载（`WaypointListOpening`、`TeleportLandingResolve`）。

## 路径点

```java
WaypointApi waypoints = api.waypoints();

waypoints.list().forEach(w ->
    System.out.println(w.name() + " @ " + w.dimensionId() + " " + w.x() + "," + w.y() + "," + w.z())
);

// 未填写的坐标与维度字段默认回退到玩家当前视角位置与维度。
waypoints.add(WaypointApi.WaypointEdit.builder()
        .name("Quest goal")
        .colorArgb(0xFF2ECC71)
        .iconItemId("minecraft:gold_ingot")
        .build())
    .thenAccept(mutation -> {
        if (mutation.result() == WaypointApi.WaypointMutation.Result.APPLIED) {
            UUID id = mutation.waypoint().id();
        }
    });

// 更新：null 字段保留原值。
waypoints.update(id, WaypointApi.WaypointEdit.builder().name("Renamed").build());

api.events().waypointsChanged().register(event ->
    event.waypoints().forEach(w -> redraw(w))
);
```

默认路径点集（分组）的名称为空字符串 `""`。写入操作会直接持久化到模组自身的路径点文件，并遵守只读视图限制。向 `get` 传入 `null` 返回 `Optional.empty()`；向 `add`、`update` 或 `remove` 传入 `null` 会以 `WaypointMutation.Result.INVALID` 及 `waypoint() == null` 完成。

## 共享路径点

只读访问服务端发布的「共享路径点」目录。列表反映配套服务端最近一次同步的快照；监听 `sharedWaypointsChanged` 可在变更时刷新显示。

```java
SharedWaypointApi shared = api.sharedWaypoints();

SharedWaypointApi.SharedWaypointAccess access = shared.availability();
if (access.enabled() && access.synchronizedSnapshot()) {
    shared.list().forEach(w ->
        System.out.println(w.name() + " by " + w.publisherName() + " @ " + w.dimensionId())
    );
}

api.events().sharedWaypointsChanged().register(event ->
    event.waypoints().forEach(w -> redraw(w))
);
```

`availability()` 返回握手状态：`supported`（服务端支持该协议）、`enabled`（服务端已启用该功能）、`synchronizedSnapshot`（至少已拉取过一次列表）。向 `get` 传入 `null` 返回 `Optional.empty()`。创建、编辑和删除共享路径点暂未纳入公共 API，写入路径仍为模组自带的路径点列表界面。

## 地图数据

查询范围限定在玩家当前会话；当维度参数为 `null` 或与当前活动维度不匹配时返回 `false` / 空值，会话结束后所有查询均返回空。`ApiLayer` 为 `null` 时默认按 `ApiLayer.SURFACE` 处理。

```java
MapDataApi mapData = api.mapData();

String dimension = mapData.currentDimension().orElseThrow();
boolean mapped = mapData.hasExploredChunk(dimension, ApiLayer.SURFACE, chunkX, chunkZ);
OptionalInt surface = mapData.surfaceYAt(dimension, ApiLayer.SURFACE, blockX, blockZ);
Optional<String> biome = mapData.biomeAt(dimension, ApiLayer.SURFACE, blockX, blockZ);
```

预测查询（`predictedBiomeIdAt`、`predictedSurfaceYAt`）读取种子预测底图，仅对全屏地图已经合成过的瓦片返回结果 —— 请先在目标区域打开地图。预测群系 ID 为 **cubiomes** 群系 ID，其规范名称沿用 1.17 时期原版群系名（模组内 `CubiomesBiomeIds` 维护 ID 到名称的映射）。

`snapshotTile` 在工作线程合成一张 256×256 的 ARGB 瓦片（`lod` 0 表示原始 256 方块瓦片，每增加一级覆盖边长翻倍）。模组自身的 PNG 导出即使用该路径。

## 自定义地图标记

注册数据驱动的标记提供者（provider），返回的标记会使用模组的路径点样式同时绘制在小地图与全屏地图上（彩色底板、设置了 `iconItemId` 时绘制物品图标，否则显示 `label` 首字符）。

```java
try (EventRegistration ignored = api.markers().registerProvider("examplemod", () ->
    List.of(new MarkerApi.ApiMarker(
        "reactor-1", "minecraft:overworld", 120, 64, -340, "Reactor", 0xFFE74C3C,
        "minecraft:redstone", true, true, 0
    ))
)) {
    // 注册期间约每半秒刷新一次标记
}
```

模组约每半秒在客户端主线程轮询一次提供者 —— 请确保实现快速返回且不抛异常（抛异常的提供者会在该轮采样中被跳过并记录日志）。超出小地图视野范围的标记会被裁剪，而不会吸附到边缘。

### 标记身份键与提供者归属

- 每条标记的渲染身份键由 `(ownerId, dimensionId, id)` 共同决定，不同提供者即使在同一维度下使用相同的 `id` 也不会发生冲突。单个提供者内部若返回重复的 `(dimensionId, id)`，按后出现者覆盖去重。
- `ownerId` 必须非空且非空白（`provider` 也必须非空），否则 `registerProvider` 抛出 `IllegalArgumentException`。
- **同一个 `ownerId` 同时仅允许存在一个活动提供者**。对已注册的 `ownerId` 重复调用 `registerProvider` 会抛出 `IllegalStateException`。关闭返回的 `EventRegistration` 会注销该提供者、移除其标记，并释放 `ownerId` 供重新注册。若单个模组需要发布多组独立标记，请使用带子命名空间的 `ownerId`（例如 `"mymod:players"`、`"mymod:claims"`）。

### `ApiMarker` 字段空值与回退行为

| 字段 | 可空性 | 为 `null` 或空白时的行为 |
|---|---|---|
| `id` | 非空 | 传入 `null` 在构造时抛出 `NullPointerException`；空白字符串在采样时被跳过。 |
| `dimensionId` | 非空 | 传入 `null` 在构造时抛出 `NullPointerException`；空白字符串在采样时被跳过。 |
| `label` | `@Nullable` | 为 `null` 或空白时显示为 `"?"`（未设置 `iconItemId` 时同样回退为 `"?"`）。 |
| `iconItemId` | `@Nullable` | 为 `null` 或空白时不绘制物品图标，回退为 `label` 的首字符（若 `label` 为 `null` 或空白则为 `"?"`）。 |
| `iconKey` | `@Nullable` | 可选，引用同一 `ownerId` 下通过 `IconApi` 注册的图片图标键；存在时优先于 `iconItemId`，否则回退至 `iconItemId` / `label`。 |

## 自定义图片图标与动态位置源

按 `(ownerId, iconKey)` 注册原始 ARGB 像素图标（最大尺寸 `IconApi.MAX_ICON_SIZE` = 256×256），并可从任意线程主动推送移动中的位置（例如从网页地图同步的远程玩家），无需等待轮询周期：

```java
EventRegistration avatar = api.icons().registerIcon("maplink", "player:alex", 16, 16, argbPixels);

try (PositionApi.PositionSource source = api.positions().registerSource("maplink")) {
    source.publish(List.of(new PositionApi.ApiPosition(
        "alex", "minecraft:overworld", 120.5, 64.0, -340.2,
        "Alex", 90f, 0xFF3498DB, "player:alex", null, true, true, 0
    )));
}
```

- 同一 `(ownerId, id)` 在同一维度下的连续 `publish(...)` 更新会在小地图与全屏地图上做帧间线性插值（跨维度、超长间隔或大距离传送会自动瞬移吸附）。
- 对同一 `(ownerId, iconKey)` 再次调用 `registerIcon` 会原地替换像素；关闭旧的 `EventRegistration` 不会误删新替换的图标。GPU 纹理在渲染线程按需上传，并在注销或客户端关闭时自动释放。
- 静态 `ApiMarker` 与动态 `ApiPosition` 均可通过 `iconKey` 使用已注册的图片图标。`ApiPosition.yawDegrees()` 会被保存并做最短弧插值，目前保留供后续方向指示渲染使用。

## 多边形区域叠层

注册推送式多边形叠层以绘制领地边界或区域范围，支持任意数量内洞、半透明填充色与边框线，同时显示在小地图与全屏地图（2.5D 视图下自动贴地）：

```java
try (OverlayApi.OverlayLayer claims = api.overlays().registerLayer("maplink")) {
    claims.publish(List.of(new OverlayApi.ApiPolygon(
        "town-1", "minecraft:overworld",
        List.of(
            new OverlayApi.Point2D(0, 0), new OverlayApi.Point2D(64, 0),
            new OverlayApi.Point2D(64, 64), new OverlayApi.Point2D(0, 64)
        ),
        List.of(List.of(
            new OverlayApi.Point2D(16, 16), new OverlayApi.Point2D(48, 16),
            new OverlayApi.Point2D(48, 48), new OverlayApi.Point2D(16, 48)
        )),
        0x403498DB, 0xFF3498DB, 2.0f, "Spawn Town", true, true, 0
    )));
}
```

- 带洞三角剖分、包围盒与内部标签锚点均在 `publish(...)` 时预计算，渲染阶段将可见多边形的填充与边框合并为单次 GPU 批处理提交，数百个复杂多边形依然流畅。
- 每个 `ownerId` 同时仅允许存在一个活动叠层（重复注册抛出 `IllegalStateException`）。

## 外部地形写入

按 16×16 区块（索引 `z * 16 + x`，共 256 列）将外部地表颜色与高度以 `IMPORTED` 优先级写入当前世界的地图缓存：

```java
int[] colors = new int[TerrainApi.COLUMNS_PER_CHUNK];
short[] heights = new short[TerrainApi.COLUMNS_PER_CHUNK];
Arrays.fill(colors, 0xFF5D9B47);
Arrays.fill(heights, (short) 64);

api.terrain().writeChunk(new TerrainApi.ExternalTerrainChunk(
    "minecraft:overworld", null, chunkX, chunkZ, colors, heights, null
)).thenAccept(result -> {
    // result.status() == APPLIED, result.acceptedChunks(), result.skippedChunks()
});
```

- 本地采集或扫描的地形（`REAL_SCAN`、`REAL_CACHED`、`REAL_LIVE`）优先级始终高于 `IMPORTED`，永远不会被覆盖。
- `layer` 为 `null` 时自动选择目标维度的默认地表层（`SURFACE`、`NETHER_CEILING` 或 `END`）；`light` 为 `null` 时默认全部列为 `15`。
- 写入的区块复用模组标准 `IMPORTED` 着色管线，目标维度处于活动状态时立即刷新地图瓦片；对于持久化图层（`SURFACE`、`NETHER_CEILING`、`END`），写入结果会随当前世界的区域缓存持久化（亦支持写入同世界的非当前维度磁盘缓存）。

## 动作

```java
api.actions().openFullscreenMap();
api.actions().openWaypointEditor(waypointId);
api.actions().requestTeleport(waypointId).thenAccept(result -> {
    // STARTED, NO_WAYPOINT, NO_SESSION, or FORBIDDEN_BY_SERVER
});
api.actions().setLayerOverride(ActionApi.LayerOverride.UNDERGROUND);
```

界面动作复用快捷键分发路径，因此遵守相同的守卫条件（无会话、已有其他界面打开等）。向 `openWaypointEditor` 传入 `null` 为空操作；向 `requestTeleport` 传入 `null` 以 `TeleportResult.NO_WAYPOINT` 完成；向 `setLayerOverride` 传入 `null` 会设为 `LayerOverride.AUTO`。传送走模组的地面传送路径，遵守配置的命令模板与服务端限制。`layerOverride` 对应配置中的 `AUTO`、`SURFACE`、`UNDERGROUND`；`activeLayer()` 读取当前地图显示的图层（建议在主线程调用）。

## 路径点列表打开默认项

当模组的路径点列表界面创建时（包括通过模组快捷键打开），会触发携带**可变请求负载**的 `waypointListOpening` 事件。监听器可以调整界面初始打开的标签页与维度筛选：

```java
api.events().waypointListOpening().register(opening -> {
    if (opening.openedFromHotkey()) {
        opening.requestTab(ConfluxMapEvents.WaypointListTab.PUBLIC);  // 需满足 sharedWaypointsEnabled()
        opening.requestAllDimensions();
    }
});
```

后注册的监听器覆盖先注册的监听器。当共享路径点不可用时，请求 `PUBLIC` 会保持 `LOCAL`（必要时可先检查 `opening.sharedWaypointsEnabled()`）。`opening.requestedTab()` 标注为 `@Nullable`（在没有监听器调用 `requestTab` 前返回 `null`）。界面会先应用模组自身配置默认值，再触发事件，因此事件中的请求可以覆盖配置默认值。

## 传送落点解析器

地图传送优先依据已采集/采样地形确定落点高度，或在实时会话中先高位落点、待区块加载后再修正。当模组**自身没有落点答案**时（已知虚空列，或非实时会话中浏览的未知列），会触发另一个**可变查询负载**事件 `teleportLandingResolve`。监听器提供一个 Y 坐标后，传送会通过单条命令直接落到该高度：

```java
api.events().teleportLandingResolve().register(resolve -> {
    if (resolve.voidColumn() || isBrowsedArea(resolve.dimensionId())) {
        resolve.setLandingY(128);
    }
});
```

当两阶段策略仍可解析真实地面时（实时会话中的未知列），该事件不会被触发，因此解析器不会覆盖正确的落点。同一解析器也会为原本被禁用的未知高度浏览目标启用地图传送按钮。

## 事件一览

| 事件 | 触发时机 |
|---|---|
| `sessionStarted` / `sessionEnded` | 进入 / 离开世界；切换世界时依次触发 |
| `dimensionChanged` | 同一世界内切换维度 |
| `fullscreenMapOpened` / `fullscreenMapClosed` | 全屏地图界面打开 / 关闭 |
| `waypointsChanged` | 任意路径点变更后，携带完整最新列表 |
| `waypointListOpening` | 路径点列表界面创建时；**可变**请求负载 |
| `sharedWaypointsChanged` | 共享路径点目录变更后，携带完整最新列表 |
| `locationActionPerformed` | 全屏地图位置菜单动作执行后 |
| `teleportLandingResolve` | 传送目标无自带落点高度时；**可变**查询负载 |

仅 `waypointListOpening` 和 `teleportLandingResolve` 为设计上的可变负载，其余事件负载均为不可变快照。

## 版本号与兼容性说明

- API 模块零依赖且不包含任何 Minecraft 导入，请直接使用普通 `compileOnly` 编译（无需 Loom 重映射）。
- 运行时实现由 Conflux Map JAR 提供，切勿将 API 制品 jar-in-jar 打包进你的模组。
- **独立 API 版本号**：API 维护独立的单调递增整数修订号 `ConfluxMapApi.API_VERSION`（当前为 `2`），运行时可通过 `api.apiVersion()` 读取。注意 `ConfluxMapApi.API_VERSION` 为编译期常量（反映你编译所针对的版本），而 `api.apiVersion()` 返回实际安装的 Conflux Map 运行时所实现的版本。它与模组版本号 `api.version()` 解耦，后者仍返回 Conflux Map 模组本身的版本字符串。
- **元数据声明**：模组的 `fabric.mod.json` 在 `custom.confluxmap:api` 下以 JSON 字符串形式声明独立 API 版本号（通过 Fabric Loader 的 `CustomValue.getAsString()` 读取，而非 `getAsNumber()`）：

```json
"custom": {
  "confluxmap:api": {
    "version": "2",
    "state": "experimental"
  }
}
```

可选集成或反射调用的消费者可以直接读取 `custom.confluxmap:api.version`（或调用 `api.apiVersion()`）判断 API 能力，无需再读取字节码按方法名探测。
