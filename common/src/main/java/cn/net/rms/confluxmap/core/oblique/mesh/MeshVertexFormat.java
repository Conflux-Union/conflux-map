package cn.net.rms.confluxmap.core.oblique.mesh;

/**
 * Compact, GPU-ready interleaved vertex and index layout for Full Mode 3D chunk meshes.
 *
 * <p>The layout is intentionally fixed and branch-free so Step 3 GL33 and RenderPearl backends
 * can upload {@link ChunkMeshData#vertexBuffer()} / {@link ChunkMeshData#indexBuffer()} directly
 * with zero per-vertex reformatting:
 *
 * <pre>
 * Vertex (24 bytes, little-endian, tightly interleaved):
 *   offset  0..11 : position (3 x float32), relative to the mesh origin
 *   offset 12..15 : packed attributes (int32), see bit layout below
 *   offset 16..19 : color (int32, packed ARGB 0xAARRGGBB — tint*shade when textured, full color*shade when untextured)
 *   offset 20..23 : texSlot (uint32: low 16 bits = base sprite slot, high 16 bits = optional overlay sprite slot; 0 = untextured)
 *
 * Index (4 bytes, little-endian):
 *   uint32 vertex index
 * </pre>
 *
 * <p>Packed attribute bit layout (low 25 bits used, upper 7 bits zero):
 * <pre>
 *   bits  0..3  : face direction / normal slot (0..5 axis aligned, 6..9 diagonal quads)
 *   bit      4  : double-sided primitive (emitted twice with opposite winding)
 *   bit      5  : cutout (alpha-tested) material
 *   bit      6  : translucent (rendered in translucent water pass)
 *   bit      7  : fluid (water / fluid surface)
 *   bit      8  : emissive
 *   bits  9..10 : per-vertex ambient occlusion level (0 = most occluded, 3 = open)
 *   bits 11..14 : block light (0..15) for nighttime warm glow
 *   bit     15  : cutout quad local U corner (0 or 1)
 *   bit     16  : cutout quad local V corner (0 or 1, 0 = bottom, 1 = top)
 *   bits 17..21 : quantized water depth (0..31 blocks) for fluid Beer-Lambert absorption
 *   bits 22..24 : material class (0 = default, 1 = foliage, 2 = water, 3 = snow/ice)
 * </pre>
 *
 * <p>Face shading is deterministic and baked into the vertex color: {@code +Y} 1.00, {@code -Y}
 * 0.72, {@code +/-Z} 0.94, {@code +/-X} 0.88, diagonal cutout quads 0.96. Softening directional
 * shading keeps cliffs natural when combined with physical hemisphere + sun lighting.
 */
public final class MeshVertexFormat {
    public static final int VERTEX_BYTES = 24;
    public static final int VERTEX_FLOATS = 3;
    public static final int VERTEX_INTS = 6; // 3 float bit-patterns + attributes + color + texSlot

    public static final int OFFSET_POSITION = 0;
    public static final int OFFSET_ATTRIBUTES = 12;
    public static final int OFFSET_COLOR = 16;
    public static final int OFFSET_TEX_SLOT = 20;

    public static final int INDEX_BYTES = 4;
    public static final int SHORT_INDEX_BYTES = 2;

    // ---- Face direction / normal slots -------------------------------------------------
    public static final int FACE_POS_X = 0;
    public static final int FACE_NEG_X = 1;
    public static final int FACE_POS_Y = 2;
    public static final int FACE_NEG_Y = 3;
    public static final int FACE_POS_Z = 4;
    public static final int FACE_NEG_Z = 5;
    /** Diagonal cutout quad normal {@code (-1, 0, +1) / sqrt(2)}. */
    public static final int FACE_DIAG_NEG_X_POS_Z = 6;
    /** Diagonal cutout quad normal {@code (+1, 0, +1) / sqrt(2)}. */
    public static final int FACE_DIAG_POS_X_POS_Z = 7;
    /** Diagonal cutout quad normal {@code (+1, 0, -1) / sqrt(2)}. */
    public static final int FACE_DIAG_POS_X_NEG_Z = 8;
    /** Diagonal cutout quad normal {@code (-1, 0, -1) / sqrt(2)}. */
    public static final int FACE_DIAG_NEG_X_NEG_Z = 9;
    public static final int FACE_DIR_COUNT = 10;
    public static final int FACE_DIR_MASK = 0xF;

    // ---- Packed attribute flags (bits 4..8) --------------------------------------------
    public static final int ATTR_DOUBLE_SIDED = 1 << 4;
    public static final int ATTR_CUTOUT = 1 << 5;
    public static final int ATTR_TRANSLUCENT = 1 << 6;
    public static final int ATTR_FLUID = 1 << 7;
    public static final int ATTR_EMISSIVE = 1 << 8;
    public static final int ATTR_FLAG_MASK = ATTR_DOUBLE_SIDED | ATTR_CUTOUT
        | ATTR_TRANSLUCENT | ATTR_FLUID | ATTR_EMISSIVE;

    public static final int AO_SHIFT = 9;
    public static final int AO_MASK = 0x3;
    public static final int BLOCK_LIGHT_SHIFT = 11;
    public static final int BLOCK_LIGHT_MASK = 0xF;
    public static final int QUAD_U_SHIFT = 15;
    public static final int QUAD_V_SHIFT = 16;
    public static final int QUAD_U_BIT = 1 << QUAD_U_SHIFT;
    public static final int QUAD_V_BIT = 1 << QUAD_V_SHIFT;
    public static final int WATER_DEPTH_SHIFT = 17;
    public static final int WATER_DEPTH_MASK = 0x1F;
    public static final int MAT_CLASS_SHIFT = 22;
    public static final int MAT_CLASS_MASK = 0x7;
    public static final int MAT_DEFAULT = 0;
    public static final int MAT_FOLIAGE = 1;
    public static final int MAT_WATER = 2;
    public static final int MAT_SNOW_ICE = 3;
    public static final int RESERVED_MASK = ~0x1FFFFFF;

    // ---- Deterministic face shading (softened for PBR hemisphere + sun lighting) -------
    public static final float SHADE_TOP = 1.00f;
    public static final float SHADE_BOTTOM = 0.72f;
    public static final float SHADE_Z = 0.94f;
    public static final float SHADE_X = 0.88f;
    public static final float SHADE_QUAD = 0.96f;

    private static final float INV_SQRT2 = 0.70710678f;

    private static final float[][] NORMALS = {
        { 1.0f, 0.0f, 0.0f},                          // +X
        {-1.0f, 0.0f, 0.0f},                          // -X
        { 0.0f, 1.0f, 0.0f},                          // +Y
        { 0.0f,-1.0f, 0.0f},                          // -Y
        { 0.0f, 0.0f, 1.0f},                          // +Z
        { 0.0f, 0.0f,-1.0f},                          // -Z
        {-INV_SQRT2, 0.0f, INV_SQRT2},                // diag (-X,+Z)
        { INV_SQRT2, 0.0f, INV_SQRT2},                // diag (+X,+Z)
        { INV_SQRT2, 0.0f,-INV_SQRT2},                // diag (+X,-Z)
        {-INV_SQRT2, 0.0f,-INV_SQRT2}                 // diag (-X,-Z)
    };

    private static final float[] SHADES = {
        SHADE_X, SHADE_X, SHADE_TOP, SHADE_BOTTOM, SHADE_Z, SHADE_Z,
        SHADE_QUAD, SHADE_QUAD, SHADE_QUAD, SHADE_QUAD
    };

    private static final int[] OPPOSITE = {
        FACE_NEG_X, FACE_POS_X, FACE_NEG_Y, FACE_POS_Y, FACE_NEG_Z, FACE_POS_Z,
        FACE_DIAG_POS_X_NEG_Z, FACE_DIAG_NEG_X_NEG_Z,
        FACE_DIAG_NEG_X_POS_Z, FACE_DIAG_POS_X_POS_Z
    };

    private MeshVertexFormat() {
    }

    /** Packs the attribute word from its core fields. Out-of-range values are clamped defensively. */
    public static int packAttributes(
        final int faceDir,
        final int ao,
        final int blockLight,
        final int attrFlags
    ) {
        return packAttributes(faceDir, ao, blockLight, attrFlags, 0, MAT_DEFAULT);
    }

    /** Packs the attribute word including quantized water depth (0..31) and material class (0..7). */
    public static int packAttributes(
        final int faceDir,
        final int ao,
        final int blockLight,
        final int attrFlags,
        final int waterDepth,
        final int matClass
    ) {
        if (faceDir < 0 || faceDir >= FACE_DIR_COUNT) {
            throw new IllegalArgumentException("Invalid faceDir: " + faceDir);
        }
        final int safeAo = Math.max(0, Math.min(3, ao));
        final int safeLight = Math.max(0, Math.min(15, blockLight));
        final int safeDepth = Math.max(0, Math.min(WATER_DEPTH_MASK, waterDepth));
        final int safeMat = Math.max(0, Math.min(MAT_CLASS_MASK, matClass));
        return (faceDir & FACE_DIR_MASK)
            | (attrFlags & ATTR_FLAG_MASK)
            | (safeAo << AO_SHIFT)
            | (safeLight << BLOCK_LIGHT_SHIFT)
            | (safeDepth << WATER_DEPTH_SHIFT)
            | (safeMat << MAT_CLASS_SHIFT);
    }

    /** Packs the attribute word including 1-bit local {@code (quadU, quadV)} cutout corner coordinates. */
    public static int packQuadAttributes(
        final int faceDir,
        final int ao,
        final int blockLight,
        final int attrFlags,
        final int quadU,
        final int quadV
    ) {
        return packQuadAttributes(faceDir, ao, blockLight, attrFlags, quadU, quadV, MAT_DEFAULT);
    }

    /** Packs cutout quad attributes including material class (e.g. {@link #MAT_FOLIAGE}). */
    public static int packQuadAttributes(
        final int faceDir,
        final int ao,
        final int blockLight,
        final int attrFlags,
        final int quadU,
        final int quadV,
        final int matClass
    ) {
        return packAttributes(faceDir, ao, blockLight, attrFlags, 0, matClass)
            | ((quadU & 1) << QUAD_U_SHIFT)
            | ((quadV & 1) << QUAD_V_SHIFT);
    }

    public static int quadU(final int packedAttributes) {
        return (packedAttributes >>> QUAD_U_SHIFT) & 1;
    }

    public static int quadV(final int packedAttributes) {
        return (packedAttributes >>> QUAD_V_SHIFT) & 1;
    }

    public static int waterDepth(final int packedAttributes) {
        return (packedAttributes >>> WATER_DEPTH_SHIFT) & WATER_DEPTH_MASK;
    }

    public static int matClass(final int packedAttributes) {
        return (packedAttributes >>> MAT_CLASS_SHIFT) & MAT_CLASS_MASK;
    }

    public static int faceDir(final int packedAttributes) {
        return packedAttributes & FACE_DIR_MASK;
    }

    public static int ao(final int packedAttributes) {
        return (packedAttributes >>> AO_SHIFT) & AO_MASK;
    }

    public static int blockLight(final int packedAttributes) {
        return (packedAttributes >>> BLOCK_LIGHT_SHIFT) & BLOCK_LIGHT_MASK;
    }

    public static boolean isDoubleSided(final int packedAttributes) {
        return (packedAttributes & ATTR_DOUBLE_SIDED) != 0;
    }

    public static boolean isCutout(final int packedAttributes) {
        return (packedAttributes & ATTR_CUTOUT) != 0;
    }

    public static boolean isTranslucent(final int packedAttributes) {
        return (packedAttributes & ATTR_TRANSLUCENT) != 0;
    }

    public static boolean isFluid(final int packedAttributes) {
        return (packedAttributes & ATTR_FLUID) != 0;
    }

    public static boolean isEmissive(final int packedAttributes) {
        return (packedAttributes & ATTR_EMISSIVE) != 0;
    }

    public static float normalX(final int faceDir) {
        return NORMALS[checkFaceDir(faceDir)][0];
    }

    public static float normalY(final int faceDir) {
        return NORMALS[checkFaceDir(faceDir)][1];
    }

    public static float normalZ(final int faceDir) {
        return NORMALS[checkFaceDir(faceDir)][2];
    }

    public static float faceShade(final int faceDir) {
        return SHADES[checkFaceDir(faceDir)];
    }

    public static int oppositeFaceDir(final int faceDir) {
        return OPPOSITE[checkFaceDir(faceDir)];
    }

    /**
     * Picks the packed normal slot nearest to {@code (nx, ny, nz)}. Returns {@code -1} for a
     * degenerate or non-finite normal.
     */
    public static int faceDirForNormal(final float nx, final float ny, final float nz) {
        if (!Float.isFinite(nx) || !Float.isFinite(ny) || !Float.isFinite(nz)) {
            return -1;
        }
        final float lenSq = nx * nx + ny * ny + nz * nz;
        if (lenSq < 1e-12f) {
            return -1;
        }
        int best = -1;
        float bestDot = -2.0f;
        for (int d = 0; d < NORMALS.length; d++) {
            final float[] n = NORMALS[d];
            final float dot = nx * n[0] + ny * n[1] + nz * n[2];
            if (dot > bestDot) {
                bestDot = dot;
                best = d;
            }
        }
        return best;
    }

    /** Scales the RGB channels of an ARGB color by {@code shade}, preserving alpha. */
    public static int shadeArgb(final int argb, final float shade) {
        if (shade == 1.0f) {
            return argb;
        }
        final int a = argb & 0xFF000000;
        final int r = scaleChannel((argb >>> 16) & 0xFF, shade);
        final int g = scaleChannel((argb >>> 8) & 0xFF, shade);
        final int b = scaleChannel(argb & 0xFF, shade);
        return a | (r << 16) | (g << 8) | b;
    }

    /** Scales an ARGB color by the deterministic shade for {@code faceDir}. */
    public static int shadeArgbForFace(final int argb, final int faceDir) {
        return shadeArgb(argb, faceShade(faceDir));
    }

    private static int scaleChannel(final int value, final float shade) {
        final int scaled = Math.round(value * shade);
        return scaled < 0 ? 0 : Math.min(255, scaled);
    }

    private static int checkFaceDir(final int faceDir) {
        if (faceDir < 0 || faceDir >= FACE_DIR_COUNT) {
            throw new IllegalArgumentException("Invalid faceDir: " + faceDir);
        }
        return faceDir;
    }
}
