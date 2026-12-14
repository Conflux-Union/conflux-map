// North-facing orthographic height field, following the projection in Conflux's
// 26.3 TurningSurface and Diorama by Dara Adedeji (https://github.com/SunkenInTime/diorama, MIT).
// Keep the projected tile stride integral so adjacent Leaflet origins match at every LOD.
export const TILE = 256;
const PITCH = 50 * Math.PI / 180;
export const STRIDE = Math.round(TILE * Math.sin(PITCH));
export const DEPTH = STRIDE / TILE;
const RISE = Math.cos(PITCH);
const DATUM = 63;
const EMPTY = -32768;

// Include enough upstream/downstream tiles for the vanilla build range. Never
// use an untrusted height as a canvas size or loop bound.
export function margins(lod) {
  return {
    top: Math.ceil((320 - DATUM) * RISE / (1 << lod)) + 1,
    bottom: Math.ceil((DATUM + 64) * RISE / (1 << lod)) + 1
  };
}

export function projectZ(z, height = DATUM) {
  return z * DEPTH - (height - DATUM) * RISE;
}

function predictionHeight(prediction, index, netherRoof) {
  if (netherRoof) return 127;
  if (prediction.surfaces[index] & 2) return undefined;
  return (prediction.surfaces[index] & 1) ? 62 : prediction.heights[index] + prediction.canopies[index];
}

// On the first switch the flat tile already has the data, but no relief buffer.
export function flatHeight(canvas, x, z, netherRoof) {
  const patch = canvas?.authority;
  const i = patch ? patch.indexes.indexOf((z & 255) * TILE + (x & 255)) : -1;
  if (i >= 0 && patch.kinds[i]) {
    return patch.kinds[i] === 9 ? undefined : Math.max(-64, Math.min(320, patch.heights[i]));
  }
  if (canvas?.predicted) {
    return predictionHeight(canvas.predicted, ((z & 255) + 1) * 258 + (x & 255) + 1, netherRoof);
  }
  return undefined;
}

export function heightsFor(prediction, patch, colors, netherRoof) {
  const out = new Int16Array(TILE * TILE).fill(EMPTY);
  if (prediction) {
    for (let p = 0; p < out.length; p++) {
      if (!colors[p]) continue;
      const i = ((p >>> 8) + 1) * 258 + (p & 255) + 1;
      const y = predictionHeight(prediction, i, netherRoof);
      if (y != null) out[p] = Math.max(-64, Math.min(320, y));
    }
  }
  if (patch) {
    for (let i = 0; i < patch.indexes.length; i++) {
      const p = patch.indexes[i];
      if (patch.kinds[i] && colors[p]) out[p] = Math.max(-64, Math.min(320, patch.heights[i]));
    }
  }
  return out;
}

function side(color) {
  // South-facing cliffs receive less light than the horizontal surface.
  return (0xff000000 | (((color & 0xfefefe) >>> 1) + ((color & 0xfcfcfc) >>> 2))) >>> 0;
}

// Draw from north to south. The southern tile owns the cliff across a tile
// boundary and reads only the last row of its northern neighbour.
export function raster(surface, lod, northEdge) {
  const {top, bottom} = margins(lod);
  const height = STRIDE + top + bottom;
  const pixels = new Uint32Array(TILE * height);
  const picks = new Int16Array(pixels.length).fill(EMPTY);
  const {heights, colors} = surface;
  const rise = RISE / (1 << lod);
  for (let z = 0; z < TILE; z++) {
    const base = top + z * DEPTH;
    for (let x = 0; x < TILE; x++) {
      const index = z * TILE + x;
      const y = heights[index];
      if (y === EMPTY) continue;
      const yOffset = (y - DATUM) * rise;
      const start = Math.round(base - yOffset);
      const end = Math.round(base + DEPTH - yOffset);
      const previous = z ? heights[index - TILE] : northEdge?.heights[x];
      if (previous > y) {
        const cliff = side(z ? colors[index - TILE] : northEdge.colors[x]);
        for (let row = Math.round(base - (previous - DATUM) * rise); row < start; row++) {
          const p = row * TILE + x;
          pixels[p] = cliff;
          picks[p] = z - 1;
        }
      }
      for (let row = start; row < end; row++) {
        const p = row * TILE + x;
        pixels[p] = colors[index];
        picks[p] = z;
      }
    }
  }
  return {pixels, picks, height, top};
}

export function drawRelief(canvas, north) {
  const surface = canvas.surface;
  const {pixels, picks, height, top} = raster(surface, canvas.mapTile.lod, north?.surface?.edge);
  if (canvas.height !== height) canvas.height = height;
  const context = canvas.getContext('2d');
  const image = context.createImageData(TILE, height);
  for (let p = 0; p < pixels.length; p++) {
    const c = pixels[p];
    if (!c) continue;
    image.data[p * 4] = (c >>> 16) & 255;
    image.data[p * 4 + 1] = (c >>> 8) & 255;
    image.data[p * 4 + 2] = c & 255;
    image.data[p * 4 + 3] = 255;
  }
  context.putImageData(image, 0, 0);
  surface.picks = picks;
  surface.top = top;
}

export function makeSurface(predicted, patch, colors, netherRoof) {
  const heights = heightsFor(predicted, patch, colors, netherRoof);
  return {colors, heights, edge: {heights: heights.subarray(-TILE), colors: colors.subarray(-TILE)}};
}

export function surfaceHeight(surface, x, z) {
  const y = surface?.heights[(z & 255) * TILE + (x & 255)];
  return y == null || y === EMPTY ? undefined : y;
}

// Resolve the topmost visible world column at the centre, including overhang
// into adjacent projected tiles. Missing/void pixels fall back to the datum.
export function pickZ(tileAt, worldX, screenZ, lod) {
  const step = 1 << lod;
  const x = Math.floor(worldX / step);
  const row = screenZ / step;
  const {top, bottom} = margins(lod);
  for (let z = Math.floor((row + top) / STRIDE); z >= Math.floor((row - bottom) / STRIDE); z--) {
    const surface = tileAt(Math.floor(x / TILE), z);
    if (!surface?.picks) continue;
    const local = Math.floor(row - z * STRIDE + surface.top);
    const pick = surface.picks[local * TILE + (x & 255)];
    if (pick != null && pick !== EMPTY) return (z * TILE + pick) * step;
  }
  return screenZ / DEPTH;
}
