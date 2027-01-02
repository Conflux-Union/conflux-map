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
 *   [240..255] vec4 uAtmosParams         x = timeSeconds, y = seaLevelY, z = warmFactor, w = blocksPerPixel
 *   [256..271] vec4 uSkyZenithExposure   rgb = sky zenith tint, w = exposure
 *   [272..287] vec4 uShadowTintGround    rgb = colored sky shadow tint, w = groundBounceScale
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
    public static final int FRAME_UBO_BYTES = 288;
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
    public static final int OFFSET_ATMOS_PARAMS = 240;
    /** Legacy alias for {@link #OFFSET_ATMOS_PARAMS}. */
    public static final int OFFSET_RESERVED = OFFSET_ATMOS_PARAMS;
    public static final int OFFSET_SKY_ZENITH_EXPOSURE = 256;
    public static final int OFFSET_SHADOW_TINT_GROUND = 272;

    // ObliqueDraw field byte offsets
    public static final int OFFSET_CHUNK_ORIGIN = 0;

    /** Float counts for each vec4 field. */
    public static final int MAT4_FLOATS = 16;
    public static final int VEC4_FLOATS = 4;

    private ObliqueUniforms() {
    }

    /**
     * Backward-compatible overload packing the 288-byte {@code ObliqueFrame} UBO with default
     * atmospheric animation parameters ({@code timeSeconds = 0, seaLevelY = 63, blocksPerPixel = 1}).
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
        packFrame(
            dst, viewProj, lightViewProj, sun, shadowBias,
            fogDensity, fogStartDist, fogEndDist,
            camX, camY, camZ, pitchRad,
            isZZeroToOne, shadowSize, shadowsEnabled,
            0.0f, 63.0f, 1.0f
        );
    }

    /**
     * Packs the complete 288-byte {@code ObliqueFrame} UBO into {@code dst} at absolute byte
     * offsets {@code 0..287}.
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
        final boolean shadowsEnabled,
        final float timeSeconds,
        final float seaLevelY,
        final float blocksPerPixel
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
        // 128..143: vec4 uSunDirStrength (pre-normalized unit vector on CPU so fragment shader skips normalize)
        final double sx = sun.dirX();
        final double sy = sun.dirY();
        final double sz = sun.dirZ();
        final double sLen = Math.sqrt(sx * sx + sy * sy + sz * sz);
        final float nx;
        final float ny;
        final float nz;
        if (sLen > 1e-9) {
            nx = (float) (sx / sLen);
            ny = (float) (sy / sLen);
            nz = (float) (sz / sLen);
        } else {
            nx = 0.0f;
            ny = 1.0f;
            nz = 0.0f;
        }
        off = OFFSET_SUN_DIR_STRENGTH;
        b.putFloat(off, nx);
        b.putFloat(off + 4, ny);
        b.putFloat(off + 8, nz);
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
        // 240..255: vec4 uAtmosParams (timeSeconds, seaLevelY, warmFactor, blocksPerPixel)
        off = OFFSET_ATMOS_PARAMS;
        b.putFloat(off, timeSeconds);
        b.putFloat(off + 4, seaLevelY);
        b.putFloat(off + 8, sun.warmFactor());
        b.putFloat(off + 12, Math.max(0.01f, blocksPerPixel));
        // 256..271: vec4 uSkyZenithExposure (rgb = zenith sky tint, w = exposure)
        off = OFFSET_SKY_ZENITH_EXPOSURE;
        b.putFloat(off, sun.zenithR());
        b.putFloat(off + 4, sun.zenithG());
        b.putFloat(off + 8, sun.zenithB());
        b.putFloat(off + 12, sun.exposure());
        // 272..287: vec4 uShadowTintGround (rgb = colored shadow tint, w = groundBounceScale)
        off = OFFSET_SHADOW_TINT_GROUND;
        b.putFloat(off, sun.shadowTintR());
        b.putFloat(off + 4, sun.shadowTintG());
        b.putFloat(off + 8, sun.shadowTintB());
        b.putFloat(off + 12, sun.groundBounceScale());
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
