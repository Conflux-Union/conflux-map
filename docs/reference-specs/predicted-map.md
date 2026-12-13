# Predicted Map

Conflux Map keeps prediction in a separate `!pred` tile plane. A real live or cached tile always
overlays it; predictions never enter the `.cfr` column cache.

## Determinism

The wire baseline is `{biomeId u8, surfaceY i16, kind u8, fluidDepth u8}`. The predictor version
is `cb:9afc1038ea5a|shim:10|base:16`. Pixel colours remain local: current correction profiles send
the authoritative surface and submerged-floor block registry ids, and the client samples those
materials through the same active resource atlas used by captured chunks. Older profiles omit the
ids and retain the map-colour fallback. Synthetic canopy stays on the predicted plane instead of
becoming a generated-chunk correction, so generated frontiers cannot introduce foliage-colour
seams. Other height differences up to 2 blocks are tolerated, and fluid depth compares in buckets
`0`, `1-3`, `4-9`, `10+`. A real map colour outside the biome's expected set is retained as a
correction so player builds are visible.

The Nether prediction owns only the bedrock-roof layer. It samples cubiomes' three-dimensional
biome field at Y=127 and paints a fixed-height biome proxy without pretending to predict Nether
density columns. The companion residual baseline uses the same biome and height with
`BEDROCK_CEILING` and bedrock map colour 11, so an untouched roof needs no difference records;
holes, builds, and other real columns remain authoritative corrections. Captured roof data masks
the proxy through the same real-tile precedence used by the Overworld and End.

Predicted tile textures contain time-independent terrain colours. Dynamic day/night brightness is
applied as one render-time tint across the whole predicted plane, so composition order cannot leave
adjacent tiles at different brightness levels.

Prediction keeps two bounded CPU caches, and both are plane stores rather than pixel stores. The
derived-plane cache holds one entry per tile: the packed surface kind/height plane, fluid depths,
biomes, block light, and the correction planes - all parameter-independent, so pixels are re-shaded
at read time through the same composer call a fresh composition makes, and map colour style,
daylight, gamma, and the view mode can never stale an entry. The sampled-baseline cache holds the
directly sampled planes, keyed by session token, reload generation, seed, game version, world
preset, flat-world baseline, quadrant layout, Nether Y, and the serving engine, so a derived
eviction or an expired correction window does not re-pay the sampler. Each cache is bounded by a
per-quality-preset byte budget with plain least-recently-used eviction and no entry clamp - 16.2 /
32.4 / 64.8 / 129.6 / 259.2 MiB sampled and 20.7 / 41.4 / 82.8 / 165.6 / 331.2 MiB derived for
ULTRA_PERFORMANCE, PERFORMANCE, BALANCED, QUALITY, and ULTRA_QUALITY, each budget sized on a
measured per-entry cost (the sample worst case, the uncorrected derived entry) - so the 512- and
1024-tile tiers pass through unscaled. Presentation changes (colour style, void colour, lighting,
view mode) bump an input version and re-shade without clearing either cache, and a manual reload
is a re-shade, not a cache clear. Reducing lower-LOD children into a parent writes the derived
cache only: the parent's texture comes from a scheduled compose that re-shades the planes just
written, never from a direct upload. A bounded background reducer can rebuild a coarse tile from
persisted correction children when the required fine tiles are no longer resident. Local
deterministic prediction has no wall-clock expiry inside a world session. Skipping companion work
is stricter: every contributing child must carry a final server validation no older than 30
minutes. Progressive, missing, future-dated, expired, or persistently invalidated entries cannot
suppress a request.

Predicted terrain layers a fixed southwest directional relief over the captured-map absolute-height
curve. At LOD0, where one texel represents one block, relief uses the same one-sided southwest
neighbor as the captured map so shading cannot bleed into the block before a terrain edge. Higher
LODs average two axial samples and one diagonal sample on each shoulder, then normalize their
difference by the LOD's blocks per pixel. A one-block-per-axis diagonal rise reaches the capped 36%
RGB brightness contrast. The one-pixel sampled margin makes the relief continuous across tile
boundaries. Void or unknown cells disable relief for any kernel that crosses them.

Rainy 1.17.1 biomes that cross vanilla's high-altitude freezing threshold render a deterministic
snow cover. Prediction uses the midpoint snow line because the baseline does not carry vanilla's
small horizontal temperature-noise offset: Y=95 for mountain/stone-shore families, Y=125 for
taiga/giant-spruce families, and Y=155 for giant-tree taiga.
Frozen-ocean surface ice uses Vanilla's fixed temperature-noise mask; deep frozen ocean keeps its
ordinary water surface because its visible ice comes from placed iceberg features.
Every supported Overworld version uses the same overview pipeline. In 1.18+ modern density terrain,
the native overview height solver employs a globally aligned two-tier spatial-adaptive macro grid
(16-block macro cells with 8-block sub-quadrants). The speedup is strongly terrain-dependent, because
flat ocean basins need almost no refinement while rugged inland relief refines most cells, so it is
reported per region rather than as one figure (historical benchmark matrix data across three regions:
258x258 tile, stride 1, single core, gcc 14.2 `-O3`, seed 146008555, Master snapshot `a966dcf1` vs
adaptive solver; `./gradlew benchNative` runs a local single-origin throughput benchmark for the current
solver rather than this differential comparison matrix):

| Region | Master | Adaptive grid | Speedup |
|---|---|---|---|
| Spawn (0, 0) | 109.4 ms | 61.9 ms | 1.8x |
| Mid-far (5,000,000, 5,000,000) | 101.2 ms | 48.9 ms | 2.1x |
| World border (30,000,000, 30,000,000) | 97.9 ms | 23.2 ms | 4.2x |

The world-border figure is an open-ocean best case (nearly every macro cell passes the flatness
gate) and must not be quoted as an average: inland spawn terrain lands near 1.8x, and end-to-end tile
rendering is bounded further by the stages Amdahl's law leaves untouched (exact residual anchors,
surface biome sampling, canopy, hillshading).
To prevent isolated relief features from escaping coarse macro corners, the primary tier uses a 5-point
cross detection scheme (four corners plus the cell center `cMid`) coupled with discrete Laplacian curvature
and saddle-energy evaluation. Cells with curvature or height drop exceeding 4 blocks, as well as cells
spanning the waterline transition band (Y=61..65), are dynamically refined into 8-block sub-quadrants, which in turn
fall back to exact point solves whenever local gradient exceeds 4 blocks or spans the waterline band.
Isolated sub-cell features smaller than 8 blocks that happen not to intersect any of the 5 cross sampling points
are smoothly interpolated at the macro overview stage, with fine relief fidelity anchored by the subsequent
exact surface residual grid (`applyExactResiduals`).
All intermediate macro expansions and non-waterline height decodings use unbiased symmetric rounding
(`cfxLerpSymmetric`, round-half-away-from-zero) to eliminate systematic negative truncation drift. Micro-queries
(such as 1x1 probes) bypass the macro grid and resolve directly against the point solver. A globally aligned exact surface grid, one anchor per 8 output pixels
at LOD0 and per 16 at LOD1-4, then corrects the overview by bilinearly expanding only the
exact-minus-overview residual. This keeps the high-frequency overview detail visible at LOD3-4
instead of interpolating one raw height across a 4x4 texel square. LOD0 uses a denser 34x34 exact
grid (including the tile margin); LOD1-4 use 18x18, so close views retain more shoreline and height
precision without making LOD1 expensive merely because its tile covers more world. The anchor's
world spacing naturally grows with the LOD's blocks per pixel.

The Java layout, correction density, biome pass, fluid pass, and tests are identical across every
supported build from 1.17.1 through 26.2. Only the internal cubiomes overview-height formula follows
the version's own terrain generator.
Final surface biomes use the corrected heights. Fluid is categorical and resolved independently at
every output pixel. Exact anchors provide water confidence, which is bilinearly interpolated before
being combined with the corrected terrain floor and final ocean/river biome. The categorical flag
is never copied from the nearest anchor because that would quantize swamp pools and shorelines into
rectangles whose world size changes at every LOD. End terrain keeps its separate dimension-specific
height sampler. LOD3 pools the native four-block grid into two-by-two samples per output pixel.
LOD4 uses globally aligned 32-block height cells and never bilinearly interpolates a land height
through a void cell. Its final 16-block biome layer may extend a non-small-islands edge by one
output pixel only when an adjacent height cell already proves land; the refinement reads an
immutable copy of the coarse plane so it cannot grow repeatedly across a biome region.

Canopy uses one seed-deterministic overview on every Minecraft version. At LOD0-1, jittered blob
anchors form sparse crowns while dense jungle uses the inverse field as irregular clearings; at
LOD2+ canopy becomes an aggregate per-pixel texture. The predicted tile path does not enumerate
natural tree decorators per chunk: that work grows with world area rather than visible pixels and
previously made LOD1 four times more expensive than LOD0.
The terrain-feature cave mask is not applied to the surface plane, and approximate structure bounds
remain candidate markers rather than being painted as terrain.

## Structure candidates

The structure catalog follows the vanilla structure sets present in the selected cubiomes game
version. It covers Overworld, Nether, and End structures, including the ring-based stronghold
placement and the Nether-fossil placement/biome rule. Configured variants that share a placement
set are one search category: village styles, mineshaft styles, shipwreck styles, warm/cold ocean
ruins, and dimension-appropriate ruined-portal variants do not create duplicate markers.

Visible-region lookup batches placement regions and applies cubiomes' generation-viability check
before a marker is cached. Strongholds use the vanilla ring iterator instead of pretending to use
a random-spread grid. The fullscreen search asks the native locator for the nearest viable candidate
of one localized structure type within 100,000 blocks and recenters the existing map view when one
is found. Dense one-chunk placement sets are hidden at distant zoom levels but remain searchable.

The cache filename carries structure format v2 and the cubiomes game-version number because the
earlier six-entry catalog used incorrect cubiomes ordinals and structure placements can change when
a world is upgraded. Old or cross-version candidate positions are intentionally not reused.

## Companion protocol

`confluxmap:map_sync` v4 uses big-endian framed messages. `MAP_VIEW_REQ` carries up to eight tile
coordinates and the revision of each client's last committed snapshot. A tile is 256 output pixels
per edge and covers `2^lod` LOD-0 regions per side. A final `MAP_PATCH` is a complete authoritative
snapshot, not a temporal delta: applying it atomically replaces every older residual sample.

The released `HELLO_C2S` frame remains byte-compatible. Negotiation-aware clients append optional
map-sync capabilities to its predictor string; old companions ignore the suffix. A new companion
selects one profile per connection before sending policy: matching predictors use residual patches,
a different predictor with the same wire codecs uses absolute patches, and no common wire profile
disables only map corrections. A new client receiving no explicit selection recognizes the stable
v0.1.0 policy fingerprint and uses that residual baseline while it can still reproduce it locally.
It does not guess capabilities for older or unknown companions. This makes v0.1.0 the supported
compatibility floor while preserving safe behavior in both version directions.

The independent shared-waypoint protocol intersects minor versions after a matching major version.
Messages and result codes introduced after that minor are downgraded to an older representable
result instead of being sent to a peer that cannot decode their meaning.

Servers advertising `chunkRangeCorrectionEnabled` use the exact visible chunk rectangle instead of
the renderer's fixed 256x256-pixel texture bounds. The client splits that rectangle into cropped
pages within the existing 16x16-chunk summary-region grid. `MAP_REGION_VIEW_REQ` carries only those
pages, up to the lower of the negotiated request budget and the protocol cap. Edge pages retain
their exact local chunk bounds, so one barely visible LOD-4 chunk produces one authoritative sample
instead of forcing a 256x256-pixel coarse tile. Companions without the flag keep the tile protocol
unchanged as a compatibility fallback.

`ChunkPatchCodec` preserves the normal LOD density: 16x16 samples per chunk at LOD0, 2x2 at LOD3,
and one at LOD4. Generated-chunk, evaluated-pixel, and difference-pixel masks independently choose
between dense bits and sparse runs. Difference samples use the same grouped categorical planes and
zigzag-delta surface heights as `PatchCodec`, then the complete body is Deflate-compressed with a
bounded inflater. This removes unrepresented chunks without lowering terrain or construction
quality inside the requested rectangle.

Each page revision fingerprints its exact LOD, region crop, and ordered per-chunk fingerprints.
`UNCHANGED` therefore revalidates only the same rectangle. The client persists page fingerprints,
generated bits, validation times per chunk, patch mode, and source baseline profile in correction
format v17. v15 pixels remain drawable after upgrade but are stale until exact pages revalidate
them; v16 entries load as residual data from the stable v0.1.0 profile. Applying a page replaces
only its owned output pixels, leaving adjacent cached corrections intact.

Each patch carries a 16x16 diagnostic presence bitmap plus a raw `PatchCodec` body. The body starts
with separate two-level sparse masks for evaluated pixels and pixels that differ from the shared
deterministic baseline. Difference samples then use homogeneous value planes for biome, signed
surface Y, surface kind, top map colour, fluid depth, floor map colour, and dictionary-indexed
surface/floor material ids. Material ids colour an existing residual sample but do not by
themselves expand the residual mask. The terrain fields are compared exactly. An evaluated pixel
without a difference sample reconstructs from
the baseline; a difference sample is the server's absolute actual value. Returning to the baseline
therefore needs no removal marker—the next complete snapshot simply omits that sample.

`PatchCodec` writes the evaluated and difference sparse masks, then homogeneous value planes. The
material-colour profile adds a bounded UTF-8 dictionary and two material-index planes; negotiated
source/light and legacy peers receive their original body versions without those planes. Surface
heights are zigzag-varint deltas in pixel order; categorical fields remain grouped for
long terrain runs. Each body is Deflate-compressed with bounded inflation before `MAP_PATCH` is
framed, so client traffic accounting reflects the compact payload instead of the pre-compression
field planes. A missing or mismatched predictor uses a complete absolute snapshot, never a false
residual.

The final body and presence bitmap produce an opaque content fingerprint used as the tile revision.
Revalidating the same authoritative snapshot returns `UNCHANGED` with an empty body. A changed
lower-revision source chunk therefore cannot hide behind an unchanged maximum game-time tick.

Every supported map LOD can carry corrections. Chunk-range page scans read the MCA location table
once but parse only chunks inside the requested crop, on two bounded background workers. Identical
page requests share the same in-flight/cache task, current live summaries overlay disk data, and
source mtime plus live-region epoch are checked again before a response becomes authoritative.
For Overworld LOD2-4, native overview and biome baseline queries also cover only the page's output
window. End pages and LOD0-1 pages use cropped absolute samples where their baseline depends on
data outside that window, preserving quality without reviving tile-wide prediction work. Flat
pages compare against one uniform value and never allocate a tile-sized baseline grid.
`MAP_REGION_SYNC_SUBSCRIBE` tracks the exact chunk viewport. Completed pages remain silent until a
watched source region changes; `MAP_REGION_INVALIDATE` then makes only its current visible crop
stale. There is no completed-page polling.

The compatibility tile path still scans LOD3-4 progressively. Cold chunks are
read in 32x32-chunk Anvil batches on two background workers; all four contained summary regions
share one file open, and the bundled native selectively parses only the NBT fields needed for the
centered columns. A missing native falls back to the Java NBT parser without changing results.
Completed Anvil batches stay task-local across invalidations and are reused while the source mtime
matches, with current live summaries overlaid when consumed. Every covered chunk is still visited
so a visible construction cannot disappear, but cold NBT summaries and current `.cfs` caches
materialize only the centered source columns represented by the output: four columns per chunk at
LOD3 and one at LOD4. Missing, cached, or completed Anvil regions enter the grid as one bounded
server-tick work unit. Scanning publishes only
bodyless revision-0 progress at a two-second client retry interval; patch encoding runs once after
the source validation pass completes, and only that final snapshot replaces the committed tile.
The first still-watched center-priority tile keeps the server slice until completion instead of
being diluted across every visible coarse tile. A coarse tile fully covered by fresh lower-LOD
client results is omitted from `MAP_VIEW_REQ`, so it consumes no server scan or response work.

Prediction is honest about its limits: the companion does not verify structure existence, so
structure markers remain candidates. No server seed is shared unless the operator enables
`shareSeed`. While sharing it, the operator can separately disable the biome-map mode and
structure candidate layer/search for cooperating clients through `allowBiomeMap` and
`allowStructureSearch`. These policy flags are not an anti-cheat boundary because possession of
the seed is sufficient to derive the same data independently.
