# Third-Party Notices

Conflux Map is licensed under the **GNU General Public License v3.0** (see
[`LICENSE`](LICENSE)). This file lists the third-party components used to build
or run the mod, and the provenance of anything written by looking at another
project's behavior. No code, identifiers, textures, or other assets from
Dynmap, BlueMap, VoxelMap, or Xaero's mods have been copied into this project.
cubiomes is used deliberately, under its own MIT license, as the seed-prediction
native library (see "Native code" below).

## Diorama surface rendering

The 26.3 angled world map uses a modified port of [Diorama by Dara Adedeji](https://github.com/SunkenInTime/diorama/tree/06f49d38c57a32531b15d2a8ca944658e3593224), distributed under MIT. The pinned sources under `src/main/java/dev/diorama/` include `Projection.java`, `MapStyle.java`, `bake/Lighting.java`, `bake/TileBaker.java`, `Settings.java` and `render/ExportFog.java`. Conflux adapts the default camera and daylight style, voxel shadow traversal, sky visibility, corner occlusion, depth outlines and linear-light colour grading to its own chunk snapshots and textured block models. The fullscreen map settings expose Fancy and Fast lighting, outlines and rounded exploration edges. The edge mask adapts `ExportFog.roundOff` to projected pixels and block picking. The full [copyright and permission notice](common/src/main/resources/META-INF/licenses/diorama.txt) ships in the mod.

The clear-water pass adapts `TileBaker.mixWater` to use the material and distance of the visible floor beneath a water face.

## Build-time dependencies

Fetched by Gradle during the build; neither is bundled inside the output jar.

| Component | License | Role |
|---|---|---|
| [Fabric API](https://github.com/FabricMC/fabric-api) | Apache-2.0 | A separate Fabric Loader mod this project depends on (`modImplementation`), for render / tick / keybind / resource-reload hooks. End users must install it alongside this mod; it ships as its own jar. |
| [preprocessor](https://github.com/ReplayMod/preprocessor) | GPL-3.0 | Gradle plugin (`com.replaymod.preprocess`) that manages the multi-version source layout under `versions/`. Contributes no runtime classes; this repo started from the example-mod template of [Fallen_Breath's fork](https://github.com/Fallen-Breath/preprocessor), since fully replaced, and `settings.gradle` now resolves the plugin from upstream because the fork rejects the unobfuscated 26.1 version node. |

## Paper plugin runtime dependencies

The standalone Paper companion shades these components into `confluxmap-paper` so server
operators install one plugin jar. They are not added to the Fabric client artifacts.

| Component | License | Role |
|---|---|---|
| [querz-nbt](https://github.com/Canary-Prism/querz-nbt) | Apache-2.0 | Parses bounded, decompressed chunk NBT from Anvil region files without loading or generating Bukkit chunks. |
| [lz4-java](https://github.com/lz4/lz4-java) | Apache-2.0 | Reads the LZ4 chunk-compression variant supported by current Anvil files. |

## Shared runtime dependencies

These components are bundled into both the Fabric and Paper server artifacts.

| Component | License | Role |
|---|---|---|
| [NanoHTTPD](https://github.com/NanoHttpd/nanohttpd) | BSD-3-Clause | Serves the optional web-map HTTP assets and binary WebSocket map stream on one configured port. |

## Native code

cubiomes is a git submodule at `native/cubiomes/`; the JNI headers are vendored
at `native/jni/`. Both build the optional seed-prediction library under
`native/`. See [`native/README.md`](native/README.md) and
`native/CUBIOMES_COMMIT` for the pinned commit.

| Component | License | Role |
|---|---|---|
| [cubiomes](https://github.com/Cubitect/cubiomes) by Cubitect | MIT | Git submodule at `native/cubiomes/` pointing to this project's fork [`Conflux-Union/cubiomes`](https://github.com/Conflux-Union/cubiomes), pinned to commit `ee42600`. Compiled with this project's own `native/shim/confluxnative.c` into committed JNI libraries under `native/prebuilt/<target>/`, and with `native/web/confluxpredict.c` into the committed browser WASM predictor. Both are bundled in the jar so prediction does not require a C toolchain at runtime. |
| cubiomes loot library by ScriptLine | MIT | Vendored inside the cubiomes submodule at `native/cubiomes/loot/` (hand-written roll machinery plus the generated per-version loot table implementations under `loot/loot_tables/`); its license text is kept at `native/cubiomes/loot/LICENSE_loot_library.h.txt`. It compiles into the committed JNI libraries alongside cubiomes and rolls the chest contents behind the loot preview. |
| OpenJDK JNI headers (`jni.h`, `jni_md.h`) from a local Eclipse Temurin 21 JDK | GPL-2.0 WITH Classpath-exception-2.0 | Vendored at `native/jni/` so the shim can compile against the JNI ABI. Build-time only; not bundled in the jar. |

## Bundled assets

| Component | License | Role |
|---|---|---|
| [Velocity](https://github.com/PaperMC/Velocity) by PaperMC | GPL-3.0 | `velocity_server_current.properties` and `velocity_server_available.properties` contain only the 34 localized values of `velocity.command.server-current-server` and `velocity.command.server-available`, pinned from upstream commit [`2676520`](https://github.com/PaperMC/Velocity/commit/2676520c6a54bac0529544793c982dd701b338d9). They are loaded at runtime to recognize and hide the client-issued `/server` probe responses without guessing from arbitrary chat or MOTD messages. |
| [Leaflet](https://leafletjs.com/) | BSD-2-Clause | The minified browser map runtime and stylesheet are extracted from the pinned `org.webjars.npm:leaflet:1.9.4` artifact into the bundled web-map assets. |

## Behavior references (no code or assets used)

Read only as black-box behavior references, in a read-only clone kept outside
this repository, to understand what a comparable minimap mod's observable
behavior looks like. No source code, textures, strings, package layout, or
identifiers were copied. See [`docs/reference-specs/README.md`](docs/reference-specs/README.md)
for the clean-room workflow.

| Project | License (as published) | How it was used |
|---|---|---|
| [VoxelMap](https://www.curseforge.com/minecraft/mc-mods/voxelmap) / [VoxelMap-Updated](https://modrinth.com/mod/voxelmap-updated) | All Rights Reserved | Behavior reference only: zoom steps, waypoint edge-indicator rules, radar color and portrait pose/framing conventions, cave / nether layer heuristics. |
| Xaero's Minimap / Xaero's World Map | All Rights Reserved | Behavior reference only: general minimap / fullscreen-map UX conventions. |

## Everything else

Every other file under `src/`, `docs/reference-specs/`, `versions/`, and
`native/` (except `native/cubiomes/` and `native/jni/`, both listed above) is
original work written for Conflux Map, licensed under GPL-3.0 — including
`native/shim/confluxnative.c`, the JNI shim around cubiomes. `MapColorTable`
is an original compact ARGB table; its numeric values are a behavior reference
to vanilla map colours, not copied Minecraft code.

## halfmasa waypoint extensions

The native compact waypoint grid adapts `WaypointGridLayout` from
[halfmasa](https://github.com/halfkite/halfmasa), commit
`31226f3e42e3748d71da2a1c64b630a4b5ab65cb`. Browsing-state import and behavior
were implemented against its public configuration and memory formats. No reflection
bridge or halfmasa runtime dependency is included.

```text
MIT License

Copyright (c) 2026 half_masa

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
