package cn.net.rms.confluxmap.core.pyramid;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.TileKey;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.tile.ResidentTileHierarchy;

/**
 * Plan rules per viewport slot: a complete tile draws itself; a missing one falls back to the
 * sticky ancestor stand-in, the first resident ancestor, or descendants stitched level by level;
 * an incomplete resident tile draws over its stand-in. Predicted ops draw above real only when
 * the exact texture is current; every stand-in and every stale texture draws below real. Slots
 * that are not exact are always requested, even when a stand-in already covers them.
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
        lookup.add(slot);
        lookup.complete.add(slot);

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(1, plan.real().size());
        final FramePlanner.DrawOp<TileKey> op = plan.real().get(0);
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
        lookup.add(real(3, 0, 0));
        lookup.complete.add(real(3, 0, 0));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(1, plan.real().size());
        final FramePlanner.DrawOp<TileKey> op = plan.real().get(0);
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
        lookup.add(real(1, 2, 2));
        lookup.add(real(1, 3, 2));
        lookup.add(real(1, 2, 3));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(3, plan.real().size());
        assertChildOp(plan.real().get(0), real(1, 2, 2), 1024, 1024, 512);
        assertChildOp(plan.real().get(1), real(1, 3, 2), 1536, 1024, 512);
        assertChildOp(plan.real().get(2), real(1, 2, 3), 1024, 1536, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void twoLevelJumpStitchesResidentGrandchildren() {
        final TileKey slot = real(2, 1, 1);
        final Lookup lookup = new Lookup();
        for (int tileZ = 4; tileZ <= 7; tileZ++) {
            for (int tileX = 4; tileX <= 7; tileX++) {
                lookup.add(real(0, tileX, tileZ));
            }
        }

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(16, plan.real().size());
        assertChildOp(plan.real().get(0), real(0, 4, 4), 1024, 1024, 256);
        assertChildOp(plan.real().get(1), real(0, 5, 4), 1280, 1024, 256);
        assertChildOp(plan.real().get(2), real(0, 4, 5), 1024, 1280, 256);
        assertChildOp(plan.real().get(3), real(0, 5, 5), 1280, 1280, 256);
        assertChildOp(plan.real().get(4), real(0, 6, 4), 1536, 1024, 256);
        assertChildOp(plan.real().get(5), real(0, 7, 4), 1792, 1024, 256);
        assertChildOp(plan.real().get(6), real(0, 6, 5), 1536, 1280, 256);
        assertChildOp(plan.real().get(7), real(0, 7, 5), 1792, 1280, 256);
        assertChildOp(plan.real().get(8), real(0, 4, 6), 1024, 1536, 256);
        assertChildOp(plan.real().get(9), real(0, 5, 6), 1280, 1536, 256);
        assertChildOp(plan.real().get(10), real(0, 4, 7), 1024, 1792, 256);
        assertChildOp(plan.real().get(11), real(0, 5, 7), 1280, 1792, 256);
        assertChildOp(plan.real().get(12), real(0, 6, 6), 1536, 1536, 256);
        assertChildOp(plan.real().get(13), real(0, 7, 6), 1792, 1536, 256);
        assertChildOp(plan.real().get(14), real(0, 6, 7), 1536, 1792, 256);
        assertChildOp(plan.real().get(15), real(0, 7, 7), 1792, 1792, 256);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void incompleteStaleDescendantsStillStitch() {
        final TileKey slot = pred(2, 1, 1);
        final List<TileKey> grandchildren = new ArrayList<>();
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        for (int tileZ = 4; tileZ <= 7; tileZ++) {
            for (int tileX = 4; tileX <= 7; tileX++) {
                final TileKey grandchild = pred(0, tileX, tileZ);
                grandchildren.add(grandchild);
                // Resident without ever being complete, and stale: still drawable, still below real.
                lookup.add(grandchild);
                freshness.stale.add(grandchild);
            }
        }

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(), List.of(slot), lookup, freshness);

        assertEquals(16, plan.below().size());
        final Set<TileKey> sources = new HashSet<>();
        for (final FramePlanner.DrawOp<TileKey> op : plan.below()) {
            assertEquals(FramePlanner.Plane.PREDICTED, op.plane());
            assertArrayEquals(new float[]{0f, 0f, 1f, 1f}, uv(op));
            assertDest(op, (long) op.source().tileX() * 256, (long) op.source().tileZ() * 256, 256);
            sources.add(op.source());
        }
        assertEquals(new HashSet<>(grandchildren), sources);
        assertTrue(plan.above().isEmpty());
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void partialDescendantLevelFillsMissingBlocksFromTheirChildren() {
        final TileKey slot = real(2, 1, 1);
        final Lookup lookup = new Lookup();
        lookup.add(real(1, 2, 2));
        lookup.add(real(0, 6, 4));
        lookup.add(real(0, 7, 4));
        lookup.add(real(0, 6, 5));
        lookup.add(real(0, 7, 5));
        lookup.add(real(0, 4, 6));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(6, plan.real().size());
        assertChildOp(plan.real().get(0), real(1, 2, 2), 1024, 1024, 512);
        assertChildOp(plan.real().get(1), real(0, 6, 4), 1536, 1024, 256);
        assertChildOp(plan.real().get(2), real(0, 7, 4), 1792, 1024, 256);
        assertChildOp(plan.real().get(3), real(0, 6, 5), 1536, 1280, 256);
        assertChildOp(plan.real().get(4), real(0, 7, 5), 1792, 1280, 256);
        assertChildOp(plan.real().get(5), real(0, 4, 6), 1024, 1536, 256);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void missingSubtreeStaysUncoveredWhileSlotIsRequested() {
        final TileKey slot = real(2, 1, 1);
        final Lookup lookup = new Lookup();
        lookup.add(real(1, 2, 2));
        lookup.add(real(0, 6, 4));
        lookup.add(real(0, 7, 4));
        lookup.add(real(0, 6, 5));
        lookup.add(real(0, 7, 5));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(5, plan.real().size());
        assertChildOp(plan.real().get(0), real(1, 2, 2), 1024, 1024, 512);
        assertChildOp(plan.real().get(1), real(0, 6, 4), 1536, 1024, 256);
        assertChildOp(plan.real().get(2), real(0, 7, 4), 1792, 1024, 256);
        assertChildOp(plan.real().get(3), real(0, 6, 5), 1536, 1280, 256);
        assertChildOp(plan.real().get(4), real(0, 7, 5), 1792, 1280, 256);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void stitchingStopsAtLodZero() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.add(real(0, 4, 4));
        lookup.add(real(0, 5, 4));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(2, plan.real().size());
        assertChildOp(plan.real().get(0), real(0, 4, 4), 1024, 1024, 256);
        assertChildOp(plan.real().get(1), real(0, 5, 4), 1280, 1024, 256);
        assertTrue(lookup.queried.stream().noneMatch(key -> key.lod() < 0));
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void incompleteResidentChildDrawsItselfThenItsResidentGrandchildren() {
        final TileKey slot = real(2, 1, 1);
        final Lookup lookup = new Lookup();
        // The north-west child is resident with holes that must not hide the finer grandchild.
        lookup.add(real(1, 2, 2));
        lookup.add(real(0, 4, 4));
        lookup.complete.add(real(0, 4, 4));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(2, plan.real().size());
        assertChildOp(plan.real().get(0), real(1, 2, 2), 1024, 1024, 512);
        assertChildOp(plan.real().get(1), real(0, 4, 4), 1024, 1024, 256);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void incompleteLodZeroChildDrawsItselfOnce() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.add(real(0, 4, 4));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(1, plan.real().size());
        assertChildOp(plan.real().get(0), real(0, 4, 4), 1024, 1024, 256);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void completeChildrenAreNeverSubdivided() {
        final TileKey slot = real(2, 1, 1);
        final Lookup lookup = new Lookup();
        for (int quadrantZ = 0; quadrantZ <= 1; quadrantZ++) {
            for (int quadrantX = 0; quadrantX <= 1; quadrantX++) {
                final TileKey child = real(1, 2 + quadrantX, 2 + quadrantZ);
                lookup.add(child);
                lookup.complete.add(child);
            }
        }

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(4, plan.real().size());
        assertChildOp(plan.real().get(0), real(1, 2, 2), 1024, 1024, 512);
        assertChildOp(plan.real().get(1), real(1, 3, 2), 1536, 1024, 512);
        assertChildOp(plan.real().get(2), real(1, 2, 3), 1024, 1536, 512);
        assertChildOp(plan.real().get(3), real(1, 3, 3), 1536, 1536, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void incompleteRealTextureIsDrawnOverChildren() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.add(slot);
        lookup.add(real(0, 4, 4));
        lookup.add(real(0, 5, 4));
        lookup.add(real(0, 4, 5));
        lookup.add(real(0, 5, 5));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(5, plan.real().size());
        assertChildOp(plan.real().get(0), real(0, 4, 4), 1024, 1024, 256);
        assertChildOp(plan.real().get(1), real(0, 5, 4), 1280, 1024, 256);
        assertChildOp(plan.real().get(2), real(0, 4, 5), 1024, 1280, 256);
        assertChildOp(plan.real().get(3), real(0, 5, 5), 1280, 1280, 256);
        final FramePlanner.DrawOp<TileKey> over = plan.real().get(4);
        assertEquals(slot, over.source());
        assertArrayEquals(new float[]{0f, 0f, 1f, 1f}, uv(over));
        assertDest(over, 1024, 1024, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void stalePredictedTextureDrawsBelowReal() {
        final TileKey slot = pred(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.add(slot);
        lookup.complete.add(slot);
        final Fresh freshness = new Fresh();
        freshness.stale.add(slot);

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(), List.of(slot), lookup, freshness);

        assertEquals(1, plan.below().size());
        final FramePlanner.DrawOp<TileKey> op = plan.below().get(0);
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
        lookup.add(slot);
        lookup.complete.add(slot);

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(), List.of(slot), lookup, new Fresh());

        assertEquals(1, plan.above().size());
        final FramePlanner.DrawOp<TileKey> op = plan.above().get(0);
        assertEquals(slot, op.source());
        assertEquals(FramePlanner.Plane.PREDICTED, op.plane());
        assertDest(op, 1024, 1024, 512);
        assertTrue(plan.below().isEmpty());
        assertTrue(plan.real().isEmpty());
        assertTrue(plan.requests().isEmpty());
    }

    @Test
    void incompletePredictedTextureDrawsBelowRealEvenWhenFresh() {
        final TileKey slot = pred(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.add(slot);
        lookup.add(pred(0, 4, 4));
        lookup.add(pred(0, 5, 4));
        lookup.add(pred(0, 4, 5));
        lookup.add(pred(0, 5, 5));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(), List.of(slot), lookup, new Fresh());

        assertEquals(5, plan.below().size());
        assertChildOp(plan.below().get(0), pred(0, 4, 4), 1024, 1024, 256);
        assertChildOp(plan.below().get(1), pred(0, 5, 4), 1280, 1024, 256);
        assertChildOp(plan.below().get(2), pred(0, 4, 5), 1024, 1280, 256);
        assertChildOp(plan.below().get(3), pred(0, 5, 5), 1280, 1280, 256);
        final FramePlanner.DrawOp<TileKey> exact = plan.below().get(4);
        assertEquals(slot, exact.source());
        assertEquals(FramePlanner.Plane.PREDICTED, exact.plane());
        assertArrayEquals(new float[]{0f, 0f, 1f, 1f}, uv(exact));
        assertDest(exact, 1024, 1024, 512);
        assertTrue(plan.above().isEmpty());
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void stalePredictedStandInDrawsBelowReal() {
        final TileKey slot = pred(1, 2, 2);
        final TileKey ancestor = pred(2, 1, 1);
        final Lookup lookup = new Lookup();
        lookup.add(ancestor);
        final Fresh freshness = new Fresh();
        freshness.stale.add(ancestor);

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(), List.of(slot), lookup, freshness);

        assertEquals(1, plan.below().size());
        final FramePlanner.DrawOp<TileKey> op = plan.below().get(0);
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
        final FramePlanner<TileKey> planner = new FramePlanner<TileKey>();

        lookup.add(real(3, 0, 0));
        assertEquals(
            real(3, 0, 0),
            planner.plan(List.of(slot), List.of(), lookup, freshness).real().get(0).source());
        assertEquals(List.of(slot), planner.plan(List.of(slot), List.of(), lookup, freshness).requests());

        lookup.add(real(2, 1, 1));
        assertEquals(
            real(3, 0, 0),
            planner.plan(List.of(slot), List.of(), lookup, freshness).real().get(0).source());

        lookup.complete.add(slot);
        final FramePlanner.FramePlan<TileKey> plan = planner.plan(List.of(slot), List.of(), lookup, freshness);
        assertEquals(slot, plan.real().get(0).source());
        assertTrue(plan.requests().isEmpty());
    }

    @Test
    void evictedStandInFallsBackToNextAncestor() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        final FramePlanner<TileKey> planner = new FramePlanner<TileKey>();

        lookup.add(real(3, 0, 0));
        assertEquals(
            real(3, 0, 0),
            planner.plan(List.of(slot), List.of(), lookup, freshness).real().get(0).source());

        lookup.remove(real(3, 0, 0));
        lookup.add(real(4, 0, 0));
        final FramePlanner.FramePlan<TileKey> plan = planner.plan(List.of(slot), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        final FramePlanner.DrawOp<TileKey> op = plan.real().get(0);
        assertEquals(real(4, 0, 0), op.source());
        assertArrayEquals(new float[]{0.25f + INSET, 0.25f + INSET, 0.375f - INSET, 0.375f - INSET}, uv(op));
        assertDest(op, 1024, 1024, 512);
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void lodChangeInvalidatesStickyStandIn() {
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        final FramePlanner<TileKey> planner = new FramePlanner<TileKey>();

        final TileKey lod1Slot = real(1, 2, 2);
        lookup.add(real(4, 0, 0));
        assertEquals(
            real(4, 0, 0),
            planner.plan(List.of(lod1Slot), List.of(), lookup, freshness).real().get(0).source());

        // Viewport moves to LOD 2: the finer slot's previous stand-in must not carry over; the
        // chain re-resolves to the newly resident LOD 3 tile.
        lookup.add(real(3, 0, 0));
        final TileKey lod2Slot = real(2, 1, 1);
        final FramePlanner.FramePlan<TileKey> plan = planner.plan(List.of(lod2Slot), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        final FramePlanner.DrawOp<TileKey> op = plan.real().get(0);
        assertEquals(real(3, 0, 0), op.source());
        assertArrayEquals(new float[]{0.5f + INSET, 0.5f + INSET, 1f - INSET, 1f - INSET}, uv(op));
        assertDest(op, 1024, 1024, 1024);
    }

    @Test
    void emptyChainReportsMiss() {
        final TileKey slot = real(1, 2, 2);

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), new Lookup(), new Fresh());

        assertTrue(plan.below().isEmpty());
        assertTrue(plan.real().isEmpty());
        assertTrue(plan.above().isEmpty());
        assertEquals(List.of(slot), plan.misses());
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void missesListMatchesEmptyChainsOnly() {
        final TileKey missed = real(1, 2, 2);
        final TileKey covered = real(1, 6, 6);
        final Lookup lookup = new Lookup();
        lookup.add(real(2, 3, 3));

        final FramePlanner.FramePlan<TileKey> plan =
            new FramePlanner<TileKey>().plan(List.of(missed, covered), List.of(), lookup, new Fresh());

        assertEquals(List.of(missed), plan.misses());
        assertEquals(List.of(missed, covered), plan.requests());
        assertEquals(1, plan.real().size());
        assertEquals(real(2, 3, 3), plan.real().get(0).source());
    }

    @Test
    void nonExactSlotIsRequestedEvenWhenCoveredByStandIn() {
        final TileKey slot = real(1, 2, 2);
        final Lookup lookup = new Lookup();
        lookup.add(real(2, 1, 1));

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(slot), List.of(), lookup, new Fresh());

        assertEquals(1, plan.real().size());
        assertEquals(real(2, 1, 1), plan.real().get(0).source());
        assertEquals(List.of(slot), plan.requests());
    }

    @Test
    void negativeTileCoordinatesResolveAncestorQuadrant() {
        final TileKey slot = real(1, -3, -5);
        final Lookup lookup = new Lookup();
        final Fresh freshness = new Fresh();
        final FramePlanner<TileKey> planner = new FramePlanner<TileKey>();

        lookup.add(real(2, -2, -3));
        FramePlanner.FramePlan<TileKey> plan = planner.plan(List.of(slot), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        assertArrayEquals(new float[]{0.5f + INSET, 0.5f + INSET, 1f - INSET, 1f - INSET}, uv(plan.real().get(0)));
        assertDest(plan.real().get(0), -1536, -2560, 512);

        lookup.remove(real(2, -2, -3));
        lookup.add(real(3, -1, -2));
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
        final FramePlanner<TileKey> planner = new FramePlanner<TileKey>();

        lookup.add(exact);
        lookup.complete.add(exact);
        freshness.stale.add(exact);
        FramePlanner.FramePlan<TileKey> plan = planner.plan(List.of(exact), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        assertEquals(exact, plan.real().get(0).source());
        assertTrue(plan.below().isEmpty());
        assertTrue(plan.above().isEmpty());
        assertTrue(plan.requests().isEmpty());

        lookup.add(real(2, 1, 1));
        freshness.stale.add(real(2, 1, 1));
        plan = planner.plan(List.of(covered), List.of(), lookup, freshness);
        assertEquals(1, plan.real().size());
        assertEquals(real(2, 1, 1), plan.real().get(0).source());
        assertTrue(plan.below().isEmpty());
        assertTrue(plan.above().isEmpty());
        assertEquals(List.of(covered), plan.requests());
    }

    @Test
    void emptyLod4SubtreeIsPrunedWithoutProbingItsChildren() {
        final TileKey lod4Slot = real(4, 12, -7);
        final Lookup lookup = new Lookup();

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(lod4Slot), List.of(), lookup, new Fresh());

        assertTrue(plan.real().isEmpty());
        assertEquals(List.of(lod4Slot), plan.misses());
        assertEquals(List.of(lod4Slot), plan.requests());
        assertEquals(Set.of(lod4Slot), lookup.queried);
    }

    @Test
    void occupiedPathProbesOnlyTheChildrenAlongIt() {
        final TileKey leaf = real(0, 5, 3);
        final TileKey lod4Slot = real(4, 0, 0);
        final Lookup lookup = new Lookup();
        lookup.add(leaf);

        final FramePlanner.FramePlan<TileKey> plan = new FramePlanner<TileKey>().plan(List.of(lod4Slot), List.of(), lookup, new Fresh());

        assertEquals(1, plan.real().size());
        assertEquals(leaf, plan.real().get(0).source());
        assertEquals(
            17,
            lookup.queried.size(),
            "only the slot and the four children along each of the four occupied levels are probed"
        );

        lookup.remove(leaf);
        final FramePlanner.FramePlan<TileKey> uncovered =
            new FramePlanner<TileKey>().plan(List.of(lod4Slot), List.of(), lookup, new Fresh());

        assertTrue(uncovered.real().isEmpty());
        assertEquals(List.of(lod4Slot), uncovered.misses());
        assertEquals(List.of(lod4Slot), uncovered.requests());
    }

    private static float[] uv(final FramePlanner.DrawOp<TileKey> op) {
        return new float[]{op.u0(), op.v0(), op.u1(), op.v1()};
    }

    private static void assertDest(
        final FramePlanner.DrawOp<TileKey> op,
        final long blockX,
        final long blockZ,
        final int sizeBlocks
    ) {
        assertEquals(blockX, op.blockX());
        assertEquals(blockZ, op.blockZ());
        assertEquals(sizeBlocks, op.sizeBlocks());
    }

    private static void assertChildOp(
        final FramePlanner.DrawOp<TileKey> op,
        final TileKey source,
        final long blockX,
        final long blockZ,
        final int sizeBlocks
    ) {
        assertEquals(source, op.source());
        assertArrayEquals(new float[]{0f, 0f, 1f, 1f}, uv(op));
        assertDest(op, blockX, blockZ, sizeBlocks);
    }

    private static final class Lookup implements FramePlanner.TextureLookup<TileKey> {
        private final Set<TileKey> resident = new HashSet<>();
        private final Set<TileKey> complete = new HashSet<>();
        /** Kept in step with {@link #resident}, as the texture manager keeps its own. */
        private final ResidentTileHierarchy hierarchy = new ResidentTileHierarchy();
        final Set<TileKey> queried = new HashSet<>();

        void add(final TileKey key) {
            resident.add(key);
            hierarchy.onAdded(key);
        }

        void remove(final TileKey key) {
            resident.remove(key);
            hierarchy.onRemoved(key);
        }

        @Override
        public boolean resident(final TileKey key) {
            queried.add(key);
            return resident.contains(key);
        }

        @Override
        public boolean complete(final TileKey key) {
            return complete.contains(key);
        }

        @Override
        public boolean hasResidentDescendants(final TileKey key) {
            return hierarchy.hasResidentDescendants(key);
        }
    }

    private static final class Fresh implements FramePlanner.Freshness<TileKey> {
        private final Set<TileKey> stale = new HashSet<>();

        @Override
        public boolean current(final TileKey key) {
            return !stale.contains(key);
        }
    }

    @Test
    void longFixedLodPanBoundsStickyStandInHistory() throws Exception {
        final FramePlanner<TileKey> planner = new FramePlanner<TileKey>();
        final Lookup lookup = new Lookup();
        for (int x = 0; x < 10_000; x++) {
            final TileKey slot = new TileKey(
                WorldIdentity.singleplayer("sticky-pan"), DimensionId.OVERWORLD,
                "surface", 2, x, 0
            );
            final TileKey ancestor = new TileKey(
                slot.world(), slot.dimension(), slot.layerId(), 3,
                Math.floorDiv(x, 2), 0
            );
            lookup.resident.add(ancestor);
            planner.plan(List.of(slot), List.of(), lookup, new Fresh());
        }
        final Field field = FramePlanner.class.getDeclaredField("realStandIns");
        field.setAccessible(true);
        assertEquals(1, ((java.util.Map<?, ?>) field.get(planner)).size());
    }
}
