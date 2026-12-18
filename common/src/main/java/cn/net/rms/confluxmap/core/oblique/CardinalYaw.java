package cn.net.rms.confluxmap.core.oblique;

/** Four cardinal 90-degree rotations supported by 0.2.0 Lite Mode (Section 5.2). */
public enum CardinalYaw {
    NORTH(0),
    EAST(1),
    SOUTH(2),
    WEST(3);

    private static final CardinalYaw[] VALUES = values();
    private final int index;

    CardinalYaw(final int index) {
        this.index = index;
    }

    public int index() {
        return index;
    }

    public CardinalYaw rotateCW() {
        return VALUES[(index + 1) & 3];
    }

    public CardinalYaw rotateCCW() {
        return VALUES[(index + 3) & 3];
    }

    /** Transforms world X, Z into view-aligned {@code rx}. */
    public float worldToRx(final float wx, final float wz) {
        switch (this) {
            case NORTH: return wx;
            case EAST:  return -wz;
            case SOUTH: return -wx;
            case WEST:  return wz;
            default:    throw new IllegalStateException();
        }
    }

    /** Transforms world X, Z into view-aligned {@code rz} (+rz is closer to viewer). */
    public float worldToRz(final float wx, final float wz) {
        switch (this) {
            case NORTH: return wz;
            case EAST:  return wx;
            case SOUTH: return -wz;
            case WEST:  return -wx;
            default:    throw new IllegalStateException();
        }
    }

    /** Inverse transform: view-aligned {@code (rx, rz)} back to world X. */
    public float viewToWorldX(final float rx, final float rz) {
        switch (this) {
            case NORTH: return rx;
            case EAST:  return rz;
            case SOUTH: return -rx;
            case WEST:  return -rz;
            default:    throw new IllegalStateException();
        }
    }

    /** Inverse transform: view-aligned {@code (rx, rz)} back to world Z. */
    public float viewToWorldZ(final float rx, final float rz) {
        switch (this) {
            case NORTH: return rz;
            case EAST:  return -rx;
            case SOUTH: return -rz;
            case WEST:  return rx;
            default:    throw new IllegalStateException();
        }
    }

    /** Double-precision world -> view {@code rx} (safe up to the ±30M world border). */
    public double worldToRx(final double wx, final double wz) {
        switch (this) {
            case NORTH: return wx;
            case EAST:  return -wz;
            case SOUTH: return -wx;
            case WEST:  return wz;
            default:    throw new IllegalStateException();
        }
    }

    /** Double-precision world -> view {@code rz} (+rz is closer to viewer). */
    public double worldToRz(final double wx, final double wz) {
        switch (this) {
            case NORTH: return wz;
            case EAST:  return wx;
            case SOUTH: return -wz;
            case WEST:  return -wx;
            default:    throw new IllegalStateException();
        }
    }

    /** Double-precision inverse view {@code (rx, rz)} -> world X. */
    public double viewToWorldX(final double rx, final double rz) {
        switch (this) {
            case NORTH: return rx;
            case EAST:  return rz;
            case SOUTH: return -rx;
            case WEST:  return -rz;
            default:    throw new IllegalStateException();
        }
    }

    /** Double-precision inverse view {@code (rx, rz)} -> world Z. */
    public double viewToWorldZ(final double rx, final double rz) {
        switch (this) {
            case NORTH: return rz;
            case EAST:  return -rx;
            case SOUTH: return -rz;
            case WEST:  return rx;
            default:    throw new IllegalStateException();
        }
    }

    /** Clockwise screen-space yaw offset in degrees relative to North-up (0, 90, 180, 270). */
    public float screenRotationDegrees() {
        return index * 90.0f;
    }

    /** Compact cardinal label (N / E / S / W). */
    public String shortLabel() {
        switch (this) {
            case NORTH: return "N";
            case EAST:  return "E";
            case SOUTH: return "S";
            case WEST:  return "W";
            default:    throw new IllegalStateException();
        }
    }
}
