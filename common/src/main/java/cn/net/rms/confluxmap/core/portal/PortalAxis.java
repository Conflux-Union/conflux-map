package cn.net.rms.confluxmap.core.portal;

/**
 * Horizontal plane orientation of a chunk-local portal fragment.
 *
 * <p>A vanilla {@link PortalKind#NETHER_PORTAL} lies in a single vertical plane
 * (either along {@link #X} with fixed Z, or along {@link #Z} with fixed X) and
 * can only continue across chunk boundaries along that same axis. End portals,
 * end gateways, and legacy point-only markers use {@link #ANY}, allowing
 * cardinal continuation along both horizontal axes.
 */
public enum PortalAxis {
    ANY(null, true, true),
    X("x", true, false),
    Z("z", false, true);

    private final String id;
    private final boolean crossesX;
    private final boolean crossesZ;

    PortalAxis(final String id, final boolean crossesX, final boolean crossesZ) {
        this.id = id;
        this.crossesX = crossesX;
        this.crossesZ = crossesZ;
    }

    /** Serialized JSON tag, or null for the default {@link #ANY}. */
    public String id() {
        return id;
    }

    /** Whether a portal fragment with this axis can continue across an X chunk border. */
    public boolean crossesX() {
        return crossesX;
    }

    /** Whether a portal fragment with this axis can continue across a Z chunk border. */
    public boolean crossesZ() {
        return crossesZ;
    }

    /** Parses a JSON axis tag; null or unrecognized values fall back to {@link #ANY}. */
    public static PortalAxis parse(final String value) {
        if ("x".equals(value)) {
            return X;
        }
        if ("z".equals(value)) {
            return Z;
        }
        return ANY;
    }
}
