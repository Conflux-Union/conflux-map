package cn.net.rms.confluxmap.core.navigation;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.Objects;
import java.util.UUID;

/** A manually recorded block, or the confirmed exit of a recorded portal. */
public record TravelNode(UUID id, String name, Kind kind, DimensionId dimension, int x, int y, int z) {
    public enum Kind { PORTAL, HOLE }

    public TravelNode {
        Objects.requireNonNull(id);
        Objects.requireNonNull(kind);
        name = name.strip();
        if (name.isEmpty() || !supported(dimension) || kind == Kind.HOLE && !DimensionId.NETHER.equals(dimension)) {
            throw new IllegalArgumentException("Invalid travel node");
        }
    }

    public static boolean supported(final DimensionId dimension) {
        return DimensionId.OVERWORLD.equals(dimension) || DimensionId.NETHER.equals(dimension);
    }

    public boolean canPair(final TravelNode other) {
        return kind == Kind.PORTAL && other.kind == Kind.PORTAL && !dimension.equals(other.dimension);
    }
}
