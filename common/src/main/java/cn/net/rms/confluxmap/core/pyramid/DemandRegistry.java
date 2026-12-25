package cn.net.rms.confluxmap.core.pyramid;

import java.util.HashMap;
import java.util.Map;

import cn.net.rms.confluxmap.core.model.TileCacheKey;

/**
 * Multi-consumer demand: every rendering surface is a consumer with its own rect, and a
 * node's demand is the union over all of them - a minimap keeps publishing through a fullscreen
 * fade-out without the two fighting over one field. The registry grants the geometric levels
 * only; the URGENT level arrives through {@code FramePlan.misses} (the true-miss channel) and
 * is unioned into {@link TileNode#demand} by the pyramid.
 */
public final class DemandRegistry {
    /** Consumer id of the fullscreen map. */
    public static final String FULLSCREEN = "fullscreen";
    /** Consumer id of the minimap HUD. */
    public static final String MINIMAP = "minimap";
    /** Consumer id of the 2.5D oblique fullscreen map. */
    public static final String OBLIQUE_FULLSCREEN = "oblique_fullscreen";

    public static final int URGENT = 1;
    public static final int VIEWPORT = 2;
    public static final int RING = 4;

    private final Map<String, ViewportRect> demands = new HashMap<>();

    /** Re-publishes one consumer's viewport; called every frame, unchanged rect or not. */
    public void setDemand(final String consumerId, final ViewportRect rect) {
        synchronized (this) {
            demands.put(consumerId, rect);
        }
    }

    public void clearDemand(final String consumerId) {
        synchronized (this) {
            demands.remove(consumerId);
        }
    }

    /** Returns true if any consumer other than {@code consumerId} currently has a registered rect. */
    public boolean hasOtherConsumer(final String consumerId) {
        synchronized (this) {
            for (final String id : demands.keySet()) {
                if (!id.equals(consumerId)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Returns true if any consumer other than {@code consumerId} covers {@code key} (viewport or ring). */
    public boolean otherConsumerCovers(final String consumerId, final TileCacheKey key) {
        synchronized (this) {
            for (final Map.Entry<String, ViewportRect> entry : demands.entrySet()) {
                if (entry.getKey().equals(consumerId)) {
                    continue;
                }
                final ViewportRect rect = entry.getValue();
                if (rect.contains(key) || rect.containsPadded(key)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Union bitmask over consumers, 0 when no consumer wants the tile. */
    public int demandLevel(final TileCacheKey key) {
        synchronized (this) {
            int level = 0;
            for (final ViewportRect rect : demands.values()) {
                if (rect.contains(key)) {
                    level |= VIEWPORT;
                } else if (rect.containsPadded(key)) {
                    level |= RING;
                }
            }
            return level;
        }
    }
}
