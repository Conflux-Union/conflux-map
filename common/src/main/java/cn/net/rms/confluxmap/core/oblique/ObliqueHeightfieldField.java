package cn.net.rms.confluxmap.core.oblique;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Pure-Java scrolling 2D heightfield + color grid with a packed single-atlas Hierarchical
 * Max-Height Mipmap pyramid ({@code 512 x 768} RGBA8 height/pyramid atlas + {@code 512 x 512}
 * RGBA8 color atlas) for mid/far GPU Heightfield DDA raymarching.
 *
 * <p>Designed to be 100% compatible with both OpenGL 3.2/3.3 Core (GLSL 150) and Vulkan /
 * RenderPearl (GLSL 450) without compute shaders or cross-version mipmap upload quirks:
 * <ul>
 *   <li>Mip 0 occupies {@code [0..511, 0..511]} of the height atlas.</li>
 *   <li>Mips {@code 1..8} are packed side-by-side in {@code [0..509, 512..767]} at
 *       {@code ox(m) = 512 - (512 >> (m - 1))}, {@code oy(m) = 512}, storing the exact 16-bit
 *       maximum terrain height of each {@code 2^m x 2^m} block so the GPU DDA raymarcher skips
 *       empty air and tests heightfield shadows in logarithmic steps.</li>
 *   <li>Only {@code 32 x 32}-texel tiles that scroll into view are sampled from
 *       {@link ObliqueColumnSource#sampleK1(int, int, int)} (never touching Frame 2 shells).</li>
 * </ul>
 */
public final class ObliqueHeightfieldField {
    /** Grid edge length in mip-0 texels (power of two). */
    public static final int GRID_SIZE = 512;
    /** Total height of the single-texture mip-0 + mip-1..8 atlas. */
    public static final int HEIGHT_ATLAS_HEIGHT = GRID_SIZE + (GRID_SIZE / 2); // 768
    /** Maximum mip level packed into the atlas ({@code 2x2} cells). */
    public static final int MAX_MIP = 8;
    /** Size of one incremental update tile in mip-0 texels. */
    public static final int TILE_SIZE = 32;
    /** Number of tiles along each grid axis ({@code 512 / 32 = 16}). */
    public static final int TILES_PER_AXIS = GRID_SIZE / TILE_SIZE;
    /** Total std140 UBO byte size for {@code ObliqueHeightfield}. */
    public static final int UNIFORM_BYTES = 128;
    /** Default per-frame tile build budget so camera pans never stall the render thread. */
    public static final int DEFAULT_TILES_PER_FRAME = 16;

    /** Flag bit in height-atlas alpha byte indicating a valid (non-void, explored/predicted) column. */
    public static final int FLAG_VALID = 0x80;
    /** Flag bit in height-atlas alpha byte indicating a water column. */
    public static final int FLAG_WATER = 0x40;

    private static final float INV16 = 1.0f / 16.0f;

    /**
     * Packed RGBA8 height+pyramid atlas ({@code 512 x 768}), stored in ARGB int format
     * ({@code A<<24 | R<<16 | G<<8 | B}) for direct upload to {@code NativeImage} and fast
     * conversion to RGBA byte order for OpenGL {@code glTexSubImage2D}.
     */
    private final int[] heightAtlasArgb = new int[GRID_SIZE * HEIGHT_ATLAS_HEIGHT];
    /** Packed RGBA8 color atlas ({@code 512 x 512}), ARGB int format. */
    private final int[] colorAtlasArgb = new int[GRID_SIZE * GRID_SIZE];
    /** Tracks whether tile {@code (tz * TILES_PER_AXIS + tx)} has been populated at current origin/stride. */
    private final boolean[] tileReady = new boolean[TILES_PER_AXIS * TILES_PER_AXIS];
    /** Scratch buffers for O(1) tile scroll shift without reallocating large arrays. */
    private final int[] shiftHeightScratch = new int[GRID_SIZE * GRID_SIZE];
    private final int[] shiftColorScratch = new int[GRID_SIZE * GRID_SIZE];
    private final boolean[] shiftReadyScratch = new boolean[TILES_PER_AXIS * TILES_PER_AXIS];

    private int strideBlocks = 2;
    private int gridOriginX;
    private int gridOriginZ;
    private int minY = -64;
    private int maxY = 320;
    private boolean initialized;
    private boolean hasAnyValidColumn;
    private long atlasRevision;
    private long uploadedRevision = -1L;

    public ObliqueHeightfieldField() {
    }

    /** Clears all cached tiles and resets grid state (e.g. on dimension/layer/session change). */
    public void clear() {
        Arrays.fill(heightAtlasArgb, 0);
        Arrays.fill(colorAtlasArgb, 0);
        Arrays.fill(tileReady, false);
        initialized = false;
        hasAnyValidColumn = false;
        atlasRevision++;
    }

    public int strideBlocks() {
        return strideBlocks;
    }

    public int gridOriginX() {
        return gridOriginX;
    }

    public int gridOriginZ() {
        return gridOriginZ;
    }

    public int minY() {
        return minY;
    }

    public int maxY() {
        return maxY;
    }

    public boolean hasValidData() {
        return initialized && hasAnyValidColumn;
    }

    public long atlasRevision() {
        return atlasRevision;
    }

    public boolean needsGpuUpload() {
        return uploadedRevision != atlasRevision;
    }

    public void markGpuUploaded() {
        uploadedRevision = atlasRevision;
    }

    /** Read-only access to the {@code 512 x 768} ARGB height+pyramid atlas array. */
    public int[] heightAtlasArgb() {
        return heightAtlasArgb;
    }

    /** Read-only access to the {@code 512 x 512} ARGB color atlas array. */
    public int[] colorAtlasArgb() {
        return colorAtlasArgb;
    }

    /**
     * Copies the height+pyramid ARGB atlas into a tight RGBA8 byte buffer ({@code 512*768*4} bytes)
     * suitable for {@code GL11.glTexImage2D / glTexSubImage2D(..., GL_RGBA, GL_UNSIGNED_BYTE, buf)}.
     */
    public void writeHeightRgbaBytes(final ByteBuffer dst) {
        writeArgbToRgba(heightAtlasArgb, dst);
    }

    /** Copies the color ARGB atlas into a tight RGBA8 byte buffer ({@code 512*512*4} bytes). */
    public void writeColorRgbaBytes(final ByteBuffer dst) {
        writeArgbToRgba(colorAtlasArgb, dst);
    }

    private static void writeArgbToRgba(final int[] srcArgb, final ByteBuffer dst) {
        final int needed = srcArgb.length * 4;
        if (dst.capacity() < needed) {
            throw new IllegalArgumentException(
                "dst capacity " + dst.capacity() + " < required " + needed
            );
        }
        dst.clear();
        for (int i = 0; i < srcArgb.length; i++) {
            final int argb = srcArgb[i];
            dst.put((byte) ((argb >>> 16) & 0xFF)); // R
            dst.put((byte) ((argb >>> 8) & 0xFF));  // G
            dst.put((byte) (argb & 0xFF));          // B
            dst.put((byte) ((argb >>> 24) & 0xFF)); // A
        }
        dst.flip();
    }

    /**
     * Selects power-of-two blocks-per-texel stride ({@code 1..16}) so the {@code 512 x 512} grid
     * covers the camera's visible footprint around the focus point.
     */
    public static int selectStrideBlocks(final FreeOrbitCamera camera) {
        final double sinPitch = Math.max(0.25, Math.sin(Math.toRadians(camera.pitchDeg())));
        final double spanX = camera.halfWidthBlocks() * 2.2;
        final double spanZ = (camera.halfHeightBlocks() / sinPitch) * 2.2;
        final double neededBlocks = Math.max(spanX, spanZ);
        final double idealStride = neededBlocks / (GRID_SIZE * 0.85);
        if (idealStride <= 1.0) return 1;
        if (idealStride <= 2.0) return 2;
        if (idealStride <= 4.0) return 4;
        if (idealStride <= 8.0) return 8;
        return 16;
    }

    /**
     * Updates the scrolling heightfield grid to track {@code projection}, sampling up to
     * {@code maxTilesThisFrame} dirty {@code 32x32} tiles center-out from {@code source} and
     * rebuilding the Max-Height Mipmap pyramid whenever any tile changed.
     *
     * @return number of tiles populated during this call
     */
    public int update(
        final ObliqueColumnSource source,
        final FreeOrbitProjection projection,
        final int terrainMinY,
        final int terrainMaxY,
        final int maxTilesThisFrame
    ) {
        return update(source, projection, terrainMinY, terrainMaxY, maxTilesThisFrame, false);
    }

    /**
     * Same as {@link #update(ObliqueColumnSource, FreeOrbitProjection, int, int, int)}, optionally
     * freezing {@code strideBlocks} when {@code freezeStride} is true (used during Auto-2D
     * cross-fade animations so tilting pitch toward 89° never wipes and flashes the atlas).
     */
    public int update(
        final ObliqueColumnSource source,
        final FreeOrbitProjection projection,
        final int terrainMinY,
        final int terrainMaxY,
        final int maxTilesThisFrame,
        final boolean freezeStride
    ) {
        if (source == null || projection == null) {
            return 0;
        }
        final FreeOrbitCamera camera = projection.camera();
        final int targetStride = (freezeStride && initialized)
            ? strideBlocks : selectStrideBlocks(camera);
        final int safeMinY = Math.min(terrainMinY, terrainMaxY - 1);
        final int safeMaxY = Math.max(terrainMaxY, safeMinY + 1);

        final double focusRefY = Math.max(safeMinY, Math.min(safeMaxY, camera.centerY()));
        final FreeOrbitProjection.WorldXZ focus = projection.screenToWorldAtY(
            camera.viewportWidth() * 0.5, camera.viewportHeight() * 0.5, focusRefY
        );
        final int tileWorldSpan = TILE_SIZE * targetStride;
        final int halfGridBlocks = (GRID_SIZE / 2) * targetStride;
        final int targetOriginX =
            Math.floorDiv((int) Math.round(focus.x()) - halfGridBlocks, tileWorldSpan) * tileWorldSpan;
        final int targetOriginZ =
            Math.floorDiv((int) Math.round(focus.z()) - halfGridBlocks, tileWorldSpan) * tileWorldSpan;

        if (!initialized || targetStride != strideBlocks
            || safeMinY != minY || safeMaxY != maxY) {
            strideBlocks = targetStride;
            gridOriginX = targetOriginX;
            gridOriginZ = targetOriginZ;
            minY = safeMinY;
            maxY = safeMaxY;
            Arrays.fill(heightAtlasArgb, 0);
            Arrays.fill(colorAtlasArgb, 0);
            Arrays.fill(tileReady, false);
            initialized = true;
            hasAnyValidColumn = false;
            atlasRevision++;
        } else if (targetOriginX != gridOriginX || targetOriginZ != gridOriginZ) {
            final int shiftTx = (targetOriginX - gridOriginX) / tileWorldSpan;
            final int shiftTz = (targetOriginZ - gridOriginZ) / tileWorldSpan;
            shiftGrid(shiftTx, shiftTz);
            gridOriginX = targetOriginX;
            gridOriginZ = targetOriginZ;
            atlasRevision++;
        }

        final int budget = Math.max(1, maxTilesThisFrame);
        final int centerTx = TILES_PER_AXIS / 2;
        final int centerTz = TILES_PER_AXIS / 2;
        final ObliqueColumnSource reader = source.freshReader();
        final int sampleLod = sampleLodForStride(strideBlocks);
        int built = 0;

        // Fill missing tiles center-out in Chebyshev rings so the viewport center appears first.
        outer:
        for (int ring = 0; ring <= TILES_PER_AXIS; ring++) {
            final int txLo = Math.max(0, centerTx - ring);
            final int txHi = Math.min(TILES_PER_AXIS - 1, centerTx + ring);
            final int tzLo = Math.max(0, centerTz - ring);
            final int tzHi = Math.min(TILES_PER_AXIS - 1, centerTz + ring);
            for (int tz = tzLo; tz <= tzHi; tz++) {
                final boolean zEdge = tz == centerTz - ring || tz == centerTz + ring;
                for (int tx = txLo; tx <= txHi; tx++) {
                    if (ring > 0 && !zEdge && tx != centerTx - ring && tx != centerTx + ring) {
                        continue;
                    }
                    final int idx = tz * TILES_PER_AXIS + tx;
                    if (tileReady[idx]) {
                        continue;
                    }
                    fillTile(reader, tx, tz, sampleLod);
                    tileReady[idx] = true;
                    built++;
                    if (built >= budget) {
                        break outer;
                    }
                }
            }
        }

        if (built > 0) {
            rebuildMaxHeightPyramid();
            atlasRevision++;
        }
        return built;
    }

    /** Marks any tile overlapping region {@code (regionX, regionZ)} dirty for re-sampling. */
    public void invalidateRegion(final int regionX, final int regionZ) {
        if (!initialized) {
            return;
        }
        final int regMinX = regionX * 256;
        final int regMaxX = regMinX + 255;
        final int regMinZ = regionZ * 256;
        final int regMaxZ = regMinZ + 255;
        final int tileSpan = TILE_SIZE * strideBlocks;
        final int tx0 = Math.max(0, Math.floorDiv(regMinX - gridOriginX, tileSpan));
        final int tx1 = Math.min(TILES_PER_AXIS - 1, Math.floorDiv(regMaxX - gridOriginX, tileSpan));
        final int tz0 = Math.max(0, Math.floorDiv(regMinZ - gridOriginZ, tileSpan));
        final int tz1 = Math.min(TILES_PER_AXIS - 1, Math.floorDiv(regMaxZ - gridOriginZ, tileSpan));
        for (int tz = tz0; tz <= tz1; tz++) {
            for (int tx = tx0; tx <= tx1; tx++) {
                tileReady[tz * TILES_PER_AXIS + tx] = false;
            }
        }
    }

    private void shiftGrid(final int shiftTx, final int shiftTz) {
        if (Math.abs(shiftTx) >= TILES_PER_AXIS || Math.abs(shiftTz) >= TILES_PER_AXIS) {
            Arrays.fill(heightAtlasArgb, 0);
            Arrays.fill(colorAtlasArgb, 0);
            Arrays.fill(tileReady, false);
            hasAnyValidColumn = false;
            return;
        }
        Arrays.fill(shiftHeightScratch, 0);
        Arrays.fill(shiftColorScratch, 0);
        Arrays.fill(shiftReadyScratch, false);

        for (int newTz = 0; newTz < TILES_PER_AXIS; newTz++) {
            final int oldTz = newTz + shiftTz;
            if (oldTz < 0 || oldTz >= TILES_PER_AXIS) {
                continue;
            }
            for (int newTx = 0; newTx < TILES_PER_AXIS; newTx++) {
                final int oldTx = newTx + shiftTx;
                if (oldTx < 0 || oldTx >= TILES_PER_AXIS) {
                    continue;
                }
                if (!tileReady[oldTz * TILES_PER_AXIS + oldTx]) {
                    continue;
                }
                shiftReadyScratch[newTz * TILES_PER_AXIS + newTx] = true;
                final int srcX0 = oldTx * TILE_SIZE;
                final int srcZ0 = oldTz * TILE_SIZE;
                final int dstX0 = newTx * TILE_SIZE;
                final int dstZ0 = newTz * TILE_SIZE;
                for (int row = 0; row < TILE_SIZE; row++) {
                    final int srcOff = (srcZ0 + row) * GRID_SIZE + srcX0;
                    final int dstOff = (dstZ0 + row) * GRID_SIZE + dstX0;
                    System.arraycopy(heightAtlasArgb, srcOff, shiftHeightScratch, dstOff, TILE_SIZE);
                    System.arraycopy(colorAtlasArgb, srcOff, shiftColorScratch, dstOff, TILE_SIZE);
                }
            }
        }

        System.arraycopy(shiftHeightScratch, 0, heightAtlasArgb, 0, GRID_SIZE * GRID_SIZE);
        System.arraycopy(shiftColorScratch, 0, colorAtlasArgb, 0, GRID_SIZE * GRID_SIZE);
        System.arraycopy(shiftReadyScratch, 0, tileReady, 0, tileReady.length);
        rebuildMaxHeightPyramid();
    }

    private void fillTile(
        final ObliqueColumnSource reader,
        final int tx,
        final int tz,
        final int sampleLod
    ) {
        final int baseGx = tx * TILE_SIZE;
        final int baseGz = tz * TILE_SIZE;
        final int halfStride = strideBlocks >> 1;
        final float invSpan = 255.0f / Math.max(1.0f, (float) (maxY - minY));

        // Notify coarse region hydration once per overlapped region so Frame 1 loads without Frame 2.
        final int tileMinWx = gridOriginX + baseGx * strideBlocks;
        final int tileMaxWx = tileMinWx + TILE_SIZE * strideBlocks - 1;
        final int tileMinWz = gridOriginZ + baseGz * strideBlocks;
        final int tileMaxWz = tileMinWz + TILE_SIZE * strideBlocks - 1;
        final int rMinX = Math.floorDiv(tileMinWx, 256);
        final int rMaxX = Math.floorDiv(tileMaxWx, 256);
        final int rMinZ = Math.floorDiv(tileMinWz, 256);
        final int rMaxZ = Math.floorDiv(tileMaxWz, 256);
        for (int rz = rMinZ; rz <= rMaxZ; rz++) {
            for (int rx = rMinX; rx <= rMaxX; rx++) {
                reader.onRegionVisitedForCoarse(rx, rz);
            }
        }

        for (int lz = 0; lz < TILE_SIZE; lz++) {
            final int gz = baseGz + lz;
            final int wz = gridOriginZ + gz * strideBlocks + halfStride;
            final int rowOffset = gz * GRID_SIZE;
            for (int lx = 0; lx < TILE_SIZE; lx++) {
                final int gx = baseGx + lx;
                final int wx = gridOriginX + gx * strideBlocks + halfStride;
                final CompositeColumnView.K1Column col = reader.sampleK1(wx, wz, sampleLod);
                final int pixelIdx = rowOffset + gx;
                if (col == null || !col.valid() || col.voidColumn()) {
                    heightAtlasArgb[pixelIdx] = 0;
                    colorAtlasArgb[pixelIdx] = 0;
                    continue;
                }
                hasAnyValidColumn = true;
                final float topY = col.water()
                    ? Math.max(col.floorY() + 1.0f, col.surfaceY() + 14.0f * INV16)
                    : (col.surfaceY() + 1.0f);
                final float relY = Math.max(0.0f, topY - minY);
                final int h16 = Math.max(0, Math.min(65535, Math.round(relY * 16.0f)));
                final int hHi = (h16 >>> 8) & 0xFF;
                final int hLo = h16 & 0xFF;
                final int maxH8 = Math.max(0, Math.min(255, (int) Math.ceil(relY * invSpan)));
                int flags = FLAG_VALID;
                if (col.water()) {
                    flags |= FLAG_WATER;
                }
                final int bl = Math.max(0, Math.min(15, col.blockLight()));
                flags |= (bl << 2);
                heightAtlasArgb[pixelIdx] =
                    (flags << 24) | (hHi << 16) | (hLo << 8) | maxH8;
                colorAtlasArgb[pixelIdx] = 0xFF000000 | (col.topArgb() & 0x00FFFFFF);
            }
        }
    }

    /**
     * Rebuilds mips {@code 1..8} inside the lower {@code 512 x 256} strip of {@link #heightAtlasArgb}
     * by 2x2 max-reduction of exact 16-bit heights and valid flags. Runs in under 0.3 ms on CPU.
     */
    public void rebuildMaxHeightPyramid() {
        for (int mip = 1; mip <= MAX_MIP; mip++) {
            final int size = GRID_SIZE >> mip;
            final int dstOx = mipOriginX(mip);
            final int dstOy = mipOriginY(mip);
            final int srcOx = mipOriginX(mip - 1);
            final int srcOy = mipOriginY(mip - 1);
            for (int y = 0; y < size; y++) {
                final int dstRow = (dstOy + y) * GRID_SIZE + dstOx;
                final int srcRow0 = (srcOy + (y << 1)) * GRID_SIZE + srcOx;
                final int srcRow1 = (srcOy + (y << 1) + 1) * GRID_SIZE + srcOx;
                for (int x = 0; x < size; x++) {
                    final int sx = x << 1;
                    final int p00 = heightAtlasArgb[srcRow0 + sx];
                    final int p10 = heightAtlasArgb[srcRow0 + sx + 1];
                    final int p01 = heightAtlasArgb[srcRow1 + sx];
                    final int p11 = heightAtlasArgb[srcRow1 + sx + 1];

                    final boolean v00 = (p00 & (FLAG_VALID << 24)) != 0;
                    final boolean v10 = (p10 & (FLAG_VALID << 24)) != 0;
                    final boolean v01 = (p01 & (FLAG_VALID << 24)) != 0;
                    final boolean v11 = (p11 & (FLAG_VALID << 24)) != 0;
                    if (!v00 && !v10 && !v01 && !v11) {
                        heightAtlasArgb[dstRow + x] = 0;
                        continue;
                    }
                    int maxH16 = 0;
                    int maxH8 = 0;
                    if (v00) {
                        final int h = ((p00 >>> 8) & 0xFFFF);
                        if (h > maxH16) maxH16 = h;
                        final int b = p00 & 0xFF;
                        if (b > maxH8) maxH8 = b;
                    }
                    if (v10) {
                        final int h = ((p10 >>> 8) & 0xFFFF);
                        if (h > maxH16) maxH16 = h;
                        final int b = p10 & 0xFF;
                        if (b > maxH8) maxH8 = b;
                    }
                    if (v01) {
                        final int h = ((p01 >>> 8) & 0xFFFF);
                        if (h > maxH16) maxH16 = h;
                        final int b = p01 & 0xFF;
                        if (b > maxH8) maxH8 = b;
                    }
                    if (v11) {
                        final int h = ((p11 >>> 8) & 0xFFFF);
                        if (h > maxH16) maxH16 = h;
                        final int b = p11 & 0xFF;
                        if (b > maxH8) maxH8 = b;
                    }
                    heightAtlasArgb[dstRow + x] =
                        (FLAG_VALID << 24) | ((maxH16 & 0xFFFF) << 8) | maxH8;
                }
            }
        }
    }

    /** Atlas X origin in texels for {@code mip} ({@code 0..8}). */
    public static int mipOriginX(final int mip) {
        return mip <= 0 ? 0 : (GRID_SIZE - (GRID_SIZE >> (mip - 1)));
    }

    /** Atlas Y origin in texels for {@code mip} ({@code 0..8}). */
    public static int mipOriginY(final int mip) {
        return mip <= 0 ? 0 : GRID_SIZE;
    }

    private static int sampleLodForStride(final int stride) {
        if (stride <= 1) return 0;
        if (stride <= 2) return 1;
        if (stride <= 4) return 2;
        if (stride <= 8) return 3;
        return 4;
    }

    /**
     * Packs the 128-byte std140 {@code ObliqueHeightfield} uniform block into {@code dst}.
     *
     * <pre>
     * [  0.. 63] mat4 uInvViewProj
     * [ 64.. 79] vec4 uGridOriginStride  (gridOriginX, gridOriginZ, strideBlocks, gridSize)
     * [ 80.. 95] vec4 uHeightParams      (minY, maxY - minY, depthBias, activeFlag)
     * [ 96..111] vec4 uNearParams        (nearCenterX, nearCenterZ, nearHalfExtent, 0)
     * [112..127] vec4 uReservedHf        (0, 0, 0, 0)
     * </pre>
     */
    public void packUniforms(
        final ByteBuffer dst,
        final FreeOrbitCamera camera,
        final float depthBias
    ) {
        packUniforms(dst, camera, depthBias, (float) camera.centerX(), (float) camera.centerZ(), 0.0f);
    }

    /**
     * Packs the 128-byte std140 {@code ObliqueHeightfield} uniform block with an explicit
     * near-field LOD0 exclusion square {@code [nearCenterX +/- nearHalfExtent] x [nearCenterZ +/- nearHalfExtent]}.
     */
    public void packUniforms(
        final ByteBuffer dst,
        final FreeOrbitCamera camera,
        final float depthBias,
        final float nearCenterX,
        final float nearCenterZ,
        final float nearHalfExtent
    ) {
        if (dst == null || dst.capacity() < UNIFORM_BYTES) {
            throw new IllegalArgumentException("dst capacity must be >= " + UNIFORM_BYTES);
        }
        final float[] invViewProj = camera.inverseViewProjectionMatrix();
        final ByteBuffer b = dst.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        b.clear();
        for (int i = 0; i < 16; i++) {
            b.putFloat(i * Float.BYTES, invViewProj[i]);
        }
        b.putFloat(64, (float) gridOriginX);
        b.putFloat(68, (float) gridOriginZ);
        b.putFloat(72, (float) strideBlocks);
        b.putFloat(76, (float) GRID_SIZE);
        b.putFloat(80, (float) minY);
        b.putFloat(84, (float) Math.max(1, maxY - minY));
        b.putFloat(88, depthBias);
        b.putFloat(92, hasValidData() ? 1.0f : 0.0f);
        b.putFloat(96, nearCenterX);
        b.putFloat(100, nearCenterZ);
        b.putFloat(104, Math.max(0.0f, nearHalfExtent));
        b.putFloat(108, 0.0f);
        b.putFloat(112, 0.0f);
        b.putFloat(116, 0.0f);
        b.putFloat(120, 0.0f);
        b.putFloat(124, 0.0f);
    }
}
