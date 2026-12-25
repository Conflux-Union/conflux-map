package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.ChunkDelta;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.model.RegionCoord;
import java.util.List;

/** Observer of durable world mutations published through {@link WorldMutationBus}. */
public interface WorldMutationListener {
    /** Live capture / MCA backfill / import updated one or more chunks in memory. */
    default void onChunksChanged(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<ChunkDelta> chunks
    ) {
    }

    /** Live 2.5D shell capture updated one or more chunk shells (2D planes ignore this). */
    default void onShellsChanged(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<ChunkDelta> chunks
    ) {
    }

    /** Disk cache load or import populated one or more regions. */
    default void onRegionsLoaded(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer layer,
        final List<RegionCoord> regions
    ) {
    }

    /** A region's lazy second-stage shell data finished hydrating. */
    default void onRegionShellsHydrated(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
    }

    /** The disk cache evicted an in-memory region. */
    default void onRegionEvicted(
        final long sessionToken,
        final DimensionId dimension,
        final MapLayer.Type layerType,
        final int regionX,
        final int regionZ
    ) {
    }
}
