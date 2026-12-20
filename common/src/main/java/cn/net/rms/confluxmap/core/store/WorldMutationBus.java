package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** One-way broadcast of world mutations from producers to subscribed tile planes. */
public final class WorldMutationBus {
    private static final Logger LOGGER = LogManager.getLogger(WorldMutationBus.class);

    private final CopyOnWriteArrayList<WorldMutationListener> listeners = new CopyOnWriteArrayList<>();

    public void subscribe(final WorldMutationListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void unsubscribe(final WorldMutationListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public void fireChunksChanged(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<ChunkDelta> chunks
    ) {
        if (listeners.isEmpty()) {
            return;
        }
        for (final WorldMutationListener listener : listeners) {
            try {
                listener.onChunksChanged(sessionToken, dimension, layer, chunks);
            } catch (final RuntimeException e) {
                LOGGER.warn("WorldMutationListener {} failed in onChunksChanged", listener, e);
            }
        }
    }

    public void fireShellsChanged(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<ChunkDelta> chunks
    ) {
        if (listeners.isEmpty()) {
            return;
        }
        for (final WorldMutationListener listener : listeners) {
            try {
                listener.onShellsChanged(sessionToken, dimension, layer, chunks);
            } catch (final RuntimeException e) {
                LOGGER.warn("WorldMutationListener {} failed in onShellsChanged", listener, e);
            }
        }
    }

    public void fireRegionsLoaded(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<RegionCoord> regions
    ) {
        if (listeners.isEmpty()) {
            return;
        }
        for (final WorldMutationListener listener : listeners) {
            try {
                listener.onRegionsLoaded(sessionToken, dimension, layer, regions);
            } catch (final RuntimeException e) {
                LOGGER.warn("WorldMutationListener {} failed in onRegionsLoaded", listener, e);
            }
        }
    }

    public void fireRegionShellsHydrated(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
        if (listeners.isEmpty()) {
            return;
        }
        for (final WorldMutationListener listener : listeners) {
            try {
                listener.onRegionShellsHydrated(sessionToken, dimension, layerType, regionX, regionZ);
            } catch (final RuntimeException e) {
                LOGGER.warn(
                    "WorldMutationListener {} failed in onRegionShellsHydrated", listener, e
                );
            }
        }
    }

    public void fireRegionEvicted(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
        if (listeners.isEmpty()) {
            return;
        }
        for (final WorldMutationListener listener : listeners) {
            try {
                listener.onRegionEvicted(sessionToken, dimension, layerType, regionX, regionZ);
            } catch (final RuntimeException e) {
                LOGGER.warn("WorldMutationListener {} failed in onRegionEvicted", listener, e);
            }
        }
    }
}
