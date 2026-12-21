package cn.net.rms.confluxmap.mc.oblique;

import cn.net.rms.confluxmap.core.oblique.DaylightAtmosphere;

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
}
