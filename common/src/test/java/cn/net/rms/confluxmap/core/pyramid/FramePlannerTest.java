package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;

/**
 * Plan rules per viewport slot: a complete tile draws itself; a missing one falls back to the
 * sticky ancestor stand-in, the first resident ancestor, or stitched resident children; an
 * incomplete resident tile draws over its stand-in. Predicted ops draw above real only when the
 * exact texture is current; every stand-in and every stale texture draws below real. Slots that
 * are not exact are always requested, even when a stand-in already covers them.
 */
class FramePlannerTest {
    private static final float INSET = 0.5f / 256;

    private static TileKey real(final int lod, final int tileX, final int tileZ) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain", lod, tileX, tileZ);
    }

    private static TileKey pred(final int lod, final int tileX, final int tileZ) {
        return new TileKey(WorldIdentity.NONE, DimensionId.OVERWORLD, "terrain!pred", lod, tileX, tileZ);
    }

    @Test
    void exactResidentTileDrawsItself() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.resident.add(slot);
        lookup.complete.add(slot);

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(1, plan.real().size());
        final FramePlanner.DrawOp op = plan.real().get(0);
        assertEquals(slot, op.source());
        assertEquals(FramePlanner.Plane.REAL, op.plane());
        assertArrayEquals(new float[]{0f, 0f, 1f, 1f}, uv(op));
        assertDest(op, 1024, 1024, 512);
        assertTrue(plan.below().isEmpty());
        assertTrue(plan.above().isEmpty());
        assertTrue(plan.requests().isEmpty());
    }

    @Test
    void missingTileUsesNearestResidentAncestor() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.resident.add(real(3, 0, 0));
        lookup.complete.add(real(3, 0, 0));

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(1, plan.real().size());
        final FramePlanner.DrawOp op = plan.real().get(0);
        assertEquals(real(3, 0, 0), op.source());
        assertEquals(FramePlanner.Plane.REAL, op.plane());
        assertArrayEquals(new float[]{0.5f + INSET, 0.5f + INSET, 0.75f - INSET, 0.75f - INSET}, uv(op));
        assertDest(op, 1024, 1024, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void missingTileStitchesResidentChildren() {
        final TileKey slot = real(2, 1, 1);
        final Lookup lookup = new Lookup();
        lookup.resident.add(real(1, 2, 2));
        lookup.resident.add(real(1, 3, 2));
        lookup.resident.add(real(1, 2, 3));

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(3, plan.real().size());
        assertChildOp(plan.real().get(0), real(1, 2, 2), 1024, 1024, 512);
        assertChildOp(plan.real().get(1), real(1, 3, 2), 1536, 1024, 512);
        assertChildOp(plan.real().get(2), real(1, 2, 3), 1024, 1536, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void incompleteRealTextureIsDrawnOverChildren() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.resident.add(slot);
        lookup.resident.add(real(0, 4, 4));
        lookup.resident.add(real(0, 5, 4));
        lookup.resident.add(real(0, 4, 5));
        lookup.resident.add(real(0, 5, 5));

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(5, plan.real().size());
        assertChildOp(plan.real().get(0), real(0, 4, 4), 1024, 1024, 256);
        assertChildOp(plan.real().get(1), real(0, 5, 4), 1280, 1024, 256);
        assertChildOp(plan.real().get(2), real(0, 4, 5), 1024, 1280, 256);
        assertChildOp(plan.real().get(3), real(0, 5, 5), 1280, 1280, 256);
        final FramePlanner.DrawOp over = plan.real().get(4);
        assertEquals(slot, over.source());
        assertArrayEquals(new float[]{0f, 0f, 1f, 1f}, uv(over));
        assertDest(over, 1024, 1024, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void stalePredictedTextureDrawsBelowReal() {
        final TileKey slot = pred(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.resident.add(slot);
        lookup.complete.add(slot);
        final Fresh freshness = new Fresh();
        freshness.stale.add(slot);

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(), List.of(slot), lookup, freshness);

        assertEquals(1, plan.below().size());
        final FramePlanner.DrawOp op = plan.below().get(0);
        assertEquals(slot, op.source());
        assertEquals(FramePlanner.Plane.PREDICTED, op.plane());
        assertDest(op, 1024, 1024, 512);
        assertTrue(plan.real().isEmpty());
        assertTrue(plan.above().isEmpty());
        assertTrue(plan.requests().isEmpty());
    }

    @Test
    void currentPredictedTextureDrawsAboveReal() {
        final TileKey slot = pred(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.resident.add(slot);
        lookup.complete.add(slot);

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(), List.of(slot), lookup, new Fresh());

        assertEquals(1, plan.above().size());
        final FramePlanner.DrawOp op = plan.above().get(0);
        assertEquals(slot, op.source());
        assertEquals(FramePlanner.Plane.PREDICTED, op.plane());
        assertDest(op, 1024, 1024, 512);
        assertTrue(plan.below().isEmpty());
        assertTrue(plan.real().isEmpty());
        assertTrue(plan.requests().isEmpty());
    }

    @Test
    void stalePredictedStandInDrawsBelowReal() {
        final TileKey slot = pred(1, 2, 2);
        final TileKey ancestor = pred(2, 1, 1);
        final Lookup lookup = new Lookup();
        lookup.resident.add(ancestor);
        final Fresh freshness = new Fresh();
        freshness.stale.add(ancestor);

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(), List.of(slot), lookup, freshness);

        assertEquals(1, plan.below().size());
        final FramePlanner.DrawOp op = plan.below().get(0);
        assertEquals(ancestor, op.source());
        assertEquals(FramePlanner.Plane.PREDICTED, op.plane());
        assertArrayEquals(new float[]{INSET, INSET, 0.5f - INSET, 0.5f - INSET}, uv(op));
        assertDest(op, 1024, 1024, 512);
        assertTrue(plan.above().isEmpty());
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void standInSticksUntilExactArrives() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        final FramePlanner planner = new FramePlanner();

        lookup.resident.add(real(3, 0, 0));
        assertEquals(
            real(3, 0, 0),
            planner.plan(List.of(slot), List.of(), lookup, freshness).real().get(0).source());
        assertEquals(List.of(slot), planner.plan(List.of(slot), List.of(), lookup, freshness).requests());

        lookup.resident.add(real(2, 1, 1));
        assertEquals(
            real(3, 0, 0),
            planner.plan(List.of(slot), List.of(), lookup, freshness).real().get(0).source());

        lookup.complete.add(slot);
        final FramePlanner.FramePlan plan = planner.plan(List.of(slot), List.of(), lookup, freshness);
        assertEquals(slot, plan.real().get(0).source());
        assertTrue(plan.requests().isEmpty());
    }

    @Test
    void evictedStandInFallsBackToNextAncestor() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        final FramePlanner planner = new FramePlanner();

        lookup.resident.add(real(3, 0, 0));
        assertEquals(
            real(3, 0, 0),
            planner.plan(List.of(slot), List.of(), lookup, freshness).real().get(0).source());

        lookup.resident.remove(real(3, 0, 0));
        lookup.resident.add(real(4, 0, 0));
        final FramePlanner.FramePlan plan = planner.plan(List.of(slot), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        final FramePlanner.DrawOp op = plan.real().get(0);
        assertEquals(real(4, 0, 0), op.source());
        assertArrayEquals(new float[]{0.25f + INSET, 0.25f + INSET, 0.375f - INSET, 0.375f - INSET}, uv(op));
        assertDest(op, 1024, 1024, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void lodChangeInvalidatesStickyStandIn() {
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        final FramePlanner planner = new FramePlanner();

        final TileKey lod1Slot = real(1, 2, 2);
        lookup.resident.add(real(4, 0, 0));
        assertEquals(
            real(4, 0, 0),
            planner.plan(List.of(lod1Slot), List.of(), lookup, freshness).real().get(0).source());

        // Viewport moves to LOD 2: the finer slot's previous stand-in must not carry over; the
        // chain re-resolves to the newly resident LOD 3 tile.
        lookup.resident.add(real(3, 0, 0));
        final TileKey lod2Slot = real(2, 1, 1);
        final FramePlanner.FramePlan plan = planner.plan(List.of(lod2Slot), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        final FramePlanner.DrawOp op = plan.real().get(0);
        assertEquals(real(3, 0, 0), op.source());
        assertArrayEquals(new float[]{0.5f + INSET, 0.5f + INSET, 1f - INSET, 1f - INSET}, uv(op));
        assertDest(op, 1024, 1024, 1024);
    }

    @Test
    void emptyChainReportsMiss() {
        final TileKey slot = real(1, 2, 2);

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(slot), List.of(), new Lookup(), new Fresh());

        assertTrue(plan.below().isEmpty());
        assertTrue(plan.real().isEmpty());
        assertTrue(plan.above().isEmpty());
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void nonExactSlotIsRequestedEvenWhenCoveredByStandIn() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.resident.add(real(2, 1, 1));

        final FramePlanner.FramePlan plan = new FramePlanner().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(1, plan.real().size());
        assertEquals(real(2, 1, 1), plan.real().get(0).source());
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void negativeTileCoordinatesResolveAncestorQuadrant() {
        final TileKey slot = real(1, -3, -5);
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        final FramePlanner planner = new FramePlanner();

        lookup.resident.add(real(2, -2, -3));
        FramePlanner.FramePlan plan = planner.plan(List.of(slot), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        assertArrayEquals(new float[]{0.5f + INSET, 0.5f + INSET, 1f - INSET, 1f - INSET}, uv(plan.real().get(0)));
        assertDest(plan.real().get(0), -1536, -2560, 512);

        lookup.resident.remove(real(2, -2, -3));
        lookup.resident.add(real(3, -1, -2));
        plan = planner.plan(List.of(slot), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        assertArrayEquals(new float[]{0.25f + INSET, 0.75f + INSET, 0.5f - INSET, 1f - INSET}, uv(plan.real().get(0)));
        assertDest(plan.real().get(0), -1536, -2560, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void realOpsIgnoreFreshness() {
        final TileKey exact = real(1, 2, 2);
        final TileKey covered = real(1, 3, 3);
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        final FramePlanner planner = new FramePlanner();

        lookup.resident.add(exact);
        lookup.complete.add(exact);
        freshness.stale.add(exact);
        FramePlanner.FramePlan plan = planner.plan(List.of(exact), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        assertEquals(exact, plan.real().get(0).source());
        assertTrue(plan.below().isEmpty());
        assertTrue(plan.above().isEmpty());
        assertTrue(plan.requests().isEmpty());

        lookup.resident.add(real(2, 1, 1));
        freshness.stale.add(real(2, 1, 1));
        plan = planner.plan(List.of(covered), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        assertEquals(real(2, 1, 1), plan.real().get(0).source());
        assertTrue(plan.below().isEmpty());
        assertTrue(plan.above().isEmpty());
        assertEquals(List.of(covered), plan.requests());
    }

    private static float[] uv(final FramePlanner.DrawOp op) {
        return new float[]{op.u0(), op.v0(), op.u1(), op.v1()};
    }

    private static void assertDest(
        final FramePlanner.DrawOp op,
        final long blockX,
        final long blockZ,
        final int sizeBlocks
    ) {
        assertEquals(blockX, op.blockX());
        assertEquals(blockZ, op.blockZ());
        assertEquals(sizeBlocks, op.sizeBlocks());
    }

    private static void assertChildOp(
        final FramePlanner.DrawOp op,
        final TileKey source,
        final long blockX,
        final long blockZ,
        final int sizeBlocks
    ) {
        assertEquals(source, op.source());
        assertArrayEquals(new float[]{0f, 0f, 1f, 1f}, uv(op));
        assertDest(op, blockX, blockZ, sizeBlocks);
    }

    private static final class Lookup implements FramePlanner.TextureLookup {
        private final Set<TileKey> resident = new HashSet<>();
        private final Set<TileKey> complete = new HashSet<>();

        @Override
        public boolean resident(final TileKey key) {
            return resident.contains(key);
        }

        @Override
        public boolean complete(final TileKey key) {
            return complete.contains(key);
        }
    }

    private static final class Fresh implements FramePlanner.Freshness {
        private final Set<TileKey> stale = new HashSet<>();

        @Override
        public boolean current(final TileKey key) {
            return !stale.contains(key);
        }
    }
}
