package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** One-way broadcast of world mutations from producers to subscribed tile planes. */
public final class WorldMutationBus {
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
            listener.onChunksChanged(sessionToken, dimension, layer, chunks);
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
            listener.onRegionsLoaded(sessionToken, dimension, layer, regions);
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
            listener.onRegionShellsHydrated(sessionToken, dimension, layerType, regionX, regionZ);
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
            listener.onRegionEvicted(sessionToken, dimension, layerType, regionX, regionZ);
        }
    }
}
