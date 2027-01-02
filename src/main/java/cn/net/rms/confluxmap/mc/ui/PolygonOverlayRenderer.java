package cn.net.rms.confluxmap.mc.ui;

import cn.net.rms.confluxmap.bridge.PlayerView;
import cn.net.rms.confluxmap.core.api.PolygonOverlayService;
import cn.net.rms.confluxmap.core.api.PolygonOverlayService.CompiledPolygon;
import cn.net.rms.confluxmap.core.oblique.MapProjection;
import cn.net.rms.confluxmap.core.util.Argb;
import cn.net.rms.confluxmap.mc.render.GuiShapes;
import java.util.List;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.util.math.MatrixStack;

/**
 * Batched renderer for third-party {@link PolygonOverlayService} area overlays on both
 * the fullscreen map (2D and 2.5D terrain-draped) and the minimap HUD.
 *
 * <p>All visible polygon fills and border segments submit through a single
 * {@link GuiShapes.ColorBatch}, keeping hundreds of complex polygons to one GPU draw call.
 */
public final class PolygonOverlayRenderer {
    /** Predicate rejecting label draws that collide with fullscreen UI chrome. */
    @FunctionalInterface
    public interface UiOverlapTest {
        boolean intersectsUi(float left, float top, float right, float bottom);
    }

    private static final double MIN_DRAPE_WORLD_Y = -64.0;
    private static final double MAX_DRAPE_WORLD_Y = 320.0;
    private static final int MAX_TRIANGLE_SUBDIV_DEPTH = 2;

    private PolygonOverlayRenderer() {
    }

    /**
     * Draws polygon overlays on the fullscreen map (2D top-down or 2.5D oblique draped)
     * in one batched geometry pass, followed by optional centered labels.
     */
    public static void drawFullscreen(
        final GuiDraw draw,
        final TextRenderer textRenderer,
        final List<CompiledPolygon> polygons,
        final MapProjection projection,
        final MapProjection.GroundHeightSampler groundSampler,
        final boolean drawLabels,
        final UiOverlapTest uiOverlap
    ) {
        if (polygons.isEmpty()) {
            return;
        }
        final MapProjection.WorldBlockBounds visible = projection.visibleWorldBlockBounds(
            MIN_DRAPE_WORLD_Y, MAX_DRAPE_WORLD_Y
        );
        final boolean oblique = projection.isOblique();
        final double drapeStep = Math.max(8.0, projection.blocksPerPixel() * 14.0);
        final double triEdgeLimitSq = (drapeStep * 2.0) * (drapeStep * 2.0);
        final MatrixStack matrices = draw.matrices();

        float[] projectedXY = new float[128];

        try (GuiShapes.ColorBatch batch = GuiShapes.beginColorBatch(matrices)) {
            for (final CompiledPolygon polygon : polygons) {
                if (!intersectsBounds(polygon, visible.minX(), visible.minZ(), visible.maxX(), visible.maxZ())) {
                    continue;
                }
                if (polygon.hasFill()) {
                    if (oblique) {
                        emitObliqueFill(batch, polygon, projection, groundSampler, triEdgeLimitSq);
                    } else {
                        projectedXY = emitFlatFill(batch, polygon, projection, projectedXY);
                    }
                }
                if (polygon.hasStroke()) {
                    if (oblique) {
                        emitObliqueStrokes(batch, polygon, projection, groundSampler, drapeStep);
                    } else {
                        emitFlatStrokes(batch, polygon, projection);
                    }
                }
            }
        }

        if (!drawLabels) {
            return;
        }
        final double viewW = projection.viewportWidth();
        final double viewH = projection.viewportHeight();
        for (final CompiledPolygon polygon : polygons) {
            if (polygon.label().isEmpty()
                || !intersectsBounds(polygon, visible.minX(), visible.minZ(), visible.maxX(), visible.maxZ())) {
                continue;
            }
            final double anchorY = oblique
                ? groundSampler.sampleY(polygon.labelX(), polygon.labelZ())
                : projection.centerY();
            final MapProjection.ScreenPoint anchor = projection.project(
                polygon.labelX(), anchorY, polygon.labelZ()
            );
            final int textWidth = textRenderer.getWidth(polygon.label());
            final float left = anchor.x() - textWidth * 0.5f;
            final float top = anchor.y() - textRenderer.fontHeight * 0.5f;
            if (left + textWidth < 0f || left > viewW || top + textRenderer.fontHeight < 0f || top > viewH) {
                continue;
            }
            if (uiOverlap != null && uiOverlap.intersectsUi(left, top, left + textWidth, top + textRenderer.fontHeight)) {
                continue;
            }
            final int labelColor = (polygon.strokeColorArgb() >>> 24) != 0
                ? (polygon.strokeColorArgb() | 0xFF000000)
                : (polygon.fillColorArgb() >>> 24) != 0
                    ? (polygon.fillColorArgb() | 0xFF000000)
                    : 0xFFFFFFFF;
            draw.drawTextWithShadow(textRenderer, polygon.label(), left, top, labelColor);
        }
    }

    /**
     * Draws polygon overlays into the minimap surface (inside the circle FBO or square
     * scissor region) in one batched geometry pass.
     */
    public static void drawMinimap(
        final MatrixStack matrices,
        final List<CompiledPolygon> polygons,
        final PlayerView player,
        final float centerX,
        final float centerY,
        final int contentSize,
        final float mapAngle,
        final float blocksPerPixel,
        final float alpha
    ) {
        if (polygons.isEmpty() || alpha <= 0f) {
            return;
        }
        final double halfWorldRadius = (contentSize * 0.72) * blocksPerPixel;
        final double minX = player.x() - halfWorldRadius;
        final double maxX = player.x() + halfWorldRadius;
        final double minZ = player.z() - halfWorldRadius;
        final double maxZ = player.z() + halfWorldRadius;

        final float pxPerBlock = 1f / blocksPerPixel;
        final double rad = Math.toRadians(mapAngle);
        final float cos = (float) Math.cos(rad);
        final float sin = (float) Math.sin(rad);

        float[] projectedXY = new float[128];

        try (GuiShapes.ColorBatch batch = GuiShapes.beginColorBatch(matrices)) {
            for (final CompiledPolygon polygon : polygons) {
                if (!intersectsBounds(polygon, minX, minZ, maxX, maxZ)) {
                    continue;
                }
                if (polygon.hasFill()) {
                    final int fillColor = Argb.scaleAlpha(polygon.fillColorArgb(), alpha);
                    final double[] verts = polygon.verticesXZ();
                    if (projectedXY.length < verts.length) {
                        projectedXY = new float[verts.length];
                    }
                    for (int i = 0; i < verts.length; i += 2) {
                        final float rawX = (float) ((verts[i] - player.x()) * pxPerBlock);
                        final float rawY = (float) ((verts[i + 1] - player.z()) * pxPerBlock);
                        projectedXY[i] = centerX + rawX * cos - rawY * sin;
                        projectedXY[i + 1] = centerY + rawX * sin + rawY * cos;
                    }
                    final int[] indices = polygon.triangleIndices();
                    for (int t = 0; t + 2 < indices.length; t += 3) {
                        final int i0 = indices[t] * 2;
                        final int i1 = indices[t + 1] * 2;
                        final int i2 = indices[t + 2] * 2;
                        batch.triangle(
                            projectedXY[i0], projectedXY[i0 + 1],
                            projectedXY[i1], projectedXY[i1 + 1],
                            projectedXY[i2], projectedXY[i2 + 1],
                            fillColor
                        );
                    }
                }
                if (polygon.hasStroke()) {
                    final int strokeColor = Argb.scaleAlpha(polygon.strokeColorArgb(), alpha);
                    final float width = Math.max(0.75f, polygon.strokeWidthPx() * 0.75f);
                    for (final double[] ring : polygon.ringsXZ()) {
                        final int count = ring.length / 2;
                        if (count < 2) {
                            continue;
                        }
                        float prevX = 0f;
                        float prevY = 0f;
                        float firstX = 0f;
                        float firstY = 0f;
                        for (int i = 0; i < count; i++) {
                            final float rawX = (float) ((ring[i * 2] - player.x()) * pxPerBlock);
                            final float rawY = (float) ((ring[i * 2 + 1] - player.z()) * pxPerBlock);
                            final float sx = centerX + rawX * cos - rawY * sin;
                            final float sy = centerY + rawX * sin + rawY * cos;
                            if (i == 0) {
                                firstX = sx;
                                firstY = sy;
                            } else {
                                batch.segment(prevX, prevY, sx, sy, width, strokeColor);
                            }
                            prevX = sx;
                            prevY = sy;
                        }
                        batch.segment(prevX, prevY, firstX, firstY, width, strokeColor);
                    }
                }
            }
        }
    }

    private static float[] emitFlatFill(
        final GuiShapes.ColorBatch batch,
        final CompiledPolygon polygon,
        final MapProjection projection,
        float[] projectedXY
    ) {
        final double[] verts = polygon.verticesXZ();
        if (projectedXY.length < verts.length) {
            projectedXY = new float[verts.length];
        }
        final double refY = projection.centerY();
        for (int i = 0; i < verts.length; i += 2) {
            final MapProjection.ScreenPoint sp = projection.project(verts[i], refY, verts[i + 1]);
            projectedXY[i] = sp.x();
            projectedXY[i + 1] = sp.y();
        }
        final int[] indices = polygon.triangleIndices();
        final int fillColor = polygon.fillColorArgb();
        for (int t = 0; t + 2 < indices.length; t += 3) {
            final int i0 = indices[t] * 2;
            final int i1 = indices[t + 1] * 2;
            final int i2 = indices[t + 2] * 2;
            batch.triangle(
                projectedXY[i0], projectedXY[i0 + 1],
                projectedXY[i1], projectedXY[i1 + 1],
                projectedXY[i2], projectedXY[i2 + 1],
                fillColor
            );
        }
        return projectedXY;
    }

    private static void emitFlatStrokes(
        final GuiShapes.ColorBatch batch,
        final CompiledPolygon polygon,
        final MapProjection projection
    ) {
        final double refY = projection.centerY();
        final int strokeColor = polygon.strokeColorArgb();
        final float width = polygon.strokeWidthPx();
        for (final double[] ring : polygon.ringsXZ()) {
            final int count = ring.length / 2;
            if (count < 2) {
                continue;
            }
            MapProjection.ScreenPoint first = null;
            MapProjection.ScreenPoint prev = null;
            for (int i = 0; i < count; i++) {
                final MapProjection.ScreenPoint sp = projection.project(ring[i * 2], refY, ring[i * 2 + 1]);
                if (first == null) {
                    first = sp;
                } else {
                    batch.segment(prev.x(), prev.y(), sp.x(), sp.y(), width, strokeColor);
                }
                prev = sp;
            }
            batch.segment(prev.x(), prev.y(), first.x(), first.y(), width, strokeColor);
        }
    }

    private static void emitObliqueFill(
        final GuiShapes.ColorBatch batch,
        final CompiledPolygon polygon,
        final MapProjection projection,
        final MapProjection.GroundHeightSampler groundSampler,
        final double triEdgeLimitSq
    ) {
        final double[] verts = polygon.verticesXZ();
        final int[] indices = polygon.triangleIndices();
        final int fillColor = polygon.fillColorArgb();
        for (int t = 0; t + 2 < indices.length; t += 3) {
            final int i0 = indices[t] * 2;
            final int i1 = indices[t + 1] * 2;
            final int i2 = indices[t + 2] * 2;
            emitDrapedTriangle(
                batch, projection, groundSampler,
                verts[i0], verts[i0 + 1],
                verts[i1], verts[i1 + 1],
                verts[i2], verts[i2 + 1],
                triEdgeLimitSq, 0, fillColor
            );
        }
    }

    /** Subdivides long triangles along their longest edge so 2.5D fills hug terrain slopes. */
    private static void emitDrapedTriangle(
        final GuiShapes.ColorBatch batch,
        final MapProjection projection,
        final MapProjection.GroundHeightSampler groundSampler,
        final double x0, final double z0,
        final double x1, final double z1,
        final double x2, final double z2,
        final double edgeLimitSq,
        final int depth,
        final int fillColor
    ) {
        if (depth < MAX_TRIANGLE_SUBDIV_DEPTH) {
            final double d01 = distSq(x0, z0, x1, z1);
            final double d12 = distSq(x1, z1, x2, z2);
            final double d20 = distSq(x2, z2, x0, z0);
            final double maxD = Math.max(d01, Math.max(d12, d20));
            if (maxD > edgeLimitSq) {
                if (d01 == maxD) {
                    final double mx = (x0 + x1) * 0.5;
                    final double mz = (z0 + z1) * 0.5;
                    emitDrapedTriangle(batch, projection, groundSampler, x0, z0, mx, mz, x2, z2, edgeLimitSq, depth + 1, fillColor);
                    emitDrapedTriangle(batch, projection, groundSampler, mx, mz, x1, z1, x2, z2, edgeLimitSq, depth + 1, fillColor);
                } else if (d12 == maxD) {
                    final double mx = (x1 + x2) * 0.5;
                    final double mz = (z1 + z2) * 0.5;
                    emitDrapedTriangle(batch, projection, groundSampler, x0, z0, x1, z1, mx, mz, edgeLimitSq, depth + 1, fillColor);
                    emitDrapedTriangle(batch, projection, groundSampler, x0, z0, mx, mz, x2, z2, edgeLimitSq, depth + 1, fillColor);
                } else {
                    final double mx = (x2 + x0) * 0.5;
                    final double mz = (z2 + z0) * 0.5;
                    emitDrapedTriangle(batch, projection, groundSampler, x0, z0, x1, z1, mx, mz, edgeLimitSq, depth + 1, fillColor);
                    emitDrapedTriangle(batch, projection, groundSampler, mx, mz, x1, z1, x2, z2, edgeLimitSq, depth + 1, fillColor);
                }
                return;
            }
        }
        final MapProjection.ScreenPoint p0 = projection.project(x0, groundSampler.sampleY(x0, z0), z0);
        final MapProjection.ScreenPoint p1 = projection.project(x1, groundSampler.sampleY(x1, z1), z1);
        final MapProjection.ScreenPoint p2 = projection.project(x2, groundSampler.sampleY(x2, z2), z2);
        batch.triangle(p0.x(), p0.y(), p1.x(), p1.y(), p2.x(), p2.y(), fillColor);
    }

    private static void emitObliqueStrokes(
        final GuiShapes.ColorBatch batch,
        final CompiledPolygon polygon,
        final MapProjection projection,
        final MapProjection.GroundHeightSampler groundSampler,
        final double drapeStep
    ) {
        final int strokeColor = polygon.strokeColorArgb();
        final float width = polygon.strokeWidthPx();
        for (final double[] ring : polygon.ringsXZ()) {
            final int count = ring.length / 2;
            if (count < 2) {
                continue;
            }
            for (int i = 0; i < count; i++) {
                final int next = (i + 1) % count;
                final List<MapProjection.ScreenPoint> pts = projection.projectGroundSegment(
                    ring[i * 2], ring[i * 2 + 1],
                    ring[next * 2], ring[next * 2 + 1],
                    drapeStep, groundSampler
                );
                for (int k = 0; k + 1 < pts.size(); k++) {
                    final MapProjection.ScreenPoint a = pts.get(k);
                    final MapProjection.ScreenPoint b = pts.get(k + 1);
                    batch.segment(a.x(), a.y(), b.x(), b.y(), width, strokeColor);
                }
            }
        }
    }

    private static double distSq(final double ax, final double az, final double bx, final double bz) {
        final double dx = bx - ax;
        final double dz = bz - az;
        return dx * dx + dz * dz;
    }

    private static boolean intersectsBounds(
        final CompiledPolygon polygon,
        final double minX,
        final double minZ,
        final double maxX,
        final double maxZ
    ) {
        return polygon.maxX() >= minX && polygon.minX() <= maxX
            && polygon.maxZ() >= minZ && polygon.minZ() <= maxZ;
    }
}
