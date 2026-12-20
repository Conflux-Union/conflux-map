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

    private static final float TOP_SHADE = 1.00f;
    private static final float FRONT_SHADE_TOP = 0.81f;
    private static final float FRONT_SHADE_BOT = 0.74f;
    private static final float QUAD_SHADE = 0.92f;
    private static final int VOID_BG_ARGB = 0xFF141822;
    /** Deep interior cave mouth shadow tone (warm dark charcoal rather than cold blue void). */
    private static final int CAVE_DEEP_ARGB = 0xFF1A191E;
    private static final float[] CAVE_RING_SHADE = {0.50f, 0.62f, 0.68f, 0.72f};
    private static final int CAVE_ENCLOSURE_PROBE = 14;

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

        public static final byte HIT_VALID = 1 << 0;
        public static final byte HIT_FRONT_FACE = 1 << 1;
        public static final byte HIT_WATER = 1 << 2;
        public static final byte HIT_EMISSIVE = 1 << 3;

        public void clear() {
            Arrays.fill(surfaceFlags, (byte) 0);
            Arrays.fill(blockLight, (byte) 0);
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

        void reset() {
            Arrays.fill(opaqueColor, Argb.TRANSPARENT);
            Arrays.fill(opaqueDepth, Float.NEGATIVE_INFINITY);
            Arrays.fill(opaqueWorldY, Float.NEGATIVE_INFINITY);
            Arrays.fill(opaqueLight, (byte) 0);
            Arrays.fill(opaqueMeta, (byte) 0);
            Arrays.fill(waterDepth, Float.NEGATIVE_INFINITY);
            Arrays.fill(waterColor, Argb.TRANSPARENT);
            Arrays.fill(waterDepthHint, (byte) 0);
            Arrays.fill(glassDepth, Float.NEGATIVE_INFINITY);
            Arrays.fill(glassColor, Argb.TRANSPARENT);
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
        final float originU = key.originU();
        final float originV = key.originV();
        final float upp = span / (float) BASE_SIZE;
        final float invUpp = BASE_SIZE / (float) span;
        final float vScale = projection.verticalScale();
        final float invVScale = projection.invVerticalScale();
        final CardinalYaw yaw = projection.yaw();

        // Conservative global Y bounds to enumerate candidate regions
        final float vMin = originV;
        final float vMax = originV + span;
        final float rzMinGlobal = vMin * invVScale + CompositeColumnView.DEFAULT_MIN_Y - 2.0f;
        final float rzMaxGlobal = vMax * invVScale + 384.0f + 2.0f;

        final int[] worldBounds = new int[4];
        projection.viewBoxToWorldBounds(originU - 1.0f, originU + span + 1.0f, rzMinGlobal, rzMaxGlobal, worldBounds);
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
                final float regMinWx = regX * 256.0f;
                final float regMaxWx = regMinWx + 256.0f;
                final float regMinWz = regZ * 256.0f;
                final float regMaxWz = regMinWz + 256.0f;
                if (!boxIntersectsTile(
                    regMinWx, regYBounds[0], regMinWz,
                    regMaxWx, regYBounds[1] + 1.0f, regMaxWz,
                    yaw, vScale, originU, originU + span, vMin, vMax
                )) {
                    continue;
                }
                view.onRegionVisitedForDetail(regX, regZ);

                // Level 2: Per-chunk Y envelope culling inside surviving region
                final int baseCx = regX * 16;
                final int baseCz = regZ * 16;
                for (int lcz = 0; lcz < 16; lcz++) {
                    final int cz = baseCz + lcz;
                    final float cMinWz = cz * 16.0f;
                    final float cMaxWz = cMinWz + 16.0f;
                    for (int lcx = 0; lcx < 16; lcx++) {
                        final int cx = baseCx + lcx;
                        final float cMinWx = cx * 16.0f;
                        final float cMaxWx = cMinWx + 16.0f;
                        // Fast U-strip rejection before querying chunk envelope
                        if (!horizontalIntersectsU(cMinWx, cMaxWx, cMinWz, cMaxWz, yaw, originU, originU + span)) {
                            continue;
                        }
                        if (!view.chunkYBounds(cx, cz, chkYBounds)) {
                            continue;
                        }
                        if (!boxIntersectsTile(
                            cMinWx, chkYBounds[0], cMinWz,
                            cMaxWx, chkYBounds[1] + 1.0f, cMaxWz,
                            yaw, vScale, originU, originU + span, vMin, vMax
                        )) {
                            continue;
                        }
                        view.recordChunkFetched();
                        chunksTouched++;
                        rasterizeChunk(
                            cx, cz, view, yaw, vScale, invVScale,
                            originU, originV, upp, invUpp, span, scratch
                        );
                    }
                }
            }
        }

        // Smoothly darken enclosed cave-mouth / overhang cavities from surrounding rock tone
        // inward to deep cave shadow, leaving open map-edge void untouched.
        fillEnclosedCaveHoles(scratch.opaqueColor);

        // Compose final time-invariant 256x256 base tile: opaque + glass + translucent waterZ
        final int[] out = new int[BASE_PIXELS];
        for (int p = 0; p < BASE_PIXELS; p++) {
            int col = scratch.opaqueColor[p];
            if (col == Argb.TRANSPARENT) {
                col = VOID_BG_ARGB;
            }
            // Translucent non-fluid (glass) in front of opaque
            if (scratch.glassDepth[p] > scratch.opaqueDepth[p] && scratch.glassColor[p] != Argb.TRANSPARENT) {
                col = Argb.blendOver(col, scratch.glassColor[p]);
            }
            // Translucent water in front of opaque seafloor (and behind bridges!)
            if (scratch.waterDepth[p] > scratch.opaqueDepth[p] && scratch.waterColor[p] != Argb.TRANSPARENT) {
                final float seaY = scratch.opaqueWorldY[p];
                final float watY = scratch.waterWorldY[p];
                final int depthBlocks;
                if (seaY > Float.NEGATIVE_INFINITY * 0.5f && watY >= seaY) {
                    depthBlocks = Math.max(1, Math.min(32, (int) Math.ceil(watY - seaY)));
                } else {
                    depthBlocks = Math.max(1, scratch.waterDepthHint[p] & 0xFF);
                }
                final float floorBright = (float) ShadingPipeline.seafloorBrightness(depthBlocks);
                final int darkenedFloor = Argb.scale(col, floorBright);
                final int wArgb = scratch.waterColor[p];
                // Depth-dependent opacity: shallow water reveals riverbed/pillars, deep ocean saturates
                final int baseA = Math.max(96, Argb.alpha(wArgb));
                final int effA = Math.min(238, baseA + Math.min(95, depthBlocks * 9));
                final int tintedWater = (effA << 24) | (wArgb & 0x00FFFFFF);
                col = Argb.blendOver(darkenedFloor, tintedWater);
                if (depthBlocks <= 1) {
                    // Subtle shoreline clarity
                    col = Argb.blendOver(col, 0x18FFFFFF);
                }
            }
            out[p] = col | 0xFF000000;
        }

        final SurfaceHitBuffer hitBuffer = captureHits ? new SurfaceHitBuffer() : null;
        if (hitBuffer != null) {
            extractHalfResHitBuffer(hitBuffer, scratch, yaw, invVScale, originU, originV, upp);
        }

        return new BaseTileResult(key, out, hitBuffer, chunksTouched);
    }

    private static void extractHalfResHitBuffer(
        final SurfaceHitBuffer hits,
        final Scratch scratch,
        final CardinalYaw yaw,
        final float invVScale,
        final float originU,
        final float originV,
        final float upp
    ) {
        hits.clear();
        for (int sy = 0; sy < SHADOW_SIZE; sy++) {
            final int py = sy * 2;
            final float v = originV + (py + 0.5f) * upp;
            final float vOverS = v * invVScale;
            final int row = py * BASE_SIZE;
            for (int sx = 0; sx < SHADOW_SIZE; sx++) {
                final int px = sx * 2;
                final float u = originU + (px + 0.5f) * upp;
                final int bestP = row + px;
                final float bestD = Math.max(scratch.opaqueDepth[bestP], scratch.waterDepth[bestP]);
                final int sIdx = sy * SHADOW_SIZE + sx;
                if (bestD == Float.NEGATIVE_INFINITY) {
                    continue;
                }
                final boolean isWater = scratch.waterDepth[bestP] > scratch.opaqueDepth[bestP];
                final float hitY = isWater ? scratch.waterWorldY[bestP] : scratch.opaqueWorldY[bestP];
                // Recover exact world position along ray: rz = v / s + y (matches pickBlock identically)
                final float rz = vOverS + hitY;
                hits.hitWx[sIdx] = yaw.viewToWorldX(u, rz);
                hits.hitWy[sIdx] = hitY;
                hits.hitWz[sIdx] = yaw.viewToWorldZ(u, rz);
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
        final ObliqueColumnSource view,
        final CardinalYaw yaw,
        final float vScale, final float invVScale,
        final float originU, final float originV,
        final float upp, final float invUpp, final float span,
        final Scratch scratch
    ) {
        final ChunkShell shell = view.getShell(cx, cz);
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

                    // Quick column U culling
                    final float rxA = yaw.worldToRx(wx, wz);
                    final float rxB = yaw.worldToRx(wx + 1f, wz + 1f);
                    final float colMinU = Math.min(rxA, rxB);
                    final float colMaxU = Math.max(rxA, rxB);
                    if (colMaxU <= originU || colMinU >= originU + span) continue;

                    for (int i = start; i < end; i++) {
                        final int nTop = shell.nodeYTop(i);
                        final int nBot = shell.nodeYBottom(i);
                        final byte sId = shell.nodeShapeId(i);
                        final byte flags = shell.nodeFlags(i);
                        final int topArgb = shell.nodeTopArgb(i);
                        final int sideArgb = shell.nodeSideArgb(i);
                        final int bLight = shell.nodeBlockLight(i);

                        // Zero-allocation fast path for common FULL_CUBE (non-waterlogged)
                        if (sId == 0 && (flags & ChunkShell.FLAG_WATERLOGGED) == 0) {
                            rasterizeBox(
                                wx, nBot, wz, wx + 1f, nTop + 1f, wz + 1f,
                                topArgb, sideArgb, flags, bLight, 0,
                                yaw, vScale, invVScale, originU, originV, upp, invUpp, scratch, true
                            );
                        } else {
                            final ShellShape shape = ShellShape.byId(sId & 0xFF);
                            final int meta = shell.nodeMeta(i);
                            final int fluidDepthHint = shape == ShellShape.FLUID_SURFACE
                                ? Math.max(1, ShellShape.fluidDepthBucket(meta) * 2)
                                : 1;
                            final ShellShapeGeometry.ShapeGeometry geom = ShellShapeGeometry.expand(
                                shape, meta, wx, nBot, nTop, wz, topArgb, sideArgb, flags, chunkWater
                            );
                            for (final ShellShapeGeometry.SubBox box : geom.boxes()) {
                                rasterizeBox(
                                    box.x0(), box.y0(), box.z0(),
                                    box.x1(), box.y1(), box.z1(),
                                    box.topArgb(), box.sideArgb(), box.flags(), bLight, fluidDepthHint,
                                    yaw, vScale, invVScale, originU, originV, upp, invUpp, scratch,
                                    shape == ShellShape.FULL_CUBE
                                );
                            }
                            for (final ShellShapeGeometry.Quad quad : geom.quads()) {
                                rasterizeQuad(
                                    quad, bLight, yaw, vScale, invVScale,
                                    originU, originV, upp, invUpp, scratch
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
                final float rxA = yaw.worldToRx(wx, wz);
                final float rxB = yaw.worldToRx(wx + 1f, wz + 1f);
                final float colMinU = Math.min(rxA, rxB);
                final float colMaxU = Math.max(rxA, rxB);
                if (colMaxU <= originU || colMinU >= originU + span) continue;

                final CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                if (!col.valid() || col.voidColumn()) continue;

                if (col.water()) {
                    final int surfY = col.surfaceY();
                    final int floorY = col.floorY();
                    // Water surface box
                    rasterizeBox(
                        wx, floorY + 1f, wz, wx + 1f, surfY + 14f / 16f, wz + 1f,
                        col.topArgb(), col.sideArgb(),
                        (byte) (ChunkShell.FLAG_FLUID | ChunkShell.FLAG_TRANSLUCENT),
                        col.blockLight(), Math.max(1, col.fluidDepth()),
                        yaw, vScale, invVScale, originU, originV, upp, invUpp, scratch, false
                    );
                    // Seafloor skirt box
                    rasterizeBox(
                        wx, floorY - 8f, wz, wx + 1f, floorY + 1f, wz + 1f,
                        col.floorArgb(), CompositeColumnView.darkenSide(col.floorArgb()),
                        (byte) 0, 0, 0,
                        yaw, vScale, invVScale, originU, originV, upp, invUpp, scratch, true
                    );
                } else {
                    final int sy = col.surfaceY();
                    // Skirt depth derived from lower front neighbor so cliffs never show holes
                    final CompositeColumnView.K1Column frontCol = view.sampleK1(wx + frontDx, wz + frontDz);
                    int skirtBottom = sy - 10;
                    if (frontCol.valid() && !frontCol.voidColumn()) {
                        final int fy = frontCol.water() ? frontCol.floorY() : frontCol.surfaceY();
                        skirtBottom = Math.min(sy - 2, Math.max(sy - 32, fy - 1));
                    }
                    rasterizeBox(
                        wx, skirtBottom, wz, wx + 1f, sy + 1f, wz + 1f,
                        col.topArgb(), col.sideArgb(), (byte) 0, col.blockLight(), 0,
                        yaw, vScale, invVScale, originU, originV, upp, invUpp, scratch, true
                    );
                }
            }
        }
    }

    /**
     * Exact axis-aligned projection of one {@link ShellShapeGeometry.SubBox}'s two visible faces
     * (Top {@code +Y} and Front {@code +RZ}) with strict half-open pixel coverage for 0-seam tiling.
     */
    private static void rasterizeBox(
        final float x0, final float y0, final float z0,
        final float x1, final float y1, final float z1,
        final int topArgb, final int sideArgb,
        final byte flags, final int blockLight, final int fluidDepthHint,
        final CardinalYaw yaw,
        final float vScale, final float invVScale,
        final float originU, final float originV,
        final float upp, final float invUpp,
        final Scratch scratch,
        final boolean allowGrassLip
    ) {
        final float rx0, rx1, rz0, rz1;
        switch (yaw) {
            case NORTH:
                rx0 = x0; rx1 = x1; rz0 = z0; rz1 = z1; break;
            case EAST:
                rx0 = -z1; rx1 = -z0; rz0 = x0; rz1 = x1; break;
            case SOUTH:
                rx0 = -x1; rx1 = -x0; rz0 = -z1; rz1 = -z0; break;
            default: // WEST
                rx0 = z0; rx1 = z1; rz0 = -x1; rz1 = -x0; break;
        }

        final int pxStart = Math.max(0, (int) Math.ceil((rx0 - originU) * invUpp - 0.5f));
        final int pxEnd = Math.min(BASE_SIZE - 1, (int) Math.ceil((rx1 - originU) * invUpp - 0.5f) - 1);
        if (pxStart > pxEnd) return;

        // Compute vertical spans first so off-tile blocks exit before hashing/shading work.
        final float topV0 = (rz0 - y1) * vScale;
        final float topV1 = (rz1 - y1) * vScale;
        final int tPy0 = Math.max(0, (int) Math.ceil((topV0 - originV) * invUpp - 0.5f));
        final int tPy1 = Math.min(BASE_SIZE - 1, (int) Math.ceil((topV1 - originV) * invUpp - 0.5f) - 1);

        final float frontV1 = (rz1 - y0) * vScale;
        final int fPy0 = Math.max(0, (int) Math.ceil((topV1 - originV) * invUpp - 0.5f));
        final int fPy1 = Math.min(BASE_SIZE - 1, (int) Math.ceil((frontV1 - originV) * invUpp - 0.5f) - 1);
        if (tPy0 > tPy1 && fPy0 > fPy1) return;

        final boolean isFluid = (flags & ChunkShell.FLAG_FLUID) != 0;
        final boolean isGlass = !isFluid && ((flags & ChunkShell.FLAG_TRANSLUCENT) != 0) && Argb.alpha(topArgb) < 235;
        final boolean isEmissive = (flags & ChunkShell.FLAG_EMISSIVE) != 0;
        final byte bl = (byte) Math.max(isEmissive ? 14 : 0, blockLight);

        // Subtle deterministic per-block variation (keeps flat terrain crisp without noise)
        final int bHash = ((int) Math.floor(x0) * 73428767) ^ ((int) Math.floor(y1) * 912931) ^ ((int) Math.floor(z0) * 19349663);
        final float microVar = 1.0f + (((bHash & 7) - 3.5f) * 0.008f);

        // ---- 1. Top face (+Y at y = y1): v in [(rz0 - y1)*s, (rz1 - y1)*s) ----
        if (tPy0 <= tPy1) {
            final int shadedTop = isFluid ? topArgb : Argb.scale(topArgb, TOP_SHADE * microVar);
            if (isFluid) {
                final byte hintByte = (byte) Math.min(255, fluidDepthHint);
                final float[] wDepth = scratch.waterDepth;
                final int[] wColor = scratch.waterColor;
                final float[] wWorldY = scratch.waterWorldY;
                final byte[] wHint = scratch.waterDepthHint;
                for (int py = tPy0; py <= tPy1; py++) {
                    final float vCenter = originV + (py + 0.5f) * upp;
                    final float d = vCenter * invVScale + 2.0f * y1;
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
                    final float vCenter = originV + (py + 0.5f) * upp;
                    final float d = vCenter * invVScale + 2.0f * y1;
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
                    final float vCenter = originV + (py + 0.5f) * upp;
                    final float d = vCenter * invVScale + 2.0f * y1;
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

        // ---- 2. Front face (+RZ at rz = rz1): v in [(rz1 - y1)*s, (rz1 - y0)*s) ----
        if (fPy0 <= fPy1) {
            if (isFluid) {
                final int shadedSide = Argb.scale(sideArgb, 0.88f);
                final byte hintByte = (byte) Math.min(255, fluidDepthHint);
                final float[] wDepth = scratch.waterDepth;
                final int[] wColor = scratch.waterColor;
                final float[] wWorldY = scratch.waterWorldY;
                final byte[] wHint = scratch.waterDepthHint;
                for (int py = fPy0; py <= fPy1; py++) {
                    final float vCenter = originV + (py + 0.5f) * upp;
                    final float yHit = rz1 - vCenter * invVScale;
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
                    final float vCenter = originV + (py + 0.5f) * upp;
                    final float yHit = rz1 - vCenter * invVScale;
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
                    final float vCenter = originV + (py + 0.5f) * upp;
                    final float yHit = rz1 - vCenter * invVScale;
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
        final ShellShapeGeometry.Quad quad,
        final int blockLight,
        final CardinalYaw yaw,
        final float vScale, final float invVScale,
        final float originU, final float originV,
        final float upp, final float invUpp,
        final Scratch scratch
    ) {
        final float rx0 = yaw.worldToRx(quad.x0(), quad.z0());
        final float rz0 = yaw.worldToRz(quad.x0(), quad.z0());
        final float rx1 = yaw.worldToRx(quad.x1(), quad.z1());
        final float rz1 = yaw.worldToRz(quad.x1(), quad.z1());
        final float y0 = quad.y0();
        final float y1 = quad.y2();
        final float invY = 1.0f / Math.max(1e-4f, y1 - y0);

        final float minRx = Math.min(rx0, rx1);
        final float maxRx = Math.max(rx0, rx1);
        final float dx = rx1 - rx0;
        if (Math.abs(dx) < 1e-4f) return;

        final int pxStart = Math.max(0, (int) Math.ceil((minRx - originU) * invUpp - 0.5f));
        final int pxEnd = Math.min(BASE_SIZE - 1, (int) Math.ceil((maxRx - originU) * invUpp - 0.5f) - 1);
        if (pxStart > pxEnd) return;

        final int shaded = Argb.scale(quad.argb(), QUAD_SHADE);
        final int shadedTip = Argb.scale(quad.argb(), 1.04f);
        final byte bl = (byte) blockLight;
        final byte meta = SurfaceHitBuffer.HIT_VALID;

        for (int px = pxStart; px <= pxEnd; px++) {
            final float uCenter = originU + (px + 0.5f) * upp;
            final float qU = (uCenter - rx0) / dx;
            if (qU < 0.0f || qU > 1.0f) continue;
            final float rz = rz0 + qU * (rz1 - rz0);
            final float vMin = (rz - y1) * vScale;
            final float vMax = (rz - y0) * vScale;
            final int py0 = Math.max(0, (int) Math.ceil((vMin - originV) * invUpp - 0.5f));
            final int py1 = Math.min(BASE_SIZE - 1, (int) Math.ceil((vMax - originV) * invUpp - 0.5f) - 1);
            for (int py = py0; py <= py1; py++) {
                final float vCenter = originV + (py + 0.5f) * upp;
                final float yHit = rz - vCenter * invVScale;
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
        final float originU = key.originU();
        final float originV = key.originV();
        final float upp = span / (float) BASE_SIZE;
        final float invUpp = BASE_SIZE / (float) span;
        final float vScale = projection.verticalScale();
        final float invVScale = projection.invVerticalScale();
        final CardinalYaw yaw = projection.yaw();

        // Determine tight global Y range from view so we don't overscan empty air
        final int minYGlobal = Math.min(CompositeColumnView.DEFAULT_MIN_Y, view.globalMinY());
        final int maxYGlobal = Math.max(view.globalMaxY(), 256);

        final float rzMin = originV * invVScale + minYGlobal - step * 2.0f;
        final float rzMax = (originV + span) * invVScale + maxYGlobal + step * 2.0f;
        final int rzStart = Math.floorDiv((int) Math.floor(rzMin), step) * step;
        final int rzEnd = Math.floorDiv((int) Math.ceil(rzMax), step) * step;

        // Notify coarse region visits (Frame 1 v7 load only, NEVER Frame 2 lazy shell loading!)
        final int[] coarseWb = new int[4];
        projection.viewBoxToWorldBounds(originU, originU + span, rzMin, rzMax, coarseWb);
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
        }
        for (int px = 0; px < BASE_SIZE; px++) {
            if (cancelled.getAsBoolean()) {
                return null;
            }
            final float uCenter = originU + (px + 0.5f) * upp;
            final int fixedCoord = switch (yaw) {
                case NORTH -> (int) Math.floor(uCenter);
                case SOUTH -> (int) Math.floor(-uCenter);
                case EAST -> (int) Math.floor(-uCenter);
                case WEST -> (int) Math.floor(uCenter);
            };
            final boolean uIsX = yaw == CardinalYaw.NORTH || yaw == CardinalYaw.SOUTH;
            final boolean rzNegated = yaw == CardinalYaw.SOUTH || yaw == CardinalYaw.WEST;
            int horizonPy = BASE_SIZE;
            boolean prevValid = false;
            int prevTopY = Integer.MIN_VALUE;

            // Front-to-back sweep: closest columns (largest rz) paint first and raise horizonPy
            for (int rzi = rzEnd; rzi >= rzStart; rzi -= step) {
                if (horizonPy <= 0) {
                    break;
                }
                final float rzCenter = rzi + step * 0.5f;
                final int varyingCoord = (int) Math.floor(rzNegated ? -rzCenter : rzCenter);
                final int wx = uIsX ? fixedCoord : varyingCoord;
                final int wz = uIsX ? varyingCoord : fixedCoord;
                final CompositeColumnView.K1Column col = view.sampleK1(wx, wz);
                if (!col.valid() || col.voidColumn()) {
                    prevValid = false;
                    prevTopY = Integer.MIN_VALUE;
                    continue;
                }

                final int topY = col.surfaceY();
                final float vTop0 = (rzi - (topY + 1.0f)) * vScale;
                final float vTop1 = (rzi + step - (topY + 1.0f)) * vScale;
                final int pyTop = (int) Math.floor((vTop0 - originV) * invUpp);
                final int pyFrontStart = (int) Math.floor((vTop1 - originV) * invUpp);

                if (pyTop >= horizonPy) {
                    // Completely occluded behind closer foreground terrain
                    prevValid = true;
                    prevTopY = topY;
                    continue;
                }

                final int drawStart = Math.max(0, pyTop);
                final int drawEnd;
                if (prevValid) {
                    // Watertight cliff down to the foreground column's horizon (0 void gaps)
                    drawEnd = horizonPy;
                } else {
                    // Clean bounded skirt at unloaded/void border
                    final float vSkirt = (rzi + step - (topY - Math.max(6, step * 2))) * vScale;
                    final int pySkirt = (int) Math.floor((vSkirt - originV) * invUpp);
                    drawEnd = Math.min(horizonPy, Math.max(drawStart + 1, pySkirt));
                }

                if (drawStart < drawEnd) {
                    int topColor = col.topArgb();
                    int sideColor = col.sideArgb();
                    if (col.water()) {
                        final int depth = Math.max(1, col.fluidDepth());
                        final int darkFloor = Argb.scale(col.floorArgb(), (float) ShadingPipeline.seafloorBrightness(depth));
                        final int effA = Math.min(238, Math.max(96, Argb.alpha(topColor)) + Math.min(95, depth * 9));
                        topColor = Argb.blendOver(darkFloor, (effA << 24) | (topColor & 0x00FFFFFF));
                        sideColor = Argb.scale(topColor, 0.88f);
                    } else {
                        // Gentle slope relief shading for crisp distant readability (zero striping)
                        float slopeMul = 1.0f;
                        if (prevValid && prevTopY != Integer.MIN_VALUE) {
                            final int dy = topY - prevTopY;
                            if (dy > 0) {
                                slopeMul = Math.min(1.08f, 1.0f + dy * 0.015f);
                            } else if (dy < 0) {
                                slopeMul = Math.max(0.88f, 1.0f + dy * 0.02f);
                            }
                        }
                        topColor = Argb.scale(topColor, slopeMul);
                        sideColor = Argb.scale(sideColor, FRONT_SHADE_TOP);
                    }

                    final int topEnd = Math.max(drawStart, Math.min(drawEnd, pyFrontStart));
                    // Always give at least 1 pixel of top surface if this row newly breaks the horizon
                    // on non-vertical terrain so thin 0.75-px top faces never turn into pure cliff stripes
                    final int effTopEnd = (topEnd == drawStart && (!prevValid || topY <= prevTopY))
                        ? Math.min(drawEnd, drawStart + 1)
                        : topEnd;

                    final int topOpaque = topColor | 0xFF000000;
                    final int sideOpaque = sideColor | 0xFF000000;
                    for (int py = drawStart; py < effTopEnd; py++) {
                        out[py * BASE_SIZE + px] = topOpaque;
                    }
                    for (int py = effTopEnd; py < drawEnd; py++) {
                        out[py * BASE_SIZE + px] = sideOpaque;
                    }
                    if (hits != null && (px & 1) == 0) {
                        final int sx = px >>> 1;
                        final byte baseFlags = (byte) (SurfaceHitBuffer.HIT_VALID
                            | (col.water() ? SurfaceHitBuffer.HIT_WATER : 0));
                        final byte bl = (byte) (col.blockLight() & 0xF);
                        final float topHitY = col.water() ? (topY + 14.0f / 16.0f) : (topY + 1.0f);
                        final int firstEvenPy = (drawStart & 1) == 0 ? drawStart : drawStart + 1;
                        for (int py = firstEvenPy; py < drawEnd; py += 2) {
                            final int sIdx = (py >>> 1) * SHADOW_SIZE + sx;
                            final float vCenter = originV + (py + 0.5f) * upp;
                            final float hitY = py < effTopEnd
                                ? topHitY
                                : Math.min(topHitY, rzCenter - vCenter * invVScale);
                            final float hitRz = vCenter * invVScale + hitY;
                            hits.hitWx[sIdx] = yaw.viewToWorldX(uCenter, hitRz);
                            hits.hitWy[sIdx] = hitY;
                            hits.hitWz[sIdx] = yaw.viewToWorldZ(uCenter, hitRz);
                            hits.blockLight[sIdx] = bl;
                            hits.surfaceFlags[sIdx] = py < effTopEnd
                                ? baseFlags
                                : (byte) (baseFlags | SurfaceHitBuffer.HIT_FRONT_FACE);
                        }
                    }
                }

                if (drawStart < horizonPy) {
                    horizonPy = drawStart;
                }
                prevValid = true;
                prevTopY = topY;
            }
        }
        return new BaseTileResult(key, out, hits, 0);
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

    private static boolean horizontalIntersectsU(
        final float minWx, final float maxWx,
        final float minWz, final float maxWz,
        final CardinalYaw yaw,
        final float uMin, final float uMax
    ) {
        final float rxA = yaw.worldToRx(minWx, minWz);
        final float rxB = yaw.worldToRx(maxWx, maxWz);
        return Math.max(rxA, rxB) > uMin && Math.min(rxA, rxB) < uMax;
    }

    private static boolean boxIntersectsTile(
        final float minWx, final float minY, final float minWz,
        final float maxWx, final float maxY, final float maxWz,
        final CardinalYaw yaw, final float vScale,
        final float uMin, final float uMax,
        final float vMin, final float vMax
    ) {
        final float rxA = yaw.worldToRx(minWx, minWz);
        final float rxB = yaw.worldToRx(maxWx, maxWz);
        if (Math.max(rxA, rxB) <= uMin || Math.min(rxA, rxB) >= uMax) {
            return false;
        }
        final float rzA = yaw.worldToRz(minWx, minWz);
        final float rzB = yaw.worldToRz(maxWx, maxWz);
        final float bRzMin = Math.min(rzA, rzB);
        final float bRzMax = Math.max(rzA, rzB);
        final float projVMin = (bRzMin - maxY) * vScale;
        final float projVMax = (bRzMax - minY) * vScale;
        return projVMax > vMin && projVMin < vMax;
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

    /**
     * Fills enclosed transparent cavities (cave mouths / deep cliff overhangs where rays entered
     * past the shell's depth/layer cap) with a 4-ring inward darkening gradient derived from the
     * surrounding terrain tone. Open map-edge void is never enclosed from above and below/sides,
     * so it remains untouched and receives {@link #VOID_BG_ARGB}.
     */
    private static void fillEnclosedCaveHoles(final int[] opaqueColor) {
        boolean hasHole = false;
        for (int i = 0; i < BASE_PIXELS; i++) {
            if (opaqueColor[i] == Argb.TRANSPARENT) {
                hasHole = true;
                break;
            }
        }
        if (!hasHole) {
            return;
        }
        final boolean[] isCavity = new boolean[BASE_PIXELS];
        int cavityCount = 0;
        for (int py = 1; py < BASE_SIZE - 1; py++) {
            final int row = py * BASE_SIZE;
            for (int px = 1; px < BASE_SIZE - 1; px++) {
                final int idx = row + px;
                if (opaqueColor[idx] != Argb.TRANSPARENT) {
                    continue;
                }
                if (isEnclosedCavityPixel(opaqueColor, px, py)) {
                    isCavity[idx] = true;
                    cavityCount++;
                }
            }
        }
        if (cavityCount == 0) {
            return;
        }

        final int[] passBuf = new int[BASE_PIXELS];
        for (int pass = 0; pass < CAVE_RING_SHADE.length && cavityCount > 0; pass++) {
            final float shade = CAVE_RING_SHADE[pass];
            int filledThisPass = 0;
            for (int py = 1; py < BASE_SIZE - 1; py++) {
                final int row = py * BASE_SIZE;
                for (int px = 1; px < BASE_SIZE - 1; px++) {
                    final int idx = row + px;
                    if (!isCavity[idx] || opaqueColor[idx] != Argb.TRANSPARENT) {
                        continue;
                    }
                    int sumR = 0, sumG = 0, sumB = 0, count = 0;
                    final int up = opaqueColor[idx - BASE_SIZE];
                    if (up != Argb.TRANSPARENT) { sumR += Argb.red(up); sumG += Argb.green(up); sumB += Argb.blue(up); count++; }
                    final int dn = opaqueColor[idx + BASE_SIZE];
                    if (dn != Argb.TRANSPARENT) { sumR += Argb.red(dn); sumG += Argb.green(dn); sumB += Argb.blue(dn); count++; }
                    final int lf = opaqueColor[idx - 1];
                    if (lf != Argb.TRANSPARENT) { sumR += Argb.red(lf); sumG += Argb.green(lf); sumB += Argb.blue(lf); count++; }
                    final int rt = opaqueColor[idx + 1];
                    if (rt != Argb.TRANSPARENT) { sumR += Argb.red(rt); sumG += Argb.green(rt); sumB += Argb.blue(rt); count++; }
                    if (count > 0) {
                        final int avg = 0xFF000000 | ((sumR / count) << 16) | ((sumG / count) << 8) | (sumB / count);
                        passBuf[idx] = lerpRgb(CAVE_DEEP_ARGB, Argb.scale(avg, shade), 0.78f);
                        filledThisPass++;
                    }
                }
            }
            if (filledThisPass == 0) {
                break;
            }
            for (int i = 0; i < BASE_PIXELS; i++) {
                if (passBuf[i] != 0) {
                    opaqueColor[i] = passBuf[i];
                    passBuf[i] = 0;
                    cavityCount--;
                }
            }
        }
        if (cavityCount > 0) {
            for (int i = 0; i < BASE_PIXELS; i++) {
                if (isCavity[i] && opaqueColor[i] == Argb.TRANSPARENT) {
                    opaqueColor[i] = CAVE_DEEP_ARGB;
                }
            }
        }
    }

    private static boolean isEnclosedCavityPixel(final int[] opaqueColor, final int px, final int py) {
        boolean hasAbove = false;
        final int maxUp = Math.min(py, CAVE_ENCLOSURE_PROBE);
        for (int d = 1; d <= maxUp; d++) {
            if (opaqueColor[(py - d) * BASE_SIZE + px] != Argb.TRANSPARENT) {
                hasAbove = true;
                break;
            }
        }
        if (!hasAbove) {
            return false;
        }
        final int maxDown = Math.min(BASE_SIZE - 1 - py, CAVE_ENCLOSURE_PROBE);
        for (int d = 1; d <= maxDown; d++) {
            if (opaqueColor[(py + d) * BASE_SIZE + px] != Argb.TRANSPARENT) {
                return true;
            }
        }
        boolean hasLeft = false;
        final int row = py * BASE_SIZE;
        final int maxLeft = Math.min(px, CAVE_ENCLOSURE_PROBE);
        for (int d = 1; d <= maxLeft; d++) {
            if (opaqueColor[row + (px - d)] != Argb.TRANSPARENT) {
                hasLeft = true;
                break;
            }
        }
        if (!hasLeft) {
            return false;
        }
        final int maxRight = Math.min(BASE_SIZE - 1 - px, CAVE_ENCLOSURE_PROBE);
        for (int d = 1; d <= maxRight; d++) {
            if (opaqueColor[row + (px + d)] != Argb.TRANSPARENT) {
                return true;
            }
        }
        return false;
    }
}
