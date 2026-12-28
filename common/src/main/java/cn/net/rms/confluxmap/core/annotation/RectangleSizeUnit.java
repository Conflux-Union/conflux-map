package cn.net.rms.confluxmap.core.annotation;

/** What one cell of a typed rectangle size counts: single blocks, or whole 16x16 chunks. */
public enum RectangleSizeUnit {
    BLOCKS(1),
    CHUNKS(16);

    private final int blocksPerCell;

    RectangleSizeUnit(final int blocksPerCell) {
        this.blocksPerCell = blocksPerCell;
    }

    public int blocksPerCell() {
        return blocksPerCell;
    }
}
