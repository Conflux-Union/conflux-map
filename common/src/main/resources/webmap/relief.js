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

// Include off-screen casters to the southwest and one sky sample in all directions.
export function lightMargins(lod) {
  const {width, depth} = sunRay(lod);
  return {west: width, south: Math.ceil(depth * DEPTH), east: 1, north: 1};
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

// Daylight from Conflux 26.3 TurningLight and Diorama's Lighting / MapStyle.DEFAULT
// (Dara Adedeji, MIT, https://github.com/SunkenInTime/diorama). The web map has
// column colours, not block textures, so use the same neutral saturation as TurningLight.
const ELEVATION = 38 * Math.PI / 180;
const WEST = 0.878 * Math.cos(ELEVATION);
const SOUTH = 0.479 * Math.cos(ELEVATION);
const UP = Math.sin(ELEVATION);
const SHADOW_DISTANCE = 40;
const SKY = 0.34, SUN = 0.62;
const SOUTH_FACE = Math.sqrt(0.82 * (SKY + SUN * SOUTH / UP) / (SKY + SUN));
const linear = Float32Array.from({length: 256}, (_, i) => {
  const v = i / 255;
  return v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4;
});
const srgb = Uint8Array.from({length: 4096}, (_, i) => {
  const v = i / 4095;
  return Math.round(255 * (v <= 0.0031308 ? 12.92 * v : 1.055 * v ** (1 / 2.4) - 0.055));
});
const rays = new Map();

function sunRay(lod) {
  if (rays.has(lod)) return rays.get(lod);
  const step = 1 << lod;
  const length = Math.round(WEST * SHADOW_DISTANCE / step);
  const dz = new Int16Array(length), rise = new Int16Array(length), offset = new Int16Array(length);
  for (let i = 0; i < length; i++) {
    dz[i] = Math.round((i + 1) * SOUTH / WEST);
    offset[i] = dz[i] * TILE - (i + 1);
    rise[i] = Math.floor((i + 0.5) * step * UP / WEST);
  }
  const ray = {step, dz, rise, offset, width: Math.max(1, length), depth: dz[length - 1] || 1};
  rays.set(lod, ray);
  return ray;
}

function channel(value, intensity) {
  return srgb[Math.min(4095, Math.trunc(linear[value] * intensity * 4095))];
}

function obstruction(height, y, step) {
  return height > y ? (height - y) / (height - y + step) : 0;
}

function lightArea(canvas, tileAt, x0, z0, x1, z1) {
  const {albedo, colors, heights} = canvas.surface;
  if (!albedo) return; // The Nether already has block lighting.
  const {x: tx, z: tz, lod} = canvas.mapTile;
  const {step, dz, rise, offset, width, depth} = sunRay(lod);
  const adjacent = (dx, dz) => tileAt(tx + dx, tz + dz, lod)?.surface?.heights;
  const west = adjacent(-1, 0), east = adjacent(1, 0);
  const north = adjacent(0, -1), south = adjacent(0, 1), southwest = adjacent(-1, 1);
  for (let z = z0; z < z1; z++) {
    for (let x = x0; x < x1; x++) {
      const p = z * TILE + x, y = heights[p];
      if (y === EMPTY) continue;
      const blocked = 0.25 * (
        obstruction(x ? heights[p - 1] : west?.[p + TILE - 1], y, step)
        + obstruction(x < TILE - 1 ? heights[p + 1] : east?.[z * TILE], y, step)
        + obstruction(z ? heights[p - TILE] : north?.[TILE * (TILE - 1) + x], y, step)
        + obstruction(z < TILE - 1 ? heights[p + TILE] : south?.[x], y, step)
      );
      let shadow = false;
      if (x >= width && z < TILE - depth) {
        // Most rays stay within the same height array.
        for (let i = 0; i < offset.length; i++) {
          if (heights[p + offset[i]] > y + rise[i]) {
            shadow = true;
            break;
          }
        }
      } else {
        for (let i = 0; i < dz.length; i++) {
          const sx = x - i - 1, sz = z + dz[i];
          const grid = sz < TILE ? (sx >= 0 ? heights : west) : (sx >= 0 ? south : southwest);
          if (grid?.[(sz & 255) * TILE + (sx & 255)] > y + rise[i]) {
            shadow = true;
            break;
          }
        }
      }
      const exposure = 1.16 * (1 + 0.22 * Math.max(-1, Math.min(1, (y - 64) / 64)));
      const ao = (1 - 1.5 * 0.4 * blocked) * exposure;
      const ambient = SKY * ao * (1 - 0.85 * 0.85 * blocked);
      const direct = shadow ? 0 : SUN * ao;
      const c = albedo[p];
      colors[p] = 0xff000000
        | (channel((c >>> 16) & 255, ambient * 0.74 + direct * 1.14) << 16)
        | (channel((c >>> 8) & 255, ambient * 0.86 + direct) << 8)
        | channel(c & 255, ambient * 1.18 + direct * 0.8);
    }
  }
}

function side(color, daylight) {
  const factor = daylight ? SOUTH_FACE : 0.75;
  return (0xff000000 | (Math.round(((color >>> 16) & 255) * factor) << 16)
    | (Math.round(((color >>> 8) & 255) * factor) << 8) | Math.round((color & 255) * factor)) >>> 0;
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
        const cliff = side(z ? colors[index - TILE] : northEdge.colors[x], surface.albedo);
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

// Finish all lighting before painting cliffs, whose top colour comes from the
// northern tile. Only a thin border of a neighbour can see a changed tile.
export function refreshRelief(changes, tileAt) {
  const redraw = new Set();
  for (const {x, z, lod} of changes) {
    const {width, depth} = sunRay(lod);
    const update = (dx, dz, x0, z0, x1, z1) => {
      const canvas = tileAt(x + dx, z + dz, lod);
      if (!canvas?.surface || ((dx || dz) && changes.has(canvas.mapTile))) return;
      lightArea(canvas, tileAt, x0, z0, x1, z1);
      redraw.add(canvas);
      if (z1 === TILE) {
        const south = tileAt(x + dx, z + dz + 1, lod);
        if (south?.surface) redraw.add(south);
      }
    };
    update(0, 0, 0, 0, TILE, TILE);
    update(1, 0, 0, 0, width, TILE);
    update(0, -1, 0, TILE - depth, TILE, TILE);
    update(1, -1, 0, TILE - depth, width, TILE);
    update(-1, 0, TILE - 1, 0, TILE, TILE);
    update(0, 1, 0, 0, TILE, 1);
  }
  for (const canvas of redraw) {
    const {x, z, lod} = canvas.mapTile;
    drawRelief(canvas, tileAt(x, z - 1, lod));
    canvas.markReady();
  }
}

function drawRelief(canvas, north) {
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

export function makeSurface(predicted, patch, base, netherRoof) {
  const heights = heightsFor(predicted, patch, base, netherRoof);
  const colors = netherRoof ? base : new Uint32Array(base.length);
  return {colors, heights, albedo: netherRoof ? null : base,
    edge: {heights: heights.subarray(-TILE), colors: colors.subarray(-TILE)}};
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
