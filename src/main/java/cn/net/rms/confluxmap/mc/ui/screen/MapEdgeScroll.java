package cn.net.rms.confluxmap.mc.ui.screen;

import java.util.List;
import java.util.function.Consumer;

/**
 * Edge-scrolling controller for the fullscreen map.
 *
 * <p>Pans the map continuously when the cursor enters a viewport-proportional trigger band along
 * the screen edges, while suppressing motion whenever the cursor is inside or within a
 * scale-aware safe zone around any UI exclusion rectangle (existing toolbar/selector buttons,
 * compass, timeline bar, or future edge-mounted elements such as starred waypoints).
 */
final class MapEdgeScroll {
    /** Fraction of the shorter viewport dimension used for the edge trigger band. */
    private static final double EDGE_BAND_RATIO = 0.03;
    private static final double MIN_EDGE_BAND_PX = 6.0;
    private static final double MAX_EDGE_BAND_PX = 32.0;
    private static final double MAX_EDGE_BAND_VIEWPORT_RATIO = 0.12;

    /**
     * Fraction of the shorter viewport dimension used for the safe-zone padding around UI
     * elements. The minimum (6 GUI px) matches {@link FullscreenMapScreen#MARGIN} so edge-anchored
     * controls always bridge the gap to the screen border regardless of Minecraft GUI scale.
     */
    private static final double SAFE_ZONE_RATIO = 0.025;
    private static final double MIN_SAFE_ZONE_PADDING_PX = 6.0;
    private static final double MAX_SAFE_ZONE_PADDING_PX = 24.0;

    /** Speed scales with viewport size so screen traversal feels consistent across GUI scales. */
    private static final double SPEED_VIEWPORT_RATIO = 0.55;
    private static final double MIN_PIXELS_PER_SECOND = 180.0;
    private static final double MAX_PIXELS_PER_SECOND = 520.0;
    /** Minimum speed multiplier at the inner boundary of the edge band, ramping to 1.0 at the border. */
    private static final double MIN_SPEED_FACTOR = 0.25;
    private static final double MAX_FRAME_DELTA_SECONDS = 0.05;

    private boolean active;
    private long lastFrameNs;

    /**
     * Rectangular UI exclusion region in GUI-scaled screen coordinates.
     *
     * @param extraPadding optional minimum padding (in GUI pixels) requested by this element;
     *                     the effective safe-zone padding is {@code max(defaultPadding, extraPadding)}.
     */
    record ExclusionRect(double left, double top, double right, double bottom, double extraPadding) {
        ExclusionRect(final double left, final double top, final double right, final double bottom) {
            this(left, top, right, bottom, 0.0);
        }

        boolean isEmpty() {
            return right <= left || bottom <= top;
        }

        boolean containsWithPadding(final double x, final double y, final double defaultPadding) {
            if (isEmpty()) {
                return false;
            }
            final double pad = Math.max(0.0, Math.max(defaultPadding, extraPadding));
            return x >= left - pad && x <= right + pad
                && y >= top - pad && y <= bottom + pad;
        }
    }

    /**
     * Extension hook for edge-mounted UI overlays (e.g. future starred-waypoint docks along
     * screen edges) to register dynamic safe zones without coupling to {@link MapEdgeScroll}.
     */
    @FunctionalInterface
    interface ExclusionZoneProvider {
        void collectExclusions(Consumer<ExclusionRect> sink);
    }

    record Motion(double x, double z) {}

    /** Edge trigger band thickness in GUI pixels, adapted to viewport size / GUI scale. */
    static double edgeBand(final int viewportWidth, final int viewportHeight) {
        final int minDim = Math.min(viewportWidth, viewportHeight);
        if (minDim <= 0) {
            return 0.0;
        }
        final double maxAllowed = Math.min(MAX_EDGE_BAND_PX, minDim * MAX_EDGE_BAND_VIEWPORT_RATIO);
        final double proportional = minDim * EDGE_BAND_RATIO;
        return Math.max(Math.min(MIN_EDGE_BAND_PX, maxAllowed), Math.min(proportional, maxAllowed));
    }

    /** Default safe-zone padding around UI buttons/elements in GUI pixels, adapted to GUI scale. */
    static double safeZonePadding(final int viewportWidth, final int viewportHeight) {
        final int minDim = Math.min(viewportWidth, viewportHeight);
        if (minDim <= 0) {
            return 0.0;
        }
        final double proportional = minDim * SAFE_ZONE_RATIO;
        return Math.max(MIN_SAFE_ZONE_PADDING_PX, Math.min(MAX_SAFE_ZONE_PADDING_PX, proportional));
    }

    /** Peak edge-scroll speed in GUI pixels per second, adapted to viewport size / GUI scale. */
    static double maxPixelsPerSecond(final int viewportWidth, final int viewportHeight) {
        final int minDim = Math.min(viewportWidth, viewportHeight);
        if (minDim <= 0) {
            return 0.0;
        }
        return Math.max(
            MIN_PIXELS_PER_SECOND,
            Math.min(MAX_PIXELS_PER_SECOND, minDim * SPEED_VIEWPORT_RATIO)
        );
    }

    void reset() {
        active = false;
    }

    /**
     * Evaluates edge scrolling for one frame and returns the screen-space pan delta in GUI pixels,
     * or {@code null} when scrolling is inactive, suppressed by an exclusion safe zone, or arming
     * on the first frame inside an edge band.
     */
    Motion advance(
        final double mouseX,
        final double mouseY,
        final int viewportWidth,
        final int viewportHeight,
        final List<ExclusionRect> exclusions,
        final long nowNs
    ) {
        if (viewportWidth <= 0 || viewportHeight <= 0) {
            reset();
            return null;
        }
        if (mouseX < 0 || mouseY < 0 || mouseX >= viewportWidth || mouseY >= viewportHeight) {
            reset();
            return null;
        }

        final double band = edgeBand(viewportWidth, viewportHeight);
        if (band <= 0.0) {
            reset();
            return null;
        }

        final double distLeft = mouseX;
        final double distRight = (viewportWidth - 1) - mouseX;
        final double distTop = mouseY;
        final double distBottom = (viewportHeight - 1) - mouseY;

        double vx = 0.0;
        if (distLeft < band) {
            vx -= speedFactor(distLeft, band);
        }
        if (distRight < band) {
            vx += speedFactor(distRight, band);
        }

        double vz = 0.0;
        if (distTop < band) {
            vz -= speedFactor(distTop, band);
        }
        if (distBottom < band) {
            vz += speedFactor(distBottom, band);
        }

        if (vx == 0.0 && vz == 0.0) {
            reset();
            return null;
        }

        if (exclusions != null && !exclusions.isEmpty()) {
            final double defaultPadding = safeZonePadding(viewportWidth, viewportHeight);
            for (final ExclusionRect rect : exclusions) {
                if (rect != null && rect.containsWithPadding(mouseX, mouseY, defaultPadding)) {
                    reset();
                    return null;
                }
            }
        }

        if (!active) {
            active = true;
            lastFrameNs = nowNs;
            return null;
        }

        final double seconds = Math.max(
            0.0, Math.min(MAX_FRAME_DELTA_SECONDS, (nowNs - lastFrameNs) * 1e-9)
        );
        lastFrameNs = nowNs;
        if (seconds <= 0.0) {
            return null;
        }

        final double mag = Math.hypot(vx, vz);
        if (mag > 1.0) {
            vx /= mag;
            vz /= mag;
        }

        final double speed = maxPixelsPerSecond(viewportWidth, viewportHeight);
        return new Motion(vx * speed * seconds, vz * speed * seconds);
    }

    private static double speedFactor(final double distanceFromEdge, final double band) {
        final double clamped = Math.max(0.0, Math.min(band, distanceFromEdge));
        final double depth = 1.0 - (clamped / band);
        return MIN_SPEED_FACTOR + (1.0 - MIN_SPEED_FACTOR) * depth;
    }
}
