package cn.net.rms.confluxmap.core.oblique;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Exact std140 little-endian UBO packers for Full Mode 3D rendering (Wave A / W1).
 *
 * <p>Layouts match the shared Wave A / Wave B contracts:
 * <pre>
 * ObliqueFrame (binding 0, {@value #FRAME_UBO_BYTES} bytes)
 *   [  0.. 63] mat4 uViewProj            column-major float[16]
 *   [ 64..127] mat4 uLightViewProj       column-major float[16]
 *   [128..143] vec4 uSunDirStrength      xyz = light direction toward light, w = shadowStrength
 *   [144..159] vec4 uSunColor            rgb = direct sun/moon tint, w = shadowBias
 *   [160..175] vec4 uAmbientColor        rgb = ambient/sky tint, w = nightFactor
 *   [176..191] vec4 uFogColorDensity     rgb = fog/horizon color, w = fogDensity
 *   [192..207] vec4 uCameraPosPitch      xyz = camera world position, w = pitchRadians
 *   [208..223] vec4 uClipParams          x = isZZeroToOne ? 1 : 0, y = 1/shadowSize,
 *                                        z = shadowsEnabled ? 1 : 0, w = fogStartDist
 *   [224..239] vec4 uGlowFogEnd          rgb = block-light warm glow, w = fogEndDist
 *   [240..255] vec4 uReserved            zeros
 *
 * ObliqueDraw (binding 1, {@value #DRAW_UBO_BYTES} bytes)
 *   [  0.. 15] vec4 uChunkOrigin         xyz = chunk world origin, w = 0
 * </pre>
 *
 * <p>All writes are absolute from offset 0 of {@code dst} using a duplicate view forced to
 * {@link ByteOrder#LITTLE_ENDIAN}, so the caller's buffer byte order and position are never
 * mutated and little-endian packing holds even for default big-endian heap buffers.
 */
public final class ObliqueUniforms {
    /** Total byte size of the {@code ObliqueFrame} std140 UBO block. */
    public static final int FRAME_UBO_BYTES = 256;
    /** Total byte size of the {@code ObliqueDraw} std140 UBO block. */
    public static final int DRAW_UBO_BYTES = 16;

    // ObliqueFrame field byte offsets
    public static final int OFFSET_VIEW_PROJ = 0;
    public static final int OFFSET_LIGHT_VIEW_PROJ = 64;
    public static final int OFFSET_SUN_DIR_STRENGTH = 128;
    public static final int OFFSET_SUN_COLOR = 144;
    public static final int OFFSET_AMBIENT_COLOR = 160;
    public static final int OFFSET_FOG_COLOR_DENSITY = 176;
    public static final int OFFSET_CAMERA_POS_PITCH = 192;
    public static final int OFFSET_CLIP_PARAMS = 208;
    public static final int OFFSET_GLOW_FOG_END = 224;
    public static final int OFFSET_RESERVED = 240;

    // ObliqueDraw field byte offsets
    public static final int OFFSET_CHUNK_ORIGIN = 0;

    /** Float counts for each vec4 field. */
    public static final int MAT4_FLOATS = 16;
    public static final int VEC4_FLOATS = 4;

    private ObliqueUniforms() {
    }

    /**
     * Packs the complete 256-byte {@code ObliqueFrame} UBO into {@code dst} at absolute byte
     * offsets {@code 0..255}.
     *
     * @param dst              destination buffer with at least {@value #FRAME_UBO_BYTES} bytes
     * @param viewProj         column-major camera view-projection matrix (16 floats)
     * @param lightViewProj    column-major light view-projection matrix (16 floats)
     * @param sun              continuous sun/moon state from {@link ContinuousSun}
     * @param shadowBias       depth bias applied in the shadow pass
     * @param fogDensity       fog density in {@code [0..1]}
     * @param fogStartDist     distance where fog begins, in blocks
     * @param fogEndDist       distance where fog is full, in blocks
     * @param camX             camera world X
     * @param camY             camera world Y
     * @param camZ             camera world Z
     * @param pitchRad         camera pitch in radians
     * @param isZZeroToOne     {@code true} for a {@code [0, 1]} depth range (DirectX/Vulkan),
     *                         {@code false} for OpenGL {@code [-1, 1]}
     * @param shadowSize       shadow map edge length in texels (must be positive)
     * @param shadowsEnabled   whether shadows are enabled
     */
    public static void packFrame(
        final ByteBuffer dst,
        final float[] viewProj,
        final float[] lightViewProj,
        final ContinuousSun.State sun,
        final float shadowBias,
        final float fogDensity,
        final float fogStartDist,
        final float fogEndDist,
        final float camX,
        final float camY,
        final float camZ,
        final float pitchRad,
        final boolean isZZeroToOne,
        final int shadowSize,
        final boolean shadowsEnabled
    ) {
        if (dst == null) {
            throw new NullPointerException("dst");
        }
        if (viewProj == null || viewProj.length < MAT4_FLOATS) {
            throw new IllegalArgumentException("viewProj must contain 16 floats");
        }
        if (lightViewProj == null || lightViewProj.length < MAT4_FLOATS) {
            throw new IllegalArgumentException("lightViewProj must contain 16 floats");
        }
        if (sun == null) {
            throw new NullPointerException("sun");
        }
        if (shadowSize <= 0) {
            throw new IllegalArgumentException("shadowSize must be positive: " + shadowSize);
        }
        if (dst.capacity() < FRAME_UBO_BYTES) {
            throw new IllegalArgumentException(
                "dst capacity must be >= " + FRAME_UBO_BYTES + ": " + dst.capacity()
            );
        }

        final ByteBuffer b = dst.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        b.clear();

        // 0..63: mat4 uViewProj
        int off = OFFSET_VIEW_PROJ;
        for (int i = 0; i < MAT4_FLOATS; i++) {
            b.putFloat(off + i * Float.BYTES, viewProj[i]);
        }
        // 64..127: mat4 uLightViewProj
        off = OFFSET_LIGHT_VIEW_PROJ;
        for (int i = 0; i < MAT4_FLOATS; i++) {
            b.putFloat(off + i * Float.BYTES, lightViewProj[i]);
        }
        // 128..143: vec4 uSunDirStrength
        off = OFFSET_SUN_DIR_STRENGTH;
        b.putFloat(off, sun.dirX());
        b.putFloat(off + 4, sun.dirY());
        b.putFloat(off + 8, sun.dirZ());
        b.putFloat(off + 12, sun.shadowStrength());
        // 144..159: vec4 uSunColor (rgb = sun tint, w = shadowBias)
        off = OFFSET_SUN_COLOR;
        b.putFloat(off, sun.sunR());
        b.putFloat(off + 4, sun.sunG());
        b.putFloat(off + 8, sun.sunB());
        b.putFloat(off + 12, shadowBias);
        // 160..175: vec4 uAmbientColor (rgb = ambient tint, w = nightFactor)
        off = OFFSET_AMBIENT_COLOR;
        b.putFloat(off, sun.ambientR());
        b.putFloat(off + 4, sun.ambientG());
        b.putFloat(off + 8, sun.ambientB());
        b.putFloat(off + 12, sun.nightFactor());
        // 176..191: vec4 uFogColorDensity (rgb = fog color, w = fogDensity)
        off = OFFSET_FOG_COLOR_DENSITY;
        b.putFloat(off, sun.fogR());
        b.putFloat(off + 4, sun.fogG());
        b.putFloat(off + 8, sun.fogB());
        b.putFloat(off + 12, fogDensity);
        // 192..207: vec4 uCameraPosPitch (xyz = camera pos, w = pitchRad)
        off = OFFSET_CAMERA_POS_PITCH;
        b.putFloat(off, camX);
        b.putFloat(off + 4, camY);
        b.putFloat(off + 8, camZ);
        b.putFloat(off + 12, pitchRad);
        // 208..223: vec4 uClipParams
        off = OFFSET_CLIP_PARAMS;
        b.putFloat(off, isZZeroToOne ? 1.0f : 0.0f);
        b.putFloat(off + 4, 1.0f / (float) shadowSize);
        b.putFloat(off + 8, shadowsEnabled ? 1.0f : 0.0f);
        b.putFloat(off + 12, fogStartDist);
        // 224..239: vec4 uGlowFogEnd (rgb = block-light glow, w = fogEndDist)
        off = OFFSET_GLOW_FOG_END;
        b.putFloat(off, sun.glowR());
        b.putFloat(off + 4, sun.glowG());
        b.putFloat(off + 8, sun.glowB());
        b.putFloat(off + 12, fogEndDist);
        // 240..255: vec4 uReserved (zeros)
        off = OFFSET_RESERVED;
        b.putFloat(off, 0.0f);
        b.putFloat(off + 4, 0.0f);
        b.putFloat(off + 8, 0.0f);
        b.putFloat(off + 12, 0.0f);
    }

    /**
     * Packs the 16-byte {@code ObliqueDraw} UBO ({@code vec4 uChunkOrigin}, {@code w = 0}) into
     * {@code dst} at absolute byte offsets {@code 0..15}.
     *
     * @param dst     destination buffer with at least {@value #DRAW_UBO_BYTES} bytes
     * @param originX chunk world origin X
     * @param originY chunk world origin Y
     * @param originZ chunk world origin Z
     */
    public static void packDraw(
        final ByteBuffer dst,
        final float originX,
        final float originY,
        final float originZ
    ) {
        if (dst == null) {
            throw new NullPointerException("dst");
        }
        if (dst.capacity() < DRAW_UBO_BYTES) {
            throw new IllegalArgumentException(
                "dst capacity must be >= " + DRAW_UBO_BYTES + ": " + dst.capacity()
            );
        }
        final ByteBuffer b = dst.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        b.clear();
        b.putFloat(OFFSET_CHUNK_ORIGIN, originX);
        b.putFloat(OFFSET_CHUNK_ORIGIN + 4, originY);
        b.putFloat(OFFSET_CHUNK_ORIGIN + 8, originZ);
        b.putFloat(OFFSET_CHUNK_ORIGIN + 12, 0.0f);
    }

    /** Convenience allocator for a little-endian {@value #FRAME_UBO_BYTES}-byte frame buffer. */
    public static ByteBuffer newFrameBuffer() {
        return ByteBuffer.allocate(FRAME_UBO_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    }

    /** Convenience allocator for a little-endian {@value #DRAW_UBO_BYTES}-byte draw buffer. */
    public static ByteBuffer newDrawBuffer() {
        return ByteBuffer.allocate(DRAW_UBO_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    }
}
