package cn.net.rms.confluxmap.core.annotation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class RectangleAnnotationGeometryTest {
    @Test
    void chunkSizesLandOnChunkBordersWithTheClickedChunkAsMinCorner() {
        // -1 lies inside chunk -1, whose origin is -16: the cell is found by flooring, not truncating.
        final RectangleAnnotationGeometry rectangle = RectangleAnnotationGeometry.sized(
            new AnnotationPoint(-1, 47.5), 3, 2, RectangleSizeUnit.CHUNKS
        );

        assertEquals(new AnnotationPoint(-16, 32), rectangle.min());
        assertEquals(new AnnotationPoint(32, 64), rectangle.max());
    }

    @Test
    void blockSizesLandOnBlockBorders() {
        final RectangleAnnotationGeometry rectangle = RectangleAnnotationGeometry.sized(
            new AnnotationPoint(100.9, -0.2), 50, 20, RectangleSizeUnit.BLOCKS
        );

        assertEquals(new AnnotationPoint(100, -1), rectangle.min());
        assertEquals(new AnnotationPoint(150, 19), rectangle.max());
    }

    @Test
    void eachEdgeMeasuresExactlyTheTypedSize() {
        for (final RectangleSizeUnit unit : RectangleSizeUnit.values()) {
            final RectangleAnnotationGeometry rectangle = RectangleAnnotationGeometry.sized(
                new AnnotationPoint(0, 0), 7, 5, unit
            );
            final double cell = unit.blocksPerCell();

            assertEquals(7 * cell, rectangle.max().x() - rectangle.min().x());
            assertEquals(5 * cell, rectangle.max().z() - rectangle.min().z());
        }
    }

    @Test
    void rejectsEmptySizes() {
        final AnnotationPoint anchor = new AnnotationPoint(0, 0);

        assertThrows(
            IllegalArgumentException.class,
            () -> RectangleAnnotationGeometry.sized(anchor, 0, 1, RectangleSizeUnit.CHUNKS)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> RectangleAnnotationGeometry.sized(anchor, 1, -3, RectangleSizeUnit.BLOCKS)
        );
    }
}
