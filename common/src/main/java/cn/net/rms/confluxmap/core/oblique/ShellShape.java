package cn.net.rms.confluxmap.core.oblique;

/**
 * Whitelisted vanilla block shapes encoded in {@link ChunkShell} nodes (Section 2.2).
 * All height/thickness fields in {@code meta} use {@code value - 1} (4 bits {@code 0..15}
 * mapping strictly to {@code 1..16} sixteenths of a block).
 */
public enum ShellShape {
    FULL_CUBE(0),
    SLAB_BOTTOM(1),
    SLAB_TOP(2),
    STAIRS(3),
    SNOW_LAYER(4),
    FENCE_POST(5),
    WALL(6),
    CROSS_PLANT(7),
    DECOR_SMALL(8),
    FLUID_SURFACE(9),
    THIN_COVER(10);

    public static final int MAX_ORDINAL = 10;

    // Stair shapes (bits 3..5 of STAIRS meta)
    public static final int STAIR_STRAIGHT = 0;
    public static final int STAIR_INNER_LEFT = 1;
    public static final int STAIR_INNER_RIGHT = 2;
    public static final int STAIR_OUTER_LEFT = 3;
    public static final int STAIR_OUTER_RIGHT = 4;

    // Horizontal facing (0=N, 1=E, 2=S, 3=W)
    public static final int FACE_NORTH = 0;
    public static final int FACE_EAST = 1;
    public static final int FACE_SOUTH = 2;
    public static final int FACE_WEST = 3;

    // FENCE_POST subtypes (bits 4..6)
    public static final int FENCE_WOOD = 0;
    public static final int FENCE_IRON_BARS = 1;
    public static final int FENCE_GLASS_PANE = 2;
    public static final int FENCE_CHAIN = 3;

    // WALL arm heights (2 bits per direction)
    public static final int WALL_NONE = 0;
    public static final int WALL_LOW = 1;
    public static final int WALL_TALL = 2;

    // DECOR_SMALL subtypes (bits 0..2)
    public static final int DECOR_TORCH = 0;
    public static final int DECOR_HANGING_LANTERN = 1;
    public static final int DECOR_STANDING_LANTERN = 2;
    public static final int DECOR_CHEST = 3;
    public static final int DECOR_SMALL_FALLBACK = 4;

    // THIN_COVER attachment bits (bits 0..5)
    public static final int COVER_UP = 1 << 0;
    public static final int COVER_DOWN = 1 << 1;
    public static final int COVER_NORTH = 1 << 2;
    public static final int COVER_EAST = 1 << 3;
    public static final int COVER_SOUTH = 1 << 4;
    public static final int COVER_WEST = 1 << 5;

    private static final ShellShape[] BY_ID = values();

    private final byte id;

    ShellShape(final int id) {
        this.id = (byte) id;
    }

    public byte id() {
        return id;
    }

    public static ShellShape byId(final int id) {
        if (id < 0 || id >= BY_ID.length) {
            throw new IllegalArgumentException("Invalid ShellShape id: " + id);
        }
        return BY_ID[id];
    }

    public static short fullCubeMeta(final int axis) {
        return (short) (axis & 0x3);
    }

    public static short slabBottomMeta(final int heightSixteenths) {
        return (short) (clamp16(heightSixteenths) - 1);
    }

    public static short slabTopMeta(final int thicknessSixteenths) {
        return (short) (clamp16(thicknessSixteenths) - 1);
    }

    public static short stairsMeta(final int facing, final boolean topHalf, final int stairShape) {
        return (short) ((facing & 0x3) | (topHalf ? 0x4 : 0) | ((stairShape & 0x7) << 3));
    }

    public static short snowLayerMeta(final int heightSixteenths) {
        return (short) (clamp16(heightSixteenths) - 1);
    }

    public static short fenceMeta(
        final boolean north,
        final boolean east,
        final boolean south,
        final boolean west,
        final int subtype
    ) {
        int mask = 0;
        if (north) mask |= 1 << 0;
        if (east) mask |= 1 << 1;
        if (south) mask |= 1 << 2;
        if (west) mask |= 1 << 3;
        return (short) (mask | ((subtype & 0x7) << 4));
    }

    public static short wallMeta(
        final int north,
        final int east,
        final int south,
        final int west,
        final boolean up
    ) {
        return (short) ((north & 0x3)
            | ((east & 0x3) << 2)
            | ((south & 0x3) << 4)
            | ((west & 0x3) << 6)
            | (up ? (1 << 8) : 0));
    }

    public static short crossPlantMeta(final int heightSixteenths, final boolean upperHalf) {
        return (short) ((clamp16(heightSixteenths) - 1) | (upperHalf ? (1 << 4) : 0));
    }

    public static short decorSmallMeta(
        final int subtype,
        final boolean wallMounted,
        final int facing,
        final int heightSixteenths
    ) {
        return (short) ((subtype & 0x7)
            | (wallMounted ? (1 << 3) : 0)
            | ((facing & 0x3) << 4)
            | ((clamp16(heightSixteenths) - 1) << 6));
    }

    public static short fluidSurfaceMeta(
        final int heightSixteenths,
        final boolean falling,
        final int depthBucket
    ) {
        final int clampedBucket = Math.max(0, Math.min(15, depthBucket));
        return (short) ((clamp16(heightSixteenths) - 1)
            | (falling ? (1 << 4) : 0)
            | (clampedBucket << 5));
    }

    public static int fluidDepthBucket(final int meta) {
        return (meta >>> 5) & 0xF;
    }

    public static int fluidHeightSixteenths(final int meta) {
        return (meta & 0xF) + 1;
    }

    public static short thinCoverMeta(final int faceMask, final int subtype) {
        return (short) ((faceMask & 0x3F) | ((subtype & 0xF) << 6));
    }

    private static int clamp16(final int sixteenths) {
        return Math.max(1, Math.min(16, sixteenths));
    }
}
