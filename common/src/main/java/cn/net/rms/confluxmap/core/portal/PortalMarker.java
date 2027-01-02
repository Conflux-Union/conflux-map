package cn.net.rms.confluxmap.core.portal;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.Objects;

/**
 * One activated portal fragment, tracked at chunk granularity: the identity is
 * (dimension, chunk, kind) so chunk-by-chunk scanning is idempotent and
 * dismantling detection is a rescan of that chunk. The anchor is the first
 * tracked block found by a deterministic bottom-up scan; the 3D bounds and
 * horizontal axis describe that connected fragment within the chunk so
 * {@link PortalRegistry#icons(DimensionId)} can merge cross-chunk portals into
 * a single map icon.
 */
public record PortalMarker(
    DimensionId dimension,
    int chunkX,
    int chunkZ,
    PortalKind kind,
    int anchorX,
    int anchorZ,
    int minX,
    int maxX,
    int minY,
    int maxY,
    int minZ,
    int maxZ,
    PortalAxis axis
) {
    /** Sentinel lower Y when loaded from a legacy v1 file without vertical bounds. */
    public static final int UNKNOWN_MIN_Y = Integer.MIN_VALUE;
    /** Sentinel upper Y when loaded from a legacy v1 file without vertical bounds. */
    public static final int UNKNOWN_MAX_Y = Integer.MAX_VALUE;

    public PortalMarker {
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(axis, "axis");
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            throw new IllegalArgumentException("portal bounds must not be inverted");
        }
    }

    /** Point-only constructor used by legacy v1 files and coordinate-only callers. */
    public PortalMarker(
        final DimensionId dimension,
        final int chunkX,
        final int chunkZ,
        final PortalKind kind,
        final int anchorX,
        final int anchorZ
    ) {
        this(
            dimension, chunkX, chunkZ, kind, anchorX, anchorZ,
            anchorX, anchorX, UNKNOWN_MIN_Y, UNKNOWN_MAX_Y, anchorZ, anchorZ,
            PortalAxis.ANY
        );
    }

    /** True when this marker carries scanned vertical bounds rather than the legacy sentinel. */
    public boolean hasVerticalBounds() {
        return minY != UNKNOWN_MIN_Y || maxY != UNKNOWN_MAX_Y;
    }
}
