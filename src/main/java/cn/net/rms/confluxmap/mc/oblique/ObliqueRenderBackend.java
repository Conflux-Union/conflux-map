package cn.net.rms.confluxmap.mc.oblique;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;
import cn.net.rms.confluxmap.core.oblique.mesh.ChunkShellMesher;

/**
 * Rendering backend seam for ConfluxMap Full Mode (M5).
 *
 * <p>The CPU backend renders the existing 2.5D Lite Mode path; optional GPU backends
 * ({@code "gl33"}, {@code "native-gpu"}) render Full-3D frames through an offscreen target and
 * composite the color texture back onto the GUI. {@link ObliqueBackends} owns backend selection
 * and fault isolation so a GPU probe or draw failure never escapes to the game loop.
 */
public interface ObliqueRenderBackend extends AutoCloseable {
    /** Stable backend identifier: {@code "cpu"}, {@code "gl33"}, or {@code "native-gpu"}. */
    String id();

    /** False after failure or close; unavailable backends are rejected by the router. */
    boolean isOperational();

    /** Read-only telemetry for the most recently completed frame, consumed by the UI chrome. */
    FrameStats lastStats();

    /** Drops cached per-session planners so the next frame re-plans from scratch. */
    void resetPlanners();

    /** Renders one frame into the currently active GUI/render target. */
    void render(ObliqueRenderRequest request);

    @Override
    void close();

    /** Read-only telemetry for the current frame, consumed by the formal UI chrome. */
    record FrameStats(
        DaylightAtmosphere.HourPreset activePreset,
        int displayShadowSlot,
        boolean tickAccelLocked,
        int lod,
        int visibleSlots,
        int readyShadowTiles
    ) {
    }

    /**
     * Selects mesh LOD {@code 0..4} for GPU Full-3D rendering across both GL33 and RenderPearl
     * backends. Keeps LOD 0 (real multi-layer {@code ChunkShell}s, overhangs, cutout plants, and
     * predicted 3D tree trunks) active up to {@code 1.35} blocks/px.
     */
    static int selectGpuObliqueLod(
        final double blocksPerPixel,
        final ConfluxConfig.MapQuality quality
    ) {
        final double slope = quality == null ? 1.0 : quality.slope();
        final double scaled = blocksPerPixel * slope;
        if (scaled <= 1.35) return 0;
        if (scaled <= 2.70) return 1;
        if (scaled <= 5.40) return 2;
        if (scaled <= 10.80) return 3;
        return ChunkShellMesher.MAX_LOD;
    }

    /**
     * Conservative 6-plane clip-space AABB test against a column-major OpenGL view-projection
     * matrix {@code m} (used to skip shadow-pass draws for chunks outside the shadow frustum).
     */
    static boolean intersectsClipFrustum(
        final float[] m,
        final double x0, final double y0, final double z0,
        final double x1, final double y1, final double z1
    ) {
        return halfspaceAllows(m[3] + m[0], m[7] + m[4], m[11] + m[8], m[15] + m[12], x0, y0, z0, x1, y1, z1)
            && halfspaceAllows(m[3] - m[0], m[7] - m[4], m[11] - m[8], m[15] - m[12], x0, y0, z0, x1, y1, z1)
            && halfspaceAllows(m[3] + m[1], m[7] + m[5], m[11] + m[9], m[15] + m[13], x0, y0, z0, x1, y1, z1)
            && halfspaceAllows(m[3] - m[1], m[7] - m[5], m[11] - m[9], m[15] - m[13], x0, y0, z0, x1, y1, z1)
            && halfspaceAllows(m[3] + m[2], m[7] + m[6], m[11] + m[10], m[15] + m[14], x0, y0, z0, x1, y1, z1)
            && halfspaceAllows(m[3] - m[2], m[7] - m[6], m[11] - m[10], m[15] - m[14], x0, y0, z0, x1, y1, z1);
    }

    private static boolean halfspaceAllows(
        final double a, final double b, final double c, final double d,
        final double x0, final double y0, final double z0,
        final double x1, final double y1, final double z1
    ) {
        final double px = a >= 0.0 ? x1 : x0;
        final double py = b >= 0.0 ? y1 : y0;
        final double pz = c >= 0.0 ? z1 : z0;
        return a * px + b * py + c * pz + d >= -1e-3;
    }
}
