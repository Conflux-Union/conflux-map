package cn.net.rms.confluxmap.mc.ui.screen;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.core.annotation.AnnotationProjection;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.MapLayer;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner;
import cn.net.rms.confluxmap.core.navigation.TravelNode;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderEntry;
import cn.net.rms.confluxmap.core.waypoint.WaypointVerticalRelation;
import cn.net.rms.confluxmap.mc.ui.AnnotationRenderer;
import cn.net.rms.confluxmap.mc.ui.GuiDraw;
import cn.net.rms.confluxmap.mc.ui.WaypointMarkerRenderer;
import java.util.function.Predicate;
import net.minecraft.client.font.TextRenderer;

/**
 * Fullscreen map renderer for active navigation route legs and recorded travel nodes.
 * Route segments are clipped to the screen viewport before dashing so long routes stay
 * crisp at any zoom level without exceeding fixed point caps.
 */
final class MapNavigationOverlay {
    static final int NEXT_COLOR = 0xFF55FFAA;
    static final int PORTAL_COLOR = 0xFFAA66DD;
    static final int HOLE_COLOR = 0xFF55BBAA;
    private static final int ACTIVE_LEG_COLOR = 0xEE55FFAA;
    private static final int FUTURE_LEG_COLOR = 0xBB55DDFF;
    private static final float ACTIVE_STROKE_WIDTH = 2.5f;
    private static final float FUTURE_STROKE_WIDTH = 2.0f;
    private static final double DASH_LENGTH_PX = 8.0;
    private static final double GAP_LENGTH_PX = 5.0;
    private static final float OTHER_LAYER_ALPHA = 0.42f;
    private static final double VIEWPORT_MARGIN_PX = 8.0;

    private MapNavigationOverlay() {
    }

    /** Shared icon entry used by both the fullscreen map overlay and {@link TravelNodeListScreen}. */
    static WaypointRenderEntry nodeMarker(final TravelNode node, final String label, final boolean isNext) {
        final boolean portal = node.kind() == TravelNode.Kind.PORTAL;
        final int color = isNext ? NEXT_COLOR : portal ? PORTAL_COLOR : HOLE_COLOR;
        return new WaypointRenderEntry(
            node.id(),
            label,
            node.dimension(),
            node.x(),
            node.y(),
            node.z(),
            color,
            "",
            portal ? "◇" : "↕",
            Waypoint.Type.NORMAL,
            WaypointRenderEntry.Source.LOCAL,
            false
        );
    }

    static void draw(
        final GuiDraw draw,
        final int mouseX,
        final int mouseY,
        final MapFrameContext frame,
        final TextRenderer font,
        final boolean waypointsAllowed,
        final Predicate<MapOverlayBounds> uiBlocked
    ) {
        if (!frame.targetAccess().viewingLiveWorld() || !waypointsAllowed) {
            return;
        }
        final var nav = ConfluxMapClient.get().navigation();
        final DimensionId viewed = frame.viewSession().dimension();
        final MapLayer viewedLayer = frame.viewLayer();
        final MapProjection projection = frame.projection();
        final int viewportWidth = frame.viewportWidth();
        final int viewportHeight = frame.viewportHeight();

        final var legs = nav.activeRoute();
        for (int i = 0; i < legs.size(); i++) {
            final var leg = legs.get(i);
            if (!viewed.equals(leg.dimension())) {
                continue;
            }
            final double fromY = FullscreenMapScreen.isDrapedProjection(projection)
                ? frame.groundYOrRef(leg.fromX(), leg.fromZ())
                : projection.centerY();
            final double toY = FullscreenMapScreen.isDrapedProjection(projection)
                ? frame.groundYOrRef(leg.toX(), leg.toZ())
                : projection.centerY();
            final MapProjection.ScreenPoint p0 = projection.project(leg.fromX(), fromY, leg.fromZ());
            final MapProjection.ScreenPoint p1 = projection.project(leg.toX(), toY, leg.toZ());
            final double x0 = p0.x();
            final double y0 = p0.y();
            final double x1 = p1.x();
            final double y1 = p1.y();
            final double[] clipped = clipSegment(
                x0, y0, x1, y1,
                -VIEWPORT_MARGIN_PX, -VIEWPORT_MARGIN_PX,
                viewportWidth + VIEWPORT_MARGIN_PX, viewportHeight + VIEWPORT_MARGIN_PX
            );
            if (clipped == null) {
                continue;
            }
            final boolean sameLayer = layerMatchesView(leg.layer(), viewedLayer);
            final int baseColor = i == 0 ? ACTIVE_LEG_COLOR : FUTURE_LEG_COLOR;
            final int color = sameLayer ? baseColor : Argb.scaleAlpha(baseColor, OTHER_LAYER_ALPHA);
            final float strokeWidth = i == 0 ? ACTIVE_STROKE_WIDTH : FUTURE_STROKE_WIDTH;
            drawDashedSegment(draw, clipped[0], clipped[1], clipped[2], clipped[3], strokeWidth, color);
        }

        final var nodes = nav.store().network().nodes().values();
        if (nodes.isEmpty()) {
            return;
        }
        final var nextStop = nav.nextStop();
        for (final var node : nodes) {
            if (!viewed.equals(node.dimension())) {
                continue;
            }
            final MapProjection.ScreenPoint at = projection.project(
                node.x() + 0.5, node.y(), node.z() + 0.5
            );
            final float sx = at.x();
            final float sy = at.y();
            if (sx < -16f || sx > viewportWidth + 16f || sy < -16f || sy > viewportHeight + 16f) {
                continue;
            }
            final boolean isNext = nextStop != null && nextStop.id().equals(node.id());
            final float radius = isNext ? 7f : 6f;
            if (uiBlocked.test(new MapOverlayBounds(sx - radius, sy - radius, sx + radius, sy + radius))) {
                continue;
            }
            final boolean hovered = Math.hypot(mouseX - sx, mouseY - sy) <= 9.0;
            final boolean sameLayer = nodeMatchesView(node, viewedLayer);
            final float alpha = (isNext || hovered || sameLayer) ? 1f : OTHER_LAYER_ALPHA;
            final var entry = nodeMarker(node, node.name(), isNext);
            WaypointMarkerRenderer.draw(
                draw, font, entry, sx, sy,
                radius, alpha, hovered || isNext, WaypointVerticalRelation.NONE
            );
            if (hovered || isNext || (sameLayer && frame.scale() <= FullscreenMapScreen.NAME_LABEL_MAX_SCALE)) {
                final String label = node.name();
                final int lw = font.getWidth(label);
                final float labelX = sx - lw / 2f;
                final float labelY = sy + 8f;
                final MapOverlayBounds labelBounds = MapOverlayBounds.text(
                    labelX, labelY, lw, font.fontHeight
                );
                if (!uiBlocked.test(labelBounds)) {
                    final int labelColor = isNext ? NEXT_COLOR : 0xFFE6E6E6;
                    draw.drawTextWithShadow(
                        font, label, (int) labelX, (int) labelY,
                        alpha < 1f ? Argb.scaleAlpha(labelColor, alpha) : labelColor
                    );
                }
            }
        }
    }

    private static void drawDashedSegment(
        final GuiDraw draw,
        final double x0,
        final double y0,
        final double x1,
        final double y1,
        final float strokeWidth,
        final int color
    ) {
        final double dx = x1 - x0;
        final double dy = y1 - y0;
        final double length = Math.hypot(dx, dy);
        if (length < 1.0) {
            return;
        }
        final double ux = dx / length;
        final double uy = dy / length;
        final double stride = DASH_LENGTH_PX + GAP_LENGTH_PX;
        for (double dist = 0.0; dist < length; dist += stride) {
            final double endDist = Math.min(length, dist + DASH_LENGTH_PX);
            AnnotationRenderer.stroke(
                draw.matrices(),
                new AnnotationProjection.ScreenPoint(x0 + ux * dist, y0 + uy * dist),
                new AnnotationProjection.ScreenPoint(x0 + ux * endDist, y0 + uy * endDist),
                strokeWidth,
                color
            );
        }
    }

    static boolean layerMatchesView(final RoutePlanner.Layer legLayer, final MapLayer viewedLayer) {
        if (legLayer == RoutePlanner.Layer.OVERWORLD) {
            return true;
        }
        if (viewedLayer.equals(MapLayer.NETHER_CEILING)) {
            return legLayer == RoutePlanner.Layer.ROOF;
        }
        if (viewedLayer.type().isNetherFloor()) {
            return legLayer == RoutePlanner.Layer.LOWER;
        }
        return true;
    }

    private static boolean nodeMatchesView(final TravelNode node, final MapLayer viewedLayer) {
        if (node.kind() == TravelNode.Kind.HOLE || !DimensionId.NETHER.equals(node.dimension())) {
            return true;
        }
        return layerMatchesView(RoutePlanner.Layer.at(node.dimension(), node.y()), viewedLayer);
    }

    /** Liang-Barsky clip of a 2D line segment against an axis-aligned rectangle; returns null if disjoint. */
    static double[] clipSegment(
        final double x0,
        final double y0,
        final double x1,
        final double y1,
        final double minX,
        final double minY,
        final double maxX,
        final double maxY
    ) {
        final double dx = x1 - x0;
        final double dy = y1 - y0;
        final double[] p = {-dx, dx, -dy, dy};
        final double[] q = {x0 - minX, maxX - x0, y0 - minY, maxY - y0};
        double t0 = 0.0;
        double t1 = 1.0;
        for (int i = 0; i < 4; i++) {
            if (p[i] == 0.0) {
                if (q[i] < 0.0) {
                    return null;
                }
            } else {
                final double t = q[i] / p[i];
                if (p[i] < 0.0) {
                    if (t > t1) return null;
                    if (t > t0) t0 = t;
                } else {
                    if (t < t0) return null;
                    if (t < t1) t1 = t;
                }
            }
        }
        return new double[] {
            x0 + t0 * dx,
            y0 + t0 * dy,
            x0 + t1 * dx,
            y0 + t1 * dy
        };
    }
}
