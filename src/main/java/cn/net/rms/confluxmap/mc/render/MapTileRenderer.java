package cn.net.rms.confluxmap.mc.render;

import java.util.List;

import cn.net.rms.confluxmap.core.model.TileCacheKey;
import cn.net.rms.confluxmap.core.pyramid.FramePlanner;

/**
 * Executes a {@link FramePlanner.FramePlan} for one render surface: draws the lists in order
 * (below, real, above), binding each op's texture first; a bind that misses - the tile was
 * evicted between planning and drawing - skips that op instead of drawing the previously
 * bound texture over its rectangle. Rendering itself is the caller's {@link Sink}, which
 * projects each op onto the screen and submits the quad; a PREDICTED op carries the dimming
 * tint of the call site.
 *
 * <p>{@code reapplyTextureState} runs before a drawn REAL op that follows a drawn PREDICTED
 * op: below 1.21.5 {@code GuiShapes.drawTintedQuad} switches the shader and does not restore
 * it, so a real quad after a predicted one would render through the tinted shader. Skipped
 * ops don't count - a missed bind never switched the shader away.
 */
public final class MapTileRenderer {

    /** Binds {@code key}'s texture for drawing; false skips the op. */
    public interface Binder<K extends TileCacheKey> {
        boolean bind(K key);
    }

    /** Projects one op onto the screen and submits its quad. */
    public interface Sink<K extends TileCacheKey> {
        void draw(FramePlanner.DrawOp<K> op);
    }

    private MapTileRenderer() {
    }

    public static <K extends TileCacheKey> void draw(
        final FramePlanner.FramePlan<K> plan,
        final Binder<K> binder,
        final Runnable reapplyTextureState,
        final Sink<K> sink
    ) {
        final FramePlanner.Plane lastDrawn =
            drawList(plan.below(), binder, reapplyTextureState, sink, null);
        final FramePlanner.Plane afterReal =
            drawList(plan.real(), binder, reapplyTextureState, sink, lastDrawn);
        drawList(plan.above(), binder, reapplyTextureState, sink, afterReal);
    }

    /** Draws {@code ops} in order and returns the plane of the last op that reached the sink. */
    private static <K extends TileCacheKey> FramePlanner.Plane drawList(
        final List<FramePlanner.DrawOp<K>> ops,
        final Binder<K> binder,
        final Runnable reapplyTextureState,
        final Sink<K> sink,
        final FramePlanner.Plane lastDrawn
    ) {
        FramePlanner.Plane drawn = lastDrawn;
        for (int i = 0, size = ops.size(); i < size; i++) {
            final FramePlanner.DrawOp<K> op = ops.get(i);
            if (!binder.bind(op.source())) {
                continue;
            }
            if (op.plane() == FramePlanner.Plane.REAL && drawn == FramePlanner.Plane.PREDICTED) {
                reapplyTextureState.run();
            }
            sink.draw(op);
            drawn = op.plane();
        }
        return drawn;
    }
}
