package cn.net.rms.confluxmap.core.net;

import java.util.EnumMap;
import java.util.Map;

/** Independently negotiable map-sync contracts. Capability versions are backward-compatible. */
public enum MapSyncCapability {
    /** Version 2 added the flat top block's material id to {@code FLAT_BASELINE_S2C} entries. */
    FLAT_BASELINE(1, 2),
    LOAD_STATE(2, 1),
    MAP_INVALIDATION(3, 1),
    REGION_CORRECTION(4, 1),
    /** Version 2 tracks slice-accurate invalidation acknowledgement for cropped {@code MAP_REGION_VIEW_REQ} requests. */
    REGION_INVALIDATION(5, 2),
    SERVER_VIEW_DISTANCE(6, 1),
    SERVER_INSTANCE(7, 1),
    PLAYER_POSITIONS(8, 1),
    /** Version 2 added the flat quadrant's top material id to {@code QUADRA_LAYOUT_S2C} entries. */
    QUADRA_LAYOUT(9, 2),
    /** Datapack biome display names served from the world's packs (0x16/0x17). */
    DATAPACK_BIOME_LANGS(10, 1),
    /** Server-initiated full map sync manifest pages (0x18). */
    FULL_SYNC(11, 1),
    CHUNK_TIMINGS(12, 1);

    private final int id;
    private final int version;

    MapSyncCapability(final int id, final int version) {
        this.id = id;
        this.version = version;
    }

    public int id() {
        return id;
    }

    public int version() {
        return version;
    }

    public static MapSyncCapability fromId(final int id) {
        for (final MapSyncCapability capability : values()) {
            if (capability.id == id) {
                return capability;
            }
        }
        return null;
    }

    public static Map<MapSyncCapability, Integer> all() {
        final EnumMap<MapSyncCapability, Integer> result =
            new EnumMap<>(MapSyncCapability.class);
        for (final MapSyncCapability capability : values()) {
            result.put(capability, capability.version);
        }
        return result;
    }
}
