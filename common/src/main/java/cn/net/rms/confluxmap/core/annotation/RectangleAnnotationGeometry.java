package cn.net.rms.confluxmap.core.annotation;

import java.util.Objects;

/** Axis-aligned rectangle normalized from any two opposite corners. */
public record RectangleAnnotationGeometry(AnnotationPoint min, AnnotationPoint max)
    implements AnnotationGeometry {
    public RectangleAnnotationGeometry {
        Objects.requireNonNull(min, "min");
        Objects.requireNonNull(max, "max");
        final double minX = Math.min(min.x(), max.x());
        final double minZ = Math.min(min.z(), max.z());
        final double maxX = Math.max(min.x(), max.x());
        final double maxZ = Math.max(min.z(), max.z());
        min = new AnnotationPoint(minX, minZ);
        max = new AnnotationPoint(maxX, maxZ);
    }

    public static RectangleAnnotationGeometry between(
        final AnnotationPoint first,
        final AnnotationPoint second
    ) {
        return new RectangleAnnotationGeometry(first, second);
    }

    /**
     * Typed size: the cell (block or chunk) holding {@code anchor} is the min corner and the shape
     * grows toward +X/+Z by whole cells. {@code max} is the far border, so each edge measures
     * exactly the typed size.
     */
    public static RectangleAnnotationGeometry sized(
        final AnnotationPoint anchor,
        final int widthCells,
        final int heightCells,
        final RectangleSizeUnit unit
    ) {
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(unit, "unit");
        if (widthCells <= 0 || heightCells <= 0) {
            throw new IllegalArgumentException("rectangle size must be positive");
        }
        final double cell = unit.blocksPerCell();
        final double minX = Math.floor(anchor.x() / cell) * cell;
        final double minZ = Math.floor(anchor.z() / cell) * cell;
        return new RectangleAnnotationGeometry(
            new AnnotationPoint(minX, minZ),
            new AnnotationPoint(minX + widthCells * cell, minZ + heightCells * cell)
        );
    }

    @Override
    public AnnotationBounds bounds() {
        return new AnnotationBounds(min.x(), min.z(), max.x(), max.z());
    }

    @Override
    public RectangleAnnotationGeometry translate(final double dx, final double dz) {
        return new RectangleAnnotationGeometry(min.translate(dx, dz), max.translate(dx, dz));
    }
}
