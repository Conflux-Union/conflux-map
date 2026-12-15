package cn.net.rms.confluxmap.mc.snapshot;

import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.task.DirtyChunkSet;
import cn.net.rms.confluxmap.core.util.ChunkViewport;
import cn.net.rms.confluxmap.mc.world.LayerSelector;
import java.util.List;

/**
 * Stateless capture planning for {@link ChunkCaptureService}: which chunks are worth sampling,
 * how far capture reaches, and which layer/pivot pairs one chunk is captured into. Every method
 * reads only its arguments, so the behaviour is covered by plain unit tests and the service is
 * left with the stateful half of the pipeline.
 */
final class CapturePlanning {
    private CapturePlanning() {
    }

    static DirtyChunkSet.Readiness captureReadiness(
        final int chunkX,
        final int chunkZ,
        final ChunkViewport expectedViewport,
        final DirtyChunkSet.ChunkPredicate loaded,
        final boolean needsTintNeighbors
    ) {
        if (!loaded.test(chunkX, chunkZ)) {
            return DirtyChunkSet.Readiness.MISSING;
        }
        if (!needsTintNeighbors) {
            return DirtyChunkSet.Readiness.READY;
        }
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                final int neighborX = chunkX + dx;
                final int neighborZ = chunkZ + dz;
                if (!loaded.test(neighborX, neighborZ)
                    && (expectedViewport == null
                    || expectedViewport.contains(neighborX, neighborZ))) {
                    return expectedViewport == null
                        ? DirtyChunkSet.Readiness.WAITING
                        : DirtyChunkSet.Readiness.AWAITING_NEIGHBORS;
                }
            }
        }
        return DirtyChunkSet.Readiness.READY;
    }

    static boolean needsTintNeighbors(final int biomeBlendRadius) {
        return biomeBlendRadius > 0;
    }

    static boolean isWorkerFloorLayer(final MapLayer layer) {
        return layer.type() == MapLayer.Type.CAVE_AUTO
            || layer.type() == MapLayer.Type.CAVE_SLICE
            || layer.type() == MapLayer.Type.NETHER_CURRENT
            || layer.type() == MapLayer.Type.NETHER_SLICE;
    }

    static boolean hasSecondaryLayer(final MapLayer layer) {
        return layer.type().isNetherFloor();
    }

    static int captureViewDistance(
        final int clientViewDistance, final int advertisedServerViewDistance
    ) {
        return advertisedServerViewDistance >= 0
            ? advertisedServerViewDistance : clientViewDistance;
    }

    /**
     * Limits visible capture work to the server send-distance square plus its loaded guard ring.
     * At the largest minimap size/zoom the screen can cover thousands of chunks, while only this
     * intersection can exist in {@link net.minecraft.client.world.ClientWorld}; queueing the rest
     * makes every tick sort coordinates that the snapshot factory can only reject.
     */
    static ChunkViewport visibleCaptureViewport(
        final ChunkViewport visible, final ChunkViewport localAuthority
    ) {
        if (visible == null || localAuthority == null) {
            return null;
        }
        final int minChunkX = Math.max(
            visible.minChunkX(), Math.subtractExact(localAuthority.minChunkX(), 1)
        );
        final int maxChunkX = Math.min(
            visible.maxChunkX(), Math.addExact(localAuthority.maxChunkX(), 1)
        );
        final int minChunkZ = Math.max(
            visible.minChunkZ(), Math.subtractExact(localAuthority.minChunkZ(), 1)
        );
        final int maxChunkZ = Math.min(
            visible.maxChunkZ(), Math.addExact(localAuthority.maxChunkZ(), 1)
        );
        return minChunkX > maxChunkX || minChunkZ > maxChunkZ
            ? null
            : new ChunkViewport(minChunkX, maxChunkX, minChunkZ, maxChunkZ);
    }

    /**
     * A below-roof Nether player still needs the persistent roof surface for the fullscreen map.
     * Divide the per-tick chunk batch by this plan's size so normal budgets remain bounded. A
     * configured budget of one deliberately captures one chunk in both layers, making progress on
     * the visible cave and the persistent roof instead of starving either one.
     */
    static List<LayerSelector.Decision> capturePlan(
        final LayerSelector.Decision selected,
        final int worldTopY
    ) {
        if (selected.layer().type().isNetherFloor()) {
            return List.of(
                selected,
                new LayerSelector.Decision(MapLayer.NETHER_CEILING, worldTopY - 1)
            );
        }
        return List.of(selected);
    }

    static boolean shouldReseedBackground(
        final LayerSelector.Decision previous,
        final LayerSelector.Decision current
    ) {
        return previous == null || !previous.layer().equals(current.layer());
    }

    static List<LayerSelector.Decision> visibleCapturePlan(
        final LayerSelector.Decision selected
    ) {
        return List.of(selected);
    }

    static List<LayerSelector.Decision> backgroundCapturePlan(
        final LayerSelector.Decision selected,
        final int worldTopY,
        final boolean visibleChunk
    ) {
        final List<LayerSelector.Decision> plan = capturePlan(selected, worldTopY);
        return visibleChunk && plan.size() > 1 ? plan.subList(1, plan.size()) : plan;
    }
}
