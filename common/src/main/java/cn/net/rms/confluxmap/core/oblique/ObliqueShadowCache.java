package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.util.Argb;
import java.util.Arrays;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.ShellShapeGeometry;

/**
 * Decoupled 5-slot 1-bit RAM shadow cache + {@code 128x128} {@code RGBA8} shadow/AO/glow unpacker
 * (Section 5.2).
 *
 * <p>RAM footprint per resident tile:
 * <ul>
 *   <li>Each geometric shadow slot stores {@code 130x130} bits ({@code 128x128} interior + 1-texel
 *       apron on every side) = {@code 2,113 B}.</li>
 *   <li>5 slots = {@code 10,565 B ≈ 10.32 KiB/tile} (~{@code 20.6 MiB} at 2,048 cached tiles).</li>
 *   <li>Self-contained 1-texel apron guarantees zero cross-tile seam even after GPU shadow-pool
 *       eviction and subsequent re-unpacking.</li>
 * </ul>
 */
public final class ObliqueShadowCache {
    public static final int SHADOW_SIZE = 128;
    public static final int APRON_SIZE = 130; // 128 + 2
    public static final int APRON_BITS = APRON_SIZE * APRON_SIZE; // 16,900
    public static final int BYTES_PER_SLOT = (APRON_BITS + 7) / 8; // 2,113 bytes
    public static final int TOTAL_RAM_BYTES_PER_TILE = BYTES_PER_SLOT * DaylightAtmosphere.SHADOW_SLOT_COUNT; // 10,565 B
    public static final int MAX_SHADOW_STEPS = 32;
    /** Highest 2.5D tile LOD that carries decoupled 128x128 shadows (LOD 0..6, all map LODs). */
    public static final int MAX_SHADOW_LOD = 6;
    private static final float STEP_SIZE = 1.0f;
    private static final int MAX_STEPS = MAX_SHADOW_STEPS;

    /**
     * World-block length of one shadow ray step at {@code lod}: LOD 0-1 step by 1 block, while
     * coarse LODs step by one shadow texel ({@code 1 << (lod - 1)} blocks) so ray cost and the
     * shadow footprint stay proportional to the 128x128 shadow grid at every zoom level.
     */
    public static double shadowStepScale(final int lod) {
        return lod <= 1 ? 1.0 : (double) (1 << (lod - 1));
    }

    /** World-block padding around a tile's shadow footprint whose change can affect its shadows. */
    public static double shadowFootprintPad(final int lod) {
        return MAX_SHADOW_STEPS * shadowStepScale(lod) + 4.0;
    }

    private static final int WARM_GLOW_R = 255;
    private static final int WARM_GLOW_G = 186;
    private static final int WARM_GLOW_B = 92;

    /** Per-tile 5-slot 1-bit RAM cache entry with generation-checked commits. */
    public static final class TileShadowSlots {
        private final byte[][] slots = new byte[DaylightAtmosphere.SHADOW_SLOT_COUNT][BYTES_PER_SLOT];
        private volatile int computedMask;
        private int generation;

        public boolean isSlotComputed(final int slot) {
            return (computedMask & (1 << slot)) != 0;
        }

        public int computedMask() {
            return computedMask & 0x1F;
        }

        public synchronized int generation() {
            return generation;
        }

        public synchronized void invalidateAll() {
            generation++;
            computedMask = 0;
            for (int i = 0; i < slots.length; i++) {
                Arrays.fill(slots[i], (byte) 0);
            }
        }

        public int ramBytes() {
            return TOTAL_RAM_BYTES_PER_TILE;
        }

        synchronized boolean commitSlot(final int slot, final int expectedGeneration, final byte[] bits) {
            if (generation != expectedGeneration) {
                return false;
            }
            System.arraycopy(bits, 0, slots[slot], 0, BYTES_PER_SLOT);
            computedMask |= (1 << slot);
            return true;
        }

        public synchronized boolean getBit(final int slot, final int ax, final int ay) {
            final int bitIdx = ay * APRON_SIZE + ax;
            return ((slots[slot][bitIdx >>> 3] >>> (bitIdx & 7)) & 1) != 0;
        }

        synchronized byte[] copySlot(final int slot) {
            return slots[slot].clone();
        }

        synchronized byte[] copySlotIfComputed(final int slot) {
            if (slot < 0 || slot >= slots.length || (computedMask & (1 << slot)) == 0) {
                return null;
            }
            return slots[slot].clone();
        }
    }

    private ObliqueShadowCache() {
    }

    /**
     * Computes one geometric shadow slot ({@code 0..4}) into a local buffer and commits it to
     * {@code entry} only if no {@link TileShadowSlots#invalidateAll()} occurred concurrently.
     *
     * @return {@code true} if the slot was committed, {@code false} if invalidated in flight
     */
    public static boolean computeSlot(
        final TileShadowSlots entry,
        final int slot,
        final ObliqueTileKey key,
        final ObliqueProjection projection,
        final ObliqueColumnSource view,
        final ObliqueTileRasterizer.SurfaceHitBuffer interiorHits
    ) {
        final int expectedGen = entry.generation();
        final byte[] localBits = new byte[BYTES_PER_SLOT];
        final DaylightAtmosphere.SunDirection sun = DaylightAtmosphere.sunDirection(slot);
        final float stepScale = (float) shadowStepScale(key.lod());
        final double stepX = sun.dx() * (double) STEP_SIZE * stepScale;
        final float stepY = sun.dy() * STEP_SIZE * stepScale;
        final double stepZ = sun.dz() * (double) STEP_SIZE * stepScale;

        final double originU = key.originU();
        final double originV = key.originV();

        // Pre-index local chunk grid + predicted region tables (zero HashMap lookups in inner loop!)
        final LocalChunkGrid probe = new LocalChunkGrid(view, key, projection, stepScale);
        final float maxWorldY = probe.maxLocalY + 1.0f;
        final double upp = key.spanUnits() / (double) ObliqueTileRasterizer.BASE_SIZE;
        final double[] apronHit = new double[3];

        for (int ay = 0; ay < APRON_SIZE; ay++) {
            final int sy = ay - 1; // [-1 .. 128]
            final boolean interiorY = sy >= 0 && sy < SHADOW_SIZE;
            // Align apron sample center with base pixel (sy*2) so interior & apron agree identically
            final double vCenter = originV + (sy * 2 + 0.5) * upp;
            for (int ax = 0; ax < APRON_SIZE; ax++) {
                final int sx = ax - 1; // [-1 .. 128]
                final boolean interior = interiorY && sx >= 0 && sx < SHADOW_SIZE;

                double wx, wz;
                float wy;
                if (interior && interiorHits != null) {
                    final int idx = sy * SHADOW_SIZE + sx;
                    if ((interiorHits.surfaceFlags[idx] & ObliqueTileRasterizer.SurfaceHitBuffer.HIT_VALID) == 0) {
                        continue;
                    }
                    wx = interiorHits.hitWorldX(idx);
                    wy = interiorHits.hitWy[idx];
                    wz = interiorHits.hitWorldZ(idx);
                } else {
                    final double uCenter = originU + (sx * 2 + 0.5) * upp;
                    if (!probe.pickApronSurface(uCenter, vCenter, projection, apronHit)) {
                        continue;
                    }
                    wx = apronHit[0];
                    wy = (float) apronHit[1];
                    wz = apronHit[2];
                }

                // Small normal/sun bias to avoid self-intersection on flat surfaces
                final boolean shadowed = marchShadowRay(
                    wx + sun.dx() * (0.45 * stepScale),
                    wy + (0.22f * stepScale) + sun.dy() * (0.45f * stepScale),
                    wz + sun.dz() * (0.45 * stepScale),
                    stepX, stepY, stepZ, maxWorldY, probe
                );
                if (shadowed) {
                    final int bitIdx = ay * APRON_SIZE + ax;
                    localBits[bitIdx >>> 3] |= (byte) (1 << (bitIdx & 7));
                }
            }
        }
        return entry.commitSlot(slot, expectedGen, localBits);
    }

    private static boolean marchShadowRay(
        double rx, float ry, double rz,
        final double stepX, final float stepY, final double stepZ,
        final float maxWorldY,
        final LocalChunkGrid probe
    ) {
        for (int s = 0; s < MAX_STEPS; s++) {
            rx += stepX;
            ry += stepY;
            rz += stepZ;
            if (ry > maxWorldY) {
                return false;
            }
            if (probe.isOccluder(rx, ry, rz)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Unpacks the {@code 130x130} 1-bit RAM shadow slot for {@code preset} into a GPU-ready
     * {@code 128x128} {@code RGBA8} overlay texture (Section 5.2):
     * <ol>
     *   <li>5-tap cross PCF soft edge using the self-contained {@code 130x130} apron (0 seam).</li>
     *   <li>{@link ChunkShell} corner, cliff-base, overhang, and under-canopy AO.</li>
     *   <li>Smooth {@code blockLight (0..15)} shadow deduction.</li>
     *   <li>Dusk/night warm torch/lantern/lava glow (with soft radial bloom) in the same
     *       {@code RGBA8} texture.</li>
     *   <li>Bleed-free transparent-edge RGB propagation preventing dark halos under hardware
     *       {@code LINEAR + CLAMP_TO_EDGE} filtering.</li>
     * </ol>
     */
    /** 16-entry LUT for {@code Math.pow(max(0, (bl - 3) / 12.0), 1.35)} avoiding per-pixel Math.pow. */
    private static final float[] BLOCK_LIGHT_GLOW_LUT = new float[16];
    /** Precomputed radial bloom falloff tables for radius 2 (5x5) and radius 4 (9x9). */
    private static final float[] BLOOM_FALLOFF_R2 = new float[25];
    private static final float[] BLOOM_FALLOFF_R4 = new float[81];
    private static final ThreadLocal<float[]> GLOW_FIELD_SCRATCH =
        ThreadLocal.withInitial(() -> new float[SHADOW_SIZE * SHADOW_SIZE]);
    private static final ThreadLocal<int[]> DILATE_COPY_SCRATCH =
        ThreadLocal.withInitial(() -> new int[SHADOW_SIZE * SHADOW_SIZE]);

    static {
        for (int bl = 4; bl < 16; bl++) {
            final float norm = (bl - 3.0f) / 12.0f;
            BLOCK_LIGHT_GLOW_LUT[bl] = (float) Math.pow(norm, 1.35);
        }
        initBloomLut(BLOOM_FALLOFF_R2, 2);
        initBloomLut(BLOOM_FALLOFF_R4, 4);
    }

    private static void initBloomLut(final float[] lut, final int radius) {
        final int dim = radius * 2 + 1;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                final float dist = (float) Math.sqrt(dx * dx + dy * dy);
                final float val;
                if (dist > radius + 0.25f) {
                    val = 0.0f;
                } else {
                    final float falloff = 1.0f - dist / (radius + 0.5f);
                    val = falloff * falloff * 0.72f;
                }
                lut[(dy + radius) * dim + (dx + radius)] = val;
            }
        }
    }

    public static int[] unpackRgba8Overlay(
        final TileShadowSlots entry,
        final DaylightAtmosphere.HourPreset preset,
        final ObliqueTileRasterizer.SurfaceHitBuffer hits,
        final ObliqueColumnSource view
    ) {
        return unpackRgba8Overlay(entry, preset, hits, view, null);
    }

    public static int[] unpackRgba8Overlay(
        final TileShadowSlots entry,
        final DaylightAtmosphere.HourPreset preset,
        final ObliqueTileRasterizer.SurfaceHitBuffer hits,
        final ObliqueColumnSource view,
        final int[] outRgba
    ) {
        final int slot = preset.shadowSlot();
        // Snapshot the 2,113-byte slot atomically under the monitor instead of 81,920 synchronized getBit() calls.
        // Return null if entry was invalidated concurrently so callers keep their previous valid texture.
        final byte[] slotBits;
        if (entry != null) {
            slotBits = entry.copySlotIfComputed(slot);
            if (slotBits == null) {
                return null;
            }
        } else {
            slotBits = null;
        }
        final int pixelCount = SHADOW_SIZE * SHADOW_SIZE;
        final int[] rgba;
        if (outRgba != null && outRgba.length >= pixelCount) {
            rgba = outRgba;
            Arrays.fill(rgba, 0, pixelCount, 0);
        } else {
            rgba = new int[pixelCount];
        }

        // Precompute soft radial blockLight bloom field for warm night lights (reuse ThreadLocal scratch)
        final boolean hasNightGlow = hits != null && preset.nightGlowStrength() > 0.01f;
        final float[] glowField;
        if (hasNightGlow) {
            glowField = GLOW_FIELD_SCRATCH.get();
            Arrays.fill(glowField, 0.0f);
        } else {
            glowField = null;
        }
        if (hasNightGlow) {
            final float nightGlowStrength = preset.nightGlowStrength();
            for (int sy = 0; sy < SHADOW_SIZE; sy++) {
                final int row = sy * SHADOW_SIZE;
                for (int sx = 0; sx < SHADOW_SIZE; sx++) {
                    final int idx = row + sx;
                    if ((hits.surfaceFlags[idx] & ObliqueTileRasterizer.SurfaceHitBuffer.HIT_VALID) == 0) continue;
                    final int bl = hits.blockLight[idx] & 0xF;
                    final boolean emissive = (hits.surfaceFlags[idx] & ObliqueTileRasterizer.SurfaceHitBuffer.HIT_EMISSIVE) != 0;
                    if (bl >= 4 || emissive) {
                        final float baseGlow = (emissive ? 1.0f : BLOCK_LIGHT_GLOW_LUT[bl]) * nightGlowStrength;
                        if (baseGlow > glowField[idx]) {
                            glowField[idx] = baseGlow;
                        }
                        // Small soft radial bloom around bright emitters (blockLight >= 11)
                        if (bl >= 11 || emissive) {
                            final int radius = emissive ? 4 : 2;
                            final float[] lut = emissive ? BLOOM_FALLOFF_R4 : BLOOM_FALLOFF_R2;
                            final int dim = radius * 2 + 1;
                            final int minDy = Math.max(-radius, -sy);
                            final int maxDy = Math.min(radius, SHADOW_SIZE - 1 - sy);
                            final int minDx = Math.max(-radius, -sx);
                            final int maxDx = Math.min(radius, SHADOW_SIZE - 1 - sx);
                            for (int dy = minDy; dy <= maxDy; dy++) {
                                final int nRow = (sy + dy) * SHADOW_SIZE;
                                final int lutRow = (dy + radius) * dim + radius;
                                for (int dx = minDx; dx <= maxDx; dx++) {
                                    final float factor = lut[lutRow + dx];
                                    if (factor <= 0.0f) continue;
                                    final float gVal = baseGlow * factor;
                                    final int nIdx = nRow + sx + dx;
                                    if (gVal > glowField[nIdx]) {
                                        glowField[nIdx] = gVal;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        final int sR = Argb.red(preset.shadowRgb());
        final int sG = Argb.green(preset.shadowRgb());
        final int sB = Argb.blue(preset.shadowRgb());
        final float maxShadowA = preset.maxShadowAlpha();
        final float aoStrength = preset.aoStrength();
        final ChunkProbeCache aoProbe = view != null ? new ChunkProbeCache(view) : null;

        // Time-of-day sky reflection sheen & sunlit ripple crest parameters for water surfaces
        final int waterSheenR;
        final int waterSheenG;
        final int waterSheenB;
        final float waterBaseSheen;
        final float waterCrestSheen;
        final int hour24 = preset.hour24();
        if (preset.night()) {
            waterSheenR = 168;
            waterSheenG = 200;
            waterSheenB = 242;
            waterBaseSheen = 0.008f;
            waterCrestSheen = 0.100f;
        } else if (hour24 == 18) {
            waterSheenR = 255;
            waterSheenG = 208;
            waterSheenB = 138;
            waterBaseSheen = 0.022f;
            waterCrestSheen = 0.260f;
        } else if (hour24 == 6) {
            waterSheenR = 255;
            waterSheenG = 218;
            waterSheenB = 168;
            waterBaseSheen = 0.020f;
            waterCrestSheen = 0.220f;
        } else if (hour24 == 8 || hour24 == 16) {
            waterSheenR = 252;
            waterSheenG = 245;
            waterSheenB = 224;
            waterBaseSheen = 0.015f;
            waterCrestSheen = 0.180f;
        } else {
            waterSheenR = 225;
            waterSheenG = 246;
            waterSheenB = 255;
            waterBaseSheen = 0.012f;
            waterCrestSheen = 0.160f;
        }
        boolean hasBrightOverlay = preset.nightGlowStrength() > 0.01f;

        for (int sy = 0; sy < SHADOW_SIZE; sy++) {
            final int ay = sy + 1; // interior [1..128] inside 130x130
            final int row = sy * SHADOW_SIZE;
            for (int sx = 0; sx < SHADOW_SIZE; sx++) {
                final int ax = sx + 1;
                final int idx = row + sx;

                // 1. Crisp 5-tap center-weighted PCF from 130x130 1-bit apron (pairs with GPU LINEAR
                //    filtering without double-blurring high-zoom shadows into wide blobs).
                float pcfShadow = 0.0f;
                if (slotBits != null) {
                    final int centerBit = ay * APRON_SIZE + ax;
                    int acc = 0;
                    final int upBit = centerBit - APRON_SIZE;
                    if (((slotBits[upBit >>> 3] >>> (upBit & 7)) & 1) != 0) acc += 1;
                    final int leftBit = centerBit - 1;
                    if (((slotBits[leftBit >>> 3] >>> (leftBit & 7)) & 1) != 0) acc += 1;
                    if (((slotBits[centerBit >>> 3] >>> (centerBit & 7)) & 1) != 0) acc += 4;
                    final int rightBit = centerBit + 1;
                    if (((slotBits[rightBit >>> 3] >>> (rightBit & 7)) & 1) != 0) acc += 1;
                    final int downBit = centerBit + APRON_SIZE;
                    if (((slotBits[downBit >>> 3] >>> (downBit & 7)) & 1) != 0) acc += 1;
                    pcfShadow = acc * (1.0f / 8.0f);
                }

                // 2. ChunkShell local AO + blockLight deduction (softened contact AO on water edges)
                float ao = 0.0f;
                int bl = 0;
                boolean isWater = false;
                if (hits != null && (hits.surfaceFlags[idx] & ObliqueTileRasterizer.SurfaceHitBuffer.HIT_VALID) != 0) {
                    bl = hits.blockLight[idx] & 0xF;
                    isWater = (hits.surfaceFlags[idx] & ObliqueTileRasterizer.SurfaceHitBuffer.HIT_WATER) != 0;
                    if (aoProbe != null) {
                        final int bwx = (int) Math.floor(hits.hitWorldX(idx));
                        final int bwy = (int) Math.floor(hits.hitWy[idx] - 0.05f);
                        final int bwz = (int) Math.floor(hits.hitWorldZ(idx));
                        final float rawAo = aoProbe.computeShellAo(bwx, bwy, bwz);
                        ao = isWater ? rawAo * 0.55f : rawAo;
                    }
                }

                // Smoothly deduct shadow under artificial blockLight (0..15)
                final float lightNorm = bl / 15.0f;
                final float lightDeduct = 1.0f - 0.88f * lightNorm;
                final float effShadowA = Math.min(0.72f,
                    (pcfShadow * maxShadowA + ao * aoStrength) * lightDeduct);

                final float glow = glowField != null ? glowField[idx] : 0.0f;
                if (glow > 0.015f) {
                    // Night/dusk warm torchlight/lantern/lava overlay in the same RGBA8 texture
                    final float glowA = Math.min(0.76f, glow * 0.68f);
                    final float netShadow = effShadowA * (1.0f - Math.min(1.0f, glow * 1.4f));
                    final float totalA = Math.max(glowA, netShadow);
                    if (totalA <= 0.004f) {
                        rgba[idx] = 0x00000000;
                    } else {
                        final float gw = glowA / (glowA + netShadow + 1e-4f);
                        final float sw = 1.0f - gw;
                        final int r = clamp255(Math.round(WARM_GLOW_R * gw + sR * sw));
                        final int g = clamp255(Math.round(WARM_GLOW_G * gw + sG * sw));
                        final int b = clamp255(Math.round(WARM_GLOW_B * gw + sB * sw));
                        rgba[idx] = Argb.pack(clamp255(Math.round(totalA * 255.0f)), r, g, b);
                    }
                } else if (isWater) {
                    // Sunlit water sky sheen + world-locked ripple glint, attenuated by shadow & contact AO
                    final float sunlit = Math.max(0.0f, 1.0f - pcfShadow * 1.25f)
                        * (1.0f - Math.min(1.0f, ao * 1.5f));
                    final float sheenA = sunlit > 0.01f
                        ? (waterBaseSheen + waterCrestSheen * waterRippleFactor(hits.hitWorldX(idx), hits.hitWorldZ(idx))) * sunlit
                        : 0.0f;
                    if (sheenA > 0.004f) {
                        hasBrightOverlay = true;
                        if (effShadowA <= 0.004f) {
                            rgba[idx] = Argb.pack(clamp255(Math.round(sheenA * 255.0f)), waterSheenR, waterSheenG, waterSheenB);
                        } else {
                            final float totalA = Math.max(sheenA, effShadowA);
                            final float ww = sheenA / (sheenA + effShadowA + 1e-4f);
                            final float sw = 1.0f - ww;
                            final int r = clamp255(Math.round(waterSheenR * ww + sR * sw));
                            final int g = clamp255(Math.round(waterSheenG * ww + sG * sw));
                            final int b = clamp255(Math.round(waterSheenB * ww + sB * sw));
                            rgba[idx] = Argb.pack(clamp255(Math.round(totalA * 255.0f)), r, g, b);
                        }
                    } else if (effShadowA > 0.004f) {
                        rgba[idx] = Argb.pack(clamp255(Math.round(effShadowA * 255.0f)), sR, sG, sB);
                    } else {
                        rgba[idx] = (sR << 16) | (sG << 8) | sB;
                    }
                } else if (effShadowA > 0.004f) {
                    rgba[idx] = Argb.pack(clamp255(Math.round(effShadowA * 255.0f)), sR, sG, sB);
                } else {
                    // Transparent pixel; RGB will be bleed-protected in pass 2 below
                    rgba[idx] = (sR << 16) | (sG << 8) | sB;
                }
            }
        }

        // 5. Bleed-free transparent-edge RGB dilation (Section 5.2):
        // Prevents hardware LINEAR sampling from interpolating dark shadowRgb into warm glow or water sheen.
        if (hasBrightOverlay) {
            dilateTransparentRgb(rgba);
        }
        return rgba;
    }

    private static float waterRippleFactor(final double wx, final double wz) {
        // Low-frequency organic phase warp breaks up regular grid/dot repetition
        final double warp = Math.sin(wx * 0.045 + wz * 0.031) * 1.6
            + Math.sin(wx * -0.029 + wz * 0.053 + 2.1) * 1.2;
        // Elongated wave bands (~22-block crest spacing) with gentle cross-swell
        final double w1 = Math.sin(wz * 0.28 + wx * 0.06 + warp);
        final double w2 = Math.sin(wz * 0.19 - wx * 0.09 + warp * 0.65 + 1.7);
        final double patch = 0.65 + 0.35 * Math.sin(wx * 0.038 - wz * 0.024 + 0.9);
        final float crest = (float) Math.max(0.0, (w1 * 0.62 + w2 * 0.38) * 0.5 + 0.5);
        return (float) (crest * crest * crest * patch);
    }

    private static float computeShellAo(
        final ObliqueColumnSource view,
        final int wx, final int wy, final int wz
    ) {
        float ao = 0.0f;
        final int dW = view.neighborSurfaceY(wx - 1, wz, wy) - wy;
        if (dW == 1) ao += 0.10f; else if (dW >= 2) ao += 0.26f;
        final int dE = view.neighborSurfaceY(wx + 1, wz, wy) - wy;
        if (dE == 1) ao += 0.10f; else if (dE >= 2) ao += 0.26f;
        final int dN = view.neighborSurfaceY(wx, wz - 1, wy) - wy;
        if (dN == 1) ao += 0.10f; else if (dN >= 2) ao += 0.26f;
        final int dS = view.neighborSurfaceY(wx, wz + 1, wy) - wy;
        if (dS == 1) ao += 0.10f; else if (dS >= 2) ao += 0.26f;

        final int clearance = view.overheadClearance(wx, wy, wz);
        if (clearance <= 8) {
            // Strong dark crevice AO directly under bridges, arches, and tree canopies
            ao += (1.0f - (clearance - 1) / 8.0f) * 0.70f;
        }
        return Math.min(1.0f, ao);
    }

    private static void dilateTransparentRgb(final int[] rgba) {
        final int[] copy = DILATE_COPY_SCRATCH.get();
        System.arraycopy(rgba, 0, copy, 0, rgba.length);
        for (int y = 0; y < SHADOW_SIZE; y++) {
            final int row = y * SHADOW_SIZE;
            for (int x = 0; x < SHADOW_SIZE; x++) {
                final int idx = row + x;
                if (Argb.alpha(copy[idx]) != 0) continue;
                int sumR = 0, sumG = 0, sumB = 0, sumW = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    final int ny = y + dy;
                    if (ny < 0 || ny >= SHADOW_SIZE) continue;
                    final int nRow = ny * SHADOW_SIZE;
                    for (int dx = -1; dx <= 1; dx++) {
                        final int nx = x + dx;
                        if (nx < 0 || nx >= SHADOW_SIZE) continue;
                        final int nc = copy[nRow + nx];
                        final int na = Argb.alpha(nc);
                        if (na > 0) {
                            sumR += Argb.red(nc) * na;
                            sumG += Argb.green(nc) * na;
                            sumB += Argb.blue(nc) * na;
                            sumW += na;
                        }
                    }
                }
                if (sumW > 0) {
                    rgba[idx] = ((sumR / sumW) << 16) | ((sumG / sumW) << 8) | (sumB / sumW);
                }
            }
        }
    }

    private static int clamp255(final int v) {
        return v < 0 ? 0 : Math.min(255, v);
    }

    /**
     * Flat local chunk-shell + predicted-region lookup table covering the tile's projected
     * footprint + {@code MAX_SHADOW_STEPS * stepScale + 4} margin, eliminating every HashMap and
     * ThreadLocal lookup inside both the 130x130 shadow ray-marching inner loop and the 516 apron
     * ray picks. Coarse LOD 5-6 footprints switch to a bounded world-aligned height grid
     * ({@link CoarseHeightGrid}) so per-tile cost stays fixed instead of scaling with world area.
     */
    private static final class LocalChunkGrid {
        /** Flat chunk-cell cap covering every LOD 0-4 shadow footprint (~14,162 chunks at LOD 4). */
        private static final int MAX_FLAT_CHUNK_CELLS = 16_384;
        /**
         * Coarse LOD 5-6 height-grid cap (~51k cells at LOD 5, ~49k at LOD 6 with the full
         * [-64..384] world Y range). Bounds shadow memory and construction cost per tile.
         */
        private static final int MAX_COARSE_HEIGHT_CELLS = 1 << 18;
        private static final short NO_HEIGHT = Short.MIN_VALUE;

        private final ObliqueColumnSource view;
        private final CompositeColumnView.PredictedSource pred;
        private final int predSampleLod;
        private final int minCx, minCz, widthC, heightC;
        private final ChunkShell[] shells;
        private final boolean[] explored;
        private final CoarseHeightGrid coarseGrid;
        private final int minRx, minRz, widthR, heightR;
        private final short[][] predSolidRegions;
        private final short[][] predSurfaceRegions;
        final int minLocalY;
        final int maxLocalY;

        LocalChunkGrid(
            final ObliqueColumnSource view,
            final ObliqueTileKey key,
            final ObliqueProjection proj,
            final float stepScale
        ) {
            this.view = view;
            this.pred = view.predictedSource();
            this.predSampleLod = key.lod() >= 2 ? Math.min(4, key.lod() - 1) : 0;
            final int span = key.spanUnits();
            final double margin = shadowFootprintPad(key.lod());
            final int viewMinY = Math.max(-64, view.globalMinY());
            final int viewMaxY = Math.min(384, Math.max(viewMinY + 1, view.globalMaxY()));
            final double originU = key.originU();
            final double originV = key.originV();
            final double invVScale = 1.0 / proj.verticalScale();
            final double rzMin = originV * invVScale + viewMinY - margin;
            final double rzMax = (originV + span) * invVScale + viewMaxY + margin;
            final int[] wb = new int[4];
            ObliqueTileRasterizer.viewBoxToWorldBounds(proj.yaw(), originU - margin, originU + span + margin, rzMin, rzMax, wb);
            this.minCx = wb[0] >> 4;
            final int maxCx = wb[1] >> 4;
            this.minCz = wb[2] >> 4;
            final int maxCz = wb[3] >> 4;
            this.widthC = Math.max(1, maxCx - minCx + 1);
            this.heightC = Math.max(1, maxCz - minCz + 1);
            final long totalLong = (long) widthC * heightC;

            // Pre-index predicted region solid/surface height tables (typically 1-4 regions)
            this.minRx = minCx >> 4;
            final int maxRx = maxCx >> 4;
            this.minRz = minCz >> 4;
            final int maxRz = maxCz >> 4;
            this.widthR = Math.max(1, maxRx - minRx + 1);
            this.heightR = Math.max(1, maxRz - minRz + 1);
            int predMaxY = Integer.MIN_VALUE;
            if (pred != null && key.lod() <= 1 && widthR * heightR <= 64) {
                this.predSolidRegions = new short[widthR * heightR][];
                this.predSurfaceRegions = new short[widthR * heightR][];
                for (int drz = 0; drz < heightR; drz++) {
                    final int rz = minRz + drz;
                    for (int drx = 0; drx < widthR; drx++) {
                        final int rx = minRx + drx;
                        final int rIdx = drz * widthR + drx;
                        this.predSolidRegions[rIdx] = pred.regionSolidTopY(rx, rz);
                        this.predSurfaceRegions[rIdx] = pred.regionSurfaceY(rx, rz);
                        final int rMax = pred.regionMaxSolidY(rx, rz);
                        if (rMax > predMaxY) predMaxY = rMax;
                    }
                }
            } else {
                this.predSolidRegions = null;
                this.predSurfaceRegions = null;
                if (pred != null) predMaxY = pred.defaultMaxY();
            }

            final ChunkShell[] flatShells;
            final boolean[] flatExplored;
            CoarseHeightGrid builtCoarse = null;
            // The flat array covers LOD 0-4 (~14,162 chunks at LOD 4 with full world Y range).
            // LOD 5-6 footprints exceed that bound; use a bounded world-aligned height grid instead.
            if (totalLong <= MAX_FLAT_CHUNK_CELLS) {
                final int total = (int) totalLong;
                flatShells = new ChunkShell[total];
                flatExplored = new boolean[total];
                final int[] chunkBounds = new int[2];
                int minY = pred != null ? pred.defaultMinY() : Integer.MAX_VALUE;
                int maxY = predMaxY;
                for (int dz = 0; dz < heightC; dz++) {
                    final int cz = minCz + dz;
                    final int row = dz * widthC;
                    for (int dx = 0; dx < widthC; dx++) {
                        final int cx = minCx + dx;
                        final ChunkShell s = view.getShell(cx, cz);
                        final int idx = row + dx;
                        flatShells[idx] = s;
                        final boolean isExplored = s != null || view.isChunkExplored(cx, cz);
                        flatExplored[idx] = isExplored;
                        if (s != null && !s.isEmpty()) {
                            if (s.minY() < minY) minY = s.minY();
                            if (s.maxY() > maxY) maxY = s.maxY();
                        } else if (s == null && isExplored && view.chunkYBounds(cx, cz, chunkBounds)) {
                            final int k1MinY = chunkBounds[0] - ObliqueTileRasterizer.MAX_K1_SKIRT_DEPTH;
                            if (k1MinY < minY) minY = k1MinY;
                            if (chunkBounds[1] > maxY) maxY = chunkBounds[1];
                        }
                    }
                }
                this.minLocalY = minY == Integer.MAX_VALUE ? -64 : minY;
                this.maxLocalY = maxY == Integer.MIN_VALUE ? 256 : maxY;
            } else {
                flatShells = null;
                flatExplored = null;
                builtCoarse = CoarseHeightGrid.build(view, wb, stepScale, viewMinY, viewMaxY);
                if (builtCoarse != null) {
                    this.minLocalY = builtCoarse.minY;
                    this.maxLocalY = builtCoarse.maxY;
                } else {
                    this.minLocalY = viewMinY;
                    this.maxLocalY = viewMaxY;
                }
            }
            this.shells = flatShells;
            this.explored = flatExplored;
            this.coarseGrid = builtCoarse;
        }

        /**
         * Bounded world-aligned coarse-LOD height grid for {@code LOD 5-6} shadow ray-marching
         * and apron picking. Cell size equals the shadow step ({@code stepScale}, 16-32 blocks),
         * so the grid holds ~50k cells regardless of zoom instead of scanning ~50k-190k chunks.
         * Each cell stores the top occluding span (top/bottom), the next occluding surface below
         * (ground) for floating layers, and the fixed-point visible surface height for apron picks.
         * Sampling at world-aligned cell centers keeps neighboring tiles seam-consistent.
         */
        private static final class CoarseHeightGrid {
            private final int cellSize;
            private final int minCellX, minCellZ, width, height;
            private final short[] topY;
            private final short[] bottomY;
            private final short[] groundY;
            private final short[] surfaceFixed;
            final int minY;
            final int maxY;

            private CoarseHeightGrid(
                final int cellSize,
                final int minCellX,
                final int minCellZ,
                final int width,
                final int height,
                final short[] topY,
                final short[] bottomY,
                final short[] groundY,
                final short[] surfaceFixed,
                final int minY,
                final int maxY
            ) {
                this.cellSize = cellSize;
                this.minCellX = minCellX;
                this.minCellZ = minCellZ;
                this.width = width;
                this.height = height;
                this.topY = topY;
                this.bottomY = bottomY;
                this.groundY = groundY;
                this.surfaceFixed = surfaceFixed;
                this.minY = minY;
                this.maxY = maxY;
            }

            static CoarseHeightGrid build(
                final ObliqueColumnSource view,
                final int[] worldBounds,
                final float stepScale,
                final int viewMinY,
                final int viewMaxY
            ) {
                final int cs = Math.max(1, Math.round(stepScale));
                final int minCellX = Math.floorDiv(worldBounds[0], cs) - 1;
                final int maxCellX = Math.floorDiv(worldBounds[1], cs) + 1;
                final int minCellZ = Math.floorDiv(worldBounds[2], cs) - 1;
                final int maxCellZ = Math.floorDiv(worldBounds[3], cs) + 1;
                final long w = (long) maxCellX - minCellX + 1;
                final long h = (long) maxCellZ - minCellZ + 1;
                if (w <= 0 || h <= 0 || w > Integer.MAX_VALUE || h > Integer.MAX_VALUE
                    || w * h > MAX_COARSE_HEIGHT_CELLS) {
                    return null;
                }
                final int width = (int) w;
                final int height = (int) h;
                final int total = width * height;
                final short[] topY = new short[total];
                final short[] bottomY = new short[total];
                final short[] groundY = new short[total];
                final short[] surfaceFixed = new short[total];
                Arrays.fill(topY, NO_HEIGHT);
                Arrays.fill(bottomY, NO_HEIGHT);
                Arrays.fill(groundY, NO_HEIGHT);
                Arrays.fill(surfaceFixed, NO_HEIGHT);

                int minSeen = Integer.MAX_VALUE;
                int maxSeen = Integer.MIN_VALUE;
                final int[] heights = new int[2];
                for (int gz = 0; gz < height; gz++) {
                    final int cellZ = minCellZ + gz;
                    final int wz = cellZ * cs + (cs >> 1);
                    final int row = gz * width;
                    for (int gx = 0; gx < width; gx++) {
                        final int cellX = minCellX + gx;
                        final int wx = cellX * cs + (cs >> 1);
                        short top = NO_HEIGHT;
                        short bottom = NO_HEIGHT;
                        short ground = NO_HEIGHT;
                        short surf = NO_HEIGHT;
                        final ChunkShell shell = view.getShell(wx >> 4, wz >> 4);
                        if (shell != null) {
                            if (!shell.isEmpty()) {
                                final int colIdx = ((wz & 15) << 4) | (wx & 15);
                                final int start = shell.columnStart(colIdx);
                                final int end = shell.columnEnd(colIdx);
                                if (start < end) {
                                    final int surfNodeY = shell.nodeYTop(start);
                                    final ShellShape surfShape = shell.nodeShape(start);
                                    final int fixed;
                                    if (surfShape == ShellShape.FLUID_SURFACE) {
                                        fixed = surfNodeY * 16 + 14;
                                    } else if (surfShape == ShellShape.SLAB_BOTTOM
                                        || surfShape == ShellShape.SNOW_LAYER) {
                                        fixed = surfNodeY * 16 + ((shell.nodeMeta(start) & 0xF) + 1);
                                    } else {
                                        fixed = surfNodeY * 16 + 16;
                                    }
                                    surf = clampFixed(fixed);
                                    int first = -1;
                                    int second = -1;
                                    for (int i = start; i < end; i++) {
                                        if (!isCoarseOccluderNode(shell, i)) {
                                            continue;
                                        }
                                        if (first < 0) {
                                            first = i;
                                        } else {
                                            second = i;
                                            break;
                                        }
                                    }
                                    if (first >= 0) {
                                        top = clampHeight(shell.nodeYTop(first));
                                        bottom = clampHeight(shell.nodeYBottom(first));
                                    }
                                    if (second >= 0) {
                                        ground = clampHeight(shell.nodeYTop(second));
                                    }
                                }
                            }
                        } else if (view.shadowHeights(wx, wz, heights)) {
                            final int solid = heights[0];
                            final int surface = heights[1];
                            top = clampHeight(solid);
                            // A single heightfield column is solid from below (no floating layer).
                            bottom = NO_HEIGHT;
                            ground = NO_HEIGHT;
                            surf = clampFixed(surface > solid ? surface * 16 + 14 : (surface + 1) * 16);
                        }
                        final int idx = row + gx;
                        topY[idx] = top;
                        bottomY[idx] = bottom;
                        groundY[idx] = ground;
                        surfaceFixed[idx] = surf;
                        if (top != NO_HEIGHT) {
                            if (top < minSeen) minSeen = top;
                            if (top > maxSeen) maxSeen = top;
                        }
                        if (bottom != NO_HEIGHT && bottom < minSeen) {
                            minSeen = bottom;
                        }
                        if (ground != NO_HEIGHT) {
                            if (ground < minSeen) minSeen = ground;
                            if (ground > maxSeen) maxSeen = ground;
                        }
                        if (surf != NO_HEIGHT) {
                            final int surfaceFloor = Math.floorDiv(surf, 16);
                            if (surfaceFloor < minSeen) minSeen = surfaceFloor;
                            if (surfaceFloor > maxSeen) maxSeen = surfaceFloor;
                        }
                    }
                }
                if (maxSeen == Integer.MIN_VALUE) {
                    minSeen = viewMinY;
                    maxSeen = viewMaxY;
                }
                return new CoarseHeightGrid(
                    cs, minCellX, minCellZ, width, height,
                    topY, bottomY, groundY, surfaceFixed, minSeen, maxSeen
                );
            }

            private static boolean isCoarseOccluderNode(final ChunkShell shell, final int nodeIdx) {
                final ShellShape shape = shell.nodeShape(nodeIdx);
                if (CompositeColumnView.isNonOccludingAoShape(shape)) {
                    return false;
                }
                return (shell.nodeFlags(nodeIdx) & (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT)) == 0;
            }

            private static short clampHeight(final int y) {
                return (short) Math.max(NO_HEIGHT + 1, Math.min(Short.MAX_VALUE, y));
            }

            private static short clampFixed(final int y16) {
                return (short) Math.max(NO_HEIGHT + 1, Math.min(Short.MAX_VALUE, y16));
            }

            boolean isOccluder(final int wx, final float wy, final int wz) {
                final int gx = Math.floorDiv(wx, cellSize) - minCellX;
                final int gz = Math.floorDiv(wz, cellSize) - minCellZ;
                if (gx < 0 || gx >= width || gz < 0 || gz >= height) {
                    return false;
                }
                final int idx = gz * width + gx;
                final short top = topY[idx];
                if (top == NO_HEIGHT) {
                    return false;
                }
                final short ground = groundY[idx];
                if (ground != NO_HEIGHT && wy <= ground + 1.0f) {
                    return true;
                }
                final short bottom = bottomY[idx];
                if (bottom != NO_HEIGHT && wy < bottom) {
                    return false;
                }
                return wy <= top + 1.0f;
            }

            boolean pickApronSurface(
                final double u,
                final double v,
                final ObliqueProjection proj,
                final double[] outXyz
            ) {
                final CardinalYaw yaw = proj.yaw();
                final double invVScale = 1.0 / proj.verticalScale();
                final double vOverS = v * invVScale;
                final int minRzBlock = fastFloor(vOverS + (minY - 1));
                final int maxRzBlock = fastFloor(vOverS + (maxY + 1));
                for (int rz = maxRzBlock; rz >= minRzBlock; rz--) {
                    final int wx = fastFloor(yaw.viewToWorldX(u, rz + 0.5));
                    final int wz = fastFloor(yaw.viewToWorldZ(u, rz + 0.5));
                    final int gx = Math.floorDiv(wx, cellSize) - minCellX;
                    final int gz = Math.floorDiv(wz, cellSize) - minCellZ;
                    if (gx < 0 || gx >= width || gz < 0 || gz >= height) {
                        continue;
                    }
                    final short surf = surfaceFixed[gz * width + gx];
                    if (surf == NO_HEIGHT) {
                        continue;
                    }
                    final double rayYLow = rz - vOverS;
                    final double surfY = surf / 16.0;
                    if (rayYLow > surfY) {
                        continue;
                    }
                    final double hitY = Math.min(surfY, (rz + 1.0) - vOverS);
                    final double hitRz = vOverS + hitY;
                    outXyz[0] = yaw.viewToWorldX(u, hitRz);
                    outXyz[1] = hitY;
                    outXyz[2] = yaw.viewToWorldZ(u, hitRz);
                    return true;
                }
                return false;
            }
        }

        private static int fastFloor(final double v) {
            final int i = (int) v;
            return v < i ? i - 1 : i;
        }

        boolean isOccluder(final double fx, final float fy, final double fz) {
            if (coarseGrid != null) {
                return coarseGrid.isOccluder(fastFloor(fx), fy, fastFloor(fz));
            }
            final int wx = fastFloor(fx);
            final int wz = fastFloor(fz);
            if (shells != null) {
                final int gx = (wx >> 4) - minCx;
                final int gz = (wz >> 4) - minCz;
                if (gx >= 0 && gx < widthC && gz >= 0 && gz < heightC) {
                    final int idx = gz * widthC + gx;
                    final ChunkShell s = shells[idx];
                    if (s != null) {
                        if (s.isEmpty() || fy > s.maxY() + 1.0f || fy < s.minY()) {
                            return false;
                        }
                        final int colIdx = ((wz & 15) << 4) | (wx & 15);
                        final int start = s.columnStart(colIdx);
                        final int end = s.columnEnd(colIdx);
                        for (int i = start; i < end; i++) {
                            final int top = s.nodeYTop(i);
                            if (fy > top + 1.0f) return false;
                            final int bot = s.nodeYBottom(i);
                            if (fy >= bot && CompositeColumnView.isShellNodeShadowOccluder(s, i, fy)) {
                                return true;
                            }
                        }
                        return false;
                    }
                    if (!explored[idx]) {
                        if (predSolidRegions != null) {
                            final int rgx = (wx >> 8) - minRx;
                            final int rgz = (wz >> 8) - minRz;
                            if (rgx >= 0 && rgx < widthR && rgz >= 0 && rgz < heightR) {
                                final short[] regTop = predSolidRegions[rgz * widthR + rgx];
                                if (regTop != null) {
                                    final short top = regTop[((wz & 255) << 8) | (wx & 255)];
                                    return top != Short.MIN_VALUE && fy <= top + 1.0f;
                                }
                            }
                        }
                        if (pred == null) return false;
                        final int top = pred.sampleSolidTopY(wx, wz, predSampleLod);
                        return top != Integer.MIN_VALUE && fy <= top + 1.0f;
                    }
                }
            }
            return view.isShadowOccluder(wx, fy, wz);
        }

        /**
         * Zero-allocation fast ray pick for the 516 apron texels around a 128x128 shadow tile.
         * Uses this pre-indexed {@link LocalChunkGrid} and tight {@code [minLocalY, maxLocalY]}
         * bounds while preserving exact geometric parity with {@link ObliqueProjection#pickBlock}.
         */
        boolean pickApronSurface(
            final double u,
            final double v,
            final ObliqueProjection proj,
            final double[] outXyz
        ) {
            if (coarseGrid != null) {
                return coarseGrid.pickApronSurface(u, v, proj, outXyz);
            }
            final CardinalYaw yaw = proj.yaw();
            final double invVScale = 1.0 / proj.verticalScale();
            final double vOverS = v * invVScale;
            final int yMin = minLocalY - 1;
            final int yMax = maxLocalY + 1;
            final double rayStartY = yMax + 32.0;
            final double rayStartRz = vOverS + rayStartY;
            final double ox = yaw.viewToWorldX(u, rayStartRz);
            final double oy = rayStartY;
            final double oz = yaw.viewToWorldZ(u, rayStartRz);
            final double dx = yaw.viewToWorldX(0.0, -1.0);
            final double dy = -1.0;
            final double dz = yaw.viewToWorldZ(0.0, -1.0);

            final int minRzBlock = fastFloor(vOverS + yMin);
            final int maxRzBlock = fastFloor(vOverS + yMax);
            double bestT = Double.POSITIVE_INFINITY;
            final double skirtDepth = ObliqueTileRasterizer.MAX_K1_SKIRT_DEPTH;
            final int[] chunkBounds = new int[2];

            int prevCx = Integer.MIN_VALUE;
            int prevCz = Integer.MIN_VALUE;
            ChunkShell curShell = null;
            boolean curExplored = false;
            boolean curValid = false;
            int curMinY = 0;
            int curMaxY = 0;

            for (int rz = maxRzBlock; rz >= minRzBlock; rz--) {
                final int wx = fastFloor(yaw.viewToWorldX(u, rz + 0.5));
                final int wz = fastFloor(yaw.viewToWorldZ(u, rz + 0.5));
                final int cx = wx >> 4;
                final int cz = wz >> 4;
                if (cx != prevCx || cz != prevCz) {
                    prevCx = cx;
                    prevCz = cz;
                    curShell = null;
                    curExplored = false;
                    curValid = false;
                    if (shells != null) {
                        final int gx = cx - minCx;
                        final int gz = cz - minCz;
                        if (gx >= 0 && gx < widthC && gz >= 0 && gz < heightC) {
                            final int cIdx = gz * widthC + gx;
                            curShell = shells[cIdx];
                            curExplored = explored[cIdx];
                            if (curShell != null) {
                                if (!curShell.isEmpty()) {
                                    curValid = true;
                                    curMinY = curShell.minY();
                                    curMaxY = curShell.maxY();
                                }
                            } else if (curExplored) {
                                curValid = view.chunkYBounds(cx, cz, chunkBounds);
                                curMinY = chunkBounds[0] - ObliqueTileRasterizer.MAX_K1_SKIRT_DEPTH;
                                curMaxY = chunkBounds[1];
                            } else if (pred != null) {
                                curValid = true;
                                curMinY = minLocalY;
                                curMaxY = maxLocalY;
                            }
                        } else {
                            curValid = view.chunkYBounds(cx, cz, chunkBounds);
                            if (curValid) {
                                curShell = view.getShell(cx, cz);
                                curExplored = curShell != null || view.isChunkExplored(cx, cz);
                                curMinY = curShell != null ? chunkBounds[0] : chunkBounds[0] - ObliqueTileRasterizer.MAX_K1_SKIRT_DEPTH;
                                curMaxY = chunkBounds[1];
                            }
                        }
                    } else {
                        curValid = view.chunkYBounds(cx, cz, chunkBounds);
                        if (curValid) {
                            curShell = view.getShell(cx, cz);
                            curExplored = curShell != null || view.isChunkExplored(cx, cz);
                            curMinY = curShell != null ? chunkBounds[0] : chunkBounds[0] - ObliqueTileRasterizer.MAX_K1_SKIRT_DEPTH;
                            curMaxY = chunkBounds[1];
                        }
                    }
                }
                if (!curValid) continue;

                final double rayYLow = rz - vOverS;
                final double rayYHigh = (rz + 1.0) - vOverS;
                if (rayYHigh < curMinY || rayYLow > curMaxY + 1.0) {
                    continue;
                }
                final double earliestT = rayStartY - Math.min(rayYHigh, curMaxY + 1.0);
                if (earliestT > bestT) {
                    break;
                }

                final double lox = ox - wx;
                final double loz = oz - wz;
                if (curShell != null) {
                    final int colIdx = ((wz & 15) << 4) | (wx & 15);
                    final int start = curShell.columnStart(colIdx);
                    final int end = curShell.columnEnd(colIdx);
                    for (int i = start; i < end; i++) {
                        final int nTop = curShell.nodeYTop(i);
                        final int nBot = curShell.nodeYBottom(i);
                        if (nTop + 1.0 < rayYLow - 0.1 || nBot > rayYHigh + 0.1) continue;
                        final byte sId = curShell.nodeShapeId(i);
                        final byte flags = curShell.nodeFlags(i);
                        if (sId == ShellShape.FULL_CUBE.id() && (flags & ChunkShell.FLAG_WATERLOGGED) == 0) {
                            final double t = rayAabb(lox, oy, loz, dx, dy, dz, 0.0, nBot, 0.0, 1.0, nTop + 1.0, 1.0);
                            if (t < bestT) bestT = t;
                        } else if (sId == ShellShape.FLUID_SURFACE.id()) {
                            final double h = ((curShell.nodeMeta(i) & 0xF) + 1) / 16.0;
                            final double t = rayAabb(lox, oy, loz, dx, dy, dz, 0.0, nBot, 0.0, 1.0, nTop + h, 1.0);
                            if (t < bestT) bestT = t;
                        } else {
                            final ShellShape shape = ShellShape.byId(sId & 0xFF);
                            // Expand at local (0, 0) so sub-boxes keep precision far from origin
                            final ShellShapeGeometry.ShapeGeometry geom = ShellShapeGeometry.expand(
                                shape, curShell.nodeMeta(i), 0, nBot, nTop, 0,
                                curShell.nodeTopArgb(i), curShell.nodeSideArgb(i), flags, curShell.chunkWaterArgb()
                            );
                            final float flox = (float) lox;
                            final float floy = (float) oy;
                            final float floz = (float) loz;
                            final float fldx = (float) dx;
                            final float fldy = (float) dy;
                            final float fldz = (float) dz;
                            for (final ShellShapeGeometry.SubBox box : geom.boxes()) {
                                final float t = box.rayIntersect(flox, floy, floz, fldx, fldy, fldz);
                                if (t < bestT) bestT = t;
                            }
                            for (final ShellShapeGeometry.Quad quad : geom.quads()) {
                                final float t = quad.rayIntersect(flox, floy, floz, fldx, fldy, fldz);
                                if (t < bestT) bestT = t;
                            }
                        }
                    }
                } else if (!curExplored && predSurfaceRegions != null) {
                    // Ultra-fast direct array test for predicted terrain (0 allocations!)
                    final int rgx = (wx >> 8) - minRx;
                    final int rgz = (wz >> 8) - minRz;
                    if (rgx >= 0 && rgx < widthR && rgz >= 0 && rgz < heightR) {
                        final int rIdx = rgz * widthR + rgx;
                        final short[] surfArr = predSurfaceRegions[rIdx];
                        if (surfArr != null) {
                            final int pIdx = ((wz & 255) << 8) | (wx & 255);
                            final short sy = surfArr[pIdx];
                            if (sy == Short.MIN_VALUE || sy + 1.0 < rayYLow || sy - skirtDepth > rayYHigh) {
                                continue;
                            }
                            final short[] solidArr = predSolidRegions[rIdx];
                            final boolean isWater = solidArr != null && solidArr[pIdx] < sy;
                            final double t = rayAabb(
                                lox, oy, loz, dx, dy, dz,
                                0.0, sy - skirtDepth, 0.0,
                                1.0, sy + (isWater ? 14.0 / 16.0 : 1.0), 1.0
                            );
                            if (t < bestT) bestT = t;
                            continue;
                        }
                    }
                    final CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                    if (col.valid() && !col.voidColumn()) {
                        final int sy = col.surfaceY();
                        final double t = rayAabb(
                            lox, oy, loz, dx, dy, dz,
                            0.0, sy - skirtDepth, 0.0,
                            1.0, sy + (col.water() ? 14.0 / 16.0 : 1.0), 1.0
                        );
                        if (t < bestT) bestT = t;
                    }
                } else {
                    final CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                    if (col.valid() && !col.voidColumn()) {
                        final int sy = col.surfaceY();
                        final double t = rayAabb(
                            lox, oy, loz, dx, dy, dz,
                            0.0, sy - skirtDepth, 0.0,
                            1.0, sy + (col.water() ? 14.0 / 16.0 : 1.0), 1.0
                        );
                        if (t < bestT) bestT = t;
                    }
                }
            }
            if (bestT == Double.POSITIVE_INFINITY) {
                return false;
            }
            outXyz[0] = ox + bestT * dx;
            outXyz[1] = oy + bestT * dy;
            outXyz[2] = oz + bestT * dz;
            return true;
        }

        private static double rayAabb(
            final double ox, final double oy, final double oz,
            final double dx, final double dy, final double dz,
            final double x0, final double y0, final double z0,
            final double x1, final double y1, final double z1
        ) {
            double tMin = 0.0;
            double tMax = Double.POSITIVE_INFINITY;
            if (dx == 0.0) {
                if (ox < x0 || ox > x1) return Double.POSITIVE_INFINITY;
            } else {
                final double inv = 1.0 / dx;
                double a = (x0 - ox) * inv;
                double b = (x1 - ox) * inv;
                if (a > b) { final double tmp = a; a = b; b = tmp; }
                if (a > tMin) tMin = a;
                if (b < tMax) tMax = b;
                if (tMin > tMax) return Double.POSITIVE_INFINITY;
            }
            {
                // dy is always -1.0
                double a = oy - y1;
                double b = oy - y0;
                if (a > tMin) tMin = a;
                if (b < tMax) tMax = b;
                if (tMin > tMax) return Double.POSITIVE_INFINITY;
            }
            if (dz == 0.0) {
                if (oz < z0 || oz > z1) return Double.POSITIVE_INFINITY;
            } else {
                final double inv = 1.0 / dz;
                double a = (z0 - oz) * inv;
                double b = (z1 - oz) * inv;
                if (a > b) { final double tmp = a; a = b; b = tmp; }
                if (a > tMin) tMin = a;
                if (b < tMax) tMax = b;
                if (tMin > tMax) return Double.POSITIVE_INFINITY;
            }
            return tMax >= 0.0 ? tMin : Double.POSITIVE_INFINITY;
        }
    }

    /** Per-ray-batch last-chunk cache eliminating repeated region HashMap lookups during AO evaluation. */
    private static final class ChunkProbeCache {
        private final ObliqueColumnSource view;
        private int lastCx = Integer.MIN_VALUE;
        private int lastCz = Integer.MIN_VALUE;
        private ChunkShell lastShell;
        private boolean lastExplored;

        ChunkProbeCache(final ObliqueColumnSource view) {
            this.view = view;
        }

        boolean isOccluder(final float fx, final float fy, final float fz) {
            final int wx = (int) Math.floor(fx);
            final int wz = (int) Math.floor(fz);
            final int cx = wx >> 4;
            final int cz = wz >> 4;
            if (cx != lastCx || cz != lastCz) {
                lastCx = cx;
                lastCz = cz;
                lastShell = view.getShell(cx, cz);
                lastExplored = lastShell != null || view.isChunkExplored(cx, cz);
            }
            if (lastShell != null) {
                if (lastShell.isEmpty() || fy > lastShell.maxY() + 1.0f || fy < lastShell.minY()) {
                    return false;
                }
                final int colIdx = ((wz & 15) << 4) | (wx & 15);
                final int start = lastShell.columnStart(colIdx);
                final int end = lastShell.columnEnd(colIdx);
                for (int i = start; i < end; i++) {
                    final int top = lastShell.nodeYTop(i);
                    if (fy > top + 1.0f) return false;
                    final int bot = lastShell.nodeYBottom(i);
                    if (fy >= bot && CompositeColumnView.isShellNodeShadowOccluder(lastShell, i, fy)) {
                        return true;
                    }
                }
                return false;
            }
            if (!lastExplored) {
                final CompositeColumnView.PredictedSource ps = view.predictedSource();
                if (ps == null) return false;
                final int top = ps.sampleSolidTopY(wx, wz, view.predictedSampleLod());
                return top != Integer.MIN_VALUE && fy <= top + 1.0f;
            }
            return view.isShadowOccluder(wx, fy, wz);
        }

        float computeShellAo(final int wx, final int wy, final int wz) {
            float ao = 0.0f;
            final int dW = surfaceYFast(wx - 1, wz, wy) - wy;
            if (dW == 1) ao += 0.10f; else if (dW >= 2) ao += 0.26f;
            final int dE = surfaceYFast(wx + 1, wz, wy) - wy;
            if (dE == 1) ao += 0.10f; else if (dE >= 2) ao += 0.26f;
            final int dN = surfaceYFast(wx, wz - 1, wy) - wy;
            if (dN == 1) ao += 0.10f; else if (dN >= 2) ao += 0.26f;
            final int dS = surfaceYFast(wx, wz + 1, wy) - wy;
            if (dS == 1) ao += 0.10f; else if (dS >= 2) ao += 0.26f;
            final int clearance = overheadClearanceFast(wx, wy, wz);
            if (clearance <= 8) {
                ao += (1.0f - (clearance - 1) / 8.0f) * 0.70f;
            }
            return Math.min(1.0f, ao);
        }

        private int surfaceYFast(final int wx, final int wz, final int refY) {
            final int cx = wx >> 4;
            final int cz = wz >> 4;
            if (cx != lastCx || cz != lastCz) {
                lastCx = cx;
                lastCz = cz;
                lastShell = view.getShell(cx, cz);
                lastExplored = lastShell != null || view.isChunkExplored(cx, cz);
            }
            if (lastShell != null) {
                final int colIdx = ((wz & 15) << 4) | (wx & 15);
                final int start = lastShell.columnStart(colIdx);
                final int end = lastShell.columnEnd(colIdx);
                for (int i = start; i < end; i++) {
                    if (CompositeColumnView.isNonOccludingAoShape(lastShell.nodeShape(i))) continue;
                    final int y = lastShell.nodeYTop(i);
                    if (y <= refY + 6) return y;
                }
                return Integer.MIN_VALUE;
            }
            if (!lastExplored && view.predictedSource() != null) {
                return view.predictedSource().sampleSolidTopY(wx, wz, view.predictedSampleLod());
            }
            return view.neighborSurfaceY(wx, wz, refY);
        }

        private int overheadClearanceFast(final int wx, final int wy, final int wz) {
            final int cx = wx >> 4;
            final int cz = wz >> 4;
            if (cx != lastCx || cz != lastCz) {
                lastCx = cx;
                lastCz = cz;
                lastShell = view.getShell(cx, cz);
                lastExplored = lastShell != null || view.isChunkExplored(cx, cz);
            }
            if (lastShell == null || lastShell.isEmpty() || lastShell.maxY() <= wy) {
                return Integer.MAX_VALUE;
            }
            final int colIdx = ((wz & 15) << 4) | (wx & 15);
            final int start = lastShell.columnStart(colIdx);
            final int end = lastShell.columnEnd(colIdx);
            int bestGap = Integer.MAX_VALUE;
            for (int i = start; i < end; i++) {
                final int bot = lastShell.nodeYBottom(i);
                if (bot > wy) {
                    if (CompositeColumnView.isNonOccludingAoShape(lastShell.nodeShape(i))) continue;
                    final int gap = bot - wy;
                    if (gap < bestGap) bestGap = gap;
                }
            }
            return bestGap;
        }
    }
}
