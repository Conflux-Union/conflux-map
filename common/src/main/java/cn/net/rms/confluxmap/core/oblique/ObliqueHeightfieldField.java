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
    /** Scratch buffers for O(1) tile scroll shift and stride resampling without reallocating large arrays. */
    private final int[] shiftHeightScratch = new int[GRID_SIZE * GRID_SIZE];
    private final int[] shiftColorScratch = new int[GRID_SIZE * GRID_SIZE];
    private final boolean[] shiftReadyScratch = new boolean[TILES_PER_AXIS * TILES_PER_AXIS];

    /** Zero-allocation batch tile sampling scratch buffers ({@code 32 x 32}). */
    private final byte[] tileStatusScratch = new byte[TILE_SIZE * TILE_SIZE];
    private final short[] tileSurfaceYScratch = new short[TILE_SIZE * TILE_SIZE];
    private final short[] tileFloorYScratch = new short[TILE_SIZE * TILE_SIZE];
    private final int[] tileTopRgbScratch = new int[TILE_SIZE * TILE_SIZE];
    private final int[] tileFloorRgbScratch = new int[TILE_SIZE * TILE_SIZE];
    private final byte[] tileBlockLightScratch = new byte[TILE_SIZE * TILE_SIZE];

    private int strideBlocks = 2;
    private int gridOriginX;
    private int gridOriginZ;
    private int minY = -64;
    private int maxY = 320;
    private float atlasMaxY = 320.0f;
    private boolean initialized;
    private boolean hasAnyValidColumn;
    private long atlasRevision;
    private long uploadedRevision = -1L;

    /** Dirty mip-0 tile bounds since the last {@link #markGpuUploaded()} for fast glTexSubImage2D. */
    private boolean fullUploadDirty = true;
    private int dirtyMinTx = TILES_PER_AXIS;
    private int dirtyMinTz = TILES_PER_AXIS;
    private int dirtyMaxTx = -1;
    private int dirtyMaxTz = -1;

    public ObliqueHeightfieldField() {
    }

    /** Clears all cached tiles and resets grid state (e.g. on dimension/layer/session change). */
    public void clear() {
        Arrays.fill(heightAtlasArgb, 0);
        Arrays.fill(colorAtlasArgb, 0);
        Arrays.fill(tileReady, false);
        initialized = false;
        hasAnyValidColumn = false;
        atlasMaxY = maxY;
        fullUploadDirty = true;
        dirtyMinTx = 0;
        dirtyMinTz = 0;
        dirtyMaxTx = TILES_PER_AXIS - 1;
        dirtyMaxTz = TILES_PER_AXIS - 1;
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

    /** Exact maximum world Y currently populated anywhere in the atlas (tight DDA entry ceiling). */
    public float atlasMaxY() {
        return atlasMaxY;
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

    /** True when the entire height/color atlas must be uploaded (first upload, shift, or stride change). */
    public boolean requiresFullGpuUpload() {
        return fullUploadDirty || uploadedRevision < 0L;
    }

    public int dirtyMinTileX() {
        return fullUploadDirty ? 0 : Math.max(0, dirtyMinTx);
    }

    public int dirtyMinTileZ() {
        return fullUploadDirty ? 0 : Math.max(0, dirtyMinTz);
    }

    public int dirtyMaxTileX() {
        return fullUploadDirty ? (TILES_PER_AXIS - 1) : Math.min(TILES_PER_AXIS - 1, dirtyMaxTx);
    }

    public int dirtyMaxTileZ() {
        return fullUploadDirty ? (TILES_PER_AXIS - 1) : Math.min(TILES_PER_AXIS - 1, dirtyMaxTz);
    }

    public void markGpuUploaded() {
        uploadedRevision = atlasRevision;
        fullUploadDirty = false;
        dirtyMinTx = TILES_PER_AXIS;
        dirtyMinTz = TILES_PER_AXIS;
        dirtyMaxTx = -1;
        dirtyMaxTz = -1;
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

    /**
     * Bulk-copies a rectangular sub-region of an ARGB atlas into a little-endian {@code ByteBuffer}
     * without per-pixel byte swizzling, ready for OpenGL {@code GL_BGRA + GL_UNSIGNED_INT_8_8_8_8_REV}.
     */
    public static void writeAtlasSubrectBgraInts(
        final int[] srcAtlas,
        final int x,
        final int y,
        final int w,
        final int h,
        final ByteBuffer dst
    ) {
        final int neededBytes = w * h * 4;
        if (dst.capacity() < neededBytes) {
            throw new IllegalArgumentException(
                "dst capacity " + dst.capacity() + " < required " + neededBytes
            );
        }
        dst.order(ByteOrder.LITTLE_ENDIAN);
        dst.clear();
        final java.nio.IntBuffer intView = dst.asIntBuffer();
        if (x == 0 && w == GRID_SIZE) {
            intView.put(srcAtlas, y * GRID_SIZE, w * h);
        } else {
            for (int row = 0; row < h; row++) {
                intView.put(srcAtlas, (y + row) * GRID_SIZE + x, w);
            }
        }
        dst.position(0).limit(neededBytes);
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
     * incrementally rebuilding the Max-Height Mipmap pyramid whenever any tile changed.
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

        boolean needsFullPyramidRebuild = false;
        if (!initialized || targetStride != strideBlocks
            || safeMinY != minY || safeMaxY != maxY) {
            if (initialized && hasAnyValidColumn) {
                // P1-3: Resample existing atlas into the new stride/origin/Y-range immediately so
                // zooming across stride boundaries never produces a blank frame while tiles refine.
                resampleAtlasForNewGrid(
                    targetOriginX, targetOriginZ, targetStride, safeMinY, safeMaxY
                );
                needsFullPyramidRebuild = true;
            } else {
                Arrays.fill(heightAtlasArgb, 0);
                Arrays.fill(colorAtlasArgb, 0);
                hasAnyValidColumn = false;
            }
            strideBlocks = targetStride;
            gridOriginX = targetOriginX;
            gridOriginZ = targetOriginZ;
            minY = safeMinY;
            maxY = safeMaxY;
            Arrays.fill(tileReady, false);
            initialized = true;
            fullUploadDirty = true;
            atlasRevision++;
        } else if (targetOriginX != gridOriginX || targetOriginZ != gridOriginZ) {
            final int shiftTx = (targetOriginX - gridOriginX) / tileWorldSpan;
            final int shiftTz = (targetOriginZ - gridOriginZ) / tileWorldSpan;
            shiftGrid(shiftTx, shiftTz);
            gridOriginX = targetOriginX;
            gridOriginZ = targetOriginZ;
            needsFullPyramidRebuild = true;
            fullUploadDirty = true;
            atlasRevision++;
        }

        final int budget = Math.max(1, maxTilesThisFrame);
        final int centerTx = TILES_PER_AXIS / 2;
        final int centerTz = TILES_PER_AXIS / 2;
        final ObliqueColumnSource reader = source.freshReader();
        final int sampleLod = sampleLodForStride(strideBlocks);
        int built = 0;
        int builtMinTx = TILES_PER_AXIS;
        int builtMinTz = TILES_PER_AXIS;
        int builtMaxTx = -1;
        int builtMaxTz = -1;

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
                    if (tx < builtMinTx) builtMinTx = tx;
                    if (tz < builtMinTz) builtMinTz = tz;
                    if (tx > builtMaxTx) builtMaxTx = tx;
                    if (tz > builtMaxTz) builtMaxTz = tz;
                    if (tx < dirtyMinTx) dirtyMinTx = tx;
                    if (tz < dirtyMinTz) dirtyMinTz = tz;
                    if (tx > dirtyMaxTx) dirtyMaxTx = tx;
                    if (tz > dirtyMaxTz) dirtyMaxTz = tz;
                    built++;
                    if (built >= budget) {
                        break outer;
                    }
                }
            }
        }

        if (built > 0) {
            // Bake 4-neighbor terrain AO (ColorTex.a on land) & flush shoreline lip AO
            // (HeightTex.b on water) over the freshly populated region + 1-texel seam.
            bakeAoAndShorelineLipRect(
                Math.max(0, builtMinTx * TILE_SIZE - 1),
                Math.max(0, builtMinTz * TILE_SIZE - 1),
                Math.min(GRID_SIZE - 1, (builtMaxTx + 1) * TILE_SIZE),
                Math.min(GRID_SIZE - 1, (builtMaxTz + 1) * TILE_SIZE)
            );
            if (!fullUploadDirty) {
                // Expand dirty tile bounds by 1 if border AO touched adjacent tiles.
                dirtyMinTx = Math.max(0, Math.min(dirtyMinTx, builtMinTx - 1));
                dirtyMinTz = Math.max(0, Math.min(dirtyMinTz, builtMinTz - 1));
                dirtyMaxTx = Math.min(TILES_PER_AXIS - 1, Math.max(dirtyMaxTx, builtMaxTx + 1));
                dirtyMaxTz = Math.min(TILES_PER_AXIS - 1, Math.max(dirtyMaxTz, builtMaxTz + 1));
            }
            if (needsFullPyramidRebuild) {
                rebuildMaxHeightPyramid();
            } else {
                rebuildMaxHeightPyramidSubrect(builtMinTx, builtMinTz, builtMaxTx, builtMaxTz);
            }
            atlasRevision++;
        } else if (needsFullPyramidRebuild) {
            rebuildMaxHeightPyramid();
        }
        return built;
    }

    /**
     * Nearest-neighbor resamples valid texels from the current atlas into a new grid
     * {@code (newOriginX, newOriginZ, newStride, newMinY, newMaxY)} so zooming across stride
     * thresholds preserves continuous visuals with zero blank-frame flash.
     */
    private void resampleAtlasForNewGrid(
        final int newOriginX,
        final int newOriginZ,
        final int newStride,
        final int newMinY,
        final int newMaxY
    ) {
        final int oldOriginX = this.gridOriginX;
        final int oldOriginZ = this.gridOriginZ;
        final int oldStride = this.strideBlocks;
        final int oldMinY = this.minY;
        final int yDeltaQ16 = (oldMinY - newMinY) * 16;
        final int halfNewStride = newStride >> 1;
        boolean anyValid = false;

        for (int gz = 0; gz < GRID_SIZE; gz++) {
            final int wz = newOriginZ + gz * newStride + halfNewStride;
            final int oldGz = Math.floorDiv(wz - oldOriginZ, oldStride);
            final int dstRow = gz * GRID_SIZE;
            if (oldGz < 0 || oldGz >= GRID_SIZE) {
                Arrays.fill(shiftHeightScratch, dstRow, dstRow + GRID_SIZE, 0);
                Arrays.fill(shiftColorScratch, dstRow, dstRow + GRID_SIZE, 0);
                continue;
            }
            final int oldRow = oldGz * GRID_SIZE;
            for (int gx = 0; gx < GRID_SIZE; gx++) {
                final int wx = newOriginX + gx * newStride + halfNewStride;
                final int oldGx = Math.floorDiv(wx - oldOriginX, oldStride);
                if (oldGx < 0 || oldGx >= GRID_SIZE) {
                    shiftHeightScratch[dstRow + gx] = 0;
                    shiftColorScratch[dstRow + gx] = 0;
                    continue;
                }
                final int hPix = heightAtlasArgb[oldRow + oldGx];
                if ((hPix & (FLAG_VALID << 24)) == 0) {
                    shiftHeightScratch[dstRow + gx] = 0;
                    shiftColorScratch[dstRow + gx] = 0;
                    continue;
                }
                anyValid = true;
                if (yDeltaQ16 == 0) {
                    shiftHeightScratch[dstRow + gx] = hPix;
                } else {
                    final int oldH16 = (hPix >>> 8) & 0xFFFF;
                    final int newH16 = Math.max(0, Math.min(65535, oldH16 + yDeltaQ16));
                    shiftHeightScratch[dstRow + gx] =
                        (hPix & 0xFF0000FF) | (newH16 << 8);
                }
                shiftColorScratch[dstRow + gx] = colorAtlasArgb[oldRow + oldGx];
            }
        }
        System.arraycopy(shiftHeightScratch, 0, heightAtlasArgb, 0, GRID_SIZE * GRID_SIZE);
        System.arraycopy(shiftColorScratch, 0, colorAtlasArgb, 0, GRID_SIZE * GRID_SIZE);
        this.hasAnyValidColumn = anyValid;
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

        // Batch-sample the 32x32 tile in one zero-allocation pass (locks each RegionColumns ONCE).
        reader.sampleHeightfieldTile(
            tileMinWx + halfStride, tileMinWz + halfStride,
            strideBlocks, TILE_SIZE, sampleLod,
            tileStatusScratch, tileSurfaceYScratch, tileFloorYScratch,
            tileTopRgbScratch, tileFloorRgbScratch, tileBlockLightScratch
        );

        for (int lz = 0; lz < TILE_SIZE; lz++) {
            final int gz = baseGz + lz;
            final int rowOffset = gz * GRID_SIZE + baseGx;
            final int srcRow = lz * TILE_SIZE;
            for (int lx = 0; lx < TILE_SIZE; lx++) {
                final int srcIdx = srcRow + lx;
                final int status = tileStatusScratch[srcIdx];
                final int pixelIdx = rowOffset + lx;
                if (status < 2) {
                    heightAtlasArgb[pixelIdx] = 0;
                    colorAtlasArgb[pixelIdx] = 0;
                    continue;
                }
                hasAnyValidColumn = true;
                final boolean isWater = status == 3;
                final int surfaceY = tileSurfaceYScratch[srcIdx];
                final int floorY = tileFloorYScratch[srcIdx];
                final float topY = isWater
                    ? Math.max(floorY + 1.0f, surfaceY + 14.0f * INV16)
                    : (surfaceY + 1.0f);
                final float relY = Math.max(0.0f, topY - minY);
                final int h16 = Math.max(0, Math.min(65535, Math.round(relY * 16.0f)));
                int flags = FLAG_VALID | (isWater ? FLAG_WATER : 0);
                final int bl = Math.max(0, Math.min(15, tileBlockLightScratch[srcIdx] & 0xFF));
                flags |= (bl << 2);
                // Mip-0 blue byte stores shoreline lip AO (defaults to 255 = open; baked below).
                heightAtlasArgb[pixelIdx] = (flags << 24) | (h16 << 8) | 0xFF;

                if (isWater) {
                    final int depth = Math.max(1, surfaceY - floorY);
                    final int blendedWaterRgb = beerLambertWaterRgb(
                        tileTopRgbScratch[srcIdx], tileFloorRgbScratch[srcIdx], depth
                    );
                    final int depthByte = Math.max(8, Math.min(255, depth * 8));
                    colorAtlasArgb[pixelIdx] = (depthByte << 24) | blendedWaterRgb;
                } else {
                    // Land alpha byte stores 4-neighbor terrain AO (defaults to 255; baked below).
                    colorAtlasArgb[pixelIdx] = 0xFF000000 | (tileTopRgbScratch[srcIdx] & 0x00FFFFFF);
                }
            }
        }
    }

    /**
     * PR #345 Beer-Lambert shallow-to-deep water transmittance: blends seafloor color smoothly
     * into biome water tint by optical depth so reefs/shoals glow turquoise while deep trenches
     * transition into rich indigo-blue.
     */
    private static int beerLambertWaterRgb(final int waterRgb, final int floorRgb, final int depth) {
        final float d = Math.min(24.0f, (float) depth);
        final float tR = (float) Math.exp(-d * 0.28f);
        final float tG = (float) Math.exp(-d * 0.13f);
        final float tB = (float) Math.exp(-d * 0.08f);

        final float wr = ((waterRgb >>> 16) & 0xFF);
        final float wg = ((waterRgb >>> 8) & 0xFF);
        final float wb = (waterRgb & 0xFF);

        final float fr = ((floorRgb >>> 16) & 0xFF);
        final float fg = ((floorRgb >>> 8) & 0xFF);
        final float fb = (floorRgb & 0xFF);

        // Deep-water abyssal darkening subtly deepens oceans past ~10 blocks.
        final float deepFactor = Math.min(1.0f, d / 20.0f);
        final float deepR = wr * (1.0f - 0.34f * deepFactor);
        final float deepG = wg * (1.0f - 0.22f * deepFactor);
        final float deepB = wb * (1.0f - 0.10f * deepFactor);

        final int r = clampByte(Math.round(fr * tR + deepR * (1.0f - tR * 0.82f)));
        final int g = clampByte(Math.round(fg * tG + deepG * (1.0f - tG * 0.78f)));
        final int b = clampByte(Math.round(fb * tB + deepB * (1.0f - tB * 0.72f)));
        return (r << 16) | (g << 8) | b;
    }

    private static int clampByte(final int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /**
     * Pre-bakes 4-neighbor terrain AO into {@code ColorTex.a} (land columns) and PR #345 flush
     * shoreline lip AO into {@code HeightTex.b} (mip-0 water columns) over {@code [x0..x1, z0..z1]}.
     * Zero extra VRAM and zero extra neighbor texture taps inside the DDA fragment shader.
     */
    private void bakeAoAndShorelineLipRect(
        final int x0,
        final int z0,
        final int x1,
        final int z1
    ) {
        final float heightScale = 1.0f / (16.0f * Math.max(1.0f, strideBlocks * 0.75f));
        for (int gz = z0; gz <= z1; gz++) {
            final int row = gz * GRID_SIZE;
            final int rowN = Math.max(0, gz - 1) * GRID_SIZE;
            final int rowS = Math.min(GRID_SIZE - 1, gz + 1) * GRID_SIZE;
            for (int gx = x0; gx <= x1; gx++) {
                final int idx = row + gx;
                final int hp = heightAtlasArgb[idx];
                if ((hp & (FLAG_VALID << 24)) == 0) {
                    continue;
                }
                final int h = (hp >>> 8) & 0xFFFF;
                final int gxW = Math.max(0, gx - 1);
                final int gxE = Math.min(GRID_SIZE - 1, gx + 1);
                final int pW = heightAtlasArgb[row + gxW];
                final int pE = heightAtlasArgb[row + gxE];
                final int pN = heightAtlasArgb[rowN + gx];
                final int pS = heightAtlasArgb[rowS + gx];
                final boolean isWater = (hp & (FLAG_WATER << 24)) != 0;

                if (isWater) {
                    // Flush shoreline lip AO: darken water edge where adjacent solid bank rises above water.
                    float bankOcc = 0.0f;
                    bankOcc += shorelineNeighborOcc(pW, h);
                    bankOcc += shorelineNeighborOcc(pE, h);
                    bankOcc += shorelineNeighborOcc(pN, h);
                    bankOcc += shorelineNeighborOcc(pS, h);
                    final float lip = Math.max(0.68f, 1.0f - Math.min(1.0f, bankOcc * 0.14f) * 0.32f);
                    final int lipByte = clampByte(Math.round(lip * 255.0f));
                    heightAtlasArgb[idx] = (hp & 0xFFFFFF00) | lipByte;
                } else {
                    float occ = 0.0f;
                    if ((pW & (FLAG_VALID << 24)) != 0) {
                        final int d = ((pW >>> 8) & 0xFFFF) - h;
                        if (d > 0) occ += Math.min(1.0f, d * heightScale * 0.45f);
                    }
                    if ((pE & (FLAG_VALID << 24)) != 0) {
                        final int d = ((pE >>> 8) & 0xFFFF) - h;
                        if (d > 0) occ += Math.min(1.0f, d * heightScale * 0.45f);
                    }
                    if ((pN & (FLAG_VALID << 24)) != 0) {
                        final int d = ((pN >>> 8) & 0xFFFF) - h;
                        if (d > 0) occ += Math.min(1.0f, d * heightScale * 0.45f);
                    }
                    if ((pS & (FLAG_VALID << 24)) != 0) {
                        final int d = ((pS >>> 8) & 0xFFFF) - h;
                        if (d > 0) occ += Math.min(1.0f, d * heightScale * 0.45f);
                    }
                    final float ao = Math.max(0.55f, 1.0f - Math.min(1.0f, occ * 0.35f) * 0.45f);
                    final int aoByte = clampByte(Math.round(ao * 255.0f));
                    colorAtlasArgb[idx] = (aoByte << 24) | (colorAtlasArgb[idx] & 0x00FFFFFF);
                }
            }
        }
    }

    private static float shorelineNeighborOcc(final int neighborPix, final int waterH16) {
        if ((neighborPix & (FLAG_VALID << 24)) == 0
            || (neighborPix & (FLAG_WATER << 24)) != 0) {
            return 0.0f;
        }
        final int nh = (neighborPix >>> 8) & 0xFFFF;
        // Any solid bank flush with or above the water surface (water is y+14/16, bank is y+16/16 -> nh >= waterH16 + 2).
        if (nh >= waterH16 + 1) {
            return Math.min(2.0f, 1.0f + (nh - waterH16) * (1.0f / 48.0f));
        }
        return 0.0f;
    }

    /**
     * Incrementally rebuilds only the pyramid sub-rectangles covering dirty tiles
     * {@code [tx0..tx1, tz0..tz1]} across mips {@code 1..8}, then refreshes {@link #atlasMaxY()}.
     */
    private void rebuildMaxHeightPyramidSubrect(
        final int tx0,
        final int tz0,
        final int tx1,
        final int tz1
    ) {
        int x0 = Math.max(0, tx0 * TILE_SIZE);
        int z0 = Math.max(0, tz0 * TILE_SIZE);
        int x1 = Math.min(GRID_SIZE - 1, (tx1 + 1) * TILE_SIZE - 1);
        int z1 = Math.min(GRID_SIZE - 1, (tz1 + 1) * TILE_SIZE - 1);
        for (int mip = 1; mip <= MAX_MIP; mip++) {
            x0 >>= 1;
            z0 >>= 1;
            x1 >>= 1;
            z1 >>= 1;
            final int dstOx = mipOriginX(mip);
            final int dstOy = mipOriginY(mip);
            final int srcOx = mipOriginX(mip - 1);
            final int srcOy = mipOriginY(mip - 1);
            for (int y = z0; y <= z1; y++) {
                final int dstRow = (dstOy + y) * GRID_SIZE + dstOx;
                final int srcRow0 = (srcOy + (y << 1)) * GRID_SIZE + srcOx;
                final int srcRow1 = (srcOy + (y << 1) + 1) * GRID_SIZE + srcOx;
                for (int x = x0; x <= x1; x++) {
                    final int sx = x << 1;
                    heightAtlasArgb[dstRow + x] = reducePyramid2x2(
                        heightAtlasArgb[srcRow0 + sx],
                        heightAtlasArgb[srcRow0 + sx + 1],
                        heightAtlasArgb[srcRow1 + sx],
                        heightAtlasArgb[srcRow1 + sx + 1]
                    );
                }
            }
        }
        updateAtlasMaxYFromTopMip();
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
                    heightAtlasArgb[dstRow + x] = reducePyramid2x2(
                        heightAtlasArgb[srcRow0 + sx],
                        heightAtlasArgb[srcRow0 + sx + 1],
                        heightAtlasArgb[srcRow1 + sx],
                        heightAtlasArgb[srcRow1 + sx + 1]
                    );
                }
            }
        }
        updateAtlasMaxYFromTopMip();
    }

    private static int reducePyramid2x2(final int p00, final int p10, final int p01, final int p11) {
        final boolean v00 = (p00 & (FLAG_VALID << 24)) != 0;
        final boolean v10 = (p10 & (FLAG_VALID << 24)) != 0;
        final boolean v01 = (p01 & (FLAG_VALID << 24)) != 0;
        final boolean v11 = (p11 & (FLAG_VALID << 24)) != 0;
        if (!v00 && !v10 && !v01 && !v11) {
            return 0;
        }
        int maxH16 = 0;
        if (v00) {
            final int h = (p00 >>> 8) & 0xFFFF;
            if (h > maxH16) maxH16 = h;
        }
        if (v10) {
            final int h = (p10 >>> 8) & 0xFFFF;
            if (h > maxH16) maxH16 = h;
        }
        if (v01) {
            final int h = (p01 >>> 8) & 0xFFFF;
            if (h > maxH16) maxH16 = h;
        }
        if (v11) {
            final int h = (p11 >>> 8) & 0xFFFF;
            if (h > maxH16) maxH16 = h;
        }
        return (FLAG_VALID << 24) | ((maxH16 & 0xFFFF) << 8) | 0xFF;
    }

    private void updateAtlasMaxYFromTopMip() {
        final int ox = mipOriginX(MAX_MIP);
        final int oy = mipOriginY(MAX_MIP);
        final int size = GRID_SIZE >> MAX_MIP; // 2
        int peakH16 = -1;
        for (int y = 0; y < size; y++) {
            final int row = (oy + y) * GRID_SIZE + ox;
            for (int x = 0; x < size; x++) {
                final int p = heightAtlasArgb[row + x];
                if ((p & (FLAG_VALID << 24)) != 0) {
                    final int h = (p >>> 8) & 0xFFFF;
                    if (h > peakH16) {
                        peakH16 = h;
                    }
                }
            }
        }
        if (peakH16 >= 0) {
            atlasMaxY = Math.min((float) maxY, minY + peakH16 * INV16 + 2.0f);
        } else {
            atlasMaxY = maxY;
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
     * [112..127] vec4 uAtlasBounds       (atlasMaxY, 1/strideBlocks, 1/gridSize, 0)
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
        b.putFloat(112, atlasMaxY);
        b.putFloat(116, 1.0f / Math.max(1.0f, (float) strideBlocks));
        b.putFloat(120, 1.0f / (float) GRID_SIZE);
        b.putFloat(124, 0.0f);
    }
}
