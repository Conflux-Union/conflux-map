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

    private final ConcurrentHashMap<String, RegionBounds> pins = new ConcurrentHashMap<>();

    public void pin(final String consumerId, final RegionBounds bounds) {
        if (consumerId == null) {
            return;
        }
        if (bounds == null) {
            pins.remove(consumerId);
        } else {
            pins.put(consumerId, bounds);
        }
    }

    public void unpin(final String consumerId) {
        if (consumerId != null) {
            pins.remove(consumerId);
        }
    }

    public void clear() {
        pins.clear();
    }

    public boolean isPinned(final MapLayer.Type type, final int regionX, final int regionZ) {
        for (final RegionBounds bounds : pins.values()) {
            if (bounds.contains(type, regionX, regionZ)) {
                return true;
            }
        }
        return false;
    }
}
