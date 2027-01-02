package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.color.ShadingPipeline;
import cn.net.rms.confluxmap.core.util.Argb;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import cn.net.rms.confluxmap.core.model.ChunkShell;
import cn.net.rms.confluxmap.core.model.ShellShape;
import cn.net.rms.confluxmap.core.model.ShellShapeGeometry;

/**
 * 0.2.0 Lite Mode CPU oblique 2.5D tile rasterizer (Section 5.2).
 *
 * <p>Produces time-invariant {@code 256x256} ARGB base terrain tiles (never redrawn when day/night
 * time advances) plus a lightweight {@code 128x128} {@link SurfaceHitBuffer} for decoupled 5-slot
 * 1-bit shadow calculation and AO/glow unpacking.
 *
 * <ul>
 *   <li>{@code LOD 0–1}: consumes full multi-layer {@link ChunkShell} + {@link ShellShapeGeometry}
 *       with exact per-pixel orthographic depth buffer and separate {@code waterZ} translucent water
 *       composition.</li>
 *   <li>{@code LOD 2–6}: automatically degrades to {@code K=1} heightfield oblique projection
 *       (never triggers Frame 2 lazy loading or 5-slot shadow buffers).</li>
 * </ul>
 */
public final class ObliqueTileRasterizer {
    public static final int BASE_SIZE = 256;
    public static final int BASE_PIXELS = BASE_SIZE * BASE_SIZE;
    public static final int SHADOW_SIZE = 128;
    public static final int SHADOW_PIXELS = SHADOW_SIZE * SHADOW_SIZE;
    /** Maximum vertical skirt depth for K=1 cliffs, shared with shadow apron picking. */
    public static final int MAX_K1_SKIRT_DEPTH = 32;
    /** Bit flag packed into {@link #resolveCoarseShellBottom} result indicating ground continuity. */
    private static final long COARSE_SHELL_GROUNDED_BIT = 1L << 32;
    private static final double REL_HIT_THRESHOLD = 16384.0;

    private static final float TOP_SHADE = 1.00f;
    private static final float FRONT_SHADE_TOP = 0.78f;
    private static final float FRONT_SHADE_BOT = 0.70f;
    private static final float COARSE_FRONT_SHADE_BOT = 0.66f;
    private static final float QUAD_SHADE = 0.93f;
    private static final int VOID_BG_ARGB = 0xFF141822;

    /**
     * Half-resolution ({@code 128x128}) visible surface metadata captured alongside base rasterization,
     * eliminating primary ray casts during interior 5-slot shadow computation and AO/blockLight unpack.
     */
    public static final class SurfaceHitBuffer {
        public final float[] hitWx = new float[SHADOW_PIXELS];
        public final float[] hitWy = new float[SHADOW_PIXELS];
        public final float[] hitWz = new float[SHADOW_PIXELS];
        public final byte[] blockLight = new byte[SHADOW_PIXELS];
        /** Bit 0 = valid surface, Bit 1 = front face (vertical), Bit 2 = water surface, Bit 3 = emissive. */
        public final byte[] surfaceFlags = new byte[SHADOW_PIXELS];
        private double anchorWx;
        private double anchorWz;
        private float[] hitRelWx;
        private float[] hitRelWz;

        public static final byte HIT_VALID = 1 << 0;
        public static final byte HIT_FRONT_FACE = 1 << 1;
        public static final byte HIT_WATER = 1 << 2;
        public static final byte HIT_EMISSIVE = 1 << 3;

        public void clear() {
            Arrays.fill(surfaceFlags, (byte) 0);
            Arrays.fill(blockLight, (byte) 0);
        }

        void configureAnchor(final double anchorWx, final double anchorWz) {
            this.anchorWx = anchorWx;
            this.anchorWz = anchorWz;
            if (Math.abs(anchorWx) > REL_HIT_THRESHOLD || Math.abs(anchorWz) > REL_HIT_THRESHOLD) {
                if (hitRelWx == null) {
                    hitRelWx = new float[SHADOW_PIXELS];
                    hitRelWz = new float[SHADOW_PIXELS];
                }
            } else {
                hitRelWx = null;
                hitRelWz = null;
            }
        }

        void setHit(final int idx, final double wx, final float wy, final double wz) {
            hitWx[idx] = (float) wx;
            hitWy[idx] = wy;
            hitWz[idx] = (float) wz;
            if (hitRelWx != null) {
                hitRelWx[idx] = (float) (wx - anchorWx);
                hitRelWz[idx] = (float) (wz - anchorWz);
            }
        }

        double hitWorldX(final int idx) {
            return hitRelWx != null ? anchorWx + hitRelWx[idx] : hitWx[idx];
        }

        double hitWorldZ(final int idx) {
            return hitRelWz != null ? anchorWz + hitRelWz[idx] : hitWz[idx];
        }
    }

    /** Output of {@link #rasterizeBaseTile}. */
    public record BaseTileResult(
        ObliqueTileKey key,
        int[] basePixels256,
        SurfaceHitBuffer hitBuffer,
        int chunksTouched
    ) {
    }

    /** Scratch buffers reusable across tile rasterizations on a worker thread (zero steady-state GC). */
    public static final class Scratch {
        final int[] opaqueColor = new int[BASE_PIXELS];
        final float[] opaqueDepth = new float[BASE_PIXELS];
        final float[] opaqueWorldY = new float[BASE_PIXELS];
        final byte[] opaqueLight = new byte[BASE_PIXELS];
        final byte[] opaqueMeta = new byte[BASE_PIXELS]; // bit0=valid, bit1=frontFace, bit3=emissive

        final int[] waterColor = new int[BASE_PIXELS];
        final float[] waterDepth = new float[BASE_PIXELS];
        final float[] waterWorldY = new float[BASE_PIXELS];
        final byte[] waterDepthHint = new byte[BASE_PIXELS];

        final int[] glassColor = new int[BASE_PIXELS];
        final float[] glassDepth = new float[BASE_PIXELS];

        final boolean[] coarsePainted = new boolean[BASE_SIZE];
        int[] coarsePrevTopY = new int[512];

        int[] ensureCoarsePrevTopY(final int rows) {
            if (coarsePrevTopY.length < rows) {
                coarsePrevTopY = new int[rows];
            }
            return coarsePrevTopY;
        }

        void reset() {
            Arrays.fill(opaqueColor, Argb.TRANSPARENT);
            Arrays.fill(opaqueDepth, Float.NEGATIVE_INFINITY);
            Arrays.fill(opaqueLight, (byte) 0);
            Arrays.fill(opaqueMeta, (byte) 0);
            Arrays.fill(waterDepth, Float.NEGATIVE_INFINITY);
            Arrays.fill(glassDepth, Float.NEGATIVE_INFINITY);
        }
    }

    private ObliqueTileRasterizer() {
    }

    public static BaseTileResult rasterizeBaseTile(
        final ObliqueTileKey key,
        final ObliqueProjection projection,
        final ObliqueColumnSource view,
        final Scratch scratch
    ) {
        return rasterizeBaseTile(key, projection, view, scratch, true);
    }

    public static BaseTileResult rasterizeBaseTile(
        final ObliqueTileKey key,
        final ObliqueProjection projection,
        final ObliqueColumnSource view,
        final Scratch scratch,
        final boolean captureHits
    ) {
        return rasterizeBaseTile(key, projection, view, scratch, captureHits, () -> false);
    }

    public static BaseTileResult rasterizeBaseTile(
        final ObliqueTileKey key,
        final ObliqueProjection projection,
        final ObliqueColumnSource view,
        final Scratch scratch,
        final boolean captureHits,
        final BooleanSupplier cancelled
    ) {
        if (cancelled.getAsBoolean()) {
            return null;
        }
        if (key.lod() >= 2) {
            return rasterizeCoarseK1Tile(key, projection, view, scratch, captureHits, cancelled);
        }

        scratch.reset();
        final int span = key.spanUnits();
        final double originU = key.originU();
        final double originV = key.originV();
        final float upp = span / (float) BASE_SIZE;
        final float invUpp = BASE_SIZE / (float) span;
        final float vScale = projection.verticalScale();
        final double vScaleD = vScale;
        final double invVScaleD = 1.0 / vScaleD;
        final float invVScale = (float) invVScaleD;
        final double anchorRz = Math.floor(originV * invVScaleD);
        final float vOffset = (float) (anchorRz * vScaleD - originV);
        final CardinalYaw yaw = projection.yaw();

        // Conservative global Y bounds to enumerate candidate regions
        final double rzMinGlobal = originV * invVScaleD + CompositeColumnView.DEFAULT_MIN_Y - 2.0;
        final double rzMaxGlobal = (originV + span) * invVScaleD + 384.0 + 2.0;

        final int[] worldBounds = new int[4];
        viewBoxToWorldBounds(yaw, originU - 1.0, originU + span + 1.0, rzMinGlobal, rzMaxGlobal, worldBounds);
        final int minRegionX = Math.floorDiv(Math.floorDiv(worldBounds[0], 16), 16);
        final int maxRegionX = Math.floorDiv(Math.floorDiv(worldBounds[1], 16), 16);
        final int minRegionZ = Math.floorDiv(Math.floorDiv(worldBounds[2], 16), 16);
        final int maxRegionZ = Math.floorDiv(Math.floorDiv(worldBounds[3], 16), 16);

        final int[] regYBounds = new int[2];
        final int[] chkYBounds = new int[2];
        int chunksTouched = 0;

        // Level 1: Coarse region Y envelope culling
        for (int regZ = minRegionZ; regZ <= maxRegionZ; regZ++) {
            for (int regX = minRegionX; regX <= maxRegionX; regX++) {
                if (cancelled.getAsBoolean()) {
                    return null;
                }
                if (!view.regionYBounds(regX, regZ, regYBounds)) {
                    view.onRegionVisitedForDetail(regX, regZ);
                    continue;
                }
                final int regMinWx = regX * 256;
                final int regMaxWx = regMinWx + 256;
                final int regMinWz = regZ * 256;
                final int regMaxWz = regMinWz + 256;
                if (!boxIntersectsTile(
                    regMinWx, regYBounds[0] - MAX_K1_SKIRT_DEPTH, regMinWz,
                    regMaxWx, regYBounds[1] + 1, regMaxWz,
                    yaw, vScale, vOffset, originU, anchorRz, span
                )) {
                    continue;
                }
                view.onRegionVisitedForDetail(regX, regZ);

                // Level 2: Per-chunk Y envelope culling inside surviving region
                final int baseCx = regX * 16;
                final int baseCz = regZ * 16;
                for (int lcz = 0; lcz < 16; lcz++) {
                    final int cz = baseCz + lcz;
                    final int cMinWz = cz * 16;
                    final int cMaxWz = cMinWz + 16;
                    for (int lcx = 0; lcx < 16; lcx++) {
                        final int cx = baseCx + lcx;
                        final int cMinWx = cx * 16;
                        final int cMaxWx = cMinWx + 16;
                        // Fast U-strip rejection before querying chunk envelope
                        if (!horizontalIntersectsU(cMinWx, cMaxWx, cMinWz, cMaxWz, yaw, originU, span)) {
                            continue;
                        }
                        if (!view.chunkYBounds(cx, cz, chkYBounds)) {
                            continue;
                        }
                        final ChunkShell chunkShell = view.getShell(cx, cz);
                        final int chkMinY = chunkShell != null
                            ? chkYBounds[0]
                            : chkYBounds[0] - MAX_K1_SKIRT_DEPTH;
                        if (!boxIntersectsTile(
                            cMinWx, chkMinY, cMinWz,
                            cMaxWx, chkYBounds[1] + 1, cMaxWz,
                            yaw, vScale, vOffset, originU, anchorRz, span
                        )) {
                            continue;
                        }
                        view.recordChunkFetched();
                        chunksTouched++;
                        rasterizeChunk(
                            cx, cz, chunkShell, view, yaw, vScale, invVScale,
                            originU, anchorRz, vOffset, upp, invUpp, span, scratch
                        );
                    }
                }
            }
        }

        // Compose final time-invariant 256x256 base tile: opaque + depth-sorted glass & translucent waterZ
        final int[] out = new int[BASE_PIXELS];
        for (int p = 0; p < BASE_PIXELS; p++) {
            int col = scratch.opaqueColor[p];
            if (col == Argb.TRANSPARENT) {
                col = VOID_BG_ARGB;
            }
            final boolean hasGlass = scratch.glassDepth[p] > scratch.opaqueDepth[p]
                && scratch.glassColor[p] != Argb.TRANSPARENT;
            final boolean hasWater = scratch.waterDepth[p] > scratch.opaqueDepth[p]
                && scratch.waterColor[p] != Argb.TRANSPARENT;
            if (hasGlass && hasWater) {
                if (scratch.glassDepth[p] > scratch.waterDepth[p]) {
                    // Glass is closer than water (e.g., glass bridge above water): water first, then glass
                    col = blendWaterLayer(col, p, scratch);
                    col = Argb.blendOver(col, scratch.glassColor[p]);
                } else {
                    // Water is closer than glass (e.g., submerged glass): glass first, then water
                    col = Argb.blendOver(col, scratch.glassColor[p]);
                    col = blendWaterLayer(col, p, scratch);
                }
            } else if (hasGlass) {
                col = Argb.blendOver(col, scratch.glassColor[p]);
            } else if (hasWater) {
                col = blendWaterLayer(col, p, scratch);
            }
            out[p] = col | 0xFF000000;
        }

        final SurfaceHitBuffer hitBuffer = captureHits ? new SurfaceHitBuffer() : null;
        if (hitBuffer != null) {
            extractHalfResHitBuffer(hitBuffer, scratch, yaw, invVScaleD, originU, originV, anchorRz, upp);
        }

        return new BaseTileResult(key, out, hitBuffer, chunksTouched);
    }

    private static final float[] SEAFLOOR_BRIGHTNESS_LUT = new float[33];

    static {
        for (int d = 0; d <= 32; d++) {
            SEAFLOOR_BRIGHTNESS_LUT[d] = (float) ShadingPipeline.seafloorBrightness(Math.max(1, d));
        }
    }

    private static int blendWaterLayer(final int baseCol, final int p, final Scratch scratch) {
        final float seaY = scratch.opaqueWorldY[p];
        final float watY = scratch.waterWorldY[p];
        final int depthBlocks;
        if (scratch.opaqueDepth[p] != Float.NEGATIVE_INFINITY && watY >= seaY) {
            depthBlocks = Math.max(1, Math.min(32, (int) Math.ceil(watY - seaY)));
        } else {
            depthBlocks = Math.max(1, Math.min(32, scratch.waterDepthHint[p] & 0xFF));
        }
        return shadeWaterOverFloor(baseCol, scratch.waterColor[p], depthBlocks);
    }

    /**
     * Depth-attenuated water composition using Beer-Lambert-inspired channel absorption:
     * shallow shorelines stay clear and reveal sand/piers, while deeper basins absorb red/green
     * faster than blue to build rich, luminous cobalt depth.
     */
    private static int shadeWaterOverFloor(final int floorCol, final int wArgb, final int depthBlocks) {
        final float floorBright = SEAFLOOR_BRIGHTNESS_LUT[depthBlocks];
        final int darkenedFloor = Argb.scale(floorCol, floorBright);
        final float depthT = Math.min(1.0f, Math.max(0, depthBlocks - 1) / 16.0f);
        final int wR = clamp255(Math.round(Argb.red(wArgb) * (1.0f - 0.56f * depthT)));
        final int wG = clamp255(Math.round(Argb.green(wArgb) * (1.0f - 0.36f * depthT)));
        final int wB = clamp255(Math.round(Argb.blue(wArgb) * (1.0f - 0.14f * depthT)));
        final int baseA = Math.max(78, Math.min(148, Argb.alpha(wArgb)));
        final int effA = Math.min(244, baseA + Math.min(126, depthBlocks * 11));
        final int tintedWater = (effA << 24) | (wR << 16) | (wG << 8) | wB;
        int col = Argb.blendOver(darkenedFloor, tintedWater);
        if (depthBlocks <= 1) {
            // Subtle shoreline clarity highlight
            col = Argb.blendOver(col, 0x1CFFFFFF);
        }
        return col;
    }

    private static void extractHalfResHitBuffer(
        final SurfaceHitBuffer hits,
        final Scratch scratch,
        final CardinalYaw yaw,
        final double invVScaleD,
        final double originU,
        final double originV,
        final double anchorRz,
        final double upp
    ) {
        hits.clear();
        hits.configureAnchor(yaw.viewToWorldX(originU, anchorRz), yaw.viewToWorldZ(originU, anchorRz));
        for (int sy = 0; sy < SHADOW_SIZE; sy++) {
            final int py = sy * 2;
            final double v = originV + (py + 0.5) * upp;
            final double vOverS = v * invVScaleD;
            final int row = py * BASE_SIZE;
            for (int sx = 0; sx < SHADOW_SIZE; sx++) {
                final int px = sx * 2;
                final double u = originU + (px + 0.5) * upp;
                final int bestP = row + px;
                final float bestD = Math.max(scratch.opaqueDepth[bestP], scratch.waterDepth[bestP]);
                final int sIdx = sy * SHADOW_SIZE + sx;
                if (bestD == Float.NEGATIVE_INFINITY) {
                    continue;
                }
                final boolean isWater = scratch.waterDepth[bestP] > scratch.opaqueDepth[bestP];
                final float hitY = isWater ? scratch.waterWorldY[bestP] : scratch.opaqueWorldY[bestP];
                // Recover exact world position along ray: rz = v / s + y (matches pickBlock identically)
                final double rz = vOverS + hitY;
                hits.setHit(sIdx, yaw.viewToWorldX(u, rz), hitY, yaw.viewToWorldZ(u, rz));
                // Max blockLight across the 2x2 quad so thin torches/lanterns never vanish on odd pixels
                byte maxBl = scratch.opaqueLight[bestP];
                byte em = (byte) (scratch.opaqueMeta[bestP] & SurfaceHitBuffer.HIT_EMISSIVE);
                for (int dy = 0; dy < 2; dy++) {
                    final int r2 = (py + dy) * BASE_SIZE + px;
                    for (int dx = 0; dx < 2; dx++) {
                        final int p2 = r2 + dx;
                        if (scratch.opaqueLight[p2] > maxBl) maxBl = scratch.opaqueLight[p2];
                        em |= (byte) (scratch.opaqueMeta[p2] & SurfaceHitBuffer.HIT_EMISSIVE);
                    }
                }
                hits.blockLight[sIdx] = maxBl;
                byte f = SurfaceHitBuffer.HIT_VALID;
                if (isWater) {
                    f |= (byte) (SurfaceHitBuffer.HIT_WATER | em);
                } else {
                    f |= (byte) ((scratch.opaqueMeta[bestP] & SurfaceHitBuffer.HIT_FRONT_FACE) | em);
                }
                hits.surfaceFlags[sIdx] = f;
            }
        }
    }

    private static void rasterizeChunk(
        final int cx, final int cz,
        final ChunkShell shell,
        final ObliqueColumnSource view,
        final CardinalYaw yaw,
        final float vScale, final float invVScale,
        final double originU, final double anchorRz, final float vOffset,
        final float upp, final float invUpp, final float span,
        final Scratch scratch
    ) {
        final int baseWx = cx << 4;
        final int baseWz = cz << 4;

        if (shell != null) {
            if (shell.isEmpty()) return;
            final int chunkWater = shell.chunkWaterArgb();
            for (int lz = 0; lz < 16; lz++) {
                final int wz = baseWz + lz;
                for (int lx = 0; lx < 16; lx++) {
                    final int wx = baseWx + lx;
                    final int colIdx = (lz << 4) | lx;
                    final int start = shell.columnStart(colIdx);
                    final int end = shell.columnEnd(colIdx);
                    if (start == end) continue;

                    // Quick column U culling in double to avoid float32 collapse at +-30M
                    final double rxA = yaw.worldToRx((double) wx, (double) wz) - originU;
                    final double rxB = yaw.worldToRx((double) (wx + 1), (double) (wz + 1)) - originU;
                    final double colMinU = Math.min(rxA, rxB);
                    final double colMaxU = Math.max(rxA, rxB);
                    if (colMaxU <= 0.0 || colMinU >= span) continue;

                    for (int i = start; i < end; i++) {
                        final int nTop = shell.nodeYTop(i);
                        final int nBot = shell.nodeYBottom(i);
                        final byte sId = shell.nodeShapeId(i);
                        final byte flags = shell.nodeFlags(i);
                        final int topArgb = shell.nodeTopArgb(i);
                        final int sideArgb = shell.nodeSideArgb(i);
                        final int bLight = shell.nodeBlockLight(i);

                        // Zero-allocation fast paths for single-box non-waterlogged shapes
                        final boolean notWaterlogged = (flags & ChunkShell.FLAG_WATERLOGGED) == 0;
                        if (sId == 0 && notWaterlogged) {
                            rasterizeBox(
                                wx, wz, 0f, nBot, 0f, 1f, nTop + 1f, 1f,
                                topArgb, sideArgb, flags, bLight, 0,
                                yaw, vScale, invVScale, originU, anchorRz, vOffset, upp, invUpp, scratch, true
                            );
                        } else if (sId == 9 && notWaterlogged) {
                            // FLUID_SURFACE
                            final int meta = shell.nodeMeta(i);
                            final float h = ((meta & 0xF) + 1) * (1.0f / 16.0f);
                            final byte fluidFlags = (byte) (flags | ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT);
                            final int fluidDepthHint = Math.max(1, ShellShape.fluidDepthBucket(meta) * 2);
                            rasterizeBox(
                                wx, wz, 0f, nBot, 0f, 1f, nTop + h, 1f,
                                topArgb, sideArgb, fluidFlags, bLight, fluidDepthHint,
                                yaw, vScale, invVScale, originU, anchorRz, vOffset, upp, invUpp, scratch, false
                            );
                        } else if ((sId == 1 || sId == 4) && notWaterlogged) {
                            // SLAB_BOTTOM or SNOW_LAYER
                            final float h = ((shell.nodeMeta(i) & 0xF) + 1) * (1.0f / 16.0f);
                            rasterizeBox(
                                wx, wz, 0f, nBot, 0f, 1f, nTop + h, 1f,
                                topArgb, sideArgb, flags, bLight, 1,
                                yaw, vScale, invVScale, originU, anchorRz, vOffset, upp, invUpp, scratch, false
                            );
                        } else if (sId == 2 && notWaterlogged) {
                            // SLAB_TOP
                            final float t = ((shell.nodeMeta(i) & 0xF) + 1) * (1.0f / 16.0f);
                            final float y1 = nTop + 1.0f;
                            rasterizeBox(
                                wx, wz, 0f, y1 - t, 0f, 1f, y1, 1f,
                                topArgb, sideArgb, flags, bLight, 1,
                                yaw, vScale, invVScale, originU, anchorRz, vOffset, upp, invUpp, scratch, false
                            );
                        } else {
                            final ShellShape shape = ShellShape.byId(sId & 0xFF);
                            final int meta = shell.nodeMeta(i);
                            final int fluidDepthHint = shape == ShellShape.FLUID_SURFACE
                                ? Math.max(1, ShellShape.fluidDepthBucket(meta) * 2)
                                : 1;
                            // Expand at local (0, 0) so 1/16 sub-boxes never collapse in float32 far from origin
                            final ShellShapeGeometry.ShapeGeometry geom = ShellShapeGeometry.expand(
                                shape, meta, 0, nBot, nTop, 0, topArgb, sideArgb, flags, chunkWater
                            );
                            for (final ShellShapeGeometry.SubBox box : geom.boxes()) {
                                rasterizeBox(
                                    wx, wz,
                                    box.x0(), box.y0(), box.z0(),
                                    box.x1(), box.y1(), box.z1(),
                                    box.topArgb(), box.sideArgb(), box.flags(), bLight, fluidDepthHint,
                                    yaw, vScale, invVScale, originU, anchorRz, vOffset, upp, invUpp, scratch,
                                    shape == ShellShape.FULL_CUBE
                                );
                            }
                            for (final ShellShapeGeometry.Quad quad : geom.quads()) {
                                rasterizeQuad(
                                    wx, wz, quad, bLight, yaw, vScale, invVScale,
                                    originU, anchorRz, vOffset, upp, invUpp, scratch
                                );
                            }
                        }
                    }
                }
            }
            return;
        }

        // K=1 fallback or unexplored cubiomes predicted terrain (renders terrain + 2-layer water!)
        final int frontDx = yaw == CardinalYaw.EAST ? 1 : (yaw == CardinalYaw.WEST ? -1 : 0);
        final int frontDz = yaw == CardinalYaw.NORTH ? 1 : (yaw == CardinalYaw.SOUTH ? -1 : 0);
        for (int lz = 0; lz < 16; lz++) {
            final int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                final int wx = baseWx + lx;
                final double rxA = yaw.worldToRx((double) wx, (double) wz) - originU;
                final double rxB = yaw.worldToRx((double) (wx + 1), (double) (wz + 1)) - originU;
                final double colMinU = Math.min(rxA, rxB);
                final double colMaxU = Math.max(rxA, rxB);
                if (colMaxU <= 0.0 || colMinU >= span) continue;

                final CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                if (!col.valid() || col.voidColumn()) continue;

                if (col.water()) {
                    final int surfY = col.surfaceY();
                    final int floorY = col.floorY();
                    // Water surface box
                    rasterizeBox(
                        wx, wz, 0f, floorY + 1f, 0f, 1f, surfY + 14f / 16f, 1f,
                        col.topArgb(), col.sideArgb(),
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                        col.blockLight(), Math.max(1, col.fluidDepth()),
                        yaw, vScale, invVScale, originU, anchorRz, vOffset, upp, invUpp, scratch, false
                    );
                    // Seafloor skirt box
                    rasterizeBox(
                        wx, wz, 0f, floorY - 8f, 0f, 1f, floorY + 1f, 1f,
                        col.floorArgb(), CompositeColumnView.darkenSide(col.floorArgb()),
                        (byte) 0, 0, 0,
                        yaw, vScale, invVScale, originU, anchorRz, vOffset, upp, invUpp, scratch, true
                    );
                } else {
                    final int sy = col.surfaceY();
                    // Skirt depth derived from lower front neighbor so cliffs never show holes
                    final CompositeColumnView.K1Column frontCol = view.sampleK1(wx + frontDx, wz + frontDz);
                    int skirtBottom = sy - 10;
                    if (frontCol.valid() && !frontCol.voidColumn()) {
                        final int fy = frontCol.water() ? frontCol.floorY() : frontCol.surfaceY();
                        skirtBottom = Math.min(sy - 2, Math.max(sy - MAX_K1_SKIRT_DEPTH, fy - 1));
                    }
                    rasterizeBox(
                        wx, wz, 0f, skirtBottom, 0f, 1f, sy + 1f, 1f,
                        col.topArgb(), col.sideArgb(), (byte) 0, col.blockLight(), 0,
                        yaw, vScale, invVScale, originU, anchorRz, vOffset, upp, invUpp, scratch, true
                    );
                }
            }
        }
    }

    /**
     * Exact axis-aligned projection of one {@link ShellShapeGeometry.SubBox}'s two visible faces
     * (Top {@code +Y} and Front {@code +RZ}) with strict half-open pixel coverage for 0-seam tiling.
     * Coordinates subtract the double tile anchor {@code (originU, anchorRz)} before narrowing to float.
     */
    private static void rasterizeBox(
        final int blockX, final int blockZ,
        final float lx0, final float y0, final float lz0,
        final float lx1, final float y1, final float lz1,
        final int topArgb, final int sideArgb,
        final byte flags, final int blockLight, final int fluidDepthHint,
        final CardinalYaw yaw,
        final float vScale, final float invVScale,
        final double originU, final double anchorRz, final float vOffset,
        final float upp, final float invUpp,
        final Scratch scratch,
        final boolean allowGrassLip
    ) {
        final float rx0, rx1, rz0, rz1;
        switch (yaw) {
            case NORTH:
                rx0 = (float) (blockX - originU) + lx0;
                rx1 = (float) (blockX - originU) + lx1;
                rz0 = (float) (blockZ - anchorRz) + lz0;
                rz1 = (float) (blockZ - anchorRz) + lz1;
                break;
            case EAST:
                rx0 = (float) (-blockZ - originU) - lz1;
                rx1 = (float) (-blockZ - originU) - lz0;
                rz0 = (float) (blockX - anchorRz) + lx0;
                rz1 = (float) (blockX - anchorRz) + lx1;
                break;
            case SOUTH:
                rx0 = (float) (-blockX - originU) - lx1;
                rx1 = (float) (-blockX - originU) - lx0;
                rz0 = (float) (-blockZ - anchorRz) - lz1;
                rz1 = (float) (-blockZ - anchorRz) - lz0;
                break;
            default: // WEST
                rx0 = (float) (blockZ - originU) + lz0;
                rx1 = (float) (blockZ - originU) + lz1;
                rz0 = (float) (-blockX - anchorRz) - lx1;
                rz1 = (float) (-blockX - anchorRz) - lx0;
                break;
        }

        final int pxStart = Math.max(0, (int) Math.ceil(rx0 * invUpp - 0.5f));
        final int pxEnd = Math.min(BASE_SIZE - 1, (int) Math.ceil(rx1 * invUpp - 0.5f) - 1);
        if (pxStart > pxEnd) return;

        // Compute vertical spans first so off-tile blocks exit before hashing/shading work.
        final float topV0 = (rz0 - y1) * vScale + vOffset;
        final float topV1 = (rz1 - y1) * vScale + vOffset;
        final int tPy0 = Math.max(0, (int) Math.ceil(topV0 * invUpp - 0.5f));
        final int tPy1 = Math.min(BASE_SIZE - 1, (int) Math.ceil(topV1 * invUpp - 0.5f) - 1);

        final float frontV1 = (rz1 - y0) * vScale + vOffset;
        final int fPy0 = Math.max(0, (int) Math.ceil(topV1 * invUpp - 0.5f));
        final int fPy1 = Math.min(BASE_SIZE - 1, (int) Math.ceil(frontV1 * invUpp - 0.5f) - 1);
        if (tPy0 > tPy1 && fPy0 > fPy1) return;

        final boolean isFluid = (flags & ChunkShell.FLAG_FLUID) != 0;
        final boolean isGlass = !isFluid && ((flags & ChunkShell.FLAG_TRANSLUCENT) != 0) && Argb.alpha(topArgb) < 235;
        final boolean isEmissive = (flags & ChunkShell.FLAG_EMISSIVE) != 0;
        final byte bl = (byte) Math.max(isEmissive ? 14 : 0, blockLight);

        // Subtle deterministic per-block variation (keeps flat terrain crisp without noise)
        final int bHash = (blockX * 73428767) ^ ((int) Math.floor(y1) * 912931) ^ (blockZ * 19349663);
        final float microVar = 1.0f + (((bHash & 7) - 3.5f) * 0.008f);

        // ---- 1. Top face (+Y at y = y1): local v in [topV0, topV1) ----
        if (tPy0 <= tPy1) {
            final int shadedTop = isFluid ? topArgb : Argb.scale(topArgb, TOP_SHADE * microVar);
            if (isFluid) {
                final byte hintByte = (byte) Math.min(255, fluidDepthHint);
                final float[] wDepth = scratch.waterDepth;
                final int[] wColor = scratch.waterColor;
                final float[] wWorldY = scratch.waterWorldY;
                final byte[] wHint = scratch.waterDepthHint;
                for (int py = tPy0; py <= tPy1; py++) {
                    final float vLocal = (py + 0.5f) * upp;
                    final float d = (vLocal - vOffset) * invVScale + 2.0f * y1;
                    final int row = py * BASE_SIZE;
                    for (int px = pxStart; px <= pxEnd; px++) {
                        final int p = row + px;
                        if (d > wDepth[p]) {
                            wDepth[p] = d;
                            wColor[p] = shadedTop;
                            wWorldY[p] = y1;
                            wHint[p] = hintByte;
                        }
                    }
                }
            } else if (isGlass) {
                final float[] gDepth = scratch.glassDepth;
                final int[] gColor = scratch.glassColor;
                for (int py = tPy0; py <= tPy1; py++) {
                    final float vLocal = (py + 0.5f) * upp;
                    final float d = (vLocal - vOffset) * invVScale + 2.0f * y1;
                    final int row = py * BASE_SIZE;
                    for (int px = pxStart; px <= pxEnd; px++) {
                        final int p = row + px;
                        if (d > gDepth[p]) {
                            gDepth[p] = d;
                            gColor[p] = shadedTop;
                        }
                    }
                }
            } else {
                final byte metaTop = (byte) (SurfaceHitBuffer.HIT_VALID | (isEmissive ? SurfaceHitBuffer.HIT_EMISSIVE : 0));
                final float[] oDepth = scratch.opaqueDepth;
                final int[] oColor = scratch.opaqueColor;
                final float[] oWorldY = scratch.opaqueWorldY;
                final byte[] oLight = scratch.opaqueLight;
                final byte[] oMeta = scratch.opaqueMeta;
                for (int py = tPy0; py <= tPy1; py++) {
                    final float vLocal = (py + 0.5f) * upp;
                    final float d = (vLocal - vOffset) * invVScale + 2.0f * y1;
                    final int row = py * BASE_SIZE;
                    for (int px = pxStart; px <= pxEnd; px++) {
                        final int p = row + px;
                        if (d > oDepth[p]) {
                            oDepth[p] = d;
                            oColor[p] = shadedTop;
                            oWorldY[p] = y1;
                            oLight[p] = bl;
                            oMeta[p] = metaTop;
                        }
                    }
                }
            }
        }

        // ---- 2. Front face (+RZ at local rz = rz1): local v in [topV1, frontV1) ----
        if (fPy0 <= fPy1) {
            if (isFluid) {
                final int shadedSide = Argb.scale(sideArgb, 0.88f);
                final byte hintByte = (byte) Math.min(255, fluidDepthHint);
                final float[] wDepth = scratch.waterDepth;
                final int[] wColor = scratch.waterColor;
                final float[] wWorldY = scratch.waterWorldY;
                final byte[] wHint = scratch.waterDepthHint;
                for (int py = fPy0; py <= fPy1; py++) {
                    final float vLocal = (py + 0.5f) * upp;
                    final float yHit = rz1 - (vLocal - vOffset) * invVScale;
                    final float d = rz1 + yHit - 1e-4f;
                    final int row = py * BASE_SIZE;
                    for (int px = pxStart; px <= pxEnd; px++) {
                        final int p = row + px;
                        if (d > wDepth[p]) {
                            wDepth[p] = d;
                            wColor[p] = shadedSide;
                            wWorldY[p] = yHit;
                            wHint[p] = hintByte;
                        }
                    }
                }
            } else if (isGlass) {
                final float invSpanY = 1.0f / Math.max(0.25f, y1 - y0);
                final float[] gDepth = scratch.glassDepth;
                final int[] gColor = scratch.glassColor;
                for (int py = fPy0; py <= fPy1; py++) {
                    final float vLocal = (py + 0.5f) * upp;
                    final float yHit = rz1 - (vLocal - vOffset) * invVScale;
                    final float d = rz1 + yHit - 1e-4f;
                    final float fracDown = Math.max(0.0f, Math.min(1.0f, (y1 - yHit) * invSpanY));
                    final float grad = FRONT_SHADE_TOP + (FRONT_SHADE_BOT - FRONT_SHADE_TOP) * fracDown;
                    final int shadedSide = Argb.scale(sideArgb, grad * microVar);
                    final int row = py * BASE_SIZE;
                    for (int px = pxStart; px <= pxEnd; px++) {
                        final int p = row + px;
                        if (d > gDepth[p]) {
                            gDepth[p] = d;
                            gColor[p] = shadedSide;
                        }
                    }
                }
            } else {
                final boolean grassLip = allowGrassLip && looksLikeGrassOverDirt(topArgb, sideArgb);
                final int grassLipColor = grassLip
                    ? Argb.scale(lerpRgb(sideArgb, topArgb, 0.58f), FRONT_SHADE_TOP)
                    : 0;
                final byte metaFront = (byte) (SurfaceHitBuffer.HIT_VALID
                    | SurfaceHitBuffer.HIT_FRONT_FACE
                    | (isEmissive ? SurfaceHitBuffer.HIT_EMISSIVE : 0));
                final float invSpanY = 1.0f / Math.max(0.25f, y1 - y0);
                final float[] oDepth = scratch.opaqueDepth;
                final int[] oColor = scratch.opaqueColor;
                final float[] oWorldY = scratch.opaqueWorldY;
                final byte[] oLight = scratch.opaqueLight;
                final byte[] oMeta = scratch.opaqueMeta;
                for (int py = fPy0; py <= fPy1; py++) {
                    final float vLocal = (py + 0.5f) * upp;
                    final float yHit = rz1 - (vLocal - vOffset) * invVScale;
                    // Tiny negative tie-break epsilon ensures that when a pixel center lands exactly on
                    // the shared edge between block[z]'s occluded front face and block[z+1]'s visible
                    // top face (e.g. every odd row at LOD 1 under 0.75 vertical scale), the closer top
                    // face deterministically wins regardless of rasterization order or cardinal yaw.
                    final float d = rz1 + yHit - 1e-4f;
                    final int shadedSide;
                    if (grassLip && (y1 - yHit) <= 0.28f) {
                        shadedSide = grassLipColor;
                    } else {
                        final float fracDown = Math.max(0.0f, Math.min(1.0f, (y1 - yHit) * invSpanY));
                        final float grad = FRONT_SHADE_TOP + (FRONT_SHADE_BOT - FRONT_SHADE_TOP) * fracDown;
                        shadedSide = Argb.scale(sideArgb, grad * microVar);
                    }
                    final int row = py * BASE_SIZE;
                    for (int px = pxStart; px <= pxEnd; px++) {
                        final int p = row + px;
                        if (d > oDepth[p]) {
                            oDepth[p] = d;
                            oColor[p] = shadedSide;
                            oWorldY[p] = yHit;
                            oLight[p] = bl;
                            oMeta[p] = metaFront;
                        }
                    }
                }
            }
        }
    }

    /** Rasterizes a vertical double-sided cutout {@link ShellShapeGeometry.Quad} ({@code CROSS_PLANT}). */
    private static void rasterizeQuad(
        final int blockX, final int blockZ,
        final ShellShapeGeometry.Quad quad,
        final int blockLight,
        final CardinalYaw yaw,
        final float vScale, final float invVScale,
        final double originU, final double anchorRz, final float vOffset,
        final float upp, final float invUpp,
        final Scratch scratch
    ) {
        final float rx0, rz0, rx1, rz1;
        switch (yaw) {
            case NORTH:
                rx0 = (float) (blockX - originU) + quad.x0();
                rz0 = (float) (blockZ - anchorRz) + quad.z0();
                rx1 = (float) (blockX - originU) + quad.x1();
                rz1 = (float) (blockZ - anchorRz) + quad.z1();
                break;
            case EAST:
                rx0 = (float) (-blockZ - originU) - quad.z0();
                rz0 = (float) (blockX - anchorRz) + quad.x0();
                rx1 = (float) (-blockZ - originU) - quad.z1();
                rz1 = (float) (blockX - anchorRz) + quad.x1();
                break;
            case SOUTH:
                rx0 = (float) (-blockX - originU) - quad.x0();
                rz0 = (float) (-blockZ - anchorRz) - quad.z0();
                rx1 = (float) (-blockX - originU) - quad.x1();
                rz1 = (float) (-blockZ - anchorRz) - quad.z1();
                break;
            default: // WEST
                rx0 = (float) (blockZ - originU) + quad.z0();
                rz0 = (float) (-blockX - anchorRz) - quad.x0();
                rx1 = (float) (blockZ - originU) + quad.z1();
                rz1 = (float) (-blockX - anchorRz) - quad.x1();
                break;
        }
        final float y0 = quad.y0();
        final float y1 = quad.y2();
        final float invY = 1.0f / Math.max(1e-4f, y1 - y0);

        final float minRx = Math.min(rx0, rx1);
        final float maxRx = Math.max(rx0, rx1);
        final float dx = rx1 - rx0;
        if (Math.abs(dx) < 1e-4f) return;

        final int pxStart = Math.max(0, (int) Math.ceil(minRx * invUpp - 0.5f));
        final int pxEnd = Math.min(BASE_SIZE - 1, (int) Math.ceil(maxRx * invUpp - 0.5f) - 1);
        if (pxStart > pxEnd) return;

        final int shaded = Argb.scale(quad.argb(), QUAD_SHADE);
        final int shadedTip = Argb.scale(quad.argb(), 1.04f);
        final byte bl = (byte) blockLight;
        final byte meta = (byte) (SurfaceHitBuffer.HIT_VALID
            | ((quad.flags() & ChunkShell.FLAG_EMISSIVE) != 0 ? SurfaceHitBuffer.HIT_EMISSIVE : 0));

        for (int px = pxStart; px <= pxEnd; px++) {
            final float uLocal = (px + 0.5f) * upp;
            final float qU = (uLocal - rx0) / dx;
            if (qU < 0.0f || qU > 1.0f) continue;
            final float rz = rz0 + qU * (rz1 - rz0);
            final float vMin = (rz - y1) * vScale + vOffset;
            final float vMax = (rz - y0) * vScale + vOffset;
            final int py0 = Math.max(0, (int) Math.ceil(vMin * invUpp - 0.5f));
            final int py1 = Math.min(BASE_SIZE - 1, (int) Math.ceil(vMax * invUpp - 0.5f) - 1);
            for (int py = py0; py <= py1; py++) {
                final float vLocal = (py + 0.5f) * upp;
                final float yHit = rz - (vLocal - vOffset) * invVScale;
                final float qV = (yHit - y0) * invY;
                if (quad.cutout() && !ShellShapeGeometry.Quad.plantCutoutOpaque(qU, qV)) {
                    continue;
                }
                final float d = rz + yHit;
                final int p = py * BASE_SIZE + px;
                if (d > scratch.opaqueDepth[p]) {
                    scratch.opaqueDepth[p] = d;
                    scratch.opaqueColor[p] = qV > 0.65f ? shadedTip : shaded;
                    scratch.opaqueWorldY[p] = yHit;
                    scratch.opaqueLight[p] = bl;
                    scratch.opaqueMeta[p] = meta;
                }
            }
        }
    }

    /**
     * LOD 2–6 fallback path (Section 5.2): watertight front-to-back view-space heightfield horizon
     * sweep using K=1 columns with slope relief and global tint. Never triggers Frame 2 lazy loading,
     * never allocates shadow buffers, never skips rows when {@code vScale < 1}, never leaks cliff
     * void gaps, and stays rotation-invariant across all 4 cardinal yaws with zero cross-tile seams.
     *
     * <p>A K=1 column only knows its top surface, so it is drawn solid down to the foreground
     * horizon: without thickness data a deck over water and a sheer island are the same column.
     * Only a resident chunk shell gives a floating structure its true thickness here.
     */
    private static BaseTileResult rasterizeCoarseK1Tile(
        final ObliqueTileKey key,
        final ObliqueProjection projection,
        final ObliqueColumnSource view,
        final Scratch scratch,
        final boolean captureHits,
        final BooleanSupplier cancelled
    ) {
        final int[] out = new int[BASE_PIXELS];
        Arrays.fill(out, VOID_BG_ARGB);

        final int span = key.spanUnits();
        final int step = Math.max(1, span / BASE_SIZE); // LOD2: 1 block/px, LOD3: 2, LOD4: 4...
        final double originU = key.originU();
        final double originV = key.originV();
        final double upp = span / (double) BASE_SIZE;
        final double invUpp = BASE_SIZE / (double) span;
        final double vScaleD = projection.verticalScale();
        final double invVScaleD = 1.0 / vScaleD;
        final CardinalYaw yaw = projection.yaw();

        // Determine tight global Y range from view so we don't overscan empty air
        final int minYGlobal = Math.min(CompositeColumnView.DEFAULT_MIN_Y, view.globalMinY());
        final int maxYGlobal = Math.max(view.globalMaxY(), 256);

        final double rzMin = originV * invVScaleD + minYGlobal - step * 2.0;
        final double rzMax = (originV + span) * invVScaleD + maxYGlobal + step * 2.0;
        final int rzStart = Math.floorDiv((int) Math.floor(rzMin), step) * step;
        final int rzEnd = Math.floorDiv((int) Math.ceil(rzMax), step) * step;

        // Notify coarse region visits (Frame 1 v7 load only, NEVER Frame 2 lazy shell loading!)
        final int[] coarseWb = new int[4];
        viewBoxToWorldBounds(yaw, originU, originU + span, rzMin, rzMax, coarseWb);
        final int cMinRx = Math.floorDiv(coarseWb[0], 256);
        final int cMaxRx = Math.floorDiv(coarseWb[1], 256);
        final int cMinRz = Math.floorDiv(coarseWb[2], 256);
        final int cMaxRz = Math.floorDiv(coarseWb[3], 256);
        if ((long) (cMaxRx - cMinRx + 1) * (cMaxRz - cMinRz + 1) <= 64L) {
            for (int rZ = cMinRz; rZ <= cMaxRz; rZ++) {
                for (int rX = cMinRx; rX <= cMaxRx; rX++) {
                    view.onRegionVisitedForCoarse(rX, rZ);
                }
            }
        }

        final SurfaceHitBuffer hits = captureHits ? new SurfaceHitBuffer() : null;
        if (hits != null) {
            hits.clear();
            final double anchorRz = Math.floor(originV * invVScaleD);
            hits.configureAnchor(yaw.viewToWorldX(originU, anchorRz), yaw.viewToWorldZ(originU, anchorRz));
        }

        final boolean uIsX = yaw == CardinalYaw.NORTH || yaw == CardinalYaw.SOUTH;
        final boolean rzNegated = yaw == CardinalYaw.SOUTH || yaw == CardinalYaw.WEST;
        final int varyingStep = rzNegated ? -1 : 1;
        final int rowCount = (rzEnd - rzStart) / step + 1;
        final int[] prevColTopY = scratch.ensureCoarsePrevTopY(rowCount);
        final boolean[] colPainted = scratch.coarsePainted;

        // Seed left-neighbor heights from px = -1 (the right edge of the tile to the left) so
        // 2D directional hillshade stays seamless across tile boundaries.
        final double uSeed = originU - 0.5 * upp;
        final int seedFixedCoord = fixedCoordForU(yaw, uSeed);
        for (int rowIdx = 0, rzi = rzEnd; rzi >= rzStart; rzi -= step, rowIdx++) {
            final double rzCenter = rzi + step * 0.5;
            final int varyingCoord = (int) Math.floor(rzNegated ? -rzCenter : rzCenter);
            final int wx = uIsX ? seedFixedCoord : varyingCoord;
            final int wz = uIsX ? varyingCoord : seedFixedCoord;
            final CompositeColumnView.K1Column seedCol = view.sampleK1(wx, wz);
            prevColTopY[rowIdx] = (seedCol.valid() && !seedCol.voidColumn())
                ? seedCol.surfaceY() : Integer.MIN_VALUE;
        }

        for (int px = 0; px < BASE_SIZE; px++) {
            if (cancelled.getAsBoolean()) {
                return null;
            }
            final double uCenter = originU + (px + 0.5) * upp;
            final int fixedCoord = fixedCoordForU(yaw, uCenter);
            Arrays.fill(colPainted, false);
            int horizonPy = BASE_SIZE;
            boolean prevValid = false;
            int prevTopY = Integer.MIN_VALUE;
            // Tracks whether the immediately preceding row connected continuously down to the
            // foreground horizon (no open cavity underneath), plus that grounded surface's top Y.
            boolean prevGrounded = false;
            int prevGroundTopY = Integer.MIN_VALUE;
            // Top screen row of the preceding non-grounded surface (e.g. a K=1 island border or
            // floating shell edge), preventing subsequent K=1 rows from extruding down to BASE_SIZE.
            int prevUngroundedSurfacePy = BASE_SIZE;
            int cachedCx = Integer.MIN_VALUE;
            int cachedCz = Integer.MIN_VALUE;
            ChunkShell cachedShell = null;

            // Front-to-back sweep: closest columns (largest rz) paint first and advance horizonPy
            for (int rowIdx = 0, rzi = rzEnd; rzi >= rzStart; rzi -= step, rowIdx++) {
                if (horizonPy <= 0) {
                    Arrays.fill(prevColTopY, rowIdx, rowCount, Integer.MIN_VALUE);
                    break;
                }
                final double rzCenter = rzi + step * 0.5;
                final int varyingCoord = (int) Math.floor(rzNegated ? -rzCenter : rzCenter);
                final int wx = uIsX ? fixedCoord : varyingCoord;
                final int wz = uIsX ? varyingCoord : fixedCoord;
                final CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                if (!col.valid() || col.voidColumn()) {
                    prevColTopY[rowIdx] = Integer.MIN_VALUE;
                    prevValid = false;
                    prevTopY = Integer.MIN_VALUE;
                    prevGrounded = false;
                    prevGroundTopY = Integer.MIN_VALUE;
                    prevUngroundedSurfacePy = BASE_SIZE;
                    continue;
                }

                final int leftTopY = prevColTopY[rowIdx];

                // Zero-IO resident ChunkShell check: never triggers Frame 2 lazy loading, but whenever
                // a shell is already in memory, use its exact vertical bounds for both single-layer
                // and multi-layer columns so overhangs, domes, and sky platforms never extrude across
                // the open cavity or void beneath them.
                final int cx = wx >> 4;
                final int cz = wz >> 4;
                if (cx != cachedCx || cz != cachedCz) {
                    cachedCx = cx;
                    cachedCz = cz;
                    cachedShell = view.getShell(cx, cz);
                }
                if (cachedShell != null && !cachedShell.isEmpty()) {
                    final int colIdx = ((wz & 15) << 4) | (wx & 15);
                    final int start = cachedShell.columnStart(colIdx);
                    final int end = cachedShell.columnEnd(colIdx);
                    if (start < end) {
                        final int topNodeTop = cachedShell.nodeYTop(start);
                        final int chunkWater = cachedShell.chunkWaterArgb();
                        boolean rowGrounded = false;
                        int rowGroundTopY = Integer.MIN_VALUE;
                        int rowTopSurfacePy = BASE_SIZE;
                        int runTopY = topNodeTop;
                        for (int i = start; i < end; i++) {
                            final int nTop = cachedShell.nodeYTop(i);
                            final int nBot = cachedShell.nodeYBottom(i);
                            if (i > start && nTop < cachedShell.nodeYBottom(i - 1) - 1) {
                                runTopY = nTop;
                            }
                            final byte flags = cachedShell.nodeFlags(i);
                            final boolean isFluid = (flags & ChunkShell.FLAG_FLUID) != 0;
                            final double layerTopY = isFluid ? (nTop + 14.0 / 16.0) : (nTop + 1.0);
                            final double vTop0 = (rzi - layerTopY) * vScaleD;
                            final double vTop1 = (rzi + step - layerTopY) * vScaleD;
                            final int pyTop = (int) Math.floor((vTop0 - originV) * invUpp);
                            final int pyFrontStart = (int) Math.floor((vTop1 - originV) * invUpp);
                            if (pyTop >= horizonPy) {
                                if (!rowGrounded) {
                                    rowGrounded = true;
                                    rowGroundTopY = runTopY;
                                }
                                break; // remaining nodes have strictly lower yTop -> also occluded
                            }

                            final boolean contiguousBelow = !isFluid
                                && i + 1 < end
                                && cachedShell.nodeYTop(i + 1) == nBot - 1;
                            final boolean layerGrounded;
                            final int effectiveBot;
                            if (contiguousBelow) {
                                layerGrounded = false;
                                effectiveBot = nBot;
                            } else {
                                final long support = resolveCoarseShellBottom(
                                    view, cachedShell, cx, cz, fixedCoord, varyingCoord,
                                    varyingStep, step, uIsX, nBot, prevGrounded, prevGroundTopY
                                );
                                layerGrounded = (support & COARSE_SHELL_GROUNDED_BIT) != 0L;
                                effectiveBot = (int) support;
                            }

                            final double vBot1 = (rzi + step - effectiveBot) * vScaleD;
                            final int pyBot = (int) Math.floor((vBot1 - originV) * invUpp);
                            final int drawStart = Math.max(0, pyTop);
                            final int drawEnd = layerGrounded
                                ? horizonPy
                                : Math.min(horizonPy, Math.max(drawStart + 1, pyBot));
                            if (drawStart >= drawEnd) {
                                continue;
                            }
                            if (drawStart < rowTopSurfacePy) {
                                rowTopSurfacePy = drawStart;
                            }
                            if (!rowGrounded && (layerGrounded || pyBot >= horizonPy)) {
                                rowGrounded = true;
                                rowGroundTopY = runTopY;
                            }

                            int topColor;
                            int sideColor;
                            if (isFluid) {
                                final int wArgb = chunkWater != 0 ? chunkWater : cachedShell.nodeTopArgb(i);
                                final int floorArgb = (i + 1 < end)
                                    ? cachedShell.nodeTopArgb(i + 1) : col.floorArgb();
                                final int depth = (i + 1 < end)
                                    ? Math.max(1, Math.min(32, nTop - cachedShell.nodeYTop(i + 1)))
                                    : Math.max(1, Math.min(32, col.fluidDepth()));
                                topColor = shadeWaterOverFloor(floorArgb, wArgb, depth);
                                sideColor = Argb.scale(topColor, 0.84f);
                            } else {
                                // Hillshade follows the column's top surface at the height K=1
                                // would report for it, so resident shells shade like K=1 columns.
                                final float slopeMul = (i == start)
                                    ? coarseSlopeMultiplier(nTop, prevTopY, leftTopY, step, prevValid)
                                    : 1.0f;
                                topColor = Argb.scale(cachedShell.nodeTopArgb(i), slopeMul);
                                sideColor = cachedShell.nodeSideArgb(i);
                            }
                            final int topEnd = Math.max(drawStart, Math.min(drawEnd, pyFrontStart));
                            final int effTopEnd = (topEnd == drawStart && (!prevValid || nTop <= prevTopY))
                                ? Math.min(drawEnd, drawStart + 1)
                                : topEnd;
                            paintCoarseSpan(
                                out, colPainted, hits, px, drawStart, effTopEnd, drawEnd,
                                topColor, sideColor, isFluid, cachedShell.nodeBlockLight(i),
                                layerTopY, rzi + step, originV, upp, invVScaleD, uCenter, yaw
                            );
                            while (horizonPy > 0 && colPainted[horizonPy - 1]) {
                                horizonPy--;
                            }
                        }
                        prevColTopY[rowIdx] = topNodeTop;
                        prevTopY = topNodeTop;
                        prevValid = true;
                        prevGrounded = rowGrounded;
                        prevGroundTopY = rowGrounded ? rowGroundTopY : Integer.MIN_VALUE;
                        prevUngroundedSurfacePy = rowGrounded
                            ? BASE_SIZE
                            : Math.min(prevUngroundedSurfacePy, rowTopSurfacePy);
                        continue;
                    }
                }

                final int topY = col.surfaceY();
                prevColTopY[rowIdx] = topY;
                final double vTop0 = (rzi - (topY + 1.0)) * vScaleD;
                final double vTop1 = (rzi + step - (topY + 1.0)) * vScaleD;
                final int pyTop = (int) Math.floor((vTop0 - originV) * invUpp);
                final int pyFrontStart = (int) Math.floor((vTop1 - originV) * invUpp);

                if (pyTop >= horizonPy) {
                    // Completely occluded behind closer foreground terrain
                    prevValid = true;
                    prevTopY = topY;
                    prevGrounded = true;
                    prevGroundTopY = topY;
                    prevUngroundedSurfacePy = BASE_SIZE;
                    continue;
                }

                final int drawStart = Math.max(0, pyTop);
                final int drawEnd;
                final boolean rowGrounded;
                if (prevGrounded) {
                    // Watertight cliff down to the foreground column's horizon (0 void gaps)
                    drawEnd = horizonPy;
                    rowGrounded = true;
                } else if (prevValid && drawStart < prevUngroundedSurfacePy) {
                    // Behind a non-grounded border/shell rim: bridge tightly down to the rim's
                    // top row without leaking a vertical curtain down to the tile's bottom edge.
                    drawEnd = Math.min(horizonPy, prevUngroundedSurfacePy);
                    rowGrounded = drawEnd >= horizonPy;
                } else {
                    // Clean bounded skirt at unloaded/void border or newly exposed lower terrace
                    final double vSkirt = (rzi + step - (topY - Math.max(6, step * 2))) * vScaleD;
                    final int pySkirt = (int) Math.floor((vSkirt - originV) * invUpp);
                    drawEnd = Math.min(horizonPy, Math.max(drawStart + 1, pySkirt));
                    rowGrounded = pySkirt >= horizonPy;
                }

                if (drawStart < drawEnd) {
                    int topColor = col.topArgb();
                    int sideColor = col.sideArgb();
                    if (col.water()) {
                        final int depth = Math.max(1, Math.min(32, col.fluidDepth()));
                        topColor = shadeWaterOverFloor(col.floorArgb(), topColor, depth);
                        sideColor = Argb.scale(topColor, 0.84f);
                    } else {
                        final float slopeMul = coarseSlopeMultiplier(topY, prevTopY, leftTopY, step, prevValid);
                        topColor = Argb.scale(topColor, slopeMul);
                    }

                    final int topEnd = Math.max(drawStart, Math.min(drawEnd, pyFrontStart));
                    // Always give at least 1 pixel of top surface if this row newly breaks the horizon
                    // on non-vertical terrain so thin 0.75-px top faces never turn into pure cliff stripes
                    final int effTopEnd = (topEnd == drawStart && (!prevValid || topY <= prevTopY))
                        ? Math.min(drawEnd, drawStart + 1)
                        : topEnd;

                    final double topHitY = col.water() ? (topY + 14.0 / 16.0) : (topY + 1.0);
                    paintCoarseSpan(
                        out, colPainted, hits, px, drawStart, effTopEnd, drawEnd,
                        topColor, sideColor, col.water(), col.blockLight(),
                        topHitY, rzi + step, originV, upp, invVScaleD, uCenter, yaw
                    );
                }

                while (horizonPy > 0 && colPainted[horizonPy - 1]) {
                    horizonPy--;
                }
                prevValid = true;
                prevTopY = topY;
                prevGrounded = rowGrounded;
                prevGroundTopY = rowGrounded ? topY : Integer.MIN_VALUE;
                prevUngroundedSurfacePy = rowGrounded
                    ? BASE_SIZE
                    : Math.min(prevUngroundedSurfacePy, drawStart);
            }
        }
        return new BaseTileResult(key, out, hits, 0);
    }

    private static long packCoarseShellSupport(final boolean grounded, final int effectiveBot) {
        return (grounded ? COARSE_SHELL_GROUNDED_BIT : 0L) | (effectiveBot & 0xFFFFFFFFL);
    }

    /**
     * Resolves whether a resident {@link ChunkShell} layer's bottom {@code nBot} connects
     * continuously across any skipped {@code step - 1} coarse blocks back to the previous row's
     * grounded surface, returning a packed {@code (grounded, effectiveBot)} pair.
     *
     * <p>At LOD 2 ({@code step == 1}) no blocks are skipped, so grounding is an O(1) check against
     * {@code prevGroundTopY}. At LOD 3–6 ({@code step > 1}), walking the skipped blocks keeps steep
     * solid slopes and curved floating roofs watertight while stopping single-layer arches, domes,
     * and sky platforms from extruding across the open space beneath them.
     */
    private static long resolveCoarseShellBottom(
        final ObliqueColumnSource view,
        final ChunkShell currentShell,
        final int currentCx,
        final int currentCz,
        final int fixedCoord,
        final int varyingCoord,
        final int varyingStep,
        final int step,
        final boolean uIsX,
        final int nBot,
        final boolean prevGrounded,
        final int prevGroundTopY
    ) {
        if (prevGrounded && nBot <= prevGroundTopY + 1) {
            return packCoarseShellSupport(true, nBot);
        }
        if (step <= 1) {
            return packCoarseShellSupport(false, nBot);
        }

        int chainBot = nBot;
        int midCx = currentCx;
        int midCz = currentCz;
        ChunkShell midShell = currentShell;
        boolean chainConnected = true;

        for (int k = 1; k < step; k++) {
            final int midVarying = varyingCoord + k * varyingStep;
            final int midWx = uIsX ? fixedCoord : midVarying;
            final int midWz = uIsX ? midVarying : fixedCoord;
            final int cx = midWx >> 4;
            final int cz = midWz >> 4;
            if (cx != midCx || cz != midCz) {
                midCx = cx;
                midCz = cz;
                midShell = view.getShell(cx, cz);
            }
            if (midShell == null || midShell.isEmpty()) {
                final CompositeColumnView.K1Column midCol = view.sampleK1(midWx, midWz);
                if (!midCol.valid() || midCol.voidColumn() || midCol.surfaceY() < chainBot - 1) {
                    chainConnected = false;
                    break;
                }
                if (prevGrounded) {
                    return packCoarseShellSupport(true, Math.min(chainBot, prevGroundTopY));
                }
                chainBot = Math.min(chainBot, midCol.surfaceY());
                continue;
            }

            final int midColIdx = ((midWz & 15) << 4) | (midWx & 15);
            final int mStart = midShell.columnStart(midColIdx);
            final int mEnd = midShell.columnEnd(midColIdx);
            boolean matched = false;
            int nextBot = chainBot;
            for (int m = mStart; m < mEnd; m++) {
                final int mTop = midShell.nodeYTop(m);
                final int mBot = midShell.nodeYBottom(m);
                if (mTop < nextBot - 1) {
                    break; // strictly descending by yTop
                }
                if (mBot <= nextBot + 1) {
                    matched = true;
                    if (mBot < nextBot) {
                        nextBot = mBot;
                    }
                }
            }
            if (!matched) {
                chainConnected = false;
                break;
            }
            chainBot = nextBot;
        }

        final boolean grounded = prevGrounded && chainConnected && chainBot <= prevGroundTopY + 1;
        return packCoarseShellSupport(grounded, chainBot);
    }

    private static int fixedCoordForU(final CardinalYaw yaw, final double uCenter) {
        return switch (yaw) {
            case NORTH -> (int) Math.floor(uCenter);
            case SOUTH -> (int) Math.floor(-uCenter);
            case EAST -> (int) Math.floor(-uCenter);
            case WEST -> (int) Math.floor(uCenter);
        };
    }

    /**
     * 2D Lambertian directional hillshade for coarse LOD terrain: combines front-back ({@code dRz})
     * and left-right ({@code dU}) height gradients against an upper-left key light so hills, ridges,
     * and tree canopies keep crisp 3D relief without altering flat terrain ({@code 1.00}).
     */
    private static float coarseSlopeMultiplier(
        final int topY,
        final int prevTopY,
        final int leftTopY,
        final int step,
        final boolean usePrev
    ) {
        final int dRz = (usePrev && prevTopY != Integer.MIN_VALUE) ? (topY - prevTopY) : 0;
        final int rawDu = (leftTopY != Integer.MIN_VALUE) ? (topY - leftTopY) : 0;
        final int dU = Math.abs(rawDu) <= MAX_K1_SKIRT_DEPTH ? rawDu : 0;
        if (dRz == 0 && dU == 0) {
            return 1.0f;
        }
        final float invStep = 1.0f / step;
        final float sU = Math.max(-6.0f, Math.min(6.0f, dU * invStep));
        final float sRz = Math.max(-6.0f, Math.min(6.0f, dRz * invStep));
        final float invLen = 1.0f / (float) Math.sqrt(sU * sU + sRz * sRz + 4.0f);
        // Unit normal N = (-sU, 2, sRz) * invLen dotted with unit light L = (0.45, 0.78, 0.43),
        // normalized by 1 / 0.78 so flat terrain evaluates to exactly 1.0.
        final float ndotl = (-sU * 0.45f + 1.56f + sRz * 0.43f) * invLen;
        final float rel = ndotl * (1.0f / 0.78f);
        return Math.max(0.72f, Math.min(1.14f, 0.24f + 0.76f * rel));
    }

    private static void paintCoarseSpan(
        final int[] out,
        final boolean[] colPainted,
        final SurfaceHitBuffer hits,
        final int px,
        final int drawStart,
        final int effTopEnd,
        final int drawEnd,
        final int topColor,
        final int rawSideColor,
        final boolean isWater,
        final int blockLight,
        final double topHitY,
        final double frontFaceRz,
        final double originV,
        final double upp,
        final double invVScaleD,
        final double uCenter,
        final CardinalYaw yaw
    ) {
        final int topOpaque = topColor | 0xFF000000;
        final int wallSpan = Math.max(1, Math.min(24, drawEnd - effTopEnd));
        final boolean recordHits = hits != null && (px & 1) == 0;
        final int sx = px >>> 1;
        final byte baseFlags = (byte) (SurfaceHitBuffer.HIT_VALID
            | (isWater ? SurfaceHitBuffer.HIT_WATER : 0));
        final byte bl = (byte) (blockLight & 0xF);

        for (int py = drawStart; py < effTopEnd; py++) {
            if (colPainted[py]) {
                continue;
            }
            colPainted[py] = true;
            out[py * BASE_SIZE + px] = topOpaque;
            if (recordHits && (py & 1) == 0) {
                final int sIdx = (py >>> 1) * SHADOW_SIZE + sx;
                final double vCenter = originV + (py + 0.5) * upp;
                final double hitRz = vCenter * invVScaleD + topHitY;
                hits.setHit(sIdx, yaw.viewToWorldX(uCenter, hitRz), (float) topHitY, yaw.viewToWorldZ(uCenter, hitRz));
                hits.blockLight[sIdx] = bl;
                hits.surfaceFlags[sIdx] = baseFlags;
            }
        }
        for (int py = effTopEnd; py < drawEnd; py++) {
            if (colPainted[py]) {
                continue;
            }
            colPainted[py] = true;
            final int sideOpaque;
            if (isWater) {
                sideOpaque = rawSideColor | 0xFF000000;
            } else {
                final float t = Math.min(1.0f, (py - effTopEnd) / (float) wallSpan);
                final float shade = FRONT_SHADE_TOP + (COARSE_FRONT_SHADE_BOT - FRONT_SHADE_TOP) * t;
                sideOpaque = Argb.scale(rawSideColor, shade) | 0xFF000000;
            }
            out[py * BASE_SIZE + px] = sideOpaque;
            if (recordHits && (py & 1) == 0) {
                final int sIdx = (py >>> 1) * SHADOW_SIZE + sx;
                final double vCenter = originV + (py + 0.5) * upp;
                final double hitY = Math.min(topHitY, frontFaceRz - vCenter * invVScaleD);
                final double hitRz = vCenter * invVScaleD + hitY;
                hits.setHit(sIdx, yaw.viewToWorldX(uCenter, hitRz), (float) hitY, yaw.viewToWorldZ(uCenter, hitRz));
                hits.blockLight[sIdx] = bl;
                hits.surfaceFlags[sIdx] = (byte) (baseFlags | SurfaceHitBuffer.HIT_FRONT_FACE);
            }
        }
    }

    /**
     * Exact CPU simulation of GPU Lite Mode compositing (Section 5.2):
     * <ul>
     *   <li>{@code basePixels256}: {@code NEAREST} sampled, multiplied by {@code preset.baseTintRgb()}
     *       (native 2D Vertex Color Tint).</li>
     *   <li>{@code shadowRgba128}: {@code LINEAR + CLAMP_TO_EDGE} bilinearly sampled, alpha scaled by
     *       {@code fadeAlpha in [0..1]}, composited via standard {@code SRC_ALPHA} blend.</li>
     * </ul>
     */
    public static int[] compositeFrame(
        final int[] basePixels256,
        final int[] shadowRgba128,
        final DaylightAtmosphere.HourPreset preset,
        final float fadeAlpha
    ) {
        final int[] out = new int[BASE_PIXELS];
        final int tint = preset.baseTintRgb();
        final int tR = Argb.red(tint);
        final int tG = Argb.green(tint);
        final int tB = Argb.blue(tint);
        final float clampedFade = Math.max(0.0f, Math.min(1.0f, fadeAlpha));
        final boolean hasShadow = shadowRgba128 != null && clampedFade > 0.001f;

        for (int py = 0; py < BASE_SIZE; py++) {
            // Hardware LINEAR + CLAMP_TO_EDGE UV mapping from 256 -> 128 texel centers:
            // Pixel center (py + 0.5) / 256 corresponds to shadow texel coordinate (py + 0.5) * 0.5 - 0.5
            final float syF = (py + 0.5f) * 0.5f - 0.5f;
            final int sy0 = Math.max(0, Math.min(SHADOW_SIZE - 1, (int) Math.floor(syF)));
            final int sy1 = Math.max(0, Math.min(SHADOW_SIZE - 1, sy0 + 1));
            final float fy = Math.max(0.0f, Math.min(1.0f, syF - sy0));

            final int rowBase = py * BASE_SIZE;
            final int rowS0 = sy0 * SHADOW_SIZE;
            final int rowS1 = sy1 * SHADOW_SIZE;

            for (int px = 0; px < BASE_SIZE; px++) {
                final int b = basePixels256[rowBase + px];
                int r = (Argb.red(b) * tR) / 255;
                int g = (Argb.green(b) * tG) / 255;
                int bl = (Argb.blue(b) * tB) / 255;

                if (hasShadow) {
                    final float sxF = (px + 0.5f) * 0.5f - 0.5f;
                    final int sx0 = Math.max(0, Math.min(SHADOW_SIZE - 1, (int) Math.floor(sxF)));
                    final int sx1 = Math.max(0, Math.min(SHADOW_SIZE - 1, sx0 + 1));
                    final float fx = Math.max(0.0f, Math.min(1.0f, sxF - sx0));

                    final int c00 = shadowRgba128[rowS0 + sx0];
                    final int c10 = shadowRgba128[rowS0 + sx1];
                    final int c01 = shadowRgba128[rowS1 + sx0];
                    final int c11 = shadowRgba128[rowS1 + sx1];

                    final float w00 = (1.0f - fx) * (1.0f - fy);
                    final float w10 = fx * (1.0f - fy);
                    final float w01 = (1.0f - fx) * fy;
                    final float w11 = fx * fy;

                    final float sA = (Argb.alpha(c00) * w00 + Argb.alpha(c10) * w10
                        + Argb.alpha(c01) * w01 + Argb.alpha(c11) * w11) * (clampedFade / 255.0f);
                    if (sA > 0.001f) {
                        final float sR = Argb.red(c00) * w00 + Argb.red(c10) * w10
                            + Argb.red(c01) * w01 + Argb.red(c11) * w11;
                        final float sG = Argb.green(c00) * w00 + Argb.green(c10) * w10
                            + Argb.green(c01) * w01 + Argb.green(c11) * w11;
                        final float sB = Argb.blue(c00) * w00 + Argb.blue(c10) * w10
                            + Argb.blue(c01) * w01 + Argb.blue(c11) * w11;
                        final float invA = 1.0f - sA;
                        r = clamp255(Math.round(sR * sA + r * invA));
                        g = clamp255(Math.round(sG * sA + g * invA));
                        bl = clamp255(Math.round(sB * sA + bl * invA));
                    }
                }
                out[rowBase + px] = 0xFF000000 | (r << 16) | (g << 8) | bl;
            }
        }
        return out;
    }

    /** Double-precision counterpart of {@link ObliqueProjection#viewBoxToWorldBounds} for +-30M safety. */
    static void viewBoxToWorldBounds(
        final CardinalYaw yaw,
        final double u0, final double u1,
        final double rz0, final double rz1,
        final int[] outMinXMaxXMinZMaxZ
    ) {
        final double wx0 = yaw.viewToWorldX(u0, rz0);
        final double wz0 = yaw.viewToWorldZ(u0, rz0);
        final double wx1 = yaw.viewToWorldX(u1, rz0);
        final double wz1 = yaw.viewToWorldZ(u1, rz0);
        final double wx2 = yaw.viewToWorldX(u0, rz1);
        final double wz2 = yaw.viewToWorldZ(u0, rz1);
        final double wx3 = yaw.viewToWorldX(u1, rz1);
        final double wz3 = yaw.viewToWorldZ(u1, rz1);

        final double minX = Math.min(Math.min(wx0, wx1), Math.min(wx2, wx3));
        final double maxX = Math.max(Math.max(wx0, wx1), Math.max(wx2, wx3));
        final double minZ = Math.min(Math.min(wz0, wz1), Math.min(wz2, wz3));
        final double maxZ = Math.max(Math.max(wz0, wz1), Math.max(wz2, wz3));

        outMinXMaxXMinZMaxZ[0] = (int) Math.floor(minX);
        outMinXMaxXMinZMaxZ[1] = (int) Math.ceil(maxX) - 1;
        outMinXMaxXMinZMaxZ[2] = (int) Math.floor(minZ);
        outMinXMaxXMinZMaxZ[3] = (int) Math.ceil(maxZ) - 1;
    }

    private static boolean horizontalIntersectsU(
        final int minWx, final int maxWx,
        final int minWz, final int maxWz,
        final CardinalYaw yaw,
        final double originU, final float span
    ) {
        final double rxA = yaw.worldToRx((double) minWx, (double) minWz) - originU;
        final double rxB = yaw.worldToRx((double) maxWx, (double) maxWz) - originU;
        return Math.max(rxA, rxB) > 0.0 && Math.min(rxA, rxB) < span;
    }

    private static boolean boxIntersectsTile(
        final int minWx, final int minY, final int minWz,
        final int maxWx, final int maxY, final int maxWz,
        final CardinalYaw yaw, final float vScale, final float vOffset,
        final double originU, final double anchorRz,
        final float span
    ) {
        final double rxA = yaw.worldToRx((double) minWx, (double) minWz) - originU;
        final double rxB = yaw.worldToRx((double) maxWx, (double) maxWz) - originU;
        if (Math.max(rxA, rxB) <= 0.0 || Math.min(rxA, rxB) >= span) {
            return false;
        }
        final double rzA = yaw.worldToRz((double) minWx, (double) minWz) - anchorRz;
        final double rzB = yaw.worldToRz((double) maxWx, (double) maxWz) - anchorRz;
        final double bRzMin = Math.min(rzA, rzB);
        final double bRzMax = Math.max(rzA, rzB);
        final double projVMin = (bRzMin - maxY) * vScale + vOffset;
        final double projVMax = (bRzMax - minY) * vScale + vOffset;
        return projVMax > 0.0 && projVMin < span;
    }

    private static boolean looksLikeGrassOverDirt(final int topArgb, final int sideArgb) {
        final int tG = Argb.green(topArgb);
        final int tR = Argb.red(topArgb);
        final int sR = Argb.red(sideArgb);
        final int sG = Argb.green(sideArgb);
        return (tG - tR > 16) && (sR >= sG);
    }

    private static int lerpRgb(final int a, final int b, final float t) {
        final float inv = 1.0f - t;
        final int r = clamp255(Math.round(Argb.red(a) * inv + Argb.red(b) * t));
        final int g = clamp255(Math.round(Argb.green(a) * inv + Argb.green(b) * t));
        final int bl = clamp255(Math.round(Argb.blue(a) * inv + Argb.blue(b) * t));
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static int clamp255(final int v) {
        return v < 0 ? 0 : Math.min(255, v);
    }
}
