package cn.net.rms.confluxmap.core.store;

import cn.net.rms.confluxmap.core.model.MapLayer;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe registry of world-region rectangles pinned by active viewports against eviction. */
public final class ViewportPinRegistry {
    public record RegionBounds(
        MapLayer.Type layerType, int minRegionX, int maxRegionX, int minRegionZ, int maxRegionZ
    ) {
        public boolean contains(final MapLayer.Type type, final int rx, final int rz) {
            return layerType == type
                && rx >= minRegionX && rx <= maxRegionX
                && rz >= minRegionZ && rz <= maxRegionZ;
        }
    }

    private static final RegionBounds[] EMPTY = new RegionBounds[0];

    private final ConcurrentHashMap<String, RegionBounds> pins = new ConcurrentHashMap<>();
    private volatile RegionBounds[] snapshot = EMPTY;

    public synchronized void pin(final String consumerId, final RegionBounds bounds) {
        if (consumerId == null) {
            return;
        }
        if (bounds == null) {
            pins.remove(consumerId);
        } else {
            pins.put(consumerId, bounds);
        }
        refreshSnapshotLocked();
    }

    public synchronized void unpin(final String consumerId) {
        if (consumerId != null && pins.remove(consumerId) != null) {
            refreshSnapshotLocked();
        }
    }

    public synchronized void clear() {
        if (!pins.isEmpty()) {
            pins.clear();
            snapshot = EMPTY;
        }
    }

    public boolean isPinned(final MapLayer.Type type, final int regionX, final int regionZ) {
        final RegionBounds[] active = snapshot;
        for (int i = 0; i < active.length; i++) {
            if (active[i].contains(type, regionX, regionZ)) {
                return true;
            }
        }
        return false;
    }

    private void refreshSnapshotLocked() {
        snapshot = pins.isEmpty() ? EMPTY : pins.values().toArray(new RegionBounds[0]);
    }
}
