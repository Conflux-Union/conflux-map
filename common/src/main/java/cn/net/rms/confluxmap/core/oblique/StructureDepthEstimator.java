package cn.net.rms.confluxmap.core.oblique;

import cn.net.rms.confluxmap.core.predict.StructureIndex;

/**
 * Provides depth-pin metadata for {@link StructureIndex.StructureType} in 2.5D mode (Section 6).
 *
 * <p>Because {@link StructureIndex.Marker} currently stores {@code (blockX, blockZ, variant)}
 * without a server-verified Y coordinate, subterranean and submerged structures render a vertical
 * dashed {@link Confidence#ESTIMATED} depth pin anchored at the ground surface down to their
 * typical generation depth range. When future server protocols supply exact verified Y, callers
 * switch to {@link Confidence#VERIFIED} solid pins seamlessly.
 */
public final class StructureDepthEstimator {
    public enum Confidence {
        SURFACE,
        ESTIMATED,
        VERIFIED
    }

    public record DepthPin(
        boolean subterranean,
        int minY,
        int maxY,
        int typicalY,
        Confidence confidence
    ) {
        public String rangeLabel() {
            return "Y " + minY + ".." + maxY;
        }
    }

    private static final DepthPin SURFACE_DEFAULT = new DepthPin(false, 63, 128, 64, Confidence.SURFACE);

    private StructureDepthEstimator() {
    }

    public static DepthPin estimate(final StructureIndex.StructureType type) {
        if (type == null) {
            return SURFACE_DEFAULT;
        }
        switch (type) {
            case ANCIENT_CITY:
                return new DepthPin(true, -52, -32, -51, Confidence.ESTIMATED);
            case TRIAL_CHAMBERS:
                return new DepthPin(true, -40, -10, -20, Confidence.ESTIMATED);
            case STRONGHOLD:
                return new DepthPin(true, -32, 32, 0, Confidence.ESTIMATED);
            case MINESHAFT:
                return new DepthPin(true, -48, 48, 16, Confidence.ESTIMATED);
            case OCEAN_MONUMENT:
                return new DepthPin(true, 39, 61, 48, Confidence.ESTIMATED);
            case OCEAN_RUIN:
                return new DepthPin(true, 36, 58, 46, Confidence.ESTIMATED);
            case BURIED_TREASURE:
                return new DepthPin(true, 50, 62, 56, Confidence.ESTIMATED);
            case TRAIL_RUINS:
                return new DepthPin(true, 44, 62, 54, Confidence.ESTIMATED);
            case NETHER_FOSSIL:
                return new DepthPin(true, 32, 96, 48, Confidence.ESTIMATED);
            default:
                return SURFACE_DEFAULT;
        }
    }
}
