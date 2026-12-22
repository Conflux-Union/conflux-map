package cn.net.rms.confluxmap.core.util;

/**
 * Single source of truth for the world ↔ screen projection every fullscreen overlay consumes,
 * so they stay mathematically aligned at any zoom scale.
 */
public final class MapProjection {
    public record ScreenPoint(float x, float y) {
    }

    public record WorldPoint(double x, double z) {
    }

    public record WorldBlockBounds(int minX, int maxX, int minZ, int maxZ) {
    }

    private final double centerX;
    private final double centerZ;
    private final double screenCenterX;
    private final double screenCenterY;
    private final double viewportWidth;
    private final double viewportHeight;
    private final double blocksPerPixel;
    private final double pxPerUnit;

    private MapProjection(
        final double centerX,
        final double centerZ,
        final double screenCenterX,
        final double screenCenterY,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        if (!Double.isFinite(viewportWidth) || viewportWidth < 0.0
            || !Double.isFinite(viewportHeight) || viewportHeight < 0.0) {
            throw new IllegalArgumentException("viewport dimensions must be finite and non-negative");
        }
        if (!Double.isFinite(blocksPerPixel) || blocksPerPixel <= 0.0) {
            throw new IllegalArgumentException("blocksPerPixel must be finite and positive");
        }
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.screenCenterX = screenCenterX;
        this.screenCenterY = screenCenterY;
        this.viewportWidth = viewportWidth;
        this.viewportHeight = viewportHeight;
        this.blocksPerPixel = blocksPerPixel;
        this.pxPerUnit = 1.0 / blocksPerPixel;
    }

    public static MapProjection world2d(
        final double centerX,
        final double centerZ,
        final double viewportWidth,
        final double viewportHeight,
        final double blocksPerPixel
    ) {
        return new MapProjection(
            centerX, centerZ, viewportWidth * 0.5, viewportHeight * 0.5, viewportWidth, viewportHeight, blocksPerPixel
        );
    }

    public double centerX() { return centerX; }
    public double centerZ() { return centerZ; }
    public double screenCenterX() { return screenCenterX; }
    public double screenCenterY() { return screenCenterY; }
    public double viewportWidth() { return viewportWidth; }
    public double viewportHeight() { return viewportHeight; }
    public double blocksPerPixel() { return blocksPerPixel; }
    public double pxPerUnit() { return pxPerUnit; }

    /** Projects world point {@code (wx, wz)} to screen pixels. */
    public ScreenPoint project(final double wx, final double wz) {
        return new ScreenPoint(
            (float) (screenCenterX + (wx - centerX) * pxPerUnit),
            (float) (screenCenterY + (wz - centerZ) * pxPerUnit)
        );
    }

    /** Unprojects screen pixel {@code (screenX, screenY)} to a world point. */
    public WorldPoint screenToWorld(final double screenX, final double screenY) {
        return new WorldPoint(
            centerX + (screenX - screenCenterX) * blocksPerPixel,
            centerZ + (screenY - screenCenterY) * blocksPerPixel
        );
    }

    /**
     * Converts a screen-space pan offset {@code (screenDeltaX, screenDeltaY)} (where positive
     * moves the viewport right/down in screen space) into world {@code (dCenterX, dCenterZ)}.
     */
    public WorldPoint screenPanToWorldDelta(final double screenDeltaX, final double screenDeltaY) {
        return new WorldPoint(screenDeltaX * blocksPerPixel, screenDeltaY * blocksPerPixel);
    }

    /**
     * Cursor-anchored zoom: computes the new {@code (centerX, centerZ)} keeping the world
     * point currently under {@code (mouseX, mouseY)} pinned on screen when scale changes from
     * {@code blocksPerPixel} to {@code newScale}.
     */
    public WorldPoint zoomAnchoredCenter(
        final double mouseX,
        final double mouseY,
        final double anchorCenterX,
        final double anchorCenterY,
        final double newScale
    ) {
        if (!Double.isFinite(newScale) || newScale <= 0.0) {
            throw new IllegalArgumentException("newScale must be finite and positive");
        }
        final double deltaScale = blocksPerPixel - newScale;
        final double shiftScreenU = (mouseX - anchorCenterX) * deltaScale;
        final double shiftScreenV = (mouseY - anchorCenterY) * deltaScale;
        return new WorldPoint(centerX + shiftScreenU, centerZ + shiftScreenV);
    }

    /** Conservative world-space block bounds visible on screen. Used for overlay culling. */
    public WorldBlockBounds visibleWorldBlockBounds() {
        final int minX = (int) Math.floor(centerX - screenCenterX * blocksPerPixel);
        final int maxX = (int) Math.ceil(centerX + (viewportWidth - screenCenterX) * blocksPerPixel);
        final int minZ = (int) Math.floor(centerZ - screenCenterY * blocksPerPixel);
        final int maxZ = (int) Math.ceil(centerZ + (viewportHeight - screenCenterY) * blocksPerPixel);
        return new WorldBlockBounds(minX, maxX, minZ, maxZ);
    }
}
