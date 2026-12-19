package cn.net.rms.confluxmap.mc.render;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.pyramid.FramePlanner;

/**
 * Pins the plan executor: ops reach the sink in the plan's list order (below, real, above),
 * each behind its own bind; a missed bind skips its op; and the texture-state reapply fires
 * before a drawn REAL op that follows a drawn PREDICTED op, counting drawn ops only - a
 * skipped predicted quad never switched the shader away.
 */
class MapTileRendererTest {

    private final Map<TileKey, String> labels = new HashMap<>();
    private final List<String> events = new ArrayList<>();
    private final List<FramePlanner.DrawOp<TileKey>> drawn = new ArrayList<>();
    private final Set<TileKey> misses = new HashSet<>();

    @Test
    void drawsBelowThenRealThenAboveAndReappliesOnceBetweenPredictedAndReal() {
        final FramePlanner.DrawOp<TileKey> p1 = op(FramePlanner.Plane.PREDICTED, pred("p1", 1));
        final FramePlanner.DrawOp<TileKey> p2 = op(FramePlanner.Plane.PREDICTED, pred("p2", 2));
        final FramePlanner.DrawOp<TileKey> r1 = op(FramePlanner.Plane.REAL, real("r1", 1));
        final FramePlanner.DrawOp<TileKey> r2 = op(FramePlanner.Plane.REAL, real("r2", 2));
        final FramePlanner.DrawOp<TileKey> a1 = op(FramePlanner.Plane.PREDICTED, pred("a1", 3));
        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner.FramePlan<TileKey>(
            List.of(p1, p2), List.of(r1, r2), List.of(a1), List.of(), List.of());

        MapTileRenderer.draw(plan, this::bind, () -> events.add("reapply"), this::draw);

        assertEquals(
            List.of(
                "p1 bound", "p1 drawn",
                "p2 bound", "p2 drawn",
                "r1 bound", "reapply", "r1 drawn",
                "r2 bound", "r2 drawn",
                "a1 bound", "a1 drawn"),
            events);
        assertEquals(List.of(p1, p2, r1, r2, a1), drawn);
    }

    @Test
    void missedBindSkipsItsOpAndStillReappliesBeforeTheNextDrawnReal() {
        final FramePlanner.DrawOp<TileKey> p1 = op(FramePlanner.Plane.PREDICTED, pred("p1", 1));
        final FramePlanner.DrawOp<TileKey> p2 = op(FramePlanner.Plane.PREDICTED, pred("p2", 2));
        final FramePlanner.DrawOp<TileKey> r1 = op(FramePlanner.Plane.REAL, real("r1", 1));
        final FramePlanner.DrawOp<TileKey> r2 = op(FramePlanner.Plane.REAL, real("r2", 2));
        misses.add(p2.source());
        misses.add(r2.source());
        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner.FramePlan<TileKey>(
            List.of(p1, p2), List.of(r1, r2), List.of(), List.of(), List.of());

        MapTileRenderer.draw(plan, this::bind, () -> events.add("reapply"), this::draw);

        assertEquals(
            List.of(
                "p1 bound", "p1 drawn",
                "p2 bound",
                "r1 bound", "reapply", "r1 drawn",
                "r2 bound"),
            events);
        assertEquals(List.of(p1, r1), drawn);
    }

    @Test
    void realOnlyPlanNeverReapplies() {
        final FramePlanner.DrawOp<TileKey> r1 = op(FramePlanner.Plane.REAL, real("r1", 1));
        final FramePlanner.DrawOp<TileKey> r2 = op(FramePlanner.Plane.REAL, real("r2", 2));
        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner.FramePlan<TileKey>(
            List.of(), List.of(r1, r2), List.of(), List.of(), List.of());

        MapTileRenderer.draw(plan, this::bind, () -> events.add("reapply"), this::draw);

        assertEquals(List.of("r1 bound", "r1 drawn", "r2 bound", "r2 drawn"), events);
    }

    @Test
    void emptyPlanTouchesNothing() {
        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner.FramePlan<TileKey>(
            List.of(), List.of(), List.of(), List.of(), List.of());

        MapTileRenderer.draw(plan, this::bind, () -> events.add("reapply"), this::draw);

        assertEquals(List.of(), events);
    }

    private boolean bind(final TileKey key) {
        events.add(labels.get(key) + " bound");
        return !misses.contains(key);
    }

    private void draw(final FramePlanner.DrawOp<TileKey> op) {
        events.add(labels.get(op.source()) + " drawn");
        drawn.add(op);
    }

    private static FramePlanner.DrawOp<TileKey> op(final FramePlanner.Plane plane, final TileKey source) {
        return new FramePlanner.DrawOp<TileKey>(plane, source, 0f, 0f, 1f, 1f, 1024L, 2048L, 512);
    }

    private TileKey pred(final String label, final int tileX) {
        return label(new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain!pred", 1, tileX, 0), label);
    }

    private TileKey real(final String label, final int tileX) {
        return label(new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain", 1, tileX, 0), label);
    }

    private TileKey label(final TileKey key, final String label) {
        labels.put(key, label);
        return key;
    }
}
