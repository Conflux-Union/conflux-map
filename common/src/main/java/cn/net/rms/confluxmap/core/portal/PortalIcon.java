package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.Objects;

/**
 * One deduplicated portal icon to display on the minimap and fullscreen map.
 *
 * <p>Contiguous {@link PortalMarker} fragments of the same kind across adjacent
 * chunks are merged by {@link PortalRegistry#icons(DimensionId)} into a single
 * {@code PortalIcon} positioned at the center of the merged horizontal bounds.
 */
public record PortalIcon(
    DimensionId dimension,
    PortalKind kind,
    double centerX,
    double centerZ,
    int minX,
    int maxX,
    int minY,
    int maxY,
    int minZ,
    int maxZ
) {
    public PortalIcon {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(kind, "kind");
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            throw new IllegalArgumentException("portal icon bounds must not be inverted");
        }
    }

    public boolean hasVerticalBounds() {
        return minY != PortalMarker.UNKNOWN_MIN_Y || maxY != PortalMarker.UNKNOWN_MAX_Y;
    }
}
