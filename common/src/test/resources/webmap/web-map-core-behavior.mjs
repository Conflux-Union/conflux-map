import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {pathToFileURL} from 'node:url';

const coreUrl = pathToFileURL(process.argv[2]);
const core = await import(coreUrl);
const relief = await import(new URL('./relief.js', coreUrl));
const {createMapRenderer} = await import(new URL('./map-renderer.js', coreUrl));

// Non-integral camera zoom must still address an integer source tile.
assert.equal(core.tileZoomForLeafletZoom(-1.0002712011755754), -1);
const high = {heights: new Int16Array(256).fill(120), colors: new Uint32Array(256).fill(0xff709040)};
const flat = {heights: new Int16Array(65536).fill(63), colors: new Uint32Array(65536).fill(0xff307030)};
for (let lod = 0; lod <= 4; lod++) {
  const {pixels, picks, top} = relief.raster(flat, lod, high);
  // A cliff crosses the zero coordinate, the join is not a transparent row.
  assert.equal(pixels[(top - 1) * 256] >>> 24, 255);
  assert.equal(picks[(top - 1) * 256], -1);
  assert.equal(pixels[top * 256], flat.colors[0]);
  const tile = (x, z) => x === -1 && z === 0 ? {picks, top} : null;
  assert.equal(relief.pickZ(tile, -1, -(1 << lod), lod), -(1 << lod));
  assert.equal(relief.pickZ(tile, 10, 0, lod), 0);
  assert.equal(relief.projectZ(256 << lod, 63), relief.STRIDE << lod);
}
const prediction = {
  heights: new Int32Array(258 * 258).fill(78),
  canopies: new Int32Array(258 * 258).fill(6),
  surfaces: new Int32Array(258 * 258)
};
prediction.surfaces[259] = 1;
const colors = flat.colors.slice();
colors[3] = 0;
const surface = relief.makeSurface(prediction, {indexes:[2], kinds:[1], heights:[101]}, colors, false);
assert.equal(relief.surfaceHeight(surface, 0, 0), 62);
assert.equal(relief.surfaceHeight(surface, 1, 0), 84);
assert.equal(relief.surfaceHeight(surface, 2, 0), 101);
assert.equal(relief.surfaceHeight(surface, 3, 0), undefined);
assert.equal(relief.flatHeight({predicted: prediction}, -255, 0, false), 84);
assert.equal(relief.flatHeight({authority: {indexes: [0], kinds: [1], heights: [103]}}, 0, 0, false), 103);
assert.ok(relief.projectZ(0, 101) < relief.projectZ(0, 62));

// Sample actual projected pixels. A blocker well outside the flat map's slope
// filter must cast a shadow without changing the selected world column.
function reliefTile(x, z, lod = 0, nether = false) {
  const surface = relief.makeSurface(null, null, new Uint32Array(65536).fill(0xff90a860), nether);
  surface.heights.fill(63);
  return {
    mapTile: {x, z, lod}, surface, markReady() {},
    getContext() {
      return {
        createImageData: (w, h) => ({data: new Uint8ClampedArray(w * h * 4)}),
        putImageData: image => { this.image = image.data; }
      };
    }
  };
}
const home = reliefTile(0, 0);
const tiles = [home];
function redraw(...changed) {
  relief.refreshRelief(new Set(changed.map(tile => tile.mapTile)), (x, z, lod) =>
    tiles.find(({mapTile: t}) => t.x === x && t.z === z && t.lod === lod));
}
redraw(home);
const pixel = (home.surface.top + Math.round(101 * relief.DEPTH)) * 256 + 100;
const colorAt = p => Array.from(home.image.subarray(p * 4, p * 4 + 4));
const lit = colorAt(pixel);
const blocker = 105 * 256 + 92;
home.surface.heights[blocker] = 80;
redraw(home);
const shade = colorAt(pixel);
assert.equal(home.surface.picks[pixel], 101);
assert.ok(shade[0] < lit[0] * 0.65 && shade[2] / shade[0] > lit[2] / lit[0]);
assert.deepEqual(colorAt(pixel + 10), lit);
assert.equal(shade[3], 255);
home.surface.heights[blocker] = 63;
redraw(home);
assert.deepEqual(colorAt(pixel), lit);

// A southwest tile arriving after its neighbour must affect the corner at
// negative world coordinates. Unloading it restores the original daylight.
const corner = 252 * 256 + 2;
const original = home.surface.colors[corner];
const diagonal = reliefTile(-1, 1);
diagonal.surface.heights[250] = 80;
tiles.push(diagonal);
redraw(diagonal);
assert.ok(home.surface.colors[corner] < original);
const cornerShadow = home.surface.colors[corner];
redraw(home, diagonal);
assert.equal(home.surface.colors[corner], cornerShadow);
tiles.pop();
redraw(diagonal);
assert.equal(home.surface.colors[corner], original);

for (let lod = 0; lod <= 4; lod++) {
  const tile = reliefTile(0, 0, lod);
  const margin = relief.lightMargins(lod);
  assert.ok(margin.west >= 2 && margin.south >= 1);
  assert.ok(margin.west <= relief.lightMargins(0).west);
  tiles[0] = tile;
  const p = 120 * 256 + 40;
  tile.surface.heights[p + 256 - 2] = 150;
  tile.surface.heights[p + 11] = 150; // east wall, ambient occlusion only
  redraw(tile);
  assert.ok(tile.surface.colors[p] < tile.surface.colors[p + 10]);
  assert.ok(tile.surface.colors[p + 10] < tile.surface.colors[p + 20]);
}
const nether = reliefTile(0, 0, 0, true);
tiles[0] = nether;
nether.surface.heights[blocker] = 80;
redraw(nether);
assert.equal(nether.surface.colors[101 * 256 + 100], 0xff90a860);

// The relief path receives base colours even for sparse, generated-only tiles.
const renderer = createMapRenderer({});
const patch = {indexes: [0, 1], kinds: [1, 9], heights: [63, 80],
  biomes: [0, 0], colors: [3, 3], fluids: [0, 0]};
const base = renderer.renderCorrectedArgb(null, patch, 0, false, 0, 0, true);
assert.equal(base[0], 0xffc7c7c7);
assert.equal(base[1], 0);
assert.notEqual(renderer.renderCorrectedArgb(null, patch, 0, false)[0], base[0]);
const mixed = {...prediction, biomes: new Int32Array(258 * 258)};
assert.equal(renderer.renderCorrectedArgb(mixed, patch, 0, false, 0, 0, true)[0], base[0]);
const predictedBase = renderer.renderPredictedArgb(mixed, 0, false, 0, 0, true);
assert.equal(predictedBase[1], 0xff2f6d1b); // biome canopy, unshaded before the daylight pass
assert.notEqual(predictedBase[0], predictedBase[1]); // water still has its own tint

assert.deepEqual(core.patchAction(core.PATCH_MODE_PARTIAL, 'all'), {
  applyBody: false,
  commitRevision: false,
  persistBody: false,
  validate: false,
  discardAuthority: false,
  replacement: 'keep',
  retry: true
});
assert.deepEqual(core.patchAction(core.PATCH_MODE_UNAVAILABLE, 'all'), {
  applyBody: false,
  commitRevision: false,
  persistBody: false,
  validate: true,
  discardAuthority: true,
  replacement: 'prediction',
  retry: false
});
assert.equal(core.patchAction(core.PATCH_MODE_UNAVAILABLE, 'generated').replacement, 'clear');
assert.equal(core.patchAction(core.PATCH_MODE_RESIDUAL, 'all').persistBody, true);
assert.equal(core.patchAction(core.PATCH_MODE_UNCHANGED, 'all').applyBody, true);
assert.deepEqual(core.mapErrorAction(1), {retry: true, showLoadError: false});
assert.deepEqual(core.mapErrorAction(2), {retry: false, showLoadError: true});
assert.deepEqual(core.mapErrorAction(3), {retry: true, showLoadError: true});
assert.deepEqual(core.mapErrorAction(4), {retry: false, showLoadError: true});

assert.equal(core.lodForLeafletZoom(-0.67), 0);
assert.equal(core.lodForLeafletZoom(-1), 1);
assert.equal(core.lodForLeafletZoom(-1.99), 1);
assert.equal(core.lodForLeafletZoom(-2), 2);
assert.equal(core.lodForLeafletZoom(2), 0);
assert.equal(core.tileZoomForLeafletZoom(-0.67), 0);
assert.equal(core.tileZoomForLeafletZoom(-2.4), -2);
assert.deepEqual(
  [-4, -1, -1 + Math.log2(1.26), 2].map(core.formatZoomMultiplier),
  ['0.0625x', '0.50x', '0.63x', '4.00x']
);

const firstManifest = {
  worldId: 'world-a', worldgenVersion: '1.21.8', predictionVersion: 123,
  dimensions: [
    {index: 0, id: 'minecraft:overworld'},
    {index: 1, id: 'minecraft:the_nether'}
  ]
};
const reorderedManifest = {
  ...firstManifest,
  dimensions: [
    {index: 0, id: 'minecraft:the_nether'},
    {index: 1, id: 'minecraft:overworld'}
  ]
};
assert.equal(
  core.cacheTileKey(firstManifest, 1, 2, -3, 4),
  core.cacheTileKey(reorderedManifest, 0, 2, -3, 4)
);
assert.notEqual(
  core.cacheTileKey(firstManifest, 1, 2, -3, 4),
  core.cacheTileKey({...firstManifest, worldId: 'world-b'}, 1, 2, -3, 4)
);
assert.match(
  core.cacheTileKey(firstManifest, 1, 2, -3, 4),
  /^tile:v3:legacy:world-a:1\.21\.8:123:minecraft%3Athe_nether:2:-3:4$/
);

assert.equal(core.localeForPreferences('en', ['zh-CN']), 'en');
assert.equal(core.localeForPreferences(null, ['zh-Hans-CN', 'en-US']), 'zh-CN');
assert.equal(core.localeForPreferences(null, ['fr-FR']), 'en');
assert.deepEqual(core.requestLimits({
  limits: {maxTilesPerRequest: 4, minRequestIntervalMs: 350}
}), {maxTilesPerRequest: 4, requestIntervalMs: 375});
assert.deepEqual(core.requestLimits({}), {
  maxTilesPerRequest: 8, requestIntervalMs: 125
});
const mapState = {players: [{id: 'old'}], waypoints: [{id: 'spawn'}]};
assert.deepEqual(core.mergeMapState(mapState, {
  type: 'players', snapshot: {players: [{id: 'new'}]}
}), {players: [{id: 'new'}], waypoints: [{id: 'spawn'}]});
assert.deepEqual(core.mergeMapState(mapState, {
  type: 'waypoints', snapshot: {waypoints: [{id: 'home'}]}
}), {players: [{id: 'old'}], waypoints: [{id: 'home'}]});
const english = JSON.parse(await readFile(new URL('./locales/en.json', coreUrl), 'utf8'));
const chinese = JSON.parse(await readFile(new URL('./locales/zh-CN.json', coreUrl), 'utf8'));
assert.deepEqual(Object.keys(chinese).sort(), Object.keys(english).sort());
for (const key of [
  'worldMap', 'mapControls', 'dimension', 'mode', 'modeAll', 'modeGenerated', 'relief',
  'language', 'connecting', 'connected', 'loadError', 'zoomIn', 'zoomOut',
  'scale', 'entityPanel', 'players', 'noOnlinePlayers', 'goToPlayer'
]) {
  assert.equal(typeof english[key], 'string', `missing English ${key}`);
  assert.equal(typeof chinese[key], 'string', `missing Chinese ${key}`);
}

console.log('web map core patch lifecycle: ok');
