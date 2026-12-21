package cn.net.rms.confluxmap.mc.oblique;

import cn.net.rms.confluxmap.core.config.ConfluxConfig;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.oblique.FreeOrbitProjection;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.oblique.ObliqueTileService;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.mc.render.ObliqueShadowTexturePool;
import cn.net.rms.confluxmap.mc.render.TileTextureManager;
import net.minecraft.client.util.math.MatrixStack;

/**
 * Immutable frame request passed from the map screen to an {@link ObliqueRenderBackend}.
 *
 * <p>{@link #full3d()} is true only when the frame carries both a free-orbit projection and a
 * non-null mesh feed; every 2D, Lite Mode 2.5D, embedded, and backdrop pass therefore stays on
 * the exact existing CPU path. {@link #forCpuFallback()} projects the same request back onto the
 * CPU's 2.5D projection once a GPU backend has been disabled.
 */
public record ObliqueRenderRequest(
    MatrixStack matrices,
    MapProjection projection,
    FreeOrbitProjection freeOrbit,
    MapProjection cpuFallbackProjection,
    SessionGuard.Session session,
    MapLayer baseLayer,
    ConfluxConfig config,
    ObliqueTileService obliqueService,
    TileTextureManager textures,
    ObliqueShadowTexturePool shadowPool,
    // TODO(full3d/W1): tighten to ObliqueMeshFeed once the M1/M2 mesh feed merges; null means GPU unavailable.
    Object meshFeed,
    boolean updateViewport,
    int viewportWidth,
    int viewportHeight,
    int backgroundColorArgb
) {
    /** True when the frame is eligible for a Full-3D GPU backend. */
    public boolean full3d() {
        return freeOrbit != null && meshFeed != null;
    }

    /** The same frame re-targeted at the CPU 2.5D backend after a GPU failure or absence. */
    public ObliqueRenderRequest forCpuFallback() {
        final MapProjection cpuProjection =
            cpuFallbackProjection != null ? cpuFallbackProjection : projection;
        return new ObliqueRenderRequest(
            matrices, cpuProjection, null, cpuProjection,
            session, baseLayer, config, obliqueService, textures, shadowPool, null,
            updateViewport, viewportWidth, viewportHeight, backgroundColorArgb
        );
    }
}
